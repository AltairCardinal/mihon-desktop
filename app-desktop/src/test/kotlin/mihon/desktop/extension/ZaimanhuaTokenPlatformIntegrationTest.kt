@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package mihon.desktop.extension

import android.content.Context
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.data.sync.crypto.SyncSpaceCrypto
import mihon.data.sync.runtime.SourceSessionExchangeCandidate
import mihon.data.sync.runtime.SourceSessionExchangeLease
import mihon.data.sync.runtime.SourceSessionExchangePort
import mihon.data.sync.runtime.SourceSessionExchangeStage
import mihon.data.sync.session.PlatformSessionApplyOutcome
import mihon.data.sync.session.PlatformSessionApplyPermit
import mihon.data.sync.session.PlatformSessionApplyPreimage
import mihon.data.sync.session.ZaimanhuaTokenSessionPort
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.CredentialBackend
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.sync.DesktopSourceSessionPlatformAdapter
import mihon.desktop.sync.DesktopSyncSecureStore
import mihon.desktop.ui.extension.SourcePreferenceBindingRuntime
import mihon.desktop.ui.extension.SourcePreferencesState
import mihon.desktop.ui.extension.resolveSourcePreferencesState
import mihon.domain.sync.runtime.SourceSessionPreferences
import mihon.domain.sync.security.SyncSecureStore
import mihon.domain.sync.session.SourceSessionMaterialKind
import mihon.domain.sync.session.SourceSessionPolicyStamp
import mihon.domain.sync.session.ZaimanhuaAccessTokenContract
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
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
import java.util.concurrent.atomic.AtomicLong

@Isolated
@Tag("real-source-account")
class ZaimanhuaTokenPlatformIntegrationTest {
    @Test
    fun `signed 1_6_3 receives and clears its original account session`(@TempDir root: File) = runBlocking<Unit> {
        withTokenFixture(root, version = "1.6.3") { source, adapter, _, _ ->
            val candidate = adapter.candidates("fixture-space", 1).single()
            assertEquals(ZaimanhuaAccessTokenContract.ADAPTER, candidate.scope.adapter)
            val before = checkNotNull(adapter.capture(candidate))
            assertInstanceOf(
                PlatformSessionApplyOutcome.Applied::class.java,
                adapter.applyGroup(
                    candidate,
                    emptyList(),
                    listOf(ZaimanhuaAccessTokenContract.rawMaterial(token())),
                    PlatformSessionApplyPreimage(before),
                    false,
                    zaimanhuaReceivePermit(adapter, candidate, before.localOperationGeneration),
                ),
            )
            val updated = adapter.candidates("fixture-space", 1).single()
            val captured = checkNotNull(adapter.capture(updated))
            assertEquals(token(), captured.extraMaterials.single().value)
            assertInstanceOf(
                PlatformSessionApplyOutcome.Applied::class.java,
                adapter.clearLocallyRevokedGroup(updated, PlatformSessionApplyPreimage(captured)),
            )
            val preferences = Context().getSharedPreferences("source_${source.id}", Context.MODE_PRIVATE)
            assertNull(preferences.getString("TOKEN", null))
        }
    }

    @Test
    fun `cancelling an untouched capture drain preserves ongoing leases and resumes local requests`(
        @TempDir root: File,
    ) =
        runBlocking<Unit> {
            withTokenFixture(root) { _, adapter, _, _ ->
                val candidate = adapter.candidates("fixture-space", 1).single()
                checkNotNull(adapter.capture(candidate))
                val gate = DesktopZaimanhuaSessionAuthority.requestGate
                val original = gate.enter { true }
                val capture = async(Dispatchers.IO) { adapter.capture(candidate) }
                try {
                    withTimeout(2000) {
                        while (true) {
                            try {
                                gate.enter { true }.close()
                            } catch (_: java.io.IOException) {
                                break
                            }
                            kotlinx.coroutines.yield()
                        }
                    }
                    capture.cancelAndJoin()
                    gate.enter { true }.close()
                } finally {
                    original.close()
                    capture.cancelAndJoin()
                    gate.resumeUnchanged()
                }
            }
        }

