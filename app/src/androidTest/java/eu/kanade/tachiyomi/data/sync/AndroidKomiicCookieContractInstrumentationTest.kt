package eu.kanade.tachiyomi.data.sync

import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.pm.PackageInfoCompat
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.domain.extension.interactor.TrustExtension
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import eu.kanade.tachiyomi.network.AndroidCookieExportResult
import eu.kanade.tachiyomi.network.AndroidCookieImportResult
import eu.kanade.tachiyomi.network.AndroidCookieSessionStatus
import eu.kanade.tachiyomi.network.AndroidCookieSessions
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class AndroidKomiicCookieContractInstrumentationTest {
    @Test
    fun coldInstallKeepsTheExactKomiicDomainAttributeAndNeighborPath() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("rs03cLabel") == "komiic-exact-domain")
        val network = Injekt.get<NetworkHelper>()
        withTimeout(10_000) { while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(10) }
        val origin = "https://komiic.com/".toHttpUrl()
        val expiresInHour = ((System.currentTimeMillis() / 1_000) + 3_600) * 1_000
        val domainCookie = exactDomainFixtureCookie(expiresInHour)
        val localCookie = domainCookie.copy(value = "fixture-local", hostOnly = true, path = "/local")
        val scope = CookieScope("komiic-cold-domain-fixture", setOf(origin.host))
        assertEquals(AndroidCookieImportResult.Applied, AndroidCookieSessions.applyPatch(scope, listOf(localCookie)))
        assertEquals(
            AndroidCookieImportResult.Applied,
            AndroidCookieSessions.applyPatch(scope, listOf(domainCookie), exactSiteDomain = true),
        )

        val cookies = nativeDomainFixtureCookies(network, origin)
        val exact = cookies.single { it.name == ACCESS_COOKIE && it.path == "/" }
        assertEquals(domainCookie.value, exact.value)
        assertEquals(false, exact.hostOnly)
        val local = cookies.single {
            it.name == ACCESS_COOKIE && it.path == "/local"
        }
        assertEquals(localCookie.value, local.value)
        assertTrue(local.hostOnly)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = context.getSharedPreferences(DOMAIN_FIXTURE_KEY, Context.MODE_PRIVATE)
        assertTrue(fixture.edit().putLong("expires", expiresInHour).commit())
    }

    @Test
    fun coldRemoveKomiicDomainCookieKeepsTheNeighborPath() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("rs03cLabel") == "komiic-exact-domain")
        val network = Injekt.get<NetworkHelper>()
        withTimeout(10_000) { while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(10) }
        val origin = "https://komiic.com/".toHttpUrl()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val expires = context.getSharedPreferences(DOMAIN_FIXTURE_KEY, Context.MODE_PRIVATE).getLong("expires", 0L)
        check(expires > System.currentTimeMillis()) { "Run the cold install phase first on the same isolated profile" }
        val installed = exactDomainFixtureCookie(expires)
        assertEquals(
            AndroidCookieImportResult.Applied,
            AndroidCookieSessions.applyPatch(
                CookieScope("komiic-cold-domain-fixture", setOf(origin.host)),
                emptyList(),
                deletes = setOf(installed.key),
                expected = listOf(installed),
                exactSiteDomain = true,
            ),
        )
        val cookies = nativeDomainFixtureCookies(network, origin)
        assertTrue(cookies.none { it.name == ACCESS_COOKIE && it.path == "/" })
        val local = cookies.single { it.name == ACCESS_COOKIE && it.path == "/local" }
        assertEquals("fixture-local", local.value)
        assertTrue(local.hostOnly)
    }

    private fun nativeDomainFixtureCookies(network: NetworkHelper, origin: HttpUrl): List<SessionCookie> {
        val result = network.cookieJar.exportSession(
            CookieScope(DOMAIN_FIXTURE_KEY, setOf(origin.host)),
            setOf(origin, checkNotNull(origin.resolve("/local/index"))),
        )
        return (result as AndroidCookieExportResult.Exported).snapshot.cookies
    }

    private fun exactDomainFixtureCookie(expires: Long) = SessionCookie(
        name = ACCESS_COOKIE,
        value = "fixture-domain",
        canonicalDomain = "komiic.com",
        hostOnly = false,
        path = "/",
        expiresAt = expires,
        secure = true,
        httpOnly = false,
        sameSite = SessionCookieSameSite.UNSPECIFIED,
        partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
    )

    @Test
    fun pinnedKomiicRefreshesCookiesBeforeProtectedImage() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val network = Injekt.get<NetworkHelper>()
        withTimeout(10_000) { while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(10) }
        val cacheDir = checkNotNull(context.externalCacheDir)
        val apk = File(cacheDir, "tachiyomi-zh.komiic-v1.6.11.apk")
        assertEquals(59_263L, apk.length())
        assertEquals(APK_SHA256, sha256(apk.readBytes()))
        @Suppress("DEPRECATION")
        val identity = checkNotNull(
            context.packageManager.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES),
        )
        assertEquals(PACKAGE, identity.packageName)
        assertEquals(106011L, PackageInfoCompat.getLongVersionCode(identity))
        assertEquals(SIGNER, sha256(checkNotNull(identity.signingInfo).apkContentsSigners.single().toByteArray()))

        val origin = "https://komiic.com/".toHttpUrl()
        val refreshUrl = checkNotNull(origin.resolve("/auth/refresh"))
        val imageUrl = checkNotNull(origin.resolve("/api/image/fixture"))
        val access = token(7200)
        val expiring = token(120)
        val rejectRefresh = AtomicBoolean()
        val calls = CopyOnWriteArrayList<RecordedRequest>()
        val dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                calls.add(request)
                return when (request.target) {
                    refreshUrl.encodedPath -> if (rejectRefresh.get()) {
                        MockResponse(code = 401)
                    } else {
                        MockResponse.Builder()
                            .addHeader("Set-Cookie", "$ACCESS_COOKIE=$access; Max-Age=3600; Secure; Path=/")
                            .build()
                    }
                    imageUrl.encodedPath -> MockResponse(code = 200, body = "fixture-image")
                    else -> MockResponse(code = 404)
                }
            }
        }

        check(ExtensionLoader.getExtensionPackageInfoFromPkgName(context, PACKAGE) == null) {
            "Komiic instrumentation requires an isolated profile without a pre-existing extension"
        }
        val trusted = Injekt.get<SourcePreferences>().trustedExtensions()
        val trustWasSet = trusted.isSet()
        val originalTrust = trusted.get()
        AndroidSignedSourceLoopback(cacheDir, network, setOf(origin.host), dispatcher).use { loopback ->
            var installedByTest = false
            try {
                loopback.installRoutes()
                Injekt.get<TrustExtension>().trust(PACKAGE, 106011L, SIGNER)
                installedByTest = ExtensionLoader.installPrivateExtensionFile(context, apk)
                assertTrue(installedByTest)
                val sourceManager = Injekt.get<SourceManager>()
                val source = withTimeout(15_000) {
                    var found = sourceManager.get(SOURCE_ID) as? HttpSource
                    while (found == null) {
                        delay(20)
                        found = sourceManager.get(SOURCE_ID) as? HttpSource
                    }
                    found
                }
                assertEquals("keiyoushi.source.Generated", source.javaClass.name)
                assertEquals(origin.host, source.baseUrl.toHttpUrl().host)

                fun putCookie(line: String) = network.cookieJar.saveFromResponse(
                    origin,
                    listOf(checkNotNull(Cookie.parse(origin, line))),
                )
                suspend fun readImage() = source.getImage(Page(0, "${origin}comic/fixture", imageUrl.toString())).use {
                    assertEquals("fixture-image", it.body.string())
                }

                putCookie("$REFRESH_COOKIE=active; Max-Age=3600; Path=/auth; Secure; HttpOnly")
                putCookie("$ACCESS_COOKIE=$access; Max-Age=3600; Path=/; Secure")
                readImage()
                assertEquals(listOf(imageUrl.encodedPath), calls.map { it.target })

                putCookie("$ACCESS_COOKIE=$expiring; Max-Age=3600; Path=/; Secure")
                readImage()
                assertEquals(
                    listOf(imageUrl.encodedPath, refreshUrl.encodedPath, imageUrl.encodedPath),
                    calls.map {
                        it.target
                    },
                )
                val refresh = calls[1]
                assertEquals("POST", refresh.method)
                assertEquals("https://komiic.com", refresh.headers["Origin"])
                assertEquals(
                    setOf("$ACCESS_COOKIE=$expiring", "$REFRESH_COOKIE=active"),
                    refresh.headers["Cookie"].orEmpty().split("; ").toSet(),
                )
                assertEquals("$ACCESS_COOKIE=$access", calls[0].headers["Cookie"])
                assertEquals("$ACCESS_COOKIE=$access", calls[2].headers["Cookie"])
                assertEquals(access, network.cookieJar.get(imageUrl).single { it.name == ACCESS_COOKIE }.value)

                rejectRefresh.set(true)
                putCookie("$ACCESS_COOKIE=$expiring; Max-Age=3600; Path=/; Secure")
                assertTrue(runCatching { readImage() }.isFailure)
                assertEquals(
                    listOf(imageUrl.encodedPath, refreshUrl.encodedPath, imageUrl.encodedPath, refreshUrl.encodedPath),
                    calls.map { it.target },
                )
                assertEquals(expiring, network.cookieJar.get(imageUrl).single { it.name == ACCESS_COOKIE }.value)
                assertNull(network.cookieJar.get(imageUrl).firstOrNull { it.name == REFRESH_COOKIE })
                assertTrue(loopback.deniedRoutes.none { it.startsWith("socket:") || it == "dns:${origin.host}" })
            } finally {
                if (installedByTest) ExtensionLoader.uninstallPrivateExtension(context, PACKAGE)
                if (trustWasSet) trusted.set(originalTrust) else trusted.delete()
            }
        }
    }

    private fun token(expiresInSeconds: Long): String {
        val expires = System.currentTimeMillis() / 1000 + expiresInSeconds
        val claims = Base64.getEncoder().withoutPadding().encodeToString("""{"exp":$expires}""".encodeToByteArray())
        return "fixture.$claims.synthetic"
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val DOMAIN_FIXTURE_KEY = "komiic-cold-domain-fixture"
        const val PACKAGE = "eu.kanade.tachiyomi.extension.zh.komiic"
        const val APK_SHA256 = "25e0ec8c24cf80fa8e906ef0ed238020cff3e3511eafc49c1c085bcd2ca8572e"
        const val SIGNER = "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2"
        const val SOURCE_ID = 792_932_060_924_485_302L
        const val ACCESS_COOKIE = "komiic-access-token"
        const val REFRESH_COOKIE = "fixture-refresh"
    }
}
