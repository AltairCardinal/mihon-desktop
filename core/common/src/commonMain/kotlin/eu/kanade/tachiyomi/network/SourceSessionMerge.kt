package eu.kanade.tachiyomi.network

import okhttp3.Cookie
import okhttp3.HttpUrl

/** Pure B/W/C reconciliation; the production Cookie port owns the short local CAS transaction. */
object SourceSessionMerge {
    /**
     * OkHttp Cookie.Builder.expiresAt clamps to the last millisecond of year 9999.
     * Reject unrepresentable timestamps instead of silently changing their expiry.
     */
    const val MAX_COOKIE_EXPIRES_AT_MILLIS: Long = 253402300799999L

    fun reconcile(
        base: CookieSnapshot,
        web: CookieSnapshot,
        current: CookieSnapshot,
        nowMillis: Long,
        capabilities: CookieCapabilities = CookieCapabilities(),
        limits: CookieLimits = CookieLimits(),
    ): CookieMergeResult {
        if (base.scope != web.scope || base.scope != current.scope) return rejected(CookieRejection.ScopeMismatch)
        if (base.epoch != web.epoch || base.epoch != current.epoch) return rejected(CookieRejection.EpochMismatch)
        if (web.revision != base.revision ||
            current.revision < base.revision
        ) {
            return rejected(CookieRejection.RevisionMismatch)
        }
        for (snapshot in listOf(base, web, current)) {
            validate(snapshot, capabilities, limits)?.let { return rejected(it) }
        }
        val before = normalized(base.cookies).associateBy { it.key }
        val browser = normalized(web.cookies).associateBy { it.key }
        val latest = normalized(current.cookies).associateBy { it.key }
        val deleted = web.explicitDeletes.mapTo(linkedSetOf(), ::normalizedKey)
        val completeDomains = (web.coverage as? CookieCoverage.FullDomains)?.domains
            ?.mapTo(hashSetOf()) { checkNotNull(canonicalCookieDomain(it)) }.orEmpty()
        val changes = mutableListOf<CookieChange>()
        for (key in before.keys + browser.keys + deleted) {
            val old = before[key]
            val next = browser[key]
            when {
                key in deleted -> changes += CookieChange.ExplicitDelete(key)
                next != null && next.isExpired(nowMillis) -> changes += CookieChange.Expired(key)
                next != null && next != old -> {
                    if (old != null && differsOnlyInAttributeKnowledge(old, next)) {
                        changes += CookieChange.Unknown(key)
                    } else {
                        if (next.sameSite ==
                            SessionCookieSameSite.UNKNOWN
                        ) {
                            return rejected(CookieRejection.NeedsAdapter)
                        }
                        changes += CookieChange.Upsert(next)
                    }
                }
                next == null && old != null -> changes += if (key.canonicalDomain in completeDomains) {
                    CookieChange.MissingFromFullSnapshot(key)
                } else {
                    CookieChange.Unknown(key)
                }
            }
        }
        val merged = latest.filterValues { !it.isExpired(nowMillis) }.toMutableMap()
        val conflicts = linkedSetOf<CookieKey>()
        for (change in changes) {
            if (change is CookieChange.Unknown) continue
            val key = change.key
            val desired = (change as? CookieChange.Upsert)?.cookie
            val original = before[key]?.takeUnless { it.isExpired(nowMillis) }
            val concurrent = latest[key]?.takeUnless { it.isExpired(nowMillis) }
            if (concurrent != original && concurrent != desired) {
                conflicts += key
            } else if (desired == null) {
                merged.remove(key)
            } else {
                merged[key] = desired
            }
        }
        if (conflicts.isNotEmpty()) return CookieMergeResult.Conflict(conflicts)
        val output = merged.values.toList()
        val proposed = current.copy(cookies = output, explicitDeletes = emptySet())
        validateImport(current, proposed, capabilities, limits)?.let { return rejected(it) }
        return CookieMergeResult.Merged(output, CookieDelta(changes), current.revision, current.epoch)
    }