    @Test
    fun `prepared rollback makes restored native values durable before clearing its marker`(@TempDir root: File) =
        runBlocking<Unit> {
            withTokenFixture(root) { source, adapter, store, _ ->
                val preferences = Context().getSharedPreferences("source_${source.id}", Context.MODE_PRIVATE)
                preferences.edit().clear().commit()
                val candidate = adapter.candidates("fixture-space", 1).single()
                val before = checkNotNull(adapter.capture(candidate))
                store.failCommit = true
                assertEquals(
                    PlatformSessionApplyOutcome.RepairRequired,
                    adapter.applyGroup(
                        candidate,
                        emptyList(),
                        listOf(ZaimanhuaAccessTokenContract.rawMaterial(token())),
                        PlatformSessionApplyPreimage(before),
                        false,
                        zaimanhuaReceivePermit(adapter, candidate, before.localOperationGeneration),
                    ),
                )
                val original = checkNotNull(DesktopZaimanhuaSessionAuthority.registration(source))
                val guarded = object : mihon.data.sync.session.ZaimanhuaTokenRegistration by original {
                    override fun replace(
                        expected: mihon.data.sync.session.ZaimanhuaPreferenceState,
                        target: mihon.data.sync.session.ZaimanhuaPreferenceState,
                    ): Boolean {
                        check(
                            target.pending || (target.token == expected.token && target.username == expected.username),
                        ) {
                            "Native restoration must be durable before releasing the pending marker"
                        }
                        return original.replace(expected, target)
                    }
                }
                val recovery = ZaimanhuaTokenSessionPort(
                    { listOf(guarded) },
                    { "fixture-recovery" },
                    store,
                    { _, _ -> error("Empty recovery must not authenticate") },
                )
                val restored = checkNotNull(recovery.capture(recovery.candidates("fixture-space", 1).single()))
                assertTrue(restored.extraMaterials.isEmpty())
                assertFalse(preferences.getBoolean("__mihon_zmh_pending", false))
            }
        }

    @Test
    fun `remote clear needs the real policy permit while durable local revoke has its own entry`(@TempDir root: File) =
        runBlocking<Unit> {
            withTokenFixture(root) { source, adapter, _, _ ->
                val preferences = Context().getSharedPreferences("source_${source.id}", Context.MODE_PRIVATE)
                preferences.edit().clear().commit()
                var candidate = adapter.candidates("fixture-space", 1).single()
                var capture = checkNotNull(adapter.capture(candidate))
                val target = listOf(ZaimanhuaAccessTokenContract.rawMaterial(token()))
                assertInstanceOf(
                    PlatformSessionApplyOutcome.Applied::class.java,
                    adapter.applyGroup(
                        candidate,
                        emptyList(),
                        target,
                        PlatformSessionApplyPreimage(capture),
                        false,
                        zaimanhuaReceivePermit(adapter, candidate, capture.localOperationGeneration),
                    ),
                )
                candidate = adapter.candidates("fixture-space", 1).single()
                capture = checkNotNull(adapter.capture(candidate))
                assertEquals(
                    PlatformSessionApplyOutcome.NeedsAdapter,
                    adapter.applyGroup(
                        candidate,
                        emptyList(),
                        emptyList(),
                        PlatformSessionApplyPreimage(capture),
                        true,
                        null,
                    ),
                )
                assertEquals(token(), preferences.getString("TOKEN", null))
                assertInstanceOf(
                    PlatformSessionApplyOutcome.Applied::class.java,
                    adapter.applyGroup(
                        candidate,
                        emptyList(),
                        emptyList(),
                        PlatformSessionApplyPreimage(capture),
                        true,
                        zaimanhuaReceivePermit(adapter, candidate, capture.localOperationGeneration),
                    ),
                )
                assertNull(preferences.getString("TOKEN", null))
                candidate = adapter.candidates("fixture-space", 1).single()
                capture = checkNotNull(adapter.capture(candidate))
                assertInstanceOf(
                    PlatformSessionApplyOutcome.Applied::class.java,
                    adapter.applyGroup(
                        candidate,
                        emptyList(),
                        target,
                        PlatformSessionApplyPreimage(capture),
                        false,
                        zaimanhuaReceivePermit(adapter, candidate, capture.localOperationGeneration),
                    ),
                )
                candidate = adapter.candidates("fixture-space", 1).single()
                capture = checkNotNull(adapter.capture(candidate))
                assertInstanceOf(
                    PlatformSessionApplyOutcome.Applied::class.java,
                    adapter.clearLocallyRevokedGroup(candidate, PlatformSessionApplyPreimage(capture)),
                )
                assertNull(preferences.getString("TOKEN", null))
            }
        }

