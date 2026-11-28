package eu.kanade.tachiyomi.network

import okhttp3.Cookie
import okhttp3.HttpUrl

/** Parses GET_COOKIE_INFO's native serialization, deliberately not raw HTTP Set-Cookie semantics. */
internal object AndroidNativeCookieInfo {
    fun collect(
        url: HttpUrl,
        lines: List<String>,
        cookies: MutableMap<CookieKey, SessionCookie>,
        declaredKeys: Set<CookieKey>? = null,
        ignoreUnrelatedNames: Boolean = true,
    ): Boolean {
        val limit = CookieLimits().maxCookies
        if (lines.size > limit) return false
        val declaredNames = declaredKeys?.takeIf { ignoreUnrelatedNames }?.mapTo(hashSetOf()) { it.name }
        for (line in lines) {
            if (declaredNames != null && isDifferentName(line, declaredNames)) continue
            val cookie = parse(url, line) ?: return false
            if (declaredKeys != null && cookie.key !in declaredKeys) continue
            val previous = cookies.put(cookie.key, cookie)
            if ((previous != null && previous != cookie) || cookies.size > limit) return false
        }
        return true
    }

    /** An unfamiliar serialization for a declared or ambiguous name still requires full validation. */
    private fun isDifferentName(line: String, declaredNames: Set<String>): Boolean {
        val pair = line.substringBefore(';')
        val name = pair.substringBefore('=', missingDelimiterValue = "").trim()
        return name.isNotEmpty() && name !in declaredNames
    }

    fun parse(url: HttpUrl, line: String): SessionCookie? {
        if (line.toByteArray().size > CookieLimits().maxCookieBytes) return null
        val attributes = line.split(';').drop(1).map { it.trim() }
        val names = attributes.map { it.substringBefore('=').lowercase() }
        if (names.size != names.toSet().size || names.any { it !in supportedAttributes }) return null
        if (attributes.any {
                val name = it.substringBefore('=').lowercase()
                if (name in setOf("secure", "httponly", "partitioned")) {
                    '=' in it
                } else {
                    '=' !in it || it.substringAfter('=').isEmpty()
                }
            }
        ) {
            return null
        }
        // GET_COOKIE_INFO has no partition key. Never guess or partially export a partitioned group.
        if ("partitioned" in names) return null
        val domain = attributes.singleOrNull { it.startsWith("domain=", true) }
            ?.substringAfter('=') ?: return null
        val path = attributes.singleOrNull { it.startsWith("path=", true) }
            ?.substringAfter('=') ?: return null
        if (!path.startsWith('/')) return null
        val parsed = Cookie.parse(url, line) ?: return null
        if ("expires" in names && !parsed.persistent) return null
        val sameSite = attributes.singleOrNull { it.startsWith("samesite=", true) }?.substringAfter('=')
        val site = when (sameSite?.lowercase()) {
            null -> SessionCookieSameSite.UNSPECIFIED
            "lax" -> SessionCookieSameSite.LAX
            "strict" -> SessionCookieSameSite.STRICT
            "none" -> SessionCookieSameSite.NONE
            else -> return null
        }
        // Chromium emits Domain even for host-only cookies; a leading dot carries the distinction.
        // For the supported GET_COOKIE_INFO query, nonce partitions are excluded and every returned
        // non-nonce partition has the Partitioned flag. Absence is scoped to this URL query only.
        return SessionCookie(
            parsed.name, parsed.value, parsed.domain, !domain.startsWith('.'), path,
            parsed.expiresAt.takeIf { parsed.persistent }, parsed.secure, parsed.httpOnly, site,
            partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
        )
    }

    private val supportedAttributes =
        setOf("domain", "path", "expires", "secure", "httponly", "samesite", "partitioned")
}