    fun validate(
        snapshot: CookieSnapshot,
        capabilities: CookieCapabilities = CookieCapabilities(),
        limits: CookieLimits = CookieLimits(),
    ): CookieRejection? {
        if (limits.maxCookies < 0 || limits.maxCookieBytes < 0 || limits.maxTotalBytes < 0 ||
            snapshot.cookies.size.toLong() + snapshot.explicitDeletes.size > limits.maxCookies
        ) {
            return CookieRejection.BudgetExceeded
        }
        if (snapshot.scope.id.isBlank() || snapshot.scope.id.length > 256 || snapshot.scope.allowedHosts.isEmpty() ||
            snapshot.scope.allowedHosts.size > 64 || snapshot.epoch.isEmpty() || snapshot.epoch.length > 1024 ||
            snapshot.revision < 0 || snapshot.capturedAtMillis < 0
        ) {
            return CookieRejection.InvalidSnapshot
        }
        val hosts = snapshot.scope.allowedHosts.map {
            canonicalCookieDomain(it)
                ?: return CookieRejection.InvalidSnapshot
        }.toSet()
        val coverageDomains = when (val coverage = snapshot.coverage) {
            is CookieCoverage.FullDomains -> {
                if (coverage.domains.size > 4096) return CookieRejection.BudgetExceeded
                coverage.domains.map {
                    canonicalCookieDomain(it) ?: return CookieRejection.InvalidSnapshot
                }.also { domains ->
                    if (domains.any {
                            !domainAllowed(it, false, hosts) && it !in hosts
                        }
                    ) {
                        return CookieRejection.InvalidSnapshot
                    }
                }
            }
            is CookieCoverage.Urls -> {
                if (coverage.urls.size > 256 ||
                    coverage.urls.any { it.toString().length > 4096 }
                ) {
                    return CookieRejection.BudgetExceeded
                }
                if (coverage.urls.any { it.host !in hosts || it.username.isNotEmpty() || it.password.isNotEmpty() }) {
                    return CookieRejection.InvalidSnapshot
                }
                emptyList()
            }
        }
        var totalBytes = coverageDomains.sumOf { it.encodeToByteArray().size.toLong() }
        val keys = hashSetOf<CookieKey>()
        for (cookie in snapshot.cookies) {
            val fields =
                listOf(cookie.name, cookie.value, cookie.canonicalDomain, cookie.path, cookie.partitionKey.orEmpty())
            if (fields.any { it.length > limits.maxCookieBytes }) return CookieRejection.BudgetExceeded
            val bytes = fields.sumOf { it.encodeToByteArray().size.toLong() }
            totalBytes += bytes
            if (bytes > limits.maxCookieBytes ||
                totalBytes > limits.maxTotalBytes
            ) {
                return CookieRejection.BudgetExceeded
            }
            if (cookie.partitionKey != null && !capabilities.partitioned) return CookieRejection.NeedsAdapter
            if ((cookie.partitionKnowledge == CookiePartitionKnowledge.UNPARTITIONED && cookie.partitionKey != null) ||
                (cookie.partitionKnowledge == CookiePartitionKnowledge.PARTITIONED && cookie.partitionKey == null)
            ) {
                return CookieRejection.InvalidCookie
            }
            if (cookie.partitionKey != null && cookie.partitionKnowledge != CookiePartitionKnowledge.PARTITIONED) {
                return CookieRejection.NeedsAdapter
            }
            if (!capabilities.sameSite &&
                cookie.sameSite !in setOf(SessionCookieSameSite.UNKNOWN, SessionCookieSameSite.UNSPECIFIED)
            ) {
                return CookieRejection.NeedsAdapter
            }
            val domain = canonicalCookieDomain(cookie.canonicalDomain) ?: return CookieRejection.InvalidCookie
            if (!validName(cookie.name) || !validValue(cookie.value) || !validPath(cookie.path) ||
                (cookie.expiresAt != null && cookie.expiresAt !in 0..MAX_COOKIE_EXPIRES_AT_MILLIS) ||
                !domainAllowed(domain, cookie.hostOnly, hosts) ||
                (cookie.sameSite == SessionCookieSameSite.NONE && !cookie.secure) ||
                (cookie.name.startsWith("__Secure-") && !cookie.secure) ||
                (cookie.name.startsWith("__Host-") && (!cookie.secure || !cookie.hostOnly || cookie.path != "/")) ||
                (
                    cookie.partitionKey != null &&
                        (cookie.partitionKey.isBlank() || cookie.partitionKey.any { it.code < 32 || it.code == 127 })
                    )
            ) {
                return CookieRejection.InvalidCookie
            }
            if (!keys.add(cookie.key.copy(canonicalDomain = domain))) return CookieRejection.InvalidSnapshot
        }
        for (key in snapshot.explicitDeletes) {
            val fields = listOf(key.name, key.canonicalDomain, key.path, key.partitionKey.orEmpty())
            if (fields.any { it.length > limits.maxCookieBytes }) return CookieRejection.BudgetExceeded
            val bytes = fields.sumOf { it.encodeToByteArray().size.toLong() }
            totalBytes += bytes
            if (bytes > limits.maxCookieBytes ||
                totalBytes > limits.maxTotalBytes
            ) {
                return CookieRejection.BudgetExceeded
            }
            if (key.partitionKey != null && !capabilities.partitioned) return CookieRejection.NeedsAdapter
            val domain = canonicalCookieDomain(key.canonicalDomain) ?: return CookieRejection.InvalidCookie
            if (!validName(key.name) || !validPath(key.path) ||
                (!domainAllowed(domain, false, hosts) && domain !in hosts)
            ) {
                return CookieRejection.InvalidCookie
            }
            if (normalizedKey(key) in keys) return CookieRejection.InvalidSnapshot
        }
        return if (totalBytes > limits.maxTotalBytes) CookieRejection.BudgetExceeded else null
    }

