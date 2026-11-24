package eu.kanade.tachiyomi.data.sync

import android.os.Build
import android.webkit.CookieManager
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.domain.extension.interactor.TrustExtension
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import eu.kanade.tachiyomi.network.AndroidCookieChanges
import eu.kanade.tachiyomi.network.AndroidCookieSessionStatus
import eu.kanade.tachiyomi.network.AndroidCookieSessions
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.data.sync.session.PlatformSessionApplyOutcome
import mihon.data.sync.session.SourceSessionPlatformAdapter
import mihon.domain.sync.session.CopyMangaWebsiteSession
import mihon.domain.sync.session.SourceSessionAccountIdentity
import mihon.domain.sync.session.SourceSessionCookieContracts
import mihon.domain.sync.session.SourceSessionLogoutTicket
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.security.MessageDigest
import kotlin.coroutines.resume

/** A fresh test-only profile loaded with the real signed CopyManga 1.6.87 extension. */
class AndroidCopyMangaWebsiteSessionInstrumentationTest {
    @Test
    fun appliesWebsiteBearerVerifiesActualRequestAndRevokesOnlyNativeRootDomainCookie() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("copyWebsiteAcceptance") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "app.mihon.desktop.fork.dev" && Build.HARDWARE in setOf("ranchu", "goldfish"))
        val extensionManager = Injekt.get<ExtensionManager>()
        val sources = Injekt.get<SourceManager>()
        val network = Injekt.get<NetworkHelper>()
        withTimeout(15_000) {
            extensionManager.isInitialized.first { it }
            sources.isInitialized.first { it }
            while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(25)
        }
        val identity = CopyMangaWebsiteSession.source
        val cache = checkNotNull(context.externalCacheDir)
        val apk = File(cache, "tachiyomi-zh.copymanga-v1.6.87.apk")
        val hash = MessageDigest.getInstance("SHA-256").digest(apk.readBytes()).joinToString("") { "%02x".format(it) }
        check(hash == "b05df0a61a305cf7025c99a277767d192a253437c34f7b0f69a58527c67cf298")
        check(ExtensionLoader.getExtensionPackageInfoFromPkgName(context, identity.ownerPackage) == null)
        Injekt.get<TrustExtension>().trust(identity.ownerPackage, 87L, identity.signerSha256)
        check(ExtensionLoader.installPrivateExtensionFile(context, apk))
        val source = withTimeout(15_000L) {
            while (sources.get(identity.sourceId) == null) delay(25L)
            sources.get(identity.sourceId) as HttpSource
        }
        assertTrue(extensionManager.sourceSessionTrust(source).trusted)
        val host = CopyMangaWebsiteSession.ORIGIN.toHttpUrl()
        verifyWebsiteReturnMarksDirty(host)
        val token = "copy-manga-android-fixture"
        val fixture = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.headers["Cookie"] != null || request.headers["Authorization"] != "Token $token") {
                    return MockResponse.Builder().code(401).build()
                }
                return when (request.method to request.url.encodedPath) {
                    "GET" to CopyMangaWebsiteSession.IDENTITY_PATH -> MockResponse.Builder()
                        .addHeader("Content-Type", "application/json")
                        .body("""{"code":200,"results":{"user_id":"42","username":"fixture-member"}}""").build()
                    "POST" to CopyMangaWebsiteSession.LOGOUT_PATH -> MockResponse.Builder()
                        .addHeader("Set-Cookie", "token=0; Domain=.copy4000.com; Path=/; Max-Age=0")
                        .addHeader("Set-Cookie", "neighbor=0; Path=/; Max-Age=0").build()
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }
        AndroidSignedSourceLoopback(cache, network, setOf(host.host), fixture).use { loopback ->
            loopback.installRoutes()
            val adapter = Injekt.get<SourceSessionPlatformAdapter>() as AndroidSourceSessionPlatformAdapter
            val candidate = adapter.candidates("copy-test", 1L).single { it.scope.source == identity }
            assertTrue(candidate.adapterSupported)
            assertTrue(adapter.supportsHotApply(identity.sourceId))
            val empty = checkNotNull(adapter.capture(candidate))
            assertEquals(SourceSessionAccountIdentity.Unknown, empty.account)
            assertTrue(empty.cookies.isEmpty())
            val native = CookieManager.getInstance()
            nativeSet(host.toString(), "neighbor=retained; Path=/")
            val now = System.currentTimeMillis()
            val remote = SessionCookie(
                "token", token, "copy4000.com", false, "/", (now / 1000 + 3600) * 1000,
                false, false, SessionCookieSameSite.UNSPECIFIED,
                partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
            )
            try {
                val rejected = adapter.apply(
                    candidate,
                    listOf(remote.copy(value = "non-member")),
                    emptyList(),
                    false,
                    emptyList(),
                )
                assertTrue(rejected is PlatformSessionApplyOutcome.Failed)
                assertTrue(checkNotNull(AndroidCookieSessions.captureCopyMangaWebsiteCookies()).isEmpty())
                val installed = adapter.apply(candidate, listOf(remote), emptyList(), false, emptyList())
                assertTrue(installed is PlatformSessionApplyOutcome.Applied)
                val before = checkNotNull(adapter.capture(candidate))
                assertEquals(listOf(remote), before.cookies)
                assertTrue(before.account is SourceSessionAccountIdentity.Known)
                assertTrue(before.canPublish)
                assertTrue(native.getCookie(host.toString()).orEmpty().contains("neighbor=retained"))

                val ticket = SourceSessionLogoutTicket(
                    "logout", "copy-test", 1L, before.canonicalScopeKey, identity, candidate.catalogRevision,
                    "record", "epoch", "digest", before.localOperationGeneration, now, now + 60_000,
                )
                assertTrue(adapter.executeLogout(candidate, ticket) { true } is AndroidSourceLogoutResult.Verified)
                val after = checkNotNull(adapter.capture(candidate))
                assertTrue(after.cookies.isEmpty())
                assertEquals(SourceSessionAccountIdentity.Unknown, after.account)
                assertFalse(native.getCookie(host.toString()).orEmpty().contains("token="))
                assertTrue(native.getCookie(host.toString()).orEmpty().contains("neighbor=retained"))
                assertTrue(loopback.deniedRoutes.isEmpty())
            } finally {
                nativeSet(host.toString(), "token=; Domain=.copy4000.com; Path=/; Max-Age=0")
                nativeSet(host.toString(), "neighbor=; Path=/; Max-Age=0")
            }
        }
    }

    private suspend fun verifyWebsiteReturnMarksDirty(host: HttpUrl) = coroutineScope {
        val scope = CopyMangaWebsiteSession.cookieContract.canonicalScopeKey()
        val observed = SourceSessionCookieContracts.production().observedKeysByScope()
        val ready = CompletableDeferred<Unit>()
        val update = async {
            AndroidCookieChanges.localChanges.revisions(observed) { "fixture-authorization" }
                .onEach { ready.complete(Unit) }
                .first { scope in it }
        }
        withTimeout(5_000L) {
            ready.await()
            val visit = AndroidCookieChanges.openWebView(host)
            AndroidCookieChanges.returnFromWebView(visit)
            check(scope in update.await())
        }
    }

    private suspend fun nativeSet(url: String, line: String) = withTimeout(5_000L) {
        withContext(Dispatchers.Main) {
            val changed = suspendCancellableCoroutine<Boolean> { continuation ->
                CookieManager.getInstance().setCookie(url, line) {
                    if (continuation.isActive) continuation.resume(it)
                }
            }
            check(changed)
            CookieManager.getInstance().flush()
        }
    }
}
