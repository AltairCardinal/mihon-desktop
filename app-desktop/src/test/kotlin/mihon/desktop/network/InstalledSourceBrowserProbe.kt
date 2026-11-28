package mihon.desktop.network

import android.webkit.CookieManager
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.window.launchApplication
import eu.kanade.tachiyomi.network.CookieApplyResult
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.CookieProjectionResult
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.extension.DesktopExtensionManager
import mihon.desktop.extension.InstalledExtension
import mihon.desktop.extension.Sb07RealExtensionFixture
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.DesktopPlatformPaths
import mihon.desktop.platform.browser.DesktopSourceBrowserController
import mihon.desktop.platform.browser.DesktopSourceBrowserPurpose
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.settings.GlobalNetworkMode
import mihon.desktop.ui.browser.DesktopSourceBrowserRuntimeHost
import mihon.desktop.ui.cloudflare.DesktopChallengeHomeAction
import mihon.desktop.ui.cloudflare.DesktopChallengeLoginController
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import tachiyomi.domain.source.service.SourceLoginRequest
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.UUID

@Isolated
@Tag("real-source-account")
@EnabledOnOs(OS.WINDOWS)
@EnabledIfEnvironmentVariable(named = "MIHON_INSTALLED_SOURCE_BROWSER_JARS", matches = ".+")
class InstalledSourceBrowserProbe {
    @Test
    fun `installed plugin clients consume and clear a synthetic browser cookie`(@TempDir root: File) = runBlocking {
        probe(root, details = false)
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MIHON_INSTALLED_SOURCE_BROWSER_DETAIL_PROBE", matches = "1")
    fun `installed detail targets consume and clear a synthetic browser cookie`(@TempDir root: File) = runBlocking {
        probe(root, details = true)
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MIHON_JM_LIVE_VERIFICATION", matches = "1")
    fun `signed JM extension opens its live verification host and returns without importing the browser session`(
        @TempDir root: File,
    ) = runBlocking<Unit> {
        Sb07RealExtensionFixture.isolatePreferences()
        val pkg = "eu.kanade.tachiyomi.extension.zh.jinmantiantang"
        val originals = File(checkNotNull(System.getenv("MIHON_INSTALLED_SOURCE_BROWSER_JARS")))
        val destination = root.resolve("extensions").apply { mkdir() }
        for (suffix in listOf(".jar", ".meta.json")) {
            originals.resolve(pkg + suffix).copyTo(destination.resolve(pkg + suffix))
        }
        val previous = Injekt
        val preferences = inMemoryDesktopPreferenceStore()
        DesktopAppPreferences(preferences).globalNetworkMode.set(GlobalNetworkMode.SYSTEM)
        val profile = initDesktopDIForTest(root, preferences)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val installed = Injekt.get<DesktopExtensionManager>().installedExtensions.value.single { it.pkgName == pkg }
            assertEquals("1.6.64", installed.versionName)
            assertEquals("c0a1879c7fb13e0c3b1e1fac41c6f1fab23d266d93cb18ea586fc0dba316f67e", installed.artifactSha256)
            val source = Injekt.get<SourceManager>().get(6286738698187452081L) as HttpSource
            val site = source.baseUrl.toHttpUrl()
            assertEquals("18comic.vip", site.host)
            val controller = Injekt.get<DesktopSourceBrowserController>()
            val helper = Injekt.get<DesktopNetworkHelper>()
            val cookieScope = CookieScope("jm-verification", setOf(site.host))
            val before = helper.cookieJar.snapshot(cookieScope)
            val dependencies = DesktopUiDependencies.fromInjekt()
            val app = scope.launchApplication {
                CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                    DesktopSourceBrowserRuntimeHost(
                        controller,
                        Injekt.get(),
                        Injekt.get(),
                        Injekt.get(),
                        visible = false,
                    )
                }
            }
            try {
                val manager = Injekt.get<CloudflareChallengeManager>()
                val challenge = manager.publish(SourceLoginRequest(site, emptySet(), 60_000), requestingExtension = pkg)
                val result = DesktopChallengeLoginController(manager).execute(
                    { challenge },
                    challenge,
                    DesktopChallengeHomeAction.OpenInApp,
                )
                assertTrue(result.dismiss, "Browser did not open: ${challenge.state.value}")
                val session = checkNotNull(controller.activeSession.value)
                assertTrue(session.verificationPage && session.isolatedBrowse)
                assertEquals(site.host, session.displayHost)
                controller.returnToApp()
                withTimeout(20_000) { controller.activeSession.first { it == null } }
                val after = helper.cookieJar.snapshot(cookieScope)
                assertEquals(before.cookies, after.cookies)
                assertEquals(before.revision, after.revision)
                assertEquals(before.epoch, after.epoch)
            } finally {
                controller.closeAndJoin()
                app.cancel()
                withTimeout(10_000) { app.join() }
            }
        } finally {
            scope.cancel()
            profile.closeAndJoin()
            Injekt = previous
        }
    }