    @Test
    fun `a real source opt out after journal preparation blocks the finite native write`(@TempDir root: File) =
        runBlocking<Unit> {
            withTokenFixture(root) { source, adapter, store, _ ->
                val preferences = Context().getSharedPreferences("source_${source.id}", Context.MODE_PRIVATE)
                preferences.edit().clear().commit()
                val candidate = adapter.candidates("fixture-space", 1).single()
                val capture = checkNotNull(adapter.capture(candidate))
                val policy = SourceSessionPreferences(inMemoryDesktopPreferenceStore())
                val permit = zaimanhuaReceivePermit(adapter, candidate, capture.localOperationGeneration, policy)
                store.onPrepared = {
                    val identity = candidate.scope.source
                    policy.setSource(
                        SourceSessionPreferences.SourceKey(
                            "fixture-space",
                            1,
                            identity.sourceId,
                            identity.ownerPackage,
                            identity.signerSha256,
                        ),
                        false,
                    )
                }
                assertEquals(
                    PlatformSessionApplyOutcome.LocalNewerOrConflict,
                    adapter.applyGroup(
                        candidate,
                        emptyList(),
                        listOf(ZaimanhuaAccessTokenContract.rawMaterial(token())),
                        PlatformSessionApplyPreimage(capture),
                        false,
                        permit,
                    ),
                )
                assertNull(preferences.getString("TOKEN", null))
                assertNull(store.read(ZaimanhuaTokenSessionPort.JOURNAL_KEY))
            }
        }

    @Test
    fun `the original settings save reaches the production token dirty feed after persistence`(@TempDir root: File) =
        runBlocking<Unit> {
            withTokenFixture(root) { source, adapter, _, _ ->
                val key = ZaimanhuaAccessTokenContract.canonicalScopeKey()
                val changed = async(start = CoroutineStart.UNDISPATCHED) {
                    adapter.localCookieChanges { "fixture-policy" }.first { key in it }
                }
                withTimeout(3000) {
                    while (
                        DesktopZaimanhuaSessionAuthority.localChanges.captureScopeAuthorization().byObserver.isEmpty()
                    ) {
                        kotlinx.coroutines.yield()
                    }
                }
                val state = resolveSourcePreferencesState(source) as SourcePreferencesState.Content
                SourcePreferenceBindingRuntime({ true }, source = source).use { runtime ->
                    assertNull(
                        runtime.execute(
                            state.items.single {
                                it.key == "USERNAME"
                            },
                            "fixture-local-edit",
                        ).feedback,
                    )
                }
                val change = withTimeout(3000) { changed.await() }.getValue(key)
                assertEquals("fixture-policy", change.authorizationVersion)
                assertEquals(
                    "fixture-local-edit",
                    Context().getSharedPreferences(
                        "source_${source.id}",
                        Context.MODE_PRIVATE,
                    ).getString("USERNAME", null),
                )
            }
        }

    @Test
    fun `an orphan prepared journal preserves a later original local token after restart`(@TempDir root: File) =
        runBlocking<Unit> {
            withTokenFixture(root) { source, adapter, store, createAdapter ->
                val preferences = Context().getSharedPreferences("source_${source.id}", Context.MODE_PRIVATE)
                preferences.edit().clear().commit()
                val candidate = adapter.candidates("fixture-space", 1).single()
                val before = checkNotNull(adapter.capture(candidate))
                store.crashAfterPrepare = true
                assertEquals(
                    PlatformSessionApplyOutcome.RepairRequired,
                    adapter.applyGroup(
                        candidate,
                        emptyList(),
                        listOf(ZaimanhuaAccessTokenContract.rawMaterial(token())),
                        PlatformSessionApplyPreimage(before),
                        false,
                        zaimanhuaReceivePermit(adapter, candidate, before.localOperationGeneration),
                    ),
                )
                assertFalse(preferences.getBoolean("__mihon_zmh_pending", false))
                val laterToken = token() + "_later"
                preferences.edit().putString("TOKEN", laterToken).commit()
                val restarted = createAdapter()
                val restored = checkNotNull(restarted.capture(restarted.candidates("fixture-space", 1).single()))
                assertEquals(listOf(ZaimanhuaAccessTokenContract.rawMaterial(laterToken)), restored.extraMaterials)
                assertNull(store.read(ZaimanhuaTokenSessionPort.JOURNAL_KEY))
            }
        }

