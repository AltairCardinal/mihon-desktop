package mihon.desktop.ui.extension

import android.content.Context
import android.content.SharedPreferences
import eu.kanade.tachiyomi.network.DesktopCookieJar
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.source.preference.EditTextPreference
import eu.kanade.tachiyomi.source.preference.JvmPreferenceItem
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.extension.Sb07LoopbackTransport
import mihon.desktop.extension.Sb07RealExtensionFixture
import mihon.desktop.platform.DesktopNetworkHelper
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.core.common.preference.DesktopPreferenceStore
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URLDecoder
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

@Isolated
@Tag("real-source-account")
class SourceAccountChangeIntegrationTest {
    @Test
    @Tag("live-network")
    fun `live fixed Zaimanhua logs in through original settings and validates passwordless token`(@TempDir root: File) =
        runBlocking<Unit> {
            assumeTrue(System.getenv("MIHON_TEST_ZAIMANHUA_LIVE") == "1")
            Sb07RealExtensionFixture.isolatePreferences()
            val previous = Injekt
            val context = initDesktopDIForTest(File(root, "profile"), DesktopPreferenceStore())
            val client = Injekt.get<NetworkHelper>().client.newBuilder()
                .proxy(
                    Proxy(
                        Proxy.Type.valueOf(System.getProperty("mihon.liveProxyType", "HTTP")),
                        InetSocketAddress(
                            "127.0.0.1",
                            System.getProperty("mihon.liveProxyPort")?.toInt()
                                ?: System.getenv("MIHON_TEST_PROXY_PORT")?.toInt() ?: 10808,
                        ),
                    ),
                )
                .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
                .cache(null)
                .callTimeout(java.time.Duration.ofSeconds(30))
                .eventListener(object : okhttp3.EventListener() {
                    override fun connectStart(call: okhttp3.Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                        println(
                            "ZAIMANHUA_LIVE transportPhase=connect " +
                                "proxyPort=${(proxy.address() as? InetSocketAddress)?.port}",
                        )
                    }

                    override fun secureConnectStart(call: okhttp3.Call) {
                        println("ZAIMANHUA_LIVE transportPhase=tls")
                    }

                    override fun requestHeadersStart(call: okhttp3.Call) {
                        println("ZAIMANHUA_LIVE transportPhase=request")
                    }
                })
                .addNetworkInterceptor { chain ->
                    val response = chain.proceed(chain.request())
                    val path = chain.request().url.encodedPath
                    val category = when {
                        path == "/v1/login/passwd" -> "login"
                        path == "/v1/userInfo/get" -> "account"
                        path.contains("/comic/chapter/") -> "chapter"
                        else -> "directory"
                    }
                    println("ZAIMANHUA_LIVE responseCategory=$category http=${response.code}")
                    response
                }
                .build()
            var preferences: SharedPreferences? = null
            var loaded: List<mihon.desktop.extension.LoadedExtension> = emptyList()
            var phase = "credentials"
            try {
                val credentials = Sb07RealExtensionFixture.readWindowsTestCredential("Mihon-Test-Zaimanhua")
                Sb07RealExtensionFixture.bindNetworkClient(client)
                phase = "fixed-plugin-load"
                loaded = Sb07RealExtensionFixture.load("zaimanhua", File(root, "extension"))
                val source = loaded.single().source as HttpSource
                val prefs = Context().getSharedPreferences("source_${source.id}", Context.MODE_PRIVATE)
                preferences = prefs
                prefs.edit().clear().commit()
                phase = "anonymous-account"
                val anonymousAccountAccepted = source.client.newCall(
                    Request.Builder().url("https://account-api.zaimanhua.com/v1/userInfo/get")
                        .headers(source.headers).build(),
                ).execute().use { response ->
                    val result = Json.parseToJsonElement(response.body.string()).jsonObject
                    result["errno"]?.jsonPrimitive?.content == "0"
                }
                println("ZAIMANHUA_LIVE anonymousAccountAccepted=$anonymousAccountAccepted")
                assertTrue(!anonymousAccountAccepted, "The account endpoint did not establish an anonymous rejection")
                phase = "original-settings"
                SourcePreferenceBindingRuntime({ true }).use { binding ->
                    val settings = items(source)
                    assertTrue(
                        binding.execute(
                            settings.single {
                                it.key == "USERNAME"
                            },
                            credentials.username,
                        ).feedback == null,
                    )
                    assertTrue(
                        binding.execute(
                            settings.single {
                                it.key == "PASSWORD"
                            },
                            credentials.password,
                        ).feedback == null,
                    )
                }
                phase = "original-login-and-directory"
                val directory = source.getPopularManga(1)
                val token = prefs.getString("TOKEN", "").orEmpty()
                assertTrue(token.isNotBlank(), "Original plugin did not persist an access token")
                val payload = Json.parseToJsonElement(
                    String(Base64.getUrlDecoder().decode(token.split('.')[1]), Charsets.UTF_8),
                ).jsonObject
                val expiry = payload.getValue("exp").jsonPrimitive.content.toLong()
                println(
                    "ZAIMANHUA_LIVE originalLogin=true directoryCount=${directory.mangas.size} " +
                        "tokenTtlSeconds=${expiry - System.currentTimeMillis() / 1000}",
                )
                phase = "protected-account-before-clear"
                fun account(): kotlinx.serialization.json.JsonObject = source.client.newCall(
                    Request.Builder().url("https://account-api.zaimanhua.com/v1/userInfo/get")
                        .headers(source.headers).header("Authorization", "Bearer $token").build(),
                ).execute().use { response ->
                    assertTrue(response.isSuccessful, "Protected account request was rejected")
                    Json.parseToJsonElement(checkNotNull(response.body).string()).jsonObject.also {
                        assertTrue(
                            it["errno"]?.jsonPrimitive?.content == "0",
                            "Protected account response was rejected",
                        )
                    }
                }
                val originalAccount = account()
                prefs.edit().putString("USERNAME", "").putString("PASSWORD", "").commit()
                phase = "passwordless-protected-account"
                val passwordlessAccount = account()
                assertTrue(
                    originalAccount["data"] == passwordlessAccount["data"],
                    "Passwordless token changed account identity",
                )
                assertTrue(prefs.getString("PASSWORD", null).isNullOrEmpty())
                println("ZAIMANHUA_LIVE passwordlessAccount=true sameAccount=true")
                if (System.getenv("MIHON_TEST_ZAIMANHUA_PROTECTED_CHAPTER") == "1") {
                    phase = "protected-chapter"
                    var examined = 0
                    var protectedChapter = false
                    for (manga in directory.mangas.take(3)) {
                        prefs.edit().putString("TOKEN", token).commit()
                        val chapters = source.getMangaUpdate(
                            manga,
                            chapters = emptyList(),
                            fetchDetails = false,
                            fetchChapters = true,
                        ).chapters
                        val chapter = chapters.firstOrNull() ?: continue
                        examined++
                        prefs.edit().putString("TOKEN", "").commit()
                        val anonymousPages = runCatching { source.getPageList(chapter) }.getOrNull()
                        prefs.edit().putString("TOKEN", token).commit()
                        val authenticatedPages = runCatching { source.getPageList(chapter) }.getOrNull()
                        println(
                            "ZAIMANHUA_LIVE chapterAttempt=$examined " +
                                "anonymousReadable=${!anonymousPages.isNullOrEmpty()} " +
                                "authenticatedReadable=${!authenticatedPages.isNullOrEmpty()}",
                        )
                        if (anonymousPages.isNullOrEmpty() && !authenticatedPages.isNullOrEmpty()) {
                            source.getImage(authenticatedPages.first()).use { image ->
                                assertTrue(image.isSuccessful, "Original plugin protected image request failed")
                                assertTrue(image.body.byteStream().read(ByteArray(32)) > 0, "Protected image was empty")
                            }
                            protectedChapter = true
                            break
                        }
                    }
                    val receiverPasswordEmpty = prefs.getString("PASSWORD", null).isNullOrEmpty()
                    println(
                        "ZAIMANHUA_LIVE protectedChapter=$protectedChapter examined=$examined " +
                            "receiverPasswordEmpty=$receiverPasswordEmpty",
                    )
                    assertTrue(
                        protectedChapter,
                        "The bounded public-directory candidates did not establish a protected chapter",
                    )
                }
            } catch (error: Exception) {
                println("ZAIMANHUA_LIVE failedPhase=$phase exceptionType=${error.javaClass.simpleName}")
                error.stackTrace.take(6).forEach {
                    println("ZAIMANHUA_LIVE failureFrame=${it.className}.${it.methodName}:${it.lineNumber}")
                }
                generateSequence(error.cause) { it.cause }.take(8).forEachIndexed { index, cause ->
                    println("ZAIMANHUA_LIVE causeDepth=$index causeType=${cause.javaClass.simpleName}")
                    cause.stackTrace.take(4).forEach {
                        println("ZAIMANHUA_LIVE causeFrame=${it.className}.${it.methodName}:${it.lineNumber}")
                    }
                }
                error("Live Zaimanhua probe failed during $phase; sensitive server output suppressed")
            } finally {
                preferences?.edit()?.clear()?.commit()
                loaded.map { it.classLoader }.distinct().filterIsInstance<AutoCloseable>().forEach { it.close() }
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
                context.closeAndJoin()
                Injekt = previous
            }
        }

