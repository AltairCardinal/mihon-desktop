package mihon.data.sync.transport

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import mihon.data.sync.crypto.SyncAeadEngineFactory
import mihon.data.sync.http.SyncHttpException
import mihon.data.sync.http.SyncHttpFailureClass
import mihon.domain.sync.crypto.SyncAeadCiphertext
import mihon.domain.sync.crypto.SyncAeadEngine
import mihon.domain.sync.crypto.SyncCryptoException
import mihon.domain.sync.crypto.SyncSpaceMaterial
import mihon.domain.sync.crypto.authenticationData
import mihon.domain.sync.session.AUTH_MAX_CONFLICT_HEADS
import mihon.domain.sync.session.AUTH_MAX_REVOKED_EPOCHS
import mihon.domain.sync.session.AUTH_PROTOCOL_VERSION
import mihon.domain.sync.session.AuthSessionCryptoCodec
import mihon.domain.sync.session.AuthSessionRecord
import mihon.domain.sync.transport.SyncPublishFailureClass
import mihon.domain.sync.transport.SyncRepository
import mihon.domain.sync.transport.SyncSnapshot
import java.io.IOException

const val AUTH_GIT_PREFIX = ".mihon-sync/auth-v1/"
const val AUTH_GIT_INDEX_PATH = ".mihon-sync/auth-v1/index.enc"
const val AUTH_GIT_MAX_FILES = 2_000
const val AUTH_GIT_MAX_TOTAL_TREE_FILES = 20_000
const val AUTH_GIT_MAX_ROUND_SCOPES = 32
const val AUTH_GIT_MAX_ROUND_BYTES = 1024 * 1024

@Serializable
data class AuthRemoteScopeIndex(
    val headRecordIds: List<String> = emptyList(),
    val revokedEpochs: List<String> = emptyList(),
    val scopeRevocationWatermark: Long = 0L,
    val actorWatermarks: Map<String, Long> = emptyMap(),
    val adapterVersion: Int = 1,
)

@Serializable
data class AuthRemoteIndex(
    val authVersion: Int = AUTH_PROTOCOL_VERSION,
    val scopes: Map<String, AuthRemoteScopeIndex> = emptyMap(),
)

data class AuthGitPublishRecord(
    val record: AuthSessionRecord,
    val wireEnvelope: ByteArray,
    val scopeIndex: AuthRemoteScopeIndex,
) {
    override fun toString(): String =
        "AuthGitPublishRecord(recordId=${record.recordId}, kind=${record.kind}, bytes=${wireEnvelope.size})"
}

enum class AuthGitPublishStatus {
    PUBLISHED,
    CONFLICT,
    UNCONFIRMED,
    BUDGET_EXCEEDED,
    FAILED,
}

data class AuthGitPublishResult(
    val status: AuthGitPublishStatus,
    val headSha: String? = null,
    val attempts: Int = 0,
    val confirmedSnapshot: SyncSnapshot? = null,
    val failureClass: SyncPublishFailureClass? = null,
    val error: String? = null,
)

data class AuthGitIsolatedError(
    val path: String,
    val reason: String,
)

data class AuthGitReceivedRecord(
    val path: String,
    val opaqueScopeId: String,
    val recordId: String,
    val wireEnvelope: ByteArray,
    val record: AuthSessionRecord,
) {
    override fun toString(): String = "AuthGitReceivedRecord(recordId=$recordId, bytes=${wireEnvelope.size})"
}

data class AuthGitReceiveResult(
    val headSha: String,
    val index: AuthRemoteIndex?,
    val records: List<AuthGitReceivedRecord>,
    val isolatedErrors: List<AuthGitIsolatedError>,
)

/**
 * Coordinates encrypted `.mihon-sync/auth-v1/` publication and reception on top of [GitHubSyncTransport].
 * Shares ref-race handling and base_tree preservation with bookshelf sync without modifying bookshelf schemas.
 */
