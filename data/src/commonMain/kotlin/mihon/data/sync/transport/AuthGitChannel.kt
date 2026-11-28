package mihon.data.sync.transport

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import mihon.data.sync.crypto.SyncAeadEngineFactory
import mihon.data.sync.http.SyncAuthWriteDenied
import mihon.data.sync.http.SyncHttpBodyLimitExceeded
import mihon.data.sync.http.SyncHttpException
import mihon.data.sync.http.SyncHttpFailureClass
import mihon.domain.sync.crypto.SyncAeadCiphertext
import mihon.domain.sync.crypto.SyncAeadEngine
import mihon.domain.sync.crypto.SyncCryptoException
import mihon.domain.sync.crypto.SyncSpaceMaterial
import mihon.domain.sync.crypto.authenticationData
import mihon.domain.sync.session.AUTH_MAX_CAUSAL_PARENT_REFERENCES
import mihon.domain.sync.session.AUTH_MAX_CAUSAL_RECORDS
import mihon.domain.sync.session.AUTH_MAX_CONFLICT_HEADS
import mihon.domain.sync.session.AUTH_MAX_PARENT_REFS
import mihon.domain.sync.session.AUTH_MAX_RECORD_BYTES
import mihon.domain.sync.session.AUTH_MAX_REVOKED_EPOCHS
import mihon.domain.sync.session.AUTH_PROTOCOL_VERSION
import mihon.domain.sync.session.AuthRecordKind
import mihon.domain.sync.session.AuthSessionCryptoCodec
import mihon.domain.sync.session.AuthSessionRecord
import mihon.domain.sync.transport.SyncPublishFailureClass
import mihon.domain.sync.transport.SyncRepository
import mihon.domain.sync.transport.SyncSnapshot
import okio.ByteString.Companion.toByteString
import java.io.IOException

const val AUTH_GIT_PREFIX = ".mihon-sync/auth-v1/"
const val AUTH_GIT_INDEX_PATH = ".mihon-sync/auth-v1/index.enc"
const val AUTH_GIT_MAX_FILES = 2_000
const val AUTH_GIT_MAX_TOTAL_TREE_FILES = 20_000
const val AUTH_GIT_MAX_ROUND_SCOPES = 32
const val AUTH_GIT_MAX_ROUND_BYTES = 1024 * 1024
const val AUTH_GIT_MAX_INDEX_BYTES = 256 * 1024

private class AuthGitBudgetExceeded(message: String) : IllegalArgumentException(message)

@Serializable
data class AuthRemoteScopeIndex(
    val headRecordIds: List<String> = emptyList(),
    val revokedEpochs: List<String> = emptyList(),
    val scopeRevocationWatermark: Long = 0L,
    val actorWatermarks: Map<String, Long> = emptyMap(),
    val adapterVersion: Int = 1,
    val parentRefsByRecord: Map<String, List<String>> = emptyMap(),
    val recordEpochs: Map<String, String> = emptyMap(),
    val revokeRecordIds: List<String> = emptyList(),
    val revokedParentIds: Set<String> = emptySet(),
    val wireSha256ByRecord: Map<String, String> = emptyMap(),
    val gitBlobOidsByRecord: Map<String, List<String>> = emptyMap(),
)

@Serializable
data class AuthRemoteIndex(
    val authVersion: Int = AUTH_PROTOCOL_VERSION,
    val scopes: Map<String, AuthRemoteScopeIndex> = emptyMap(),
    val formatVersion: Int = 1,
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
    val budgetExhausted: Boolean = false,
    val indexOid: String? = null,
    val pausedScopeIds: Set<String> = emptySet(),
)

/** Shared by all scopes in one production exchange invocation. */
class AuthGitReadRound {
    var remainingBytes: Int = AUTH_GIT_MAX_ROUND_BYTES
        internal set
    internal val scopes = mutableSetOf<String>()
    internal val indexes = mutableMapOf<String, AuthRemoteIndex>()
}

/** Position is tied to auth content, never to unrelated branch commits. */
class AuthGitReadCursor {
    internal var indexOid: String? = null
    internal val visited = mutableSetOf<String>()
    internal val failures = mutableMapOf<String, AuthGitIsolatedError>()