    private suspend fun probe(root: File, details: Boolean) {
        Sb07RealExtensionFixture.isolatePreferences()
        val originals = File(checkNotNull(System.getenv("MIHON_INSTALLED_SOURCE_BROWSER_JARS")))
        val jars = checkNotNull(originals.listFiles { file -> file.isFile && file.extension == "jar" })
        check(jars.isNotEmpty()) { "Supply a directory containing the installed plugin JARs and their sidecars" }
        val destination = root.resolve("extensions").apply { mkdir() }
        jars.forEach { jar ->
            jar.copyTo(destination.resolve(jar.name))
            val metadata = originals.resolve("${jar.nameWithoutExtension}.meta.json")
            if (metadata.isFile) metadata.copyTo(destination.resolve(metadata.name))
        }

        val originalInjekt = Injekt
        val preferences = inMemoryDesktopPreferenceStore()
        DesktopAppPreferences(preferences).globalNetworkMode.set(GlobalNetworkMode.DIRECT)
        val profile = initDesktopDIForTest(root, preferences)
        var native: WindowsSourceBrowserHost? = null
        var lease: AutoCloseable? = null
        try {
            val extensions = Injekt.get<DesktopExtensionManager>().installedExtensions.value.sortedBy { it.pkgName }
            val helper = Injekt.get<DesktopNetworkHelper>()
            val runtime = Injekt.get<DesktopSourceBrowserEntryRuntime>()
            val sourceManager = Injekt.get<SourceManager>()
            assertEquals(jars.map { it.nameWithoutExtension }.toSet(), extensions.map { it.pkgName }.toSet())
            val host = openSourceBrowserProbeHost(Injekt.get()).also { native = it }
            lease = host?.let { helper.sourceSessionApplier.bindProjection(it.projectionPort()) }
            val navigations = host?.state()?.navigations
            if (details) {
                probeDetails(extensions, sourceManager, runtime, helper, checkNotNull(host))
                assertEquals(navigations, host.state().navigations)
                return
            }

            val findings = extensions.flatMap { extension ->
                extension.registeredSources.map { registration ->
                    val id = registration.sourceId
                    val source = sourceManager.get(id) as HttpSource
                    val target = source.baseUrl.toHttpUrl()
                    val client = source.client
                    val managed = helper.clientForSource(id)
                    val context = runtime.networkContext(id, source, target)
                    val shared = (context as? SourceBrowserContextResult.Ready)?.context
                        ?.takeUnless { it.isolatedBrowse }
                    val contextStatus = when (context) {
                        is SourceBrowserContextResult.Ready ->
                            if (context.context.isolatedBrowse) "isolated" else "shared"
                        is SourceBrowserContextResult.Unsupported -> context.reason.name
                    }
                    val syntheticName = "mihon_browser_probe"
                    val usesForumCookies = extension.pkgName == "eu.kanade.tachiyomi.extension.all.ehentai"
                    val usesForumAbi = usesForumCookies && extension.versionName == "1.4.29"
                    val usesWebsiteCookies = extension.pkgName == "eu.kanade.tachiyomi.extension.zh.copymanga"
                    val usesWebsiteDns = extension.pkgName == "eu.kanade.tachiyomi.extension.zh.picacomic"
                    val forum = "https://forums.e-hentai.org/".toHttpUrl()
                    val cookieTarget = if (usesForumCookies) forum else target
                    fun hasCookie(): Boolean = when {
                        usesForumAbi -> CookieManager.getInstance().getCookie(cookieTarget.toString())
                            .orEmpty().split("; ").any { it.substringBefore('=') == syntheticName }
                        usesForumCookies -> managed.cookieJar.loadForRequest(forum).any { it.name == syntheticName }
                        usesWebsiteCookies -> helper.cookieJar.get(cookieTarget).any { it.name == syntheticName }
                        else -> client.cookieJar.loadForRequest(cookieTarget).any { it.name == syntheticName }
                    }
                    val (seeded, cleared) = if (host != null && shared != null) {
                        verifyNativeBrowserCookieRoundTrip(
                            host,
                            helper,
                            CookieScope(windowsSiteBrowseId(id), shared.cookieHosts + target.host),
                            if (usesForumCookies) listOf(target, forum) else listOf(target),
                            syntheticName,
                            ::hasCookie,
                        )
                    } else {
                        helper.cookieJar.receiveSetCookie(
                            cookieTarget,
                            listOf("$syntheticName=fixture; SameSite=Lax; Path=/"),
                        )
                        val seeded = hasCookie()
                        helper.cookieJar.clearDomains(setOf(cookieTarget.host))
                        seeded to !hasCookie()
                    }
                    val cookieAuthorityValid = when {
                        usesForumCookies || usesWebsiteCookies || usesWebsiteDns -> {
                            val expected = if (usesForumCookies) setOf(target.host, forum.host) else setOf(target.host)
                            val other = if (usesWebsiteDns) {
                                "https://picaapi.picacomic.com/"
                            } else {
                                "https://unrelated.invalid/"
                            }
                            val otherContext = runtime.networkContext(id, source, other.toHttpUrl())
                            val recovery = runtime.networkContext(
                                id,
                                source,
                                target,
                                DesktopSourceBrowserPurpose.LoginRecovery,
                            )
                            val authority = when {
                                usesForumCookies || usesWebsiteCookies -> client.cookieJar === CookieJar.NO_COOKIES
                                else -> client.cookieJar === managed.cookieJar && client.dns !== managed.dns
                            }
                            val forumShared = !usesForumCookies ||
                                (runtime.networkContext(id, source, forum) as? SourceBrowserContextResult.Ready)
                                    ?.context?.isolatedBrowse == false
                            authority && forumShared && shared?.cookieHosts == expected && shared.headers.size == 0 &&
                                (otherContext as? SourceBrowserContextResult.Ready)?.context?.isolatedBrowse != false &&
                                recovery == SourceBrowserContextResult.Unsupported(
                                    SourceBrowserContextFailure.SourceClientUnsupported,
                                )
                        }
                        else -> client.cookieJar === managed.cookieJar
                    }
                    val evidence = listOf(
                        extension.pkgName,
                        id.toString(),
                        target.host,
                        "jar=${client.cookieJar === managed.cookieJar}",
                        "dns=${client.dns === managed.dns}",
                        "app=${client.interceptors == managed.interceptors}",
                        "network=${client.networkInterceptors == managed.networkInterceptors}",
                        "headers=${source.headers.names().sorted().joinToString(",")}",
                        "context=$contextStatus",
                        "cookie=$seeded/$cleared",
                        "authority=$cookieAuthorityValid",
                        "native=${host != null && shared != null}",
                    ).joinToString("\t")
                    println(evidence)
                    Triple(contextStatus, seeded && cleared && cookieAuthorityValid, evidence)
                }
            }
            assertTrue(findings.isNotEmpty())
            assertEquals(navigations, host?.state()?.navigations)
            val failures = findings.filter { (mode, cookie) -> mode != "shared" || !cookie }
            assertTrue(failures.isEmpty(), failures.joinToString("\n") { it.third })
        } finally {
            try {
                lease?.close()
                native?.close()
            } finally {
                profile.closeAndJoin()
                Injekt = originalInjekt
            }
        }
    }

