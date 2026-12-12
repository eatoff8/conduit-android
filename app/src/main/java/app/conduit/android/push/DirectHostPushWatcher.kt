package app.conduit.android.push

import app.conduit.android.data.tr
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.proto.HermesCallsStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * One notification alert discovered directly from the authenticated Hermes
 * dashboard over Direct Connection (no third-party relay or FCM required).
 */
data class DirectAlert(
    val id: String,
    val type: String,
    val profile: String?,
    val sessionId: String?,
    val durableSessionId: String? = null,
    val roomId: String? = null,
    val sessionTitle: String? = null,
    val title: String? = null,
    val body: String? = null,
    val collapseId: String? = null,
    val isPrivatePulse: Boolean = false,
    val decision: JsonObject? = null,
    val call: JsonObject? = null,
    /** When the host placed the call (epoch seconds, the rings feed's `at`); null for relay/`/waiting` alerts. */
    val sentAtSeconds: Double? = null,
    /** The bot's own name for its profile (the rings feed's `name`); null when the alert carries none. */
    val profileName: String? = null,
    /**
     * Every id the host lists for the wait's chat (`/waiting` `session_ids`),
     * in its order. A workstream's approval names the hook's session key
     * first, which `session.resume` may not find (issue #145): a tap tries
     * the others before giving up.
     */
    val sessionIds: List<String> = emptyList(),
    /** The workstream the wait belongs to (`/waiting` `work`), when it is one's. */
    val workRef: String? = null,
    /** The command an approval row carries, when it carries one; null for the listed rows, which never do. */
    val command: String? = null,
    /** Where the chat lives (its project, job, or workstream, from `quiet-turns` `place`); null when absent. */
    val place: String? = null,
)

/** One recent chat row from `GET /api/profiles/sessions`, trimmed to what reply polling checks. */
data class SessionActivityRow(
    val id: String,
    val title: String?,
    val activitySeconds: Double,
    val messageCount: Int,
)

/** One entry from `POST /api/plugins/conduit_push/sessions/latest-preview`. */
data class LatestPreviewRow(
    val role: String,
    val text: String?,
    val atSeconds: Double?,
)

/** One reply decision from `GET /api/plugins/conduit_push/notifications/quiet-turns`. */
data class QuietTurnDecision(
    val quiet: Boolean,
    val place: String?,
)

/** One row of the host's rings feed (`GET /calls/rings`): a call the host placed, or one settled since. */
data class RingFeedRow(
    val id: String,
    val kindWire: String?,
    val title: String?,
    val reason: String?,
    val sessionIds: List<String>,
    val name: String?,
    val heading: String?,
    val body: String?,
    val atSeconds: Double,
    val changedSeconds: Double,
    /** `ringing`, `answered`, `declined`, or `missed` (the host's ring states). */
    val state: String,
)

/** One rings-feed answer: its rows (oldest change first) and the host's `now` (epoch seconds). */
data class RingFeedPage(
    val rows: List<RingFeedRow>,
    val nowSeconds: Double?,
)

/**
 * Day-1 zero-config Direct Connection watcher.
 *
 * Polls `/api/plugins/conduit_push/waiting` (profile-scoped),
 * `/api/plugins/conduit_push/calls/rings` (profile-scoped),
 * `/api/profiles/sessions` (profile-scoped, paired with `/sessions/latest-preview`,
 * `/notifications/muted-chats`, and `/notifications/quiet-turns` to surface
 * finished replies when `/waiting` does not list them), and
 * `/api/plugins/conduit_push/pulse/feed` (root-scoped) over the existing
 * authenticated [DashboardRequest] pipeline, deduplicates items through
 * [DirectPollMemory] so the same approval, question, workstream wait, reply,
 * call, or Pulse card never notifies twice, and dispatches alerts to [onAlert]
 * ([PushNotifier]).
 *
 * The rings feed is how a Direct (relay-unpaired) profile hears a call at all:
 * the host records a call there when a relay-unpaired profile has a computer
 * asking for rings (polling this feed is that ask: `call_rings` notes the
 * computer on every poll), and the call then rings through the same
 * `call.requested` plan the relay path uses. Each sweep also reads the
 * profile's call settings once (when [callsStatus] is wired) and only polls
 * rings while calls are enabled for the profile. Rings are polled for every
 * profile the host roster names ([ringProfiles]), not only the active one,
 * so a bot profile's call rings while another bot is on screen.
 *
 * Older hosts returning HTTP 404/405/501 on any endpoint are backed off
 * quietly for [unsupportedBackoffMs] with zero spam; transient network errors
 * use exponential backoff capped at [maxBackoffMs].
 */