class AuthGitChannel(
    private val transport: GitHubSyncTransport,
    private val aeadEngine: SyncAeadEngine = SyncAeadEngineFactory.create(),
) {
    private val json = Json {
        ignoreUnknownKeys = false
        encodeDefaults = true
    }

    private val headPathRegex = Regex(
        """^\.mihon-sync/auth-v1/scopes/([0-9a-f]{64})/heads/([A-Za-z0-9_-]{1,128})\.enc$""",
    )

    fun headBlobPath(opaqueScopeId: String, recordId: String): String =
        "${AUTH_GIT_PREFIX}scopes/$opaqueScopeId/heads/$recordId.enc"

    suspend fun publish(
        repository: SyncRepository,
        material: SyncSpaceMaterial,
        records: List<AuthGitPublishRecord>,
        baseSnapshot: SyncSnapshot? = null,
    ): AuthGitPublishResult {
        val subkeys = AuthSessionCryptoCodec.deriveSubkeys(material)
        if (records.isEmpty()) {
            return AuthGitPublishResult(AuthGitPublishStatus.FAILED, error = "no auth records to publish")
        }
        val distinctScopes = records.map { it.record.opaqueScopeId }.toSet()
        if (distinctScopes.size > AUTH_GIT_MAX_ROUND_SCOPES ||
            records.sumOf { it.wireEnvelope.size } > AUTH_GIT_MAX_ROUND_BYTES
        ) {
            return AuthGitPublishResult(
                AuthGitPublishStatus.BUDGET_EXCEEDED,
                error = "auth publish round exceeds scope or byte budget",
            )
        }
        // Validate every wire envelope matches the target space/material before network I/O.
        records.forEach { item ->
            val decoded = AuthSessionCryptoCodec.decodeWireEnvelope(item.wireEnvelope)
            if (decoded.spaceId != material.descriptor.spaceId ||
                decoded.generation != material.descriptor.generation ||
                decoded.opaqueScopeId != item.record.opaqueScopeId ||
                decoded.recordId != item.record.recordId
            ) {
                throw SyncCryptoException("auth publish record binding mismatch")
            }
        }

        val isPrivate = try {
            transport.verifyPrivateRepositoryForAuth(repository)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return AuthGitPublishResult(
                status = AuthGitPublishStatus.FAILED,
                failureClass = mapFailureClass(error),
                error = "private repository access could not be verified",
            )
        }
        if (!isPrivate) {
            return AuthGitPublishResult(
                status = AuthGitPublishStatus.FAILED,
                failureClass = SyncPublishFailureClass.AUTHORIZATION,
                error = "private repository is required for auth-v1",
            )
        }

        var current = baseSnapshot ?: transport.readSnapshot(
            repository,
            material.descriptor.spaceId,
            material.descriptor.generation,
        ).getOrElse { error ->
            return AuthGitPublishResult(
                status = AuthGitPublishStatus.FAILED,
                failureClass = mapFailureClass(error),
                error = "failed to read current sync snapshot",
            )
        }

        val targetByPath = records.associateBy { headBlobPath(it.record.opaqueScopeId, it.record.recordId) }

        for (attempt in 1..MAX_PUBLISH_ATTEMPTS) {
            // Idempotent recovery: if all target records already exist with identical ciphertext, confirm on live ref.
            if (allTargetsPresentWithExactBytes(repository, current, targetByPath)) {
                val observed = if (attempt == 1 && baseSnapshot != null) {
                    transport.readSnapshot(
                        repository,
                        material.descriptor.spaceId,
                        material.descriptor.generation,
                    ).getOrNull()
                } else {
                    current
                }
                if (observed != null && allTargetsPresentWithExactBytes(repository, observed, targetByPath)) {
                    return AuthGitPublishResult(
                        status = AuthGitPublishStatus.PUBLISHED,
                        headSha = observed.head,
                        attempts = attempt - 1,
                        confirmedSnapshot = observed,
                    )
                }
            }

            // Enforce bounded .mihon-sync/auth-v1/ and total tree budgets.
            val existingPaths = current.tree.entries.map { it.path }.toSet()
            val existingAuthCount = existingPaths.count { it.startsWith(AUTH_GIT_PREFIX) }
            val newPaths = (targetByPath.keys + AUTH_GIT_INDEX_PATH) - existingPaths
            if (existingAuthCount + newPaths.size > AUTH_GIT_MAX_FILES ||
                existingPaths.size + newPaths.size > AUTH_GIT_MAX_TOTAL_TREE_FILES
            ) {
                return AuthGitPublishResult(
                    status = AuthGitPublishStatus.BUDGET_EXCEEDED,
                    attempts = attempt - 1,
                    error = "remote auth-v1 file budget exceeded",
                )
            }

            val existingIndex = readExistingIndexForMerge(repository, material, subkeys.encryptionKey, current)
            val mergedIndex = mergeIndex(existingIndex, records)
            val encryptedIndexBytes = encryptIndex(material, subkeys.encryptionKey, mergedIndex)

            val payloads = buildList {
                add(AUTH_GIT_INDEX_PATH to encryptedIndexBytes)
                targetByPath.entries.sortedBy { it.key }.forEach { (path, item) ->
                    add(path to item.wireEnvelope)
                }
            }

            var refError: Exception? = null
            var commitSha: String? = null
            try {
                commitSha = transport.commitOnBaseTree(
                    repository = repository,
                    baseSnapshot = current,
                    payloads = payloads,
                    operationKey = "auth-v1:${records.first().record.recordId}:$attempt",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                refError = error
            }

            if (refError == null) {
                val observed = transport.readSnapshot(
                    repository,
                    material.descriptor.spaceId,
                    material.descriptor.generation,
                ).getOrNull()
                if (observed != null &&
                    targetByPath.keys.all { path -> observed.tree.entries.any { it.path == path } }
                ) {
                    return AuthGitPublishResult(
                        status = AuthGitPublishStatus.PUBLISHED,
                        headSha = observed.head,
                        attempts = attempt,
                        confirmedSnapshot = observed,
                    )
                }
                return AuthGitPublishResult(
                    status = AuthGitPublishStatus.UNCONFIRMED,
                    headSha = commitSha,
                    attempts = attempt,
                    error = "published auth commit could not be confirmed on live ref",
                )
            }

            val observed = transport.readSnapshot(
                repository,
                material.descriptor.spaceId,
                material.descriptor.generation,
            ).getOrNull()
            if (observed != null && allTargetsPresentWithExactBytes(repository, observed, targetByPath)) {
                return AuthGitPublishResult(
                    status = AuthGitPublishStatus.PUBLISHED,
                    headSha = observed.head,
                    attempts = attempt,
                    confirmedSnapshot = observed,
                )
            }
            if (refError is SyncHttpException && refError.code in setOf(409, 422)) {
                if (observed == null || observed.head == current.head || attempt == MAX_PUBLISH_ATTEMPTS) {
                    return AuthGitPublishResult(
                        status = AuthGitPublishStatus.CONFLICT,
                        attempts = attempt,
                        failureClass = SyncPublishFailureClass.CONFLICT,
                        error = "auth ref update conflict could not be resolved",
                    )
                }
                current = observed
                delay(50L * attempt)
                continue
            }
            return AuthGitPublishResult(
                status = AuthGitPublishStatus.FAILED,
                headSha = commitSha,
                attempts = attempt,
                failureClass = mapFailureClass(refError),
                error = "auth publish failed",
            )
        }
        return AuthGitPublishResult(
            status = AuthGitPublishStatus.CONFLICT,
            attempts = MAX_PUBLISH_ATTEMPTS,
            failureClass = SyncPublishFailureClass.CONFLICT,
            error = "auth publish exceeded retry limit",
        )
    }

    suspend fun receive(
        repository: SyncRepository,
        material: SyncSpaceMaterial,
        snapshot: SyncSnapshot,
        allowedScopeIds: Set<String>? = null,
    ): AuthGitReceiveResult {
        val subkeys = AuthSessionCryptoCodec.deriveSubkeys(material)
        val isolatedErrors = mutableListOf<AuthGitIsolatedError>()
        val records = mutableListOf<AuthGitReceivedRecord>()

        val indexEntry = snapshot.tree.entries.firstOrNull { it.path == AUTH_GIT_INDEX_PATH }
        val index = if (indexEntry != null) {
            val raw = readBlobPropagatingTransportErrors(repository, indexEntry.sha)
            try {
                decryptIndex(material, subkeys.encryptionKey, raw)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                isolatedErrors.add(AuthGitIsolatedError(AUTH_GIT_INDEX_PATH, error.message ?: "corrupt auth index"))
                null
            }
        } else {
            null
        }

        val headEntries = snapshot.tree.entries
            .filter { it.path.startsWith(AUTH_GIT_PREFIX) && it.path != AUTH_GIT_INDEX_PATH }
            .sortedBy { it.path }

        for (entry in headEntries) {
            val match = headPathRegex.matchEntire(entry.path)
            if (match == null) {
                // Unknown file inside auth-v1 namespace: isolate without failing bookshelf or valid scopes.
                isolatedErrors.add(AuthGitIsolatedError(entry.path, "unrecognized auth-v1 entry path"))
                continue
            }
            val expectedOpaque = match.groupValues[1]
            if (allowedScopeIds != null && expectedOpaque !in allowedScopeIds) continue
            val expectedRecordId = match.groupValues[2]
            val raw = readBlobPropagatingTransportErrors(repository, entry.sha)
            try {
                val encrypted = AuthSessionCryptoCodec.decodeWireEnvelope(raw)
                if (encrypted.opaqueScopeId != expectedOpaque || encrypted.recordId != expectedRecordId) {
                    throw SyncCryptoException("auth blob path does not match authenticated envelope")
                }
                val decrypted = AuthSessionCryptoCodec.decrypt(aeadEngine, material, encrypted)
                records.add(
                    AuthGitReceivedRecord(
                        path = entry.path,
                        opaqueScopeId = expectedOpaque,
                        recordId = expectedRecordId,
                        wireEnvelope = raw,
                        record = decrypted,
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                isolatedErrors.add(AuthGitIsolatedError(entry.path, error.message ?: "invalid auth record"))
            }
        }

        return AuthGitReceiveResult(
            headSha = snapshot.head,
            index = index,
            records = records,
            isolatedErrors = isolatedErrors,
        )
    }

    private suspend fun allTargetsPresentWithExactBytes(
        repository: SyncRepository,
        snapshot: SyncSnapshot,
        targets: Map<String, AuthGitPublishRecord>,
    ): Boolean {
        val byPath = snapshot.tree.entries.associateBy { it.path }
        for ((path, target) in targets) {
            val entry = byPath[path] ?: return false
            val existing = try {
                readBlobPropagatingTransportErrors(repository, entry.sha)
            } catch (_: Exception) {
                return false
            }
            if (!existing.contentEquals(target.wireEnvelope)) return false
        }
        return true
    }

    private suspend fun readExistingIndexForMerge(
        repository: SyncRepository,
        material: SyncSpaceMaterial,
        encryptionKey: mihon.domain.sync.crypto.SyncSecret,
        snapshot: SyncSnapshot,
    ): AuthRemoteIndex {
        val entry = snapshot.tree.entries.firstOrNull { it.path == AUTH_GIT_INDEX_PATH } ?: return AuthRemoteIndex()
        val raw = readBlobPropagatingTransportErrors(repository, entry.sha)
        return try {
            decryptIndex(material, encryptionKey, raw)
        } catch (_: Exception) {
            // Corrupt remote index is isolated cleanly; preserve valid head blobs by rebuilding from new records.
            AuthRemoteIndex()
        }
    }

    private fun mergeIndex(
        existing: AuthRemoteIndex,
        records: List<AuthGitPublishRecord>,
    ): AuthRemoteIndex {
        val merged = existing.scopes.toMutableMap()
        records.forEach { item ->
            val opaque = item.record.opaqueScopeId
            val prev = merged[opaque]
            val incoming = item.scopeIndex
            val mergedWatermarks = (prev?.actorWatermarks.orEmpty().toMutableMap()).apply {
                incoming.actorWatermarks.forEach { (actor, seq) ->
                    put(actor, maxOf(this[actor] ?: 0L, seq))
                }
            }
            val mergedRevoked = (prev?.revokedEpochs.orEmpty() + incoming.revokedEpochs)
                .distinct()
                .take(AUTH_MAX_REVOKED_EPOCHS)
            val mergedHeads = incoming.headRecordIds.distinct().take(AUTH_MAX_CONFLICT_HEADS)
            merged[opaque] = AuthRemoteScopeIndex(
                headRecordIds = mergedHeads,
                revokedEpochs = mergedRevoked,
                scopeRevocationWatermark = maxOf(
                    prev?.scopeRevocationWatermark ?: 0L,
                    incoming.scopeRevocationWatermark,
                ),
                actorWatermarks = mergedWatermarks,
                adapterVersion = incoming.adapterVersion,
            )
        }
        return AuthRemoteIndex(authVersion = AUTH_PROTOCOL_VERSION, scopes = merged)
    }

    private fun encryptIndex(
        material: SyncSpaceMaterial,
        encryptionKey: mihon.domain.sync.crypto.SyncSecret,
        index: AuthRemoteIndex,
    ): ByteArray {
        val plaintext = json.encodeToString(index).encodeToByteArray()
        val aad = material.descriptor.authenticationData(
            "mihon-sync-auth-v1-index",
            AUTH_PROTOCOL_VERSION.toString(),
        )
        return aeadEngine.encrypt(encryptionKey, plaintext, aad).bytes
    }

    private fun decryptIndex(
        material: SyncSpaceMaterial,
        encryptionKey: mihon.domain.sync.crypto.SyncSecret,
        ciphertextBytes: ByteArray,
    ): AuthRemoteIndex {
        val aad = material.descriptor.authenticationData(
            "mihon-sync-auth-v1-index",
            AUTH_PROTOCOL_VERSION.toString(),
        )
        val plaintext = aeadEngine.decrypt(encryptionKey, SyncAeadCiphertext(ciphertextBytes), aad)
        val parsed = json.decodeFromString<AuthRemoteIndex>(plaintext.decodeToString(throwOnInvalidSequence = true))
        if (parsed.authVersion != AUTH_PROTOCOL_VERSION) {
            throw SyncCryptoException("unsupported remote auth index version")
        }
        return parsed
    }

    private suspend fun readBlobPropagatingTransportErrors(repository: SyncRepository, sha: String): ByteArray =
        try {
            transport.readAuthBlob(repository, sha)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (http: SyncHttpException) {
            throw http
        } catch (io: IOException) {
            throw io
        }

    private fun mapFailureClass(error: Throwable?): SyncPublishFailureClass = when (error) {
        is SyncHttpException -> when (error.failureClass) {
            SyncHttpFailureClass.AUTHORIZATION -> SyncPublishFailureClass.AUTHORIZATION
            SyncHttpFailureClass.CONFLICT -> SyncPublishFailureClass.CONFLICT
            SyncHttpFailureClass.RATE_LIMITED -> SyncPublishFailureClass.RATE_LIMITED
            SyncHttpFailureClass.NETWORK, SyncHttpFailureClass.SERVER -> SyncPublishFailureClass.NETWORK
            else -> SyncPublishFailureClass.UNKNOWN
        }
        is IOException -> SyncPublishFailureClass.NETWORK
        else -> SyncPublishFailureClass.UNKNOWN
    }

    private companion object {
        const val MAX_PUBLISH_ATTEMPTS = 5
    }
}