    private suspend fun probeDetails(
        extensions: List<InstalledExtension>,
        sourceManager: SourceManager,
        runtime: DesktopSourceBrowserEntryRuntime,
        helper: DesktopNetworkHelper,
        host: WindowsSourceBrowserHost,
    ) {
        val failures = mutableListOf<String>()
        for (extension in extensions) {
            val pkg = extension.pkgName.substringAfter("eu.kanade.tachiyomi.extension.")
            val installed = "${extension.pkgName}\t${extension.versionName}"
            extension.sources.filterNot { source -> extension.registeredSources.any { it.source === source } }
                .forEach { source -> println("$installed\t${source.id}\tdetail=not-registered") }
            for (registration in extension.registeredSources) {
                val id = registration.sourceId
                val source = sourceManager.get(id) as? HttpSource
                val detail = "$installed\t$id"
                if (source == null) {
                    println("$detail\tdetail=not-visible-as-http-source")
                    continue
                }
                val base = source.baseUrl.toHttpUrl()
                val manga = SManga.create().apply { url = detailFixtureUrl(pkg) }
                val link = runCatching { source.getMangaUrl(manga) }
                val target = link.getOrNull()?.toHttpUrlOrNull()
                if (target == null) {
                    val reason = link.exceptionOrNull()?.javaClass?.simpleName ?: "not-http-url"
                    println("$detail\tbase=${base.host}\tdetail=no-usable-url\treason=$reason")
                    continue
                }
                val context = runtime.networkContext(id, source, target)
                val mode = when (context) {
                    is SourceBrowserContextResult.Ready ->
                        if (context.context.isolatedBrowse) "isolated" else "shared"
                    is SourceBrowserContextResult.Unsupported -> context.reason.name
                }
                val contextHosts = (context as? SourceBrowserContextResult.Ready)?.context?.cookieHosts.orEmpty()
                val scope = CookieScope(windowsSiteBrowseId(id), contextHosts + target.host)
                val name = "mihon_browser_detail_probe"
                val expectedWebsite = detailWebHosts[pkg]?.takeUnless {
                    pkg == "zh.manhuaren" && extension.versionName == "1.4.19"
                }
                val separateWebsite = expectedWebsite != null
                val baseMarker = "mihon_browser_base_probe"
                if (separateWebsite) {
                    helper.cookieJar.receiveSetCookie(base, listOf("$baseMarker=fixture; Path=/; SameSite=Lax"))
                }
                val roundTrip = if (mode == "shared") {
                    runCatching {
                        verifyNativeBrowserCookieRoundTrip(host, helper, scope, listOf(target), name) {
                            val cookies = when (pkg) {
                                "all.ehentai", "zh.copymanga" -> {
                                    val header = CookieManager.getInstance().getCookie(target.toString()).orEmpty()
                                    return@verifyNativeBrowserCookieRoundTrip header.split("; ")
                                        .any { it.substringBefore('=') == name }
                                }
                                else -> source.client.cookieJar.loadForRequest(target)
                            }
                            cookies.any { it.name == name }
                        }
                    }
                } else {
                    null
                }
                val boundary = !separateWebsite || (
                    scope.allowedHosts == setOf(expectedWebsite) && target.host == expectedWebsite &&
                        target.isHttps && target.port == 443 &&
                        (context as? SourceBrowserContextResult.Ready)?.context?.headersFor(target)?.size == 0 &&
                        unrelatedOriginsStayIsolated(runtime, id, source, target) &&
                        helper.cookieJar.get(base).any { it.name == baseMarker }
                    )
                val result = roundTrip?.getOrNull()
                val cookieStatus = when {
                    result != null -> "${result.first}/${result.second}"
                    roundTrip != null -> roundTrip.exceptionOrNull()?.javaClass?.simpleName
                    else -> "unverified"
                }
                val route = target.newBuilder().query(null).fragment(null).build()
                val row = "$detail\tbase=${base.host}\ttarget=$route\tcontext=$mode" +
                    "\tscope=${scope.allowedHosts.sorted().joinToString(",")}\tcookie=$cookieStatus\tboundary=$boundary"
                println(row)
                if (result != (true to true) || !boundary) failures.add(row)
            }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    private fun unrelatedOriginsStayIsolated(
        runtime: DesktopSourceBrowserEntryRuntime,
        id: Long,
        source: HttpSource,
        target: HttpUrl,
    ): Boolean = listOf(
        target.newBuilder().host("unrelated.invalid").build(),
        target.newBuilder().host("${target.host}.invalid").build(),
        target.newBuilder().host("other.${target.host}").build(),
        target.newBuilder().scheme("http").port(80).build(),
        target.newBuilder().port(8443).build(),
    ).all { alternate ->
        val isolated = runtime.networkContext(id, source, alternate) as? SourceBrowserContextResult.Ready
        isolated?.context?.isolatedBrowse == true
    }

    private fun detailFixtureUrl(packageSuffix: String): String = when (packageSuffix) {
        "all.ehentai" -> "/g/123456/0123456789/"
        "all.nhentai", "all.nhentaixxx" -> "/g/123456/"
        "all.nhentaicom" -> "/en/comic/123456/"
        "zh.comicabc" -> "/comic/123456.html"
        "zh.copymanga" -> "/comic/browser-cookie-fixture"
        "zh.jinmantiantang" -> "/album/123456"
        "zh.manhuagui" -> "/comic/123456/"
        "zh.manhuaren" -> "/v1/manga/getDetail?mangaId=123456"
        "zh.manhuawu" -> "/comic/123456/"
        "zh.picacomic" -> "https://picaapi.picacomic.com/comics/0123456789abcdef01234567"
        "zh.tencentcomics" -> "/Comic/comicInfo/id/123456"
        "zh.wnacg" -> "/photos-index-aid-123456.html"
        "zh.zaimanhua" -> "123456"
        "zh.zerobyw" -> "/pc/details/?kuid=23347"
        else -> error("Supply the saved manga URL format for $packageSuffix")
    }

    private companion object {
        val detailWebHosts = mapOf(
            "zh.copymanga" to "www.copy4000.com",
            "zh.manhuagui" to "m.manhuagui.com",
            "zh.manhuaren" to "www.manhuaren.com",
            "zh.manhuawu" to "m.mhua5.com",
            "zh.zaimanhua" to "m.zaimanhua.com",
        )
    }
}

internal suspend fun openSourceBrowserProbeHost(paths: DesktopPlatformPaths): WindowsSourceBrowserHost? {
    val resources = System.getenv("MIHON_INSTALLED_SOURCE_BROWSER_NATIVE_RESOURCES") ?: return null
    val opened = WindowsSourceBrowserHost.open(paths, visible = false, resourceDirectory = File(resources))
    return when (opened) {
        is WindowsSourceBrowserHost.OpenResult.Opened -> opened.host
        is WindowsSourceBrowserHost.OpenResult.CleanupPending -> {
            opened.host.close()
            error("Native browser initialization left cleanup pending")
        }
        is WindowsSourceBrowserHost.OpenResult.Unavailable -> error("Native browser unavailable: ${opened.reason}")
    }
}

internal suspend fun verifyNativeBrowserCookieRoundTrip(
    native: WindowsSourceBrowserHost,
    helper: DesktopNetworkHelper,
    scope: CookieScope,
    urls: List<HttpUrl>,
    name: String,
    hasCookie: () -> Boolean,
): Pair<Boolean, Boolean> {
    val expiresAt = System.currentTimeMillis() + 3_600_000
    val cookies = urls.map { url ->
        SessionCookie(
            name = name,
            value = "fixture",
            canonicalDomain = url.host,
            hostOnly = true,
            path = "/",
            expiresAt = expiresAt,
            secure = url.isHttps,
            httpOnly = true,
            sameSite = SessionCookieSameSite.LAX,
            partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
        )
    }
    val base = helper.cookieJar.snapshot(scope)
    assertEquals(
        CookieProjectionResult.Applied,
        native.projectionPort().replaceScope(UUID.randomUUID().toString(), base.copy(cookies = cookies)),
    )
    val captured = checkNotNull(native.captureForReturn(base))
    assertEquals(
        urls.map { it.host }.toSet(),
        captured.cookies.filter { it.name == name && it.httpOnly }.map { it.canonicalDomain }.toSet(),
    )
    val applied = assertInstanceOf(
        CookieApplyResult.Applied::class.java,
        helper.sourceSessionApplier.apply(base, captured),
    )
    val seeded = hasCookie() && urls.all { url -> helper.cookieJar.get(url).any { it.name == name } }
    val clear = helper.sourceSessionApplier.clear(scope, applied.snapshot.revision, applied.snapshot.epoch)
    val pending = if (clear is CookieApplyResult.Pending) {
        val nativeRemaining = native.captureForReturn(helper.cookieJar.snapshot(scope))?.cookies?.size
        "scope=${scope.id} reason=${clear.reason} phase=${clear.record.phase} " +
            "authority=${helper.cookieJar.status.value} nativeRemaining=$nativeRemaining"
    } else {
        "scope=${scope.id} result=$clear"
    }
    assertInstanceOf(
        CookieApplyResult.Applied::class.java,
        clear,
        pending,
    )
    val cleared = helper.cookieJar.snapshot(scope)
    return seeded to (
        !hasCookie() && cleared.cookies.isEmpty() &&
            native.captureForReturn(cleared)?.cookies?.isEmpty() == true
        )
}