class DirectHostPushWatcher(
    private val dashboard: DashboardRequest,
    private val activeProfile: () -> String,
    private val isSignedIn: () -> Boolean,
    private val memory: DirectPollMemory,
    private val onAlert: (DirectAlert) -> Unit,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val maxBackoffMs: Long = MAX_BACKOFF_MS,
    private val unsupportedBackoffMs: Long = UNSUPPORTED_BACKOFF_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * The profile's call settings (`GET /calls`), read once per sweep to gate
     * rings polling; null (unwired) means no gate. A null or failed answer
     * fails closed for that sweep: this cycle's rings wait for the next one.
     */
    private val callsStatus: (suspend (String) -> HermesCallsStatus?)? = null,
    /**
     * Every profile on the signed-in host (the bot roster's names), read by
     * [pollOnce] to poll `/calls/rings` for each one, not only the active
     * profile: a bot profile's call rings this phone while another bot is on
     * screen too, and the host records such a call only while its rings are
     * being polled `computer_listens` lately, which a poll of another profile
     * never satisfies. Null (unwired) keeps the active-profile poll only.
     * Read at most once per [RINGS_PROFILES_REFRESH_MS]; a failed read keeps
     * the last good list, and with none, the active profile alone.
     */
    private val ringProfiles: (suspend () -> List<String>)? = null,
    /** Persisted per-profile reply watermark read (host epoch seconds); defaults to memory-only for JVM tests. */
    private val readReplyCursor: (String) -> Double? = { null },
    /** Persisted per-profile reply watermark write (host epoch seconds); defaults to no-op for JVM tests. */
    private val writeReplyCursor: (String, Double) -> Unit = { _, _ -> },
    /** Optional host/dashboard scope prefix for reply cursors so switching hosts resets the watermark cleanly. */
    private val replyCursorScope: () -> String = { "" },
) {
    private val pollMutex = Mutex()
    private val loopLock = Any()
    private val replyCursorLock = Any()

    @Volatile
    private var loopJob: Job? = null

    @Volatile
    private var consecutiveFailures: Int = 0

    @Volatile
    private var waitingUnsupportedUntilMs: Long = 0L

    @Volatile
    private var pulseUnsupportedUntilMs: Long = 0L

    @Volatile
    private var ringsUnsupportedUntilMs: Long = 0L

    @Volatile
    private var repliesUnsupportedUntilMs: Long = 0L

    @Volatile
    private var quietTurnsUnsupportedUntilMs: Long = 0L

    @Volatile
    private var mutedChatsUnsupportedUntilMs: Long = 0L

    /** Per-profile rings-feed cursor (epoch seconds); touched only under [pollMutex], like the polls it serves. */
    private val ringCursors = mutableMapOf<String, Double>()

    /** Last good [ringProfiles] answer and when it was read (clock millis); touched only under [pollMutex]. */
    private var ringProfileCache: List<String> = emptyList()
    private var ringProfileFetchedMs: Long = 0L

    /** Per-profile reply watermark cache (host epoch seconds), hydrated from [readReplyCursor]. */
    private val replyCursors = mutableMapOf<String, Double>()

    /** Incremented by [clearReplyCursors] so an in-flight sweep from before disarm never repopulates cursors or alerts. */
    @Volatile
    private var replyCursorGeneration: Long = 0L

    val isRunning: Boolean
        get() = loopJob?.isActive == true

    /** Starts the foreground periodic polling loop if not already active. */
    fun start(scope: CoroutineScope) {
        synchronized(loopLock) {
            if (loopJob?.isActive == true) return
            loopJob = scope.launch {
                while (currentCoroutineContext().isActive) {
                    pollOnce()
                    delay(nextDelayMs())
                }
            }
        }
    }

    /** Stops the foreground polling loop (background [DirectPushJobService] runs independently). */
    fun stop() {
        synchronized(loopLock) {
            loopJob?.cancel()
            loopJob = null
        }
    }

    /** Triggers an immediate one-shot check (e.g., on foreground/resume or when Direct is enabled). */
    fun checkNow(scope: CoroutineScope) {
        scope.launch {
            pollOnce()
        }
    }

    /** Clears backoff timers (e.g., after the user signs into a new dashboard or taps Refresh). */
    fun resetBackoff() {
        consecutiveFailures = 0
        waitingUnsupportedUntilMs = 0L
        pulseUnsupportedUntilMs = 0L
        ringsUnsupportedUntilMs = 0L
        repliesUnsupportedUntilMs = 0L
        quietTurnsUnsupportedUntilMs = 0L
        mutedChatsUnsupportedUntilMs = 0L
    }

    /** Clears cached in-memory reply cursors (e.g., when Direct Connection is turned off). */
    fun clearReplyCursors() {
        synchronized(replyCursorLock) {
            replyCursorGeneration += 1L
            replyCursors.clear()
        }
    }

    /**
     * Runs one sweep of `/waiting`, `/calls/rings`, `/api/profiles/sessions`
     * (replies), and `/pulse/feed`, returning the number of newly announced
     * alerts. Safe to call from both foreground loops and [DirectPushJobService].
     */
    suspend fun pollOnce(profileOverride: String? = null): Int = pollMutex.withLock {
        if (!isSignedIn()) return@withLock 0
        val profile = (profileOverride ?: activeProfile()).trim().ifEmpty { DEFAULT_PROFILE }
        val nowMs = clock()
        var dispatched = 0
        var anySuccess = false
        var anyTransientError = false

        if (nowMs >= waitingUnsupportedUntilMs) {
            when (val result = pollWaiting(profile)) {
                is PollOutcome.Ok -> {
                    dispatched += result.dispatched
                    anySuccess = true
                }
                PollOutcome.Unsupported -> {
                    waitingUnsupportedUntilMs = nowMs + unsupportedBackoffMs
                }
                PollOutcome.TransientError -> {
                    anyTransientError = true
                }
            }
        }

        // Rings are polled for the active profile and every other profile on
        // the host the roster names: a bot profile's call must ring (and be
        // recorded at all) while another bot is on screen, which a poll of
        // the active profile alone never gives it.
        if (nowMs >= ringsUnsupportedUntilMs) {
            for (ringProfile in ringProfilesToPoll(profile, nowMs)) {
                if (!ringsGateAllows(ringProfile)) continue
                when (val result = pollRings(ringProfile)) {
                    is PollOutcome.Ok -> {
                        dispatched += result.dispatched
                        anySuccess = true
                    }
                    PollOutcome.Unsupported -> {
                        ringsUnsupportedUntilMs = nowMs + unsupportedBackoffMs
                        break
                    }
                    PollOutcome.TransientError -> {
                        anyTransientError = true
                    }
                }
            }
        }

        if (nowMs >= repliesUnsupportedUntilMs) {
            when (val result = pollReplies(profile, nowMs)) {
                is PollOutcome.Ok -> {
                    dispatched += result.dispatched
                    anySuccess = true
                }
                PollOutcome.Unsupported -> {
                    repliesUnsupportedUntilMs = nowMs + unsupportedBackoffMs
                }
                PollOutcome.TransientError -> {
                    anyTransientError = true
                }
            }
        }

        if (nowMs >= pulseUnsupportedUntilMs) {
            when (val result = pollPulseFeed()) {
                is PollOutcome.Ok -> {
                    dispatched += result.dispatched
                    anySuccess = true
                }
                PollOutcome.Unsupported -> {
                    pulseUnsupportedUntilMs = nowMs + unsupportedBackoffMs
                }
                PollOutcome.TransientError -> {
                    anyTransientError = true
                }
            }
        }

        consecutiveFailures = when {
            anySuccess -> 0
            anyTransientError -> (consecutiveFailures + 1).coerceAtMost(MAX_BACKOFF_SHIFT)
            else -> consecutiveFailures
        }
        dispatched
    }

    internal suspend fun pollWaiting(profile: String): PollOutcome {
        val response = try {
            dashboard.request("GET", WAITING_PATH, profile, emptyList(), null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DashboardHttpException) {
            return if (e.status in UNSUPPORTED_HTTP_STATUSES) PollOutcome.Unsupported else PollOutcome.TransientError
        } catch (_: Throwable) {
            return PollOutcome.TransientError
        }

        var count = 0
        for (alert in parseWaitingAlerts(response, profile)) {
            if (!memory.claim(alert.id)) continue
            onAlert(alert)
            count += 1
        }
        return PollOutcome.Ok(count)
    }

    /**
     * The profiles whose rings this sweep polls: the active one first, then
     * the host roster's others ([ringProfiles], read at most once per
     * [RINGS_PROFILES_REFRESH_MS], keeping its last good answer on failure).
     * Unwired, the active profile alone, as before.
     */
    private suspend fun ringProfilesToPoll(active: String, nowMs: Long): List<String> {
        val provider = ringProfiles ?: return listOf(active)
        if (ringProfileCache.isEmpty() || nowMs - ringProfileFetchedMs >= RINGS_PROFILES_REFRESH_MS) {
            try {
                val fresh = provider()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                if (fresh.isNotEmpty()) {
                    ringProfileCache = fresh
                    ringProfileFetchedMs = nowMs
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Keep the last good roster (or the active profile alone).
            }
        }
        return (listOf(active) + ringProfileCache).distinct()
    }

    /**
     * Whether rings may be polled for [profile] this sweep: its call settings
     * say calls are enabled. `HermesCallsStatus.availability()` is not the
     * gate here: its `NotPaired` arm is the host's relay-pairing flag, false
     * for every Direct bot profile by construction (#141's `canEnableCalls`
     * already treats Direct-armed as paired, and this watcher only runs
     * Direct-armed), and its `WhenAskedOff` arm does not cover alert-kind
     * calls (approval/question/failed), which the host has already admitted
     * under the profile's per-kind settings before recording a ring. So the
     * gate is the one switch that stops every kind: `settings.enabled`.
     * Unwired ([callsStatus] null) keeps the pre-rings behavior: no gate.
     */
    internal suspend fun ringsGateAllows(profile: String): Boolean {
        val provider = callsStatus ?: return true
        val status = try {
            provider(profile)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        return status?.settings?.enabled == true
    }

    /**
     * One `/calls/rings?after=` poll for [profile] (under [pollMutex], from
     * [pollOnce]): dispatches each still-ringing row as a `call.requested`
     * alert through [onAlert], and advances the profile's cursor only past
     * rows handled this sweep (a dispatch that throws stops the sweep short
     * of that row, so the next sweep offers it again). Settled rows are never
     * dispatched; they claim the call's id so a late relay copy of a call
     * settled elsewhere does not ring either.
     */
    internal suspend fun pollRings(profile: String): PollOutcome {
        val query = ringCursors[profile]?.let { cursor -> listOf("after" to cursor.toString()) } ?: emptyList()
        val response = try {
            dashboard.request("GET", RINGS_PATH, profile, query, null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DashboardHttpException) {
            return if (e.status in UNSUPPORTED_HTTP_STATUSES) PollOutcome.Unsupported else PollOutcome.TransientError
        } catch (_: Throwable) {
            return PollOutcome.TransientError
        }

        val page = parseRingRows(response)
        var dispatched = 0
        var handledChanged: Double? = null
        for (row in page.rows) {
            if (row.state == "ringing") {
                val alert = ringAlert(row, profile)
                // Dispatch before claiming this sweep's own key: a throw leaves
                // the row unclaimed and the cursor short of it, so the next
                // sweep offers it again (PushNotifier's own call-id claim,
                // taken while handling, stops that retry ringing twice).
                try {
                    if (!memory.hasSeen(alert.id)) {
                        onAlert(alert)
                        dispatched += 1
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    break
                }
                memory.claim(alert.id)
            } else {
                memory.claim(callRingClaimKey(row.id))
            }
            handledChanged = maxOf(handledChanged ?: row.changedSeconds, row.changedSeconds)
        }
        // Advance only past handled rows. A quiet page advances nothing: taking
        // the host's `now` here would skip a row the host kept between reading
        // its rings and its clock (changed <= now, absent from this answer),
        // and a settled row changed before `now` would never be offered at all.
        // A failed dispatch likewise sets neither handledChanged nor a claim
        // for its row, so the cursor already stops short of it.
        if (handledChanged != null) {
            val previous = ringCursors[profile]
            ringCursors[profile] = if (previous == null) handledChanged else maxOf(previous, handledChanged)
        }
        return PollOutcome.Ok(dispatched)
    }

    /**
     * One immediate `/calls/rings` poll for [profile] (under [pollMutex],
     * outside a sweep), returning how many calls it dispatched: the test
     * call's own fetch. Before the host's test ring it notes this phone as
     * asking for [profile]'s rings, which the host requires within its
     * listens window to record the ring at all; after, it carries the
     * just-recorded ring to the phone at once instead of waiting for the
     * next sweep (or a background job many minutes away, past the ring's
     * late window). No calls-settings gate: the user asked for this ring
     * by name. An unsupported host backs off as a sweep's rings poll does.
     */
    suspend fun pollRingsOnce(profile: String): Int = pollMutex.withLock {
        val target = profile.trim().ifEmpty { DEFAULT_PROFILE }
        val nowMs = clock()
        if (nowMs < ringsUnsupportedUntilMs) return@withLock 0
        when (val result = pollRings(target)) {
            is PollOutcome.Ok -> result.dispatched
            PollOutcome.Unsupported -> {
                ringsUnsupportedUntilMs = nowMs + unsupportedBackoffMs
                0
            }
            PollOutcome.TransientError -> 0
        }
    }

    internal suspend fun pollReplies(profile: String, nowMs: Long = clock()): PollOutcome {
        val startGeneration = replyCursorGeneration
        val query = buildList {
            if (profile == DEFAULT_PROFILE) add("profile" to profile)
            addAll(SESSION_REPLIES_QUERY)
            add("limit" to SESSION_REPLIES_LIMIT.toString())
            add("offset" to "0")
        }
        val response = try {
            dashboard.request("GET", PROFILE_SESSIONS_PATH, profile, query, null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DashboardHttpException) {
            return if (e.status in UNSUPPORTED_HTTP_STATUSES) PollOutcome.Unsupported else PollOutcome.TransientError
        } catch (_: Throwable) {
            return PollOutcome.TransientError
        }

        if (replyCursorGeneration != startGeneration) {
            return PollOutcome.Ok(0)
        }

        if (response["sessions"] !is JsonArray) {
            return PollOutcome.Ok(0)
        }

        val rows = parseSessionSnapshots(response, profile)
        val scope = replyCursorScope().trim()
        val cursorKey = if (scope.isEmpty()) profile.lowercase() else "$scope|${profile.lowercase()}"
        val currentCursor = loadReplyCursor(cursorKey)
        if (currentCursor == null) {
            val seed = rows.maxOfOrNull { it.activitySeconds } ?: 0.0
            saveReplyCursor(cursorKey, seed, startGeneration)
            return PollOutcome.Ok(0)
        }

        val candidates = rows
            .filter { it.activitySeconds > currentCursor }
            .sortedWith(compareBy<SessionActivityRow> { it.activitySeconds }.thenBy { it.id })
        if (candidates.isEmpty()) {
            return PollOutcome.Ok(0)
        }

        val previewBody = buildJsonObject {
            put("ids", buildJsonArray { candidates.forEach { add(JsonPrimitive(it.id)) } })
        }
        val previewResponse = try {
            dashboard.request("POST", LATEST_PREVIEW_PATH, profile, emptyList(), previewBody)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DashboardHttpException) {
            return if (e.status in UNSUPPORTED_HTTP_STATUSES) PollOutcome.Unsupported else PollOutcome.TransientError
        } catch (_: Throwable) {
            return PollOutcome.TransientError
        }

        if (replyCursorGeneration != startGeneration) {
            return PollOutcome.Ok(0)
        }

        if (previewResponse["sessions"] !is JsonObject) {
            return PollOutcome.TransientError
        }

        val previews = parseLatestPreviews(previewResponse)
        val hasAssistantCandidate = candidates.any { session ->
            isNewAssistantReply(previews[session.id], currentCursor)
        }
        val mutedSessionIds = if (hasAssistantCandidate && nowMs >= mutedChatsUnsupportedUntilMs) {
            fetchMutedSessionIds(profile, nowMs)
        } else {
            emptySet()
        }

        var dispatched = 0
        var safeCursor: Double? = null
        var pendingTimestamp: Double? = null
        var failed = false

        for (session in candidates) {
            if (replyCursorGeneration != startGeneration) {
                return PollOutcome.Ok(dispatched)
            }
            val ts = session.activitySeconds
            if (pendingTimestamp != null && ts > pendingTimestamp) {
                safeCursor = pendingTimestamp
            }
            pendingTimestamp = ts

            val preview = previews[session.id] ?: continue
            if (!isNewAssistantReply(preview, currentCursor)) continue
            if (session.id in mutedSessionIds) continue

            val alertId = sessionReplyAlertId(profile, session.id, preview.atSeconds ?: session.activitySeconds)
            if (memory.hasSeen(alertId)) continue

            val decision = if (nowMs >= quietTurnsUnsupportedUntilMs) {
                fetchQuietTurn(profile, session.id, nowMs)
            } else {
                null
            }
            if (replyCursorGeneration != startGeneration) {
                return PollOutcome.Ok(dispatched)
            }
            if (decision?.quiet == true) continue

            val alert = sessionReplyAlert(session, preview, profile, decision?.place)
            try {
                onAlert(alert)
                dispatched += 1
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                failed = true
                break
            }
            memory.claim(alert.id)
        }

        if (!failed && pendingTimestamp != null) {
            safeCursor = pendingTimestamp
        }
        if (safeCursor != null) {
            saveReplyCursor(cursorKey, safeCursor, startGeneration)
        }
        return PollOutcome.Ok(dispatched)
    }

    private fun loadReplyCursor(cursorKey: String): Double? = synchronized(replyCursorLock) {
        replyCursors[cursorKey] ?: readReplyCursor(cursorKey)
            ?.takeIf { it.isFinite() && it >= 0.0 }
            ?.also { replyCursors[cursorKey] = it }
    }

    private fun saveReplyCursor(cursorKey: String, value: Double, expectedGeneration: Long) {
        if (!value.isFinite() || value < 0.0) return
        val next = synchronized(replyCursorLock) {
            if (replyCursorGeneration != expectedGeneration) return
            val previous = replyCursors[cursorKey]
            val advanced = if (previous == null) value else maxOf(previous, value)
            replyCursors[cursorKey] = advanced
            advanced
        }
        writeReplyCursor(cursorKey, next)
    }

    private suspend fun fetchMutedSessionIds(profile: String, nowMs: Long): Set<String> = try {
        val response = dashboard.request("GET", MUTED_CHATS_PATH, profile, emptyList(), null)
        parseMutedSessionIds(response)
    } catch (e: CancellationException) {
        throw e
    } catch (e: DashboardHttpException) {
        if (e.status in UNSUPPORTED_HTTP_STATUSES) {
            mutedChatsUnsupportedUntilMs = nowMs + unsupportedBackoffMs
        }
        emptySet()
    } catch (_: Throwable) {
        emptySet()
    }

    private suspend fun fetchQuietTurn(profile: String, sessionId: String, nowMs: Long): QuietTurnDecision? = try {
        val response = dashboard.request(
            "GET",
            QUIET_TURNS_PATH,
            profile,
            listOf("session_id" to sessionId),
            null,
        )
        parseQuietTurn(response)
    } catch (e: CancellationException) {
        throw e
    } catch (e: DashboardHttpException) {
        if (e.status in UNSUPPORTED_HTTP_STATUSES) {
            quietTurnsUnsupportedUntilMs = nowMs + unsupportedBackoffMs
        }
        null
    } catch (_: Throwable) {
        null
    }

    internal suspend fun pollPulseFeed(): PollOutcome {
        val response = try {
            // Strictly root-scoped: "default" omits ?profile= in Connection.dashboardPluginRequest.
            dashboard.request("GET", PULSE_FEED_PATH, DEFAULT_PROFILE, emptyList(), null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DashboardHttpException) {
            return if (e.status in UNSUPPORTED_HTTP_STATUSES) PollOutcome.Unsupported else PollOutcome.TransientError
        } catch (_: Throwable) {
            return PollOutcome.TransientError
        }

        var count = 0
        for (alert in parsePulseAlerts(response)) {
            if (!memory.claim(alert.id)) continue
            onAlert(alert)
            count += 1
        }
        return PollOutcome.Ok(count)
    }

    internal fun nextDelayMs(): Long {
        val shift = consecutiveFailures.coerceIn(0, MAX_BACKOFF_SHIFT)
        val scaled = pollIntervalMs shl shift
        return scaled.coerceAtMost(maxBackoffMs)
    }

    internal sealed interface PollOutcome {
        data class Ok(val dispatched: Int) : PollOutcome
        data object Unsupported : PollOutcome
        data object TransientError : PollOutcome
    }

    companion object {
        const val WAITING_PATH = "/api/plugins/conduit_push/waiting"
        const val RINGS_PATH = "/api/plugins/conduit_push/calls/rings"
        const val PULSE_FEED_PATH = "/api/plugins/conduit_push/pulse/feed"
        const val PROFILE_SESSIONS_PATH = "/api/profiles/sessions"
        const val LATEST_PREVIEW_PATH = "/api/plugins/conduit_push/sessions/latest-preview"
        const val QUIET_TURNS_PATH = "/api/plugins/conduit_push/notifications/quiet-turns"
        const val MUTED_CHATS_PATH = "/api/plugins/conduit_push/notifications/muted-chats"
        const val DEFAULT_PROFILE = "default"
        const val DEFAULT_POLL_INTERVAL_MS = 20_000L
        /** How long one [ringProfiles] roster read serves sweeps before the next read. */
        const val RINGS_PROFILES_REFRESH_MS = 5L * 60L * 1000L
        const val MAX_BACKOFF_MS = 5L * 60L * 1000L
        const val UNSUPPORTED_BACKOFF_MS = 10L * 60L * 1000L
        private const val SESSION_REPLIES_LIMIT = 50
        private val EXCLUDED_REPLY_SOURCES = setOf("cron", "kanban", "oneshot", "tool")
        private val SESSION_REPLIES_QUERY = listOf(
            "min_messages" to "1",
            "archived" to "exclude",
            "order" to "recent",
            "exclude_sources" to "cron,kanban,oneshot,tool",
        )
        private const val MAX_BACKOFF_SHIFT = 4
        private val UNSUPPORTED_HTTP_STATUSES = setOf(404, 405, 501)
        /** The host's ring kinds (`calls_store.RING_KINDS`); a row naming any other kind is junk to this build. */
        private val RING_KINDS = setOf("done", "failed", "stopped", "approval", "question")
        /** The host's ring states (`calls_store.RING_STATES`). */
        private val RING_STATES = setOf("ringing", "answered", "declined", "missed")

        /**
         * The one dedupe key a call id rings under, on every path that can
         * deliver the same call (relay push, `/waiting`, rings feed): the
         * transports carry the same host call id, so whichever path claims it
         * first is the one that rings, and the others stand down.
         */
        fun callRingClaimKey(callId: String): String = "callring:$callId"

        /**
         * Parses `GET /api/plugins/conduit_push/calls/rings` (`store.rings`):
         * rows oldest change first, junk dropped (no usable id, an unknown
         * kind or state, or no place time). A row with no kind at all is
         * kept with a null kind, as the host keeps it (`HermesCallRequest`
         * rings a call whose kind the push didn't say). Pure for JVM tests.
         */
        fun parseRingRows(response: JsonObject): RingFeedPage {
            val nowSeconds = (response["now"] as? JsonPrimitive)?.doubleOrNull
            val rows = mutableListOf<RingFeedRow>()
            val rings = response["rings"] as? JsonArray ?: return RingFeedPage(emptyList(), nowSeconds)
            rings.forEach { element ->
                val row = element as? JsonObject ?: return@forEach
                val id = row.str("id") ?: return@forEach
                // The host's watch ids are 24 hex chars; HermesCallRequest
                // holds the pattern the relay path rings by, mirrored here so
                // a junk id never becomes a ring this path cannot show.
                if (!CALL_ID_PATTERN.matches(id)) return@forEach
                val kind = row.str("kind")
                if (kind != null && kind !in RING_KINDS) return@forEach
                val state = row.str("state") ?: return@forEach
                if (state !in RING_STATES) return@forEach
                val at = (row["at"] as? JsonPrimitive)?.doubleOrNull ?: return@forEach
                if (!at.isFinite() || at < 0.0) return@forEach
                val changed = ((row["changed"] as? JsonPrimitive)?.doubleOrNull ?: at)
                    .takeIf { it.isFinite() && it >= at } ?: at
                val sessions = (row["session_ids"] as? JsonArray).orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                    .filter { it.isNotEmpty() }
                rows += RingFeedRow(
                    id = id,
                    kindWire = kind,
                    title = row.str("title"),
                    reason = row.str("reason"),
                    sessionIds = sessions.take(4),
                    name = row.str("name"),
                    heading = row.str("heading"),
                    body = row.str("body"),
                    atSeconds = at,
                    changedSeconds = changed,
                    state = state,
                )
            }
            rows.sortWith(compareBy<RingFeedRow> { it.changedSeconds }.thenBy { it.atSeconds })
            return RingFeedPage(rows, nowSeconds)
        }

        /**
         * The `call.requested` alert one still-ringing feed row becomes: the
         * relay push's `call` object rebuilt from the row (the same fields
         * `IncomingCalls.ringFor` reads), carrying the row's `at` so the ring
         * plan can still call a late row missed instead of ringing it.
         */
        fun ringAlert(row: RingFeedRow, profile: String): DirectAlert {
            val call = buildJsonObject {
                put("id", row.id)
                row.kindWire?.let { put("kind", it) }
                row.title?.let { put("title", it) }
                put("session_ids", buildJsonArray { row.sessionIds.forEach { add(JsonPrimitive(it)) } })
                row.reason?.let { put("reason", it) }
            }
            val firstSession = row.sessionIds.firstOrNull()
            return DirectAlert(
                id = "ring:$profile:${row.id}",
                type = "call.requested",
                profile = profile,
                sessionId = firstSession,
                durableSessionId = firstSession,
                sessionTitle = row.title,
                title = row.heading?.takeIf { it.isNotEmpty() },
                body = row.body?.takeIf { it.isNotEmpty() } ?: row.reason,
                collapseId = "direct-ring-$profile-${row.id}",
                call = call,
                sentAtSeconds = row.atSeconds,
                profileName = row.name?.takeIf { it.isNotEmpty() },
                sessionIds = row.sessionIds,
            )
        }

        private val CALL_ID_PATTERN = Regex("^[A-Za-z0-9_-]{8,64}$")

        /**
         * Parses pending approvals, questions, calls, and replies from
         * `GET /api/plugins/conduit_push/waiting`. Pure function for JVM tests.
         */
        fun parseWaitingAlerts(response: JsonObject, profile: String): List<DirectAlert> {
            val alerts = mutableListOf<DirectAlert>()

            val waiting = response["waiting"] as? JsonArray
            waiting?.forEach { element ->
                val row = element as? JsonObject ?: return@forEach
                val id = row.scalarText("id") ?: return@forEach
                val callObj = row["call"] as? JsonObject
                val kind = row.str("kind")
                val type = when {
                    callObj != null || kind == "call" -> "call.requested"
                    kind == "approval" -> "approval.needed"
                    kind == "question" -> "input.needed"
                    kind == "workstream" -> "input.needed"
                    kind == "reply" || kind == "response" || kind == "response.ready" -> "response.ready"
                    else -> return@forEach
                }
                val sessionId = firstSessionId(row)
                val durableId = row.str("stored_session_id") ?: row.str("session_key")
                val title = row.str("title")
                val body = row.str("summary") ?: row.str("body") ?: row.str("text")
                val workAtMs = if (kind == "workstream") {
                    (row["at"] as? JsonPrimitive)?.doubleOrNull
                        ?.takeIf { it.isFinite() && it >= 0.0 }
                        ?.let { Math.round(it * 1000.0) }
                } else {
                    null
                }
                val alertId = if (workAtMs != null) "wait:$profile:$id:$workAtMs" else "wait:$profile:$id"
                alerts += DirectAlert(
                    id = alertId,
                    type = type,
                    profile = row.str("profile") ?: profile,
                    sessionId = sessionId,
                    durableSessionId = durableId,
                    roomId = row.str("room"),
                    sessionTitle = row.str("session_title") ?: row.str("chat_title") ?: title,
                    title = title,
                    body = body,
                    collapseId = "direct-wait-$profile-$id",
                    decision = row["decision"] as? JsonObject,
                    call = callObj,
                    sessionIds = allSessionIds(row),
                    workRef = row.str("work"),
                    command = row.str("command"),
                )
            }

            val questions = response["questions"] as? JsonArray
            questions?.forEach { element ->
                val row = element as? JsonObject ?: return@forEach
                val id = row.scalarText("id") ?: return@forEach
                val status = row.str("status")
                if (status != null && status != "open") return@forEach
                val sessionId = firstSessionId(row)
                val chatTitle = row.str("chat_title") ?: row.str("session_title")
                alerts += DirectAlert(
                    id = "asked:$profile:$id",
                    type = "input.needed",
                    profile = row.str("profile") ?: profile,
                    sessionId = sessionId,
                    durableSessionId = row.str("stored_session_id") ?: row.str("session_key"),
                    sessionTitle = chatTitle,
                    title = chatTitle,
                    body = row.str("text") ?: row.str("summary"),
                    collapseId = "direct-asked-$profile-$id",
                    sessionIds = allSessionIds(row),
                )
            }

            val replies = response["replies"] as? JsonArray
            replies?.forEach { element ->
                val row = element as? JsonObject ?: return@forEach
                val id = row.scalarText("id") ?: row.scalarText("message_id") ?: return@forEach
                val sessionId = firstSessionId(row) ?: row.str("chat_id")
                val chatTitle = row.str("session_title") ?: row.str("chat_title")
                alerts += DirectAlert(
                    id = "reply:$profile:$id",
                    type = "response.ready",
                    profile = row.str("profile") ?: profile,
                    sessionId = sessionId,
                    durableSessionId = row.str("stored_session_id") ?: row.str("session_key"),
                    sessionTitle = chatTitle,
                    title = row.str("headline") ?: row.str("title") ?: chatTitle,
                    body = row.str("body") ?: row.str("summary") ?: row.str("text"),
                    collapseId = "direct-reply-$profile-$id",
                    sessionIds = allSessionIds(row),
                )
            }

            return alerts
        }

        /**
         * Parses unseen, active push-level Pulse cards from
         * `GET /api/plugins/conduit_push/pulse/feed`. Pure function for JVM tests.
         */
        fun parsePulseAlerts(response: JsonObject): List<DirectAlert> {
            val cards = response["cards"] as? JsonArray ?: return emptyList()
            val alerts = mutableListOf<DirectAlert>()
            cards.forEach { element ->
                val card = element as? JsonObject ?: return@forEach
                if (!card.isNullOrAbsent("done_at") || !card.isNullOrAbsent("dismissed_at")) return@forEach
                if (!card.isNullOrAbsent("seen_at")) return@forEach
                val level = card.str("level")
                if (level != null && level != "push") return@forEach
                val id = card.scalarText("id") ?: return@forEach
                val isPrivate = (card["private"] as? JsonPrimitive)?.booleanOrNull == true
                val kind = card.str("kind") ?: "card"
                val title = card.str("title") ?: card.str("subject") ?: tr("Pulse")
                val body = card.str("news") ?: card.str("quote") ?: card.str("why")
                alerts += DirectAlert(
                    id = "pulse:$id",
                    type = "pulse.$kind",
                    profile = card.str("profile"),
                    sessionId = card.str("chat_id") ?: card.str("session_id"),
                    durableSessionId = card.str("stored_session_id") ?: card.str("chat_id"),
                    sessionTitle = card.str("chat_title"),
                    title = title,
                    body = body,
                    collapseId = "direct-pulse-$id",
                    isPrivatePulse = isPrivate,
                )
            }
            return alerts
        }

        /**
         * Parses `GET /api/profiles/sessions` into recent visible chat snapshots
         * belonging to [profile]. Pure function for JVM tests.
         */
        fun parseSessionSnapshots(response: JsonObject, profile: String): List<SessionActivityRow> {
            val sessions = response["sessions"] as? JsonArray ?: return emptyList()
            val expectedProfile = profile.trim()
            val rows = mutableListOf<SessionActivityRow>()
            sessions.forEach { element ->
                val row = element as? JsonObject ?: return@forEach
                val id = row.str("id") ?: return@forEach
                val owner = row.str("profile") ?: return@forEach
                if (!owner.equals(expectedProfile, ignoreCase = true)) return@forEach
                if (row.isTruthyFlag("archived") || row.isTruthyFlag("hidden")) return@forEach
                val source = row.str("source")?.lowercase()
                if (source != null && source in EXCLUDED_REPLY_SOURCES) return@forEach
                val messageCount = (row["message_count"] as? JsonPrimitive)?.let { it.intOrNull ?: it.doubleOrNull?.toInt() } ?: 0
                if (messageCount < 1) return@forEach
                val activity = (row["last_active"] as? JsonPrimitive)?.doubleOrNull
                    ?: (row["started_at"] as? JsonPrimitive)?.doubleOrNull
                    ?: return@forEach
                if (!activity.isFinite() || activity < 0.0) return@forEach
                rows += SessionActivityRow(
                    id = id,
                    title = row.str("title"),
                    activitySeconds = activity,
                    messageCount = messageCount,
                )
            }
            return rows
        }

        /**
         * Parses `POST /api/plugins/conduit_push/sessions/latest-preview`:
         * per session id, its newest visible message (`role`, `text`, `at`).
         */
        fun parseLatestPreviews(response: JsonObject): Map<String, LatestPreviewRow> {
            val sessions = response["sessions"] as? JsonObject ?: return emptyMap()
            val found = mutableMapOf<String, LatestPreviewRow>()
            sessions.forEach { (id, element) ->
                val row = element as? JsonObject ?: return@forEach
                val role = row.str("role")?.lowercase() ?: return@forEach
                val at = (row["at"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() && it >= 0.0 }
                found[id] = LatestPreviewRow(
                    role = role,
                    text = row.str("text"),
                    atSeconds = at,
                )
            }
            return found
        }

        /** Parses `GET /api/plugins/conduit_push/notifications/quiet-turns`. */
        fun parseQuietTurn(response: JsonObject): QuietTurnDecision? {
            val turn = response["turn"] as? JsonObject ?: return null
            val quiet = (turn["quiet"] as? JsonPrimitive)?.booleanOrNull ?: return null
            return QuietTurnDecision(quiet = quiet, place = turn.str("place"))
        }

        /** Parses `GET /api/plugins/conduit_push/notifications/muted-chats` into muted session IDs. */
        fun parseMutedSessionIds(response: JsonObject): Set<String> {
            val chats = response["chats"] as? JsonArray ?: return emptySet()
            val ids = mutableSetOf<String>()
            chats.forEach { element ->
                val row = element as? JsonObject ?: return@forEach
                (row["session_ids"] as? JsonArray)?.forEach { item ->
                    (item as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let(ids::add)
                }
                row.str("session_id")?.let(ids::add)
            }
            return ids
        }

        internal fun isNewAssistantReply(preview: LatestPreviewRow?, cursorSeconds: Double): Boolean {
            if (preview == null || preview.role != "assistant") return false
            val at = preview.atSeconds ?: return true
            return at > cursorSeconds
        }

        internal fun sessionReplyAlertId(profile: String, sessionId: String, stampSeconds: Double): String {
            val stampMs = Math.round(stampSeconds * 1000.0)
            return "sessionreply:$profile:$sessionId:$stampMs"
        }

        internal fun sessionReplyAlert(
            session: SessionActivityRow,
            preview: LatestPreviewRow,
            profile: String,
            place: String?,
        ): DirectAlert {
            val stampSeconds = preview.atSeconds ?: session.activitySeconds
            return DirectAlert(
                id = sessionReplyAlertId(profile, session.id, stampSeconds),
                type = "response.ready",
                profile = profile,
                sessionId = session.id,
                durableSessionId = session.id,
                sessionTitle = session.title,
                title = session.title,
                body = preview.text,
                collapseId = "direct-reply-$profile-${session.id}",
                place = place,
            )
        }

        private fun firstSessionId(row: JsonObject): String? =
            allSessionIds(row).firstOrNull() ?: row.str("stored_session_id") ?: row.str("session_id")

        /** All of the row's `session_ids` (trimmed, non-empty, de-duplicated, capped), in the host's order. */
        private fun allSessionIds(row: JsonObject): List<String> =
            (row["session_ids"] as? JsonArray).orEmpty()
                .mapNotNull {
                    (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull?.trim()?.takeIf { id -> id.isNotEmpty() }
                }
                .distinct()
                .take(TapChat.MAX_CANDIDATES)

        private fun JsonObject.str(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

        private fun JsonObject.scalarText(key: String): String? =
            (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

        private fun JsonObject.isTruthyFlag(key: String): Boolean {
            val prim = this[key] as? JsonPrimitive ?: return false
            prim.booleanOrNull?.let { return it }
            prim.intOrNull?.let { return it != 0 }
            return false
        }

        private fun JsonObject.isNullOrAbsent(key: String): Boolean {
            val value = this[key] ?: return true
            return value is JsonNull
        }
    }
}
