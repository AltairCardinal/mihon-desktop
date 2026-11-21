package mihon.data.sync

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.data.sync.runtime.SourceSessionExchangeCandidate
import mihon.data.sync.runtime.SourceSessionExchangeLease
import mihon.data.sync.runtime.SourceSessionExchangePort
import mihon.data.sync.runtime.SyncPanelAction
import mihon.data.sync.runtime.SyncSetupStep
import mihon.domain.sync.runtime.SourceSessionPreferences
import mihon.domain.sync.runtime.SyncRunStatus
import mihon.domain.sync.runtime.SyncTrigger
import mihon.domain.sync.session.SourceSessionAccountIdentity
import mihon.domain.sync.session.SourceSessionAdapterIdentity
import mihon.domain.sync.session.SourceSessionDirection
import mihon.domain.sync.session.SourceSessionEphemeralWindow
import mihon.domain.sync.session.SourceSessionMaterialKind
import mihon.domain.sync.session.SourceSessionMaterialMetadata
import mihon.domain.sync.session.SourceSessionPolicyStamp
import mihon.domain.sync.session.SourceSessionPortabilityDeclaration
import mihon.domain.sync.session.SourceSessionScope
import mihon.domain.sync.session.SourceSessionSourceIdentity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.data.Database
import tachiyomi.data.DateColumnAdapter
import tachiyomi.data.History
import tachiyomi.data.JvmDatabaseHandler
import tachiyomi.data.Mangas
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.UpdateStrategyColumnAdapter

class SourceSessionExchangeRuntimeTest {
    @Test
    fun `a declared token mutation uses the adapter scope for local publication`() = runBlocking<Unit> {
        val port = RecordingPort().apply {
            materialKind = SourceSessionMaterialKind.ACCESS_TOKEN
            materialDeclared = true
            declaration = SourceSessionPortabilityDeclaration(
                declaredStorage = mapOf("https://source.test:443" to setOf(materialKey)),
            )
        }
        withFixture("fixture-password", port) { setup ->
            val descriptor = checkNotNull(
                setup.runtime.onboarding.storage.connection("space", 1),
            ).material.material().descriptor
            val changes = setup.runtime.sourceSessions.authorizedLocalChanges(descriptor, setOf("fixture-token-group"))
            assertEquals(setOf("fixture-token-group"), changes.keys)
        }
    }

    @Test
    fun `confirmed action rejects oversized catalog initially and after admission`() = runBlocking {
        val port = RecordingPort()
        withFixture("fixture-password", port) { setup ->
            val descriptor = requireNotNull(
                setup.runtime.onboarding.storage.connection("space", 1),
            ).material.material().descriptor
            val candidate = port.candidates("space", 1).single()
            val owner = currentCoroutineContext().job
            port.extraCandidates = 128
            assertTrue(
                setup.runtime.sourceSessions.confirmedActionLease(descriptor, candidate, {
                    true
                }, owner) == null,
            )
            port.extraCandidates = 0
            val lease =
                requireNotNull(
                    setup.runtime.sourceSessions.confirmedActionLease(descriptor, candidate, {
                        true
                    }, owner),
                )
            assertTrue(lease.canTransfer(SourceSessionDirection.PUBLISH))
            port.extraCandidates = 128
            assertFalse(lease.canTransfer(SourceSessionDirection.PUBLISH))
            port.extraCandidates = 0
            assertFalse(
                lease.canTransfer(SourceSessionDirection.PUBLISH),
                "Oversized catalog invalidates this confirmation",
            )
        }
    }

    @Test
    fun `unprotected space synchronizes books without touching the source session port`() = runBlocking<Unit> {
        val port = RecordingPort()
        withFixture("", port) { setup ->
            setup.storage.favorite("/none-book")
            val result = setup.runtime.coordinator.synchronize(SyncTrigger.MANUAL)
            assertEquals(SyncRunStatus.SUCCESS, result.status)
            assertEquals(1, result.uploaded)
            assertEquals(emptyList<String>(), port.trace)
            assertEquals(0, port.candidateCalls, "None spaces must not enumerate session material")
        }
    }

