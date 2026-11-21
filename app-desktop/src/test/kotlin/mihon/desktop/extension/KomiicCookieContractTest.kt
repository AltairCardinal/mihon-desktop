package mihon.desktop.extension

import eu.kanade.tachiyomi.network.CookieKey
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import mihon.data.sync.session.PlatformSessionApplyOutcome
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.sync.DesktopSourceSessionPlatformAdapter
import mihon.domain.error.AppError
import mihon.domain.extension.model.ExtensionArtifact
import mihon.domain.extension.model.ExtensionSourceDescriptor
import mihon.domain.extension.model.RepositoryIdentity
import mihon.domain.extension.service.ExtensionInstallState
import mihon.domain.sync.session.SourceSessionCookieContract
import mihon.domain.sync.session.SourceSessionCookieContracts
import mihon.domain.sync.session.SourceSessionCookieDomain
import mihon.domain.sync.session.SourceSessionScope
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@Isolated
@Tag("real-source-account")
class KomiicCookieContractTest {
    @Test
    fun `fixed signed Komiic reads an online image with a dedicated website account`(@TempDir root: File) =
        runBlocking<Unit> {
            assumeTrue(System.getenv("MIHON_LIVE_KOMIIC") == "1")
            Sb07RealExtensionFixture.isolatePreferences()
            val previous = Injekt
            val profile = initDesktopDIForTest(root.resolve("live-profile"), inMemoryDesktopPreferenceStore())
            var phase = "setup"
            try {
                val host = "komiic.com"
                val helper = Injekt.get<DesktopNetworkHelper>()
                val proxyPort = System.getProperty("mihon.live.proxy.port")?.toInt()
                    ?: System.getenv("MIHON_LIVE_PROXY_PORT")?.toInt() ?: 10808
                val proxyType = if (System.getenv("MIHON_LIVE_PROXY_TYPE") ==
                    "SOCKS"
                ) {
                    Proxy.Type.SOCKS
                } else {
                    Proxy.Type.HTTP
                }
                println("KOMIIC_LIVE selectedProxyPort=$proxyPort proxyType=$proxyType")
                val proxy = Proxy(proxyType, InetSocketAddress("127.0.0.1", proxyPort))
                val anonymous = OkHttpClient.Builder().liveSiteRoute(proxy).build()
                val client = helper.client.newBuilder().liveSiteRoute(proxy).build()
                try {
                    Sb07RealExtensionFixture.bindNetworkClient(client)
                    val apk = Sb07RealExtensionFixture.artifact("komiic", "apk")
                    DesktopExtensionManager(
                        loader = DesktopExtensionLoader(root.resolve("live-extensions")),
                        artifactProvider = { _, destination -> apk.copyTo(destination, overwrite = true) },
                    ).use { manager ->
                        phase = "fixed-signed-install"
                        check(manager.installExtension(artifact(host)) is ExtensionInstallState.Installed)
                        val source = manager.getInstalledSources().filterIsInstance<HttpSource>().single()
                        check(source.baseUrl == "https://$host" && manager.sourceSessionTrust(source).trusted)

                        phase = "anonymous-account"
                        check(accountId(anonymous) == null)
                        phase = "website-login"
                        val credential = Sb07RealExtensionFixture.readWindowsTestCredential("Mihon-Test-Komiic")
                        val login = buildJsonObject {
                            put("email", credential.username)
                            put("password", credential.password)
                        }
                        post(client, "/api/login", login.toString()).use { response ->
                            check(response.isSuccessful) { "Login HTTP ${response.code}" }
                        }
                        val cookie = helper.cookieJar.get("https://$host/".toHttpUrl())
                            .single { it.name == "komiic-access-token" }
                        check(cookie.domain == host && cookie.path == "/" && cookie.secure && cookie.persistent)
                        check(!cookie.hostOnly)

                        phase = "authenticated-account"
                        check(accountId(client) != null)
                        phase = "eligible-catalog-item"
                        val listing = buildJsonObject {
                            put("operationName", "recentUpdate")
                            put(
                                "query",
                                "query recentUpdate(\$pagination: Pagination!){recentUpdate(pagination:\$pagination){id warnings}}",
                            )
                            putJsonObject("variables") {
                                putJsonObject("pagination") {
                                    put("limit", 8)
                                    put("offset", 0)
                                    put("orderBy", "DATE_UPDATED")
                                    put("asc", false)
                                }
                            }
                        }
                        val comicId = query(client, listing.toString()).getValue("recentUpdate").jsonArray
                            .map { it.jsonObject }
                            .first {
                                it["warnings"] == null || it["warnings"] == JsonNull ||
                                    it["warnings"]?.jsonArray?.isEmpty() == true
                            }
                            .getValue("id").jsonPrimitive.content
                        check(comicId.matches(Regex("[A-Za-z0-9_-]+")))
                        val manga = SManga.create().apply { url = "/comic/$comicId" }
                        phase = "original-plugin-image"
                        val chapter = source.getMangaUpdate(
                            manga,
                            chapters = emptyList(),
                            fetchDetails = false,
                            fetchChapters = true,
                        ).chapters.first()
                        val page = source.getPageList(chapter).first()
                        checkNotNull(resolveSourceImageResponse(source, page)).use { response ->
                            check(response.isSuccessful)
                            check(response.body.contentType()?.type == "image")
                            check(!response.body.source().exhausted())
                        }
                        println(
                            "KOMIIC_LIVE signedOriginal=true accountPresent=true imageReceived=true exactDomainCookie=true",
                        )
                    }
                } finally {
                    anonymous.connectionPool.evictAll()
                    anonymous.dispatcher.executorService.shutdown()
                }
            } catch (error: Exception) {
                println("KOMIIC_LIVE failedPhase=$phase exceptionType=${error.javaClass.simpleName}")
                for (frame in error.stackTrace.take(5)) {
                    println("KOMIIC_LIVE failureFrame=${frame.className}.${frame.methodName}:${frame.lineNumber}")
                }
                error("Komiic live verification failed during $phase. Sensitive request data suppressed.")
            } finally {
                profile.closeAndJoin()
                Injekt = previous
            }
        }

