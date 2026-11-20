package mihon.desktop.extension

import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.runBlocking
import mihon.desktop.di.initDesktopDIForTest
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertTrue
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.prefs.Preferences

@Isolated
@Tag("real-source-account")
class Sb07RealExtensionLoadingTest {
    @Test
    fun `production client reaches the original source TLS host through the physical fixture`(
        @TempDir directory: File,
    ) = runBlocking<Unit> {
        Sb07RealExtensionFixture.isolatePreferences()
        val previous = Injekt
        val context = initDesktopDIForTest(File(directory, "profile"), DesktopPreferenceStore())
        try {
            val production = Injekt.get<NetworkHelper>().client
            val plain = OkHttpClient()
            Sb07LoopbackTransport(setOf("picaapi.picacomic.com", "account-fixture.invalid")) {
                Sb07LoopbackTransport.Response(body = "fixture physical production client")
            }.use { transport ->
                val client = transport.client(production)
                try {
                    println(
                        "SB07 TLS production protocols=${production.protocols}, specs=${production.connectionSpecs}",
                    )
                    println("SB07 TLS plain protocols=${plain.protocols}, specs=${plain.connectionSpecs}")
                    println("SB07 TLS fixture proxy=${client.proxy?.type()}, leafSans=${transport.leafSans}")
                    assertAll(
                        listOf("account-fixture.invalid", "picaapi.picacomic.com").map { host ->
                            org.junit.jupiter.api.function.Executable {
                                assertDoesNotThrow({
                                    client.newCall(Request.Builder().url("https://$host/fixture").build())
                                        .execute().use { response ->
                                            assertEquals(200, response.code)
                                            assertEquals("fixture physical production client", response.body.string())
                                        }
                                }, "Physical production client host $host")
                            }
                        },
                    )
                } finally {
                    client.connectionPool.evictAll()
                }
            }
        } finally {
            context.closeAndJoin()
            Injekt = previous
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["hanabimanga", "zaimanhua", "tongli", "jinmantiantang", "picacomic", "noyacg"])
    fun `fixed paired artifacts authenticate and construct original source code`(
        slug: String,
        @TempDir directory: File,
    ) = checkPairedArtifacts(slug, directory)

    @Test
    fun `CCC official paired artifacts authenticate and load the original source`(@TempDir directory: File) =
        checkPairedArtifacts("creativecomic", directory, expectedSourceId = 8_346_821_279_138_091_413L)

    @Test
    fun `CCC directory is blocked before HTTP while the Desktop site storage bridge is missing`(
        @TempDir directory: File,
    ) =
        runBlocking<Unit> {
            Sb07RealExtensionFixture.isolatePreferences()
            val previous = Injekt
            val context = initDesktopDIForTest(File(directory, "profile"), DesktopPreferenceStore())
            try {
                val requests = AtomicInteger()
                Sb07RealExtensionFixture.bindNetworkClient(
                    Injekt.get<NetworkHelper>().client.newBuilder().addInterceptor {
                        requests.incrementAndGet()
                        error("Fixture must never send an external request")
                    }.build(),
                )
                val extension = Sb07RealExtensionFixture.load("creativecomic", File(directory, "extension")).single()
                try {
                    // Replace this boundary check with a successful request once S3 wires the scoped adapter.
                    val error = assertInstanceOf(
                        UnsupportedOperationException::class.java,
                        runCatching { extension.source.getPopularManga(1) }.exceptionOrNull(),
                    )
                    assertEquals("Desktop WebView engine unavailable", error.message)
                    assertEquals(0, requests.get())
                } finally {
                    (extension.classLoader as? AutoCloseable)?.close()
                }
            } finally {
                context.closeAndJoin()
                Injekt = previous
            }
        }

    private fun checkPairedArtifacts(
        slug: String,
        directory: File,
        expectedSourceId: Long? = null,
    ) = runBlocking<Unit> {
        Sb07RealExtensionFixture.isolatePreferences()
        assertEquals("mihon.desktop.platform.IsolatedDesktopPreferences", Preferences.userRoot().javaClass.name)
        listOf("apk", "jar").forEach { kind ->
            DefaultDesktopArtifactAuthenticator.authenticate(
                Sb07RealExtensionFixture.artifact(slug, kind),
                Sb07RealExtensionFixture.SIGNER,
                isApk = kind == "apk",
            )
        }
        val previous = Injekt
        val context = initDesktopDIForTest(File(directory, "profile"), DesktopPreferenceStore())
        try {
            Sb07RealExtensionFixture.bindNetworkClient(
                Injekt.get<NetworkHelper>().client.newBuilder().addInterceptor {
                    error("Fixture construction must not access any network")
                }.build(),
            )
            val loaded = Sb07RealExtensionFixture.load(slug, File(directory, "extension"))
            try {
                if (expectedSourceId != null) {
                    assertEquals(listOf(expectedSourceId), loaded.map { it.source.id })
                }
                loaded.forEach { extension ->
                    assertNotSame(javaClass.classLoader, extension.source.javaClass.classLoader)
                    assertTrue(extension.source.id != 0L)
                    assertTrue(extension.source.name.isNotBlank())
                }
            } finally {
                loaded.map { it.classLoader }.distinct().filterIsInstance<AutoCloseable>().forEach { it.close() }
            }
        } finally {
            context.closeAndJoin()
            Injekt = previous
        }
    }
}
