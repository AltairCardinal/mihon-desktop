package mihon.data.sync

import kotlinx.coroutines.runBlocking
import mihon.data.sync.crypto.SyncAeadEngineFactory
import mihon.data.sync.crypto.SyncSpaceCrypto
import mihon.data.sync.http.SyncHttpException
import mihon.data.sync.http.SyncHttpFailureClass
import mihon.data.sync.transport.AUTH_GIT_INDEX_PATH
import mihon.data.sync.transport.AUTH_GIT_MAX_FILES
import mihon.data.sync.transport.AUTH_GIT_MAX_ROUND_BYTES
import mihon.data.sync.transport.AUTH_GIT_PREFIX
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
import mihon.domain.sync.crypto.authenticationData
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
    fun `merged auth file budget rejects publication before any remote write`() = runBlocking {
        val material = passwordMaterial()
        SyncGitHttpFixture(empty = true, repositoryOverride = repo).use { fixture ->
            val transport = createTransport(fixture, material)
            transport.initialize(repo, material.descriptor.spaceId, material.descriptor.generation)
            fixture.replaceFiles(
                repo.branch,
                (1 until AUTH_GIT_MAX_FILES).associate { "${AUTH_GIT_PREFIX}unrecognized-$it" to byteArrayOf(1) },
            )
            val head = fixture.head(repo.branch)
            val requestCount = fixture.server.requestCount
            val item = authPublishRecord(material, "file-budget", "new", "actor", 1, "sid")

            val result = AuthGitChannel(transport, aead).publish(repo, material, listOf(item))

            assertEquals("remote auth file budget exceeded", result.error)
            assertEquals(AuthGitPublishStatus.BUDGET_EXCEEDED, result.status)
            assertEquals(head, fixture.head(repo.branch))
            val requests = List(fixture.server.requestCount) { fixture.server.takeRequest() }.drop(requestCount)
            assertTrue(requests.isNotEmpty())
            assertTrue(requests.all { it.method == "GET" }, "Budget rejection must not write any remote Git object")
        }
    }

    @Test
    fun `index plus record byte budget rejects publication before any remote write`() = runBlocking {
        val material = passwordMaterial()
        SyncGitHttpFixture(empty = true, repositoryOverride = repo).use { fixture ->
            val transport = createTransport(fixture, material)
            transport.initialize(repo, material.descriptor.spaceId, material.descriptor.generation)
            val items = (1..16).map {
                authPublishRecord(material, "byte-budget-$it", "record-$it", "actor", 1, "x".repeat(48_000))
            }
            assertTrue(items.sumOf { it.wireEnvelope.size } <= AUTH_GIT_MAX_ROUND_BYTES)
            val head = fixture.head(repo.branch)
            val requestCount = fixture.server.requestCount

            val result = AuthGitChannel(transport, aead).publish(repo, material, items)

            assertEquals("auth publish byte budget exceeded", result.error)
            assertEquals(AuthGitPublishStatus.BUDGET_EXCEEDED, result.status)
            assertEquals(head, fixture.head(repo.branch))
            val requests = List(fixture.server.requestCount) { fixture.server.takeRequest() }.drop(requestCount)
            assertTrue(requests.isNotEmpty())
            assertTrue(requests.all { it.method == "GET" }, "Budget rejection must not write any remote Git object")
        }
    }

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

    @Test
    fun `descendant removes only proven ancestor in same commit and concurrent heads survive`() = runBlocking {
        val material = passwordMaterial()
        SyncGitHttpFixture(empty = true, repositoryOverride = repo).use { fixture ->
            val transport = createTransport(fixture, material)
            transport.initialize(repo, material.descriptor.spaceId, material.descriptor.generation)
            val channel = AuthGitChannel(transport, aead)
            val a = authPublishRecord(material, "scope-clean", "a", "actor-a", 1, "a")
            val b = authPublishRecord(material, "scope-clean", "b", "actor-b", 1, "b")
            val original = channel.publish(repo, material, listOf(a))
            val seed = authPublishRecord(material, "scope-clean", "revoke", "actor-r", 1, "unused")
            val revoke = seed.record.copy(
                kind = AuthRecordKind.REVOKE,
                loginEpoch = "",
                materials = emptyList(),
                revokedEpochs = setOf("retired-epoch"),
                revocationWatermark = 7,
            )
            val revokeItem = AuthGitPublishRecord(
                revoke,
                AuthSessionCryptoCodec.encodeWireEnvelope(AuthSessionCryptoCodec.encrypt(aead, material, revoke)),
                AuthRemoteScopeIndex(revokedEpochs = listOf("retired-epoch"), scopeRevocationWatermark = 7),
            )
            val concurrent = channel.publish(repo, material, listOf(b, revokeItem))
            assertEquals(
                setOf("a", "b"),
                channel.receive(repo, material, concurrent.confirmedSnapshot!!)
                    .index!!.scopes.getValue(a.record.opaqueScopeId).headRecordIds.toSet(),
            )
            val c = authPublishRecord(material, "scope-clean", "c", "actor-a", 2, "c", listOf("a"))
            fixture.competingWrites = 1
            val updated = channel.publish(repo, material, listOf(c), baseSnapshot = original.confirmedSnapshot)
            assertEquals(AuthGitPublishStatus.PUBLISHED, updated.status)
            val paths = updated.confirmedSnapshot!!.tree.entries.map { it.path }
            assertTrue(channel.headBlobPath(a.record.opaqueScopeId, "a") !in paths)
            assertTrue(channel.headBlobPath(b.record.opaqueScopeId, "b") in paths)
            assertTrue(channel.headBlobPath(c.record.opaqueScopeId, "c") in paths)
            val received = channel.receive(repo, material, updated.confirmedSnapshot!!)
            assertEquals(setOf("b", "c", "revoke"), received.records.map { it.recordId }.toSet())
            assertEquals(
                listOf("retired-epoch"),
                received.index!!.scopes.getValue(a.record.opaqueScopeId).revokedEpochs,
            )
            assertEquals(7L, received.index.scopes.getValue(a.record.opaqueScopeId).scopeRevocationWatermark)
            assertTrue("README.md" in paths)
            assertTrue(fixture.conflicts.get() >= 1)
            assertTrue(fixture.forceFlags.none { it })
            val replay = channel.publish(repo, material, listOf(a))
            assertEquals(AuthGitPublishStatus.PUBLISHED, replay.status)
            assertTrue(
                replay.confirmedSnapshot!!.tree.entries.none {
                    it.path ==
                        channel.headBlobPath(a.record.opaqueScopeId, "a")
                },
            )
            val equivocation = authPublishRecord(material, "scope-clean", "a", "actor-a", 1, "changed-body")
            assertEquals(AuthGitPublishStatus.FAILED, channel.publish(repo, material, listOf(equivocation)).status)
        }
    }

    @Test
    fun `receive stops before thirty third scope and next round advances`() = runBlocking {
        val material = passwordMaterial()
        SyncGitHttpFixture(empty = true, repositoryOverride = repo).use { fixture ->
            val transport = createTransport(fixture, material)
            transport.initialize(repo, material.descriptor.spaceId, material.descriptor.generation)
            val channel = AuthGitChannel(transport, aead)
            val items = (1..33).map { authPublishRecord(material, "scope-$it", "r-$it", "actor-a", 1, "value") }
            channel.publish(repo, material, items.take(32))
            val published = channel.publish(repo, material, items.drop(32))
            val first = channel.receive(repo, material, published.confirmedSnapshot!!)
            assertEquals(32, first.records.map { it.opaqueScopeId }.distinct().size)
            channel.acknowledge(first)
            val second = channel.receive(repo, material, published.confirmedSnapshot!!)
            assertEquals(1, second.records.size)
            assertEquals(33, (first.records + second.records).map { it.recordId }.distinct().size)
        }
    }

    @Test
    fun `unacknowledged receive is retried after consumer fails before durable ingest`() = runBlocking {
        val material = passwordMaterial()
        SyncGitHttpFixture(empty = true, repositoryOverride = repo).use { fixture ->
            val transport = createTransport(fixture, material)
            transport.initialize(repo, material.descriptor.spaceId, material.descriptor.generation)
            val channel = AuthGitChannel(transport, aead)
            val item = authPublishRecord(material, "scope-ack", "retry", "actor", 1, "value")
            val snapshot = channel.publish(repo, material, listOf(item)).confirmedSnapshot!!
            assertEquals(listOf("retry"), channel.receive(repo, material, snapshot).records.map { it.recordId })
            // No durable consumer acknowledgement (cancelled, failed transaction or changed source).
            assertEquals(listOf("retry"), channel.receive(repo, material, snapshot).records.map { it.recordId })
        }
    }

    @Test
    fun `byte budget stops blob downloads and next round resumes`() = runBlocking {
        val material = passwordMaterial()
        SyncGitHttpFixture(empty = true, repositoryOverride = repo).use { fixture ->
            val transport = createTransport(fixture, material)
            transport.initialize(repo, material.descriptor.spaceId, material.descriptor.generation)
            val channel = AuthGitChannel(transport, aead)
            val items = (1..24).map {
                authPublishRecord(material, "large-$it", "large-$it", "actor", 1, "x".repeat(40000))
            }
            channel.publish(repo, material, items.take(12))
            val published = channel.publish(repo, material, items.drop(12))
            assertEquals(AuthGitPublishStatus.PUBLISHED, published.status)
            val first = channel.receive(repo, material, published.confirmedSnapshot!!)
            assertTrue(first.records.size in 1..23)
            assertTrue(first.records.sumOf { it.wireEnvelope.size } <= 1024 * 1024)
            assertTrue(first.budgetExhausted)
            channel.acknowledge(first)
            val second = channel.receive(repo, material, published.confirmedSnapshot!!)
            assertEquals(24, (first.records + second.records).map { it.recordId }.distinct().size)
        }
    }

    @Test
    fun `corrupt and oversized indexed blobs are isolated and next valid item remains readable`() = runBlocking {
        val material = passwordMaterial()
        SyncGitHttpFixture(empty = true, repositoryOverride = repo).use { fixture ->
            val transport = createTransport(fixture, material)
            transport.initialize(repo, material.descriptor.spaceId, material.descriptor.generation)
            val channel = AuthGitChannel(transport, aead)
            val items = (1..3).map { authPublishRecord(material, "bad-$it", "bad-$it", "actor", 1, "value") }
                .sortedBy { it.record.opaqueScopeId }
            val published = channel.publish(repo, material, items)
            transport.commitOnBaseTree(
                repo,
                published.confirmedSnapshot!!,
                listOf(
                    channel.headBlobPath(items[0].record.opaqueScopeId, items[0].record.recordId) to
                        "corrupt".encodeToByteArray(),
                    channel.headBlobPath(items[1].record.opaqueScopeId, items[1].record.recordId) to
                        ByteArray(128 * 1024 + 1),
                ),
                "corrupt-indexed",
            )
            val snapshot = transport.readSnapshot(
                repo,
                material.descriptor.spaceId,
                material.descriptor.generation,
            ).getOrThrow()
            val largeOid = snapshot.tree.entries.single {
                it.path ==
                    channel.headBlobPath(items[1].record.opaqueScopeId, items[1].record.recordId)
            }.sha
            fixture.blobReadOids.clear()
            val received = channel.receive(repo, material, snapshot)
            assertEquals(listOf(items[2].record.recordId), received.records.map { it.recordId })
            assertEquals(2, received.isolatedErrors.size)
            assertTrue(largeOid !in fixture.blobReadOids)
            assertTrue(
                transport.readSnapshot(repo, material.descriptor.spaceId, material.descriptor.generation).isSuccess,
            )
        }
    }

    @Test
    fun `legacy parsed index remains readable and bad index cannot be overwritten by auth publish`() = runBlocking {
        val material = passwordMaterial()
        SyncGitHttpFixture(empty = true, repositoryOverride = repo).use { fixture ->
            val transport = createTransport(fixture, material)
            transport.initialize(repo, material.descriptor.spaceId, material.descriptor.generation)
            val channel = AuthGitChannel(transport, aead)
            val item = authPublishRecord(material, "legacy-index", "old", "actor", 1, "value")
            val published = channel.publish(repo, material, listOf(item))
            val legacyJson = """
                {"authVersion":1,"scopes":{"${item.record.opaqueScopeId}":{
                "headRecordIds":["old"],"revokedEpochs":[],"scopeRevocationWatermark":0,
                "actorWatermarks":{"actor":1},"adapterVersion":1}}}
            """.trimIndent()
            val legacyIndex = aead.encrypt(
                AuthSessionCryptoCodec.deriveSubkeys(material).encryptionKey,
                legacyJson.encodeToByteArray(),
                material.descriptor.authenticationData("mihon-sync-auth-v1-index", "1"),
            ).bytes
            transport.commitOnBaseTree(
                repo,
                published.confirmedSnapshot!!,
                listOf(AUTH_GIT_INDEX_PATH to legacyIndex),
                "legacy-index",
            )
            val legacy = transport.readSnapshot(
                repo,
                material.descriptor.spaceId,
                material.descriptor.generation,
            ).getOrThrow()
            assertEquals(
                listOf("old"),
                AuthGitChannel(transport, aead).receive(repo, material, legacy).records.map {
                    it.recordId
                },
            )
            val fresh = authPublishRecord(material, "legacy-index", "new", "actor", 2, "new-value", listOf("old"))
            assertEquals(AuthGitPublishStatus.PUBLISHED, channel.publish(repo, material, listOf(fresh)).status)
            val beforeCorrupt = transport.readSnapshot(
                repo,
                material.descriptor.spaceId,
                material.descriptor.generation,
            ).getOrThrow()
            transport.commitOnBaseTree(
                repo,
                beforeCorrupt,
                listOf(AUTH_GIT_INDEX_PATH to "broken".encodeToByteArray()),
                "bad-index",
            )
            val patchCount = fixture.refPatchBranches.size
            val requestCount = fixture.server.requestCount
            val afterBad = channel.publish(
                repo,
                material,
                listOf(authPublishRecord(material, "legacy-index", "third", "actor", 3, "third")),
            )
            assertEquals(AuthGitPublishStatus.FAILED, afterBad.status)
            assertEquals(SyncPublishFailureClass.UNKNOWN, afterBad.failureClass)
            assertEquals(patchCount, fixture.refPatchBranches.size)
            val requests = List(fixture.server.requestCount) { fixture.server.takeRequest() }.drop(requestCount)
            assertTrue(requests.isNotEmpty())
            assertTrue(requests.all { it.method == "GET" }, "A corrupt index must not write any remote Git object")
            assertTrue(
                transport.readSnapshot(repo, material.descriptor.spaceId, material.descriptor.generation).isSuccess,
            )
        }
    }

    @Test
    fun `cleanup preserves replaced unknown ciphertext and removes authenticated revoked session`() = runBlocking {
        val material = passwordMaterial()
        SyncGitHttpFixture(empty = true, repositoryOverride = repo).use { fixture ->
            val transport = createTransport(fixture, material)
            transport.initialize(repo, material.descriptor.spaceId, material.descriptor.generation)
            val channel = AuthGitChannel(transport, aead)
            val a = authPublishRecord(material, "cleanup-proof", "a", "actor", 1, "a")
            val published = channel.publish(repo, material, listOf(a))
            val path = channel.headBlobPath(a.record.opaqueScopeId, "a")
            transport.commitOnBaseTree(
                repo,
                published.confirmedSnapshot!!,
                listOf(path to "unknown replacement".encodeToByteArray()),
                "replace-path",
            )
            val c = authPublishRecord(material, "cleanup-proof", "c", "actor", 2, "c", listOf("a"))
            val updated = channel.publish(repo, material, listOf(c))
            assertEquals(AuthGitPublishStatus.PUBLISHED, updated.status)
            assertTrue(
                updated.confirmedSnapshot!!.tree.entries.any {
                    it.path == path
                },
                "unknown replacement must be preserved",
            )
            val other = authPublishRecord(material, "revoked-cleanup", "session", "actor", 1, "sid")
            val beforeRevoke = channel.publish(repo, material, listOf(other))
            val revoke = other.record.copy(
                recordId = "revoke",
                kind = AuthRecordKind.REVOKE,
                loginEpoch = "",
                seq = 2,
                materials = emptyList(),
                parentRefs = emptyList(),
                revokedEpochs = setOf(other.record.loginEpoch),
                revocationWatermark = 2,
            )
            val revokeItem = AuthGitPublishRecord(
                revoke,
                AuthSessionCryptoCodec.encodeWireEnvelope(AuthSessionCryptoCodec.encrypt(aead, material, revoke)),
                AuthRemoteScopeIndex(revokedEpochs = listOf(other.record.loginEpoch), scopeRevocationWatermark = 2),
            )
            val revoked = channel.publish(repo, material, listOf(revokeItem), beforeRevoke.confirmedSnapshot)
            assertEquals(AuthGitPublishStatus.PUBLISHED, revoked.status)
            assertTrue(
                revoked.confirmedSnapshot!!.tree.entries.none {
                    it.path ==
                        channel.headBlobPath(other.record.opaqueScopeId, "session")
                },
            )
            assertTrue(
                revoked.confirmedSnapshot!!.tree.entries.any {
                    it.path ==
                        channel.headBlobPath(other.record.opaqueScopeId, "revoke")
                },
            )
        }
    }

    @Test
    fun `active target absent from tree is repaired before idempotent confirmation`() = runBlocking {
        val material = passwordMaterial()
        SyncGitHttpFixture(empty = true, repositoryOverride = repo).use { fixture ->
            val transport = createTransport(fixture, material)
            transport.initialize(repo, material.descriptor.spaceId, material.descriptor.generation)
            val channel = AuthGitChannel(transport, aead)
            val item = authPublishRecord(material, "missing-body", "body", "actor", 1, "sid")
            val published = channel.publish(repo, material, listOf(item))
            val path = channel.headBlobPath(item.record.opaqueScopeId, item.record.recordId)
            transport.commitOnBaseTree(
                repo,
                published.confirmedSnapshot!!,
                emptyList(),
                "remove-active",
                deletedPaths = setOf(path),
            )
            val repaired = channel.publish(repo, material, listOf(item))
            assertEquals(AuthGitPublishStatus.PUBLISHED, repaired.status)
            assertTrue(repaired.confirmedSnapshot!!.tree.entries.any { it.path == path })
        }
    }

    @Test
    fun `authenticated over budget scope is paused while another indexed scope is received`() = runBlocking {
        val material = passwordMaterial()
        SyncGitHttpFixture(empty = true, repositoryOverride = repo).use { fixture ->
            val transport = createTransport(fixture, material)
            transport.initialize(repo, material.descriptor.spaceId, material.descriptor.generation)
            val channel = AuthGitChannel(transport, aead)
            val good = authPublishRecord(material, "good-budget-neighbor", "good", "actor", 1, "sid")
            val published = channel.publish(repo, material, listOf(good))
            val valid = channel.receive(repo, material, published.confirmedSnapshot!!).index!!
            val oversizedScope = "ab".repeat(32)
            val index = valid.copy(
                scopes = valid.scopes + (
                    oversizedScope to AuthRemoteScopeIndex(
                        headRecordIds = (1..9).map { "too-many-$it" },
                    )
                    ),
            )
            val bytes = aead.encrypt(
                AuthSessionCryptoCodec.deriveSubkeys(material).encryptionKey,
                kotlinx.serialization.json.Json.encodeToString(
                    mihon.data.sync.transport.AuthRemoteIndex.serializer(),
                    index,
                ).encodeToByteArray(),
                material.descriptor.authenticationData("mihon-sync-auth-v1-index", "1"),
            ).bytes
            transport.commitOnBaseTree(
                repo,
                published.confirmedSnapshot!!,
                listOf(AUTH_GIT_INDEX_PATH to bytes),
                "over-budget-scope",
            )
            val snapshot = transport.readSnapshot(
                repo,
                material.descriptor.spaceId,
                material.descriptor.generation,
            ).getOrThrow()
            val received = AuthGitChannel(createTransport(fixture, material), aead).receive(repo, material, snapshot)
            assertEquals(setOf(oversizedScope), received.pausedScopeIds)
            assertEquals(listOf("good"), received.records.map { it.recordId })
            assertTrue(
                transport.readSnapshot(repo, material.descriptor.spaceId, material.descriptor.generation).isSuccess,
            )
        }
    }

    @Test
    fun `live ref loses active body after initial read and must be repaired before acknowledgement`() = runBlocking {
        val material = passwordMaterial()
        SyncGitHttpFixture(empty = true, repositoryOverride = repo).use { fixture ->
            val transport = createTransport(fixture, material)
            transport.initialize(repo, material.descriptor.spaceId, material.descriptor.generation)
            val channel = AuthGitChannel(transport, aead)
            val item = authPublishRecord(material, "live-body-race", "live", "actor", 1, "sid")
            assertEquals(AuthGitPublishStatus.PUBLISHED, channel.publish(repo, material, listOf(item)).status)
            val path = channel.headBlobPath(item.record.opaqueScopeId, item.record.recordId)
            fixture.deletePathAfterNextTreeRead = path
            val result = AuthGitChannel(createTransport(fixture, material), aead).publish(repo, material, listOf(item))
            assertEquals(AuthGitPublishStatus.PUBLISHED, result.status)
            assertTrue(result.confirmedSnapshot!!.tree.entries.any { it.path == path })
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
        parents: List<String> = emptyList(),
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
            parentRefs = parents,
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

                // Preserve an unrelated user file across auth and bookshelf writes.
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
