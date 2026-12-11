package app.conduit.android.push

import app.conduit.android.net.RpcError
import kotlinx.coroutines.CancellationException

/**
 * Fallback chat-id resolution for notifications whose chat goes by more than
 * one id (issue #145). A workstream's approval names the hook's session key
 * first, which `session.resume` rejects with `not_found`; the chat opens with
 * the first candidate id that resumes. Any other failure (offline, socket
 * closed, auth, method not found) is rethrown without trying alternates, so
 * offline cold launches still reconnect and surface errors as before.
 */
object TapChat {

    /** Maximum total candidate ids (primary + alternates) probed for one tap. */
    const val MAX_CANDIDATES = 4

    /** JSON-RPC 2.0 "Method not found", which means the RPC itself is absent, not the session. */
    private const val JSONRPC_METHOD_NOT_FOUND = -32601

    /**
     * Cleans and bounds alternate session ids: trimmed, non-empty, distinct,
     * excluding [primary], and capped so primary + alternates never exceeds
     * [MAX_CANDIDATES].
     */
    fun sanitizeAlternates(primary: String, alternates: Iterable<String?>): List<String> {
        val primaryTrimmed = primary.trim()
        return alternates
            .asSequence()
            .filterNotNull()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != primaryTrimmed }
            .distinct()
            .take((MAX_CANDIDATES - 1).coerceAtLeast(0))
            .toList()
    }

    /**
     * Calls [resume] with [primary], falling back through sanitized [alternates]
     * only when `session.resume` refuses a candidate with `not_found`. Returns
     * the winning result directly so the caller does not resume twice.
     */
    suspend fun <T> resumeWithFallback(
        primary: String,
        alternates: List<String>,
        resume: suspend (String) -> T,
    ): T {
        val cleanAlternates = sanitizeAlternates(primary, alternates)
        if (cleanAlternates.isEmpty()) return resume(primary)
        val candidates = listOf(primary) + cleanAlternates
        var firstNotFound: RpcError? = null
        for (candidate in candidates) {
            try {
                return resume(candidate)
            } catch (e: CancellationException) {
                throw e
            } catch (e: RpcError) {
                if (!isNotFound(e)) throw e
                if (firstNotFound == null) firstNotFound = e
            }
        }
        throw firstNotFound!!
    }

    /** `session.resume`'s refusal of an id it has no chat for (excluding JSON-RPC method-not-found). */
    internal fun isNotFound(error: RpcError): Boolean {
        if (error.code == JSONRPC_METHOD_NOT_FOUND) return false
        val message = error.message.trim()
        if (message.contains("method not found", ignoreCase = true) ||
            message.contains("method_not_found", ignoreCase = true)
        ) {
            return false
        }
        return message.contains("not_found", ignoreCase = true) ||
            message.contains("not found", ignoreCase = true)
    }
}

/**
 * Holds a notification tap's alternate session ids until [app.conduit.android.ui.ChatViewModel]
 * is created for that route, mirroring [ChatReplyHandoff] without changing
 * [app.conduit.android.ui.ChatStoredRoute.PATTERN]. Bounded to prevent growth if
 * a route is reused (`launchSingleTop`) or never composed.
 */
object ChatAlternateIds {
    private const val MAX_ENTRIES = 16
    private val lock = Any()
    private val pending = LinkedHashMap<String, List<String>>()

    fun put(sessionId: String, alternates: List<String>) {
        val key = sessionId.trim()
        if (key.isEmpty()) return
        val clean = TapChat.sanitizeAlternates(key, alternates)
        if (clean.isEmpty()) return
        synchronized(lock) {
            pending.remove(key)
            pending[key] = clean
            while (pending.size > MAX_ENTRIES) {
                val oldest = pending.entries.iterator().next().key
                pending.remove(oldest)
            }
        }
    }

    fun take(sessionId: String): List<String> {
        val key = sessionId.trim()
        if (key.isEmpty()) return emptyList()
        return synchronized(lock) {
            pending.remove(key).orEmpty()
        }
    }

    /** Clears held alternates (tests). */
    internal fun clear() = synchronized(lock) { pending.clear() }
}
