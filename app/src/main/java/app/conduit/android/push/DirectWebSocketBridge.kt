package app.conduit.android.push

import app.conduit.android.proto.StreamEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Bridges live Hermes Gateway WebSocket [StreamEvent]s into instant (<1s)
 * Direct Connection alerts and immediate watcher sweeps while Direct
 * notifications are armed (including when backgrounded inside
 * [DirectNotificationService]).
 *
 * Shares dedupe keys with [DirectHostPushWatcher] so a live WS approval or
 * clarify prompt never double-notifies on the subsequent `/waiting` sweep.
 */
class DirectWebSocketBridge(
    private val events: Flow<StreamEvent>,
    private val activeProfile: () -> String,
    private val readProfileName: (String) -> String? = { null },
    private val isEnabled: () -> Boolean,
    private val memory: DirectPollMemory,
    private val memoryScope: () -> String = { "" },
    private val onAlert: (DirectAlert) -> Unit,
    private val onTriggerSweep: (String) -> Unit,
) {
    private val lock = Any()

    @Volatile
    private var collectJob: Job? = null

    fun start(scope: CoroutineScope) {
        synchronized(lock) {
            if (collectJob?.isActive == true) return
            collectJob = scope.launch {
                events.collect { event ->
                    if (!isEnabled()) return@collect
                    try {
                        handleEvent(event)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        // One malformed event must never kill the live bridge.
                    }
                }
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            collectJob?.cancel()
            collectJob = null
        }
    }

    private fun scopedKey(raw: String): String {
        val scope = memoryScope().trim()
        return if (scope.isEmpty()) raw else "$scope|$raw"
    }

    internal fun handleEvent(event: StreamEvent) {
        val profile = activeProfile().trim().ifEmpty { DirectHostPushWatcher.DEFAULT_PROFILE }
        val profileName = readProfileName(profile)
        when (event) {
            is StreamEvent.ApprovalRequest -> {
                val approval = event.approval
                val sessionId = approval.sessionId.trim().ifEmpty { event.sessionId.trim() }
                val key = approval.requestId.trim().ifEmpty {
                    "${sessionId}:${NotificationActions.commandSHA(approval.command).take(16)}"
                }
                val waitKey = scopedKey("wait:$profile:$key")
                val wsKey = scopedKey("wsapproval:$profile:$key")
                if (memory.hasSeen(waitKey) || !memory.claim(wsKey)) return
                memory.claim(waitKey)
                val rawCommand = approval.command.takeIf { it.isNotBlank() }
                val decision = buildJsonObject {
                    put("kind", "approval")
                    put("session_key", sessionId)
                    approval.description?.let { put("description", it) }
                    put("push_answers", true)
                    if (rawCommand != null) {
                        put("command", rawCommand)
                        put("command_sha", NotificationActions.commandSHA(rawCommand))
                    }
                }
                onAlert(
                    DirectAlert(
                        id = "wait:$profile:$key",
                        type = "approval.needed",
                        profile = profile,
                        profileName = profileName,
                        sessionId = sessionId.takeIf { it.isNotEmpty() },
                        durableSessionId = sessionId.takeIf { it.isNotEmpty() },
                        body = approval.description,
                        command = rawCommand,
                        decision = decision,
                        collapseId = "direct-wait-$profile-$key",
                    ),
                )
            }
            is StreamEvent.ClarifyRequest -> {
                val clarify = event.activity
                val sessionId = event.sessionId.trim().takeIf { it.isNotEmpty() }
                val key = clarify.requestId.trim().ifEmpty { sessionId ?: "clarify" }
                val waitKey = scopedKey("wait:$profile:$key")
                val askedKey = scopedKey("asked:$profile:$key")
                val wsKey = scopedKey("wsclarify:$profile:$key")
                if (memory.hasSeen(waitKey) || memory.hasSeen(askedKey) || !memory.claim(wsKey)) return
                memory.claim(waitKey)
                memory.claim(askedKey)
                onAlert(
                    DirectAlert(
                        id = "wait:$profile:$key",
                        type = "input.needed",
                        profile = profile,
                        profileName = profileName,
                        sessionId = sessionId,
                        durableSessionId = sessionId,
                        body = clarify.displayQuestion,
                        collapseId = "direct-wait-$profile-$key",
                    ),
                )
            }
            is StreamEvent.Error -> {
                val sessionId = event.sessionId.trim().takeIf { it.isNotEmpty() } ?: return
                val message = event.message.trim().takeIf { it.isNotEmpty() }
                val digest = NotificationActions.commandSHA("$sessionId:${message.orEmpty()}").take(16)
                val alertId = "wserror:$profile:$digest"
                if (!memory.claim(scopedKey(alertId))) return
                onAlert(
                    DirectAlert(
                        id = alertId,
                        type = "turn.failed",
                        profile = profile,
                        profileName = profileName,
                        sessionId = sessionId,
                        durableSessionId = sessionId,
                        body = message,
                        collapseId = "direct-error-$profile-$sessionId",
                    ),
                )
            }
            is StreamEvent.MessageComplete -> {
                // Skip sweeping if the user is already reading this exact chat on screen.
                if (VisibleChat.matches(sessionId = event.sessionId, storedSessionId = null, profile = profile)) {
                    return
                }
                // Trigger an immediate active-profile sweep so mute/quiet-turn/Bot-Chat
                // filtering runs within <1s without sweeping unrelated profiles.
                onTriggerSweep(profile)
            }
            else -> Unit
        }
    }
}
