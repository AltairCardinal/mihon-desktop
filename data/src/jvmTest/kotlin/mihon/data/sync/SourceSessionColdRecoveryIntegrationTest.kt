package mihon.data.sync

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.tachiyomi.network.CookieCommitResult
import eu.kanade.tachiyomi.network.CookieDelta
import eu.kanade.tachiyomi.network.CookieMergeResult
import eu.kanade.tachiyomi.network.CookieMutationOrigin
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.DesktopCookieHttpObservation
import eu.kanade.tachiyomi.network.DesktopCookieJar
import eu.kanade.tachiyomi.network.SessionCookie
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.data.sync.crypto.SyncAeadEngineFactory
import mihon.data.sync.crypto.SyncSpaceCrypto
import mihon.data.sync.runtime.SourceSessionExchangeCandidate
import mihon.data.sync.runtime.SyncPanelAction
import mihon.data.sync.runtime.SyncSetupStep
import mihon.data.sync.session.AuthInboxStatus
import mihon.data.sync.session.AuthOutboxStatus
import mihon.data.sync.session.AuthScopeDeliveryState
import mihon.data.sync.session.AuthSessionStore
import mihon.data.sync.session.AuthSourceSessionExchangePort
import mihon.data.sync.session.PlatformSessionApplyOutcome
import mihon.data.sync.session.PlatformSessionCapture
import mihon.data.sync.session.SourceSessionPlatformAdapter
import mihon.data.sync.transport.AuthGitChannel
import mihon.data.sync.transport.AuthGitPublishRecord
import mihon.data.sync.transport.AuthGitPublishStatus
import mihon.data.sync.transport.AuthRemoteScopeIndex
import mihon.data.sync.transport.GitHubSyncTransport
import mihon.domain.sync.runtime.SyncTrigger
import mihon.domain.sync.session.AuthMaterialItem
import mihon.domain.sync.session.AuthMaterialKind
import mihon.domain.sync.session.AuthRecordKind
import mihon.domain.sync.session.AuthSessionCryptoCodec
import mihon.domain.sync.session.AuthSessionRecord
import mihon.domain.sync.session.SourceSessionAccountIdentity
import mihon.domain.sync.session.SourceSessionAdapterIdentity
import mihon.domain.sync.session.SourceSessionMaterialKind
import mihon.domain.sync.session.SourceSessionMaterialMetadata
import mihon.domain.sync.session.SourceSessionScope
import mihon.domain.sync.session.SourceSessionSourceIdentity
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.data.Database
import tachiyomi.data.DatabaseMigration
import tachiyomi.data.DateColumnAdapter
import tachiyomi.data.History
import tachiyomi.data.JvmDatabaseHandler
import tachiyomi.data.Mangas
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.UpdateStrategyColumnAdapter
import java.io.File

class SourceSessionColdRecoveryIntegrationTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `startup resumes an encrypted pending inbox without a Git request`() = runBlocking {
        verifyColdRecovery(localNewer = false)
    }

    @Test
    fun `startup keeps a newer local account when the legacy inbox has no guard`() = runBlocking {
        verifyColdRecovery(localNewer = true)
    }

    @Test
    fun `ingress guard preserves a later local account after process restart`() = runBlocking {
        verifyColdRecovery(localNewer = true, guarded = true)
    }

    @Test
    fun `startup does not consume an inbox after the user disables source sync`() = runBlocking {
        verifyColdRecovery(localNewer = false, disabled = true)
    }

    @Test
    fun `disabling sync while the local write is suspended keeps the pending inbox`() = runBlocking {
        verifyColdRecovery(localNewer = false, disableDuringGenerationCheck = true)
    }

    @Test
    fun `startup does not apply an unrelated revoke to a newer local account`() = runBlocking {
        verifyColdRecovery(localNewer = true, revoke = true)
    }

    @Test
    fun `startup applies a revoke matching the previously published local account`() = runBlocking {
        verifyColdRecovery(localNewer = true, revoke = true, locallyPublished = true)
    }

    @Test
    fun `previously published epoch cannot revoke a later changed local account`() = runBlocking {
        verifyColdRecovery(localNewer = true, revoke = true, locallyPublished = true, replacePublished = true)
    }

    @Test
    fun `migration keeps old inbox guard unknown and first new guard survives duplicate`() = runBlocking {
        val path = File(directory, "migration.db")
        val driver = JdbcSqliteDriver("jdbc:sqlite:$path")
        Database.Schema.create(driver)
        driver.execute(null, "ALTER TABLE sync_auth_inbox DROP COLUMN local_guard_hmac", 0)
        driver.execute(null, "PRAGMA user_version = 48", 0)
        driver.execute(
            null,
            """
            INSERT INTO sync_auth_inbox
                (space_id, generation, opaque_scope_id, record_id, record_kind, actor_id, seq,
                 login_epoch, ciphertext_blob, plaintext_sha256, status, ephemeral, received_at)
            VALUES ('old', 1, 'scope', 'old-record', 'SESSION', 'peer', 1,
                    'epoch', X'01', 'digest', 'NEEDS_RESTART', 0, 1)
            """.trimIndent(),
            0,
        )
        DatabaseMigration.migrateAtomically(driver, 48, Database.Schema.version)
        val database = Database(
            driver,
            History.Adapter(DateColumnAdapter),
            Mangas.Adapter(StringListColumnAdapter, UpdateStrategyColumnAdapter),
        )
        val store = AuthSessionStore(JvmDatabaseHandler(database, driver))
        try {
            val old = store.inboxForScope("old", 1, "scope").single()
            assertEquals(null, old.localGuardHmac)
            val material = SyncSpaceCrypto.create("guard-space", 1, "guard-fixture-password")
            val opaque = AuthSessionCryptoCodec.opaqueScopeId(
                AuthSessionCryptoCodec.deriveSubkeys(material).namingKey,
                "guard-scope",
            )
            val record = AuthSessionRecord(
                recordId = "guarded", opaqueScopeId = opaque, scopeId = "guard-scope",
                adapterId = "fixture", adapterVersion = 1,
                accountIdentity = SourceSessionAccountIdentity.Unknown, loginEpoch = "epoch",
                actorId = "peer", seq = 1, parentRefs = emptyList(), kind = AuthRecordKind.SESSION,
                materials = listOf(
                    AuthMaterialItem(
                        kind = AuthMaterialKind.PERSISTENT_COOKIE,
                        name = "sid",
                        value = "secret",
                        domain = "example.test",
                        hostOnly = true,
                        path = "/",
                        expiresAtMillis = System.currentTimeMillis() + 60_000,
                    ),
                ),
            )
            val wire = AuthSessionCryptoCodec.encodeWireEnvelope(
                AuthSessionCryptoCodec.encrypt(SyncAeadEngineFactory.create(), material, record),
            )
            store.ingestInbox(material, wire, localGuardHmac = "a".repeat(64))
            store.ingestInbox(material, wire, localGuardHmac = "b".repeat(64))
            assertEquals("a".repeat(64), store.inboxForScope("guard-space", 1, opaque).single().localGuardHmac)
        } finally {
            driver.close()
        }
    }

    private suspend fun verifyColdRecovery(
        localNewer: Boolean,
        guarded: Boolean = false,
        disabled: Boolean = false,
        revoke: Boolean = false,
        locallyPublished: Boolean = false,
        replacePublished: Boolean = false,
        disableDuringGenerationCheck: Boolean = false,
    ) {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val token = request.headers["Cookie"].orEmpty()
                return when {
                    request.target == "/login-bob" -> MockResponse.Builder()
                        .code(200)
                        .addHeader("Set-Cookie", "sid=tok-bob; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600")
                        .build()
                    request.target == "/login-carol" -> MockResponse.Builder()
                        .code(200)
                        .addHeader("Set-Cookie", "sid=tok-carol; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600")
                        .build()
                    "sid=tok-alice" in token -> MockResponse(code = 200, body = "user:alice")
                    "sid=tok-bob" in token -> MockResponse(code = 200, body = "user:bob")
                    "sid=tok-carol" in token -> MockResponse(code = 200, body = "user:carol")
                    else -> MockResponse(code = 401, body = "unauthorized")
                }
            }
        }
        server.start()
        val driver = JdbcSqliteDriver("jdbc:sqlite:${File(directory, "cold.db")}")
        Database.Schema.create(driver)
        val database = Database(
            driver,
            History.Adapter(DateColumnAdapter),
            Mangas.Adapter(StringListColumnAdapter, UpdateStrategyColumnAdapter),
        )
        val storage = SyncRuntimeStorageContract.Storage(driver, JvmDatabaseHandler(database, driver))
        val cookieFile = File(directory, "cookies.json")
        val warmJar = DesktopCookieJar(cookieFile)
        val adapter = ColdCookieAdapter(warmJar, server.url("/").toString())
        val store = AuthSessionStore(storage.handler)
        val port = AuthSourceSessionExchangePort(store, adapter)
        try {
            SyncOnboardingFixture(storage, sourceSessionExchange = port).use { setup ->
                setup.existing("cold-fixture-password")
                setup.authorize()
                setup.begin()
                setup.panel.act(SyncPanelAction.SubmitPassword("cold-fixture-password"))
                withTimeout(10_000) { setup.panel.state.first { it.setupStep == SyncSetupStep.COMPLETE } }
                setup.panel.awaitIdle()
                val connection = requireNotNull(setup.runtime.connection())
                val stored = requireNotNull(
                    setup.runtime.onboarding.storage.connection(connection.spaceId, connection.generation),
                )
                val material = stored.material.material()
                val candidate = adapter.candidates(connection.spaceId, connection.generation).single()
                val key = adapter.canonicalScopeKey(candidate)
                val opaque = AuthSessionCryptoCodec.opaqueScopeId(
                    AuthSessionCryptoCodec.deriveSubkeys(material).namingKey,
                    key,
                )
                suspend fun login(user: String) {
                    val observation = DesktopCookieHttpObservation(warmJar)
                    val client = OkHttpClient.Builder()
                        .cookieJar(observation.cookieJar)
                        .addInterceptor(observation.bindingInterceptor)
                        .addNetworkInterceptor(observation.networkInterceptor)
                        .build()
                    client.newCall(Request.Builder().url(server.url("/login-$user")).build()).execute().close()
                }
                if (locallyPublished) {
                    login("bob")
                    val cookie = adapter.capture(candidate).cookies.single()
                    val own = AuthSessionRecord(
                        recordId = "published-bob",
                        opaqueScopeId = opaque,
                        scopeId = key,
                        adapterId = candidate.scope.adapter.id,
                        adapterVersion = candidate.scope.adapter.version,
                        accountIdentity = SourceSessionAccountIdentity.Unknown,
                        loginEpoch = "local-bob",
                        actorId = "local",
                        seq = 1,
                        parentRefs = emptyList(),
                        kind = AuthRecordKind.SESSION,
                        materials = listOf(
                            AuthMaterialItem(
                                kind = AuthMaterialKind.PERSISTENT_COOKIE,
                                name = cookie.name,
                                value = cookie.value,
                                domain = cookie.canonicalDomain,
                                hostOnly = cookie.hostOnly,
                                path = cookie.path,
                                expiresAtMillis = cookie.expiresAt,
                                secure = cookie.secure,
                                httpOnly = cookie.httpOnly,
                                sameSite = cookie.sameSite.name,
                            ),
                        ),
                    )
                    store.enqueueOutbox(material, own)
                    store.markOutboxStatus(
                        connection.spaceId,
                        connection.generation,
                        opaque,
                        own.recordId,
                        AuthOutboxStatus.PUBLISHED,
                    )
                }
                val record = AuthSessionRecord(
                    recordId = "pending-alice",
                    opaqueScopeId = opaque,
                    scopeId = key,
                    adapterId = candidate.scope.adapter.id,
                    adapterVersion = candidate.scope.adapter.version,
                    accountIdentity = SourceSessionAccountIdentity.Unknown,
                    loginEpoch = if (revoke) "" else "peer-alice",
                    actorId = "peer",
                    seq = 1,
                    parentRefs = if (locallyPublished) listOf("published-bob") else emptyList(),
                    kind = if (revoke) AuthRecordKind.REVOKE else AuthRecordKind.SESSION,
                    revokedEpochs = when {
                        locallyPublished -> setOf("local-bob")
                        revoke -> setOf("peer-alice")
                        else -> emptySet()
                    },
                    materials = if (revoke) {
                        emptyList()
                    } else {
                        listOf(
                            AuthMaterialItem(
                                kind = AuthMaterialKind.PERSISTENT_COOKIE,
                                name = "sid",
                                value = "tok-alice",
                                domain = server.hostName,
                                hostOnly = true,
                                path = "/",
                                expiresAtMillis = System.currentTimeMillis() + 3_600_000,
                                sameSite = "LAX",
                            ),
                        )
                    },
                )
                val wire = AuthSessionCryptoCodec.encodeWireEnvelope(
                    AuthSessionCryptoCodec.encrypt(SyncAeadEngineFactory.create(), material, record),
                )
                if (guarded) {
                    val transport = GitHubSyncTransport(
                        OkHttpClient(),
                        { "synthetic-token" },
                        setup.git.baseUrl,
                        spaceMaterial = material,
                    )
                    val result = AuthGitChannel(transport).publish(
                        connection.repository,
                        material,
                        listOf(
                            AuthGitPublishRecord(
                                record,
                                wire,
                                AuthRemoteScopeIndex(headRecordIds = listOf(record.recordId)),
                            ),
                        ),
                    )
                    assertEquals(AuthGitPublishStatus.PUBLISHED, result.status)
                    adapter.deferApply = true
                    setup.runtime.coordinator.synchronize(SyncTrigger.MANUAL)
                    assertEquals(
                        AuthInboxStatus.NEEDS_RESTART,
                        store.inboxForScope(connection.spaceId, connection.generation, opaque).single().status,
                    )
                    val pending = store.inboxForScope(connection.spaceId, connection.generation, opaque).single()
                    requireNotNull(pending.localGuardHmac)
                } else {
                    store.ingestInbox(material, wire)
                    store.recordApplyOutcome(
                        connection.spaceId,
                        connection.generation,
                        opaque,
                        record.recordId,
                        AuthInboxStatus.NEEDS_RESTART,
                    )
                }

                if (localNewer && !locallyPublished) login("bob")
                if (replacePublished) login("carol")
                if (disabled) setup.runtime.preferences.sourceSessions.setGlobal(false)
                val coldJar = DesktopCookieJar(cookieFile)
                val coldAdapter = ColdCookieAdapter(coldJar, server.url("/").toString())
                val coldPort = AuthSourceSessionExchangePort(AuthSessionStore(storage.handler), coldAdapter)
                val coldRuntime = setup.runtime(exchange = coldPort)
                try {
                    val requestsBefore = setup.git.server.requestCount
                    if (disableDuringGenerationCheck) {
                        val entered = CompletableDeferred<Unit>()
                        val release = CompletableDeferred<Unit>()
                        coldAdapter.generationGate = entered to release
                        coroutineScope {
                            val recovery = async { coldRuntime.resumeIfNeeded() }
                            withTimeout(5_000) { entered.await() }
                            coldRuntime.preferences.sourceSessions.setGlobal(false)
                            release.complete(Unit)
                            recovery.await()
                        }
                    } else {
                        coldRuntime.resumeIfNeeded()
                    }
                    assertEquals(requestsBefore, setup.git.server.requestCount)
                    val observation = DesktopCookieHttpObservation(coldJar)
                    val client = OkHttpClient.Builder()
                        .cookieJar(observation.cookieJar)
                        .addInterceptor(observation.bindingInterceptor)
                        .addNetworkInterceptor(observation.networkInterceptor)
                        .build()
                    val response = client.newCall(Request.Builder().url(server.url("/protected")).build())
                        .execute().use { it.code to it.body.string() }
                    assertEquals(
                        when {
                            disabled || disableDuringGenerationCheck || (locallyPublished && !replacePublished) ->
                                401 to "unauthorized"
                            replacePublished -> 200 to "user:carol"
                            localNewer -> 200 to "user:bob"
                            else -> 200 to "user:alice"
                        },
                        response,
                    )
                    if (localNewer && (!locallyPublished || replacePublished)) {
                        assertEquals(AuthScopeDeliveryState.CONFLICT, coldPort.scopeStates.value[1001L]?.deliveryState)
                    }
                    if (disabled || disableDuringGenerationCheck) {
                        assertEquals(
                            AuthInboxStatus.NEEDS_RESTART,
                            store.inboxForScope(connection.spaceId, connection.generation, opaque).single().status,
                        )
                    }
                } finally {
                    coldRuntime.stopPanel()
                }
            }
        } finally {
            storage.close()
            server.close()
        }
    }

    private class ColdCookieAdapter(
        private val jar: DesktopCookieJar,
        baseUrl: String,
    ) : SourceSessionPlatformAdapter {
        private val url = baseUrl.toHttpUrl()
        private val scope = CookieScope("host:${url.host}", setOf(url.host))
        private val identity = SourceSessionSourceIdentity(1001L, "fixture.source", "a".repeat(64))
        private val origin = SourceSessionScope.canonicalOrigin(baseUrl)!!
        var deferApply = false
        var generationGate: Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>>? = null
        override val supportsHotApply = false

        override fun isCandidateCurrent(candidate: SourceSessionExchangeCandidate) =
            candidate.scope.source == identity

        override fun candidates(spaceId: String, generation: Long) = listOf(
            SourceSessionExchangeCandidate(
                scope = SourceSessionScope(
                    source = identity,
                    adapter = SourceSessionAdapterIdentity("fixture.cold", 1),
                    origins = setOf(origin),
                    sharingSources = setOf(identity),
                    sharingComplete = true,
                    account = SourceSessionAccountIdentity.Unknown,
                    localEpoch = "fixture",
                ),
                trustedSources = setOf(identity),
                adapterSupported = true,
                catalogRevision = "fixture",
                materials = listOf(
                    SourceSessionMaterialMetadata(
                        id = "sid",
                        kind = SourceSessionMaterialKind.PERSISTENT_COOKIE,
                        origin = origin,
                        key = "sid",
                        attributesComplete = true,
                        firstParty = true,
                        sameSiteKnown = true,
                        partitionKnown = true,
                        partitioned = false,
                        declared = true,
                    ),
                ),
            ),
        )

        override suspend fun capture(candidate: SourceSessionExchangeCandidate): PlatformSessionCapture {
            val snapshot = jar.snapshot(scope)
            return PlatformSessionCapture(
                canonicalScopeKey(candidate),
                url.host,
                candidate.scope.account,
                snapshot.revision,
                false,
                snapshot.cookies,
                rawPreimageCookies = snapshot.cookies,
            )
        }

        override suspend fun isLocalGenerationCurrent(
            candidate: SourceSessionExchangeCandidate,
            expectedGen: Long,
        ): Boolean {
            generationGate?.let { (entered, release) ->
                entered.complete(Unit)
                release.await()
            }
            return jar.snapshot(scope).revision == expectedGen
        }

        override suspend fun apply(
            candidate: SourceSessionExchangeCandidate,
            cookies: List<SessionCookie>,
            expectedPreimage: List<SessionCookie>,
            clearScope: Boolean,
            extraMaterials: List<AuthMaterialItem>,
        ): PlatformSessionApplyOutcome {
            if (deferApply) return PlatformSessionApplyOutcome.NeedsRestart
            val current = jar.snapshot(scope)
            if (current.cookies != expectedPreimage) return PlatformSessionApplyOutcome.LocalNewerOrConflict
            val merged = CookieMergeResult.Merged(
                if (clearScope) emptyList() else cookies,
                CookieDelta(emptyList()),
                current.revision,
                current.epoch,
            )
            return when (val result = jar.compareAndSet(scope, merged, CookieMutationOrigin.Remote)) {
                is CookieCommitResult.Committed ->
                    PlatformSessionApplyOutcome.Applied("fixture", result.snapshot.revision)
                CookieCommitResult.Stale, is CookieCommitResult.Conflict ->
                    PlatformSessionApplyOutcome.LocalNewerOrConflict
                is CookieCommitResult.Rejected -> PlatformSessionApplyOutcome.NeedsAdapter
                CookieCommitResult.PersistenceFailure -> PlatformSessionApplyOutcome.Failed("persistence")
            }
        }
    }
}
