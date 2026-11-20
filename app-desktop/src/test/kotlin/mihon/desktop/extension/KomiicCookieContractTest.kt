package mihon.desktop.extension

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.runBlocking
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.domain.error.AppError
import mihon.domain.extension.model.ExtensionArtifact
import mihon.domain.extension.model.ExtensionSourceDescriptor
import mihon.domain.extension.model.RepositoryIdentity
import mihon.domain.extension.service.ExtensionInstallState
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

@Isolated
@Tag("real-source-account")
class KomiicCookieContractTest {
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
                        else -> error("Unexpected fixture endpoint ${request.path}")
                    }
                }.use { transport ->
                    Sb07RealExtensionFixture.bindNetworkClient(transport.client(helper.client))
                    DesktopExtensionManager(
                        loader = DesktopExtensionLoader(root.resolve("extensions")),
                        artifactProvider = { _, destination -> apk.copyTo(destination, overwrite = true) },
                    ).use { manager ->
                        val descriptor =
                            ExtensionSourceDescriptor(792_932_060_924_485_302L, "zh", "Komiic", "https://$host")
                        val artifact = ExtensionArtifact(
                            name = "Komiic",
                            packageName = "eu.kanade.tachiyomi.extension.zh.komiic",
                            versionCode = 106011L,
                            versionName = "1.6.11",
                            language = "zh",
                            isNsfw = false,
                            sources = listOf(descriptor),
                            repository = RepositoryIdentity(
                                "https://fixture.invalid/repo",
                                "Komiic",
                                Sb07RealExtensionFixture.SIGNER,
                            ),
                            downloadUrl = "https://fixture.invalid/komiic.apk",
                            iconUrl = "",
                            declaredSha256 = "25e0ec8c24cf80fa8e906ef0ed238020cff3e3511eafc49c1c085bcd2ca8572e",
                        )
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