    @Test
    fun `verified protected runtime reconciles before opening a bounded exchange lease`() = runBlocking<Unit> {
        val port = RecordingPort()
        withFixture("fixture-password", port) { setup ->
            port.onExchange = { lease ->
                assertTrue(lease.canTransfer(SourceSessionDirection.PUBLISH))
                assertTrue(lease.canTransfer(SourceSessionDirection.APPLY, ACCOUNT))
            }
            setup.storage.favorite("/protected-book")
            val result = setup.runtime.coordinator.synchronize(SyncTrigger.MANUAL)
            assertEquals(SyncRunStatus.SUCCESS, result.status)
            assertEquals(1, result.uploaded)
            assertEquals(listOf("reconcile", "exchange"), port.trace)
            assertEquals(1, port.leases.size)
            assertFalse(port.leases.single().canTransfer(SourceSessionDirection.PUBLISH), "Returning ends the lease")
        }
    }

    @Test
    fun `preference and catalog revisions revoke old leases without blocking ordinary books`() = runBlocking<Unit> {
        val port = RecordingPort()
        withFixture("fixture-password", port) { setup ->
            port.onExchange = { lease ->
                assertTrue(lease.canTransfer(SourceSessionDirection.PUBLISH))
                when (port.leases.size) {
                    1 -> {
                        setup.runtime.preferences.sourceSessions.setGlobal(false)
                        assertFalse(lease.canTransfer(SourceSessionDirection.PUBLISH))
                        setup.runtime.preferences.sourceSessions.setGlobal(true)
                        assertFalse(
                            lease.canTransfer(SourceSessionDirection.PUBLISH),
                            "Re-enable cannot revive a lease",
                        )
                    }
                    2 -> {
                        port.catalogRevision = "catalog-2"
                        assertFalse(
                            lease.canTransfer(SourceSessionDirection.PUBLISH),
                            "Catalog replacement must revoke it",
                        )
                    }
                }
            }
            repeat(3) { index ->
                setup.storage.favorite("/policy-book-$index")
                val result = setup.runtime.coordinator.synchronize(SyncTrigger.MANUAL)
                assertEquals(SyncRunStatus.SUCCESS, result.status)
                assertEquals(1, result.uploaded)
            }
            assertEquals(listOf("reconcile", "exchange", "reconcile", "exchange", "reconcile", "exchange"), port.trace)
            assertEquals(3, port.leases.size)
            assertNotEquals(port.leases[0].stamp, port.leases[1].stamp)
            assertNotEquals(port.leases[1].stamp, port.leases[2].stamp)
            port.leases.forEach { assertFalse(it.canTransfer(SourceSessionDirection.PUBLISH)) }
        }
    }

    @Test
    fun `device bound material stays local while ordinary books still upload`() = runBlocking<Unit> {
        val port = RecordingPort().apply { deviceBound = true }
        withFixture("fixture-password", port) { setup ->
            setup.storage.favorite("/device-bound-book")
            val result = setup.runtime.coordinator.synchronize(SyncTrigger.MANUAL)
            assertEquals(SyncRunStatus.SUCCESS, result.status)
            assertEquals(1, result.uploaded)
            assertEquals(emptyList<String>(), port.trace, "Metadata portability must gate the actual consumer")
        }
    }

    @Test
    fun `one sharing alias opt out blocks the actual session stage without blocking books`() = runBlocking<Unit> {
        val alias = SOURCE.copy(sourceId = 13)
        val port = RecordingPort().apply { sharing = setOf(SOURCE, alias) }
        withFixture("fixture-password", port) { setup ->
            setup.runtime.preferences.sourceSessions.setSource(
                SourceSessionPreferences.SourceKey("space", 1, alias.sourceId, alias.ownerPackage, alias.signerSha256),
                false,
            )
            setup.storage.favorite("/alias-paused-book")
            val result = setup.runtime.coordinator.synchronize(SyncTrigger.MANUAL)
            assertEquals(SyncRunStatus.SUCCESS, result.status)
            assertEquals(1, result.uploaded)
            assertEquals(emptyList<String>(), port.trace)
        }
    }

    @Test
    fun `separable groups expose only portable material to the actual exchange consumer`() = runBlocking<Unit> {
        val port = RecordingPort().apply {
            declaration = SourceSessionPortabilityDeclaration(allowSeparatedGroup = true)
            extraMaterials = listOf(
                SourceSessionMaterialMetadata(
                    "bound",
                    SourceSessionMaterialKind.PERSISTENT_COOKIE,
                    "https://source.test:443",
                    "cf_clearance",
                    attributesComplete = true,
                ),
            )
        }
        withFixture("fixture-password", port) { setup ->
            val result = setup.runtime.coordinator.synchronize(SyncTrigger.MANUAL)
            assertEquals(SyncRunStatus.SUCCESS, result.status)
            assertEquals(listOf("cookie"), port.exchangedCandidates.single().materials.map { it.id })
        }
    }

