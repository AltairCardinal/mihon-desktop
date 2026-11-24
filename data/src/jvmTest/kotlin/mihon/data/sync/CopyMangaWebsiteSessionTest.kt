package mihon.data.sync

import eu.kanade.tachiyomi.network.CookieKey
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import mihon.data.sync.session.DeclaredCookieSessionCatalog
import mihon.data.sync.session.InstalledCookieSessionSource
import mihon.domain.sync.session.SourceSessionCookieContracts
import mihon.domain.sync.session.SourceSessionLogoutContracts
import mihon.domain.sync.session.SourceSessionSourceIdentity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CopyMangaWebsiteSessionTest {
    private val now = 1_800_000_000_000L
    private val identity = SourceSessionSourceIdentity(
        6_696_312_508_930_833_206L,
        "eu.kanade.tachiyomi.extension.zh.copymanga",
        "896d1ca35175c42baf61b1a157e4354df9568beed4ccc82a03762d1167005e79",
    )
    private val origin = "https://www.copy4000.com:443"
    private val contracts = SourceSessionCookieContracts.production()
    private val catalog = DeclaredCookieSessionCatalog(contracts, "test-process")

    @Test
    fun `only the signed release and verified HTTPS website introduce the CopyManga login scope`() {
        val installed = InstalledCookieSessionSource(identity, origin, true, "installed", 87L)
        val candidate = catalog.candidates(listOf(installed), "1").single()

        assertTrue(candidate.adapterSupported)
        assertNotNull(catalog.authorize(candidate, listOf(candidate)))
        val contract = checkNotNull(candidate.cookieContract)
        assertEquals("copy4000.com", contract.host)
        assertEquals(setOf(CookieKey("token", "copy4000.com", "/")), contract.cookieKeys)
        assertEquals("/api/v1/logout", SourceSessionLogoutContracts.production().find(contract)?.encodedPath)

        listOf(
            installed.copy(versionCode = 88L),
            installed.copy(identity = identity.copy(sourceId = 1L)),
            installed.copy(identity = identity.copy(signerSha256 = "f".repeat(64))),
            installed.copy(origin = "https://api.copy4000.com:443"),
            installed.copy(origin = "https://www.copy20.com:443"),
            installed.copy(origin = "http://www.copy4000.com:80"),
        ).forEach { other -> assertFalse(catalog.candidates(listOf(other), "2").single().adapterSupported) }
    }

    @Test
    fun `the website bearer preserves native attributes and excludes sibling credentials`() {
        val contract = checkNotNull(contracts.find(identity, origin, 87L))
        val cookie = SessionCookie(
            name = "token",
            value = "fixture",
            canonicalDomain = "copy4000.com",
            hostOnly = false,
            path = "/",
            expiresAt = now + 3_600_000L,
            secure = false,
            httpOnly = false,
            sameSite = SessionCookieSameSite.UNSPECIFIED,
            partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
        )

        assertEquals(listOf(cookie), contract.portableGroup(listOf(cookie), now))
        listOf(
            cookie.copy(hostOnly = true),
            cookie.copy(canonicalDomain = "www.copy4000.com"),
            cookie.copy(path = "/h5"),
            cookie.copy(name = "sessionid"),
            cookie.copy(expiresAt = null),
            cookie.copy(expiresAt = now),
            cookie.copy(secure = true),
            cookie.copy(httpOnly = true),
            cookie.copy(sameSite = SessionCookieSameSite.UNKNOWN),
            cookie.copy(value = "contains whitespace"),
        ).forEach { other -> assertFalse(contract.accepts(other, now)) }
    }
}
