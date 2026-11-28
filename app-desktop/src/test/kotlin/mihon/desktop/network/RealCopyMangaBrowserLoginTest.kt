package mihon.desktop.network

import android.content.Context
import android.content.SharedPreferences
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import eu.kanade.tachiyomi.network.CookieApplyResult
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.CookieProjectionResult
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.extension.DesktopExtensionManager
import mihon.desktop.extension.Sb07RealExtensionFixture
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.settings.GlobalNetworkMode
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

@Isolated
@Tag("real-source-account")
@EnabledOnOs(OS.WINDOWS)
@EnabledIfEnvironmentVariable(named = "MIHON_COPY_MANGA_BROWSER_JARS", matches = ".+")
@EnabledIfEnvironmentVariable(named = "MIHON_INSTALLED_SOURCE_BROWSER_NATIVE_RESOURCES", matches = ".+")
class RealCopyMangaBrowserLoginTest {
    @Test
    fun `signed plugin website shares and clears cookies on its configured origin`(@TempDir root: File) = runBlocking {
        Sb07RealExtensionFixture.isolatePreferences()
        val fixtures = File(checkNotNull(System.getenv("MIHON_COPY_MANGA_BROWSER_JARS")))
        val extensionsDir = root.resolve("extensions").apply { mkdir() }
        val pkg = "eu.kanade.tachiyomi.extension.zh.copymanga"
        listOf(".jar", ".meta.json").forEach { suffix ->
            val file = fixtures.resolve(pkg + suffix)
            file.copyTo(extensionsDir.resolve(file.name))
        }
        val originalInjekt = Injekt
        val preferences = inMemoryDesktopPreferenceStore()
        DesktopAppPreferences(preferences).globalNetworkMode.set(GlobalNetworkMode.DIRECT)
        val profile = initDesktopDIForTest(root, preferences)
        try {
            val installed = Injekt.get<DesktopExtensionManager>().installedExtensions.value.single()
            assertEquals("1.6.87", installed.versionName)
            val id = installed.registeredSources.single().sourceId
            val source = Injekt.get<SourceManager>().get(id) as HttpSource
            val manga = SManga.create().apply { url = "/comic/browser-cookie-fixture" }
            val page = source.getMangaUrl(manga).toHttpUrl()
            val login = checkNotNull(page.resolve("/h5"))
            val base = source.baseUrl.toHttpUrl()
            assertFalse(base.host == login.host)
            val runtime = Injekt.get<DesktopSourceBrowserEntryRuntime>()
            val context = assertInstanceOf(
                SourceBrowserContextResult.Ready::class.java,
                runtime.networkContext(id, source, login),
            ).context
            assertFalse(context.isolatedBrowse, "CopyManga's configured HTTPS website must use its shared cookie scope")
            assertEquals(setOf(login.host), context.cookieHosts)
            assertEquals(0, context.headersFor(login).size)
            assertSame(CookieJar.NO_COOKIES, source.client.cookieJar)
            val unusedMirror = "https://www.copy20.com/h5".toHttpUrl()
            val other = assertInstanceOf(
                SourceBrowserContextResult.Ready::class.java,
                runtime.networkContext(id, source, unusedMirror),
            ).context
            assertTrue(other.isolatedBrowse)

            val callbackType = source.javaClass.classLoader.loadClass(
                pkg + ".special.TokenProvider\$V2\$getToken\$2\$1\$1\$1\$2",
            )
            val callbackConstructor = callbackType.getDeclaredConstructor(
                AtomicBoolean::class.java,
                CancellableContinuation::class.java,
                String::class.java,
                String::class.java,
            ).apply { isAccessible = true }
            val pluginLoader = source.javaClass.classLoader
            val tokenProvider = pluginLoader.loadClass("$pkg.special.TokenProvider")
            val pluginPreferences = tokenProvider.getMethod("getPreferences")
                .invoke(tokenProvider.getField("INSTANCE").get(null)) as SharedPreferences
            val extensionsPreferences = pluginLoader.loadClass("$pkg.PreferencesKt")
            val apiOrigin = (
                extensionsPreferences.getMethod("getHttpApiDomain", SharedPreferences::class.java)
                    .invoke(null, pluginPreferences) as String
                ).toHttpUrl()
            val apiRequest = checkNotNull(apiOrigin.resolve("/api/v3/search"))
            val helper = Injekt.get<DesktopNetworkHelper>()
            val host = checkNotNull(openSourceBrowserProbeHost(Injekt.get()))
            try {
                helper.sourceSessionApplier.bindProjection(host.projectionPort()).use {
                    val navigations = host.state().navigations
                    val capturedTokens = mutableListOf<Deferred<String>>()
                    val result = verifyNativeBrowserCookieRoundTrip(
                        host,
                        helper,
                        CookieScope(windowsSiteBrowseId(id), context.cookieHosts),
                        listOf(login),
                        name = "token",
                    ) {
                        assertEquals(null, CookieManager.getInstance().getCookie(base.toString()))
                        val completed = AtomicBoolean()
                        val token = async(start = CoroutineStart.UNDISPATCHED) {
                            suspendCancellableCoroutine<String> { continuation ->
                                val callback = callbackConstructor.newInstance(
                                    completed,
                                    continuation,
                                    login.toString(),
                                    "token",
                                ) as WebViewClient
                                callback.onPageFinished(WebView(Context()), login.toString())
                            }
                        }
                        if (completed.get()) {
                            capturedTokens.add(token)
                            verifyAuthorization(source, apiRequest, pluginPreferences)
                        } else {
                            token.cancel()
                        }
                        completed.get()
                    }
                    assertEquals(true to true, result)
                    assertEquals(listOf("fixture"), capturedTokens.map { it.await() })
                    assertEquals(null, CookieManager.getInstance().getCookie(login.toString()))
                    assertEquals(null, authorizationSent(source, apiRequest))
                    val scope = CookieScope(windowsSiteBrowseId(id), context.cookieHosts)
                    val expiresAt = (System.currentTimeMillis() + Duration.ofDays(30).toMillis()) / 1000 * 1000
                    val websiteCookie = SessionCookie(
                        name = "token",
                        value = "fixture-renewed",
                        canonicalDomain = "copy4000.com",
                        hostOnly = false,
                        path = "/",
                        expiresAt = expiresAt,
                        secure = false,
                        httpOnly = false,
                        sameSite = SessionCookieSameSite.UNSPECIFIED,
                        partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
                    )
                    suspend fun browserReturn(cookie: SessionCookie?): CookieApplyResult.Applied {
                        val before = helper.cookieJar.snapshot(scope)
                        val expected = listOfNotNull(cookie)
                        assertEquals(
                            CookieProjectionResult.Applied,
                            host.projectionPort().replaceScope(
                                UUID.randomUUID().toString(),
                                before.copy(cookies = expected),
                            ),
                        )
                        val captured = checkNotNull(host.captureForReturn(before))
                        assertEquals(expected, captured.cookies)
                        return assertInstanceOf(
                            CookieApplyResult.Applied::class.java,
                            helper.sourceSessionApplier.apply(before, captured),
                        )
                    }
                    browserReturn(websiteCookie)
                    assertEquals("token=fixture-renewed", CookieManager.getInstance().getCookie(login.toString()))
                    assertEquals("Token fixture-renewed", authorizationSent(source, apiRequest))
                    val nativeToken = "v2.key.copy_manga_token"
                    pluginPreferences.edit().putString(nativeToken, websiteCookie.value).apply()
                    assertEquals("Token fixture-renewed", authorizationSent(source, apiRequest, 401))
                    assertEquals("expired:", pluginPreferences.getString(nativeToken, null))
                    assertEquals(null, authorizationSent(source, apiRequest))

                    browserReturn(null)
                    assertEquals(null, CookieManager.getInstance().getCookie(login.toString()))
                    assertEquals(null, authorizationSent(source, apiRequest))
                    val relogin = browserReturn(websiteCookie.copy(value = "fixture-after-native-rejection"))
                    assertEquals("Token fixture-after-native-rejection", authorizationSent(source, apiRequest))
                    assertEquals("expired:", pluginPreferences.getString(nativeToken, null))
                    val snapshot = relogin.snapshot
                    assertInstanceOf(
                        CookieApplyResult.Applied::class.java,
                        helper.sourceSessionApplier.clear(snapshot.scope, snapshot.revision, snapshot.epoch),
                    )
                    assertEquals(null, CookieManager.getInstance().getCookie(login.toString()))
                    assertTrue(checkNotNull(host.captureForReturn(helper.cookieJar.snapshot(scope))).cookies.isEmpty())
                    assertEquals(null, authorizationSent(source, apiRequest))
                    assertEquals(navigations, host.state().navigations)
                }
            } finally {
                host.close()
            }
        } finally {
            profile.closeAndJoin()
            Injekt = originalInjekt
        }
    }