    private fun OkHttpClient.Builder.liveSiteRoute(proxy: Proxy): OkHttpClient.Builder =
        proxy(proxy)
            .protocols(listOf(Protocol.HTTP_1_1))
            .readTimeout(25, TimeUnit.SECONDS)
            .eventListener(object : EventListener() {
                override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                    println("KOMIIC_LIVE connectingPort=${inetSocketAddress.port} type=${proxy.type()}")
                }

                override fun secureConnectStart(call: Call) {
                    println("KOMIIC_LIVE tlsStart=true")
                }

                override fun requestHeadersStart(call: Call) {
                    println("KOMIIC_LIVE sendingSiteRequest=true")
                }
            })

    private suspend fun post(client: OkHttpClient, path: String, json: String) = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("https://komiic.com$path")
            .header("Origin", "https://komiic.com")
            .header("Accept", "application/json")
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36",
            )
            .post(json.toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(request).execute()
    }

    private suspend fun query(client: OkHttpClient, json: String) = post(client, "/api/query", json).use {
        check(it.isSuccessful) { "Query HTTP ${it.code}" }
        Json.parseToJsonElement(it.body.string()).jsonObject["data"]
            ?.takeUnless { data -> data == JsonNull }?.jsonObject ?: buildJsonObject {}
    }

    private suspend fun accountId(client: OkHttpClient): String? =
        query(client, """{"operationName":"accountQuery","query":"query accountQuery { account { id } }"}""")["account"]
            ?.takeUnless { it == JsonNull }?.jsonObject?.get("id")?.jsonPrimitive?.content?.takeUnless { it == "0" }

    private fun artifact(host: String) = ExtensionArtifact(
        name = "Komiic",
        packageName = "eu.kanade.tachiyomi.extension.zh.komiic",
        versionCode = 106011L,
        versionName = "1.6.11",
        language = "zh",
        isNsfw = false,
        sources = listOf(ExtensionSourceDescriptor(792_932_060_924_485_302L, "zh", "Komiic", "https://$host")),
        repository = RepositoryIdentity(
            "https://fixture.invalid/repo",
            "Komiic",
            Sb07RealExtensionFixture.SIGNER,
        ),
        downloadUrl = "https://fixture.invalid/komiic.apk",
        iconUrl = "",
        declaredSha256 = "25e0ec8c24cf80fa8e906ef0ed238020cff3e3511eafc49c1c085bcd2ca8572e",
    )

    @Test
    fun `signed APK refreshes the image Cookie through the production desktop client`(@TempDir root: File) =
        runBlocking<Unit> {
            Sb07RealExtensionFixture.isolatePreferences()
            val previous = Injekt
            val profile = initDesktopDIForTest(root.resolve("profile"), inMemoryDesktopPreferenceStore())
            try {
                val host = "komiic.com"
                val origin = "https://$host/".toHttpUrl()
                val helper = Injekt.get<DesktopNetworkHelper>()
                val apk = Sb07RealExtensionFixture.artifact("komiic", "apk")
                val fresh = token(expiresInSeconds = 7200)
                val expiring = token(expiresInSeconds = 120)
                val freshCookie = "komiic-access-token=$fresh"
                val expiringCookie = "komiic-access-token=$expiring"
                val rejectRefresh = AtomicBoolean()
                Sb07LoopbackTransport(setOf(host)) { request ->
                    when (request.path) {
                        "/auth/refresh" -> {
                            assertEquals("POST", request.method)
                            assertEquals("https://$host", request.headers["Origin"])
                            assertTrue(request.headers["Cookie"].orEmpty().contains(expiringCookie))
                            assertTrue(request.headers["Cookie"].orEmpty().contains("fixture-refresh=active"))
                            if (rejectRefresh.get()) {
                                Sb07LoopbackTransport.Response(code = 401)
                            } else {
                                Sb07LoopbackTransport.Response(
                                    headers = Headers.headersOf(
                                        "Set-Cookie",
                                        "$freshCookie; Max-Age=3600; Secure; Path=/",
                                    ),
                                )
                            }
                        }
                        "/api/image/fixture" -> {
                            assertEquals("GET", request.method)
                            assertEquals(freshCookie, request.headers["Cookie"])
                            Sb07LoopbackTransport.Response(body = "synthetic-image")
                        }
                        "/api/query" -> {
                            assertTrue(request.body.contains("chaptersByComicId"))
                            Sb07LoopbackTransport.Response(
                                body = """
                                    {"data":{"chaptersByComicId":[
                                      {"id":"201","serial":"1","type":"chapter","size":1,"dateCreated":"2026-01-01T00:00:00Z"},
                                      {"id":"202","serial":"2","type":"chapter","size":1,"dateCreated":"2026-01-02T00:00:00Z"}
                                    ]}}
                                """.trimIndent(),
                            )
                        }
                        else -> error("Unexpected fixture endpoint ${request.path}")
                    }
                }.use { transport ->
                    Sb07RealExtensionFixture.bindNetworkClient(transport.client(helper.client))
                    DesktopExtensionManager(
                        loader = DesktopExtensionLoader(root.resolve("extensions")),
                        artifactProvider = { _, destination -> apk.copyTo(destination, overwrite = true) },
                    ).use { manager ->
                        val artifact = artifact(host)
                        val descriptor = artifact.sources.single()
                        suspend fun assertRejected(candidate: ExtensionArtifact, message: String) {
                            val failure = assertInstanceOf(
                                ExtensionInstallState.Failed::class.java,
                                manager.installExtension(candidate),
                            )
                            val error = assertInstanceOf(AppError.MalformedData::class.java, failure.error)
                            assertTrue(error.cause?.message.orEmpty().contains(message), error.toString())
                            assertTrue(manager.getInstalledSources().isEmpty())
                        }
                        assertRejected(artifact.copy(packageName = artifact.packageName + ".wrong"), "manifest package")
                        assertRejected(artifact.copy(sources = emptyList()), "requires declared Source identities")
                        assertRejected(
                            artifact.copy(sources = listOf(descriptor.copy(id = descriptor.id + 1))),
                            "runtime Source identities do not match",
                        )
                        val wrongSigner = artifact.copy(
                            repository = artifact.repository.copy(signingKeyFingerprint = "0".repeat(64)),
                        )
                        val invalidSignature = assertInstanceOf(
                            ExtensionInstallState.Failed::class.java,
                            manager.installExtension(wrongSigner),
                        )
                        assertInstanceOf(AppError.Authentication::class.java, invalidSignature.error)
                        assertTrue(manager.getInstalledSources().isEmpty())
                        val installed = manager.installExtension(artifact)
                        assertInstanceOf(ExtensionInstallState.Installed::class.java, installed, installed.toString())
                        val installedKomiic = manager.getInstalledExtensions().single()
                        assertFalse(installedKomiic.requiresApkReconversion)
                        assertTrue(installedKomiic.copy(apkConversionVersion = 1).requiresApkReconversion)
                        val source = manager.getInstalledSources().filterIsInstance<HttpSource>()
                            .single { it.baseUrl == "https://$host" }
                        assertTrue(manager.sourceSessionTrust(source).trusted)

                        suspend fun image() = checkNotNull(
                            resolveSourceImageResponse(
                                source,
                                Page(0, "https://$host/comic/fixture", "https://$host/api/image/fixture"),
                            ),
                        ).use { assertEquals("synthetic-image", it.body.string()) }

                        fun putCookie(line: String) = helper.cookieJar.receiveSetCookie(origin, listOf(line))
                        putCookie("fixture-refresh=active; Max-Age=3600; Secure; HttpOnly; Path=/auth")
                        putCookie("$freshCookie; Max-Age=3600; Secure; Path=/")
                        image()
                        assertEquals(listOf("/api/image/fixture"), transport.requests.map { it.path })

                        putCookie("$expiringCookie; Max-Age=3600; Secure; Path=/")
                        image()
                        assertEquals(
                            listOf("/api/image/fixture", "/auth/refresh", "/api/image/fixture"),
                            transport.requests.map { it.path },
                        )
                        assertEquals(
                            fresh,
                            helper.cookieJar.get(origin).single {
                                it.name == "komiic-access-token"
                            }.value,
                        )

                        rejectRefresh.set(true)
                        putCookie("$expiringCookie; Max-Age=3600; Secure; Path=/")
                        assertTrue(runCatching { image() }.isFailure)
                        assertEquals(
                            listOf("/api/image/fixture", "/auth/refresh", "/api/image/fixture", "/auth/refresh"),
                            transport.requests.map { it.path },
                        )
                        val manga = SManga.create().apply { url = "/comic/100" }
                        val directory = source.getMangaUpdate(
                            manga,
                            chapters = emptyList(),
                            fetchDetails = false,
                            fetchChapters = true,
                        ).chapters
                        assertEquals(
                            listOf("/comic/100/chapter/202", "/comic/100/chapter/201"),
                            directory.map {
                                it.url
                            },
                        )
                        val domainCookie = "komiic-access-token"
                        putCookie("$domainCookie=; Max-Age=0; Secure; Path=/")
                        putCookie("$domainCookie=$fresh; Domain=$host; Max-Age=3600; Secure; Path=/")
                        putCookie("$domainCookie=neighbor; Max-Age=3600; Secure; Path=/local")
                        val contract = SourceSessionCookieContract(
                            id = "komiic-1.6.11",
                            version = 1,
                            ownerPackage = artifact.packageName,
                            signerSha256 = Sb07RealExtensionFixture.SIGNER,
                            sourceIds = setOf(source.id),
                            origin = checkNotNull(SourceSessionScope.canonicalOrigin(origin.toString())),
                            cookieKeys = setOf(CookieKey(domainCookie, host, "/")),
                            domain = SourceSessionCookieDomain.EXACT_SITE_DOMAIN,
                        )
                        val adapter = DesktopSourceSessionPlatformAdapter(
                            helper.cookieJar,
                            { listOf(source) },
                            manager::sourceSessionTrust,
                            contracts = SourceSessionCookieContracts(listOf(contract)),
                        )
                        val candidate = adapter.candidates("komiic-domain-cookie-fixture", 1).single()
                        val captured = checkNotNull(adapter.capture(candidate)) {
                            "The fixed Komiic session must capture its exact domain Cookie"
                        }.cookies.single()
                        assertFalse(captured.hostOnly)
                        assertEquals("/", captured.path)
                        assertEquals(fresh, captured.value)
                        val replacement = captured.copy(value = "synced-fixture")
                        suspend fun applyManaged(
                            target: List<eu.kanade.tachiyomi.network.SessionCookie>,
                            clear: Boolean,
                        ) =
                            adapter.apply(
                                candidate,
                                target,
                                checkNotNull(adapter.capture(candidate)).cookies,
                                clear,
                                emptyList(),
                            )
                        assertInstanceOf(
                            PlatformSessionApplyOutcome.Applied::class.java,
                            applyManaged(listOf(replacement), false),
                        )
                        assertEquals(
                            replacement.value,
                            helper.cookieJar.get(origin).single {
                                it.name == domainCookie
                            }.value,
                        )
                        assertInstanceOf(
                            PlatformSessionApplyOutcome.Applied::class.java,
                            applyManaged(emptyList(), true),
                        )
                        assertTrue(helper.cookieJar.get(origin).none { it.name == domainCookie })
                        val localCookie = helper.cookieJar.get(origin.newBuilder().encodedPath("/local/index").build())
                            .single { it.name == domainCookie }
                        assertTrue(localCookie.hostOnly)
                        assertEquals("neighbor", localCookie.value)
                        assertFalse(transport.requests.any { it.host != host })
                    }
                }
            } finally {
                profile.closeAndJoin()
                Injekt = previous
            }
        }

    private fun token(expiresInSeconds: Long): String {
        val expires = System.currentTimeMillis() / 1000 + expiresInSeconds
        val payload = Base64.getEncoder().withoutPadding().encodeToString("{\"exp\":$expires}".encodeToByteArray())
        return "test.$payload.fake"
    }
}
