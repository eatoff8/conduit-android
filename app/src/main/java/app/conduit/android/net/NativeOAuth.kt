package app.conduit.android.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** The identity provider did not complete browser sign-in (`error` came back). */
class BrowserSignInRejectedException(val error: String) : Exception(error)

/**
 * Hermes' brokered native sign-in (RFC 8252), the Android port of iOS'
 * `NativeOAuthFlow`: PKCE pair generation, the authorize URL, and the
 * loopback callback contract. Pure JVM so the parsing is unit-testable.
 *
 * Hermes accepts only a loopback `redirect_uri`
 * (`http://127.0.0.1:<port>/callback`); a custom app scheme is rejected by
 * its broker validation, so the code arrives on [LoopbackCallbackServer].
 */
object NativeOAuthFlow {
    data class PkcePair(val verifier: String, val challenge: String)

    sealed interface CallbackParse {
        data class Code(val code: String) : CallbackParse
        data class Rejected(val error: String) : CallbackParse
        object StateMismatch : CallbackParse
        object Malformed : CallbackParse
        object MethodNotAllowed : CallbackParse
    }

    private val PROVIDER_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")

    fun base64Url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun randomUrlSafe(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        SecureRandom().nextBytes(bytes)
        return base64Url(bytes)
    }

    fun pkceChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(StandardCharsets.US_ASCII))
        return base64Url(digest)
    }

    fun generatePkce(): PkcePair {
        val verifier = randomUrlSafe(32)
        return PkcePair(verifier, pkceChallenge(verifier))
    }

    fun randomState(): String = randomUrlSafe(24)

    fun redirectUri(port: Int): String {
        require(port in 1..65535) { "loopback port out of range" }
        return "http://127.0.0.1:$port/callback"
    }

    /**
     * `{base}/auth/native/authorize` with the PKCE challenge. [provider] is
     * only ever a name Hermes discovery itself returned, and only in the
     * charset Hermes provider names use; anything else is omitted and
     * Hermes shows its own provider choice instead.
     */
    fun authorizeUrl(
        baseUrl: String,
        challenge: String,
        redirectUri: String,
        state: String,
        provider: String? = null,
    ): String {
        val builder = DashboardUrl.endpoint(baseUrl, "/auth/native/authorize").newBuilder()
            .addQueryParameter("code_challenge", challenge)
            .addQueryParameter("code_challenge_method", "S256")
            .addQueryParameter("redirect_uri", redirectUri)
            .addQueryParameter("state", state)
        if (provider != null && PROVIDER_NAME.matches(provider)) {
            builder.addQueryParameter("provider", provider)
        }
        return builder.build().toString()
    }

    /**
     * Parses a loopback callback request target (`/callback?code=…&state=…`),
     * mirroring iOS `NativeOAuthFlow.callbackCode`: exact path, no duplicate
     * parameters, state compared in constant time, `error` ⇒ rejected.
     */
    fun parseCallback(target: String, expectedState: String, expectedPort: Int): CallbackParse {
        val uri = try {
            URI("http://127.0.0.1:$expectedPort$target")
        } catch (e: Exception) {
            return CallbackParse.Malformed
        }
        if (uri.path != "/callback") return CallbackParse.Malformed
        val values = LinkedHashMap<String, String>()
        val rawQuery = uri.rawQuery ?: return CallbackParse.StateMismatch
        for (pair in rawQuery.split("&")) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val name = urlDecode(if (eq >= 0) pair.substring(0, eq) else pair) ?: return CallbackParse.Malformed
            val value = urlDecode(if (eq >= 0) pair.substring(eq + 1) else "") ?: return CallbackParse.Malformed
            if (values.put(name, value) != null) return CallbackParse.Malformed
        }
        val state = values["state"]
        val stateOk = state != null && MessageDigest.isEqual(
            state.toByteArray(StandardCharsets.UTF_8),
            expectedState.toByteArray(StandardCharsets.UTF_8),
        )
        if (!stateOk) return CallbackParse.StateMismatch
        val error = values["error"]
        if (!error.isNullOrEmpty()) return CallbackParse.Rejected(error)
        val code = values["code"]
        if (code.isNullOrEmpty()) return CallbackParse.Malformed
        return CallbackParse.Code(code)
    }

    private fun urlDecode(value: String): String? =
        try {
            URLDecoder.decode(value, StandardCharsets.UTF_8.name())
        } catch (e: Exception) {
            null
        }
}

/**
 * One-shot HTTP listener on the phone's own loopback interface, receiving
 * the browser's redirect from Hermes' native broker. Binds only
 * `127.0.0.1` on an ephemeral port. A callback whose state does not match
 * (another local process probing the port) is turned away and listening
 * continues, as on iOS.
 */