    private fun verifyAuthorization(source: HttpSource, api: HttpUrl, preferences: SharedPreferences) {
        val enableLogin = "v2.key.enable_login"
        val copyToken = "v2.key.copy_manga_token"
        val hotToken = "v2.key.hot_manga_token"
        assertEquals(null, authorizationSent(source, api))
        preferences.edit().putBoolean(enableLogin, true).apply()
        assertEquals("Token fixture", authorizationSent(source, api))
        assertEquals(null, preferences.getString(copyToken, null))
        assertEquals(null, preferences.getString(hotToken, null))
        val apiSetting = "v2.pref.api_domain"
        val originalApi = preferences.getString(apiSetting, null)
        preferences.edit().putString(apiSetting, "api.manga2025.com").apply()
        assertEquals(null, authorizationSent(source, api.newBuilder().host("api.manga2025.com").build()))
        preferences.edit().putString(apiSetting, originalApi).apply()
        assertEquals(null, authorizationSent(source, api.newBuilder().host("unrelated.invalid").build()))
        assertEquals(
            null,
            authorizationSent(
                source,
                api.newBuilder().host("unrelated.invalid").addQueryParameter("mirror", api.host).build(),
            ),
        )
        preferences.edit().putString(copyToken, "expired:").apply()
        assertEquals(null, authorizationSent(source, api))
        assertEquals("expired:", preferences.getString(copyToken, null))
        preferences.edit().putString(copyToken, "manually-entered").apply()
        assertEquals("Token manually-entered", authorizationSent(source, api))
        preferences.edit().remove(copyToken).apply()
        assertEquals("Token fixture", authorizationSent(source, api, 401))
        assertEquals(null, preferences.getString(copyToken, null))
        assertEquals(null, authorizationSent(source, api))
    }

    private fun authorizationSent(source: HttpSource, url: HttpUrl, code: Int = 200): String? {
        var observed: Request? = null
        val http = source.client.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            observed = request
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("Fixture")
                .body("""{"code":$code,"message":"Fixture","results":{}}""".toResponseBody())
                .build()
        }.build()
        http.newCall(Request.Builder().url(url).build()).execute().close()
        return checkNotNull(observed).header("Authorization")
    }
}
