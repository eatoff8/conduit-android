package app.conduit.android.net

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Pure helpers for the interactive Cloudflare Access (edge) sign-in
 * (#124): harvesting the `CF_Authorization` cookie(s) a completed Access
 * login in the WebView set for the dashboard host, and merging them into
 * requests afterwards. No Android framework, no logging: cookie values are
 * session credentials and never leave these functions except as the header
 * the interceptor sends to the cookie's own origin.
 */
object CloudflareAccessCookies {

    private val AUTHORIZATION_NAME = Regex("(?i)^CF_Authorization(_\\d{3})?$")

    /** True for `CF_Authorization` and its chunked `CF_Authorization_001`… forms. */
    fun isAuthorizationName(name: String): Boolean = AUTHORIZATION_NAME.matches(name.trim())

    /**
     * Parses a `Cookie` header value into (name, value) pairs, defensively:
     * segments without `=`, blank names or values, and names/values carrying
     * whitespace or control characters are dropped. A later pair replaces an
     * earlier one of the same name. Surrounding quotes on a value are removed.
     */
    fun parse(header: String?): List<Pair<String, String>> {
        if (header.isNullOrBlank()) return emptyList()
        val byName = LinkedHashMap<String, String>()
        for (segment in header.split(';')) {
            val eq = segment.indexOf('=')
            if (eq < 0) continue
            val name = segment.substring(0, eq).trim()
            var value = segment.substring(eq + 1).trim()
            if (name.isEmpty() || value.isEmpty()) continue
            if (name.any { it.isWhitespace() || it.isISOControl() }) continue
            if (value.length >= 2 && value.first() == '"' && value.last() == '"') {
                value = value.substring(1, value.length - 1)
            }
            if (value.isEmpty() || value.any { it.isWhitespace() || it.isISOControl() }) continue
            byName[name] = value
        }
        return byName.entries.map { it.key to it.value }
    }

    /** The `CF_Authorization`(+chunk) pairs of a parsed header, in order. */
    fun authorizationPairs(header: String?): List<Pair<String, String>> =
        parse(header).filter { isAuthorizationName(it.first) }

    /** `name=value; name=value` for [pairs], or "" when there are none. */
    fun headerValue(pairs: List<Pair<String, String>>): String =
        pairs.joinToString("; ") { "${it.first}=${it.second}" }

    /**
     * The sanitized `CF_Authorization` header in [raw] (a CookieManager value
     * for the dashboard host), or "" when it holds no usable Access cookie.
     * Everything else — dashboard session cookies included — is ignored.
     */
    fun sanitize(raw: String?): String = headerValue(authorizationPairs(raw))

    /**
     * [existing] (a request's Cookie header, possibly "") with the stored
     * Access cookies merged in: the caller's own cookies are preserved, any
     * stale `CF_Authorization` pair of theirs is replaced by the stored one,
     * and no pair is ever duplicated.
     */
    fun merge(existing: String?, cfCookieHeader: String): String {
        val cf = authorizationPairs(cfCookieHeader)
        if (cf.isEmpty()) return headerValue(parse(existing))
        val kept = parse(existing).filter { !isAuthorizationName(it.first) }
        return headerValue(kept + cf)
    }

    /**
     * The URL whose CookieManager cookies are the harvest source: the
     * dashboard's exact origin (scheme/host/effective port), path prefix left
     * out. Querying it can only ever return cookies for that host.
     */
    fun cookieUrlFor(baseUrl: String): String? = originOf(baseUrl)?.let { "$it/" }

    /**
     * True when a WebView navigation landing on [url] means the Access login
     * finished: the URL is back on the dashboard's own origin (exact scheme,
     * host and port) and outside the `/cdn-cgi/access/…` login paths.
     */
    fun isCompleteLoginReturn(url: String, baseUrl: String): Boolean {
        val target = url.toHttpUrlOrNull() ?: return false
        val dashboard = dashboardUrl(baseUrl) ?: return false
        if (target.scheme != dashboard.scheme || target.host != dashboard.host ||
            target.port != dashboard.port
        ) {
            return false
        }
        return !target.encodedPath.startsWith("/cdn-cgi/access/")
    }

    private fun dashboardUrl(baseUrl: String): HttpUrl? = runCatching {
        DashboardUrl.normalize(baseUrl).toHttpUrlOrNull()
    }.getOrNull()
}
