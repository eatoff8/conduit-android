package app.conduit.android.net

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64

class NativeOAuthTest {

    @Test
    fun `pkce challenge is the base64url sha256 of the verifier`() {
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val expected = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        assertEquals(expected, NativeOAuthFlow.pkceChallenge(verifier))
        assertEquals(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            NativeOAuthFlow.pkceChallenge(verifier),
        )
    }

    @Test
    fun `generated pkce pair is url safe and unpadded`() {
        val pair = NativeOAuthFlow.generatePkce()
        assertEquals(43, pair.verifier.length)
        assertFalse(pair.verifier.any { it == '+' || it == '/' || it == '=' })
        assertFalse(pair.challenge.any { it == '+' || it == '/' || it == '=' })
        assertEquals(pair.challenge, NativeOAuthFlow.pkceChallenge(pair.verifier))
    }

    @Test
    fun `authorize url carries challenge state redirect and pinned provider`() {
        val url = NativeOAuthFlow.authorizeUrl(
            baseUrl = "https://hermes.example.com",
            challenge = "challenge-value",
            redirectUri = "http://127.0.0.1:53123/callback",
            state = "state-value",
            provider = "self-hosted",
        )
        assertTrue(url.startsWith("https://hermes.example.com/auth/native/authorize?"))
        assertTrue(url.contains("code_challenge=challenge-value"))
        assertTrue(url.contains("code_challenge_method=S256"))
        assertTrue(url.contains("state=state-value"))
        assertTrue(url.contains("provider=self-hosted"))
        // OkHttp percent-encodes the redirect_uri value in the raw URL, so
        // assert on the decoded query parameter a server would read.
        assertEquals(
            "http://127.0.0.1:53123/callback",
            url.toHttpUrl().queryParameter("redirect_uri"),
        )
    }

    @Test
    fun `authorize url omits a provider name outside the provider charset`() {
        val url = NativeOAuthFlow.authorizeUrl(
            baseUrl = "https://hermes.example.com",
            challenge = "c",
            redirectUri = "http://127.0.0.1:1/callback",
            state = "s",
            provider = "evil/example?x=1",
        )
        assertFalse(url.contains("provider="))
        assertTrue(url.startsWith("https://hermes.example.com/auth/native/authorize?"))
    }

    @Test
    fun `authorize url respects a path mounted dashboard`() {
        val url = NativeOAuthFlow.authorizeUrl(
            baseUrl = "https://example.com/hermes",
            challenge = "c",
            redirectUri = "http://127.0.0.1:9/callback",
            state = "s",
        )
        assertTrue(url.startsWith("https://example.com/hermes/auth/native/authorize?"))
    }

    @Test
    fun `callback parse accepts the gateway code`() {
        val parsed = NativeOAuthFlow.parseCallback("/callback?code=abc-123&state=s1", "s1", 8080)
        assertEquals(NativeOAuthFlow.CallbackParse.Code("abc-123"), parsed)
    }

    @Test
    fun `callback parse reports the provider error`() {
        val parsed = NativeOAuthFlow.parseCallback(
            "/callback?error=access_denied&state=s1",
            "s1",
            8080,
        )
        assertEquals(NativeOAuthFlow.CallbackParse.Rejected("access_denied"), parsed)
    }

    @Test
    fun `callback parse rejects a wrong or missing state`() {
        assertEquals(
            NativeOAuthFlow.CallbackParse.StateMismatch,
            NativeOAuthFlow.parseCallback("/callback?code=x&state=other", "s1", 8080),
        )
        assertEquals(
            NativeOAuthFlow.CallbackParse.StateMismatch,
            NativeOAuthFlow.parseCallback("/callback?code=x", "s1", 8080),
        )
    }

    @Test
    fun `callback parse rejects wrong path duplicates and missing code`() {
        assertEquals(
            NativeOAuthFlow.CallbackParse.Malformed,
            NativeOAuthFlow.parseCallback("/other?code=x&state=s1", "s1", 8080),
        )
        assertEquals(
            NativeOAuthFlow.CallbackParse.Malformed,
            NativeOAuthFlow.parseCallback("/callback?code=a&code=b&state=s1", "s1", 8080),
        )
        assertEquals(
            NativeOAuthFlow.CallbackParse.Malformed,
            NativeOAuthFlow.parseCallback("/callback?state=s1", "s1", 8080),
        )
        assertEquals(
            NativeOAuthFlow.CallbackParse.Malformed,
            NativeOAuthFlow.parseCallback("/callback?code=&state=s1", "s1", 8080),
        )
    }

    @Test
    fun `loopback server delivers the code and answers the browser`() = runBlocking {
        val server = LoopbackCallbackServer(expectedState = "state-1")
        val port = server.start()
        assertTrue(port in 1..65535)
        val awaiting = async { server.awaitCode() }
        try {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 2_000
                val request = "GET /callback?code=gw-code&state=state-1 HTTP/1.1\r\n" +
                    "Host: 127.0.0.1\r\n\r\n"
                socket.getOutputStream().write(request.toByteArray(StandardCharsets.US_ASCII))
                socket.getOutputStream().flush()
                val response = socket.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
                assertTrue(response.contains("200"))
                assertTrue(response.contains("close this window"))
            }
            assertEquals("gw-code", withTimeout(2_000) { awaiting.await() })
        } finally {
            server.stop()
        }
    }

    @Test
    fun `loopback server turns away a wrong state probe and keeps listening`() = runBlocking {
        val server = LoopbackCallbackServer(expectedState = "state-2")
        val port = server.start()
        val awaiting = async { server.awaitCode() }
        try {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 2_000
                val probe = "GET /callback?code=stolen&state=wrong HTTP/1.1\r\n" +
                    "Host: 127.0.0.1\r\n\r\n"
                socket.getOutputStream().write(probe.toByteArray(StandardCharsets.US_ASCII))
                socket.getOutputStream().flush()
                val response = socket.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
                assertTrue(response.contains("400"))
            }
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 2_000
                val real = "GET /callback?code=real-code&state=state-2 HTTP/1.1\r\n" +
                    "Host: 127.0.0.1\r\n\r\n"
                socket.getOutputStream().write(real.toByteArray(StandardCharsets.US_ASCII))
                socket.getOutputStream().flush()
                socket.getInputStream().readBytes()
            }
            assertEquals("real-code", withTimeout(2_000) { awaiting.await() })
        } finally {
            server.stop()
        }
    }
}