    @Test
    fun `fixed signed Zaimanhua renews expired tokens and recovers from a chapter 401`(@TempDir root: File) =
        runBlocking<Unit> {
            fun jwt(label: String, expiry: Long): String {
                fun segment(value: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray())
                return "${segment("""{"alg":"none"}""")}.${segment("""{"sub":"$label","exp":$expiry}""")}.fixture"
            }
            val nowSeconds = System.currentTimeMillis() / 1_000
            val tokenA = jwt("fixture-a", nowSeconds + 3_600)
            val tokenB = jwt("fixture-b", nowSeconds + 3_600)
            val expired = jwt("fixture-expired", nowSeconds - 3_600)
            Sb07RealExtensionFixture.isolatePreferences()
            val previous = Injekt
            val context = initDesktopDIForTest(File(root, "profile"), DesktopPreferenceStore())
            val logins = AtomicInteger()
            try {
                Sb07LoopbackTransport(setOf("v4api.zaimanhua.com", "account-api.zaimanhua.com")) { request ->
                    when (request.path.substringBefore('?')) {
                        "/v1/login/passwd" -> {
                            logins.incrementAndGet()
                            val fields = request.body.split('&').associate { field ->
                                val parts = field.split('=', limit = 2)
                                parts[0] to URLDecoder.decode(parts.getOrElse(1) { "" }, Charsets.UTF_8)
                            }
                            val accepted = request.method == "POST" && fields["username"] == "fixture-account-b" &&
                                fields["passwd"] == "5f4dcc3b5aa765d61d8327deb882cf99"
                            Sb07LoopbackTransport.Response(
                                body = if (accepted) {
                                    """{"errno":0,"errmsg":"","data":{"user":{"token":"$tokenB"}}}"""
                                } else {
                                    """{"errno":1,"errmsg":"fixture rejected","data":{"user":null}}"""
                                },
                            )
                        }
                        "/app/v1/comic/chapter/fixture-a" -> Sb07LoopbackTransport.Response(
                            code = if (request.headers["Authorization"] == "Bearer $tokenA") 200 else 401,
                            body = """{"errno":0,"errmsg":"","data":{}}""",
                        )
                        "/app/v1/comic/chapter/fixture-b" -> Sb07LoopbackTransport.Response(
                            code = if (request.headers["Authorization"] == "Bearer $tokenB") 200 else 401,
                            body = """{"errno":0,"errmsg":"","data":{}}""",
                        )
                        "/app/v1/comic/chapter/fixture-expired" -> Sb07LoopbackTransport.Response(
                            code = if (request.headers["Authorization"] == "Bearer $tokenB") 200 else 401,
                            body = """{"errno":0,"errmsg":"","data":{}}""",
                        )
                        "/app/v1/comic/chapter/fixture-rejected" -> Sb07LoopbackTransport.Response(
                            code = 401,
                            body = """{"errno":0,"errmsg":"","data":{}}""",
                        )
                        else -> Sb07LoopbackTransport.Response(404, "fixture refuses undeclared path")
                    }
                }.use { transport ->
                    val client = transport.client(Injekt.get<NetworkHelper>().client)
                    Sb07RealExtensionFixture.bindNetworkClient(client)
                    val loaded = Sb07RealExtensionFixture.load("zaimanhua", File(root, "extension"))
                    try {
                        val source = loaded.first().source as HttpSource
                        val preferences = Context().getSharedPreferences("source_${source.id}", Context.MODE_PRIVATE)
                        preferences.edit().clear().putString("USERNAME", "fixture-account-a")
                            .putString("PASSWORD", "password").putString("TOKEN", tokenA).commit()
                        val actual = source.client
                        assertSame(client.socketFactory, actual.socketFactory)
                        assertSame(client.sslSocketFactory, actual.sslSocketFactory)
                        assertEquals(Proxy.NO_PROXY, actual.proxy)
                        fun chapter(path: String, authorization: String? = null): Int {
                            val request = Request.Builder()
                                .url("https://v4api.zaimanhua.com/app/v1/comic/chapter/$path")
                            if (authorization != null) request.header("Authorization", "Bearer $authorization")
                            return actual.newCall(request.build()).execute().use { it.code }
                        }
                        assertEquals(200, chapter("fixture-a", tokenA))
                        val settings = items(source)
                        SourcePreferenceBindingRuntime({ true }).use { binding ->
                            assertEquals(
                                null,
                                binding.execute(settings.single { it.key == "USERNAME" }, "fixture-account-b").feedback,
                            )
                            assertEquals("", preferences.getString("TOKEN", null))
                            assertEquals(200, chapter("fixture-b"))
                            assertEquals(tokenB, preferences.getString("TOKEN", null))
                            assertEquals(1, logins.get())

                            preferences.edit().putString("TOKEN", expired).commit()
                            val expiredStatus = chapter("fixture-expired")
                            val expiredAuth = transport.requests.last().headers["Authorization"]
                            val category = when (expiredAuth) {
                                "Bearer $expired" -> "expired"
                                "Bearer $tokenB" -> "current"
                                null -> "missing"
                                else -> "other"
                            }
                            assertEquals(
                                200,
                                expiredStatus,
                                "Synthetic token category=$category, loginCount=${logins.get()}",
                            )
                            assertEquals("current", category)
                            assertEquals(tokenB, preferences.getString("TOKEN", null))
                            assertEquals(2, logins.get())
                            assertEquals(401, chapter("fixture-rejected", tokenB))
                            assertEquals(
                                null,
                                binding.execute(settings.single { it.key == "PASSWORD" }, "password").feedback,
                            )
                            assertEquals("", preferences.getString("TOKEN", null))
                            assertEquals(200, chapter("fixture-b"))
                            assertEquals(tokenB, preferences.getString("TOKEN", null))
                            assertEquals(3, logins.get())
                        }
                        assertTrue(transport.deniedHosts.isEmpty() && transport.deniedSocketRoutes.isEmpty())
                    } finally {
                        loaded.map {
                            it.classLoader
                        }.distinct().filterIsInstance<AutoCloseable>().forEach { it.close() }
                        client.connectionPool.evictAll()
                    }
                }
            } finally {
                context.closeAndJoin()
                Injekt = previous
            }
        }

    @Test
    fun `Tongli account change obtains a new token through the original page request`(@TempDir root: File) =
        runBlocking<Unit> {
            Sb07RealExtensionFixture.isolatePreferences()
            val previous = Injekt
            val context = initDesktopDIForTest(File(root, "profile"), DesktopPreferenceStore())
            val logins = AtomicInteger()
            try {
                Sb07LoopbackTransport(setOf("api.tongli.tw", "www.googleapis.com")) { request ->
                    when (request.path.substringBefore('?')) {
                        "/identitytoolkit/v3/relyingparty/verifyPassword" -> {
                            logins.incrementAndGet()
                            val fields = Json.parseToJsonElement(request.body).jsonObject
                            val accepted = request.method == "POST" &&
                                fields["EMAIL"]?.jsonPrimitive?.content == "account-b@example.invalid" &&
                                fields["PASSWORD"]?.jsonPrimitive?.content == "fixture-password" &&
                                fields["returnSecureToken"]?.jsonPrimitive?.content == "true"
                            Sb07LoopbackTransport.Response(
                                code = if (accepted) 200 else 401,
                                body = if (accepted) {
                                    """{"idToken":"fixture-token-b","refreshToken":"fixture-refresh-b"}"""
                                } else {
                                    """{"error":"fixture rejected"}"""
                                },
                            )
                        }
                        "/Comic/sas/fixture-a" -> Sb07LoopbackTransport.Response(
                            code = if (request.headers["Authorization"] == "Bearer fixture-token-a") 200 else 401,
                            body = """{"Pages":[]}""",
                        )
                        "/Comic/sas/fixture-b" -> Sb07LoopbackTransport.Response(
                            code = if (request.headers["Authorization"] == "Bearer fixture-token-b") 200 else 401,
                            body = """{"Pages":[]}""",
                        )
                        else -> Sb07LoopbackTransport.Response(404, "fixture refuses undeclared path")
                    }
                }.use { transport ->
                    val client = transport.client(Injekt.get<NetworkHelper>().client)
                    Sb07RealExtensionFixture.bindNetworkClient(client)
                    val loaded = Sb07RealExtensionFixture.load("tongli", File(root, "extension"))
                    try {
                        val source = loaded.single().source as HttpSource
                        val preferences = Context().getSharedPreferences("source_${source.id}", Context.MODE_PRIVATE)
                        preferences.edit().clear().putString("EMAIL", "account-a@example.invalid")
                            .putString("PASSWORD", "fixture-password").putString("TOKEN", "fixture-token-a")
                            .putString("REFRESHTOKEN", "fixture-refresh-a")
                            .putLong("EXPIRES", System.currentTimeMillis() + 3_600_000).commit()
                        val actualClient = source.client
                        assertSame(client.socketFactory, actualClient.socketFactory)
                        assertSame(client.sslSocketFactory, actualClient.sslSocketFactory)
                        assertEquals(Proxy.NO_PROXY, actualClient.proxy)
                        assertTrue(source.getPageList(SChapter.create().apply { url = "fixture-a" }).isEmpty())
                        assertEquals(0, logins.get(), "The original public request must use the valid stored token")
                        val settings = items(source)
                        assertEquals("fixture-token-a", preferences.getString("TOKEN", null))
                        assertEquals(0, logins.get(), "Collecting original settings must not authenticate")
                        SourcePreferenceBindingRuntime({ true }).use { runtime ->
                            assertEquals(
                                null,
                                runtime.execute(
                                    settings.single { it.key == "EMAIL" },
                                    "account-b@example.invalid",
                                ).feedback,
                            )
                        }
                        assertEquals("account-b@example.invalid", preferences.getString("EMAIL", null))
                        assertEquals("", preferences.getString("TOKEN", null))
                        val beforeLogin = System.currentTimeMillis()
                        assertTrue(source.getPageList(SChapter.create().apply { url = "fixture-b" }).isEmpty())
                        assertEquals(1, logins.get())
                        assertEquals("fixture-token-b", preferences.getString("TOKEN", null))
                        assertEquals("fixture-refresh-b", preferences.getString("REFRESHTOKEN", null))
                        assertTrue(preferences.getLong("EXPIRES", 0) >= beforeLogin + 3_600_000)
                        assertEquals(
                            listOf(
                                "/Comic/sas/fixture-a",
                                "/identitytoolkit/v3/relyingparty/verifyPassword",
                                "/Comic/sas/fixture-b",
                            ),
                            transport.requests.map { it.path.substringBefore('?') },
                        )
                        assertEquals(
                            "Bearer fixture-token-a",
                            transport.requests.single { it.path == "/Comic/sas/fixture-a" }.headers["Authorization"],
                        )
                        assertEquals(
                            "Bearer fixture-token-b",
                            transport.requests.single { it.path == "/Comic/sas/fixture-b" }.headers["Authorization"],
                        )
                        assertTrue(transport.deniedHosts.isEmpty() && transport.deniedSocketRoutes.isEmpty())
                    } finally {
                        loaded.map {
                            it.classLoader
                        }.distinct().filterIsInstance<AutoCloseable>().forEach { it.close() }
                        client.connectionPool.evictAll()
                    }
                }
            } finally {
                context.closeAndJoin()
                Injekt = previous
            }
        }

    @ParameterizedTest(name = "Zaimanhua historical={0}")
    @ValueSource(booleans = [false, true])
    fun `Zaimanhua account change logs in again on the next original HTTP request`(
        historical: Boolean,
        @TempDir root: File,
    ) = runBlocking<Unit> {
        Sb07RealExtensionFixture.isolatePreferences()
        val previous = Injekt
        val context = initDesktopDIForTest(File(root, "profile"), DesktopPreferenceStore())
        val logins = AtomicInteger()
        try {
            Sb07LoopbackTransport(setOf("v4api.zaimanhua.com", "account-api.zaimanhua.com")) { request ->
                when (request.path.substringBefore('?')) {
                    "/v1/login/passwd" -> {
                        logins.incrementAndGet()
                        val fields = request.body.split('&').associate { field ->
                            val parts = field.split('=', limit = 2)
                            parts[0] to URLDecoder.decode(parts.getOrElse(1) { "" }, Charsets.UTF_8)
                        }
                        val accepted = request.method == "POST" && fields["username"] == "fixture-account-b" &&
                            fields["passwd"] == "5f4dcc3b5aa765d61d8327deb882cf99"
                        Sb07LoopbackTransport.Response(
                            body = if (accepted) {
                                """{"errno":0,"errmsg":"","data":{"user":{"token":"fixture-token-b"}}}"""
                            } else {
                                """{"errno":1,"errmsg":"fixture rejected","data":{"user":null}}"""
                            },
                        )
                    }
                    "/app/v1/fixture/account-a" -> Sb07LoopbackTransport.Response(
                        code = if (request.headers["Authorization"] == "Bearer fixture-token-a") 200 else 401,
                    )
                    "/app/v1/fixture/account-b" -> Sb07LoopbackTransport.Response(
                        code = if (request.headers["Authorization"] == "Bearer fixture-token-b") 200 else 401,
                    )
                    else -> Sb07LoopbackTransport.Response(404, "fixture refuses undeclared path")
                }
            }.use { transport ->
                val client = transport.client(Injekt.get<NetworkHelper>().client)
                Sb07RealExtensionFixture.bindNetworkClient(client)
                val loaded = if (historical) {
                    Sb07RealExtensionFixture.loadHistorical("zaimanhua", File(root, "extension"))
                } else {
                    Sb07RealExtensionFixture.load("zaimanhua", File(root, "extension"))
                }
                try {
                    val source = loaded.first().source as HttpSource
                    val preferences = Context().getSharedPreferences("source_${source.id}", Context.MODE_PRIVATE)
                    preferences.edit().clear().putString("USERNAME", "fixture-account-a")
                        .putString("PASSWORD", "password").putString("TOKEN", "fixture-token-a").commit()
                    val actualClient = source.client
                    assertSame(client.socketFactory, actualClient.socketFactory)
                    assertSame(client.sslSocketFactory, actualClient.sslSocketFactory)
                    assertEquals(Proxy.NO_PROXY, actualClient.proxy)
                    fun status(request: Request) = actualClient.newCall(request).execute().use { it.code }

                    assertEquals(
                        200,
                        status(
                            Request.Builder()
                                .url("https://v4api.zaimanhua.com/app/v1/fixture/account-a")
                                .header("Authorization", "Bearer fixture-token-a").build(),
                        ),
                    )
                    assertEquals(0, logins.get())
                    val settings = items(source)
                    assertEquals("fixture-token-a", preferences.getString("TOKEN", null))
                    assertEquals(0, logins.get(), "Collecting original settings must not authenticate")

                    SourcePreferenceBindingRuntime({ true }).use { runtime ->
                        assertEquals(
                            null,
                            runtime.execute(
                                settings.single { it.key == "USERNAME" },
                                "fixture-account-b",
                            ).feedback,
                        )
                    }
                    assertEquals("fixture-account-b", preferences.getString("USERNAME", null))
                    assertEquals("", preferences.getString("TOKEN", null))
                    assertEquals(
                        200,
                        status(
                            Request.Builder()
                                .url("https://v4api.zaimanhua.com/app/v1/fixture/account-b").build(),
                        ),
                    )
                    assertEquals(1, logins.get())
                    assertEquals("fixture-token-b", preferences.getString("TOKEN", null))
                    assertEquals(
                        listOf("/app/v1/fixture/account-a", "/v1/login/passwd", "/app/v1/fixture/account-b"),
                        transport.requests.map { it.path },
                    )
                    assertTrue(transport.deniedHosts.isEmpty() && transport.deniedSocketRoutes.isEmpty())
                } finally {
                    loaded.map { it.classLoader }.distinct().filterIsInstance<AutoCloseable>().forEach { it.close() }
                    client.connectionPool.evictAll()
                }
            }
        } finally {
            context.closeAndJoin()
            Injekt = previous
        }
    }

    @Test
    fun `Hanabi original account callbacks clear old cookies and reject an invalid account`(@TempDir root: File) =
        runBlocking<Unit> {
            val document = checkNotNull(javaClass.getResourceAsStream("/source/sb07-account-change-contract.json"))
                .bufferedReader(Charsets.UTF_8).use { Json.parseToJsonElement(it.readText()).jsonObject }
            assertEquals("1", document.getValue("schemaVersion").jsonPrimitive.content)
            val contract = document.getValue("cases").jsonObject.getValue("hanabimanga").jsonObject
            fun text(key: String) = contract.getValue(key).jsonPrimitive.content
            assertEquals("1.6.7", text("version"))
            val accountKey = text("accountKey")
            val passwordKey = text("passwordKey")
            val expiredNames = contract.getValue("expiredCookieNames").jsonArray.map { it.jsonPrimitive.content }
            val retainedName = text("retainedCookie")
            fixture("hanabimanga", root) { source, preferences, jar ->
                preferences.edit().putString(accountKey, text("accountA"))
                    .putString(passwordKey, text("passwordA")).commit()
                val target = text("cookieUrl").toHttpUrl()
                fun seed() {
                    jar.saveFromResponse(
                        target,
                        (expiredNames + retainedName).map {
                            Cookie.Builder().name(it)
                                .value(if (it == retainedName) text("retainedCookieValue") else text("oldCookieValue"))
                                .hostOnlyDomain(target.host).path("/").build()
                        },
                    )
                    assertEquals(
                        expiredNames.associateWith { text("oldCookieValue") } +
                            (retainedName to text("retainedCookieValue")),
                        jar.get(target).associate { it.name to it.value },
                    )
                }
                seed()
                val items = items(source)
                SourcePreferenceBindingRuntime({ true }).use { runtime ->
                    val email = items.single { it.key == accountKey }
                    val invalid = runtime.execute(email, "not-an-email")
                    val directFailure = if (invalid.feedback == PreferenceActionFeedback.Unavailable) {
                        try {
                            checkNotNull(email.binding).change("not-an-email")
                            null
                        } catch (error: LinkageError) {
                            error.javaClass.name + ": " + error.message
                        }
                    } else {
                        null
                    }
                    assertEquals(
                        PreferenceActionFeedback.Rejected,
                        invalid.feedback,
                        "Original callback linkage: $directFailure",
                    )
                    assertEquals(text("accountA"), preferences.getString(accountKey, null))
                    assertEquals(
                        (expiredNames + retainedName).toSet(),
                        jar.get(target).map {
                            it.name
                        }.toSet(),
                    )

                    assertEquals(null, runtime.execute(email, text("accountB")).feedback)
                    assertEquals(text("accountB"), preferences.getString(accountKey, null))
                    assertEquals(listOf(retainedName), jar.get(target).map { it.name })
                    assertEquals(text("retainedCookieValue"), jar.get(target).single().value)

                    seed()
                    val password = items.single { it.key == passwordKey }
                    assertTrue(password.isSensitive)
                    assertEquals(null, runtime.execute(password, text("passwordB")).feedback)
                    assertEquals(text("passwordB"), preferences.getString(passwordKey, null))
                    assertEquals(listOf(retainedName), jar.get(target).map { it.name })
                    assertEquals(text("retainedCookieValue"), jar.get(target).single().value)
                    assertFalse(password.summary.orEmpty().contains(text("passwordB")))
                }
            }
        }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `Zaimanhua current and installed account changes clear the original token`(
        historical: Boolean,
        @TempDir root: File,
    ) = runBlocking<Unit> {
        fixture("zaimanhua", root, historical) { source, preferences, _ ->
            credentialsChangeClearsToken(source, preferences, "USERNAME", "fixture-user-b")
        }
    }

    @Test
    fun `Tongli original email and password callbacks clear the previous token`(
        @TempDir root: File,
    ) = runBlocking<Unit> {
        fixture("tongli", root) { source, preferences, _ ->
            credentialsChangeClearsToken(source, preferences, "EMAIL", "account-b@example.invalid")
        }
    }

    private suspend fun credentialsChangeClearsToken(
        source: Source,
        preferences: SharedPreferences,
        accountKey: String,
        candidate: String,
    ) {
        preferences.edit().putString(accountKey, "fixture-account-a").putString("PASSWORD", "fixture-password-a")
            .putString("TOKEN", "fixture-old-token").commit()
        val items = items(source)
        SourcePreferenceBindingRuntime({ true }).use { runtime ->
            assertEquals(null, runtime.execute(items.single { it.key == accountKey }, candidate).feedback)
            assertEquals(candidate, preferences.getString(accountKey, null))
            assertEquals("", preferences.getString("TOKEN", null))
            preferences.edit().putString("TOKEN", "fixture-second-old-token").commit()
            assertEquals(null, runtime.execute(items.single { it.key == "PASSWORD" }, "fixture-password-b").feedback)
            assertEquals("fixture-password-b", preferences.getString("PASSWORD", null))
            assertEquals("", preferences.getString("TOKEN", null))
        }
    }

    @Test
    fun `Noy summary callbacks persist settings without authenticating or touching cookies`(@TempDir root: File) =
        runBlocking<Unit> {
            fixture("noyacg", root) { source, preferences, jar ->
                preferences.edit().putString(
                    "USERNAME",
                    "fixture-account-a",
                ).putString("TOKEN", "fixture-sentinel").commit()
                val target = "https://www.noyacg.com/".toHttpUrl()
                jar.saveFromResponse(
                    target,
                    listOf(
                        Cookie.Builder().name("existing").value("fixture-cookie")
                            .hostOnlyDomain(target.host).build(),
                    ),
                )
                val items = items(source)
                val account = items.single { it.key == "USERNAME" }
                SourcePreferenceBindingRuntime({ true }).use { runtime ->
                    assertEquals(null, runtime.execute(account, "fixture-account-b").feedback)
                    assertEquals("fixture-account-b", preferences.getString("USERNAME", null))
                    assertEquals("fixture-account-b", account.summary)
                    assertEquals("fixture-sentinel", preferences.getString("TOKEN", null))
                    assertEquals("fixture-cookie", jar.get(target).single().value)
                    val password = items.single { it.key == "PASSWORD" }
                    assertTrue(password.isSensitive)
                    assertEquals(null, runtime.execute(password, "fixture-password-b").feedback)
                    assertEquals("********", password.summary)
                }
            }
        }

    @Test
    fun `a retired preference owner cannot invoke the original token clearing callback`(@TempDir root: File) =
        runBlocking<Unit> {
            fixture("zaimanhua", root) { source, preferences, _ ->
                preferences.edit().putString(
                    "USERNAME",
                    "fixture-account-a",
                ).putString("TOKEN", "fixture-old-token").commit()
                val username = items(source).single { it.key == "USERNAME" }
                val runtime = SourcePreferenceBindingRuntime({ true })
                runtime.close()
                assertEquals(
                    PreferenceActionFeedback.Unavailable,
                    runtime.execute(username, "fixture-account-b").feedback,
                )
                assertEquals("fixture-account-a", preferences.getString("USERNAME", null))
                assertEquals("fixture-old-token", preferences.getString("TOKEN", null))
            }
        }

    private fun items(source: Source): List<JvmPreferenceItem> {
        val state = resolveSourcePreferencesState(source)
        assertTrue(state is SourcePreferencesState.Content, "Original source preferences must be available")
        return (state as SourcePreferencesState.Content).items.also { values ->
            values.filterIsInstance<EditTextPreference>().forEach { assertNotNull(it.binding) }
        }
    }

    private suspend fun fixture(
        slug: String,
        root: File,
        historical: Boolean = false,
        block: suspend (Source, SharedPreferences, DesktopCookieJar) -> Unit,
    ) {
        Sb07RealExtensionFixture.isolatePreferences()
        val previous = Injekt
        val context = initDesktopDIForTest(File(root, "profile"), DesktopPreferenceStore())
        try {
            val jar = Injekt.get<DesktopNetworkHelper>().cookieJar
            val client = Injekt.get<NetworkHelper>().client.newBuilder().addInterceptor {
                error("Preference-only callbacks must not access any network")
            }.build()
            Sb07RealExtensionFixture.bindNetworkClient(client)
            val loaded = if (historical) {
                Sb07RealExtensionFixture.loadHistorical(slug, File(root, "extension"))
            } else {
                Sb07RealExtensionFixture.load(slug, File(root, "extension"))
            }
            try {
                val source = loaded.first().source
                val preferences = Context().getSharedPreferences("source_${source.id}", Context.MODE_PRIVATE)
                preferences.edit().clear().commit()
                block(source, preferences, jar)
            } finally {
                loaded.map { it.classLoader }.distinct().filterIsInstance<AutoCloseable>().forEach { it.close() }
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        } finally {
            context.closeAndJoin()
            Injekt = previous
        }
    }
}