    @Test
    fun `a receive leaves one generation available for prepared rollback`(@TempDir root: File) = runBlocking<Unit> {
        withTokenFixture(root) { source, adapter, _, _ ->
            val preferences = Context().getSharedPreferences("source_${source.id}", Context.MODE_PRIVATE)
            preferences.edit().clear().commit()
            val candidate = adapter.candidates("fixture-space", 1).single()
            checkNotNull(adapter.capture(candidate))
            preferences.edit().putLong("__mihon_zmh_generation", Long.MAX_VALUE - 1).commit()
            val before = checkNotNull(adapter.capture(candidate))
            assertEquals(
                PlatformSessionApplyOutcome.LocalNewerOrConflict,
                adapter.applyGroup(
                    candidate,
                    emptyList(),
                    listOf(ZaimanhuaAccessTokenContract.rawMaterial(token())),
                    PlatformSessionApplyPreimage(before),
                    false,
                    zaimanhuaReceivePermit(adapter, candidate, before.localOperationGeneration),
                ),
            )
            assertNull(preferences.getString("TOKEN", null))
        }
    }

    @Test
    fun `expiry reached during account proof cannot cross the native commit boundary`(
        @TempDir root: File,
    ) = runBlocking<Unit> {
        val expiry = 4102444800000L
        val clock = AtomicLong(expiry - 1000)
        withTokenFixture(root, clock::get, { clock.set(expiry) }) { source, adapter, _, _ ->
            val preferences = Context().getSharedPreferences("source_${source.id}", Context.MODE_PRIVATE)
            preferences.edit().clear().commit()
            val candidate = adapter.candidates("fixture-space", 1).single()
            val before = checkNotNull(adapter.capture(candidate))
            assertEquals(
                PlatformSessionApplyOutcome.LocalNewerOrConflict,
                adapter.applyGroup(
                    candidate,
                    emptyList(),
                    listOf(ZaimanhuaAccessTokenContract.rawMaterial(token())),
                    PlatformSessionApplyPreimage(before),
                    false,
                    zaimanhuaReceivePermit(adapter, candidate, before.localOperationGeneration),
                ),
            )
            assertNull(preferences.getString("TOKEN", null))
        }
    }

    @Test
    fun `receive persists the original token without copying a password and rejects a stale local generation`(
        @TempDir root: File,
    ) =
        runBlocking<Unit> {
            withTokenFixture(root) { source, adapter, _, _ ->
                val preferences = Context().getSharedPreferences("source_${source.id}", Context.MODE_PRIVATE)
                preferences.edit().clear().putString("PASSWORD", "synthetic-local-password").commit()
                val candidate = adapter.candidates("fixture-space", 1).single()
                val before = checkNotNull(adapter.capture(candidate))
                val material = ZaimanhuaAccessTokenContract.rawMaterial(token())
                assertInstanceOf(
                    PlatformSessionApplyOutcome.Applied::class.java,
                    adapter.applyGroup(
                        candidate,
                        emptyList(),
                        listOf(material),
                        PlatformSessionApplyPreimage(before),
                        false,
                        zaimanhuaReceivePermit(adapter, candidate, before.localOperationGeneration),
                    ),
                )
                assertEquals(material.value, preferences.getString("TOKEN", null))
                assertEquals("synthetic-local-password", preferences.getString("PASSWORD", null))
                val captured = checkNotNull(adapter.capture(candidate))
                assertEquals(listOf(material), captured.extraMaterials)
                assertEquals(captured.account, adapter.candidates("fixture-space", 1).single().scope.account)
                assertTrue(captured.localOperationGeneration > before.localOperationGeneration)
                val currentCandidate = adapter.candidates("fixture-space", 1).single()
                assertEquals(
                    PlatformSessionApplyOutcome.LocalNewerOrConflict,
                    adapter.applyGroup(
                        currentCandidate,
                        emptyList(),
                        listOf(material),
                        PlatformSessionApplyPreimage(before),
                        false,
                        zaimanhuaReceivePermit(adapter, currentCandidate, before.localOperationGeneration),
                    ),
                )
            }
        }

