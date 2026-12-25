package eu.kanade.tachiyomi.data.sync

import android.content.pm.PackageManager
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.core.content.pm.PackageInfoCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewCompat
import eu.kanade.domain.extension.interactor.TrustExtension
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.util.CreativeComicAndroidClient
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import eu.kanade.tachiyomi.network.AndroidCookieExportResult
import eu.kanade.tachiyomi.network.AndroidCookieSessionStatus
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.data.sync.session.CreativeComicAccountProof
import mihon.data.sync.session.PlatformSessionApplyOutcome
import mihon.data.sync.session.SourceSessionPlatformAdapter
import mihon.domain.sync.security.SyncSecureStore
import mihon.domain.sync.session.SourceSessionMaterialKind
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.security.MessageDigest
import kotlin.coroutines.resume

/** Opt-in, token-only smoke. Secrets enter through a one-use target-private file, never extras. */
@RunWith(AndroidJUnit4::class)
class AndroidCreativeComicLiveSmokeInstrumentationTest {
    @Test
    fun originalPinnedCccReadsTheProtectedChapterAndImageWithAShortLivedToken() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("cccLiveSmoke") == "1")
        var phase = "input"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val inputFile = File(context.filesDir, "ccc-live-smoke-input.json")
        val secure = Injekt.get<SyncSecureStore>()
        var ownedRecord: String? = null
        var restoreRoute: (() -> Unit)? = null
        try {
            check(inputFile.length() in 1..16_384)
            val bytes = inputFile.readBytes()
            check(inputFile.delete())
            val input = try {
                JSONObject(bytes.toString(Charsets.UTF_8))
            } finally {
                bytes.fill(0)
            }
            check(input.getInt("version") == 1)
            val token = input.getString("accessToken")
            val account = input.getString("accountId")
            check(token.length in 1..8192 && token.none(Char::isISOControl))
            check(account.length in 1..128 && account.none(Char::isISOControl))
            input.remove("accessToken")
            input.remove("accountId")
            check(secure.read(AndroidCreativeComicReturnStorage.KEY) == null)
            val network = Injekt.get<NetworkHelper>()
            awaitReady(network)
            restoreRoute = routeClients(network)
            phase = "anonymous-protected-chapter"
            withContext(Dispatchers.IO) { verifyAnonymousDenial(network.client) }
            phase = "member-proof"
            val proof = CreativeComicAccountProof().verify(network.client, token, "Mozilla/5.0")
            check(proof is CreativeComicAccountProof.Result.Verified)
            check(proof.accountId == account && proof.expiresAtMillis > System.currentTimeMillis())
            println("CCC_SMOKE memberMatched=true")
            phase = "secure-authority"
            val record = AndroidCreativeComicReturnStorage.encode(token, account, proof.expiresAtMillis)
            check(secure.compareAndSet(AndroidCreativeComicReturnStorage.KEY, null, record))
            ownedRecord = record
            withPinnedSource { source ->
                phase = "directory"
                withContext(Dispatchers.IO) {
                    check(source.client.proxy?.type() == Proxy.Type.SOCKS)
                    check(source.client.cookieJar === CookieJar.NO_COOKIES)
                    val manga = SManga.create().apply { url = "137" }
                    val chapters = source.getMangaUpdate(manga, emptyList(), fetchDetails = false, fetchChapters = true)
                        .chapters
                    val chapter = chapters.single { it.url == "591" }
                    println("CCC_SMOKE chapters=${chapters.size} protectedChapterMatched=true")
                    phase = "protected-pages"
                    val pages = source.getPageList(chapter)
                    check(pages.isNotEmpty())
                    println("CCC_SMOKE pages=${pages.size}")
                    phase = "original-image-decryption"
                    val page = pages.first()
                    if (page.imageUrl.isNullOrBlank()) page.imageUrl = source.getImageUrl(page)
                    source.getImage(page).use { response ->
                        check(response.isSuccessful && response.body.contentType()?.type == "image")
                        val prefix = response.body.source().readByteArray(12)
                        val imageMagic = (prefix[0] == 0xff.toByte() && prefix[1] == 0xd8.toByte()) ||
                            prefix.copyOfRange(0, 8).contentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)) ||
                            prefix.copyOfRange(0, 3).toString(Charsets.US_ASCII) == "GIF" ||
                            (
                                prefix.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "RIFF" &&
                                    prefix.copyOfRange(8, 12).toString(Charsets.US_ASCII) == "WEBP"
                                )
                        check(imageMagic)
                        println("CCC_SMOKE imageDecoded=true imagePrefixBytes=${prefix.size}")
                    }
                }
            }
            phase = "complete"
            println("CCC_SMOKE complete=true")
        } catch (error: Throwable) {
            // Source exceptions may contain a token-bearing request or image key fragment.
            throw AssertionError("CCC live smoke phase=$phase type=${error.javaClass.simpleName}")
        } finally {
            inputFile.delete()
            try {
                ownedRecord?.let { check(secure.compareAndSet(AndroidCreativeComicReturnStorage.KEY, it, null)) }
            } finally {
                restoreRoute?.invoke()
            }
        }
    }

    @Test
    fun fixedSignedCccProductionCatalogExposesOnlyAccessToken() = runBlocking {
        check(Injekt.get<SyncSecureStore>().read(AndroidCreativeComicReturnStorage.KEY) == null)
        awaitReady(Injekt.get())
        withPinnedSource {
            val candidate = Injekt.get<SourceSessionPlatformAdapter>().candidates("ccc-fixture", 1)
                .filter { it.scope.source.sourceId == SOURCE_ID && it.scope.source.ownerPackage == PACKAGE }.single()
            check(candidate.adapterSupported) { "Pinned CCC has no production token adapter" }
            check(candidate.scope.sharingSources == setOf(candidate.scope.source))
            check(candidate.cookieContract == null)
            val material = candidate.materials.single()
            check(material.id == "accessToken" && material.key == "accessToken")
            check(material.kind == SourceSessionMaterialKind.ACCESS_TOKEN)
            check(material.origin == "https://www.creative-comic.tw:443")
            check(candidate.declaration.declaredStorage.values.flatten().toSet() == setOf("accessToken"))
        }
    }

    @Test
    fun nativeAuthorityRevocationKeepsExplicitBlankAcrossPinnedReload() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val secure = Injekt.get<SyncSecureStore>()
        val key = AndroidCreativeComicReturnStorage.KEY
        check(secure.read(key) == null)
        val legacy = AndroidCreativeComicReturnStorage.encode(
            "offline-legacy-access",
            "offline-account",
            4_102_444_800_000,
        )
        check(secure.compareAndSet(key, null, legacy))
        try {
            awaitReady(Injekt.get())
            withPinnedSource { source ->
                val authority = checkNotNull(
                    AndroidCreativeComicAccessAuthority.registration(context, source, Injekt.get(), secure),
                )
                val before = checkNotNull(authority.snapshot())
                check(before.token == "offline-legacy-access")
                val outcome = authority.replace(before, null, null) { true }
                check(outcome is PlatformSessionApplyOutcome.Applied)
                check(AndroidCreativeComicReturnStorage.read() == (true to null))
                val replacement = withTimeout(15_000) {
                    val sources = Injekt.get<SourceManager>()
                    while (sources.get(SOURCE_ID) === source) delay(20)
                    checkNotNull(sources.get(SOURCE_ID) as? HttpSource)
                }
                check(replacement.javaClass.getDeclaredField("g").getBoolean(replacement))
                check(replacement.javaClass.getDeclaredField("f").get(replacement) == null)
                check(authority.snapshot() == null)
            }
            withPinnedSource { source ->
                val authority = checkNotNull(
                    AndroidCreativeComicAccessAuthority.registration(context, source, Injekt.get(), secure),
                )
                check(checkNotNull(authority.snapshot()).token == null)
                check(AndroidCreativeComicReturnStorage.read() == (true to null))
                check(source.javaClass.getDeclaredField("g").getBoolean(source))
                check(source.javaClass.getDeclaredField("f").get(source) == null)
            }
        } finally {
            val owned = secure.read(key)
            check(owned != null && secure.compareAndSet(key, owned, null))
        }
    }

    @Test
    fun nativeReturnAcceptsOnlyTheSixObservedStatisticsCookies() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val network = Injekt.get<NetworkHelper>()
        awaitReady(network)
        val urls = setOf("https://www.creative-comic.tw/".toHttpUrl(), "https://api.creative-comic.tw/".toHttpUrl())
        val scope = CookieScope("ccc-statistics-fixture", urls.mapTo(linkedSetOf()) { it.host })
        fun cookies() = (network.cookieJar.exportSession(scope, urls) as AndroidCookieExportResult.Exported)
            .snapshot.cookies
        check(cookies().isEmpty())
        val definitions = listOf(
            "_ga" to "creative-comic.tw",
            "_ga_MM3XQ691MT" to "creative-comic.tw",
            "_fbp" to "creative-comic.tw",
            "_gcl_au" to "creative-comic.tw",
            "__lt__cid" to "www.creative-comic.tw",
            "__lt__sid" to "www.creative-comic.tw",
        )
        suspend fun setCookie(
            header: String,
            native: CookieManager = CookieManager.getInstance(),
            url: String = "https://www.creative-comic.tw/",
        ) = withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine { continuation ->
                native.setCookie(url, header) { accepted ->
                    if (continuation.isActive) continuation.resume(accepted)
                }
            }.also { check(it) }
        }
        val neighbor = "https://neighbor.creative-comic.tw/"
        try {
            setCookie("ccc-neighbor-fixture=retained; Path=/; Max-Age=3600", url = neighbor)
            definitions.forEach { (name, domain) ->
                val sameSite = if (name == "_fbp") "; SameSite=Lax" else ""
                setCookie("$name=statistics-fixture; Domain=$domain; Path=/; Max-Age=3600$sameSite")
            }
            check(cookies().size == 6)
            withPinnedSource { source ->
                val entry = AndroidCreativeComicBrowserReturn.open(context, source.id, source.baseUrl)
                check(entry.relevant && !entry.preparationFailed && entry.session != null) {
                    "Observed native statistics prevented the declared token-only return"
                }
                val contract = checkNotNull(Injekt.get<AndroidCreativeComicReturnContracts>().find(source))
                val beforeCookies = cookies().toSet()
                try {
                    val candidate = withContext(Dispatchers.Main.immediate) {
                        val view = WebView(context)
                        check(entry.session.bind(view))
                        check(WebViewCompat.getProfile(view).name.startsWith("mihon-ccc-candidate-"))
                        WebViewCompat.getProfile(view).cookieManager
                    }
                    definitions.forEach { (name, domain) ->
                        val sameSite = if (name == "_fbp") "; SameSite=Lax" else ""
                        setCookie("$name=candidate-fixture; Domain=$domain; Path=/; Max-Age=3600$sameSite", candidate)
                    }
                    check(entry.session.lease.hasOnlyNonAccountCookies(contract))
                    setCookie("unknown-account-cookie=reject; Path=/; Max-Age=3600", candidate)
                    check(!entry.session.lease.hasOnlyNonAccountCookies(contract))
                    setCookie("unknown-account-cookie=; Path=/; Max-Age=0", candidate)
                    check(entry.session.lease.hasOnlyNonAccountCookies(contract))
                    setCookie("_ga=candidate-fixture; Domain=creative-comic.tw; Path=/book; Max-Age=3600", candidate)
                    check(!entry.session.lease.hasOnlyNonAccountCookies(contract))
                    setCookie("_ga=; Domain=creative-comic.tw; Path=/book; Max-Age=0", candidate)
                    check(entry.session.lease.hasOnlyNonAccountCookies(contract))
                    setCookie(
                        "_ga=candidate-fixture; Domain=creative-comic.tw; Path=/; Max-Age=3600; Secure",
                        candidate,
                    )
                    check(!entry.session.lease.hasOnlyNonAccountCookies(contract))
                    check(cookies().toSet() == beforeCookies)
                } finally {
                    withContext(Dispatchers.Main.immediate) { entry.session.cancel() }
                }
                setCookie("_ga=statistics-fixture; Domain=creative-comic.tw; Path=/; Max-Age=3600; Secure")
                check(cookies().single { it.key.name == "_ga" }.secure)
                val rejected = AndroidCreativeComicBrowserReturn.open(context, source.id, source.baseUrl)
                rejected.session?.let { withContext(Dispatchers.Main.immediate) { it.cancel() } }
                check(rejected.relevant && rejected.preparationFailed && rejected.session == null) {
                    "An unobserved Cookie attribute entered the token-only return"
                }
                check(
                    CookieManager.getInstance().getCookie(neighbor).orEmpty().contains("ccc-neighbor-fixture=retained"),
                )
            }
        } finally {
            definitions.forEach { (name, domain) -> setCookie("$name=; Domain=$domain; Path=/; Max-Age=0") }
            setCookie("ccc-neighbor-fixture=; Path=/; Max-Age=0", url = neighbor)
            check(cookies().isEmpty())
        }
    }

    private suspend fun awaitReady(network: NetworkHelper) = withTimeout(15_000) {
        while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(20)
        while (CreativeComicAndroidClient.clearAdmissionStatus !=
            CreativeComicAndroidClient.ClearAdmissionStatus.Ready
        ) {
            delay(20)
        }
    }

    private suspend fun withPinnedSource(action: suspend (HttpSource) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val apk = File(checkNotNull(context.externalCacheDir), "tachiyomi-zh.creativecomic-v1.6.4.apk")
        check(apk.length() == 65_455L && sha256(apk.readBytes()) == APK_SHA256)
        @Suppress("DEPRECATION")
        val identity = checkNotNull(
            context.packageManager.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES),
        )
        check(identity.packageName == PACKAGE && PackageInfoCompat.getLongVersionCode(identity) == VERSION)
        check(sha256(checkNotNull(identity.signingInfo).apkContentsSigners.single().toByteArray()) == SIGNER)
        check(ExtensionLoader.getExtensionPackageInfoFromPkgName(context, PACKAGE) == null)
        val preference = Injekt.get<SourcePreferences>().trustedExtensions()
        val before = preference.get()
        val wasSet = preference.isSet()
        val manager = Injekt.get<ExtensionManager>()
        val sources = Injekt.get<SourceManager>()
        var installed = false
        try {
            Injekt.get<TrustExtension>().trust(PACKAGE, VERSION, SIGNER)
            installed = ExtensionLoader.installPrivateExtensionFile(context, apk)
            check(installed)
            val source = withTimeout(15_000) {
                while (true) {
                    val current = sources.get(SOURCE_ID) as? HttpSource
                    if (current != null && manager.installedExtensionsFlow.value.any { extension ->
                            extension.pkgName == PACKAGE && extension.sources.any { it === current }
                        }
                    ) {
                        return@withTimeout current
                    }
                    delay(20)
                }
                @Suppress("UNREACHABLE_CODE")
                error("Unreachable")
            }
            check(source.javaClass.name == "keiyoushi.source.Generated")
            check(source.baseUrl.trimEnd('/') == "https://www.creative-comic.tw")
            check(manager.sourceSessionTrust(source).trusted)
            action(source)
        } finally {
            try {
                if (installed) {
                    manager.installedExtensionsFlow.value.singleOrNull { it.pkgName == PACKAGE }?.let {
                        manager.uninstallExtension(it)
                    }
                    withTimeout(15_000) {
                        while (sources.get(SOURCE_ID) != null) delay(20)
                    }
                    ExtensionLoader.uninstallPrivateExtension(context, PACKAGE)
                }
            } finally {
                if (wasSet) preference.set(before) else preference.delete()
            }
        }
    }

    private fun routeClients(network: NetworkHelper): () -> Unit {
        val originals = listOf("client", "nonCloudflareClient", "cloudflareClient").associate { name ->
            val field = NetworkHelper::class.java.getDeclaredField(name).apply { isAccessible = true }
            field to field.get(network) as OkHttpClient
        }
        originals.forEach { (field, client) ->
            field.set(
                network,
                client.newBuilder().proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 10808)))
                    .cache(null).cookieJar(CookieJar.NO_COOKIES).build(),
            )
        }
        return { originals.forEach { (field, client) -> field.set(network, client) } }
    }

    private fun verifyAnonymousDenial(client: OkHttpClient) {
        val plain = client.newBuilder().apply {
            interceptors().clear()
            networkInterceptors().clear()
        }
            .cookieJar(CookieJar.NO_COOKIES).authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
            .followRedirects(false).followSslRedirects(false).cache(null).build()
        plain.newCall(
            Request.Builder().url("https://api.creative-comic.tw/book/chapter/591")
                .header("Accept", "application/json").header("device", "web_desktop")
                .header("User-Agent", "Mozilla/5.0").build(),
        ).execute().use { response ->
            val source = response.body.source()
            source.request(65_537)
            check(source.buffer.size <= 65_536)
            val code = JSONObject(source.readUtf8()).optInt("code", -1)
            println("CCC_SMOKE anonymousHttp=${response.code} anonymousBusiness=$code")
            check(response.code in setOf(200, 401, 403, 500) && code in setOf(401, 403))
        }
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private companion object {
        const val PACKAGE = "eu.kanade.tachiyomi.extension.zh.creativecomic"
        const val VERSION = 106004L
        const val SOURCE_ID = 8_346_821_279_138_091_413L
        const val SIGNER = "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2"
        const val APK_SHA256 = "5e37b7e20b846e561de47dc9e0aaefd49949b3a4aefb9e84d4d589e88ced636e"
    }
}
