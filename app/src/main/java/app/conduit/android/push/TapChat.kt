package app.conduit.android.push

import app.conduit.android.net.RpcError
import kotlinx.coroutines.CancellationException

/**
 * The chat a notification's tap opens (issue #145). A wait can name its chat
 * by more than one id, and a workstream's approval names first an id
 * `session.resume` doesn't find (`not_found`), which opened an empty chat
 * with nowhere to answer. The first id that resumes wins. Any other failure
 * (offline, signed out) keeps the tap's own id, so the chat screen shows
 * that error as before.
 */
object TapChat {

    suspend fun resolve(tap: PushTap, resume: suspend (String) -> Unit): String {
        if (tap.alternateSessionIds.isEmpty()) return tap.sessionId
        for (candidate in (listOf(tap.sessionId) + tap.alternateSessionIds).distinct()) {
            try {
                resume(candidate)
                return candidate
            } catch (e: CancellationException) {
                throw e
            } catch (e: RpcError) {
                if (!isNotFound(e)) return tap.sessionId
            } catch (e: Exception) {
                return tap.sessionId
            }
        }
        return tap.sessionId
    }

    /** `session.resume`'s refusal of an id it has no chat for. */
    internal fun isNotFound(error: RpcError): Boolean {
        val message = error.message.trim()
        return message == "not_found" ||
            message.contains("not found", ignoreCase = true) ||
            message.contains("not_found")
    }
}
