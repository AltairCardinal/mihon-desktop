package eu.kanade.tachiyomi.network

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory [CookieJar] for the desktop OkHttp client.
 *
 * When [storageFile] is provided, cookies are persisted to disk as JSON and
 * restored on construction.  Session-only cookies (no explicit expiry) and
 * already-expired cookies are never persisted.
 *
 * Thread-safety: reads and mutations share one lock so a complete login
 * session cannot be observed or persisted partially.
 */
class DesktopCookieJar(
    private val storageFile: File? = null,
    private val persistenceReplace: (source: Path, target: Path) -> Unit = { source, target ->
        Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    },
) : CookieJar, CookieApplyStore {
    private var rollbackReplace: (Path, Path) -> Unit = { source, target ->
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (
            _: AtomicMoveNotSupportedException,
        ) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    internal constructor(file: File, replaceCookieFile: (Path, Path) -> Unit, restoreCookieFile: (Path, Path) -> Unit) :
        this(file, replaceCookieFile) {
        rollbackReplace = restoreCookieFile
    }

    private val cookieStore = ConcurrentHashMap<String, MutableMap<CookieIdentity, Cookie>>()
    private val mutationLock = Any()
    val localChanges = LocalCookieChanges()

    inner class BrowserChanges internal constructor(private val authorization: LocalCookieChanges.Authorization) {
        fun committed(base: CookieSnapshot, web: CookieSnapshot, applied: CookieSnapshot) {
            if (authorization.byObserver.isEmpty() || base.scope != web.scope || base.scope != applied.scope) return
            val before = base.cookies.associateBy(SessionCookie::key)
            val after = applied.cookies.associateBy(SessionCookie::key)
            val changed = web.cookies.asSequence()
                .filter { cookie ->
                    cookie.expiresAt != null && localChanges.watches(cookie.key) &&
                        before[cookie.key] != cookie && after[cookie.key] == cookie
                }
                .mapTo(mutableSetOf(), SessionCookie::key)
            localChanges.record(changed, authorization = authorization)
        }
    }

    fun observeBrowserChanges(): BrowserChanges = BrowserChanges(localChanges.authorization())
    private val incarnation = UUID.randomUUID().toString()

    private val cookieAttributes = mutableMapOf<CookieIdentity, CookieAttributes>()
    private val mutationTokens = mutableMapOf<CookieIdentity, Any>()
    private var revision = 0L
    private var clearSequence = 0L
    private var globalClearGeneration = 0L
    private val domainClearGenerations = mutableMapOf<String, Long>()
    private var lastOrigin = CookieMutationOrigin.LegacySession
    private val applyStatus = MutableStateFlow<CookieApplyStatus>(CookieApplyStatus.Ready)
    override val status = applyStatus.asStateFlow()
    private val applyJournal = storageFile?.let {
        DesktopCookieApplyJournal(File(it.absoluteFile.parentFile, "${it.name}.apply-journal"))
    }
    private var applyReceipt: CookieApplyReceipt? = null
    private var preparedApply: PreparedApply? = null
    private var rollbackUncertain = false
    private class AuthoritySyncFailure : IOException("Cookie authority synchronization failed")

    private data class PreparedApply(
        val record: CookieApplyRecord,
        val expectedRevision: Long,
        val expectedEpoch: String,
        val cookies: List<SessionCookie>,
        val clearHosts: Set<String>? = null,
        val expectedScope: CookieScope = record.scope,
    )
    private data class Authority(
        val store: PersistedCookieStore,
        val restored: List<Triple<String, Cookie, CookieAttributes>>,
    )

    override fun prepare(
        operationId: String,
        projectionId: String?,
        base: CookieSnapshot,
        web: CookieSnapshot,
    ): CookieApplyPrepareResult = prepareCookieApply(operationId, projectionId, base, web, null)

    override fun prepareWithMaterial(
        operationId: String,
        projectionId: String?,
        base: CookieSnapshot,
        web: CookieSnapshot,
        materialParticipantId: String,
    ): CookieApplyPrepareResult = prepareCookieApply(operationId, projectionId, base, web, materialParticipantId)

    private fun prepareCookieApply(
        operationId: String,
        projectionId: String?,
        base: CookieSnapshot,
        web: CookieSnapshot,
        materialParticipantId: String?,
    ): CookieApplyPrepareResult = synchronized(
        mutationLock,
    ) {
        val journal = applyJournal ?: return@synchronized CookieApplyPrepareResult.StorageFailure
        journal.preflight(
            makeRecord(operationId, projectionId, base.scope, base.cookies + web.cookies, materialParticipantId),
        )?.let {
            return@synchronized CookieApplyPrepareResult.Rejected(it)
        }
        try {
            journal.locked { access ->
                refreshGate(access)
                synchronizeClearAuthority()
                if (applyStatus.value is CookieApplyStatus.RepairRequired) {
                    return@locked CookieApplyPrepareResult.RepairRequired
                }
                if (applyStatus.value != CookieApplyStatus.Ready) return@locked CookieApplyPrepareResult.Busy
                if (materialParticipantId != null &&
                    readAuthority()?.store?.applyReceipt?.record?.operationId == operationId
                ) {
                    return@locked CookieApplyPrepareResult.Rejected(CookieRejection.InvalidSnapshot)
                }
                val current = snapshotLocked(base.scope)
                val merged = when (
                    val result = SourceSessionMerge.reconcile(
                        base,
                        web,
                        current,
                        System.currentTimeMillis(),
                    )
                ) {
                    is CookieMergeResult.Merged -> result
                    is CookieMergeResult.Conflict -> return@locked CookieApplyPrepareResult.Conflict(result.keys)
                    is CookieMergeResult.Rejected -> return@locked CookieApplyPrepareResult.Rejected(result.reason)
                }
                val proposedRecord = makeRecord(
                    operationId,
                    projectionId,
                    current.scope,
                    current.cookies + merged.cookies,
                    materialParticipantId,
                )
                journal.preflight(proposedRecord)?.let { return@locked CookieApplyPrepareResult.Rejected(it) }
                val record = journal.verified(proposedRecord)
                ensureAuthority()
                preparedApply = PreparedApply(record, merged.expectedRevision, merged.epoch, merged.cookies.toList())
                if (!access.compareAndSet(null, record)) {
                    preparedApply = null
                    refreshGate(access)
                    return@locked CookieApplyPrepareResult.Busy
                }
                applyStatus.value = CookieApplyStatus.Blocked(record)
                CookieApplyPrepareResult.Prepared(record)
            }
        } catch (_: AuthoritySyncFailure) {
            preparedApply = null
            applyStatus.value = CookieApplyStatus.Ready
            CookieApplyPrepareResult.StorageFailure
        } catch (_: Exception) {
            applyStatus.value = CookieApplyStatus.RepairRequired(null)
            CookieApplyPrepareResult.RepairRequired
        }
    }

    override fun prepareClear(
        operationId: String,
        projectionId: String,
        scope: CookieScope,
        expectedRevision: Long,
        expectedEpoch: String,
        nativeDomains: Set<CookieApplyDomain>,
    ): CookieApplyPrepareResult = prepareCookieClear(
        operationId,
        projectionId,
        scope,
        expectedRevision,
        expectedEpoch,
        nativeDomains,
        null,
    )

    override fun prepareClearWithMaterial(
        operationId: String,
        projectionId: String,
        scope: CookieScope,
        expectedRevision: Long,
        expectedEpoch: String,
        nativeDomains: Set<CookieApplyDomain>,
        materialParticipantId: String,
    ): CookieApplyPrepareResult = prepareCookieClear(
        operationId,
        projectionId,
        scope,
        expectedRevision,
        expectedEpoch,
        nativeDomains,
        materialParticipantId,
    )

    private fun prepareCookieClear(
        operationId: String,
        projectionId: String,
        scope: CookieScope,
        expectedRevision: Long,
        expectedEpoch: String,
        nativeDomains: Set<CookieApplyDomain>,
        materialParticipantId: String?,
    ): CookieApplyPrepareResult = synchronized(mutationLock) {
        val journal = applyJournal ?: return@synchronized CookieApplyPrepareResult.StorageFailure
        val frozenScope = scope.copy(allowedHosts = scope.allowedHosts.toSet())
        val observed = nativeDomains.toSet()
        val preflight = makeRecord(operationId, projectionId, frozenScope, emptyList(), materialParticipantId)
        journal.preflight(preflight)?.let { return@synchronized CookieApplyPrepareResult.Rejected(it) }
        if (observed.size > 256) return@synchronized CookieApplyPrepareResult.Rejected(CookieRejection.BudgetExceeded)
        if (observed.any {
                it.includeSubdomains &&
                    runCatching {
                        HttpUrl.Builder().scheme("https").host(it.canonicalDomain).build().topPrivateDomain()
                    }.getOrNull() ==
                    null
            }
        ) {
            return@synchronized CookieApplyPrepareResult.Rejected(CookieRejection.InvalidCookie)
        }
        if (observed.any { domain ->
                SourceSessionMerge.canonicalCookieDomain(domain.canonicalDomain) != domain.canonicalDomain ||
                    !frozenScope.allowedHosts.any { host ->
                        domain.canonicalDomain == host || domain.canonicalDomain.endsWith(".$host") ||
                            (domain.includeSubdomains && host.endsWith(".${domain.canonicalDomain}"))
                    }
            }
        ) {
            return@synchronized CookieApplyPrepareResult.Rejected(CookieRejection.InvalidSnapshot)
        }
        try {
            journal.locked { access ->
                refreshGate(access)
                synchronizeClearAuthority()
                if (applyStatus.value is CookieApplyStatus.RepairRequired) {
                    return@locked CookieApplyPrepareResult.RepairRequired
                }
                if (applyStatus.value != CookieApplyStatus.Ready) return@locked CookieApplyPrepareResult.Busy
                if (materialParticipantId != null &&
                    readAuthority()?.store?.applyReceipt?.record?.operationId == operationId
                ) {
                    return@locked CookieApplyPrepareResult.Rejected(CookieRejection.InvalidSnapshot)
                }
                val current = snapshotLocked(frozenScope)
                SourceSessionMerge.validate(current)?.let { return@locked CookieApplyPrepareResult.Rejected(it) }
                if (current.revision != expectedRevision || current.epoch != expectedEpoch) {
                    return@locked CookieApplyPrepareResult.Rejected(
                        if (current.epoch !=
                            expectedEpoch
                        ) {
                            CookieRejection.EpochMismatch
                        } else {
                            CookieRejection.RevisionMismatch
                        },
                    )
                }
                val removed = cookieStore.values.flatMap {
                    it.values
                }.filter { it.matchesClear(frozenScope.allowedHosts) }
                val domains = observed + removed.map { CookieApplyDomain(it.domain, !it.hostOnly) }
                val projectionHosts = frozenScope.allowedHosts + domains.map { it.canonicalDomain }.filter { domain ->
                    frozenScope.allowedHosts.any { domain.endsWith(".$it") }
                }
                val record = CookieApplyRecord(
                    operationId,
                    frozenScope.copy(allowedHosts = projectionHosts),
                    domains + frozenScope.allowedHosts.map { CookieApplyDomain(it, true) },
                    CookieApplyPhase.Prepared,
                    projectionId,
                    materialParticipantId = materialParticipantId,
                )
                journal.preflight(record)?.let { return@locked CookieApplyPrepareResult.Rejected(it) }
                journal.verified(record)
                ensureAuthority()
                preparedApply =
                    PreparedApply(
                        record,
                        expectedRevision,
                        expectedEpoch,
                        emptyList(),
                        frozenScope.allowedHosts,
                        frozenScope,
                    )
                if (!access.compareAndSet(null, record)) {
                    preparedApply = null
                    refreshGate(access)
                    return@locked CookieApplyPrepareResult.Busy
                }
                applyStatus.value = CookieApplyStatus.Blocked(record)
                CookieApplyPrepareResult.Prepared(record)
            }
        } catch (_: AuthoritySyncFailure) {
            preparedApply = null
            applyStatus.value = CookieApplyStatus.Ready
            CookieApplyPrepareResult.StorageFailure
        } catch (_: Exception) {
            applyStatus.value = CookieApplyStatus.RepairRequired(null)
            CookieApplyPrepareResult.RepairRequired
        }
    }

    override fun commit(record: CookieApplyRecord): CookieApplyCommitResult = synchronized(mutationLock) {
        val journal = applyJournal ?: return@synchronized CookieApplyCommitResult.RepairRequired
        try {
            journal.locked { access ->
                val prepared =
                    preparedApply?.takeIf { it.record == record } ?: return@locked CookieApplyCommitResult.Stale
                val marker = access.read()
                if (marker?.operationId != record.operationId) return@locked CookieApplyCommitResult.Stale
                val current = snapshotLocked(prepared.expectedScope)
                if (current.revision != prepared.expectedRevision ||
                    current.epoch != prepared.expectedEpoch
                ) {
                    return@locked CookieApplyCommitResult.Stale
                }
                if (prepared.clearHosts == null) {
                    SourceSessionMerge.validateImport(current, current.copy(cookies = prepared.cookies))?.let {
                        return@locked CookieApplyCommitResult.Rejected(it)
                    }
                }
                try {
                    transactionCore(
                        if (prepared.clearHosts ==
                            null
                        ) {
                            CookieMutationOrigin.Browser
                        } else {
                            CookieMutationOrigin.Clear
                        },
                        record,
                        record.projectionId != null || record.materialParticipantId != null,
                    ) {
                        if (prepared.clearHosts !=
                            null
                        ) {
                            clearDomainsLocked(
                                prepared.clearHosts,
                                record.domains.mapTo(linkedSetOf()) {
                                    it.canonicalDomain
                                },
                            )
                        } else {
                            replaceScope(record.scope, prepared.cookies)
                        }
                    }
                    val committed = checkNotNull(applyReceipt).record
                    applyStatus.value = CookieApplyStatus.Blocked(committed)
                    CookieApplyCommitResult.Committed(committed)
                } catch (_: Exception) {
                    if (rollbackUncertain) {
                        applyStatus.value = CookieApplyStatus.RepairRequired(record)
                        CookieApplyCommitResult.RepairRequired
                    } else {
                        applyStatus.value = CookieApplyStatus.Blocked(record)
                        CookieApplyCommitResult.StorageFailure
                    }
                }
            }
        } catch (_: Exception) {
            applyStatus.value = CookieApplyStatus.RepairRequired(record)
            CookieApplyCommitResult.RepairRequired
        }
    }

    override fun inspect(operationId: String?): CookieApplyInspection = synchronized(mutationLock) {
        val journal = applyJournal ?: return@synchronized CookieApplyInspection.RepairRequired(null)
        try {
            journal.locked { access ->
                val marker = access.read()
                val authority = readAuthority()
                val receipt = authority?.store?.applyReceipt
                val active = marker ?: receipt?.takeIf { it.pending }?.record
                if (active == null) {
                    if (applyStatus.value is CookieApplyStatus.RepairRequired) {
                        return@locked CookieApplyInspection.RepairRequired(
                            null,
                        )
                    }
                    applyStatus.value = CookieApplyStatus.Ready
                    return@locked CookieApplyInspection.Empty
                }
                if (authority == null ||
                    (
                        receipt?.pending == true && (
                            receipt.record.operationId != active.operationId ||
                                receipt.record.materialParticipantId != active.materialParticipantId
                            )
                        )
                ) {
                    applyStatus.value = CookieApplyStatus.RepairRequired(null)
                    return@locked CookieApplyInspection.RepairRequired(null)
                }
                if (receipt?.record?.operationId == active.operationId &&
                    (active.materialParticipantId != null || receipt.record.materialParticipantId != null) &&
                    (
                        receipt.record.materialParticipantId != active.materialParticipantId ||
                            receipt.record.scope != active.scope || receipt.record.projectionId != active.projectionId
                        )
                ) {
                    applyStatus.value = CookieApplyStatus.RepairRequired(active)
                    return@locked CookieApplyInspection.RepairRequired(active)
                }
                if (operationId != null &&
                    active.operationId != operationId
                ) {
                    return@locked CookieApplyInspection.RepairRequired(active)
                }
                val owned = preparedApply?.takeIf { it.record.operationId == active.operationId }
                val diskScope = authority.restored.filter { it.second.inScope(active.scope) }
                    .map { it.second.toSessionCookie().withAttributes(it.third) }.toSet()
                val liveScope = snapshotLocked(active.scope).cookies.filter { it.expiresAt != null }.toSet()
                val initialCommitProof =
                    rollbackUncertain && owned != null && receipt != null &&
                        receipt.record.operationId == active.operationId &&
                        receipt.record.committedRevision == owned.expectedRevision + 1 &&
                        authority.store.revision == receipt.record.committedRevision
                if (owned != null &&
                    ((rollbackUncertain && !initialCommitProof) || (!rollbackUncertain && diskScope != liveScope))
                ) {
                    applyStatus.value = CookieApplyStatus.RepairRequired(active)
                    return@locked CookieApplyInspection.RepairRequired(active)
                }
                val sessions = if (owned != null && !rollbackUncertain && diskScope == liveScope) {
                    sessionEntries()
                } else {
                    val unrelated = sessionEntries().filterNot { it.second.inScope(active.scope) }
                    val newSessions = if (initialCommitProof) {
                        owned!!.cookies.filter {
                            it.expiresAt == null
                        }.map {
                            Triple(
                                it.canonicalDomain,
                                it.toOkHttpCookie(),
                                CookieAttributes(it.sameSite, it.partitionKnowledge),
                            )
                        }
                    } else {
                        emptyList()
                    }
                    unrelated + newSessions
                }
                publishAuthority(authority, sessions)
                val committed = receipt?.record?.operationId == active.operationId
                val effective = if (committed) {
                    receipt!!.record.copy(
                        domains = receipt.record.domains + active.domains,
                    )
                } else {
                    active
                }
                applyStatus.value = CookieApplyStatus.Blocked(effective)
                CookieApplyInspection.Target(effective, snapshotLocked(effective.scope), committed)
            }
        } catch (_: Exception) {
            applyStatus.value = CookieApplyStatus.RepairRequired(null)
            CookieApplyInspection.RepairRequired(null)
        }
    }

    override fun finish(record: CookieApplyRecord, target: CookieSnapshot): Boolean = synchronized(mutationLock) {
        val journal = applyJournal ?: return@synchronized false
        try {
            journal.locked { access ->
                val marker = access.read()
                val authority = readAuthority() ?: return@locked false
                if (marker != null && marker.operationId != record.operationId) return@locked false
                val receipt = authority.store.applyReceipt
                if (receipt?.pending == true &&
                    (
                        receipt.record.operationId != record.operationId ||
                            receipt.record.materialParticipantId != record.materialParticipantId
                        )
                ) {
                    return@locked false
                }
                val active = marker ?: receipt?.takeIf { it.pending }?.record ?: return@locked false
                if (active.scope != record.scope || active.projectionId != record.projectionId ||
                    active.materialParticipantId != record.materialParticipantId ||
                    target.scope != active.scope ||
                    !record.domains.containsAll(active.domains)
                ) {
                    return@locked false
                }
                val current = snapshotLocked(record.scope)
                if (current.revision != target.revision || current.epoch != target.epoch ||
                    authority.store.revision != target.revision ||
                    current.cookies != target.cookies
                ) {
                    return@locked false
                }
                val durableCookies = authority.restored.filter { it.second.inScope(record.scope) }
                    .map { it.second.toSessionCookie().withAttributes(it.third) }.toSet()
                if (durableCookies != target.cookies.filter { it.expiresAt != null }.toSet()) return@locked false
                if (receipt?.pending == true) {
                    applyReceipt =
                        receipt.copy(
                            record = receipt.record.copy(
                                domains =
                                receipt.record.domains + (marker?.domains ?: emptySet()),
                            ),
                            pending = false,
                        )
                    try {
                        persistToDiskOrThrow()
                    } catch (_: Exception) {
                        if (readAuthority()?.store?.applyReceipt != applyReceipt) {
                            applyReceipt = receipt
                            applyStatus.value = CookieApplyStatus.RepairRequired(record)
                            return@locked false
                        }
                    }
                }
                if (marker != null && !access.compareAndSet(marker, null)) return@locked false
                preparedApply = null
                rollbackUncertain = false
                applyStatus.value = CookieApplyStatus.Ready
                true
            }
        } catch (_: Exception) {
            applyStatus.value = CookieApplyStatus.RepairRequired(record)
            false
        }
    }

    override fun repair(record: CookieApplyRecord?) = synchronized(mutationLock) {
        applyStatus.value = CookieApplyStatus.RepairRequired(record)
        if (record != null) {
            runCatching {
                applyJournal?.locked { access ->
                    val marker = access.read()
                    if (marker == null ||
                        marker.operationId == record.operationId
                    ) {
                        access.compareAndSet(marker, record.copy(phase = CookieApplyPhase.RepairRequired))
                    }
                }
            }
        }
        Unit
    }

    private fun makeRecord(
        id: String,
        projectionId: String?,
        scope: CookieScope,
        cookies: List<SessionCookie>,
        materialParticipantId: String? = null,
    ) = CookieApplyRecord(
        id,
        scope,
        scope.allowedHosts.mapTo(linkedSetOf()) { CookieApplyDomain(it, false) } +
            cookies.map { CookieApplyDomain(it.canonicalDomain, !it.hostOnly) },
        CookieApplyPhase.Prepared,
        projectionId,
        materialParticipantId = materialParticipantId,
    )

    private fun replaceScope(scope: CookieScope, cookies: List<SessionCookie>) {
        val desiredKeys = cookies.mapTo(hashSetOf()) { CookieIdentity.from(it.toOkHttpCookie()) }
        cookieStore.values.forEach { stored ->
            stored.entries.removeIf { it.value.inScope(scope) && it.key !in desiredKeys }
        }
        cookieStore.entries.removeIf { it.value.isEmpty() }
        retainAttributes()
        cookies.forEach { cookie ->
            val identity = CookieIdentity.from(cookie.toOkHttpCookie())
            val previous = cookieStore.values.firstNotNullOfOrNull { it[identity] }
            if (previous?.toSessionCookie() != cookie) {
                putCookie(
                    cookie.canonicalDomain,
                    cookie.toOkHttpCookie(),
                    CookieAttributes(cookie.sameSite, cookie.partitionKnowledge),
                )
            }
        }
    }

    private fun sessionEntries() = cookieStore.flatMap { (bucket, cookies) ->
        cookies.values.filter { !it.persistent }.map {
            Triple(
                bucket,
                it,
                cookieAttributes[CookieIdentity.from(it)]
                    ?: CookieAttributes(SessionCookieSameSite.UNKNOWN, CookiePartitionKnowledge.UNKNOWN),
            )
        }
    }

    private fun ensureAuthority() {
        val existing = readAuthority()
        if (existing?.store == persistedState()) return
        if (existing != null && existing.store.revision > revision) throw AuthoritySyncFailure()
        val before = snapshotStorageFile()
        try {
            persistToDiskOrThrow()
        } catch (error: Exception) {
            try {
                restoreStorageFile(before)
            } catch (_: Exception) {
                throw CookieApplyJournalException()
            }
            throw AuthoritySyncFailure()
        }
        check(readAuthority()?.store == persistedState())
    }

    private fun refreshGate(access: DesktopCookieApplyJournal.Access) {
        val marker = access.read()
        if (marker != null || applyReceipt?.pending == true) {
            val authority = readAuthority() ?: throw CookieApplyJournalException()
            val receipt = authority.store.applyReceipt?.takeIf { it.pending }
            if (marker != null && receipt != null &&
                (
                    marker.operationId != receipt.record.operationId ||
                        marker.materialParticipantId != receipt.record.materialParticipantId
                    )
            ) {
                throw CookieApplyJournalException()
            }
            val record =
                receipt?.record?.copy(domains = receipt.record.domains + (marker?.domains ?: emptySet())) ?: marker
            if (record != null &&
                applyStatus.value !is CookieApplyStatus.RepairRequired
            ) {
                applyStatus.value =
                    CookieApplyStatus.Blocked(record)
            } else if (record == null && applyStatus.value is CookieApplyStatus.Blocked && preparedApply == null) {
                val previous = (applyStatus.value as CookieApplyStatus.Blocked).record
                publishAuthority(authority, sessionEntries().filterNot { it.second.inScope(previous.scope) })
                applyStatus.value = CookieApplyStatus.Ready
            }
        } else if (applyStatus.value is CookieApplyStatus.Blocked && preparedApply == null) {
            readAuthority()?.let {
                publishAuthority(
                    it,
                    sessionEntries().filterNot { entry ->
                        entry.second.inScope((applyStatus.value as CookieApplyStatus.Blocked).record.scope)
                    },
                )
            }
            applyStatus.value = CookieApplyStatus.Ready
        }
    }

    private fun touches(record: CookieApplyRecord, cookie: Cookie): Boolean = record.domains.any { domain ->
        cookie.domain == domain.canonicalDomain ||
            (domain.includeSubdomains && cookie.domain.endsWith(".${domain.canonicalDomain}")) ||
            (!cookie.hostOnly && domain.canonicalDomain.endsWith(".${cookie.domain}"))
    }

    private fun guardForeignAffected(cookies: Collection<Cookie>) {
        val blocked = applyStatus.value as? CookieApplyStatus.Blocked ?: return
        if (preparedApply?.record?.operationId != blocked.record.operationId &&
            cookies.any { touches(blocked.record, it) }
        ) {
            throw IOException("Cookie session recovery is required")
        }
    }

    private fun <T> writeAccess(
        incoming: List<Cookie> = emptyList(),
        targetHosts: Set<String>? = null,
        action: (DesktopCookieApplyJournal.Access?) -> T,
    ): T {
        val journal = applyJournal ?: return action(null)
        try {
            return journal.locked { access ->
                refreshGate(access)
                synchronizeClearAuthority()
                if (applyStatus.value is CookieApplyStatus.RepairRequired) {
                    throw IOException(
                        "Cookie session recovery is required",
                    )
                }
                val blocked = applyStatus.value as? CookieApplyStatus.Blocked
                if (blocked != null) {
                    val foreign = preparedApply?.record?.operationId != blocked.record.operationId
                    val mixed = blocked.record.materialParticipantId != null
                    // An earlier request may deliver Set-Cookie after the mixed operation has closed admission.
                    if ((foreign || mixed) &&
                        (
                            targetHosts == null ||
                                targetHosts.any {
                                    blocked.blocks(HttpUrl.Builder().scheme("https").host(it).build())
                                } ||
                                incoming.any {
                                    touches(blocked.record, it) ||
                                        (mixed && it.inScope(blocked.record.scope))
                                }
                            )
                    ) {
                        throw IOException("Cookie session recovery is required")
                    }
                    if (foreign) {
                        val authority = readAuthority() ?: throw CookieApplyJournalException()
                        val sessions = sessionEntries().filterNot { it.second.inScope(blocked.record.scope) }
                        publishAuthority(authority, sessions)
                        applyStatus.value = blocked
                        return@locked action(access)
                    }
                    val additions = incoming.filter {
                        it.inScope(blocked.record.scope)
                    }.map { CookieApplyDomain(it.domain, !it.hostOnly) }
                    val domains = blocked.record.domains + additions
                    val marker = access.read()
                    if (domains != blocked.record.domains || marker == null) {
                        val expanded = (marker ?: blocked.record).copy(
                            domains = domains,
                            phase = CookieApplyPhase.Prepared,
                            committedRevision = null,
                        )
                        check(journal.preflight(expanded) == null)
                        check(access.compareAndSet(marker, expanded))
                        applyReceipt = applyReceipt?.let { receipt ->
                            if (receipt.record.operationId ==
                                expanded.operationId
                            ) {
                                receipt.copy(record = receipt.record.copy(domains = domains))
                            } else {
                                receipt
                            }
                        }
                        applyStatus.value =
                            CookieApplyStatus.Blocked(applyReceipt?.takeIf { it.pending }?.record ?: expanded)
                    }
                }
                action(access)
            }
        } catch (_: CookieApplyJournalException) {
            applyStatus.value = CookieApplyStatus.RepairRequired(null)
            throw IOException("Cookie session recovery is required")
        } catch (error: IOException) {
            throw error
        } catch (_: Exception) {
            applyStatus.value = CookieApplyStatus.RepairRequired(null)
            throw IOException("Cookie session recovery is required")
        }
    }

    fun snapshot(scope: CookieScope): CookieSnapshot = synchronized(mutationLock) { snapshotLocked(scope) }

    private fun snapshotLocked(scope: CookieScope): CookieSnapshot {
        val immutableScope = scope.copy(
            allowedHosts = scope.allowedHosts.map {
                SourceSessionMerge.canonicalCookieDomain(it)
                    ?: it
            }.toSet(),
        )
        val selected = cookieStore.values.flatMap { it.values }
            .filter { it.expiresAt > System.currentTimeMillis() && it.inScope(immutableScope) }
        val generation = domainClearGenerations.filterKeys { domain ->
            immutableScope.allowedHosts.any { it == domain || it.endsWith(".$domain") || domain.endsWith(".$it") }
        }.values.maxOrNull()?.coerceAtLeast(globalClearGeneration) ?: globalClearGeneration
        return CookieSnapshot(
            immutableScope,
            revision,
            "$incarnation:$generation",
            System.currentTimeMillis(),
            selected.map { it.toSessionCookie() },
            CookieCoverage.FullDomains(immutableScope.allowedHosts + selected.map { it.domain }),
        )
    }

    fun reconcile(
        base: CookieSnapshot,
        web: CookieSnapshot,
        origin: CookieMutationOrigin = CookieMutationOrigin.Browser,
    ): CookieCommitResult = when (
        val result = SourceSessionMerge.reconcile(
            base,
            web,
            snapshot(base.scope),
            System.currentTimeMillis(),
        )
    ) {
        is CookieMergeResult.Merged -> compareAndSet(base.scope, result, origin)
        is CookieMergeResult.Conflict -> CookieCommitResult.Conflict(result.keys)
        is CookieMergeResult.Rejected -> CookieCommitResult.Rejected(result.reason)
    }

    fun compareAndSet(
        scope: CookieScope,
        merged: CookieMergeResult.Merged,
        origin: CookieMutationOrigin = CookieMutationOrigin.Browser,
    ): CookieCommitResult {
        val frozenScope = scope.copy(allowedHosts = scope.allowedHosts.toSet())
        val frozen = merged.copy(cookies = merged.cookies.toList(), delta = CookieDelta(merged.delta.changes.toList()))
        return synchronized(mutationLock) {
            val current = snapshotLocked(frozenScope)
            if (frozen.expectedRevision != revision ||
                frozen.epoch != current.epoch
            ) {
                return@synchronized CookieCommitResult.Stale
            }
            val proposed = current.copy(
                cookies = frozen.cookies,
                coverage = CookieCoverage.FullDomains(
                    current.scope.allowedHosts + current.cookies.map {
                        it.canonicalDomain
                    } +
                        frozen.cookies.map { it.canonicalDomain },
                ),
            )
            SourceSessionMerge.validateImport(current, proposed)?.let {
                return@synchronized CookieCommitResult.Rejected(it)
            }
            try {
                transaction(origin, current.scope, proposed.cookies.map { it.toOkHttpCookie() }) {
                    replaceScope(current.scope, proposed.cookies)
                }
                CookieCommitResult.Committed(snapshotLocked(frozenScope))
            } catch (_: Exception) {
                CookieCommitResult.PersistenceFailure
            }
        }
    }

    /** Preserves raw attribute knowledge and rejects unsupported partitioned headers before mutation. */
    fun receiveSetCookie(
        url: HttpUrl,
        headers: List<String>,
        origin: CookieMutationOrigin = CookieMutationOrigin.Http,
        attributesKnown: Boolean = true,
    ): RawCookieResult {
        if (headers.isEmpty()) return RawCookieResult.Applied(0)
        if (headers.size > CookieLimits().maxCookies ||
            headers.sumOf { it.toByteArray(Charsets.UTF_8).size.toLong() } > CookieLimits().maxTotalBytes
        ) {
            return RawCookieResult.Invalid
        }
        val parsedByKey = linkedMapOf<CookieIdentity, Pair<Cookie, SessionCookieSameSite>>()
        for (header in headers) {
            val attributes = header.split(';').drop(1).map {
                it.substringBefore('=').trim().lowercase() to
                    it.substringAfter('=', "").trim()
            }
            if (attributes.any { it.first == "partitioned" }) return RawCookieResult.NeedsAdapter
            val sameSite = when (attributes.lastOrNull { it.first == "samesite" }?.second?.lowercase()) {
                null -> SessionCookieSameSite.UNSPECIFIED
                "none" -> SessionCookieSameSite.NONE
                "lax" -> SessionCookieSameSite.LAX
                "strict" -> SessionCookieSameSite.STRICT
                else -> return RawCookieResult.NeedsAdapter
            }
            val cookie = Cookie.parse(url, header) ?: return RawCookieResult.Invalid
            parsedByKey[CookieIdentity.from(cookie)] = cookie to sameSite
        }
        val parsed = parsedByKey.values.toList()
        val scope = CookieScope("raw-header", setOf(url.host))
        return synchronized(mutationLock) {
            val current = snapshotLocked(scope)
            val imported = parsed.map { (cookie, sameSite) ->
                cookie.toSessionCookie().copy(
                    sameSite = if (attributesKnown) sameSite else SessionCookieSameSite.UNKNOWN,
                    partitionKnowledge = if (attributesKnown) {
                        CookiePartitionKnowledge.UNPARTITIONED
                    } else {
                        CookiePartitionKnowledge.UNKNOWN
                    },
                    expiresAt = cookie.expiresAt.takeIf {
                        cookie.persistent
                    }?.coerceAtLeast(0),
                )
            }
            val validation = SourceSessionMerge.validate(current.copy(cookies = imported))
            if (validation !=
                null
            ) {
                return@synchronized if (validation ==
                    CookieRejection.NeedsAdapter
                ) {
                    RawCookieResult.NeedsAdapter
                } else {
                    RawCookieResult.Invalid
                }
            }
            try {
                transaction(
                    origin,
                    scope,
                    parsed.map {
                        it.first
                    },
                ) {
                    parsed.forEach { (cookie, sameSite) ->
                        putCookie(
                            url.host,
                            cookie,
                            CookieAttributes(
                                if (attributesKnown) sameSite else SessionCookieSameSite.UNKNOWN,
                                if (attributesKnown) {
                                    CookiePartitionKnowledge.UNPARTITIONED
                                } else {
                                    CookiePartitionKnowledge.UNKNOWN
                                },
                            ),
                        )
                    }
                }
                RawCookieResult.Applied(parsed.size)
            } catch (_: Exception) {
                RawCookieResult.PersistenceFailure
            }
        }
    }

    private fun Cookie.inScope(scope: CookieScope): Boolean = scope.allowedHosts.any {
        it == domain || (!hostOnly && it.endsWith(".$domain"))
    }

    private fun Cookie.toSessionCookie() = SessionCookie(
        name, value, domain, hostOnly, path, expiresAt.takeIf { persistent }, secure, httpOnly,
        cookieAttributes[CookieIdentity.from(this)]?.sameSite ?: SessionCookieSameSite.UNKNOWN,
        partitionKnowledge =
        cookieAttributes[CookieIdentity.from(this)]?.partitionKnowledge ?: CookiePartitionKnowledge.UNKNOWN,
    )

    private fun SessionCookie.withAttributes(attributes: CookieAttributes) = copy(
        sameSite = attributes.sameSite,
        partitionKnowledge = attributes.partitionKnowledge,
    )

    private fun SessionCookie.toOkHttpCookie(): Cookie = Cookie.Builder().name(name).value(value)
        .apply { if (hostOnly) hostOnlyDomain(canonicalDomain) else domain(canonicalDomain) }
        .path(path).apply {
            this@toOkHttpCookie.expiresAt?.let { expiresAt(it) }
            if (secure) secure()
            if (httpOnly) httpOnly()
        }
        .applySessionSameSite(sameSite).build()

    private fun advanceRevision(origin: CookieMutationOrigin) {
        check(revision != Long.MAX_VALUE) { "Cookie revision exhausted" }
        revision++
        lastOrigin = origin
    }

    private fun retainAttributes() {
        val keys = cookieStore.values.flatMap { it.keys }.toSet()
        cookieAttributes.keys.retainAll(keys)
        mutationTokens.keys.retainAll(keys)
    }

    private fun transaction(
        origin: CookieMutationOrigin,
        scope: CookieScope,
        incoming: List<Cookie>,
        action: () -> Unit,
    ) {
        if (storageFile == null) {
            transactionCore(origin, action = action)
            return
        }
        writeAccess(incoming, scope.allowedHosts) { access ->
            checkNotNull(access)
            if (applyStatus.value is CookieApplyStatus.Blocked) {
                if (origin == CookieMutationOrigin.Http || origin == CookieMutationOrigin.NativeAbi ||
                    origin == CookieMutationOrigin.LegacySession
                ) {
                    pendingMutation(origin, action)
                    return@writeAccess
                }
                throw IOException("Cookie session recovery is required")
            }
            val previousStore = snapshotCookieStore()
            val previousAttributes = cookieAttributes.toMap()
            val previousTokens = mutationTokens.toMap()
            val previousRevision = revision
            val previousOrigin = lastOrigin
            val previousReceipt = applyReceipt
            val originalFile = snapshotStorageFile()
            var rollbackFile = originalFile
            var installed: CookieApplyRecord? = null
            try {
                val reference = MessageDigest.getInstance(
                    "SHA-256",
                ).digest(scope.id.toByteArray(Charsets.UTF_8)).joinToString("") {
                    "%02x".format(it)
                }
                val expandedScope = scope.copy(
                    id = "master-$reference",
                    allowedHosts =
                    scope.allowedHosts + incoming.map { it.domain },
                )
                val before = snapshotLocked(expandedScope)
                val record = makeRecord(
                    UUID.randomUUID().toString(),
                    null,
                    before.scope,
                    before.cookies + incoming.map { it.toSessionCookie() },
                )
                check(applyJournal!!.preflight(record) == null)
                ensureAuthority()
                rollbackFile = snapshotStorageFile()
                check(access.compareAndSet(null, record))
                installed = record
                preparedApply =
                    PreparedApply(
                        record,
                        before.revision,
                        before.epoch,
                        before.cookies,
                    )
                applyStatus.value = CookieApplyStatus.Blocked(record)
                transactionCore(origin, record, false, action)
                check(access.compareAndSet(record, null))
                preparedApply = null
                applyStatus.value = CookieApplyStatus.Ready
            } catch (_: Exception) {
                restoreCookieStore(previousStore)
                cookieAttributes.clear()
                cookieAttributes.putAll(previousAttributes)
                mutationTokens.clear()
                mutationTokens.putAll(previousTokens)
                revision = previousRevision
                lastOrigin = previousOrigin
                applyReceipt = previousReceipt
                var restored = runCatching {
                    restoreStorageFile(
                        if (installed ==
                            null
                        ) {
                            originalFile
                        } else {
                            rollbackFile
                        },
                    )
                }.isSuccess
                val cleared = if (restored && installed != null) {
                    runCatching {
                        val current = access.read()
                        current == null ||
                            (current.operationId == installed!!.operationId && access.compareAndSet(current, null))
                    }.getOrDefault(false)
                } else {
                    installed == null
                }
                if (restored && cleared &&
                    originalFile?.existed == false
                ) {
                    restored =
                        runCatching { restoreStorageFile(originalFile) }.isSuccess
                }
                if (restored && cleared) {
                    preparedApply = null
                    rollbackUncertain = false
                    applyStatus.value = CookieApplyStatus.Ready
                } else {
                    applyStatus.value = CookieApplyStatus.RepairRequired(installed)
                }
                throw IOException("Cookie persistence failed")
            }
        }
    }

    private fun transactionCore(
        origin: CookieMutationOrigin,
        record: CookieApplyRecord? = null,
        pending: Boolean = false,
        action: () -> Unit,
    ) {
        val previousStore = snapshotCookieStore()
        val previousAttributes = cookieAttributes.toMap()
        val previousTokens = mutationTokens.toMap()
        val previousRevision = revision
        val previousOrigin = lastOrigin
        val previousReceipt = applyReceipt
        val previousClearSequence = clearSequence
        val previousGlobalClear = globalClearGeneration
        val previousDomainClears = domainClearGenerations.toMap()
        val previousFile = snapshotStorageFile()
        rollbackUncertain = false
        try {
            action()
            if (record != null && preparedApply?.record?.operationId == record.operationId) {
                preparedApply =
                    preparedApply!!.copy(cookies = snapshotLocked(record.scope).cookies)
            }
            advanceRevision(origin)
            if (record !=
                null
            ) {
                applyReceipt =
                    CookieApplyReceipt(
                        record.copy(phase = CookieApplyPhase.NativeApplyPending, committedRevision = revision),
                        pending,
                        preparedApply?.takeIf { it.record.operationId == record.operationId }?.clearHosts,
                        preparedApply?.takeIf {
                            it.record.operationId == record.operationId && it.clearHosts != null
                        }?.let { clearSequence },
                    )
            }
            persistToDiskOrThrow()
        } catch (error: Exception) {
            restoreCookieStore(previousStore)
            cookieAttributes.clear()
            cookieAttributes.putAll(previousAttributes)
            mutationTokens.clear()
            mutationTokens.putAll(previousTokens)
            revision = previousRevision
            lastOrigin = previousOrigin
            applyReceipt = previousReceipt
            clearSequence = previousClearSequence
            globalClearGeneration = previousGlobalClear
            domainClearGenerations.clear()
            domainClearGenerations.putAll(previousDomainClears)
            try {
                restoreStorageFile(previousFile)
            } catch (
                rollbackError: Exception,
            ) {
                rollbackUncertain = true
                error.addSuppressed(rollbackError)
            }
            throw error
        }
    }

    private fun pendingMutation(origin: CookieMutationOrigin, action: () -> Unit) {
        try {
            transactionCore(origin, action = action)
        } catch (_: Exception) {
            if (rollbackUncertain) applyStatus.value = CookieApplyStatus.RepairRequired(null)
            throw IOException("Cookie persistence failed")
        }
    }

    private fun mutateCookies(origin: CookieMutationOrigin, action: () -> Unit) {
        if (applyStatus.value is CookieApplyStatus.Blocked) {
            pendingMutation(origin, action)
        } else {
            action()
            advanceRevision(origin)
            persistToDisk()
        }
    }

    init {
        if (storageFile != null) {
            val observed = runCatching { applyJournal!!.read() }
            loadFromDisk()
            if (observed.isFailure) {
                applyStatus.value = CookieApplyStatus.RepairRequired(null)
            } else if (observed.getOrNull() != null || applyReceipt?.pending == true) {
                try {
                    applyJournal!!.locked { refreshGate(it) }
                } catch (
                    _: Exception,
                ) {
                    applyStatus.value = CookieApplyStatus.RepairRequired(null)
                }
            }
        }
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        synchronized(mutationLock) {
            writeAccess(cookies, setOf(url.host)) {
                if (cookies.isNotEmpty()) {
                    mutateCookies(CookieMutationOrigin.Http) {
                        cookies.forEach { putCookie(url.host, it) }
                    }
                }
            }
        }
    }

    /** The same single value write as the ordinary callback, with opaque identities for later metadata confirmation. */
    internal fun loadForObservation(url: HttpUrl): CookieRequestCookies = synchronized(mutationLock) {
        CookieRequestCookies(loadForRequest(url), "$incarnation:$clearSequence")
    }

    internal fun saveForObservation(
        url: HttpUrl,
        cookies: List<Cookie>,
        expectedClearStamp: String? = null,
        cacheReplay: Boolean = false,
    ): CookieObservationReceipt? = synchronized(mutationLock) {
        val frozen = cookies.toList()
        writeAccess(incoming = frozen, targetHosts = setOf(url.host)) {
            val capturedSequence = if (expectedClearStamp == null) {
                clearSequence
            } else {
                if (expectedClearStamp.substringBeforeLast(':', "") != incarnation) return@writeAccess null
                expectedClearStamp.substringAfterLast(':').toLongOrNull()?.takeIf { it in 0..clearSequence }
                    ?: return@writeAccess null
            }
            val threshold = if (cacheReplay) 0L else capturedSequence
            if (globalClearGeneration > threshold || domainClearGenerations.any { (domain, generation) ->
                    generation > threshold && (
                        url.host == domain || url.host.endsWith(".$domain") ||
                            frozen.any { it.matchesClear(setOf(domain)) }
                        )
                }
            ) {
                return@writeAccess null
            }
            val unchanged = if (cacheReplay) {
                emptyMap()
            } else {
                frozen.mapNotNull { cookie ->
                    val key = CookieKey(cookie.name, cookie.domain, cookie.path)
                    if (!localChanges.watches(key)) return@mapNotNull null
                    val identity = CookieIdentity.from(cookie)
                    val previous = cookieStore.values.firstNotNullOfOrNull { it[identity] }
                    if (previous == null || !previous.hasSameSessionValue(cookie)) return@mapNotNull null
                    cookieAttributes[identity]?.let { key to it }
                }.toMap()
            }
            if (frozen.isNotEmpty()) {
                mutateCookies(CookieMutationOrigin.Http) { frozen.forEach { putCookie(url.host, it) } }
            }
            CookieObservationReceipt(
                frozen.associate { cookie ->
                    CookieKey(cookie.name, cookie.domain, cookie.path) to
                        checkNotNull(mutationTokens[CookieIdentity.from(cookie)])
                },
                unchanged,
                cacheReplay,
            )
        }
    }

    /** Confirms attributes only while each exact value mutation is still current; it never writes Cookie values. */
    internal fun confirmObserved(receipt: CookieObservationReceipt?, attrs: Map<CookieKey, CookieAttributes>): Int {
        if (receipt == null) return 0
        val frozen = attrs.toMap()
        return synchronized(mutationLock) {
            val incoming = receipt.entries.mapNotNull { (key, token) ->
                val identity = CookieIdentity(key.name, key.canonicalDomain, key.path)
                val attributes = frozen[key] ?: return@mapNotNull null
                if (attributes.sameSite == SessionCookieSameSite.UNKNOWN ||
                    attributes.partitionKnowledge != CookiePartitionKnowledge.UNPARTITIONED ||
                    mutationTokens[identity] !== token || attributes == cookieAttributes[identity]
                ) {
                    null
                } else {
                    cookieStore.values.firstNotNullOfOrNull { it[identity] }
                }
            }
            if (incoming.isEmpty()) return@synchronized 0
            writeAccess(incoming, incoming.mapTo(linkedSetOf()) { it.domain }) {
                val changes = receipt.entries.mapNotNull { (key, token) ->
                    val identity = CookieIdentity(key.name, key.canonicalDomain, key.path)
                    val attributes = frozen[key] ?: return@mapNotNull null
                    if (attributes.sameSite == SessionCookieSameSite.UNKNOWN ||
                        attributes.partitionKnowledge != CookiePartitionKnowledge.UNPARTITIONED ||
                        mutationTokens[identity] !== token || cookieAttributes[identity] == attributes ||
                        cookieStore.values.none { (it[identity]?.expiresAt ?: 0) > System.currentTimeMillis() }
                    ) {
                        return@mapNotNull null
                    }
                    identity to attributes
                }
                if (changes.isNotEmpty()) {
                    mutateCookies(CookieMutationOrigin.Http) {
                        changes.forEach { (identity, attributes) ->
                            cookieAttributes[identity] = attributes
                            mutationTokens[identity] = Any()
                        }
                    }
                    if (!receipt.cacheReplay) {
                        val changedKeys = changes.mapNotNullTo(mutableSetOf()) { (identity, attributes) ->
                            val key = CookieKey(identity.name, identity.domain, identity.path)
                            key.takeUnless { receipt.unchangedValues[key] == attributes }
                        }
                        localChanges.record(changedKeys)
                    }
                }
                changes.size
            }
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        return synchronized(mutationLock) {
            withReadGate(url) { cookiesForRequestLocked(url) }
        }
    }

    private fun cookiesForRequestLocked(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        return cookieStore.values.asSequence().flatMap { it.values.asSequence() }
            .filter { it.expiresAt > now && it.matches(url) }
            .sortedWith(
                compareByDescending<Cookie> {
                    it.path.length
                }.thenBy { it.name }.thenBy { it.domain }.thenBy { it.path },
            )
            .toList()
    }

    private fun <T> withReadGate(url: HttpUrl, action: () -> T): T {
        val journal = applyJournal
        try {
            return if (journal == null) {
                if (applyStatus.value.blocks(url)) throw IOException("Cookie session recovery is required")
                action()
            } else {
                journal.locked { access ->
                    try {
                        refreshGate(access)
                        synchronizeClearAuthority()
                    } catch (_: Exception) {
                        throw CookieApplyJournalException()
                    }
                    if (applyStatus.value.blocks(url)) throw IOException("Cookie session recovery is required")
                    action()
                }
            }
        } catch (_: CookieApplyJournalException) {
            applyStatus.value = CookieApplyStatus.RepairRequired(null)
            throw IOException("Cookie session recovery is required")
        }
    }

    fun get(url: HttpUrl): List<Cookie> = loadForRequest(url)

    /** Local identity evidence only; never grants HTTP access or releases the apply gate. */
    fun requestBindingSnapshot(url: HttpUrl): CookieRequestBindingSnapshot = synchronized(mutationLock) {
        CookieRequestBindingSnapshot(
            cookiesForRequestLocked(url),
            snapshotLocked(CookieScope("request-binding", setOf(url.host))).epoch,
        )
    }

    fun remove(url: HttpUrl, cookieNames: List<String>) {
        synchronized(mutationLock) {
            writeAccess(targetHosts = setOf(url.host)) {
                val domain = url.host
                val domainCookies = cookieStore[domain] ?: return@writeAccess
                guardForeignAffected(domainCookies.values.filter { it.name in cookieNames })
                if (cookieNames.isNotEmpty()) {
                    mutateCookies(CookieMutationOrigin.Manual) {
                        for (name in cookieNames) {
                            domainCookies.keys.removeAll { it.name == name }
                        }
                        if (domainCookies.isEmpty()) cookieStore.remove(domain)
                        retainAttributes()
                    }
                }
            }
        }
    }

    fun addManual(url: HttpUrl, name: String, value: String) {
        val cookie = Cookie.Builder()
            .name(name)
            .value(value)
            .domain(url.host)
            .path("/")
            .expiresAt(System.currentTimeMillis() + 365L * 24 * 3600 * 1000) // 1 year
            .build()
        synchronized(mutationLock) {
            writeAccess(listOf(cookie), setOf(url.host)) {
                mutateCookies(CookieMutationOrigin.Manual) { putCookie(url.host, cookie) }
            }
        }
    }

    fun clear() {
        synchronized(mutationLock) {
            writeAccess {
                mutateCookies(CookieMutationOrigin.Clear) {
                    val generation = nextClearGeneration()
                    cookieStore.clear()
                    cookieAttributes.clear()
                    mutationTokens.clear()
                    globalClearGeneration = generation
                    domainClearGenerations.clear()
                }
            }
        }
    }

    /** Removes all cookies for the supplied hosts and their subdomains. */
    fun clearDomains(domains: Set<String>): Int {
        return synchronized(mutationLock) {
            val normalized = domains.mapNotNull(SourceSessionMerge::canonicalCookieDomain).toSet()
            writeAccess(targetHosts = normalized) {
                var count = 0
                if (normalized.isNotEmpty()) {
                    mutateCookies(CookieMutationOrigin.Clear) {
                        count = clearDomainsLocked(normalized)
                    }
                }
                count
            }
        }
    }

    private fun Cookie.matchesClear(hosts: Set<String>): Boolean = hosts.any { host ->
        domain == host || domain.endsWith(".$host") || (!hostOnly && host.endsWith(".$domain"))
    }

    private fun clearDomainsLocked(hosts: Set<String>, extraDomains: Set<String> = emptySet()): Int {
        val generation = nextClearGeneration()
        val affected = linkedSetOf<String>()
        val clearedCookieDomains = linkedSetOf<String>()
        for ((bucket, cookies) in cookieStore.entries.toList()) {
            val wholeBucket = hosts.any { bucket.equals(it, true) || bucket.endsWith(".$it", true) }
            val removed = cookies.values.filter { wholeBucket || it.matchesClear(hosts) }
            if (removed.isNotEmpty()) {
                guardForeignAffected(removed)
                affected += bucket
                clearedCookieDomains += removed.map { it.domain }
                removed.forEach { cookies.remove(CookieIdentity.from(it)) }
                if (cookies.isEmpty()) cookieStore.remove(bucket)
            }
        }
        recordDomainClear(hosts + clearedCookieDomains + extraDomains, generation)
        retainAttributes()
        return affected.size
    }

    private fun nextClearGeneration(): Long {
        if (clearSequence == Long.MAX_VALUE) throw IOException("Cookie clear generation exhausted")
        return ++clearSequence
    }

    private fun recordDomainClear(domains: Set<String>, generation: Long) {
        if (domains.size > MAX_DOMAIN_CLEAR_GENERATIONS ||
            domainClearGenerations.size + domains.count { it !in domainClearGenerations } > MAX_DOMAIN_CLEAR_GENERATIONS
        ) {
            // A global fence invalidates every older scope before forgetting any per-domain fence.
            globalClearGeneration = generation
            domainClearGenerations.clear()
        } else {
            domains.forEach { domainClearGenerations[it] = generation }
        }
    }

    /** Replaces a login target's complete cookie set and persists it as one transaction. */
    @Throws(Exception::class)
    fun commitAuthenticatedSession(url: HttpUrl, cookies: List<Cookie>) {
        synchronized(mutationLock) {
            val domain = url.host
            val scope = CookieScope("legacy-master", setOf(url.host))
            transaction(CookieMutationOrigin.LegacySession, scope, cookies) {
                removeCookiesDeliverableToHost(domain)
                cookies.forEach { putCookie(domain, it) }
            }
        }
    }

    private fun putCookie(
        bucket: String,
        cookie: Cookie,
        attributes: CookieAttributes = CookieAttributes(
            cookie.sessionSameSite(),
            CookiePartitionKnowledge.UNKNOWN,
        ),
    ) {
        val identity = CookieIdentity.from(cookie)
        cookieStore.values.forEach { it.remove(identity) }
        cookieStore.entries.removeIf { it.value.isEmpty() }
        cookieStore.getOrPut(bucket) { linkedMapOf() }[identity] = cookie
        cookieAttributes[identity] = attributes
        mutationTokens[identity] = Any()
    }

    private fun removeCookiesDeliverableToHost(targetHost: String) {
        val normalizedTarget = targetHost.lowercase().trimStart('.')
        cookieStore.values.forEach { cookies ->
            cookies.values.removeAll { cookie ->
                val cookieDomain = cookie.domain.lowercase().trimStart('.')
                if (cookie.hostOnly) {
                    normalizedTarget == cookieDomain
                } else {
                    normalizedTarget == cookieDomain || normalizedTarget.endsWith(".$cookieDomain")
                }
            }
        }
        cookieStore.entries.removeIf { it.value.isEmpty() }
        retainAttributes()
    }

    private fun snapshotCookieStore(): Map<String, MutableMap<CookieIdentity, Cookie>> =
        cookieStore.mapValues { (_, cookies) -> cookies.toMutableMap() }

    private fun restoreCookieStore(snapshot: Map<String, MutableMap<CookieIdentity, Cookie>>) {
        cookieStore.clear()
        snapshot.forEach { (domain, cookies) -> cookieStore[domain] = cookies.toMutableMap() }
    }

    // ── Persistence ────────────────────────────────────────────────────────────

    private fun loadFromDisk() {
        try {
            readAuthority()?.let { publishAuthority(it) }
        } catch (_: Exception) {
            // Corrupt or unreadable file — start fresh
            cookieStore.clear()
            cookieAttributes.clear()
            mutationTokens.clear()
            domainClearGenerations.clear()
            revision = 0
            clearSequence = 0
            globalClearGeneration = 0
            lastOrigin = CookieMutationOrigin.LegacySession
        }
    }

    private fun readAuthority(): Authority? {
        val file = storageFile ?: return null
        val text = try {
            Files.readString(file.toPath(), Charsets.UTF_8)
        } catch (
            _: NoSuchFileException,
        ) {
            return null
        }
        val root = json.parseToJsonElement(text).jsonObject
        val store = if (root["formatVersion"]?.jsonPrimitive?.intOrNull != null) {
            json.decodeFromString<PersistedCookieStore>(text)
        } else {
            PersistedCookieStore(
                2,
                0,
                0,
                0,
                emptyMap(),
                CookieMutationOrigin.LegacySession,
                json.decodeFromString<Map<String, List<PersistedCookie>>>(text),
            )
        }
        val materialPending = store.applyReceipt?.let { it.pending && it.record.materialParticipantId != null } == true
        require(
            store.formatVersion == (if (materialPending) 3 else 2) && store.revision >= 0 && store.clearSequence >= 0,
        )
        require(
            store.globalClearGeneration in 0..store.clearSequence &&
                store.domainClearGenerations.values.all { it in 0..store.clearSequence },
        )
        store.applyReceipt?.let {
            val committed = it.record.committedRevision
            require(committed != null && committed <= store.revision)
            applyJournal?.verified(it.record)
            require((it.clearHosts == null) == (it.clearedSequence == null))
            it.clearHosts?.let { hosts ->
                require(
                    hosts.size in 1..64 && hosts.all { host ->
                        SourceSessionMerge.canonicalCookieDomain(host) == host && host in it.record.scope.allowedHosts
                    },
                )
                require(it.clearedSequence!! in 1..store.clearSequence)
            }
        }
        val now = System.currentTimeMillis()
        val restored = store.cookies.flatMap { (domain, cookies) ->
            cookies.filter {
                it.expiresAt > now
            }.map { Triple(domain, it.toCookie(), CookieAttributes(it.sameSite, it.partitionKnowledge)) }
        }
        return Authority(store, restored)
    }

    /** Reconcile only an evidenced clear; this is not cross-process sharing of RAM session secrets. */
    private fun synchronizeClearAuthority() {
        if (applyStatus.value != CookieApplyStatus.Ready || storageFile == null) return
        val authority = readAuthority() ?: run {
            if (clearSequence != 0L) throw CookieApplyJournalException()
            return
        }
        if (authority.store.clearSequence != clearSequence) publishAuthority(authority, sessionEntries())
    }

    private fun publishAuthority(
        authority: Authority,
        sessions: List<Triple<String, Cookie, CookieAttributes>> = emptyList(),
    ) {
        if (!rollbackUncertain && authority.store == persistedState() &&
            sessions.toSet() == sessionEntries().toSet()
        ) {
            return
        }
        val store = authority.store
        if (store.clearSequence < clearSequence) throw CookieApplyJournalException()
        val retainedSessions = if (store.clearSequence != clearSequence && sessions.isNotEmpty()) {
            val receipt = store.applyReceipt ?: throw CookieApplyJournalException()
            val clearHosts = receipt.clearHosts ?: throw CookieApplyJournalException()
            if (clearSequence == Long.MAX_VALUE || store.clearSequence != clearSequence + 1 ||
                receipt.clearedSequence != store.clearSequence
            ) {
                throw CookieApplyJournalException()
            }
            sessions.filterNot { it.second.matchesClear(clearHosts) }
        } else {
            sessions
        }
        cookieStore.clear()
        cookieAttributes.clear()
        mutationTokens.clear()
        domainClearGenerations.clear()
        revision = store.revision
        clearSequence = store.clearSequence
        globalClearGeneration =
            store.globalClearGeneration
        if (store.domainClearGenerations.size > MAX_DOMAIN_CLEAR_GENERATIONS ||
            store.domainClearGenerations.keys.any { SourceSessionMerge.canonicalCookieDomain(it) != it }
        ) {
            // Loading old metadata does not write the authority or reset its monotonic sequence.
            globalClearGeneration = maxOf(globalClearGeneration, store.domainClearGenerations.values.maxOrNull() ?: 0)
        } else {
            domainClearGenerations.putAll(store.domainClearGenerations)
        }
        lastOrigin = store.lastOrigin
        applyReceipt =
            store.applyReceipt
        (authority.restored + retainedSessions).forEach { (domain, cookie, attributes) ->
            putCookie(domain, cookie, attributes)
        }
    }

    private fun persistToDisk() {
        try {
            persistToDiskOrThrow()
        } catch (_: Exception) {
            // Best-effort: ignore I/O failures silently
            (applyStatus.value as? CookieApplyStatus.Blocked)?.let {
                applyStatus.value =
                    CookieApplyStatus.RepairRequired(it.record)
            }
        }
    }

    private fun persistToDiskOrThrow() {
        val file = storageFile ?: return
        val parent = file.absoluteFile.parentFile
        parent?.mkdirs()
        val state = persistedState()
        val temporary = File.createTempFile("${file.name}.", ".tmp", parent)
        try {
            temporary.writeText(json.encodeToString(state), Charsets.UTF_8)
            RandomAccessFile(temporary, "rw").use { it.fd.sync() }
            persistenceReplace(temporary.toPath(), file.toPath())
        } finally {
            temporary.delete()
        }
    }

    private fun persistedState(): PersistedCookieStore {
        val now = System.currentTimeMillis()
        val toSave = cookieStore.entries.associate { (domain, cookies) ->
            domain to cookies.values
                .filter { it.persistent && it.expiresAt > now }
                .map {
                    PersistedCookie.from(
                        it,
                        cookieAttributes[CookieIdentity.from(it)]
                            ?: CookieAttributes(SessionCookieSameSite.UNKNOWN, CookiePartitionKnowledge.UNKNOWN),
                    )
                }
        }.filterValues { it.isNotEmpty() }
        return PersistedCookieStore(
            if (applyReceipt?.let { it.pending && it.record.materialParticipantId != null } == true) 3 else 2,
            revision,
            clearSequence,
            globalClearGeneration,
            domainClearGenerations.toMap(),
            lastOrigin,
            toSave,
            applyReceipt,
        )
    }

    private fun snapshotStorageFile(): StorageFileSnapshot? {
        val file = storageFile ?: return null
        val target = file.toPath()
        val attributes = try {
            Files.readAttributes(target, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (
            _: NoSuchFileException,
        ) {
            return StorageFileSnapshot(existed = false)
        }
        check(attributes.isRegularFile)
        return StorageFileSnapshot(existed = true, bytes = Files.readAllBytes(target))
    }

    private fun restoreStorageFile(snapshot: StorageFileSnapshot?) {
        val file = storageFile ?: return
        val state = snapshot ?: return
        val target = file.toPath()
        if (!state.existed) {
            Files.deleteIfExists(target)
            return
        }

        val parent = file.absoluteFile.parentFile
        parent?.mkdirs()
        val temporary = File.createTempFile("${file.name}.rollback.", ".tmp", parent)
        try {
            Files.write(temporary.toPath(), checkNotNull(state.bytes))
            RandomAccessFile(temporary, "rw").use { it.fd.sync() }
            rollbackReplace(temporary.toPath(), target)
        } finally {
            temporary.delete()
        }
    }

    companion object {
        private const val MAX_DOMAIN_CLEAR_GENERATIONS = 4096
        private val json = Json { ignoreUnknownKeys = true }
    }
}

@Serializable
enum class CookieMutationOrigin { Http, Manual, Clear, LegacySession, Browser, NativeAbi, Remote }

sealed interface RawCookieResult {
    data class Applied(val count: Int) : RawCookieResult
    data object NeedsAdapter : RawCookieResult
    data object Invalid : RawCookieResult
    data object PersistenceFailure : RawCookieResult
}

internal data class CookieAttributes(
    val sameSite: SessionCookieSameSite,
    val partitionKnowledge: CookiePartitionKnowledge,
)

internal class CookieObservationReceipt internal constructor(
    internal val entries: Map<CookieKey, Any>,
    internal val unchangedValues: Map<CookieKey, CookieAttributes>,
    internal val cacheReplay: Boolean,
) {
    override fun toString(): String = "CookieObservationReceipt(<redacted>)"
}

private fun Cookie.hasSameSessionValue(other: Cookie): Boolean = value == other.value &&
    hostOnly == other.hostOnly && secure == other.secure && httpOnly == other.httpOnly &&
    persistent == other.persistent && expiresAt / 1_000L == other.expiresAt / 1_000L

internal data class CookieRequestCookies(val cookies: List<Cookie>, val clearStamp: String) {
    override fun toString(): String = "CookieRequestCookies(<redacted>)"
}

class CookieRequestBindingSnapshot(val cookies: List<Cookie>, val epoch: String) {
    override fun toString(): String = "CookieRequestBindingSnapshot(<redacted>)"
}

sealed interface CookieCommitResult {
    data class Committed(val snapshot: CookieSnapshot) : CookieCommitResult
    data object Stale : CookieCommitResult
    data class Rejected(val reason: CookieRejection) : CookieCommitResult
    data class Conflict(val keys: Set<CookieKey>) : CookieCommitResult
    data object PersistenceFailure : CookieCommitResult
}

private data class CookieIdentity(
    val name: String,
    val domain: String,
    val path: String,
) {
    companion object {
        fun from(cookie: Cookie) = CookieIdentity(
            name = cookie.name,
            domain = cookie.domain.lowercase().trimStart('.'),
            path = cookie.path,
        )
    }
}

private data class StorageFileSnapshot(
    val existed: Boolean,
    val bytes: ByteArray? = null,
)

@Serializable
private data class PersistedCookie(
    val name: String,
    val value: String,
    val domain: String,
    val path: String,
    val expiresAt: Long,
    val secure: Boolean,
    val httpOnly: Boolean,
    val hostOnly: Boolean = false,
    val sameSite: SessionCookieSameSite = SessionCookieSameSite.UNKNOWN,
    val partitionKnowledge: CookiePartitionKnowledge = CookiePartitionKnowledge.UNKNOWN,
) {
    override fun toString(): String = "PersistedCookie(<redacted>)"

    fun toCookie(): Cookie = Cookie.Builder()
        .name(name)
        .value(value)
        .apply { if (hostOnly) hostOnlyDomain(domain) else domain(domain) }
        .path(path)
        .expiresAt(expiresAt)
        .apply { if (secure) secure() }
        .apply { if (httpOnly) httpOnly() }
        .applySessionSameSite(sameSite)
        .build()

    companion object {
        fun from(cookie: Cookie, attributes: CookieAttributes) = PersistedCookie(
            name = cookie.name,
            value = cookie.value,
            domain = cookie.domain,
            path = cookie.path,
            expiresAt = cookie.expiresAt,
            secure = cookie.secure,
            httpOnly = cookie.httpOnly,
            hostOnly = cookie.hostOnly,
            sameSite = attributes.sameSite,
            partitionKnowledge = attributes.partitionKnowledge,
        )
    }
}

@Serializable
private data class PersistedCookieStore(
    val formatVersion: Int,
    val revision: Long,
    val clearSequence: Long,
    val globalClearGeneration: Long,
    val domainClearGenerations: Map<String, Long>,
    val lastOrigin: CookieMutationOrigin,
    val cookies: Map<String, List<PersistedCookie>>,
    val applyReceipt: CookieApplyReceipt? = null,
) {
    override fun toString(): String = "PersistedCookieStore(revision=$revision)"
}

@Serializable
private data class CookieApplyReceipt(
    val record: CookieApplyRecord,
    val pending: Boolean,
    val clearHosts: Set<String>? = null,
    val clearedSequence: Long? = null,
) {
    override fun toString(): String = "CookieApplyReceipt(pending=$pending)"
}

private fun Cookie.sessionSameSite(): SessionCookieSameSite = when (sameSite?.lowercase()) {
    "none" -> SessionCookieSameSite.NONE
    "lax" -> SessionCookieSameSite.LAX
    "strict" -> SessionCookieSameSite.STRICT
    else -> SessionCookieSameSite.UNKNOWN
}

private fun Cookie.Builder.applySessionSameSite(value: SessionCookieSameSite): Cookie.Builder = apply {
    when (value) {
        SessionCookieSameSite.NONE -> sameSite("None")
        SessionCookieSameSite.LAX -> sameSite("Lax")
        SessionCookieSameSite.STRICT -> sameSite("Strict")
        SessionCookieSameSite.UNKNOWN, SessionCookieSameSite.UNSPECIFIED -> Unit
    }
}