    @Test
    fun `metadata replacement revokes leases and reconciliation`() = runBlocking<Unit> {
        val port = RecordingPort()
        withFixture("fixture-password", port) { setup ->
            port.onExchange = { lease ->
                assertTrue(lease.canTransfer(SourceSessionDirection.PUBLISH))
                if (port.leases.size == 1) {
                    port.materialKey = "another-portable-cookie"
                } else {
                    port.declaration = SourceSessionPortabilityDeclaration(allowSeparatedGroup = true)
                }
                assertFalse(lease.canTransfer(SourceSessionDirection.PUBLISH), "All admission metadata binds the lease")
            }
            repeat(2) {
                assertEquals(SyncRunStatus.SUCCESS, setup.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
            }
            port.onReconcile = { port.materialKey = "replaced-during-reconcile" }
            assertEquals(SyncRunStatus.SUCCESS, setup.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
            assertEquals(2, port.leases.size, "Reconcile acknowledgement must not authorize newer metadata")
        }
    }

    @Test
    fun `session lease expires against runtime clock even if catalog time stays frozen`() = runBlocking<Unit> {
        val port = RecordingPort().apply {
            materialKind = SourceSessionMaterialKind.SESSION_COOKIE
            declaration = SourceSessionPortabilityDeclaration(
                sessionTransfer = SourceSessionEphemeralWindow("process", 1000, 2000, 1001, true, true),
            )
        }
        withFixture("fixture-password", port) { setup ->
            port.onExchange = { lease ->
                assertTrue(lease.canTransfer(SourceSessionDirection.PUBLISH))
                setup.now = 2000
                assertFalse(lease.canTransfer(SourceSessionDirection.PUBLISH))
            }
            assertEquals(SyncRunStatus.SUCCESS, setup.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
            assertEquals(1, port.leases.size)
        }
    }

    @Test
    fun `cancelled exchange owner cannot authorize a retained lease in non cancellable cleanup`() = runBlocking<Unit> {
        val port = RecordingPort()
        withFixture("fixture-password", port) { setup ->
            var allowedAfterCancellation = true
            port.onExchange = { lease ->
                assertTrue(lease.canTransfer(SourceSessionDirection.PUBLISH))
                currentCoroutineContext().cancel()
                withContext(NonCancellable) {
                    allowedAfterCancellation = lease.canTransfer(SourceSessionDirection.PUBLISH)
                }
            }
            supervisorScope {
                launch { setup.runtime.coordinator.synchronize(SyncTrigger.MANUAL) }.join()
            }
            assertEquals(1, port.leases.size)
            assertFalse(allowedAfterCancellation)
        }
    }

    @Test
    fun `expiry of one separated session material revokes the entire original lease`() = runBlocking<Unit> {
        val port = RecordingPort().apply {
            declaration = SourceSessionPortabilityDeclaration(
                allowSeparatedGroup = true,
                sessionTransfer = SourceSessionEphemeralWindow("process", 1000, 2000, 1001, true, true),
            )
            extraMaterials = listOf(
                SourceSessionMaterialMetadata(
                    "session",
                    SourceSessionMaterialKind.SESSION_COOKIE,
                    "https://source.test:443",
                    "session",
                    attributesComplete = true,
                ),
            )
        }
        withFixture("fixture-password", port) { setup ->
            port.onExchange = { lease ->
                assertTrue(lease.canTransfer(SourceSessionDirection.PUBLISH))
                setup.now = 2000
                assertFalse(lease.canTransfer(SourceSessionDirection.PUBLISH), "A reduced group needs a new lease")
            }
            assertEquals(SyncRunStatus.SUCCESS, setup.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
            assertEquals(1, port.leases.size)
        }
    }

    @Test
    fun `connection suspension cannot hide newer policy or catalog`() = runBlocking<Unit> {
        for (catalogChanged in listOf(false, true)) {
            val port = RecordingPort()
            withFixture("fixture-password", port) { setup ->
                val material = requireNotNull(
                    setup.runtime.onboarding.storage.connection("space", 1),
                ).material.material()
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                var checks = 0
                port.onExchange = { lease -> assertFalse(lease.canTransfer(SourceSessionDirection.PUBLISH)) }
                coroutineScope {
                    val run = async {
                        setup.runtime.sourceSessions.run(material) {
                            checks++
                            if (checks == 3) {
                                entered.complete(Unit)
                                release.await()
                            }
                            true
                        }
                    }
                    withTimeout(10_000) { entered.await() }
                    if (catalogChanged) {
                        port.catalogRevision = "catalog-after-suspension"
                    } else {
                        setup.runtime.preferences.sourceSessions.setGlobal(false)
                    }
                    release.complete(Unit)
                    run.await()
                }
                assertEquals(1, port.leases.size)
            }
        }
    }

    private suspend fun withFixture(
        password: String,
        port: RecordingPort,
        block: suspend (SyncOnboardingFixture) -> Unit,
    ) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver)
        val database = Database(
            driver,
            History.Adapter(DateColumnAdapter),
            Mangas.Adapter(StringListColumnAdapter, UpdateStrategyColumnAdapter),
        )
        SyncRuntimeStorageContract.Storage(driver, JvmDatabaseHandler(database, driver)).use { storage ->
            SyncOnboardingFixture(storage, sourceSessionExchange = port).use { setup ->
                setup.existing(password)
                setup.authorize()
                setup.begin()
                if (password.isNotEmpty()) {
                    setup.panel.act(SyncPanelAction.SubmitPassword(password))
                    withTimeout(10_000) { setup.panel.state.first { it.setupStep == SyncSetupStep.COMPLETE } }
                }
                assertEquals(if (password.isEmpty()) "none" else "password", setup.runtime.connection()?.protectionMode)
                port.enabled = true
                port.candidateCalls = 0
                block(setup)
            }
        }
    }

    private class RecordingPort : SourceSessionExchangePort {
        val trace = mutableListOf<String>()
        val leases = mutableListOf<SourceSessionExchangeLease>()
        var enabled = false
        var candidateCalls = 0
        var extraCandidates = 0
        var catalogRevision = "catalog-1"
        var declaration = SourceSessionPortabilityDeclaration()
        var extraMaterials = emptyList<SourceSessionMaterialMetadata>()
        var materialKey = "login"
        var materialKind = SourceSessionMaterialKind.PERSISTENT_COOKIE
        var materialDeclared = false
        var onReconcile: suspend () -> Unit = {}
        var deviceBound = false
        var sharing = setOf(SOURCE)
        var onExchange: suspend (SourceSessionExchangeLease) -> Unit = {}
        val exchangedCandidates = mutableListOf<SourceSessionExchangeCandidate>()
        override fun canonicalScopeKey(candidate: SourceSessionExchangeCandidate) = "fixture-token-group"

        override fun candidates(spaceId: String, generation: Long): List<SourceSessionExchangeCandidate> {
            candidateCalls++
            if (!enabled) return emptyList()
            return listOf(
                SourceSessionExchangeCandidate(
                    scope = SourceSessionScope(
                        SOURCE,
                        SourceSessionAdapterIdentity("fixture-adapter", 1),
                        setOf("https://source.test:443"),
                        sharingSources = sharing,
                        sharingComplete = true,
                        account = ACCOUNT,
                        localEpoch = "epoch-1",
                    ),
                    trustedSources = sharing,
                    adapterSupported = true,
                    catalogRevision = catalogRevision,
                    materials = listOf(
                        SourceSessionMaterialMetadata(
                            id = "cookie",
                            kind = materialKind,
                            origin = "https://source.test:443",
                            key = materialKey,
                            attributesComplete = true,
                            declared = materialDeclared,
                            accountValidated = materialDeclared,
                            expiryValidated = materialDeclared,
                            knownDeviceBound = deviceBound,
                        ),
                    ) + extraMaterials,
                    declaration = declaration,
                ),
            ).let { base ->
                base + (1..extraCandidates).map { index ->
                    val identity = SOURCE.copy(sourceId = SOURCE.sourceId + index)
                    base.single().copy(
                        scope = SourceSessionScope(
                            identity,
                            base.single().scope.adapter,
                            base.single().scope.origins,
                            setOf(identity),
                            true,
                            ACCOUNT,
                            "epoch-1",
                        ),
                        trustedSources = setOf(identity),
                    )
                }
            }
        }

        override suspend fun reconcile(
            candidate: SourceSessionExchangeCandidate,
            stamp: SourceSessionPolicyStamp,
        ): Boolean {
            trace += "reconcile"
            onReconcile()
            return true
        }

        override suspend fun exchange(candidate: SourceSessionExchangeCandidate, lease: SourceSessionExchangeLease) {
            trace += "exchange"
            exchangedCandidates += candidate
            leases += lease
            onExchange(lease)
        }
    }

    private companion object {
        val SOURCE = SourceSessionSourceIdentity(12, "fixture.source", "a".repeat(64))
        val ACCOUNT = SourceSessionAccountIdentity.Known("opaque-fixture-account")
    }
}
