package app.conduit.android.push

import app.conduit.android.net.DashboardHttpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Reports the chat currently on screen to `PUT /api/plugins/conduit_push/notifications/on-screen`
 * (Android port of iOS `AppState+ChatOnScreen.swift`), renewing every [RENEW_INTERVAL_MS]
 * while open and releasing (`hold_s = 0`) when the user leaves the chat or backgrounds Conduit.
 *
 * Serializes network writes with [sendMutex] so a release can never race ahead
 * of or overtake a newer hold. Older hosts returning 404/405/501 back off quietly.
 */
class ChatOnScreenSync(
    private val dashboard: DashboardRequest,
    private val isSignedIn: () -> Boolean,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val sendMutex = Mutex()
    private var holdJob: Job? = null
    private var currentProfile: String? = null
    private var currentSessionIds: List<String> = emptyList()
    private var generation: Long = 0L

    @Volatile
    private var unsupportedUntilMs: Long = 0L

    /** Starts/updates the on-screen hold for [sessionIds] in [profile]. */
    fun show(profile: String?, sessionIds: Collection<String>) {
        val clean = sessionIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_SESSION_IDS)
        if (clean.isEmpty()) {
            clear()
            return
        }
        val targetProfile = profile?.trim()?.ifEmpty { null } ?: DirectHostPushWatcher.DEFAULT_PROFILE
        synchronized(lock) {
            if (currentProfile == targetProfile && currentSessionIds == clean && holdJob?.isActive == true) {
                return
            }
            holdJob?.cancel()
            generation += 1L
            val gen = generation
            currentProfile = targetProfile
            currentSessionIds = clean
            holdJob = scope.launch {
                while (isActive) {
                    sendHold(targetProfile, clean, HOLD_SECONDS, expectedGeneration = gen)
                    delay(RENEW_INTERVAL_MS)
                }
            }
        }
    }

    /** Releases the current on-screen hold (`hold_s = 0`). */
    fun clear() {
        val releaseProfile: String
        val releaseIds: List<String>
        val gen: Long
        synchronized(lock) {
            holdJob?.cancel()
            holdJob = null
            releaseProfile = currentProfile ?: return
            releaseIds = currentSessionIds
            currentProfile = null
            currentSessionIds = emptyList()
            generation += 1L
            gen = generation
        }
        if (releaseIds.isNotEmpty()) {
            scope.launch {
                sendHold(releaseProfile, releaseIds, 0, expectedGeneration = gen)
            }
        }
    }

    /** Clears endpoint backoff and any active hold (e.g. on dashboard switch or sign-out). */
    fun resetForDashboardChange() {
        unsupportedUntilMs = 0L
        synchronized(lock) {
            holdJob?.cancel()
            holdJob = null
            currentProfile = null
            currentSessionIds = emptyList()
            generation += 1L
        }
    }

    private suspend fun sendHold(
        profile: String,
        sessionIds: List<String>,
        holdSeconds: Int,
        expectedGeneration: Long,
    ) = sendMutex.withLock {
        if (synchronized(lock) { generation != expectedGeneration }) return@withLock
        if (!isSignedIn()) return@withLock
        val nowMs = clock()
        if (nowMs < unsupportedUntilMs) return@withLock
        val body = buildJsonObject {
            put("device", DEVICE_KIND)
            put("session_ids", buildJsonArray { sessionIds.forEach { add(JsonPrimitive(it)) } })
            put("hold_s", holdSeconds)
        }
        try {
            dashboard.request("PUT", ON_SCREEN_PATH, profile, emptyList(), body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DashboardHttpException) {
            if (e.status in UNSUPPORTED_STATUSES) {
                unsupportedUntilMs = nowMs + UNSUPPORTED_BACKOFF_MS
            }
        } catch (_: Throwable) {
            // Best effort: local VisibleChat suppression still guards this phone.
        }
    }

    companion object {
        const val ON_SCREEN_PATH = "/api/plugins/conduit_push/notifications/on-screen"
        private const val DEVICE_KIND = "android"
        private const val HOLD_SECONDS = 90
        private const val RENEW_INTERVAL_MS = 30_000L
        private const val UNSUPPORTED_BACKOFF_MS = 10L * 60L * 1000L
        private const val MAX_SESSION_IDS = 16
        private val UNSUPPORTED_STATUSES = setOf(404, 405, 501)
    }
}