    fun validateImport(
        current: CookieSnapshot,
        proposed: CookieSnapshot,
        capabilities: CookieCapabilities = CookieCapabilities(),
        limits: CookieLimits = CookieLimits(),
    ): CookieRejection? {
        if (current.scope != proposed.scope) return CookieRejection.ScopeMismatch
        if (current.epoch != proposed.epoch) return CookieRejection.EpochMismatch
        validate(current, capabilities, limits)?.let { return it }
        validate(proposed, capabilities, limits)?.let { return it }
        val before = normalized(current.cookies).associateBy { it.key }
        if (normalized(proposed.cookies).any {
                (
                    it.sameSite == SessionCookieSameSite.UNKNOWN ||
                        it.partitionKnowledge == CookiePartitionKnowledge.UNKNOWN
                    ) &&
                    before[it.key] != it
            }
        ) {
            return CookieRejection.NeedsAdapter
        }
        return null
    }

    /** Uses OkHttp's public canonical host implementation, including IDNA and IP normalization. */
    fun canonicalCookieDomain(domain: String): String? {
        if (domain.isEmpty() || domain.length > 1024 || domain != domain.trim()) return null
        val host = domain.removePrefix(".")
        if (host.startsWith('.') || host.endsWith('.')) return null
        return try {
            HttpUrl.Builder().scheme("https").host(host).build().host.takeIf { it.length <= 253 }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun normalized(cookies: List<SessionCookie>): List<SessionCookie> = cookies.map {
        it.copy(canonicalDomain = checkNotNull(canonicalCookieDomain(it.canonicalDomain)))
    }

    private fun normalizedKey(key: CookieKey): CookieKey = key.copy(
        canonicalDomain = checkNotNull(canonicalCookieDomain(key.canonicalDomain)),
    )

    private fun domainAllowed(domain: String, hostOnly: Boolean, hosts: Set<String>): Boolean {
        if (hostOnly) return domain in hosts
        // IP literals have no parent-domain sharing semantics.
        if (':' in domain || domain.all { it.isDigit() || it == '.' }) return false
        // Cookie.parse's exact-host case does not reject a public suffix Domain attribute.
        if (HttpUrl.Builder().scheme("https").host(domain).build().topPrivateDomain() == null) return false
        return hosts.any { host ->
            if (host != domain && !host.endsWith(".$domain")) return@any false
            val url = HttpUrl.Builder().scheme("https").host(host).build()
            val parsed = Cookie.parse(url, "scope_validation=1; Domain=$domain; Path=/")
            parsed != null && !parsed.hostOnly && parsed.domain == domain
        }
    }

    private fun validName(name: String): Boolean = name.isNotEmpty() && name.length <= 1024 &&
        name.all { it.code in 33..126 && it !in "()<>@,;:\\\"/[]?={}" }

    private fun validValue(value: String): Boolean = value.length <= 16_384 && value == value.trim() &&
        value.all { it.code in 32..126 && it != ';' }

    private fun validPath(path: String): Boolean =
        path.startsWith('/') && path.length <= 4096 && path.none { it.code < 32 || it.code == 127 }

    private fun SessionCookie.isExpired(nowMillis: Long): Boolean = expiresAt != null && expiresAt <= nowMillis

    private fun differsOnlyInAttributeKnowledge(before: SessionCookie, after: SessionCookie): Boolean =
        before != after &&
            (
                before.sameSite == after.sameSite || before.sameSite == SessionCookieSameSite.UNKNOWN ||
                    after.sameSite == SessionCookieSameSite.UNKNOWN
                ) &&
            (
                before.partitionKnowledge == after.partitionKnowledge ||
                    before.partitionKnowledge == CookiePartitionKnowledge.UNKNOWN ||
                    after.partitionKnowledge == CookiePartitionKnowledge.UNKNOWN
                ) &&
            before.copy(sameSite = after.sameSite, partitionKnowledge = after.partitionKnowledge) == after

    private fun rejected(reason: CookieRejection): CookieMergeResult = CookieMergeResult.Rejected(reason)
}
