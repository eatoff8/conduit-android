package app.conduit.android.net

import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The Cloudflare Access service token: the model, and the one interceptor both halves share. */
class CloudflareAccessTest {

    private val token = CloudflareAccessToken.of("https://dash.example.com", "id-123", "secret-456")!!

    private fun sent(request: Request, token: CloudflareAccessToken?): Request {
        val chain = RecordingChain(request)
        CloudflareAccessInterceptor { token }.intercept(chain)
        return chain.proceeded!!
    }

    // --- the model ---

    @Test
    fun `a blank client id or secret makes no token`() {
        assertNull(CloudflareAccessToken.of("https://dash.example.com", "", "secret"))
        assertNull(CloudflareAccessToken.of("https://dash.example.com", "id", "  "))
    }

    @Test
    fun `an unusable address makes no token`() {
        assertNull(CloudflareAccessToken.of("", "id", "secret"))
        assertNull(CloudflareAccessToken.of("ftp://dash.example.com", "id", "secret"))
    }

    @Test
    fun `a default port and an explicit one are the same origin`() {
        val bare = CloudflareAccessToken.of("https://Example.com/", "id", "secret")
        val explicit = CloudflareAccessToken.of("https://example.com:443", "id", "secret")
        assertEquals("https://example.com:443", bare?.origin)
        assertEquals(bare?.origin, explicit?.origin)
    }

    @Test
    fun `a path prefix is left out of the origin`() {
        assertEquals(
            "https://example.com:443",
            CloudflareAccessToken.of("https://example.com/hermes", "id", "secret")?.origin,
        )
    }

    // --- the interceptor ---

    @Test
    fun `both headers ride a request to the token's origin`() {
        val request = Request.Builder().url("https://dash.example.com/api/status").build()

        val out = sent(request, token)

        assertEquals("id-123", out.header("CF-Access-Client-Id"))
        assertEquals("secret-456", out.header("CF-Access-Client-Secret"))
    }

    @Test
    fun `a host mismatch passes untouched`() {
        val request = Request.Builder().url("https://other.example.com/api/status").build()

        val out = sent(request, token)

        assertNull(out.header("CF-Access-Client-Id"))
        assertNull(out.header("CF-Access-Client-Secret"))
    }

    @Test
    fun `a port mismatch passes untouched`() {
        val request = Request.Builder().url("https://dash.example.com:8443/api/status").build()

        val out = sent(request, token)

        assertNull(out.header("CF-Access-Client-Id"))
        assertNull(out.header("CF-Access-Client-Secret"))
    }

    @Test
    fun `a scheme mismatch passes untouched`() {
        val request = Request.Builder().url("http://dash.example.com/api/status").build()

        val out = sent(request, token)

        assertNull(out.header("CF-Access-Client-Id"))
        assertNull(out.header("CF-Access-Client-Secret"))
    }

    @Test
    fun `a match replaces headers a caller already set`() {
        val request = Request.Builder()
            .url("https://dash.example.com/api/status")
            .header("CF-Access-Client-Id", "stale-id")
            .header("CF-Access-Client-Secret", "stale-secret")
            .build()

        val out = sent(request, token)

        assertEquals(listOf("id-123"), out.headers("CF-Access-Client-Id"))
        assertEquals(listOf("secret-456"), out.headers("CF-Access-Client-Secret"))
    }

    @Test
    fun `no token passes the request untouched`() {
        val request = Request.Builder().url("https://dash.example.com/api/status").build()

        val out = sent(request, null)

        assertNull(out.header("CF-Access-Client-Id"))
        assertNull(out.header("CF-Access-Client-Secret"))
    }

    /** The minimum [Interceptor.Chain] the interceptor needs: remember what proceed() sees. */
    private class RecordingChain(private val request: Request) : Interceptor.Chain {
        var proceeded: Request? = null

        override fun request(): Request = request

        override fun proceed(request: Request): Response {
            proceeded = request
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .build()
        }

        override fun connection(): Connection? = null

        override fun call(): Call = throw UnsupportedOperationException("not used")

        override fun connectTimeoutMillis(): Int = 0

        override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this

        override fun readTimeoutMillis(): Int = 0

        override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this

        override fun writeTimeoutMillis(): Int = 0

        override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    }
}