class LoopbackCallbackServer(private val expectedState: String) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverSocket: ServerSocket? = null
    private val result = kotlinx.coroutines.CompletableDeferred<String>()

    @Volatile private var terminal = false

    /** Binds and starts accepting; returns the ephemeral loopback port. */
    fun start(): Int {
        val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        serverSocket = socket
        scope.launch { acceptLoop(socket) }
        return socket.localPort
    }

    /** The gateway code from Hermes' redirect, once it arrives. */
    suspend fun awaitCode(): String = result.await()

    /** Ends the wait (cancel / timeout cleanup); safe to call repeatedly. */
    fun stop() {
        if (!terminal) {
            terminal = true
            result.completeExceptionally(CancellationException("browser sign-in stopped"))
        }
        closeSocket()
        scope.cancel()
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!terminal) {
            val connection = try {
                socket.accept()
            } catch (e: IOException) {
                return
            }
            scope.launch { handle(connection) }
        }
    }

    private fun handle(connection: Socket) {
        connection.use { conn ->
            val port = conn.localPort
            val requestLine = try {
                conn.soTimeout = REQUEST_READ_TIMEOUT_MS
                readRequestLine(conn)
            } catch (e: IOException) {
                null
            } ?: return
            val parts = requestLine.split(" ").filter { it.isNotEmpty() }
            if (parts.size != 3) {
                writeResponse(conn, 400, "Bad Request", "The sign-in response was invalid.")
                return
            }
            if (parts[0] != "GET") {
                writeResponse(conn, 405, "Method Not Allowed", "Only GET callbacks are accepted.")
                return
            }
            when (val parsed = NativeOAuthFlow.parseCallback(parts[1], expectedState, port)) {
                is NativeOAuthFlow.CallbackParse.Code -> {
                    writeResponse(
                        conn, 200, "OK",
                        "Signed in to Hermes. You can close this window and return to Conduit.",
                    )
                    finish { it.complete(parsed.code) }
                }
                is NativeOAuthFlow.CallbackParse.Rejected -> {
                    writeResponse(conn, 400, "Bad Request", "Sign-in was not completed. You can return to Conduit.")
                    finish { it.completeExceptionally(BrowserSignInRejectedException(parsed.error)) }
                }
                NativeOAuthFlow.CallbackParse.StateMismatch -> writeResponse(
                    conn, 400, "Bad Request", "The sign-in response failed its security check.",
                )
                NativeOAuthFlow.CallbackParse.MethodNotAllowed -> writeResponse(
                    conn, 405, "Method Not Allowed", "Only GET callbacks are accepted.",
                )
                NativeOAuthFlow.CallbackParse.Malformed -> writeResponse(
                    conn, 400, "Bad Request", "The sign-in response was invalid.",
                )
            }
        }
    }

    private fun readRequestLine(conn: Socket): String? {
        val input = conn.getInputStream()
        val buffer = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(1024)
        while (buffer.size() <= MAX_REQUEST_BYTES) {
            val read = input.read(chunk)
            if (read < 0) break
            buffer.write(chunk, 0, read)
            val text = buffer.toString(StandardCharsets.ISO_8859_1.name())
            val end = text.indexOf("\r\n\r\n")
            if (end >= 0) return text.substring(0, end).lineSequence().firstOrNull()
        }
        return null
    }

    private fun writeResponse(conn: Socket, status: Int, reason: String, message: String) {
        try {
            val escaped = message
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
            val body =
                "<!doctype html><meta charset=\"utf-8\"><title>Hermes sign-in</title>" +
                    "<body style=\"font:15px system-ui;margin:3rem;text-align:center\"><p>$escaped</p>"
            val head = "HTTP/1.1 $status $reason\r\n" +
                "Content-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: ${body.toByteArray(StandardCharsets.UTF_8).size}\r\n" +
                "Connection: close\r\nCache-Control: no-store\r\n\r\n"
            conn.getOutputStream().use { out ->
                out.write(head.toByteArray(StandardCharsets.US_ASCII))
                out.write(body.toByteArray(StandardCharsets.UTF_8))
                out.flush()
            }
        } catch (e: IOException) {
            // The phone's own loopback page vanished; the code (if any) was
            // already decided from the request, and the flow result stands.
        }
    }

    private fun finish(complete: (kotlinx.coroutines.CompletableDeferred<String>) -> Boolean) {
        if (terminal) return
        terminal = true
        complete(result)
        closeSocket()
    }

    private fun closeSocket() {
        try {
            serverSocket?.close()
        } catch (e: IOException) {
            // Already closed.
        }
        serverSocket = null
    }

    private companion object {
        const val REQUEST_READ_TIMEOUT_MS = 5_000
        const val MAX_REQUEST_BYTES = 16 * 1024
    }
}