    @Test
    fun `a prepared encrypted journal rolls back the actual preference node before reopening source admission`(
        @TempDir root: File,
    ) =
        runBlocking<Unit> {
            withTokenFixture(root) { source, adapter, store, createAdapter ->
                val preferences = Context().getSharedPreferences("source_${source.id}", Context.MODE_PRIVATE)
                preferences.edit().clear().putString("PASSWORD", "synthetic-local-password").commit()
                val candidate = adapter.candidates("fixture-space", 1).single()
                val before = checkNotNull(adapter.capture(candidate))
                store.failCommit = true
                assertEquals(
                    PlatformSessionApplyOutcome.RepairRequired,
                    adapter.applyGroup(
                        candidate,
                        emptyList(),
                        listOf(ZaimanhuaAccessTokenContract.rawMaterial(token())),
                        PlatformSessionApplyPreimage(before),
                        false,
                        zaimanhuaReceivePermit(adapter, candidate, before.localOperationGeneration),
                    ),
                )
                assertTrue(preferences.getBoolean("__mihon_zmh_pending", false))
                assertFalse(
                    root.resolve("secrets").listFiles()!!.filter {
                        it.isFile
                    }.any { it.readText().contains(token()) },
                )
                val recovered = createAdapter()
                val recoveryCandidate = recovered.candidates("fixture-space", 1).single()
                val restored = checkNotNull(recovered.capture(recoveryCandidate))
                assertTrue(restored.extraMaterials.isEmpty())
                assertTrue(restored.localOperationGeneration > before.localOperationGeneration)
                assertFalse(preferences.getBoolean("__mihon_zmh_pending", false))
                assertNull(preferences.getString("TOKEN", null))
                assertEquals("synthetic-local-password", preferences.getString("PASSWORD", null))
                assertNull(store.read(ZaimanhuaTokenSessionPort.JOURNAL_KEY))
                DesktopZaimanhuaSessionAuthority.requestGate.enter { true }.close()
            }
        }

    private fun token(): String {
        val payload = """{"uid":"synthetic-receiving-account","exp":4102444800}"""
        return "fixture.${Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray())}.fixture"
    }

    private class FaultStore(private val delegate: SyncSecureStore) : SyncSecureStore by delegate {
        var failCommit = false
        var crashAfterPrepare = false
        var onPrepared: () -> Unit = {}
        override suspend fun compareAndSet(key: String, expected: String?, value: String?): Boolean {
            if (failCommit && expected != null && value != null) {
                failCommit = false
                return false
            }
            val changed = delegate.compareAndSet(key, expected, value)
            if (changed && expected == null && value != null) onPrepared()
            if (crashAfterPrepare && changed && expected == null && value != null) {
                crashAfterPrepare = false
                throw java.io.IOException("Synthetic process boundary before the pending marker")
            }
            return changed
        }
    }

    private suspend fun withTokenFixture(
        root: File,
        clock: () -> Long = System::currentTimeMillis,
        onAccountProof: () -> Unit = {},
        version: String = "1.6.2",
        block: suspend (
            eu.kanade.tachiyomi.source.online.HttpSource,
            DesktopSourceSessionPlatformAdapter,
            FaultStore,
            () -> DesktopSourceSessionPlatformAdapter,
        ) -> Unit,
    ) {
        Sb07RealExtensionFixture.isolatePreferences()
        val previous = Injekt
        val profile = initDesktopDIForTest(root.resolve("profile"), inMemoryDesktopPreferenceStore())
        try {
            Sb07LoopbackTransport(setOf("account-api.zaimanhua.com")) {
                onAccountProof()
                Sb07LoopbackTransport.Response(
                    body = """{"errno":0,"data":{"userInfo":{"uid":"synthetic-receiving-account"}}}""",
                )
            }.use { transport ->
                val helper = Injekt.get<DesktopNetworkHelper>()
                val client = transport.client(helper.client)
                val backend = object : CredentialBackend {
                    val values = mutableMapOf<String, String>()
                    override fun save(account: String, secret: CharArray) {
                        values[account] = secret.concatToString()
                    }
                    override fun load(account: String) = values[account]?.toCharArray()
                    override fun delete(account: String) {
                        values.remove(account)
                    }
                }
                val store = FaultStore(DesktopSyncSecureStore(root.resolve("secrets"), backend))
                withSignedZaimanhuaSessionFixture(root.resolve("extensions"), version) { manager, source ->
                    fun adapter() = DesktopSourceSessionPlatformAdapter(
                        helper.cookieJar,
                        { listOf(source) },
                        manager::sourceSessionTrust,
                        clock = clock,
                        registrationRevision = manager::sourceSessionCatalogRevision,
                        tokenSecureStore = store,
                        tokenClient = client,
                    )
                    try {
                        block(source, adapter(), store, ::adapter)
                    } finally {
                        Context().getSharedPreferences(
                            "source_${source.id}",
                            Context.MODE_PRIVATE,
                        ).edit().clear().commit()
                        DesktopZaimanhuaSessionAuthority.requestGate.resumeUnchanged()
                    }
                }
                client.connectionPool.evictAll()
            }
        } finally {
            profile.closeAndJoin()
            Injekt = previous
        }
    }

