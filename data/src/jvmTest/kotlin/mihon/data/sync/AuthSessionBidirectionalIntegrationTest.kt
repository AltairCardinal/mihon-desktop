package mihon.data.sync

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.tachiyomi.network.CookieCommitResult
import eu.kanade.tachiyomi.network.CookieDelta
import eu.kanade.tachiyomi.network.CookieMergeResult
import eu.kanade.tachiyomi.network.CookieMutationOrigin
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.DesktopCookieHttpObservation
import eu.kanade.tachiyomi.network.DesktopCookieJar
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import eu.kanade.tachiyomi.network.SourceSessionMerge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.data.sync.auth.GitHubSyncSpaceClient
import mihon.data.sync.crypto.SyncAeadEngineFactory
import mihon.data.sync.runtime.SourceSessionExchangeCandidate
import mihon.data.sync.runtime.SourceSessionExchangeContext
import mihon.data.sync.runtime.SourceSessionExchangeLease
import mihon.data.sync.runtime.SyncPanelAction
import mihon.data.sync.runtime.SyncPanelController
import mihon.data.sync.runtime.SyncRuntime
import mihon.data.sync.runtime.SyncSetupStep
import mihon.data.sync.session.AuthConflictChoice
import mihon.data.sync.session.AuthInboxStatus
import mihon.data.sync.session.AuthOutboxStatus
import mihon.data.sync.session.AuthScopeDeliveryState
import mihon.data.sync.session.AuthSessionStore
import mihon.data.sync.session.AuthSourceSessionExchangePort
import mihon.data.sync.session.PlatformSessionApplyOutcome
import mihon.data.sync.session.PlatformSessionApplyPermit
import mihon.data.sync.session.PlatformSessionApplyPreimage
import mihon.data.sync.session.PlatformSessionCapture
import mihon.data.sync.session.SourceSessionPlatformAdapter
import mihon.data.sync.transport.AuthGitPublishStatus
import mihon.data.sync.transport.GitHubSyncTransport
import mihon.domain.sync.auth.GitHubAccessToken
import mihon.domain.sync.crypto.SyncSpaceMaterial
import mihon.domain.sync.crypto.authenticationData
import mihon.domain.sync.runtime.SyncRunStatus
import mihon.domain.sync.runtime.SyncTrigger
import mihon.domain.sync.session.AuthIngestOutcome
import mihon.domain.sync.session.AuthMaterialItem
import mihon.domain.sync.session.AuthMaterialKind
import mihon.domain.sync.session.AuthRecordKind
import mihon.domain.sync.session.AuthSessionCryptoCodec
import mihon.domain.sync.session.AuthSessionRecord
import mihon.domain.sync.session.SourceSessionAccountIdentity
import mihon.domain.sync.session.SourceSessionAdapterIdentity
import mihon.domain.sync.session.SourceSessionMaterialKind
import mihon.domain.sync.session.SourceSessionMaterialMetadata
import mihon.domain.sync.session.SourceSessionPolicyStamp
import mihon.domain.sync.session.SourceSessionPortabilityDeclaration
import mihon.domain.sync.session.SourceSessionScope
import mihon.domain.sync.session.SourceSessionSourceIdentity
import mihon.domain.sync.transport.SyncRepository
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.CommittedPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.data.Database
import tachiyomi.data.DateColumnAdapter
import tachiyomi.data.History
import tachiyomi.data.JvmDatabaseHandler
import tachiyomi.data.Mangas
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.UpdateStrategyColumnAdapter
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AuthSessionBidirectionalIntegrationTest {

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `first account discovery publishes with unchanged authorization in the same run`() = runBlocking<Unit> {
        checkAccountDiscovery(changedAuthorization = false)
    }

    @Test
    fun `account discovery does not reuse a grant changed during capture`() = runBlocking<Unit> {
        checkAccountDiscovery(changedAuthorization = true)
    }

    private suspend fun checkAccountDiscovery(changedAuthorization: Boolean) {
        startAuthServer().use { server ->
            createPrimaryProfile(
                "sender-account-discovery-$changedAuthorization",
                server.url("/").toString().trimEnd('/'),
                "rs05-password",
            ).use { peer ->
                val (_, repository, _) = peer.connectionInfo()
                val git = requireNotNull(peer.ownerFixture).git
                assertEquals(200, peer.login("alice"))
                peer.adapter.onAccountDiscovery = {
                    if (changedAuthorization) {
                        peer.runtime.preferences.sourceSessions.setGlobal(false)
                        peer.runtime.preferences.sourceSessions.setGlobal(true)
                    }
                }
                assertEquals(SyncRunStatus.SUCCESS, peer.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
                assertEquals(
                    !changedAuthorization,
                    git.files(repository.branch).keys.any { it.startsWith(".mihon-sync/auth-v1/scopes/") },
                )
                assertEquals(200, peer.getProtected().first)
            }
        }
    }

    @Test
    fun `unpublishable local preimage creates no queued or remote session`() = runBlocking<Unit> {
        startAuthServer().use { server ->
            createPrimaryProfile(
                "sender-unpublishable-session",
                server.url("/").toString().trimEnd('/'),
                "rs05-password",
            ).use { peer ->
                val (material, repository, actor) = peer.connectionInfo()
                val space = material.descriptor.spaceId
                val generation = material.descriptor.generation
                val git = requireNotNull(peer.ownerFixture).git
                val originalHead = git.head(repository.branch)
                assertEquals(200, peer.login("alice"))
                peer.adapter.canPublish = false
                val candidate = peer.adapter.candidates(space, generation).single()
                assertTrue(requireNotNull(peer.adapter.capture(candidate)).cookies.isNotEmpty())
                val context = SourceSessionExchangeContext(repository, actor, material, peer.transport(material))
                val lease = SourceSessionExchangeLease(SourceSessionPolicyStamp("retained-local-preimage")) { _, _ ->
                    true
                }
                peer.port.withExecutionContext(context) { peer.port.exchange(candidate, lease) }
                assertTrue(peer.store.queuedOutbox(space, generation).isEmpty())
                assertEquals(originalHead, git.head(repository.branch))
                assertEquals(200, peer.getProtected().first)

                peer.adapter.canPublish = true
                peer.port.withExecutionContext(context) { peer.port.exchange(candidate, lease) }
                assertTrue(originalHead != git.head(repository.branch))
            }
        }
    }

    @Test
    fun `publisher reassembly does not republish a durable session head`() = runBlocking {
        startAuthServer().use { server ->
            createPrimaryProfile(
                "sender-published-head",
                server.url("/").toString().trimEnd('/'),
                "rs05-password",
            ).use { peer ->
                assertEquals(200, peer.login("alice"))
                assertEquals(200, peer.getProtected().first)
                assertEquals(SyncRunStatus.SUCCESS, peer.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
                val (material, repository, actor) = peer.connectionInfo()
                val space = material.descriptor.spaceId
                val generation = material.descriptor.generation
                val fixture = requireNotNull(peer.ownerFixture).git
                val publishedHead = fixture.head(repository.branch)
                val newStore = AuthSessionStore(peer.storage.handler)
                val restarted = AuthSourceSessionExchangePort(newStore, peer.adapter)
                val candidate = restarted.candidates(space, generation).single()
                val opaque = AuthSessionCryptoCodec.opaqueScopeId(
                    AuthSessionCryptoCodec.deriveSubkeys(material).namingKey,
                    peer.adapter.canonicalScopeKey(candidate),
                )
                val persisted = requireNotNull(newStore.scope(space, generation, opaque))
                assertTrue(persisted.appliedHeadId == null)
                assertEquals(1, persisted.causalState.activeRecordIds.size)
                assertTrue(newStore.queuedOutbox(space, generation).isEmpty())
                val stamp = SourceSessionPolicyStamp("reassembled-sender")
                val lease = SourceSessionExchangeLease(stamp) { _, _ -> true }
                val context = SourceSessionExchangeContext(repository, actor, material, peer.transport(material))
                restarted.withExecutionContext(context) {
                    assertTrue(restarted.reconcile(candidate, stamp, lease))
                    restarted.exchange(candidate, lease)
                }
                assertEquals(publishedHead, fixture.head(repository.branch))
                val after = requireNotNull(newStore.scope(space, generation, opaque))
                assertEquals(persisted.causalState.activeRecordIds, after.causalState.activeRecordIds)
            }
        }
    }

    @Test
    fun `session publish retries the same durable wire record after repeated Git failures`() = runBlocking {
        startAuthServer().use { server ->
            createPrimaryProfile(
                "session-queue-retry",
                server.url("/").toString().trimEnd('/'),
                "rs05-password",
            ).use { peer ->
                assertEquals(200, peer.login("alice"))
                assertEquals(200, peer.getProtected().first)
                val (material, repository, _) = peer.connectionInfo()
                val space = material.descriptor.spaceId
                val generation = material.descriptor.generation
                val fixture = requireNotNull(peer.ownerFixture).git
                fixture.nextCreateBlobResponse = MockResponse(code = 500)
                assertEquals(SyncRunStatus.SUCCESS, peer.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
                val original = peer.store.queuedOutbox(space, generation).single()
                assertEquals(AuthRecordKind.SESSION, original.kind)

                fixture.nextCreateBlobResponse = MockResponse(code = 500)
                assertEquals(SyncRunStatus.SUCCESS, peer.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
                val retried = peer.store.queuedOutbox(space, generation)
                assertEquals(listOf(original.recordId), retried.map { it.recordId })
                assertTrue(retried.single().wireEnvelope.contentEquals(original.wireEnvelope))

                assertEquals(SyncRunStatus.SUCCESS, peer.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
                assertTrue(peer.store.queuedOutbox(space, generation).isEmpty())
                val transport = peer.transport(material)
                val snapshot = transport.readSnapshot(repository, space, generation).getOrThrow()
                val remote = mihon.data.sync.transport.AuthGitChannel(transport).receive(repository, material, snapshot)
                assertEquals(listOf(original.recordId), remote.records.map { it.recordId })
            }
        }
    }

    @Test
    fun `changed local login retires only the superseded queued session`() = runBlocking {
        startAuthServer().use { server ->
            createPrimaryProfile(
                "session-queue-replaces-older-material",
                server.url("/").toString().trimEnd('/'),
                "rs05-password",
            ).use { peer ->
                assertEquals(200, peer.login("alice"))
                val (material, repository, _) = peer.connectionInfo()
                val space = material.descriptor.spaceId
                val generation = material.descriptor.generation
                val fixture = requireNotNull(peer.ownerFixture).git
                fixture.nextCreateBlobResponse = MockResponse(code = 500)
                assertEquals(SyncRunStatus.SUCCESS, peer.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
                val original = peer.store.queuedOutbox(space, generation).single()

                assertEquals(200, peer.login("bob"))
                assertEquals(200 to "user:bob", peer.getProtected())
                fixture.nextCreateBlobResponse = MockResponse(code = 500)
                assertEquals(SyncRunStatus.SUCCESS, peer.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
                val remaining = peer.store.queuedOutbox(space, generation)
                assertEquals(1, remaining.size)
                val latest = remaining.single()
                assertNotEquals(original.recordId, latest.recordId)
                val old = peer.store.outboxRecord(space, generation, original.opaqueScopeId, original.recordId)
                assertEquals(AuthOutboxStatus.DISCARDED, old?.status)

                assertEquals(SyncRunStatus.SUCCESS, peer.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
                assertTrue(peer.store.queuedOutbox(space, generation).isEmpty())
                val transport = peer.transport(material)
                val snapshot = transport.readSnapshot(repository, space, generation).getOrThrow()
                val remote = mihon.data.sync.transport.AuthGitChannel(transport).receive(repository, material, snapshot)
                assertEquals(listOf(latest.recordId), remote.records.map { it.recordId })
                val graph = requireNotNull(remote.index).scopes.getValue(latest.opaqueScopeId)
                assertTrue(original.recordId in graph.parentRefsByRecord.getValue(latest.recordId))
            }
        }
    }

    @Test
    fun `runtime recovery resumes an auth-only queue and honours a newer opt out`() = runBlocking {
        startAuthServer().use { server ->
            createPrimaryProfile(
                "auth-only-recovery",
                server.url("/").toString().trimEnd('/'),
                "rs05-password",
            ).use { peer ->
                assertEquals(200, peer.login("alice"))
                val (material, repository, _) = peer.connectionInfo()
                val space = material.descriptor.spaceId
                val generation = material.descriptor.generation
                val git = requireNotNull(peer.ownerFixture).git
                git.nextCreateBlobResponse = MockResponse(code = 500)
                assertEquals(SyncRunStatus.SUCCESS, peer.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
                assertTrue(!peer.runtime.hasResumableRun())
                val queued = peer.store.queuedOutbox(space, generation).single()
                assertTrue(peer.runtime.isRecoveryDue(), "An authorized outbox is work for the recovery scheduler")

                peer.runtime.preferences.sourceSessions.setGlobal(false)
                val before = git.server.requestCount
                assertTrue(!peer.runtime.isRecoveryDue())
                assertTrue(!peer.runtime.resumeIfNeeded())
                assertEquals(SyncRunStatus.SKIPPED, peer.runtime.coordinator.synchronize(SyncTrigger.RECOVERY).status)
                assertEquals(before, git.server.requestCount)
                assertEquals(queued.recordId, peer.store.queuedOutbox(space, generation).single().recordId)

                peer.runtime.preferences.sourceSessions.setGlobal(true)
                assertTrue(peer.runtime.resumeIfNeeded(), "There is eligible auth work without an unfinished book run")
                assertTrue(peer.store.queuedOutbox(space, generation).isEmpty())
                assertTrue(!peer.runtime.isRecoveryDue())
                val transport = peer.transport(material)
                val snapshot = transport.readSnapshot(repository, space, generation).getOrThrow()
                val remote = mihon.data.sync.transport.AuthGitChannel(transport).receive(repository, material, snapshot)
                assertEquals(listOf(queued.recordId), remote.records.map { it.recordId })
            }
        }
    }

    @Test
    fun `opt out during the publisher read blocks every later Git write`() = runBlocking {
        verifyPublisherOptOut(interruptAfterBlob = false)
    }

    @Test
    fun `opt out after an auth blob prevents later tree commit and ref writes`() = runBlocking {
        verifyPublisherOptOut(interruptAfterBlob = true)
    }

    private suspend fun kotlinx.coroutines.CoroutineScope.verifyPublisherOptOut(interruptAfterBlob: Boolean) {
        startAuthServer().use { server ->
            createPrimaryProfile(
                "publication-opt-out",
                server.url("/").toString().trimEnd('/'),
                "rs05-password",
            ).use { peer ->
                assertEquals(200, peer.login("alice"))
                val (material, repository, _) = peer.connectionInfo()
                val space = material.descriptor.spaceId
                val generation = material.descriptor.generation
                val git = requireNotNull(peer.ownerFixture).git
                val previousHead = git.head(repository.branch)
                val reads = AtomicInteger()
                val mutations = ConcurrentLinkedQueue<String>()
                val snapshotStarted = CompletableDeferred<Unit>()
                val release = CountDownLatch(1)
                val originalDispatcher = git.server.dispatcher
                git.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val path = request.url.encodedPath
                        val write = request.method != "GET" && "/git/" in path
                        if (write) mutations += path
                        val stop = if (interruptAfterBlob) {
                            request.method == "POST" && path.endsWith("/git/blobs")
                        } else {
                            request.method == "GET" && "/git/ref/heads/" in path && reads.incrementAndGet() == 2
                        }
                        if (stop) {
                            snapshotStarted.complete(Unit)
                            check(release.await(8, TimeUnit.SECONDS))
                        }
                        return originalDispatcher.dispatch(request)
                    }
                }

                val publisher = async { peer.runtime.coordinator.synchronize(SyncTrigger.MANUAL) }
                val queued = try {
                    withTimeout(5_000) { snapshotStarted.await() }
                    peer.store.queuedOutbox(space, generation).single().also {
                        assertEquals(if (interruptAfterBlob) 1 else 0, mutations.size)
                        peer.runtime.preferences.sourceSessions.setGlobal(false)
                    }
                } finally {
                    release.countDown()
                }
                assertEquals(SyncRunStatus.SUCCESS, publisher.await().status)
                assertEquals(if (interruptAfterBlob) 1 else 0, mutations.size, "Unexpected Git mutations: $mutations")
                assertEquals(previousHead, git.head(repository.branch))
                assertEquals(queued.recordId, peer.store.queuedOutbox(space, generation).single().recordId)
            }
        }
    }

    @Test
    fun `durable source logout retries identical ciphertext after Git failure without recapture`() = runBlocking {
        startAuthServer().use { server ->
            createPrimaryProfile(
                "logout-queue-retry",
                server.url("/").toString().trimEnd('/'),
                "rs05-password",
            ).use { peer ->
                val (material, repository, actor) = peer.connectionInfo()
                val candidate = peer.adapter.candidates(
                    material.descriptor.spaceId,
                    material.descriptor.generation,
                ).single()
                val key = peer.adapter.canonicalScopeKey(candidate)
                val opaque = AuthSessionCryptoCodec.opaqueScopeId(
                    AuthSessionCryptoCodec.deriveSubkeys(material).namingKey,
                    key,
                )
                val record =
                    AuthSessionRecord(
                        recordId = "confirmed-logout-fixed", opaqueScopeId = opaque, scopeId = key,
                        adapterId = candidate.scope.adapter.id, adapterVersion = candidate.scope.adapter.version,
                        accountIdentity = SourceSessionAccountIdentity.Unknown, loginEpoch = "", actorId = actor,
                        seq = 1, parentRefs = listOf("local-published-a"), kind = AuthRecordKind.REVOKE,
                        revokedEpochs = setOf("epoch-local-a"), revocationWatermark = 1, materials = emptyList(),
                    )
                val unconfirmed = record.copy(
                    recordId = "unconfirmed-old-session",
                    kind = AuthRecordKind.SESSION,
                    loginEpoch = "unconfirmed-old-epoch",
                    parentRefs = emptyList(),
                    revokedEpochs = emptySet(),
                    revocationWatermark = 0,
                    materials = listOf(
                        AuthMaterialItem(
                            kind = AuthMaterialKind.PERSISTENT_COOKIE,
                            name = "sid",
                            value = "unconfirmed",
                            domain = peer.host,
                            hostOnly = true,
                            path = "/",
                            expiresAtMillis = System.currentTimeMillis() + 3600000,
                        ),
                    ),
                )
                peer.store.enqueueOutbox(material, unconfirmed)
                val queued = peer.store.enqueueOutbox(material, record.copy(seq = 2))
                peer.adapter.captureUnavailable = true
                val context = mihon.data.sync.runtime.SourceSessionExchangeContext(
                    repository,
                    actor,
                    material,
                    peer.transport(material),
                )
                fun lease() = mihon.data.sync.runtime.SourceSessionExchangeLease(
                    mihon.domain.sync.session.SourceSessionPolicyStamp("retry-durable"),
                ) {
                        _,
                        _,
                    ->
                    true
                }
                peer.ownerFixture!!.git.nextCreateBlobResponse = MockResponse(code = 500)
                peer.port.withExecutionContext(context) { peer.port.exchange(candidate, lease()) }
                val pending = peer.store.queuedOutbox(
                    material.descriptor.spaceId,
                    material.descriptor.generation,
                ).single { it.kind == AuthRecordKind.REVOKE }
                assertEquals(record.recordId, pending.recordId)
                assertTrue(pending.wireEnvelope.contentEquals(queued.wireEnvelope))
                peer.port.withExecutionContext(context) { peer.port.exchange(candidate, lease()) }
                assertEquals(
                    listOf(unconfirmed.recordId),
                    peer.store.queuedOutbox(material.descriptor.spaceId, material.descriptor.generation).map {
                        it.recordId
                    },
                )
                val snapshot = context.transport.readSnapshot(
                    repository,
                    material.descriptor.spaceId,
                    material.descriptor.generation,
                ).getOrThrow()
                val remote = mihon.data.sync.transport.AuthGitChannel(context.transport)
                    .receive(repository, material, snapshot)
                assertEquals(listOf(record.recordId), remote.records.map { it.recordId })
                val index = remote.index!!.scopes.getValue(opaque)
                assertTrue(unconfirmed.recordId !in index.headRecordIds)
                assertTrue(unconfirmed.recordId !in index.parentRefsByRecord)
                assertTrue(unconfirmed.recordId !in index.recordEpochs)
                val published = peer.store.outboxRecord(
                    material.descriptor.spaceId,
                    material.descriptor.generation,
                    opaque,
                    record.recordId,
                )!!
                assertEquals(mihon.data.sync.session.AuthOutboxStatus.PUBLISHED, published.status)
                assertTrue(published.wireEnvelope.contentEquals(queued.wireEnvelope))
            }
        }
    }

    @Test
    fun `native clear without a verified local logout cannot revoke an unapplied remote epoch`() = runBlocking {
        startAuthServer().use { server ->
            createPrimaryProfile(
                "unproven-logout",
                server.url("/").toString().trimEnd('/'),
                "rs05-password",
            ).use { peer ->
                peer.login("alice")
                val (material, repository, actor) = peer.connectionInfo()
                val candidate = peer.adapter.candidates(
                    material.descriptor.spaceId,
                    material.descriptor.generation,
                ).single()
                val key = peer.adapter.canonicalScopeKey(candidate)
                val opaque = AuthSessionCryptoCodec.opaqueScopeId(
                    AuthSessionCryptoCodec.deriveSubkeys(material).namingKey,
                    key,
                )
                val remote = AuthSessionRecord(
                    recordId = "unapplied-b", opaqueScopeId = opaque, scopeId = key,
                    adapterId = candidate.scope.adapter.id, adapterVersion = candidate.scope.adapter.version,
                    accountIdentity = SourceSessionAccountIdentity.Known("bob"), loginEpoch = "epoch-remote-b",
                    actorId = "remote", seq = 1, parentRefs = emptyList(), kind = AuthRecordKind.SESSION,
                    materials = listOf(
                        AuthMaterialItem(
                            kind = AuthMaterialKind.PERSISTENT_COOKIE,
                            name = "sid",
                            value = "tok-bob",
                            domain = peer.host,
                            hostOnly = true,
                            path = "/",
                            expiresAtMillis =
                            System.currentTimeMillis() + 3600000,
                        ),
                    ),
                )
                val aead = SyncAeadEngineFactory.create()
                peer.store.ingestInbox(
                    material,
                    AuthSessionCryptoCodec.encodeWireEnvelope(AuthSessionCryptoCodec.encrypt(aead, material, remote)),
                )
                peer.store.recordApplyOutcome(
                    material.descriptor.spaceId,
                    material.descriptor.generation,
                    opaque,
                    remote.recordId,
                    mihon.data.sync.session.AuthInboxStatus.REJECTED,
                )
                peer.cookieJar.clearDomains(setOf(peer.host))
                // A finite native deletion observation is deliberately insufficient user/HTTP proof.
                peer.adapter.explicitDelete = true
                peer.port.withExecutionContext(
                    mihon.data.sync.runtime.SourceSessionExchangeContext(
                        repository,
                        actor,
                        material,
                        peer.transport(material),
                    ),
                ) {
                    peer.port.exchange(
                        candidate,
                        mihon.data.sync.runtime.SourceSessionExchangeLease(
                            mihon.domain.sync.session.SourceSessionPolicyStamp("test-native-clear"),
                        ) {
                                _,
                                _,
                            ->
                            true
                        },
                    )
                }
                val scope = peer.store.scope(material.descriptor.spaceId, material.descriptor.generation, opaque)!!
                assertEquals(setOf("unapplied-b"), scope.causalState.heads.keys)
                assertTrue(scope.causalState.revokedEpochs.isEmpty())
                assertTrue(
                    peer.store.queuedOutbox(material.descriptor.spaceId, material.descriptor.generation).none {
                        it.kind == AuthRecordKind.REVOKE
                    },
                )
            }
        }
    }

    @Test
    fun `legacy index watermarks reject replay without revoke body or native logout`() = runBlocking {
        startAuthServer().use { server ->
            createPrimaryProfile(
                "legacy-watermarks",
                server.url("/").toString().trimEnd('/'),
                "rs05-password",
            ).use { peer ->
                val (material, repository) = peer.connectionInfo()
                val candidate = peer.adapter.candidates(
                    material.descriptor.spaceId,
                    material.descriptor.generation,
                ).single()
                val key = peer.adapter.canonicalScopeKey(candidate)
                val opaque = AuthSessionCryptoCodec.opaqueScopeId(
                    AuthSessionCryptoCodec.deriveSubkeys(material).namingKey,
                    key,
                )
                val legacyJson = """
                    {"authVersion":1,"scopes":{"$opaque":{
                    "headRecordIds":[],"revokedEpochs":["legacy-epoch"],"scopeRevocationWatermark":7,
                    "actorWatermarks":{"peer":7},"adapterVersion":1}}}
                """.trimIndent()
                val aead = SyncAeadEngineFactory.create()
                val index = aead.encrypt(
                    AuthSessionCryptoCodec.deriveSubkeys(material).encryptionKey,
                    legacyJson.encodeToByteArray(),
                    material.descriptor.authenticationData("mihon-sync-auth-v1-index", "1"),
                ).bytes
                val transport = peer.transport(material)
                val snapshot = transport.readSnapshot(
                    repository,
                    material.descriptor.spaceId,
                    material.descriptor.generation,
                ).getOrThrow()
                transport.commitOnBaseTree(
                    repository,
                    snapshot,
                    listOf(mihon.data.sync.transport.AUTH_GIT_INDEX_PATH to index),
                    "legacy-watermarks",
                )
                peer.login("alice")
                peer.adapter.captureUnavailable = true
                assertEquals(SyncRunStatus.SUCCESS, peer.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
                val scope = peer.store.scope(material.descriptor.spaceId, material.descriptor.generation, opaque)
                assertTrue(scope != null && "legacy-epoch" in scope.causalState.revokedEpochs)
                assertEquals(200 to "user:alice", peer.getProtected())
                assertTrue(
                    peer.store.inboxForScope(
                        material.descriptor.spaceId,
                        material.descriptor.generation,
                        opaque,
                    ).isEmpty(),
                )
                val replay = AuthSessionRecord(
                    recordId = "legacy-replay", opaqueScopeId = opaque, scopeId = key,
                    adapterId = candidate.scope.adapter.id, adapterVersion = candidate.scope.adapter.version,
                    accountIdentity = SourceSessionAccountIdentity.Unknown,
                    loginEpoch = "legacy-epoch",
                    actorId = "offline",
                    seq = 1, parentRefs = emptyList(), kind = AuthRecordKind.SESSION,
                    materials = listOf(
                        AuthMaterialItem(
                            kind = AuthMaterialKind.PERSISTENT_COOKIE,
                            name = "sid",
                            value = "tok-old",
                            domain = peer.host,
                            hostOnly = true,
                            path = "/",
                            expiresAtMillis =
                            System.currentTimeMillis() + 3600000,
                        ),
                    ),
                )
                val wire = AuthSessionCryptoCodec.encodeWireEnvelope(
                    AuthSessionCryptoCodec.encrypt(aead, material, replay),
                )
                assertEquals(AuthIngestOutcome.REJECTED_REVOKED_EPOCH, peer.store.ingestInbox(material, wire).outcome)
            }
        }
    }

    @Test
    fun `index causal proof bridges pruned ancestor before runtime applies newest material`() = runBlocking {
        startAuthServer().use { server ->
            createPrimaryProfile(
                "pruned-causal-proof",
                server.url("/").toString().trimEnd('/'),
                "rs05-password",
            ).use { peer ->
                val (material, repository) = peer.connectionInfo()
                val candidate = peer.adapter.candidates(
                    material.descriptor.spaceId,
                    material.descriptor.generation,
                ).single()
                val key = peer.adapter.canonicalScopeKey(candidate)
                val opaque = AuthSessionCryptoCodec.opaqueScopeId(
                    AuthSessionCryptoCodec.deriveSubkeys(material).namingKey,
                    key,
                )
                val aead = SyncAeadEngineFactory.create()
                val a = AuthSessionRecord(
                    recordId = "ancestor", opaqueScopeId = opaque, scopeId = key,
                    adapterId = candidate.scope.adapter.id, adapterVersion = candidate.scope.adapter.version,
                    accountIdentity = SourceSessionAccountIdentity.Unknown, loginEpoch = "epoch-shared",
                    actorId = "remote", seq = 1, parentRefs = emptyList(), kind = AuthRecordKind.SESSION,
                    materials = listOf(
                        AuthMaterialItem(
                            kind = AuthMaterialKind.PERSISTENT_COOKIE,
                            name = "sid",
                            value = "tok-old",
                            domain = peer.host,
                            hostOnly = true,
                            path = "/",
                            expiresAtMillis = System.currentTimeMillis() + 3600000,
                            sameSite = "LAX",
                        ),
                    ),
                )
                fun wire(record: AuthSessionRecord) = AuthSessionCryptoCodec.encodeWireEnvelope(
                    AuthSessionCryptoCodec.encrypt(aead, material, record),
                )
                peer.store.ingestInbox(material, wire(a))
                val b = a.copy(recordId = "bridge", seq = 2, parentRefs = listOf(a.recordId))
                val c = b.copy(
                    recordId = "newest",
                    seq = 3,
                    parentRefs = listOf(b.recordId),
                    materials = listOf(a.materials.single().copy(value = "tok-newest")),
                )
                val channel = mihon.data.sync.transport.AuthGitChannel(peer.transport(material), aead)
                for (record in listOf(a, b, c)) {
                    val result = channel.publish(
                        repository,
                        material,
                        listOf(
                            mihon.data.sync.transport.AuthGitPublishRecord(
                                record,
                                wire(record),
                                mihon.data.sync.transport.AuthRemoteScopeIndex(headRecordIds = listOf(record.recordId)),
                            ),
                        ),
                    )
                    assertEquals(AuthGitPublishStatus.PUBLISHED, result.status)
                }
                val broken = c.copy(
                    recordId = "broken-sibling",
                    actorId = "sibling",
                    seq = 1,
                    parentRefs = emptyList(),
                    loginEpoch = "epoch-sibling",
                )
                val withSibling = channel.publish(
                    repository,
                    material,
                    listOf(
                        mihon.data.sync.transport.AuthGitPublishRecord(
                            broken,
                            wire(broken),
                            mihon.data.sync.transport.AuthRemoteScopeIndex(headRecordIds = listOf(broken.recordId)),
                        ),
                    ),
                )
                peer.transport(material).commitOnBaseTree(
                    repository,
                    withSibling.confirmedSnapshot!!,
                    listOf(channel.headBlobPath(opaque, broken.recordId) to "invalid sibling".encodeToByteArray()),
                    "break-sibling",
                )
                assertEquals(SyncRunStatus.SUCCESS, peer.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
                assertEquals(
                    setOf("newest"),
                    peer.store.scope(
                        material.descriptor.spaceId,
                        material.descriptor.generation,
                        opaque,
                    )!!.causalState.heads.keys,
                )
                assertEquals(200 to "user:newest", peer.getProtected())
            }
        }
    }

    @Test
    fun `cold recovery applies the active head when a legacy ancestor is pending later`() = runBlocking {
        startAuthServer().use { server ->
            createPrimaryProfile(
                "causal-recovery",
                server.url("/").toString().trimEnd('/'),
                "rs05-password",
            ).use { peer ->
                val (material) = peer.connectionInfo()
                val space = material.descriptor.spaceId
                val generation = material.descriptor.generation
                val candidate = peer.adapter.candidates(space, generation).single()
                val scopeKey = peer.adapter.canonicalScopeKey(candidate)
                val opaque = AuthSessionCryptoCodec.opaqueScopeId(
                    AuthSessionCryptoCodec.deriveSubkeys(material).namingKey,
                    scopeKey,
                )
                val aead = SyncAeadEngineFactory.create()
                val cookie = AuthMaterialItem(
                    kind = AuthMaterialKind.PERSISTENT_COOKIE,
                    name = "sid",
                    value = "tok-old",
                    domain = peer.host,
                    hostOnly = true,
                    path = "/",
                    expiresAtMillis = System.currentTimeMillis() + 3_600_000L,
                    sameSite = "LAX",
                )
                val old = AuthSessionRecord(
                    recordId = "stale",
                    opaqueScopeId = opaque,
                    scopeId = scopeKey,
                    adapterId = candidate.scope.adapter.id,
                    adapterVersion = candidate.scope.adapter.version,
                    accountIdentity = SourceSessionAccountIdentity.Unknown,
                    loginEpoch = "recovery-epoch",
                    actorId = "remote",
                    seq = 1L,
                    parentRefs = emptyList(),
                    kind = AuthRecordKind.SESSION,
                    materials = listOf(cookie),
                )
                val current = old.copy(
                    recordId = "current",
                    seq = 2L,
                    parentRefs = listOf(old.recordId),
                    materials = listOf(cookie.copy(value = "tok-current")),
                )
                for (record in listOf(old, current)) {
                    val wire = AuthSessionCryptoCodec.encodeWireEnvelope(
                        AuthSessionCryptoCodec.encrypt(aead, material, record),
                    )
                    peer.store.ingestInbox(material, wire)
                }
                // Older stores left pending ancestor rows behind when the active head changed.
                peer.storage.driver.execute(
                    null,
                    "UPDATE sync_auth_inbox SET status = 'PENDING_APPLY', " +
                        "received_at = received_at + 1000000000 WHERE record_id = 'stale'",
                    0,
                )
                assertEquals(401, peer.getProtected().first)
                peer.adapter.captureUnavailable = true
                assertEquals(
                    PlatformSessionApplyOutcome.NeedsAdapter,
                    peer.port.retryPendingApplies(material, candidate),
                )
                assertEquals(401, peer.getProtected().first)
                peer.adapter.captureUnavailable = false
                assertTrue(peer.port.retryPendingApplies(material, candidate) is PlatformSessionApplyOutcome.Applied)
                assertEquals(200 to "user:current", peer.getProtected())
            }
        }
    }

    @Test
    fun `remote choice preserves local login when the adapter cannot apply a complete material group`() = runBlocking {
        startAuthServer().use { server ->
            val baseUrl = server.url("/").toString().trimEnd('/')
            for (remoteContainsToken in listOf(true, false)) {
                createPrimaryProfile("legacy-adapter-$remoteContainsToken", baseUrl, "rs05-password").use { peer ->
                    assertEquals(200, peer.login("bob"))
                    val (material, repository, actor) = peer.connectionInfo()
                    val space = material.descriptor.spaceId
                    val generation = material.descriptor.generation
                    val candidate = peer.adapter.candidates(space, generation).single()
                    val record = peer.ingestSessionForGroupApply(material, candidate, remoteContainsToken)
                    val port = if (remoteContainsToken) {
                        peer.port
                    } else {
                        val rawOnly = fixtureAccessToken(peer.host, candidate.scope.origins.single(), 1L)
                        val adapter = object : SourceSessionPlatformAdapter by peer.adapter {
                            override suspend fun capture(candidate: SourceSessionExchangeCandidate) =
                                requireNotNull(peer.adapter.capture(candidate)).copy(
                                    rawPreimageExtraMaterials = listOf(rawOnly),
                                )
                        }
                        AuthSourceSessionExchangePort(peer.store, adapter)
                    }
                    val outcome = port.resolveConflict(
                        material,
                        repository,
                        peer.transport(material),
                        actor,
                        candidate,
                        AuthConflictChoice.UseRemote(record.recordId),
                    )
                    assertEquals(200 to "user:bob", peer.getProtected())
                    assertEquals(PlatformSessionApplyOutcome.NeedsAdapter, outcome)
                    val inbox = peer.store.inboxForScope(space, generation, record.opaqueScopeId).single()
                    assertEquals(AuthInboxStatus.NEEDS_ADAPTER, inbox.status)
                }
            }
        }
    }

    @Test
    fun `remote choice detects a local token refresh without a cookie generation change`() = runBlocking {
        startAuthServer().use { server ->
            val baseUrl = server.url("/").toString().trimEnd('/')
            createPrimaryProfile("mixed-session-refresh", baseUrl, "rs05-password").use { peer ->
                assertEquals(200, peer.login("bob"))
                val (material, repository, actor) = peer.connectionInfo()
                val space = material.descriptor.spaceId
                val generation = material.descriptor.generation
                val candidate = peer.adapter.candidates(space, generation).single()
                val record = peer.ingestSessionForGroupApply(material, candidate)
                val oldToken = record.materials.single { it.kind == AuthMaterialKind.ACCESS_TOKEN }.copy(
                    value = "synthetic-expired-bob",
                    expiresAtMillis = 1L,
                )
                val freshToken = oldToken.copy(
                    value = "synthetic-refreshed-bob",
                    expiresAtMillis = System.currentTimeMillis() + 3_600_000L,
                )
                val nativeMaterials = mutableListOf(oldToken)
                val original = requireNotNull(peer.adapter.capture(candidate))
                val adapter = object : SourceSessionPlatformAdapter by peer.adapter {
                    override suspend fun capture(candidate: SourceSessionExchangeCandidate): PlatformSessionCapture =
                        requireNotNull(
                            peer.adapter.capture(candidate),
                        ).copy(rawPreimageExtraMaterials = nativeMaterials)

                    override suspend fun isLocalGenerationCurrent(
                        candidate: SourceSessionExchangeCandidate,
                        expectedGen: Long,
                    ): Boolean {
                        nativeMaterials[0] = freshToken
                        return peer.adapter.isLocalGenerationCurrent(candidate, expectedGen)
                    }

                    override suspend fun applyGroup(
                        candidate: SourceSessionExchangeCandidate,
                        cookies: List<SessionCookie>,
                        extraMaterials: List<AuthMaterialItem>,
                        expectedPreimage: PlatformSessionApplyPreimage,
                        clearScope: Boolean,
                        permit: PlatformSessionApplyPermit?,
                    ): PlatformSessionApplyOutcome {
                        assertEquals(original.rawPreimageCookies, expectedPreimage.cookies)
                        assertEquals(listOf(oldToken), expectedPreimage.extraMaterials)
                        assertEquals(original.localOperationGeneration, expectedPreimage.localOperationGeneration)
                        val admission = requireNotNull(permit)
                        assertEquals(expectedPreimage.localOperationGeneration, admission.expectedLocalGeneration)
                        return requireNotNull(
                            admission.commitIfCurrent {
                                check(nativeMaterials != expectedPreimage.extraMaterials) { "Expected a stale token" }
                                PlatformSessionApplyOutcome.LocalNewerOrConflict
                            },
                        )
                    }
                }
                val port = AuthSourceSessionExchangePort(peer.store, adapter)
                val lease = SourceSessionExchangeLease(
                    SourceSessionPolicyStamp("site-storage-conflict"),
                    nativeCommit = { _, action ->
                        action()
                        true
                    },
                ) { _, _ -> true }
                val outcome = port.resolveConflict(
                    material,
                    repository,
                    peer.transport(material),
                    actor,
                    candidate,
                    AuthConflictChoice.UseRemote(record.recordId),
                    lease,
                )
                assertEquals(PlatformSessionApplyOutcome.LocalNewerOrConflict, outcome)
                assertEquals(listOf(freshToken), nativeMaterials)
                assertEquals(200 to "user:bob", peer.getProtected())
                val inbox = peer.store.inboxForScope(space, generation, record.opaqueScopeId).single()
                assertEquals(AuthInboxStatus.CONFLICT, inbox.status)
                val scope = requireNotNull(peer.store.scope(space, generation, record.opaqueScopeId))
                assertTrue(scope.appliedReceipt == null)
            }
        }
    }

    @Test
    fun `current declared source with unavailable capture shows adapter feedback while books sync`() = runBlocking {
        val server = startAuthServer()
        try {
            val peer =
                createPrimaryProfile("capture-unavailable", server.url("/").toString().trimEnd('/'), "rs05-password")
            peer.use {
                peer.login("alice")
                peer.storage.favorite("/capture-unavailable-book")
                peer.adapter.captureUnavailable = true
                val result = peer.runtime.coordinator.synchronize(SyncTrigger.MANUAL)
                assertEquals(SyncRunStatus.SUCCESS, result.status)
                assertEquals(1, result.uploaded)
                assertEquals(
                    AuthScopeDeliveryState.NEEDS_ADAPTER,
                    peer.port.scopeStates.value[SOURCE_ID]?.deliveryState,
                )
                assertEquals(200 to "user:alice", peer.getProtected())
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `untrusted direct restore and revoke perform zero auth IO and preserve local login`() = runBlocking {
        val server = startAuthServer()
        try {
            val peer =
                createPrimaryProfile("untrusted-direct", server.url("/").toString().trimEnd('/'), "rs05-password")
            peer.use {
                peer.login("alice")
                val (material, repository, actor) = peer.connectionInfo()
                val candidate = peer.adapter.candidates(
                    material.descriptor.spaceId,
                    material.descriptor.generation,
                ).single()
                    .copy(trustedSources = emptySet())
                val writesBefore = peer.ownerFixture!!.repositoryWrites
                val result = peer.port.revokeScopeAcrossDevices(
                    material,
                    repository,
                    peer.transport(material),
                    actor,
                    candidate,
                )
                assertEquals(AuthGitPublishStatus.FAILED, result.status)
                assertEquals(writesBefore, peer.ownerFixture.repositoryWrites)
                assertEquals(200 to "user:alice", peer.getProtected())
                assertEquals(
                    PlatformSessionApplyOutcome.NeedsAdapter,
                    peer.port.retryPendingApplies(material, candidate),
                )
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `bidirectional 401 to 200 across two isolated profiles preserves bookshelf and suppresses duplicates`() =
        runBlocking<Unit> {
            val authServer = startAuthServer()
            try {
                val baseUrl = authServer.url("/").toString().trimEnd('/')
                val peerA = createPrimaryProfile("peerA", baseUrl, password = "rs05-password")
                val peerB = createSecondaryProfile("peerB", peerA, baseUrl, password = "rs05-password")
                try {
                    assertEquals(401, peerA.getProtected().first)
                    assertEquals(401, peerB.getProtected().first)

                    // Direction 1: Profile A logs in -> 200 user:alice -> sync -> Profile B goes 401 -> 200 user:alice.
                    assertEquals(200, peerA.login("alice"))
                    assertEquals(200 to "user:alice", peerA.getProtected())
                    assertEquals(401, peerB.getProtected().first)

                    peerA.storage.favorite("/rs05a-book-from-a")
                    val pubA = peerA.runtime.coordinator.synchronize(SyncTrigger.MANUAL)
                    assertEquals(SyncRunStatus.SUCCESS, pubA.status)
                    assertEquals(1, pubA.uploaded)

                    val recvB = peerB.runtime.coordinator.synchronize(SyncTrigger.MANUAL)
                    assertEquals(SyncRunStatus.SUCCESS, recvB.status)
                    assertEquals(200 to "user:alice", peerB.getProtected())
                    assertEquals(
                        AuthScopeDeliveryState.APPLIED,
                        peerB.port.scopeStates.value[SOURCE_ID]?.deliveryState,
                    )

                    // Repeated sync on B must not rewrite cookies or reverse-upload a duplicate auth commit.
                    val revAfterApply = peerB.cookieJar
                        .snapshot(CookieScope(id = "host:${peerB.host}", allowedHosts = setOf(peerB.host)))
                        .revision
                    val writesBeforeRepeat = peerA.ownerFixture!!.repositoryWrites
                    val repeatB = peerB.runtime.coordinator.synchronize(SyncTrigger.MANUAL)
                    assertEquals(SyncRunStatus.SUCCESS, repeatB.status)
                    assertEquals(
                        revAfterApply,
                        peerB.cookieJar
                            .snapshot(CookieScope(id = "host:${peerB.host}", allowedHosts = setOf(peerB.host)))
                            .revision,
                    )
                    assertEquals(writesBeforeRepeat, peerA.ownerFixture.repositoryWrites)

                    // Direction 2: Profile B logs in as bob on a second source -> sync -> Profile A goes 401 -> 200.
                    val authServer2 = startAuthServer(cookieName = "sid2", bindIp = "127.0.0.2")
                    try {
                        val url2 = "http://127.0.0.2:${authServer2.port}"
                        peerA.adapter.addSource(SOURCE_ID_2, url2)
                        peerB.adapter.addSource(SOURCE_ID_2, url2)
                        assertEquals(401, peerA.getProtected(url2).first)
                        assertEquals(200, peerB.login("bob", url2))
                        assertEquals(200 to "user:bob", peerB.getProtected(url2))

                        assertEquals(
                            SyncRunStatus.SUCCESS,
                            peerB.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status,
                        )
                        assertEquals(
                            SyncRunStatus.SUCCESS,
                            peerA.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status,
                        )
                        assertEquals(200 to "user:bob", peerA.getProtected(url2))
                    } finally {
                        authServer2.close()
                    }

                    // Switch-off stops late publish while bookshelf continues syncing.
                    peerA.runtime.preferences.sourceSessions.setGlobal(false)
                    val authServer3 = startAuthServer(cookieName = "sid3", bindIp = "127.0.0.3")
                    try {
                        val url3 = "http://127.0.0.3:${authServer3.port}"
                        peerA.adapter.addSource(SOURCE_ID_3, url3)
                        peerB.adapter.addSource(SOURCE_ID_3, url3)
                        assertEquals(200, peerA.login("carol", url3))
                        peerA.storage.favorite("/rs05a-book-after-opt-out")
                        val optOutSync = peerA.runtime.coordinator.synchronize(SyncTrigger.MANUAL)
                        assertEquals(SyncRunStatus.SUCCESS, optOutSync.status)
                        assertEquals(1, optOutSync.uploaded)

                        assertEquals(
                            SyncRunStatus.SUCCESS,
                            peerB.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status,
                        )
                        assertEquals(401, peerB.getProtected(url3).first)
                    } finally {
                        authServer3.close()
                    }
                } finally {
                    peerB.close()
                    peerA.close()
                }
            } finally {
                authServer.close()
            }
        }

    @Test
    fun `a changed account from a previously synced peer requires confirmation`() = runBlocking<Unit> {
        suspend fun synchronize(peer: PeerHarness) {
            assertEquals(SyncRunStatus.SUCCESS, peer.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
        }
        startAuthServer().use { server ->
            val baseUrl = server.url("/").toString().trimEnd('/')
            createPrimaryProfile("origin", baseUrl, password = "rs05-password").use { origin ->
                createSecondaryProfile("receiver", origin, baseUrl, password = "rs05-password").use { receiver ->
                    assertEquals(200, origin.login("alice"))
                    synchronize(origin)
                    synchronize(receiver)
                    assertEquals(200 to "user:alice", receiver.getProtected())

                    assertEquals(200, receiver.login("bob"))
                    assertEquals(200 to "user:bob", receiver.getProtected())
                    synchronize(receiver)
                    val (material, repository) = origin.connectionInfo()
                    val remote = requireNotNull(origin.ownerFixture).git.files(repository.branch).entries
                        .filter { it.key.startsWith(".mihon-sync/auth-v1/scopes/") }
                        .map {
                            AuthSessionCryptoCodec.decrypt(
                                SyncAeadEngineFactory.create(),
                                material,
                                AuthSessionCryptoCodec.decodeWireEnvelope(it.value),
                            )
                        }
                        .single { it.materials.singleOrNull()?.value == "tok-bob" }
                    synchronize(origin)

                    assertEquals(200 to "user:alice", origin.getProtected())
                    val conflict = requireNotNull(origin.port.scopeStates.value[SOURCE_ID])
                    val inbox = origin.store.inboxForScope(
                        material.descriptor.spaceId,
                        material.descriptor.generation,
                        remote.opaqueScopeId,
                    )
                    val bob = inbox.singleOrNull { it.recordId == remote.recordId }
                    assertEquals(AuthScopeDeliveryState.CONFLICT, conflict.deliveryState, "Bob inbox=${bob?.status}")
                    assertEquals(AuthInboxStatus.CONFLICT, bob?.status)
                    assertEquals(1, conflict.conflictOptions.size)
                }
            }
        }
    }

    @Test
    fun `concurrent different accounts enter conflict and explicit user choice updates real HTTP identity`() =
        runBlocking<Unit> {
            val authServer = startAuthServer()
            try {
                val baseUrl = authServer.url("/").toString().trimEnd('/')
                val peerA = createPrimaryProfile("conflictA", baseUrl, password = "rs05b-password")
                val peerB = createSecondaryProfile("conflictB", peerA, baseUrl, password = "rs05b-password")
                try {
                    assertEquals(200, peerA.login("alice"))
                    assertEquals(200, peerB.login("bob"))
                    assertEquals(200 to "user:alice", peerA.getProtected())
                    assertEquals(200 to "user:bob", peerB.getProtected())

                    assertEquals(
                        SyncRunStatus.SUCCESS,
                        peerA.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status,
                    )
                    assertEquals(
                        SyncRunStatus.SUCCESS,
                        peerB.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status,
                    )

                    val conflictState = peerB.port.scopeStates.value[SOURCE_ID]
                    assertNotNull(conflictState)
                    assertEquals(AuthScopeDeliveryState.CONFLICT, conflictState!!.deliveryState)
                    assertTrue(conflictState.conflictOptions.isNotEmpty())
                    assertEquals(200 to "user:bob", peerB.getProtected())

                    val (materialB, repoB, actorB) = peerB.connectionInfo()
                    val candidateB = peerB.adapter
                        .candidates(materialB.descriptor.spaceId, materialB.descriptor.generation)
                        .single()
                    val remoteHeadId = conflictState.conflictOptions.single().recordId
                    val useRemoteOutcome = peerB.port.resolveConflict(
                        material = materialB,
                        repository = repoB,
                        transport = peerB.transport(materialB),
                        actorId = actorB,
                        candidate = candidateB,
                        choice = AuthConflictChoice.UseRemote(remoteHeadId),
                    )
                    assertTrue(useRemoteOutcome is PlatformSessionApplyOutcome.Applied)
                    assertEquals(200 to "user:alice", peerB.getProtected())
                    assertEquals(
                        AuthScopeDeliveryState.APPLIED,
                        peerB.port.scopeStates.value[SOURCE_ID]?.deliveryState,
                    )
                } finally {
                    peerB.close()
                    peerA.close()
                }
            } finally {
                authServer.close()
            }
        }

    @Test
    fun `explicit revoke clears peer rejects offline replay after compaction and conflicts with concurrent login`() =
        runBlocking<Unit> {
            val authServer = startAuthServer()
            try {
                val baseUrl = authServer.url("/").toString().trimEnd('/')
                val peerA = createPrimaryProfile("revokeA", baseUrl, password = "rs05b-revoke")
                val peerB = createSecondaryProfile("revokeB", peerA, baseUrl, password = "rs05b-revoke")
                try {
                    assertEquals(200, peerA.login("alice"))
                    assertEquals(
                        SyncRunStatus.SUCCESS,
                        peerA.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status,
                    )
                    assertEquals(
                        SyncRunStatus.SUCCESS,
                        peerB.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status,
                    )
                    assertEquals(200 to "user:alice", peerB.getProtected())

                    val (materialB, repoB, actorB) = peerB.connectionInfo()
                    val spaceId = materialB.descriptor.spaceId
                    val generation = materialB.descriptor.generation
                    val candidateB = peerB.adapter.candidates(spaceId, generation).single()
                    val subkeys = AuthSessionCryptoCodec.deriveSubkeys(materialB)
                    val opaqueScopeId = AuthSessionCryptoCodec.opaqueScopeId(
                        subkeys.namingKey,
                        peerB.adapter.canonicalScopeKey(candidateB),
                    )
                    val oldWireEnvelope = peerB.store.inboxForScope(spaceId, generation, opaqueScopeId)
                        .single()
                        .wireEnvelope

                    // Pure server 401/expiry never emits a cross-device REVOKE record.
                    val revCountBefore401 = peerA.store.scopesForSpace(spaceId, generation)
                        .sumOf { it.causalState.revokedEpochs.size }
                    assertEquals(401, peerA.hitUnauthorizedEndpoint())
                    assertEquals(
                        SyncRunStatus.SUCCESS,
                        peerA.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status,
                    )
                    assertEquals(
                        revCountBefore401,
                        peerA.store.scopesForSpace(spaceId, generation).sumOf { it.causalState.revokedEpochs.size },
                    )

                    // Peer A explicitly signs out across devices.
                    val (materialA, repoA, actorA) = peerA.connectionInfo()
                    val pubRevoke = peerA.port.revokeScopeAcrossDevices(
                        material = materialA,
                        repository = repoA,
                        transport = peerA.transport(materialA),
                        actorId = actorA,
                        candidate = peerA.adapter.candidates(spaceId, generation).single(),
                    )
                    assertEquals(AuthGitPublishStatus.PUBLISHED, pubRevoke.status)
                    assertEquals(401, peerA.getProtected().first)

                    // Peer B syncs -> receives REVOKE -> clears cookies -> real HTTP drops 200 -> 401.
                    assertEquals(
                        SyncRunStatus.SUCCESS,
                        peerB.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status,
                    )
                    assertEquals(401, peerB.getProtected().first)
                    assertEquals(
                        AuthScopeDeliveryState.REVOKED,
                        peerB.port.scopeStates.value[SOURCE_ID]?.deliveryState,
                    )

                    // After compaction, replaying the offline old head wire envelope is rejected.
                    peerB.store.compactScope(spaceId, generation, opaqueScopeId)
                    val replay = peerB.store.ingestInbox(materialB, oldWireEnvelope)
                    assertEquals(AuthIngestOutcome.REJECTED_REVOKED_EPOCH, replay.outcome)
                    assertEquals(401, peerB.getProtected().first)

                    // Concurrent new login vs REVOKE: establish bob, B logs into dave locally while A revokes bob.
                    assertEquals(200, peerA.login("bob"))
                    assertEquals(
                        SyncRunStatus.SUCCESS,
                        peerA.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status,
                    )
                    assertEquals(
                        SyncRunStatus.SUCCESS,
                        peerB.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status,
                    )
                    assertEquals(200 to "user:bob", peerB.getProtected())

                    assertEquals(200, peerB.login("dave"))
                    assertEquals(200 to "user:dave", peerB.getProtected())

                    val pubRevoke2 = peerA.port.revokeScopeAcrossDevices(
                        material = materialA,
                        repository = repoA,
                        transport = peerA.transport(materialA),
                        actorId = actorA,
                        candidate = peerA.adapter.candidates(spaceId, generation).single(),
                    )
                    assertEquals(AuthGitPublishStatus.PUBLISHED, pubRevoke2.status)

                    assertEquals(
                        SyncRunStatus.SUCCESS,
                        peerB.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status,
                    )
                    assertEquals(
                        AuthScopeDeliveryState.CONFLICT,
                        peerB.port.scopeStates.value[SOURCE_ID]?.deliveryState,
                    )
                    assertEquals(200 to "user:dave", peerB.getProtected())

                    val keepOutcome = peerB.port.resolveConflict(
                        material = materialB,
                        repository = repoB,
                        transport = peerB.transport(materialB),
                        actorId = actorB,
                        candidate = peerB.adapter.candidates(spaceId, generation).single(),
                        choice = AuthConflictChoice.KeepLocal,
                    )
                    assertTrue(keepOutcome is PlatformSessionApplyOutcome.Applied)
                    assertEquals(200 to "user:dave", peerB.getProtected())
                    assertNotEquals(
                        AuthScopeDeliveryState.CONFLICT,
                        peerB.port.scopeStates.value[SOURCE_ID]?.deliveryState,
                    )
                } finally {
                    peerB.close()
                    peerA.close()
                }
            } finally {
                authServer.close()
            }
        }

    private fun startAuthServer(cookieName: String = "sid", bindIp: String? = null): MockWebServer {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.target
                return when {
                    path.startsWith("/login?user=") -> {
                        val user = path.substringAfter("/login?user=")
                        MockResponse.Builder()
                            .code(200)
                            .addHeader(
                                "Set-Cookie",
                                "$cookieName=tok-$user; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600",
                            )
                            .body("logged-in:$user")
                            .build()
                    }
                    path == "/protected" -> {
                        val cookie = request.headers["Cookie"].orEmpty()
                        val match = Regex("""(?:^|;\s*)$cookieName=tok-([a-zA-Z0-9_-]+)""").find(cookie)
                        if (match != null) {
                            MockResponse(code = 200, body = "user:${match.groupValues[1]}")
                        } else {
                            MockResponse(code = 401, body = "unauthorized")
                        }
                    }
                    path == "/always-401" -> MockResponse(code = 401, body = "expired")
                    else -> MockResponse(code = 404)
                }
            }
        }
        if (bindIp != null) {
            server.start(java.net.InetAddress.getByName(bindIp), 0)
        } else {
            server.start()
        }
        return server
    }

    private fun fixtureAccessToken(host: String, origin: String, expiry: Long) = AuthMaterialItem(
        kind = AuthMaterialKind.ACCESS_TOKEN,
        name = "accessToken",
        value = "synthetic-access-token",
        domain = host,
        hostOnly = true,
        path = "/",
        expiresAtMillis = expiry,
        origin = origin,
    )

    private suspend fun PeerHarness.ingestSessionForGroupApply(
        material: SyncSpaceMaterial,
        candidate: SourceSessionExchangeCandidate,
        includeToken: Boolean = true,
    ): AuthSessionRecord {
        val scopeKey = adapter.canonicalScopeKey(candidate)
        val opaque = AuthSessionCryptoCodec.opaqueScopeId(
            AuthSessionCryptoCodec.deriveSubkeys(material).namingKey,
            scopeKey,
        )
        val expiry = System.currentTimeMillis() + 3_600_000L
        val record = AuthSessionRecord(
            recordId = "mixed-session",
            opaqueScopeId = opaque,
            scopeId = scopeKey,
            adapterId = candidate.scope.adapter.id,
            adapterVersion = candidate.scope.adapter.version,
            accountIdentity = SourceSessionAccountIdentity.Known("alice"),
            loginEpoch = "remote-login",
            actorId = "remote",
            seq = 1L,
            parentRefs = emptyList(),
            kind = AuthRecordKind.SESSION,
            materials = buildList {
                add(
                    AuthMaterialItem(
                        kind = AuthMaterialKind.PERSISTENT_COOKIE,
                        name = "sid",
                        value = "tok-alice",
                        domain = host,
                        hostOnly = true,
                        path = "/",
                        expiresAtMillis = expiry,
                        sameSite = "LAX",
                    ),
                )
                if (includeToken) add(fixtureAccessToken(host, candidate.scope.origins.single(), expiry))
            },
        )
        val wire = AuthSessionCryptoCodec.encodeWireEnvelope(
            AuthSessionCryptoCodec.encrypt(SyncAeadEngineFactory.create(), material, record),
        )
        store.ingestInbox(material, wire)
        return record
    }

    private suspend fun createPrimaryProfile(
        name: String,
        initialBaseUrl: String,
        password: String,
    ): PeerHarness {
        val dir = File(tempDir, name).apply { mkdirs() }
        val storage = newStorage()
        val cookieJar = DesktopCookieJar(File(dir, "cookies.json"))
        val httpClient = managedHttpClient(cookieJar)
        val adapter = TestDesktopCookieAdapter(cookieJar, mutableMapOf(SOURCE_ID to initialBaseUrl))
        val store = AuthSessionStore(storage.handler)
        val port = AuthSourceSessionExchangePort(store = store, platformAdapter = adapter)

        val setup = SyncOnboardingFixture(storage = storage, sourceSessionExchange = port)
        setup.existing(password)
        setup.authorize()
        setup.begin()
        setup.panel.act(SyncPanelAction.SubmitPassword(password))
        withTimeout(10_000) { setup.panel.state.first { it.setupStep == SyncSetupStep.COMPLETE } }

        return PeerHarness(
            storage = storage,
            ownerFixture = setup,
            runtime = setup.runtime,
            cookieJar = cookieJar,
            httpClient = httpClient,
            adapter = adapter,
            store = store,
            port = port,
            baseUrl = initialBaseUrl,
            host = initialBaseUrl.toHttpUrl().host,
            gitBaseUrl = setup.git.baseUrl,
        )
    }

    private suspend fun createSecondaryProfile(
        name: String,
        primary: PeerHarness,
        initialBaseUrl: String,
        password: String,
    ): PeerHarness {
        val dir = File(tempDir, name).apply { mkdirs() }
        val storage = newStorage()
        val cookieJar = DesktopCookieJar(File(dir, "cookies.json"))
        val httpClient = managedHttpClient(cookieJar)
        val adapter = TestDesktopCookieAdapter(cookieJar, mutableMapOf(SOURCE_ID to initialBaseUrl))
        val store = AuthSessionStore(storage.handler)
        val port = AuthSourceSessionExchangePort(store = store, platformAdapter = adapter)
        val secure = MemorySyncSecureStore()
        val prefs = inMemoryCommittedPrefs()
        val owner = requireNotNull(primary.ownerFixture)
        val runtime = SyncRuntime(
            storage.handler,
            storage.bootstrap,
            storage.creators,
            storage.creators,
            { true },
            secure,
            prefs,
            OkHttpClient(),
            owner.endpoints,
            clock = { owner.now },
            repositoryScope = owner.repositoryScope,
            sourceSessionExchange = port,
        )
        runtime.credentials.replace(
            runtime.credentials.read()?.revision,
            GitHubAccessToken("synthetic-token", null, "bearer", emptySet(), null, null),
        )
        val panel = runtime.panel as SyncPanelController
        panel.act(SyncPanelAction.Open)
        panel.act(SyncPanelAction.BeginSetup)
        withTimeout(5_000) { panel.state.first { !it.setupBusy && it.setupStep != SyncSetupStep.SIGN_IN } }
        panel.act(SyncPanelAction.SubmitPassword(password))
        withTimeout(10_000) { panel.state.first { it.setupStep == SyncSetupStep.COMPLETE } }

        return PeerHarness(
            storage = storage,
            ownerFixture = null,
            runtime = runtime,
            cookieJar = cookieJar,
            httpClient = httpClient,
            adapter = adapter,
            store = store,
            port = port,
            baseUrl = initialBaseUrl,
            host = initialBaseUrl.toHttpUrl().host,
            gitBaseUrl = owner.git.baseUrl,
        )
    }

    private fun newStorage(): SyncRuntimeStorageContract.Storage {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver)
        val database = Database(
            driver,
            History.Adapter(DateColumnAdapter),
            Mangas.Adapter(StringListColumnAdapter, UpdateStrategyColumnAdapter),
        )
        return SyncRuntimeStorageContract.Storage(driver, JvmDatabaseHandler(database, driver))
    }

    private fun managedHttpClient(cookieJar: DesktopCookieJar): OkHttpClient {
        val observation = DesktopCookieHttpObservation(cookieJar)
        return OkHttpClient.Builder()
            .cookieJar(observation.cookieJar)
            .addInterceptor(observation.bindingInterceptor)
            .addNetworkInterceptor(observation.networkInterceptor)
            .build()
    }

    private fun inMemoryCommittedPrefs(): PreferenceStore {
        val defaults = InMemoryPreferenceStore()
        val strings = ConcurrentHashMap<String, Preference<String>>()
        val booleans = ConcurrentHashMap<String, Preference<Boolean>>()
        val longs = ConcurrentHashMap<String, Preference<Long>>()
        val ints = ConcurrentHashMap<String, Preference<Int>>()
        return object : CommittedPreferenceStore, PreferenceStore by defaults {
            override fun getBoolean(key: String, defaultValue: Boolean) =
                booleans.computeIfAbsent(key) { defaults.getBoolean(key, defaultValue) }
            override fun getLong(key: String, defaultValue: Long) =
                longs.computeIfAbsent(key) { defaults.getLong(key, defaultValue) }
            override fun getInt(key: String, defaultValue: Int) =
                ints.computeIfAbsent(key) { defaults.getInt(key, defaultValue) }
            override fun getString(key: String, defaultValue: String) =
                strings.computeIfAbsent(key) { defaults.getString(key, defaultValue) }
            override fun readStringUnrepaired(key: String): String? =
                getString(key, "").takeIf { it.isSet() }?.get()
            override fun readBooleanUnrepaired(key: String): Boolean? =
                getBoolean(key, false).takeIf { it.isSet() }?.get()
            override fun putCommittedString(key: String, value: String) = getString(key, "").set(value)
        }
    }

    private class PeerHarness(
        val storage: SyncRuntimeStorageContract.Storage,
        val ownerFixture: SyncOnboardingFixture?,
        val runtime: SyncRuntime,
        val cookieJar: DesktopCookieJar,
        val httpClient: OkHttpClient,
        val adapter: TestDesktopCookieAdapter,
        val store: AuthSessionStore,
        val port: AuthSourceSessionExchangePort,
        val baseUrl: String,
        val host: String,
        val gitBaseUrl: String,
    ) : AutoCloseable {
        fun login(user: String, targetBaseUrl: String = baseUrl): Int {
            val req = Request.Builder().url("$targetBaseUrl/login?user=$user").build()
            return httpClient.newCall(req).execute().use { it.code }
        }

        fun getProtected(targetBaseUrl: String = baseUrl): Pair<Int, String> {
            val req = Request.Builder().url("$targetBaseUrl/protected").build()
            return httpClient.newCall(req).execute().use { it.code to it.body.string() }
        }

        fun hitUnauthorizedEndpoint(targetBaseUrl: String = baseUrl): Int {
            val req = Request.Builder().url("$targetBaseUrl/always-401").build()
            return httpClient.newCall(req).execute().use { it.code }
        }

        suspend fun connectionInfo(): Triple<SyncSpaceMaterial, SyncRepository, String> {
            val conn = requireNotNull(runtime.connection())
            val stored = requireNotNull(runtime.onboarding.storage.connection(conn.spaceId, conn.generation))
            return Triple(stored.material.material(), conn.repository, stored.actorId)
        }

        fun transport(material: SyncSpaceMaterial): GitHubSyncTransport = GitHubSyncTransport(
            productionClient = OkHttpClient(),
            tokenProvider = { "synthetic-token" },
            apiBaseUrl = gitBaseUrl,
            spaceMaterial = material,
        )

        override fun close() {
            ownerFixture?.close()
            if (ownerFixture == null) runBlocking { runtime.stopPanel() }
            storage.close()
        }
    }

    private class TestDesktopCookieAdapter(
        private val cookieJar: DesktopCookieJar,
        private val sources: MutableMap<Long, String>,
    ) : SourceSessionPlatformAdapter {
        override val supportsHotApply: Boolean = true
        var captureUnavailable = false
        var explicitDelete = false
        var canPublish = true
        var onAccountDiscovery: (() -> Unit)? = null
        private var observedAccount: SourceSessionAccountIdentity = SourceSessionAccountIdentity.Unknown

        override fun isCandidateCurrent(candidate: SourceSessionExchangeCandidate): Boolean =
            candidates("", 0).any {
                it.scope.source == candidate.scope.source &&
                    it.scope.adapter == candidate.scope.adapter
            }

        fun addSource(id: Long, baseUrl: String) {
            sources[id] = baseUrl
        }

        override fun candidates(spaceId: String, generation: Long): List<SourceSessionExchangeCandidate> =
            sources.entries.map { (id, baseUrl) ->
                val url: HttpUrl = baseUrl.toHttpUrl()
                val host = SourceSessionMerge.canonicalCookieDomain(url.host)!!
                val origin = SourceSessionScope.canonicalOrigin("${url.scheme}://${url.host}:${url.port}")!!
                val identity = SourceSessionSourceIdentity(id, "builtin.source", BUILTIN_SIGNER)
                val snapshot = cookieJar.snapshot(CookieScope(id = "host:$host", allowedHosts = setOf(host)))
                val metadata = if (snapshot.cookies.isEmpty()) {
                    listOf(
                        SourceSessionMaterialMetadata(
                            id = "declared-persistent-cookie:$host",
                            kind = SourceSessionMaterialKind.PERSISTENT_COOKIE,
                            origin = origin,
                            key = "*",
                            attributesComplete = true,
                            firstParty = true,
                            sameSiteKnown = true,
                            partitionKnown = true,
                            partitioned = false,
                            declared = true,
                        ),
                    )
                } else {
                    snapshot.cookies.mapIndexed { idx, cookie ->
                        SourceSessionMaterialMetadata(
                            id = "cookie:${cookie.canonicalDomain}:${cookie.path}:${cookie.name}:$idx",
                            kind = SourceSessionMaterialKind.PERSISTENT_COOKIE,
                            origin = origin,
                            key = cookie.name,
                            attributesComplete = cookie.hostOnly &&
                                cookie.expiresAt != null &&
                                cookie.sameSite != SessionCookieSameSite.UNKNOWN &&
                                cookie.partitionKnowledge == CookiePartitionKnowledge.UNPARTITIONED,
                            firstParty = true,
                            sameSiteKnown = cookie.sameSite != SessionCookieSameSite.UNKNOWN,
                            partitionKnown = cookie.partitionKnowledge != CookiePartitionKnowledge.UNKNOWN,
                            partitioned = cookie.partitionKey != null,
                            declared = true,
                        )
                    }
                }
                SourceSessionExchangeCandidate(
                    scope = SourceSessionScope(
                        source = identity,
                        adapter = SourceSessionAdapterIdentity("cookie.host.v1", 1),
                        origins = setOf(origin),
                        sharingSources = setOf(identity),
                        sharingComplete = true,
                        account = observedAccount,
                        localEpoch = snapshot.epoch,
                    ),
                    trustedSources = setOf(identity),
                    adapterSupported = true,
                    catalogRevision = "${snapshot.epoch}:${snapshot.revision}:1",
                    materials = metadata,
                    declaration = SourceSessionPortabilityDeclaration(allowSeparatedGroup = false),
                )
            }

        override suspend fun capture(candidate: SourceSessionExchangeCandidate): PlatformSessionCapture? {
            if (captureUnavailable) return null
            val host = candidate.scope.origins.single().toHttpUrl().host
            val snapshot = cookieJar.snapshot(CookieScope(id = "host:$host", allowedHosts = setOf(host)))
            val portable = snapshot.cookies.filter {
                it.hostOnly && it.expiresAt != null && it.partitionKnowledge == CookiePartitionKnowledge.UNPARTITIONED
            }
            val discover = onAccountDiscovery
            if (discover != null && portable.isNotEmpty()) {
                onAccountDiscovery = null
                observedAccount = SourceSessionAccountIdentity.Known("local-test-account")
                discover()
            }
            return PlatformSessionCapture(
                canonicalScopeKey = canonicalScopeKey(candidate),
                host = host,
                account = observedAccount,
                localOperationGeneration = snapshot.revision,
                explicitDelete = explicitDelete,
                cookies = portable,
                rawPreimageCookies = snapshot.cookies,
                canPublish = canPublish,
            )
        }

        override suspend fun isLocalGenerationCurrent(
            candidate: SourceSessionExchangeCandidate,
            expectedGen: Long,
        ): Boolean {
            val host = candidate.scope.origins.single().toHttpUrl().host
            return cookieJar.snapshot(CookieScope(id = "host:$host", allowedHosts = setOf(host))).revision ==
                expectedGen
        }

        override suspend fun apply(
            candidate: SourceSessionExchangeCandidate,
            cookies: List<SessionCookie>,
            expectedPreimage: List<SessionCookie>,
            clearScope: Boolean,
            extraMaterials: List<AuthMaterialItem>,
        ): PlatformSessionApplyOutcome {
            val host = candidate.scope.origins.single().toHttpUrl().host
            val scope = CookieScope(id = "host:$host", allowedHosts = setOf(host))
            val current = cookieJar.snapshot(scope)
            if (current.cookies != expectedPreimage) return PlatformSessionApplyOutcome.LocalNewerOrConflict
            val merged = CookieMergeResult.Merged(
                cookies = if (clearScope) emptyList() else cookies,
                expectedRevision = current.revision,
                epoch = current.epoch,
                delta = CookieDelta(emptyList()),
            )
            return when (val res = cookieJar.compareAndSet(scope, merged, CookieMutationOrigin.Remote)) {
                is CookieCommitResult.Committed -> PlatformSessionApplyOutcome.Applied(
                    operationId = "desktop-${UUID.randomUUID()}",
                    localOperationGeneration = res.snapshot.revision,
                )
                CookieCommitResult.Stale,
                is CookieCommitResult.Conflict,
                -> PlatformSessionApplyOutcome.LocalNewerOrConflict
                is CookieCommitResult.Rejected -> PlatformSessionApplyOutcome.NeedsAdapter
                CookieCommitResult.PersistenceFailure -> PlatformSessionApplyOutcome.Failed("persist failed")
            }
        }
    }

    private companion object {
        const val SOURCE_ID = 1001L
        const val SOURCE_ID_2 = 1002L
        const val SOURCE_ID_3 = 1003L
        const val BUILTIN_SIGNER = "0000000000000000000000000000000000000000000000000000000000000000"
    }
}
