package mihon.data.sync

import kotlinx.coroutines.runBlocking
import mihon.data.sync.crypto.SyncAeadEngineFactory
import mihon.data.sync.crypto.SyncSpaceCrypto
import mihon.data.sync.http.SyncHttpException
import mihon.data.sync.http.SyncHttpFailureClass
import mihon.data.sync.transport.AUTH_GIT_INDEX_PATH
import mihon.data.sync.transport.AuthGitChannel
import mihon.data.sync.transport.AuthGitPublishRecord
import mihon.data.sync.transport.AuthGitPublishStatus
import mihon.data.sync.transport.AuthRemoteScopeIndex
import mihon.data.sync.transport.GitHubSyncTransport
import mihon.data.sync.transport.SyncBatchSyncService
import mihon.domain.sync.SyncBatch
import mihon.domain.sync.SyncCategory
import mihon.domain.sync.SyncEffect
import mihon.domain.sync.SyncEffectKind
import mihon.domain.sync.SyncEventEnvelope
import mihon.domain.sync.SyncField
import mihon.domain.sync.SyncObjectKey
import mihon.domain.sync.SyncObjectType
import mihon.domain.sync.SyncOrigin
import mihon.domain.sync.SyncProtocol
import mihon.domain.sync.crypto.SyncCryptoException
import mihon.domain.sync.crypto.SyncSpaceMaterial
import mihon.domain.sync.session.AuthMaterialItem
import mihon.domain.sync.session.AuthMaterialKind
import mihon.domain.sync.session.AuthRecordKind
import mihon.domain.sync.session.AuthSessionCryptoCodec
import mihon.domain.sync.session.AuthSessionRecord
import mihon.domain.sync.session.SourceSessionAccountIdentity
import mihon.domain.sync.transport.SyncInitializationResult
import mihon.domain.sync.transport.SyncPublishFailureClass
import mihon.domain.sync.transport.SyncPublishStatus
import mihon.domain.sync.transport.SyncRepository
import mockwebserver3.MockResponse
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AuthGitChannelTest {
    private val repo = SyncRepository("fixture-owner", "private-sync", "mihon-sync")
    private val aead = SyncAeadEngineFactory.create()

    @Test
    fun `declared scope allowlist skips legacy blobs before download and decode`() = runBlocking {
        val material = passwordMaterial()
        SyncGitHttpFixture(empty = true, repositoryOverride = repo).use { fixture ->
            val transport = createTransport(fixture, material)
            transport.initialize(repo, material.descriptor.spaceId, material.descriptor.generation)
            val channel = AuthGitChannel(transport, aead)
            val legacy =
                authPublishRecord(
                    material,
                    "source:101:https://reader.example.test:443",
                    "old",
                    "actor-old",
                    1,
                    "legacy-value",
                )
            val current =
                authPublishRecord(
                    material,
                    "declared-cookie-v2:fixture",
                    "current",
                    "actor-current",
                    1,
                    "current-value",
                )
            val published = channel.publish(repo, material, listOf(legacy, current))
            assertEquals(AuthGitPublishStatus.PUBLISHED, published.status)
            val snapshot = published.confirmedSnapshot!!
            val legacyOid = snapshot.tree.entries.single {
                it.path == channel.headBlobPath(legacy.record.opaqueScopeId, legacy.record.recordId)
            }.sha
            fixture.blobReadOids.clear()
            val received = channel.receive(repo, material, snapshot, setOf(current.record.opaqueScopeId))
            assertEquals(listOf(current.record.recordId), received.records.map { it.recordId })
            assertTrue(legacyOid !in fixture.blobReadOids)
        }
    }

    private fun passwordMaterial(spaceId: String = "space-rs04b", generation: Long = 1L): SyncSpaceMaterial =
        SyncSpaceCrypto.create(spaceId, generation, "strong-passphrase-rs04b")

    private fun createTransport(
        fixture: SyncGitHttpFixture,
        material: SyncSpaceMaterial,
    ): GitHubSyncTransport = GitHubSyncTransport(
        OkHttpClient(),
        tokenProvider = { "synthetic-access-token" },
        apiBaseUrl = fixture.baseUrl,
        indexSecret = material.secret,
        indexEngine = aead,
        spaceMaterial = material,
    )

    private fun authPublishRecord(
        material: SyncSpaceMaterial,
        scopeKey: String,
        recordId: String,
        actorId: String,
        seq: Long,
        cookieVal: String,
    ): AuthGitPublishRecord {
        val subkeys = AuthSessionCryptoCodec.deriveSubkeys(material)
        val opaque = AuthSessionCryptoCodec.opaqueScopeId(subkeys.namingKey, scopeKey)
        val record = AuthSessionRecord(
            recordId = recordId,
            opaqueScopeId = opaque,
            scopeId = scopeKey,
            adapterId = "cookie-host-only",
            adapterVersion = 1,
            accountIdentity = SourceSessionAccountIdentity.Known("user-$actorId"),
            loginEpoch = "epoch-$recordId",
            actorId = actorId,
            seq = seq,
            parentRefs = emptyList(),
            kind = AuthRecordKind.SESSION,
            recordedAtMillis = 1_700_000_000_000L,
            materials = listOf(
                AuthMaterialItem(
                    kind = AuthMaterialKind.PERSISTENT_COOKIE,
                    name = "sid",
                    value = cookieVal,
                    domain = "reader.example.test",
                    hostOnly = true,
                    path = "/",
                    expiresAtMillis = 1_900_000_000_000L,
                    secure = true,
                    httpOnly = true,
                    sameSite = "LAX",
                ),
            ),
        )
        val encrypted = AuthSessionCryptoCodec.encrypt(aead, material, record)
        val wire = AuthSessionCryptoCodec.encodeWireEnvelope(encrypted)
        return AuthGitPublishRecord(
            record = record,
            wireEnvelope = wire,
            scopeIndex = AuthRemoteScopeIndex(
                headRecordIds = listOf(recordId),
                revokedEpochs = emptyList(),
                scopeRevocationWatermark = 0L,
                actorWatermarks = mapOf(actorId to seq),
                adapterVersion = 1,
            ),
        )
    }

    private fun bookshelfBatch(
        material: SyncSpaceMaterial,
        batchId: String,
        actorId: String,
        seq: Long,
    ): SyncBatch = SyncBatch(
        protocolVersion = SyncProtocol.CURRENT_VERSION,
        spaceId = material.descriptor.spaceId,
        generation = material.descriptor.generation,
        batchId = batchId,
        events = listOf(
            SyncEventEnvelope(
                protocolVersion = SyncProtocol.CURRENT_VERSION,
                spaceId = material.descriptor.spaceId,
                generation = material.descriptor.generation,
                actorId = actorId,
                epoch = 1L,
                seq = seq,
                category = SyncCategory.FAVORITE,
                effects = listOf(
                    SyncEffect(
                        effectId = "eff-1",
                        objectKey = SyncObjectKey(
                            type = SyncObjectType.MANGA,
                            sourceId = "101",
                            originalUrl = "/manga/demo",
                        ),
                        field = SyncField.FAVORITE,
                        kind = SyncEffectKind.ADD,
                    ),
                ),
                origin = SyncOrigin.USER,
                occurredAt = 1_700_000_000_000L,
                batchId = batchId,
            ),
        ),
    )

    @Test
    fun `publishes and receives auth-v1 records while preserving bookshelf unknown files and old-client writeback`() =
        runBlocking {
            val material = passwordMaterial()
            SyncGitHttpFixture(empty = true, repositoryOverride = repo).use { fixture ->
                val transport = createTransport(fixture, material)
                val init = transport.initialize(repo, material.descriptor.spaceId, material.descriptor.generation)
                assertTrue(
                    init is SyncInitializationResult.Initialized || init is SyncInitializationResult.Adopted,
                    "Unexpected init result: $init",
                )

                // Seed an unrelated unknown file on the sync branch to verify preservation across auth + bookshelf writes.
                val initialSnap = transport.readSnapshot(
                    repo,
                    material.descriptor.spaceId,
                    material.descriptor.generation,
                ).getOrThrow()
                transport.commitOnBaseTree(
                    repo,
                    initialSnap,
                    listOf("README.md" to "# Existing user file".encodeToByteArray()),
                    "seed-unknown-file",
                )

                val authChannel = AuthGitChannel(transport, aead)
                val authItem = authPublishRecord(
                    material,
                    "source:101:reader.example.test",
                    "auth-1",
                    "actor-a",
                    1L,
                    "tok-1",
                )

                // 1. Publish auth-v1 record and verify round-trip receive.
                val pub = authChannel.publish(repo, material, listOf(authItem))
                assertEquals(AuthGitPublishStatus.PUBLISHED, pub.status)
                assertNotNull(pub.confirmedSnapshot)
                val treePathsAfterAuth = pub.confirmedSnapshot!!.tree.entries.map { it.path }.toSet()
                assertTrue("README.md" in treePathsAfterAuth)
                assertTrue(AUTH_GIT_INDEX_PATH in treePathsAfterAuth)
                assertTrue(
                    authChannel.headBlobPath(authItem.record.opaqueScopeId, "auth-1") in treePathsAfterAuth,
                )

                val received = authChannel.receive(repo, material, pub.confirmedSnapshot!!)
                assertTrue(received.isolatedErrors.isEmpty())
                assertEquals(1, received.records.size)
                assertEquals(authItem.record, received.records.single().record)
                assertEquals(
                    listOf("auth-1"),
                    received.index?.scopes?.get(authItem.record.opaqueScopeId)?.headRecordIds,
                )

                // 2. Old bookshelf protocol reads and writes back a batch while preserving all auth-v1 files.
                val bookshelfService = SyncBatchSyncService(
                    transport = transport,
                    secret = material.secret,
                    engine = aead,
                    spaceMaterial = material,
                )
                val snapBeforeBookshelf = transport.readSnapshot(
                    repo,
                    material.descriptor.spaceId,
                    material.descriptor.generation,
                ).getOrThrow()
                val batch = bookshelfBatch(material, "batch-1", "actor-bookshelf", 1L)
                val batchPath = ".mihon-sync/batches/actor-bookshelf/1/batch-1.json"
                val prepared = bookshelfService.prepare(snapBeforeBookshelf, batch, batchPath)
                val upload = bookshelfService.uploadPrepared(repo, snapBeforeBookshelf, prepared)
                assertEquals(SyncPublishStatus.PUBLISHED, upload.publish.status)

                val snapAfterBookshelf = upload.publish.confirmedSnapshot!!
                val pathsAfterBookshelf = snapAfterBookshelf.tree.entries.map { it.path }.toSet()
                assertTrue("README.md" in pathsAfterBookshelf)
                assertTrue(AUTH_GIT_INDEX_PATH in pathsAfterBookshelf)
                assertTrue(authChannel.headBlobPath(authItem.record.opaqueScopeId, "auth-1") in pathsAfterBookshelf)
                assertEquals(1, snapAfterBookshelf.batches.size)
                val decodedBatch = bookshelfService.receive(snapAfterBookshelf, snapAfterBookshelf.batches.single())
                assertEquals(batch, decodedBatch.batch)
            }
        }

    @Test
    fun `retries on ref competition and recovers idempotently without duplicate logical commits`() = runBlocking {
        val material = passwordMaterial()
        SyncGitHttpFixture(empty = true, repositoryOverride = repo).use { fixture ->
            val transport = createTransport(fixture, material)
            val init = transport.initialize(repo, material.descriptor.spaceId, material.descriptor.generation)
            assertTrue(
                init is SyncInitializationResult.Initialized || init is SyncInitializationResult.Adopted,
                "Unexpected init result: $init",
            )

            val authChannel = AuthGitChannel(transport, aead)
            val item1 = authPublishRecord(material, "scope-race-1", "rec-race-1", "actor-a", 1L, "tok-a")

            // Inject 1 competing write on the branch so first PATCH gets HTTP 422 and must rebase + retry.
            fixture.competingWrites = 1
            val raced = authChannel.publish(repo, material, listOf(item1))
            assertEquals(AuthGitPublishStatus.PUBLISHED, raced.status)
            assertTrue(raced.attempts >= 2, "Expected conflict retry on competing write")
            assertEquals(1, fixture.conflicts.get())

            // Re-publishing the exact same record recovers idempotently without creating a new commit!
            val patchesBeforeRetry = fixture.refPatchBranches.size
            val idempotent = authChannel.publish(repo, material, listOf(item1))
            assertEquals(AuthGitPublishStatus.PUBLISHED, idempotent.status)
            assertEquals(patchesBeforeRetry, fixture.refPatchBranches.size)
            assertTrue(fixture.forceFlags.none { it }, "Must never force-push ref")
        }
    }

    @Test
    fun `isolates corrupt auth files while bookshelf continues and propagates shared transport auth errors`() =
        runBlocking {
            val material = passwordMaterial()
            val none = SyncSpaceCrypto.create("space-none", 1L, "")
            SyncGitHttpFixture(empty = true, repositoryOverride = repo).use { fixture ->
                val transport = createTransport(fixture, material)
                val init = transport.initialize(repo, material.descriptor.spaceId, material.descriptor.generation)
                assertTrue(
                    init is SyncInitializationResult.Initialized || init is SyncInitializationResult.Adopted,
                    "Unexpected init result: $init",
                )

                val authChannel = AuthGitChannel(transport, aead)
                val goodItem = authPublishRecord(material, "scope-good", "good-1", "actor-a", 1L, "tok-good")
                val badItem = authPublishRecord(material, "scope-bad", "bad-1", "actor-a", 1L, "tok-bad")
                val badPath = authChannel.headBlobPath(badItem.record.opaqueScopeId, "bad-1")

                // None space strictly rejected.
                assertThrows(SyncCryptoException::class.java) {
                    runBlocking { authChannel.publish(repo, none, listOf(goodItem)) }
                }

                // Publish good record, then inject a corrupt auth blob on the remote branch.
                val pub = authChannel.publish(repo, material, listOf(goodItem))
                assertEquals(AuthGitPublishStatus.PUBLISHED, pub.status)
                transport.commitOnBaseTree(
                    repo,
                    pub.confirmedSnapshot!!,
                    listOf(badPath to """{"corrupted":"auth-blob"}""".encodeToByteArray()),
                    "inject-corrupt-auth",
                )
                val snapWithCorrupt = transport.readSnapshot(
                    repo,
                    material.descriptor.spaceId,
                    material.descriptor.generation,
                ).getOrThrow()

                val received = authChannel.receive(repo, material, snapWithCorrupt)
                assertEquals(1, received.records.size)
                assertEquals(goodItem.record, received.records.single().record)
                assertEquals(1, received.isolatedErrors.size)
                assertEquals(badPath, received.isolatedErrors.single().path)

                // Ordinary bookshelf snapshot read still succeeds cleanly despite corrupt auth blob!
                val bookshelfSnap = transport.readSnapshot(
                    repo,
                    material.descriptor.spaceId,
                    material.descriptor.generation,
                ).getOrThrow()
                assertEquals(snapWithCorrupt.head, bookshelfSnap.head)

                // Shared HTTP 401 authorization failure is reported, never swallowed!
                fixture.nextRepositoryResponse = MockResponse.Builder()
                    .code(401)
                    .body("""{"message":"Bad credentials"}""")
                    .build()
                val unauthorizedPublish = authChannel.publish(repo, material, listOf(goodItem))
                assertEquals(AuthGitPublishStatus.FAILED, unauthorizedPublish.status)
                assertEquals(SyncPublishFailureClass.AUTHORIZATION, unauthorizedPublish.failureClass)

                fixture.nextBlobResponse = MockResponse.Builder()
                    .code(401)
                    .body("""{"message":"Bad credentials"}""")
                    .build()
                val freshTransport = createTransport(fixture, material)
                val freshAuth = AuthGitChannel(freshTransport, aead)
                val readErr = assertThrows(SyncHttpException::class.java) {
                    runBlocking { freshAuth.receive(repo, material, snapWithCorrupt) }
                }
                assertEquals(SyncHttpFailureClass.AUTHORIZATION, readErr.failureClass)
            }
        }
}
