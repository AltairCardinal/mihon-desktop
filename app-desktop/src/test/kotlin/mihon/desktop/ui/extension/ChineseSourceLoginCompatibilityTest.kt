package mihon.desktop.ui.extension

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import cafe.adriel.voyager.navigator.CurrentScreen
import cafe.adriel.voyager.navigator.Navigator
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.online.HttpSource
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.domain.DesktopNotification
import mihon.desktop.domain.DesktopNotificationService
import mihon.desktop.extension.Sb07LoopbackTransport
import mihon.desktop.extension.Sb07RealExtensionFixture
import okhttp3.Headers
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.core.common.preference.DesktopPreferenceStore
import tachiyomi.i18n.session.SourceSessionMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.prefs.Preferences

@Isolated
@Tag("real-source-account")
@OptIn(ExperimentalComposeUiApi::class)
class ChineseSourceLoginCompatibilityTest {
    @ParameterizedTest(name = "Jinman historical={0}")
    @ValueSource(booleans = [false, true])
    fun `real Jinman immediate checkin runs original keyless callback without persisting true`(
        historical: Boolean,
        @TempDir directory: File,
    ) = runBlocking<Unit> {
        Sb07RealExtensionFixture.isolatePreferences()
        assertEquals("mihon.desktop.platform.IsolatedDesktopPreferences", Preferences.userRoot().javaClass.name)
        val previous = Injekt
        val context = initDesktopDIForTest(File(directory, "profile"), DesktopPreferenceStore())
        try {
            val notifications = CopyOnWriteArrayList<DesktopNotification>()
            val notificationCollector = launch(start = CoroutineStart.UNDISPATCHED) {
                Injekt.get<DesktopNotificationService>().notifications.collect { notifications += it }
            }
            try {
                Sb07LoopbackTransport(JINMAN_HOSTS) { request ->
                    when (request.path.substringBefore('?')) {
                        "/login" -> Sb07LoopbackTransport.Response(
                            body = """{"code":200,"data":{"uid":"fixture-member","jwttoken":"fixture-jwt"}}""",
                            headers = Headers.headersOf(
                                "Set-Cookie",
                                "${if (historical) "jmc_id" else "AVS"}=fixture-session; Path=/; HttpOnly",
                            ),
                        )
                        "/" -> if (historical &&
                            request.headers["Cookie"].orEmpty().contains("jmc_id=fixture-session")
                        ) {
                            Sb07LoopbackTransport.Response(
                                body = """<html><body><nav id="Comic_Top_Nav"><a href="/user/favorite">Saved</a>
                                    </nav><div id="bouns-popup" data-dailyid="7"></div></body></html>
                                """.trimIndent(),
                            )
                        } else {
                            Sb07LoopbackTransport.Response(404, "fixture refuses undeclared path")
                        }
                        "/ajax/user_daily_event" -> Sb07LoopbackTransport.Response(body = """{"oldStep":0}""")
                        "/ajax/user_daily_sign" -> if (
                            request.headers["Cookie"].orEmpty().contains("jmc_id=fixture-session")
                        ) {
                            Sb07LoopbackTransport.Response(body = """{"error":"","msg":"已经完成每日签到"}""")
                        } else {
                            Sb07LoopbackTransport.Response(401, "fixture requires session cookie")
                        }
                        "/daily" -> Sb07LoopbackTransport.Response(body = """{"code":200,"data":{"daily_id":7}}""")
                        "/daily_chk" -> Sb07LoopbackTransport.Response(
                            body = """{"code":200,"data":{"msg":"fixture checked"}}""",
                        )
                        // Exercise the original server-list fallback rather than copying its decryption.
                        "/newsvr-2025.txt" -> Sb07LoopbackTransport.Response(503, "fixture unavailable")
                        "/source-domains/jmcomic.txt" -> Sb07LoopbackTransport.Response(503, "fixture unavailable")
                        else -> Sb07LoopbackTransport.Response(404, "fixture refuses undeclared path")
                    }
                }.use { transport ->
                    val productionClient = Injekt.get<NetworkHelper>().client
                    val client = transport.client(productionClient)
                    Sb07RealExtensionFixture.bindNetworkClient(client)
                    val loaded = if (historical) {
                        Sb07RealExtensionFixture.loadHistorical("jinmantiantang", File(directory, "extension"))
                    } else {
                        Sb07RealExtensionFixture.load("jinmantiantang", File(directory, "extension"))
                    }
                    try {
                        val source = loaded.first().source
                        val id = source.id
                        val actualClient = (source as HttpSource).client
                        assertSame(
                            client.socketFactory,
                            actualClient.socketFactory,
                            "fixture routing must survive original source client derivation",
                        )
                        assertSame(
                            client.sslSocketFactory,
                            actualClient.sslSocketFactory,
                            "fixture TLS must survive original source client derivation",
                        )
                        assertEquals(
                            java.net.Proxy.NO_PROXY,
                            actualClient.proxy,
                            "fixture must never inherit a SOCKS or system proxy",
                        )
                        val preferences = Context().getSharedPreferences("source_$id", Context.MODE_PRIVATE)
                        val checkinPath = if (historical) "/ajax/user_daily_sign" else "/daily_chk"
                        fun notificationArrived(): Boolean = notifications.any {
                            if (historical) {
                                it.message == "签到成功：已经完成每日签到"
                            } else {
                                it.message == "签到：fixture checked"
                            }
                        }
                        preferences.edit().clear()
                            .putString("username", "fixture-user")
                            .putString("password", "fixture-password")
                            .commit()
                        val originalPasswordWasSet =
                            (resolveSourcePreferencesState(source) as? SourcePreferencesState.Content)
                                ?.items?.firstOrNull { it.key == "password" }?.summary == "已设置"
                        val dependencies = mockk<DesktopUiDependencies>(relaxed = true)
                        every { dependencies.sourceManager.get(id) } returns source
                        val scene = ImageComposeScene(760, 800, coroutineContext = currentCoroutineContext())
                        try {
                            scene.setContent {
                                CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                                    Navigator(SourcePreferencesScreen(id, source.name)) { CurrentScreen() }
                                }
                            }
                            await(scene, "original immediate-checkin row") { row(scene) != null }
                            await(scene, "initial keyless binding result") {
                                row(scene)?.let { !it.config.contains(SemanticsProperties.Disabled) } == true ||
                                    nodes(scene).any {
                                        it.config.contains(SemanticsProperties.Text) &&
                                            it.config[SemanticsProperties.Text].any { text ->
                                                text.text ==
                                                    SourceSessionMR.strings.desktop_source_preferences_action_unavailable.localized()
                                            }
                                    }
                            }
                            val action = requireNotNull(row(scene))
                            assertFalse(
                                action.config.contains(SemanticsProperties.Disabled),
                                "an original keyless action must not require a persistent preference key",
                            )
                            assertTrue(requireNotNull(action.config[SemanticsActions.OnClick].action).invoke())
                            val protocolFailure = runCatching {
                                await(scene, "original login and daily-checkin HTTP", diagnostic = {
                                    "passwordSummaryWasSet=$originalPasswordWasSet, requests=" +
                                        transport.requests.map {
                                            "${it.method} ${it.host}${it.path.substringBefore('?')}"
                                        } +
                                        ", deniedHosts=${transport.deniedHosts}, " +
                                        "deniedRoutes=${transport.deniedSocketRoutes}, " +
                                        "arrivals=${transport.arrivals}, safeToast=${notifications.map {
                                            neutralToast(it.message)
                                        }}"
                                }) {
                                    transport.requests.any { it.path.substringBefore('?') == checkinPath } &&
                                        preferences.getString("last_checkin_date", null) == LocalDate.now().toString()
                                }
                            }.exceptionOrNull()
                            val rejected = nodes(scene).any {
                                it.config.contains(SemanticsProperties.Text) &&
                                    it.config[SemanticsProperties.Text].any { text ->
                                        text.text ==
                                            SourceSessionMR.strings.desktop_source_preferences_value_rejected.localized()
                                    }
                            }
                            val toastFailure = runCatching {
                                await(scene, "original plugin Toast must reach app bus", diagnostic = {
                                    "notifications=${notifications.map {
                                        if (it.message.contains("fixture checked") ||
                                            it.message.contains("已经完成每日签到")
                                        ) {
                                            it.message
                                        } else {
                                            neutralToast(it.message)
                                        }
                                    }}"
                                }) {
                                    notificationArrived()
                                }
                            }.exceptionOrNull()
                            assertAll(
                                { assertFalse(rejected, "false keyless action is not a rejected preference edit") },
                                { if (protocolFailure != null) throw protocolFailure },
                                { if (toastFailure != null) throw toastFailure },
                            )
                            val paths = transport.requests.map { it.path.substringBefore('?') }
                            assertEquals(1, paths.count { it == "/login" })
                            assertEquals(
                                1,
                                paths.count {
                                    it == if (historical) "/ajax/user_daily_event" else "/daily"
                                },
                            )
                            assertEquals(1, paths.count { it == checkinPath })
                            if (historical) {
                                assertEquals(1, paths.count { it == "/" })
                                val home = transport.requests.single { it.path.substringBefore('?') == "/" }
                                val sign = transport.requests.single { it.path.substringBefore('?') == checkinPath }
                                assertTrue(home.headers["Cookie"].orEmpty().contains("jmc_id=fixture-session"))
                                assertTrue(sign.headers["Cookie"].orEmpty().contains("jmc_id=fixture-session"))
                                assertTrue(sign.body.contains("daily_id=7"))
                                assertTrue(sign.body.contains("oldStep=1"))
                            }
                            assertTrue(
                                transport.requests.single {
                                    it.path.substringBefore('?') == "/login"
                                }.body.contains("fixture-user"),
                            )
                            val toggle = flatten(requireNotNull(row(scene))).first {
                                it.config.contains(SemanticsProperties.ToggleableState)
                            }
                            assertEquals(ToggleableState.Off, toggle.config[SemanticsProperties.ToggleableState])
                            assertFalse(
                                preferences.contains(""),
                                "false callback must never persist a synthetic empty key",
                            )
                            assertFalse(preferences.getBoolean("auto_checkin", false))
                            await(scene, "original plugin Toast reaches the existing app snackbar bus") {
                                notificationArrived()
                            }
                            assertFalse(
                                nodes(scene).any {
                                    it.config.contains(SemanticsProperties.Text) &&
                                        it.config[SemanticsProperties.Text].any { text ->
                                            text.text ==
                                                SourceSessionMR.strings.desktop_source_preferences_value_rejected.localized()
                                        }
                                },
                                "false keyless action is not a rejected preference edit",
                            )
                        } finally {
                            scene.close()
                        }
                    } finally {
                        loaded.map {
                            it.classLoader
                        }.distinct().filterIsInstance<AutoCloseable>().forEach { it.close() }
                    }
                }
            } finally {
                notificationCollector.cancel()
            }
        } finally {
            context.closeAndJoin()
            Injekt = previous
        }
    }

    @ParameterizedTest(name = "Pica historical={0}")
    @ValueSource(booleans = [false, true])
    fun `real Pica preserves request time login renewal and failed credentials`(
        historical: Boolean,
        @TempDir directory: File,
    ) = runBlocking<Unit> {
        Sb07RealExtensionFixture.isolatePreferences()
        val previous = Injekt
        val context = initDesktopDIForTest(File(directory, "profile"), DesktopPreferenceStore())
        val loginCount = AtomicInteger()
        val renewAttempts = AtomicInteger()
        try {
            Sb07LoopbackTransport(setOf("picaapi.picacomic.com", "127.0.0.1", "68.183.234.72")) { request ->
                when (request.path.substringBefore('?')) {
                    "/init" -> Sb07LoopbackTransport.Response(body = """{"status":"ok","addresses":["127.0.0.1"]}""")
                    "/auth/sign-in" -> {
                        val number = loginCount.incrementAndGet()
                        if (request.body.contains("fixture-wrong")) {
                            Sb07LoopbackTransport.Response(401, """{"message":"fixture rejected"}""")
                        } else {
                            Sb07LoopbackTransport.Response(body = """{"data":{"token":"fixture-token-$number"}}""")
                        }
                    }
                    "/fixture/protected" -> Sb07LoopbackTransport.Response(body = "fixture authenticated")
                    "/fixture/renew" -> if (renewAttempts.incrementAndGet() == 1) {
                        Sb07LoopbackTransport.Response(401, "fixture expired")
                    } else {
                        Sb07LoopbackTransport.Response(body = "fixture renewed")
                    }
                    "/fixture/failure" -> Sb07LoopbackTransport.Response(401, "fixture expired")
                    else -> Sb07LoopbackTransport.Response(404, "fixture refuses undeclared path")
                }
            }.use { transport ->
                val productionClient = Injekt.get<NetworkHelper>().client
                val fixtureClient = transport.client(productionClient)
                Sb07RealExtensionFixture.bindNetworkClient(fixtureClient)
                var loaded = if (historical) {
                    Sb07RealExtensionFixture.loadHistorical("picacomic", File(directory, "extension"))
                } else {
                    Sb07RealExtensionFixture.load("picacomic", File(directory, "extension"))
                }
                try {
                    val sourceId = loaded.first().source.id
                    val preferences = Context().getSharedPreferences("source_$sourceId", Context.MODE_PRIVATE)
                    preferences.edit().clear().putString("USERNAME", "fixture-user")
                        .putString("PASSWORD", "fixture-password").putString("TOKEN", "")
                        .putString("APP_CHANNEL", "2").putString("APP_CHANNEL_URL", "http://127.0.0.1/init").commit()
                    // The real source caches TOKEN during construction. Seed the isolated store
                    // before constructing the instance that will execute the original interceptor.
                    loaded.map { it.classLoader }.distinct().filterIsInstance<AutoCloseable>().forEach { it.close() }
                    loaded = if (historical) {
                        Sb07RealExtensionFixture.loadHistorical("picacomic", File(directory, "seeded-extension"))
                    } else {
                        Sb07RealExtensionFixture.load("picacomic", File(directory, "seeded-extension"))
                    }
                    val source = loaded.first().source as HttpSource
                    val actualClient = source.client
                    assertSame(
                        fixtureClient.socketFactory,
                        actualClient.socketFactory,
                        "fixture routing must survive original source client derivation",
                    )
                    assertSame(
                        fixtureClient.sslSocketFactory,
                        actualClient.sslSocketFactory,
                        "fixture TLS must survive original source client derivation",
                    )
                    assertEquals(
                        java.net.Proxy.NO_PROXY,
                        actualClient.proxy,
                        "fixture must never inherit a SOCKS or system proxy",
                    )
                    fun call(path: String): Int = source.client.newCall(
                        Request.Builder().url("https://picaapi.picacomic.com$path").build(),
                    ).execute().use { it.code }
                    val first = runCatching { call("/fixture/protected") }
                    assertTrue(
                        first.isSuccess,
                        "Pica request failed with ${first.exceptionOrNull()?.javaClass?.name}; " +
                            "deniedHosts=${transport.deniedHosts}, deniedRoutes=${transport.deniedSocketRoutes}, " +
                            "paths=${transport.requests.map {
                                it.path.substringBefore('?')
                            }}, arrivals=${transport.arrivals}, " +
                            "frames=${first.exceptionOrNull()?.stackTrace?.take(32)?.map {
                                it.className + "." + it.methodName
                            }}",
                    )
                    assertEquals(200, first.getOrThrow())
                    assertEquals(1, loginCount.get())
                    assertEquals("fixture-token-1", preferences.getString("TOKEN", null))
                    assertEquals(200, call("/fixture/renew"))
                    assertEquals(2, loginCount.get())
                    assertEquals("fixture-token-2", preferences.getString("TOKEN", null))
                    val protectedRequest = transport.requests.single { it.path == "/fixture/protected" }
                    assertEquals("fixture-token-1", protectedRequest.headers["Authorization"])
                    val renewal = transport.requests.filter { it.path == "/fixture/renew" }
                    assertEquals(
                        listOf("fixture-token-1", "fixture-token-2"),
                        renewal.map {
                            it.headers["Authorization"]
                        },
                    )
                    preferences.edit().putString("PASSWORD", "fixture-wrong").commit()
                    assertThrows(IOException::class.java) { call("/fixture/failure") }
                    assertEquals(3, loginCount.get())
                    assertEquals(
                        "fixture-token-2",
                        preferences.getString("TOKEN", null),
                        "failed renewal must not fabricate a token",
                    )
                    assertEquals(1, transport.requests.count { it.path == "/fixture/failure" })
                    assertTrue(transport.requests.any { it.path == "/init" })
                } finally {
                    loaded.map { it.classLoader }.distinct().filterIsInstance<AutoCloseable>().forEach { it.close() }
                }
            }
        } finally {
            context.closeAndJoin()
            Injekt = previous
        }
    }

    private fun row(scene: ImageComposeScene): SemanticsNode? = nodes(scene).firstOrNull {
        it.config.contains(SemanticsActions.OnClick) && it.config.contains(SemanticsProperties.Text) &&
            it.config[SemanticsProperties.Text].any { text -> text.text == "立即签到" }
    }

    private fun neutralToast(message: String): String {
        val reason = message.substringAfter('：', message)
        val sensitive =
            Regex("(?i)fixture|password|username|auth|cookie|token|header|https?://|[{}=@]|[A-Za-z0-9_-]{24,}")
        return if (sensitive.containsMatchIn(reason)) {
            val type = Regex("[A-Za-z0-9_$.]+(?:Exception|Error)").find(reason)?.value
            "${message.substringBefore('：')}: ${type ?: "unclassified"}(${reason.length})"
        } else {
            reason.take(180)
        }
    }

    private suspend fun await(
        scene: ImageComposeScene,
        label: String,
        diagnostic: () -> String = { "" },
        condition: () -> Boolean,
    ) {
        repeat(800) {
            scene.render()
            if (condition()) return
            delay(10)
        }
        assertTrue(condition(), "$label ${diagnostic()}")
    }

    private fun flatten(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::flatten)

    private fun nodes(scene: ImageComposeScene): List<SemanticsNode> = scene.semanticsOwners.flatMap {
        flatten(it.rootSemanticsNode)
    }

    companion object {
        private val JINMAN_HOSTS = setOf(
            "rup4a04-c02.tos-cn-hongkong.bytepluses.com",
            "www.cdnhjk.net", "www.cdnutc.cc", "www.cdngwc.net", "www.cdngwc.club",
            "18comic.vip", "18comic.ink", "jmcomic-zzz.one", "jmcomic-zzz.org",
            "stevenyomi.github.io",
        )
    }
}
