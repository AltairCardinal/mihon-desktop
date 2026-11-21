@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package mihon.desktop.extension

import android.content.Context
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.data.sync.session.PlatformSessionApplyOutcome
import mihon.data.sync.session.PlatformSessionApplyPreimage
import mihon.data.sync.session.ZaimanhuaTokenSessionPort
import mihon.desktop.di.DesktopTestDIContext
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.CredentialBackend
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.sync.DesktopSourceSessionPlatformAdapter
import mihon.domain.sync.runtime.SourceSessionPreferences
import mihon.domain.sync.security.SyncSecureStore
import mihon.domain.sync.session.ZaimanhuaAccessTokenContract
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.Base64

@Isolated
@Tag("real-source-account")
@EnabledOnOs(OS.WINDOWS)
class ZaimanhuaLocalRecoveryWiringTest {
    @Test
    fun `pending recovery blocks an unsupported package version while its ordinary load remains available`(
        @TempDir root: File,
    ) =
        runBlocking<Unit> {
            Sb07RealExtensionFixture.isolatePreferences()
            val previous = Injekt
            val profile = initDesktopDIForTest(root.resolve("profile"), inMemoryDesktopPreferenceStore())
            val node = Context().getSharedPreferences(
                "source_${ZaimanhuaAccessTokenContract.SOURCE_ID}",
                Context.MODE_PRIVATE,
            )
            val directory = root.resolve("extensions")
            try {
                node.edit().clear().commit()
                withSignedZaimanhuaSessionFixture(directory) { _, _ -> Unit }
                val jar = directory.resolve("${ZaimanhuaAccessTokenContract.PACKAGE}.jar")
                val meta = checkNotNull(readExtensionMeta(jar))
                writeExtensionMeta(jar, meta.copy(versionCode = 106003, versionName = "1.6.3"))
                node.edit().putBoolean("__mihon_zmh_pending", true).commit()
                val loader = DesktopExtensionLoader(directory)
                val blocked = loader.loadExtensions()
                try {
                    assertTrue(blocked.isEmpty(), "A pending old node must not be published through an unknown version")
                    assertTrue(loader.diagnostics.isNotEmpty())
                } finally {
                    blocked.forEach { (it.classLoader as? AutoCloseable)?.close() }
                }
                node.edit().remove("__mihon_zmh_pending").commit()
                val ordinary = loader.loadExtensions()
                try {
                    assertEquals(1, ordinary.size)
                } finally {
                    ordinary.forEach { (it.classLoader as? AutoCloseable)?.close() }
                }
            } finally {
                node.edit().clear().commit()
                DesktopZaimanhuaSessionAuthority.requestGate.resumeUnchanged()
                profile.closeAndJoin()
                Injekt = previous
            }
        }

    @Test
    fun `reopening the production profile restores a pending token even when source sync is disabled`(
        @TempDir root: File,
    ) =
        runBlocking<Unit> {
            Sb07RealExtensionFixture.isolatePreferences()
            val previous = Injekt
            val preferences = inMemoryDesktopPreferenceStore()
            val backend = object : CredentialBackend {
                private val values = mutableMapOf<String, String>()
                override fun save(account: String, secret: CharArray) {
                    values[account] = secret.concatToString()
                }
                override fun load(account: String) = values[account]?.toCharArray()
                override fun delete(account: String) {
                    values.remove(account)
                }
            }
            var profile: DesktopTestDIContext? = null
            val sourcePrefs = Context().getSharedPreferences(
                "source_${ZaimanhuaAccessTokenContract.SOURCE_ID}",
                Context.MODE_PRIVATE,
            )
            try {
                sourcePrefs.edit().clear().commit()
                profile =
                    initDesktopDIForTest(root.resolve("profile"), preferences, credentialBackendFactory = { backend })
                val raw = """{"uid":"fixture-recovery-account","exp":4102444800}"""
                val token = "fixture.${Base64.getUrlEncoder().withoutPadding().encodeToString(
                    raw.toByteArray(),
                )}.fixture"
                Sb07LoopbackTransport(setOf("account-api.zaimanhua.com")) {
                    Sb07LoopbackTransport.Response(
                        body = """{"errno":0,"data":{"userInfo":{"uid":"fixture-recovery-account"}}}""",
                    )
                }.use { loopback ->
                    val helper = Injekt.get<DesktopNetworkHelper>()
                    val client = loopback.client(helper.client)
                    val durable = Injekt.get<SyncSecureStore>()
                    val failAfterNative = object : SyncSecureStore by durable {
                        override suspend fun compareAndSet(key: String, expected: String?, value: String?): Boolean =
                            if (expected != null &&
                                value != null
                            ) {
                                false
                            } else {
                                durable.compareAndSet(key, expected, value)
                            }
                    }
                    withSignedZaimanhuaSessionFixture(root.resolve("profile/extensions")) { manager, source ->
                        val adapter = DesktopSourceSessionPlatformAdapter(
                            helper.cookieJar,
                            { listOf(source) },
                            manager::sourceSessionTrust,
                            registrationRevision = manager::sourceSessionCatalogRevision,
                            tokenSecureStore = failAfterNative,
                            tokenClient = client,
                        )
                        val candidate = adapter.candidates("fixture-space", 1).single()
                        val before = checkNotNull(adapter.capture(candidate))
                        assertEquals(
                            PlatformSessionApplyOutcome.RepairRequired,
                            adapter.applyGroup(
                                candidate,
                                emptyList(),
                                listOf(ZaimanhuaAccessTokenContract.rawMaterial(token)),
                                PlatformSessionApplyPreimage(before),
                                false,
                                zaimanhuaReceivePermit(adapter, candidate, before.localOperationGeneration),
                            ),
                        )
                        assertTrue(sourcePrefs.getBoolean("__mihon_zmh_pending", false))
                    }
                    client.connectionPool.evictAll()
                }
                SourceSessionPreferences(preferences).setGlobal(false)
                profile.closeAndJoin()
                profile = null
                profile =
                    initDesktopDIForTest(root.resolve("profile"), preferences, credentialBackendFactory = { backend })
                assertFalse(SourceSessionPreferences(preferences).global().requested)
                assertTrue(
                    Injekt.get<DesktopExtensionManager>().getInstalledSources()
                        .any { it.id == ZaimanhuaAccessTokenContract.SOURCE_ID },
                )
                withTimeout(5000) {
                    while (true) {
                        val ready = runCatching {
                            DesktopZaimanhuaSessionAuthority.requestGate.enter { true }.close()
                        }.isSuccess
                        if (ready && !sourcePrefs.getBoolean("__mihon_zmh_pending", false)) break
                        delay(10)
                    }
                }
                assertNull(sourcePrefs.getString("TOKEN", null))
                assertTrue(Injekt.get<SyncSecureStore>().read(ZaimanhuaTokenSessionPort.JOURNAL_KEY) == null)
                DesktopZaimanhuaSessionAuthority.requestGate.enter { true }.close()
            } finally {
                profile?.closeAndJoin()
                sourcePrefs.edit().clear().commit()
                DesktopZaimanhuaSessionAuthority.requestGate.resumeUnchanged()
                Injekt = previous
            }
        }
}
