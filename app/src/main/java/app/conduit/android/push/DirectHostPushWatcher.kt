package app.conduit.android.push

import app.conduit.android.data.tr
import app.conduit.android.net.DashboardHttpException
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
import kotlinx.serialization.json.contentOrNull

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
)

/**
 * Day-1 zero-config Direct Connection watcher.
 *
 * Polls `/api/plugins/conduit_push/waiting` (profile-scoped) and
 * `/api/plugins/conduit_push/pulse/feed` (root-scoped) over the existing
 * authenticated [DashboardRequest] pipeline, deduplicates items through
 * [DirectPollMemory] so the same approval, question, reply, or Pulse card
 * never notifies twice, and dispatches alerts to [onAlert] ([PushNotifier]).
 *
 * Older hosts returning HTTP 404/405/501 on either endpoint are backed off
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
) {
    private val pollMutex = Mutex()
    private val loopLock = Any()

    @Volatile
    private var loopJob: Job? = null

    @Volatile
    private var consecutiveFailures: Int = 0

    @Volatile
    private var waitingUnsupportedUntilMs: Long = 0L

    @Volatile
    private var pulseUnsupportedUntilMs: Long = 0L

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
    }

    /**
     * Runs one sweep of `/waiting` and `/pulse/feed`, returning the number of
     * newly announced alerts. Safe to call from both foreground loops and
     * [DirectPushJobService].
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
        const val PULSE_FEED_PATH = "/api/plugins/conduit_push/pulse/feed"
        const val DEFAULT_PROFILE = "default"
        const val DEFAULT_POLL_INTERVAL_MS = 20_000L
        const val MAX_BACKOFF_MS = 5L * 60L * 1000L
        const val UNSUPPORTED_BACKOFF_MS = 10L * 60L * 1000L
        private const val MAX_BACKOFF_SHIFT = 4
        private val UNSUPPORTED_HTTP_STATUSES = setOf(404, 405, 501)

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
                    kind == "reply" || kind == "response" || kind == "response.ready" -> "response.ready"
                    else -> return@forEach
                }
                val sessionId = firstSessionId(row)
                val durableId = row.str("stored_session_id") ?: row.str("session_key")
                val title = row.str("title")
                val body = row.str("summary") ?: row.str("body") ?: row.str("text")
                alerts += DirectAlert(
                    id = "wait:$profile:$id",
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

        private fun firstSessionId(row: JsonObject): String? {
            val fromArray = (row["session_ids"] as? JsonArray)
                ?.firstOrNull()
                ?.let { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                ?.takeIf { it.isNotEmpty() }
            return fromArray ?: row.str("stored_session_id") ?: row.str("session_id")
        }

        private fun JsonObject.str(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

        private fun JsonObject.scalarText(key: String): String? =
            (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

        private fun JsonObject.isNullOrAbsent(key: String): Boolean {
            val value = this[key] ?: return true
            return value is JsonNull
        }
    }
}