    @Test
    fun `the fixed signed plugin is offered by the production adapter as one token group`(@TempDir root: File) =
        runBlocking<Unit> {
            Sb07RealExtensionFixture.isolatePreferences()
            val previous = Injekt
            val profile = initDesktopDIForTest(root.resolve("profile"), inMemoryDesktopPreferenceStore())
            try {
                withSignedZaimanhuaSessionFixture(root.resolve("extensions")) { manager, source ->
                    val adapter = DesktopSourceSessionPlatformAdapter(
                        Injekt.get<DesktopNetworkHelper>().cookieJar,
                        { listOf(source) },
                        manager::sourceSessionTrust,
                        registrationRevision = manager::sourceSessionCatalogRevision,
                        tokenSecureStore = object : SyncSecureStore {
                            private val values = mutableMapOf<String, String>()
                            override suspend fun read(key: String) = values[key]
                            override suspend fun compareAndSet(
                                key: String,
                                expected: String?,
                                value: String?,
                            ): Boolean {
                                if (values[key] != expected) return false
                                if (value == null) values.remove(key) else values[key] = value
                                return true
                            }
                        },
                        tokenClient = Injekt.get<DesktopNetworkHelper>().client,
                    )
                    val candidate = adapter.candidates("fixture-space", 1).single()
                    assertTrue(
                        candidate.adapterSupported,
                        "The production adapter must recognize the fixed token group",
                    )
                    assertEquals(ZaimanhuaAccessTokenContract.ADAPTER, candidate.scope.adapter)
                    assertEquals(ZaimanhuaAccessTokenContract.ORIGINS, candidate.scope.origins)
                    assertEquals(listOf(SourceSessionMaterialKind.ACCESS_TOKEN), candidate.materials.map { it.kind })
                    assertEquals(listOf("TOKEN"), candidate.materials.map { it.key })
                    assertTrue(adapter.isCandidateCurrent(candidate))
                    assertEquals(ZaimanhuaAccessTokenContract.canonicalScopeKey(), adapter.canonicalScopeKey(candidate))
                }
            } finally {
                profile.closeAndJoin()
                Injekt = previous
            }
        }
}

internal suspend fun zaimanhuaReceivePermit(
    adapter: DesktopSourceSessionPlatformAdapter,
    candidate: SourceSessionExchangeCandidate,
    generation: Long,
    policy: SourceSessionPreferences = SourceSessionPreferences(inMemoryDesktopPreferenceStore()),
): PlatformSessionApplyPermit {
    val stage = SourceSessionExchangeStage(
        policy,
        object : SourceSessionExchangePort {
            override fun candidates(spaceId: String, generation: Long) = adapter.candidates(spaceId, generation)
            override suspend fun reconcile(
                candidate: SourceSessionExchangeCandidate,
                stamp: SourceSessionPolicyStamp,
            ) = true
            override suspend fun exchange(
                candidate: SourceSessionExchangeCandidate,
                lease: SourceSessionExchangeLease,
            ) = Unit
        },
    )
    val descriptor = SyncSpaceCrypto.create("fixture-space", 1, "synthetic-space-password").descriptor
    val lease = checkNotNull(
        stage.confirmedActionLease(
            descriptor,
            candidate,
            { true },
            currentCoroutineContext().job,
            nativeCommitUnderConnectionLock = true,
        ),
    )
    return PlatformSessionApplyPermit(generation, lease, null)
}
