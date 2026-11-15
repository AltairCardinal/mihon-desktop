package eu.kanade.tachiyomi.network

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue

class SourceSessionMergeContract {
    private val scope = CookieScope("local-site", setOf("reader.example.com", "api.example.com"))
    private val full = CookieCoverage.FullDomains(setOf("example.com", "reader.example.com", "api.example.com"))
    private val partial = CookieCoverage.Urls(setOf("https://reader.example.com/".toHttpUrl()))

    fun `same name different paths merge browser edit and concurrent HTTP edit independently`() {
        val root = cookie(value = "base-root")
        val api = cookie(value = "base-api", path = "/api")
        val browser = root.copy(value = "browser-root", sameSite = SessionCookieSameSite.STRICT, httpOnly = false)
        val http = api.copy(value = "http-api")
        val result = merge(listOf(root, api), listOf(browser, api), listOf(root, http)) as CookieMergeResult.Merged
        assertEquals(setOf(browser, http), result.cookies.toSet())
        assertEquals(setOf(browser.key), result.delta.changedKeys)
        assertEquals(2, result.expectedRevision)
    }

    fun `same key divergent value or attributes conflicts while identical concurrent edits converge`() {
        val base = cookie()
        val web = base.copy(value = "web")
        val current = base.copy(value = "http")
        assertEquals(CookieMergeResult.Conflict(setOf(base.key)), merge(listOf(base), listOf(web), listOf(current)))
        assertEquals(
            CookieMergeResult.Conflict(setOf(base.key)),
            merge(listOf(base), listOf(base.copy(secure = false)), listOf(base.copy(httpOnly = false))),
        )
        val converged = merge(listOf(base), listOf(web), listOf(web)) as CookieMergeResult.Merged
        assertEquals(listOf(web), converged.cookies)
    }

    fun `empty partial read is unknown while complete domains delete only exact enumerated domain`() {
        val parent = cookie(domain = "example.com", hostOnly = false)
        val child = cookie(name = "child")
        val partialResult = merge(
            listOf(parent, child),
            emptyList(),
            listOf(parent, child),
            partial,
        ) as CookieMergeResult.Merged
        assertEquals(setOf(parent, child), partialResult.cookies.toSet())
        assertTrue(partialResult.delta.changes.all { it is CookieChange.Unknown })
        val complete = merge(
            listOf(parent, child),
            emptyList(),
            listOf(parent, child),
            CookieCoverage.FullDomains(setOf("example.com")),
        ) as CookieMergeResult.Merged
        assertEquals(listOf(child), complete.cookies)
        assertTrue(complete.delta.changes.any { it is CookieChange.MissingFromFullSnapshot && it.key == parent.key })
        assertTrue(complete.delta.changes.any { it is CookieChange.Unknown && it.key == child.key })
    }

    fun `explicit deletion works for partial read and protects a concurrent replacement`() {
        val base = cookie()
        val baseSnapshot = snapshot(listOf(base))
        val web = snapshot(emptyList(), coverage = partial).copy(explicitDeletes = setOf(base.key))
        val result = SourceSessionMerge.reconcile(
            baseSnapshot,
            web,
            snapshot(listOf(base), revision = 2),
            1000,
        ) as CookieMergeResult.Merged
        assertTrue(result.cookies.isEmpty())
        assertEquals(listOf(CookieChange.ExplicitDelete(base.key)), result.delta.changes)
        assertEquals(
            CookieMergeResult.Conflict(setOf(base.key)),
            SourceSessionMerge.reconcile(
                baseSnapshot,
                web,
                snapshot(listOf(base.copy(value = "new-http")), revision = 2),
                1000,
            ),
        )
    }

    fun `expiry is distinct from logout and session cookies keep null lifetime`() {
        val base = cookie()
        val expired = base.copy(expiresAt = 999)
        val result = merge(listOf(base), listOf(expired), listOf(base)) as CookieMergeResult.Merged
        assertTrue(result.cookies.isEmpty())
        assertEquals(listOf(CookieChange.Expired(base.key)), result.delta.changes)
        val session = base.copy(expiresAt = null)
        val sessionResult = merge(emptyList(), listOf(session), emptyList()) as CookieMergeResult.Merged
        assertEquals(null, sessionResult.cookies.single().expiresAt)
    }

    fun `scope epoch and baseline revision mismatches reject old browser attempt`() {
        val base = snapshot(listOf(cookie()))
        assertEquals(
            CookieMergeResult.Rejected(CookieRejection.EpochMismatch),
            SourceSessionMerge.reconcile(base, base, base.copy(epoch = "cleared"), 1000),
        )
        assertEquals(
            CookieMergeResult.Rejected(CookieRejection.ScopeMismatch),
            SourceSessionMerge.reconcile(base, base.copy(scope = CookieScope("other", scope.allowedHosts)), base, 1000),
        )
        assertEquals(
            CookieMergeResult.Rejected(CookieRejection.RevisionMismatch),
            SourceSessionMerge.reconcile(base, base.copy(revision = 0), base, 1000),
        )
    }

