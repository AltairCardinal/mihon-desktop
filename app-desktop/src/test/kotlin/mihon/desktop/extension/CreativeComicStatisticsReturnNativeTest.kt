package mihon.desktop.extension

import eu.kanade.tachiyomi.network.CookieApplyResult
import eu.kanade.tachiyomi.network.CookieCoverage
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.CookieProjectionResult
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.CookieSnapshot
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import kotlinx.coroutines.runBlocking
import mihon.data.sync.session.CreativeComicAccessContract
import mihon.data.sync.session.CreativeComicAccountProof
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.network.WindowsCookieProjectionPort
import mihon.desktop.network.WindowsSourceBrowserHost
import mihon.desktop.platform.CredentialBackend
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.DesktopPlatformPaths
import mihon.desktop.platform.browser.CreativeComicBrowserCapture
import mihon.desktop.platform.browser.prepareCreativeComicMaterial
import mihon.domain.sync.security.SyncSecureStore
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

@Isolated
@Tag("native-window")
@EnabledOnOs(OS.WINDOWS)
class CreativeComicStatisticsReturnNativeTest {
    @Test
    fun `native statistics are discarded while the entire original jar is retained`(@TempDir root: File) =
        exercise(root, unknown = false)

    @Test
    fun `an undeclared parent-domain native Cookie refuses the whole CCC return`(@TempDir root: File) =
        exercise(root, unknown = true)

