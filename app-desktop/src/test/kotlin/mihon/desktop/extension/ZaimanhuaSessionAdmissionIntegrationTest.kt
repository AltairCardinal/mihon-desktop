package mihon.desktop.extension

import android.content.Context
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@Isolated
@Tag("real-source-account")
class ZaimanhuaSessionAdmissionIntegrationTest {
    @Test
    fun `a delayed original login must retain admission until its token write and outer request complete`(
        @TempDir root: File,
    ) = runBlocking<Unit> {
        Sb07RealExtensionFixture.isolatePreferences()
        val previous = Injekt
        val profile = initDesktopDIForTest(root.resolve("profile"), inMemoryDesktopPreferenceStore())
        val loginStarted = CountDownLatch(1)
        val releaseLogin = CountDownLatch(1)
        val payload = """{"uid":"fixture-account-a","exp":${System.currentTimeMillis() / 1000 + 3600}}"""
        val token = "fixture.${Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray())}.fixture"
        try {
            Sb07LoopbackTransport(setOf("v4api.zaimanhua.com", "account-api.zaimanhua.com")) { request ->
                when (request.path.substringBefore('?')) {
                    "/v1/login/passwd" -> {
                        loginStarted.countDown()
                        check(releaseLogin.await(10, TimeUnit.SECONDS)) { "Synthetic login was not released" }
                        Sb07LoopbackTransport.Response(
                            body = """{"errno":0,"errmsg":"","data":{"user":{"token":"$token"}}}""",
                        )
                    }
                    "/app/v1/comic/chapter/fixture-current" -> Sb07LoopbackTransport.Response(
                        body = """{"errno":0,"errmsg":"","data":{}}""",
                    )
                    else -> Sb07LoopbackTransport.Response(404, "Undeclared synthetic endpoint")
                }
            }.use { transport ->
                val client = transport.client(Injekt.get<NetworkHelper>().client)
                Sb07RealExtensionFixture.bindNetworkClient(client)
                withSignedZaimanhuaSessionFixture(root.resolve("extensions")) { _, source ->
                    val preferences = Context().getSharedPreferences("source_${source.id}", Context.MODE_PRIVATE)
                    preferences.edit().clear().putString("USERNAME", "fixture-account-a")
                        .putString("PASSWORD", "password").commit()
                    val request = async(Dispatchers.IO) {
                        source.client.newCall(
                            Request.Builder().url("https://v4api.zaimanhua.com/app/v1/comic/chapter/fixture-current")
                                .build(),
                        ).execute().use { response ->
                            response.body.string()
                            response.code
                        }
                    }
                    try {
                        assertTrue(withContext(Dispatchers.IO) { loginStarted.await(5, TimeUnit.SECONDS) })
                        assertFalse(
                            DesktopZaimanhuaSessionAuthority.requestGate.closeAndAwait(200),
                            "A synchronous token receive must drain the original login before writing preferences",
                        )
                    } finally {
                        releaseLogin.countDown()
                        assertEquals(200, request.await())
                        assertEquals(token, preferences.getString("TOKEN", null))
                        assertTrue(
                            preferences.getLong("__mihon_zmh_generation", 0) > 0,
                            "The original login must persist its operation generation before releasing admission",
                        )
                        DesktopZaimanhuaSessionAuthority.requestGate.resumeUnchanged()
                        preferences.edit().clear().commit()
                    }
                }
                client.connectionPool.evictAll()
            }
        } finally {
            releaseLogin.countDown()
            DesktopZaimanhuaSessionAuthority.requestGate.resumeUnchanged()
            profile.closeAndJoin()
            Injekt = previous
        }
    }
}