    fun `canonical domain normalization preserves parent domain and host only rules`() {
        assertEquals("example.com", SourceSessionMerge.canonicalCookieDomain(".EXAMPLE.COM"))
        assertEquals("xn--bcher-kva.example", SourceSessionMerge.canonicalCookieDomain("bücher.example"))
        assertEquals(null, SourceSessionMerge.canonicalCookieDomain("example.com/path"))
        val parent = cookie(domain = ".EXAMPLE.COM", hostOnly = false)
        val merged = merge(emptyList(), listOf(parent), emptyList()) as CookieMergeResult.Merged
        assertEquals("example.com", merged.cookies.single().canonicalDomain)
        assertFalse(merged.cookies.single().hostOnly)
        assertEquals(
            CookieMergeResult.Rejected(CookieRejection.InvalidCookie),
            merge(emptyList(), listOf(parent.copy(canonicalDomain = "example.com", hostOnly = true)), emptyList()),
        )
        assertEquals(
            CookieMergeResult.Rejected(CookieRejection.InvalidCookie),
            merge(emptyList(), listOf(parent.copy(canonicalDomain = "com")), emptyList()),
        )
    }

    fun `unsupported partition or unknown imported attributes reject the whole change`() {
        val partitioned = cookie().copy(partitionKey = "https://top.example")
        assertEquals(
            CookieMergeResult.Rejected(CookieRejection.NeedsAdapter),
            merge(emptyList(), listOf(cookie(name = "good"), partitioned), emptyList()),
        )
        val unknown = cookie().copy(sameSite = SessionCookieSameSite.UNKNOWN)
        assertEquals(
            CookieMergeResult.Rejected(CookieRejection.NeedsAdapter),
            merge(emptyList(), listOf(unknown), emptyList()),
        )
        val untouched = merge(
            listOf(unknown),
            listOf(unknown),
            listOf(unknown.copy(value = "http")),
        ) as CookieMergeResult.Merged
        assertEquals("http", untouched.cookies.single().value)
    }

    fun `learning unknown same site alone cannot overwrite concurrent HTTP change`() {
        val base = cookie().copy(sameSite = SessionCookieSameSite.UNKNOWN)
        val web = base.copy(sameSite = SessionCookieSameSite.LAX)
        val current = base.copy(value = "http-new")
        val result = merge(listOf(base), listOf(web), listOf(current)) as CookieMergeResult.Merged
        assertEquals(listOf(current), result.cookies)
        assertTrue(result.delta.changedKeys.isEmpty())
    }

    fun `invalid attributes duplicates and bounded input reject without partial output`() {
        val base = snapshot(emptyList())
        listOf(
            cookie(name = "bad;name"),
            cookie(value = "bad\nvalue"),
            cookie(path = "relative"),
            cookie().copy(expiresAt = -1),
        ).forEach {
            assertEquals(CookieRejection.InvalidCookie, SourceSessionMerge.validate(snapshot(listOf(it))))
        }
        assertEquals(
            CookieRejection.InvalidSnapshot,
            SourceSessionMerge.validate(snapshot(listOf(cookie(), cookie(value = "other")))),
        )
        assertEquals(
            CookieMergeResult.Rejected(CookieRejection.BudgetExceeded),
            SourceSessionMerge.reconcile(
                base,
                snapshot(listOf(cookie())),
                base,
                1000,
                limits = CookieLimits(maxCookies = 0),
            ),
        )
        assertEquals(
            CookieRejection.BudgetExceeded,
            SourceSessionMerge.validate(
                snapshot(listOf(cookie(value = "secret".repeat(20)))),
                limits = CookieLimits(maxCookieBytes = 32),
            ),
        )
    }

    fun `direct CAS validation refuses newly unknown attributes without rejecting unchanged legacy state`() {
        val unknown = cookie().copy(sameSite = SessionCookieSameSite.UNKNOWN)
        val current = snapshot(listOf(unknown))
        val changed = current.copy(cookies = listOf(unknown.copy(value = "new-import")))
        assertEquals(null, SourceSessionMerge.validateImport(current, current))
        assertEquals(
            CookieRejection.NeedsAdapter,
            SourceSessionMerge.validateImport(current, changed),
        )
        assertEquals(
            CookieRejection.NeedsAdapter,
            SourceSessionMerge.validateImport(snapshot(emptyList()), snapshot(listOf(unknown))),
        )
    }

    fun `public suffix exact host cannot authorize a domain cookie for its descendants`() {
        val suffixScope = CookieScope("suffix-boundary", setOf("com"))
        val partialSuffix = CookieCoverage.Urls(setOf("https://com/".toHttpUrl()))
        val empty = CookieSnapshot(suffixScope, 1, "epoch", 500, emptyList(), partialSuffix)
        val proposed = empty.copy(cookies = listOf(cookie(domain = "com", hostOnly = false)))
        assertEquals(CookieRejection.InvalidCookie, SourceSessionMerge.validateImport(empty, proposed))
        assertEquals(
            CookieMergeResult.Rejected(CookieRejection.InvalidCookie),
            SourceSessionMerge.reconcile(empty, proposed, empty, 1000),
        )
    }