    private fun exercise(root: File, unknown: Boolean) = runBlocking<Unit> {
        Sb07RealExtensionFixture.isolatePreferences()
        val previous = Injekt
        val values = ConcurrentHashMap<String, CharArray>()
        val backend = object : CredentialBackend {
            override fun save(account: String, secret: CharArray) {
                values.put(account, secret.copyOf())?.fill(' ')
            }
            override fun load(account: String) = values[account]?.copyOf()
            override fun delete(account: String) {
                values.remove(account)?.fill(' ')
            }
        }
        val profile = initDesktopDIForTest(
            root, inMemoryDesktopPreferenceStore(), credentialBackendFactory = { backend }, builtInSources = emptyList(),
        )
        try {
            installSignedCreativeComicFixture(root)
            val manager = Injekt.get<DesktopExtensionManager>()
            manager.loadAll()
            val original = checkNotNull(manager.getSource(CreativeComicBrowserStorage.SOURCE_ID))
            val revision = manager.creativeComicSessionRevision(original)
            val helper = Injekt.get<DesktopNetworkHelper>()
            val store = Injekt.get<SyncSecureStore>()
            val runtime = Injekt.get<CreativeComicSessionRuntime>()
            val expiry = (System.currentTimeMillis() / 1000L + 3600L) * 1000L
            val expires = DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(expiry).atOffset(ZoneOffset.UTC))
            val site = "https://www.creative-comic.tw/".toHttpUrl()
            val neighbor = "https://neighbor.example/".toHttpUrl()
            helper.cookieJar.receiveSetCookie(
                site,
                listOf(
                    "_ga=original-neighbor-path; Path=/local; Expires=$expires; SameSite=Lax",
                    "keep=original-site-value; Path=/; Expires=$expires; SameSite=Lax",
                ),
            )
            helper.cookieJar.receiveSetCookie(
                neighbor, listOf("keep=original-other-domain; Path=/; Expires=$expires; SameSite=Lax"),
            )
            val scope = CookieScope("ccc-statistics-return", setOf(site.host))
            val all = CookieScope("ccc-statistics-all", setOf(site.host, neighbor.host))
            val jarBefore = helper.cookieJar.snapshot(all)
            val base = helper.cookieJar.snapshot(scope)
            val statistics = statistics(expiry)
            val additional = if (unknown) {
                listOf(statistics.first().copy(name = "undeclared-auth-candidate"))
            } else {
                emptyList()
            }
            val native = assertInstanceOf(
                WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                WindowsSourceBrowserHost.open(Injekt.get<DesktopPlatformPaths>(), visible = false),
            ).host
            try {
                val seed = base.copy(
                    cookies = base.cookies + statistics + additional,
                    coverage = CookieCoverage.FullDomains(scope.allowedHosts + "creative-comic.tw"),
                )
                assertEquals(
                    CookieProjectionResult.Applied,
                    WindowsCookieProjectionPort(native).replaceScope("ccc-statistics-seed", seed),
                )
                val captured = checkNotNull(native.captureForReturn(base))
                val actualStatistics = captured.cookies.filter { it.key in statistics.map(SessionCookie::key) }
                assertEquals(6, actualStatistics.size)
                assertTrue(actualStatistics.all(CreativeComicAccessContract::isStatisticsCookie))
                val payload = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    """{"exp":${expiry / 1000},"sub":"statistics-fixture-account"}""".encodeToByteArray(),
                )
                val token = "fixture.$payload.synthetic"
                Sb07LoopbackTransport(setOf("api.creative-comic.tw")) {
                    Sb07LoopbackTransport.Response(body = """{"data":{"id":"statistics-fixture-account"}}""")
                }.use { transport ->
                    val proof = CreativeComicAccountProof()
                    suspend fun prepare() = prepareCreativeComicMaterial(
                        store = store,
                        base = base,
                        captured = captured,
                        current = { manager.creativeComicSessionRevision(original) == revision },
                        currentCookies = { helper.cookieJar.snapshot(scope) },
                        browserCookies = { native.captureForReturn(base) },
                        captureToken = { CreativeComicBrowserCapture(token) { guard -> guard() } },
                        verifyAccount = { proof.verify(transport.client(helper.client), it) },
                        runtime = runtime,
                        reject = { error(it.name) },
                    )
                    if (unknown) {
                        val failure = runCatching { prepare() }.exceptionOrNull()
                        assertEquals("CookiesRejected", failure?.message)
                        assertTrue(transport.requests.isEmpty())
                        assertNull(store.read(CreativeComicMaterialSettlement.STAGING_KEY))
                        assertNull(store.read(CreativeComicBrowserStorage.RECORD_KEY))
                        assertSame(original, manager.getSource(original.id))
                    } else {
                        helper.sourceSessionApplier.bindProjection(WindowsCookieProjectionPort(native)).use {
                            assertInstanceOf(
                                CookieApplyResult.Applied::class.java,
                                prepare().apply(helper.sourceSessionApplier) { true },
                            )
                        }
                        assertEquals(token, store.read(CreativeComicBrowserStorage.RECORD_KEY))
                        assertNotSame(original, manager.getSource(original.id))
                        val remaining = checkNotNull(native.captureForReturn(base))
                        assertEquals(base.cookies.toSet(), remaining.cookies.toSet())
                        assertFalse(remaining.cookies.any { it.key in statistics.map(SessionCookie::key) })
                    }
                    assertEquals(jarBefore.cookies.toSet(), helper.cookieJar.snapshot(all).cookies.toSet())
                }
            } finally {
                native.close()
            }
        } finally {
            profile.closeAndJoin()
            Injekt = previous
            values.values.forEach { it.fill(' ') }
            values.clear()
        }
    }

    private fun statistics(expiry: Long): List<SessionCookie> = listOf(
        "_ga" to "creative-comic.tw",
        "_ga_MM3XQ691MT" to "creative-comic.tw",
        "_fbp" to "creative-comic.tw",
        "_gcl_au" to "creative-comic.tw",
        "__lt__cid" to "www.creative-comic.tw",
        "__lt__sid" to "www.creative-comic.tw",
    ).map { (name, domain) ->
        SessionCookie(
            name, "synthetic-statistics", domain, false, "/", expiry, false, false,
            if (name == "_fbp") SessionCookieSameSite.LAX else SessionCookieSameSite.UNSPECIFIED,
            partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
        )
    }
}