    fun acknowledge(indexOid: String?, records: List<AuthGitReceivedRecord>) {
        if (indexOid != this.indexOid) return
        records.forEach { record ->
            val oid = gitBlobOid(record.wireEnvelope, 40) ?: return@forEach
            visited += "${record.path}:$oid"
            gitBlobOid(record.wireEnvelope, 64)?.let { visited += "${record.path}:$it" }
        }
    }
}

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

    private val receiveCursor = AuthGitReadCursor()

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
            records.sumOf { it.wireEnvelope.size.toLong() } > AUTH_GIT_MAX_ROUND_BYTES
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
            val mergedIndex: AuthRemoteIndex
            val deletedPaths: Set<String>
            val encryptedIndexBytes: ByteArray
            try {
                validateTree(current)
                val existingIndex = readExistingIndexForMerge(repository, material, subkeys.encryptionKey, current)
                mergedIndex = mergeIndex(existingIndex, records)
                val sameTargets = records.all { item ->
                    existingIndex.scopes[item.record.opaqueScopeId]?.wireSha256ByRecord?.get(item.record.recordId) ==
                        item.wireEnvelope.toByteString().sha256().hex()
                }
                val activeTargetsPresent = activeTargetsPresent(current, mergedIndex, records)
                if (existingIndex == mergedIndex && sameTargets && activeTargetsPresent) {
                    val observed = transport.readSnapshot(
                        repository,
                        material.descriptor.spaceId,
                        material.descriptor.generation,
                    ).getOrNull()
                    if (observed != null && observed.tree.entries.firstOrNull { it.path == AUTH_GIT_INDEX_PATH }?.sha ==
                        current.tree.entries.firstOrNull { it.path == AUTH_GIT_INDEX_PATH }?.sha &&
                        activeTargetsPresent(observed, mergedIndex, records)
                    ) {
                        return AuthGitPublishResult(
                            AuthGitPublishStatus.PUBLISHED,
                            observed.head,
                            attempt - 1,
                            observed,
                        )
                    }
                    if (observed != null) {
                        current = observed
                        continue
                    }
                }
                encryptedIndexBytes = encryptIndex(material, subkeys.encryptionKey, mergedIndex)
                if (encryptedIndexBytes.size >
                    AUTH_GIT_MAX_INDEX_BYTES
                ) {
                    throw AuthGitBudgetExceeded("auth index byte budget exceeded")
                }
                // Only authenticated causal edges prove that a recognized path is obsolete.
                deletedPaths = current.tree.entries.mapNotNull { entry ->
                    val match = headPathRegex.matchEntire(entry.path) ?: return@mapNotNull null
                    val scope = mergedIndex.scopes[match.groupValues[1]] ?: return@mapNotNull null
                    if (scopeBudgetExceeded(scope)) return@mapNotNull null
                    val id = match.groupValues[2]
                    val dominated = scope.parentRefsByRecord.values.any { id in it }
                    val revoked = scope.recordEpochs[id]?.let { it in scope.revokedEpochs } == true
                    val provenContent = entry.sha in scope.gitBlobOidsByRecord[id].orEmpty()
                    entry.path.takeIf {
                        provenContent && (dominated || revoked) &&
                            id !in scope.headRecordIds && id !in scope.revokeRecordIds
                    }
                }.toSet()
                val existingPaths = current.tree.entries.map { it.path }.toSet() - deletedPaths
                val newPaths = (targetByPath.keys + AUTH_GIT_INDEX_PATH) - existingPaths
                if (
                    existingPaths.count { it.startsWith(AUTH_GIT_PREFIX) } + newPaths.size > AUTH_GIT_MAX_FILES ||
                    existingPaths.size + newPaths.size > AUTH_GIT_MAX_TOTAL_TREE_FILES
                ) {
                    throw AuthGitBudgetExceeded("remote auth file budget exceeded")
                }
                if (encryptedIndexBytes.size + records.sumOf { it.wireEnvelope.size } > AUTH_GIT_MAX_ROUND_BYTES) {
                    throw AuthGitBudgetExceeded("auth publish byte budget exceeded")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                return AuthGitPublishResult(
                    if (error is AuthGitBudgetExceeded) {
                        AuthGitPublishStatus.BUDGET_EXCEEDED
                    } else {
                        AuthGitPublishStatus.FAILED
                    },
                    attempts =
                    attempt - 1,
                    failureClass = mapFailureClass(error),
                    error = error.message ?: "auth index cannot be merged",
                )
            }

            val payloads = buildList {
                add(AUTH_GIT_INDEX_PATH to encryptedIndexBytes)
                targetByPath.entries.sortedBy { it.key }.forEach { (path, item) ->
                    val scope = mergedIndex.scopes.getValue(item.record.opaqueScopeId)
                    if (item.record.recordId in scope.headRecordIds || item.record.recordId in scope.revokeRecordIds) {
                        add(path to item.wireEnvelope)
                    }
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
                    deletedPaths = deletedPaths,
                )
            } catch (denied: SyncAuthWriteDenied) {
                return AuthGitPublishResult(
                    AuthGitPublishStatus.FAILED,
                    attempts = attempt,
                    error = denied.message,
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
                    observed.tree.entries.firstOrNull { it.path == AUTH_GIT_INDEX_PATH }?.let {
                        gitBlobOid(encryptedIndexBytes, it.sha.length) == it.sha
                    } == true && payloads.all { (path, bytes) ->
                        observed.tree.entries.firstOrNull { it.path == path }?.let {
                            gitBlobOid(bytes, it.sha.length) ==
                                it.sha
                        } ==
                            true
                    } && deletedPaths.none { path -> observed.tree.entries.any { it.path == path } }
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
            if (observed != null && observed.tree.entries.firstOrNull { it.path == AUTH_GIT_INDEX_PATH }?.let {
                    gitBlobOid(encryptedIndexBytes, it.sha.length) == it.sha
                } == true && payloads.all { (path, bytes) ->
                    observed.tree.entries.firstOrNull { it.path == path }?.let {
                        gitBlobOid(bytes, it.sha.length) ==
                            it.sha
                    } ==
                        true
                } && deletedPaths.none { path -> observed.tree.entries.any { it.path == path } }
            ) {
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
        round: AuthGitReadRound = AuthGitReadRound(),
        cursor: AuthGitReadCursor = receiveCursor,
        knownBlobOids: Set<String> = emptySet(),
        isKnownBlob: suspend (String, String, String) -> Boolean = { _, _, _ -> false },
    ): AuthGitReceiveResult {
        val errors = mutableListOf<AuthGitIsolatedError>()
        val records = mutableListOf<AuthGitReceivedRecord>()
        val indexEntry = snapshot.tree.entries.firstOrNull { it.path == AUTH_GIT_INDEX_PATH }
        fun result(index: AuthRemoteIndex?, exhausted: Boolean = false): AuthGitReceiveResult {
            errors.forEach { error ->
                snapshot.tree.entries.firstOrNull { it.path == error.path }?.let { entry ->
                    if ("${entry.path}:${entry.sha}" in
                        cursor.visited
                    ) {
                        cursor.failures["${entry.path}:${entry.sha}"] = error
                    }
                }
            }
            return AuthGitReceiveResult(
                snapshot.head,
                index,
                records,
                errors,
                exhausted,
                indexEntry?.sha,
                index?.scopes?.filterValues(::scopeBudgetExceeded)?.keys.orEmpty(),
            )
        }
        try {
            validateTree(snapshot)
        } catch (error: IllegalArgumentException) {
            errors += AuthGitIsolatedError(AUTH_GIT_INDEX_PATH, error.message ?: "auth tree exceeds budget")
            return result(null)
        }
        if (indexEntry == null) {
            if (snapshot.tree.entries.any { it.path.startsWith(AUTH_GIT_PREFIX) }) {
                errors += AuthGitIsolatedError(AUTH_GIT_INDEX_PATH, "legacy auth layout has no index")
            }
            return result(null)
        }
        if (cursor.indexOid != indexEntry.sha) {
            cursor.indexOid = indexEntry.sha
            cursor.visited.clear()
            cursor.failures.clear()
        }
        val index = round.indexes[indexEntry.sha] ?: run {
            if ((indexEntry.size ?: 0) > AUTH_GIT_MAX_INDEX_BYTES) {
                errors += AuthGitIsolatedError(AUTH_GIT_INDEX_PATH, "auth index exceeds byte limit")
                return result(null)
            }
            val cap = minOf(AUTH_GIT_MAX_INDEX_BYTES, round.remainingBytes)
            if (cap <= 0 || (indexEntry.size ?: 0) > cap) return result(null, true)
            val raw = try {
                transport.readAuthBlob(repository, indexEntry.sha, cap)
            } catch (_: SyncHttpBodyLimitExceeded) {
                round.remainingBytes -= cap
                errors += AuthGitIsolatedError(AUTH_GIT_INDEX_PATH, "auth index exceeds byte limit")
                return result(null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: SyncHttpException) {
                throw error
            } catch (error: IOException) {
                throw error
            } catch (error: Exception) {
                round.remainingBytes -= cap
                errors += AuthGitIsolatedError(AUTH_GIT_INDEX_PATH, "invalid auth index Git object")
                return result(null)
            }
            round.remainingBytes -= raw.size
            try {
                decryptIndex(material, AuthSessionCryptoCodec.deriveSubkeys(material).encryptionKey, raw)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                errors += AuthGitIsolatedError(AUTH_GIT_INDEX_PATH, error.message ?: "invalid auth index")
                return result(null)
            }.also { round.indexes[indexEntry.sha] = it }
        }
        val byPath = snapshot.tree.entries.associateBy { it.path }
        val indexedPaths = index.scopes.flatMap { (scope, value) ->
            (value.headRecordIds + value.revokeRecordIds).distinct().map { headBlobPath(scope, it) }
        }.toSet()
        // Unindexed files are never downloaded or removed merely because they resemble a head.
        snapshot.tree.entries.filter {
            it.path.startsWith(AUTH_GIT_PREFIX) && it.path != AUTH_GIT_INDEX_PATH &&
                it.path !in indexedPaths
        }.forEach {
            errors += AuthGitIsolatedError(it.path, "unindexed auth entry preserved")
        }
        for (path in indexedPaths.sorted()) {
            val match = headPathRegex.matchEntire(path) ?: continue
            val opaque = match.groupValues[1]
            if (index.scopes[opaque]?.let(::scopeBudgetExceeded) == true) continue
            if (allowedScopeIds != null && opaque !in allowedScopeIds) continue
            val entry = byPath[path]
            if (entry == null) {
                errors += AuthGitIsolatedError(path, "indexed auth blob missing")
                continue
            }
            val identity = "$path:${entry.sha}"
            cursor.failures[identity]?.let { errors += it }
            if (identity in cursor.visited || entry.sha in knownBlobOids ||
                isKnownBlob(opaque, match.groupValues[2], entry.sha)
            ) {
                continue
            }
            if ((entry.size ?: 0) > AUTH_MAX_RECORD_BYTES) {
                cursor.visited += identity
                errors += AuthGitIsolatedError(path, "auth record exceeds byte limit")
                continue
            }
            val cap = minOf(AUTH_MAX_RECORD_BYTES, round.remainingBytes)
            val reservation = entry.size?.toInt()?.coerceAtLeast(0) ?: AUTH_MAX_RECORD_BYTES
            if (cap < reservation || (opaque !in round.scopes && round.scopes.size >= AUTH_GIT_MAX_ROUND_SCOPES)) {
                return result(index, true)
            }
            round.scopes += opaque
            val raw = try {
                transport.readAuthBlob(repository, entry.sha, cap)
            } catch (_: SyncHttpBodyLimitExceeded) {
                round.remainingBytes -= cap
                cursor.visited += identity
                errors += AuthGitIsolatedError(path, "auth record exceeds streaming byte limit")
                continue
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: SyncHttpException) {
                throw error
            } catch (error: IOException) {
                throw error
            } catch (error: Exception) {
                round.remainingBytes -= cap
                cursor.visited += identity
                errors += AuthGitIsolatedError(path, "invalid auth Git blob")
                continue
            }
            round.remainingBytes -= raw.size
            try {
                val scopeIndex = index.scopes.getValue(opaque)
                scopeIndex.wireSha256ByRecord[match.groupValues[2]]?.let { expected ->
                    require(raw.toByteString().sha256().hex() == expected) { "auth index wire digest mismatch" }
                }
                val envelope = AuthSessionCryptoCodec.decodeWireEnvelope(raw)
                require(envelope.opaqueScopeId == opaque && envelope.recordId == match.groupValues[2]) {
                    "auth blob path does not match authenticated envelope"
                }
                val record = AuthSessionCryptoCodec.decrypt(aeadEngine, material, envelope)
                require(
                    scopeIndex.parentRefsByRecord[record.recordId]?.let { it == record.parentRefs } != false &&
                        scopeIndex.recordEpochs[record.recordId]?.let { it == record.loginEpoch } != false,
                ) {
                    "auth index causal binding mismatch"
                }
                records += AuthGitReceivedRecord(path, opaque, record.recordId, raw, record)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                cursor.visited += identity
                errors += AuthGitIsolatedError(path, error.message ?: "invalid auth record")
            }
        }
        return result(index)
    }

    fun acknowledge(result: AuthGitReceiveResult) = receiveCursor.acknowledge(result.indexOid, result.records)

    private fun validateTree(snapshot: SyncSnapshot) {
        require(snapshot.tree.entries.size <= AUTH_GIT_MAX_TOTAL_TREE_FILES) { "total tree file budget exceeded" }
        val auth = snapshot.tree.entries.filter { it.path.startsWith(AUTH_GIT_PREFIX) }
        require(auth.size <= AUTH_GIT_MAX_FILES) { "auth tree file budget exceeded" }
        require(
            auth.sumOf {
                (it.size ?: 0L).coerceAtMost(
                    AUTH_GIT_MAX_FILES.toLong() * AUTH_MAX_RECORD_BYTES + AUTH_GIT_MAX_INDEX_BYTES + 1,
                )
            } <=
                AUTH_GIT_MAX_FILES.toLong() * AUTH_MAX_RECORD_BYTES + AUTH_GIT_MAX_INDEX_BYTES,
        ) {
            "auth tree byte budget exceeded"
        }
        require(auth.map { it.path }.distinct().size == auth.size) { "duplicate auth tree paths" }
        require(auth.all { it.type == "blob" && it.size?.let { size -> size >= 0 } != false }) {
            "invalid auth tree entry"
        }
    }

    private fun activeTargetsPresent(
        snapshot: SyncSnapshot,
        index: AuthRemoteIndex,
        records: List<AuthGitPublishRecord>,
    ): Boolean = records.all { item ->
        val scope = index.scopes.getValue(item.record.opaqueScopeId)
        if (item.record.recordId !in scope.headRecordIds && item.record.recordId !in scope.revokeRecordIds) {
            true
        } else {
            snapshot.tree.entries.firstOrNull {
                it.path == headBlobPath(item.record.opaqueScopeId, item.record.recordId)
            }
                ?.let { gitBlobOid(item.wireEnvelope, it.sha.length) == it.sha } == true
        }
    }

    private suspend fun readExistingIndexForMerge(
        repository: SyncRepository,
        material: SyncSpaceMaterial,
        encryptionKey: mihon.domain.sync.crypto.SyncSecret,
        snapshot: SyncSnapshot,
    ): AuthRemoteIndex {
        val entry = snapshot.tree.entries.firstOrNull { it.path == AUTH_GIT_INDEX_PATH } ?: return AuthRemoteIndex()
        require(entry.size?.let { it <= AUTH_GIT_MAX_INDEX_BYTES } != false) { "auth index exceeds limit" }
        val raw = transport.readAuthBlob(repository, entry.sha, AUTH_GIT_MAX_INDEX_BYTES)
        val index = decryptIndex(material, encryptionKey, raw)
        if (index.formatVersion == 2) return index
        // An old index is useful for bounded reception, but cannot authorize destructive merge
        // until every referenced record has been authenticated and supplies causal evidence.
        var remaining = AUTH_GIT_MAX_ROUND_BYTES - raw.size
        val upgraded = index.scopes.toMutableMap()
        for ((opaque, scope) in index.scopes) {
            require(index.scopes.size <= AUTH_GIT_MAX_ROUND_SCOPES) { "legacy index upgrade requires smaller round" }
            val items = mutableListOf<AuthGitPublishRecord>()
            for (id in scope.headRecordIds) {
                val path = headBlobPath(opaque, id)
                val blob = snapshot.tree.entries.singleOrNull { it.path == path }
                    ?: error("legacy index references missing blob")
                val cap = minOf(AUTH_MAX_RECORD_BYTES, remaining)
                require(cap > 0 && (blob.size ?: AUTH_MAX_RECORD_BYTES.toLong()) <= cap) {
                    "legacy index upgrade budget exceeded"
                }
                val bytes = transport.readAuthBlob(repository, blob.sha, cap)
                remaining -= bytes.size
                val record = AuthSessionCryptoCodec.decrypt(
                    aeadEngine,
                    material,
                    AuthSessionCryptoCodec.decodeWireEnvelope(bytes),
                )
                require(record.opaqueScopeId == opaque && record.recordId == id) { "legacy index binding mismatch" }
                items += AuthGitPublishRecord(record, bytes, scope)
            }
            upgraded[opaque] = mergeIndex(AuthRemoteIndex(), items).scopes[opaque] ?: scope
        }
        return index.copy(scopes = upgraded, formatVersion = 2)
    }

    private fun mergeIndex(existing: AuthRemoteIndex, records: List<AuthGitPublishRecord>): AuthRemoteIndex {
        val merged = existing.scopes.toMutableMap()
        records.forEach { item ->
            val record = item.record
            val opaque = record.opaqueScopeId
            val prev = merged[opaque] ?: AuthRemoteScopeIndex()
            val incoming = item.scopeIndex
            val wireHashes = prev.wireSha256ByRecord.toMutableMap()
            val wireHash = item.wireEnvelope.toByteString().sha256().hex()
            require(
                wireHashes[record.recordId]?.let {
                    it == wireHash
                } != false,
            ) { "auth record ciphertext equivocation" }
            wireHashes[record.recordId] = wireHash
            val gitOids = prev.gitBlobOidsByRecord + (
                record.recordId to listOfNotNull(
                    gitBlobOid(item.wireEnvelope, 40),
                    gitBlobOid(item.wireEnvelope, 64),
                )
                )
            val parents = prev.parentRefsByRecord.toMutableMap()
            (incoming.parentRefsByRecord + (record.recordId to record.parentRefs)).forEach { (id, refs) ->
                require(parents[id] == null || parents[id] == refs) { "auth parent equivocation" }
                parents[id] = refs
            }
            val epochs = prev.recordEpochs.toMutableMap()
            (incoming.recordEpochs + (record.recordId to record.loginEpoch)).forEach { (id, epoch) ->
                require(epochs[id] == null || epochs[id] == epoch) { "auth epoch equivocation" }
                epochs[id] = epoch
            }
            val revokedParents = prev.revokedParentIds + incoming.revokedParentIds +
                if (record.kind == AuthRecordKind.REVOKE) record.parentRefs else emptyList()
            val revoked = (
                prev.revokedEpochs + incoming.revokedEpochs + record.revokedEpochs +
                    revokedParents.mapNotNull(epochs::get)
                ).filter { it.isNotBlank() }.toSet()
            val dominated = parents.values.flatten().toSet()
            val heads = (
                prev.headRecordIds + incoming.headRecordIds +
                    if (record.kind == AuthRecordKind.SESSION) listOf(record.recordId) else emptyList()
                ).toSet()
                .filter { it !in dominated && epochs[it] !in revoked }
            val revokes = (
                prev.revokeRecordIds + incoming.revokeRecordIds +
                    if (record.kind == AuthRecordKind.REVOKE) listOf(record.recordId) else emptyList()
                ).toSet() - dominated
            val actors = prev.actorWatermarks.toMutableMap()
            (incoming.actorWatermarks + (record.actorId to record.seq)).forEach { (actor, seq) ->
                actors[actor] = maxOf(actors[actor] ?: 0, seq)
            }
            merged[opaque] = AuthRemoteScopeIndex(
                headRecordIds = heads.sorted(), revokedEpochs = revoked.sorted(),
                scopeRevocationWatermark = maxOf(
                    prev.scopeRevocationWatermark,
                    incoming.scopeRevocationWatermark,
                    record.revocationWatermark,
                ),
                actorWatermarks = actors.toSortedMap(), adapterVersion = incoming.adapterVersion,
                parentRefsByRecord = parents.toSortedMap(), recordEpochs = epochs.toSortedMap(),
                revokeRecordIds = revokes.sorted(), revokedParentIds = revokedParents,
                wireSha256ByRecord = wireHashes.toSortedMap(), gitBlobOidsByRecord = gitOids.toSortedMap(),
            )
        }
        val result = AuthRemoteIndex(scopes = merged, formatVersion = 2)
        validateIndex(result)
        records.map { it.record.opaqueScopeId }.distinct().forEach {
            if (scopeBudgetExceeded(
                    result.scopes.getValue(it),
                )
            ) {
                throw AuthGitBudgetExceeded("auth scope causal budget exceeded")
            }
        }
        return result
    }

    private fun scopeBudgetExceeded(scope: AuthRemoteScopeIndex): Boolean =
        scope.headRecordIds.distinct().size != scope.headRecordIds.size ||
            scope.headRecordIds.size > AUTH_MAX_CONFLICT_HEADS ||
            scope.headRecordIds.size + scope.revokeRecordIds.size > AUTH_MAX_PARENT_REFS ||
            scope.revokedEpochs.size > AUTH_MAX_REVOKED_EPOCHS || scope.actorWatermarks.size > 256 ||
            scope.parentRefsByRecord.size > AUTH_MAX_CAUSAL_RECORDS ||
            scope.parentRefsByRecord.values.sumOf { it.size } > AUTH_MAX_CAUSAL_PARENT_REFERENCES ||
            scope.parentRefsByRecord.values.any { it.size > AUTH_MAX_PARENT_REFS } ||
            scope.recordEpochs.size > AUTH_MAX_CAUSAL_RECORDS ||
            scope.revokedParentIds.size > AUTH_MAX_CAUSAL_PARENT_REFERENCES ||
            scope.wireSha256ByRecord.size > AUTH_MAX_CAUSAL_RECORDS ||
            scope.gitBlobOidsByRecord.size > AUTH_MAX_CAUSAL_RECORDS

    private fun validateIndex(index: AuthRemoteIndex) {
        require(index.authVersion == AUTH_PROTOCOL_VERSION && index.formatVersion in 1..2) {
            "unsupported auth index version"
        }
        require(index.scopes.size <= AUTH_GIT_MAX_FILES) { "auth index scope budget exceeded" }
        index.scopes.forEach { (opaque, scope) ->
            require(Regex("[0-9a-f]{64}").matches(opaque)) { "invalid opaque scope id" }
            val active = scope.headRecordIds + scope.revokeRecordIds
            require(
                scope.wireSha256ByRecord.values.all { Regex("[0-9a-f]{64}").matches(it) } &&
                    scope.gitBlobOidsByRecord.values.all { oids ->
                        oids.size <= 2 &&
                            oids.all { Regex("(?:[0-9a-f]{40}|[0-9a-f]{64})").matches(it) }
                    },
            ) {
                "invalid auth content proof"
            }
            require(active.all { headPathRegex.matches(headBlobPath(opaque, it)) }) { "invalid auth record id" }
            if (scopeBudgetExceeded(scope)) return@forEach
            scope.parentRefsByRecord.forEach { (id, refs) ->
                val visited = mutableSetOf<String>()
                val pending = ArrayDeque(refs)
                while (pending.isNotEmpty()) {
                    val parent = pending.removeLast()
                    require(parent != id) { "auth index causal cycle" }
                    if (visited.add(parent)) pending.addAll(scope.parentRefsByRecord[parent].orEmpty())
                }
            }
        }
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
        validateIndex(parsed)
        return parsed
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
