package app.conduit.android.net

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Response

/**
 * A Cloudflare Access service token (iOS `CloudflareAccessCredentials`): the
 * two headers Cloudflare's edge accepts for a dashboard behind a Tunnel and
 * an Access policy. An origin binds it to the dashboard it was entered for,
 * so a switch to another dashboard never sends it there (iOS stores the
 * origin beside the token, `KeychainHelper.loadCloudflareAccess`).
 */
data class CloudflareAccessToken(
    val origin: String,
    val clientId: String,
    val clientSecret: String,
) {
    companion object {
        /**
         * The token for [baseUrl]'s origin, or null when the id, the secret or
         * the address is unusable. [baseUrl] is normalized first, so
         * `https://x` and `https://x:443` have one origin (OkHttp's effective
         * port), and any path prefix is left out of it.
         */
        fun of(baseUrl: String, clientId: String, clientSecret: String): CloudflareAccessToken? {
            val id = clientId.trim()
            val secret = clientSecret.trim()
            if (id.isEmpty() || secret.isEmpty()) return null
            val origin = originOf(baseUrl) ?: return null
            return CloudflareAccessToken(origin, id, secret)
        }
    }
}

/** The `scheme://host:port` requests to [baseUrl] are sent to, or null when it isn't an HTTP(S) URL. */
internal fun originOf(baseUrl: String): String? = runCatching {
    originOf(DashboardUrl.normalize(baseUrl).toHttpUrl())
}.getOrNull()

private fun originOf(url: HttpUrl): String = "${url.scheme}://${url.host}:${url.port}"

/** The service token the shared client adds now: set on sign-in, cleared on sign-out. */
object CloudflareAccessHolder {
    @Volatile var current: CloudflareAccessToken? = null
}

/**
 * Adds the Access headers to every request to the token's own origin. The
 * shared client carries the login probe, the ticket fetch, REST and the
 * WebSocket handshake, so one interceptor covers them all (iOS adds the pair
 * per request instead). A request to any other origin passes untouched, and
 * the values are never logged.
 */
class CloudflareAccessInterceptor(private val token: () -> CloudflareAccessToken?) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val access = token() ?: return chain.proceed(chain.request())
        val request = chain.request()
        if (originOf(request.url) != access.origin) return chain.proceed(request)
        // header() replaces: a caller's own CF-Access headers never stack on these.
        return chain.proceed(
            request.newBuilder()
                .header("CF-Access-Client-Id", access.clientId)
                .header("CF-Access-Client-Secret", access.clientSecret)
                .build(),
        )
    }
}