    fun `host only is a preserved attribute and partition keys remain distinct when supported`() {
        val base = cookie()
        val domainCookie = base.copy(hostOnly = false)
        val changed = merge(listOf(base), listOf(domainCookie), listOf(base)) as CookieMergeResult.Merged
        assertEquals(listOf(domainCookie), changed.cookies)
        assertEquals(base.key, domainCookie.key)
        val first = base.copy(
            partitionKey = "https://one.example",
            sameSite = SessionCookieSameSite.NONE,
            partitionKnowledge = CookiePartitionKnowledge.PARTITIONED,
        )
        val second = base.copy(
            partitionKey = "https://two.example",
            sameSite = SessionCookieSameSite.UNSPECIFIED,
            partitionKnowledge = CookiePartitionKnowledge.PARTITIONED,
        )
        val partitioned = SourceSessionMerge.reconcile(
            snapshot(emptyList()),
            snapshot(listOf(first, second)),
            snapshot(emptyList()),
            1000,
            capabilities = CookieCapabilities(partitioned = true),
        ) as CookieMergeResult.Merged
        assertEquals(setOf(first, second), partitioned.cookies.toSet())
    }

    fun `attribute capability secure prefixes and aggregate budgets are explicit`() {
        val empty = snapshot(emptyList())
        assertEquals(
            CookieMergeResult.Rejected(CookieRejection.NeedsAdapter),
            SourceSessionMerge.reconcile(
                empty,
                snapshot(listOf(cookie())),
                empty,
                1000,
                CookieCapabilities(sameSite = false),
            ),
        )
        listOf(
            cookie().copy(sameSite = SessionCookieSameSite.NONE, secure = false),
            cookie(name = "__Secure-session").copy(secure = false),
            cookie(name = "__Host-session", hostOnly = false),
            cookie(name = "__Host-session", path = "/api"),
        ).forEach { assertEquals(CookieRejection.InvalidCookie, SourceSessionMerge.validate(snapshot(listOf(it)))) }
        assertEquals(
            CookieRejection.BudgetExceeded,
            SourceSessionMerge.validate(snapshot(listOf(cookie())), limits = CookieLimits(maxTotalBytes = 32)),
        )
    }

    fun `semicolon value cannot create an additional outgoing Cookie pair`() {
        val empty = snapshot(emptyList())
        val proposed = snapshot(listOf(cookie(value = "value; injected=other")))
        assertEquals(CookieRejection.InvalidCookie, SourceSessionMerge.validateImport(empty, proposed))
        assertEquals(
            CookieMergeResult.Rejected(CookieRejection.InvalidCookie),
            SourceSessionMerge.reconcile(empty, proposed, empty, 1000),
        )
    }

    fun `expiry outside the production Cookie range cannot be silently clamped on import`() {
        val productionMaximum = Cookie.Builder().name("probe").value("bounded").hostOnlyDomain("example.com")
            .expiresAt(Long.MAX_VALUE).build().expiresAt
        assertEquals(SourceSessionMerge.MAX_COOKIE_EXPIRES_AT_MILLIS, productionMaximum)
        val empty = snapshot(emptyList())
        val proposed = snapshot(listOf(cookie().copy(expiresAt = Long.MAX_VALUE)))
        assertEquals(CookieRejection.InvalidCookie, SourceSessionMerge.validateImport(empty, proposed))
    }

    fun `secrets do not escape through cookies snapshots deltas or merge diagnostics`() {
        val secret = "private-cookie-value-9472"
        val cookie = cookie(value = secret)
        val base = snapshot(emptyList())
        val web = snapshot(listOf(cookie))
        val result = SourceSessionMerge.reconcile(base, web, base, 1000)
        listOf(cookie, web, CookieDelta(listOf(CookieChange.Upsert(cookie))), result).forEach {
            assertFalse(it.toString().contains(secret))
        }
    }

    private fun merge(
        base: List<SessionCookie>,
        web: List<SessionCookie>,
        current: List<SessionCookie>,
        coverage: CookieCoverage = full,
    ): CookieMergeResult = SourceSessionMerge.reconcile(
        snapshot(base),
        snapshot(web, coverage = coverage),
        snapshot(current, revision = 2),
        1000,
    )

    private fun snapshot(cookies: List<SessionCookie>, coverage: CookieCoverage = full, revision: Long = 1) =
        CookieSnapshot(scope, revision, "incarnation:0", 500, cookies, coverage)

    private fun cookie(
        name: String = "session",
        value: String = "base",
        domain: String = "reader.example.com",
        hostOnly: Boolean = true,
        path: String = "/",
    ) = SessionCookie(
        name,
        value,
        domain,
        hostOnly,
        path,
        50_000,
        true,
        true,
        SessionCookieSameSite.LAX,
        partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
    )
}
