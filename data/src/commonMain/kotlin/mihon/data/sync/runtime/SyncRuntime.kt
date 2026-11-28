package mihon.data.sync.runtime

import eu.kanade.tachiyomi.network.LocalCookieChange
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import mihon.data.sync.auth.GitHubAuthClient
import mihon.data.sync.auth.GitHubTokenRefresher
import mihon.data.sync.auth.PersistentGitHubCredentialStore
import mihon.data.sync.auth.SyncProfileAuthorizationGate
import mihon.data.sync.http.NoopSyncMetrics
import mihon.data.sync.http.SyncMetrics
import mihon.data.sync.http.requireSyncSuccess
import mihon.data.sync.inbox.SyncInboxProjector
import mihon.data.sync.journal.SyncBaselineStore
import mihon.data.sync.journal.SyncLocalIdentity
import mihon.data.sync.journal.SyncLocalJournal
import mihon.data.sync.projection.SyncRemoteProjectionWriter
import mihon.data.sync.session.AuthConflictChoice
import mihon.data.sync.transport.SyncSnapshotManifestStore
import mihon.data.sync.transport.SyncSnapshotWriteOwner
import mihon.domain.sync.auth.GitHubAccessToken
import mihon.domain.sync.auth.GitHubAuthEndpoints
import mihon.domain.sync.auth.GitHubAuthException
import mihon.domain.sync.auth.GitHubAuthFailure
import mihon.domain.sync.auth.GitHubAuthFailureReason
import mihon.domain.sync.auth.GitHubCredentialStore
import mihon.domain.sync.runtime.SyncCoordinator
import mihon.domain.sync.runtime.SyncOperationProgress
import mihon.domain.sync.runtime.SyncOperationStage
import mihon.domain.sync.runtime.SyncPreferences
import mihon.domain.sync.runtime.SyncRunPort
import mihon.domain.sync.runtime.SyncRunProblem
import mihon.domain.sync.runtime.SyncRunResult
import mihon.domain.sync.runtime.SyncRunStatus
import mihon.domain.sync.runtime.SyncTrigger
import mihon.domain.sync.security.SyncSecureStore
import mihon.domain.sync.security.SyncSecureStoreException
import mihon.domain.sync.session.SourceSessionPolicyStamp
import mihon.domain.sync.transport.SyncInitializationStage
import mihon.domain.sync.transport.SyncRepository
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okio.Path
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.data.DatabaseHandler
import tachiyomi.domain.creator.repository.CreatorArchiveBootstrap
import tachiyomi.domain.creator.repository.CreatorLibraryIndexWriter
import tachiyomi.domain.creator.repository.CreatorRepository
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

data class SyncConnection(
    val spaceId: String,
    val generation: Long,
    val repository: SyncRepository,
    val enabled: Boolean,
    val protectionMode: String? = null,
    val accountLogin: String? = null,
    // An enabled legacy binding blocks setup until explicitly disconnected; its local data remains stored.
    val unsupportedFormat: Boolean = false,
)

@Serializable
data class SyncRunRecord(val time: Long, val trigger: SyncTrigger, val result: SyncRunResult)

data class SyncPauseTarget(val spaceId: String, val generation: Long, val runId: String?, val operationId: String?)

/** The same production application graph is used by platform scheduling and the synchronization UI. */
class SyncRuntime(
    private val handler: DatabaseHandler,
    bootstrap: CreatorArchiveBootstrap,
    creatorIndexWriter: CreatorLibraryIndexWriter,
    creatorRepository: CreatorRepository,
    sourceAvailable: (Long) -> Boolean,
    private val secureStore: SyncSecureStore,
    preferenceStore: PreferenceStore,
    private val productionClient: OkHttpClient,
    private val endpoints: GitHubAuthEndpoints = GitHubAuthEndpoints(),
    private val clock: () -> Long = System::currentTimeMillis,
    internal val persistentObjectCacheDirectory: Path? = null,
    internal val failureLogDirectory: Path? = null,
    private val syncMetrics: SyncMetrics = NoopSyncMetrics,
    private val progressTelemetryEnabled: Boolean = true,
    val repositoryScope: mihon.data.sync.auth.SyncRepositoryScope = mihon.data.sync.auth.SyncRepositoryScope.Default,
    val diagnosticDirectory: Path? = null,
    diagnosticEnvironment: SyncDiagnosticEnvironment = SyncDiagnosticEnvironment(),
    val diagnosticJournal: SyncDiagnosticJournal? = null,
    extractCreators: tachiyomi.domain.creator.interactor.ExtractCreatorsFromManga =
        tachiyomi.domain.creator.interactor.ExtractCreatorsFromManga(),
    sourceSessionExchange: SourceSessionExchangePort = SourceSessionExchangePort.Unsupported,
) : SyncRunPort {
    val preferences = SyncPreferences(preferenceStore)
    val sourceSessions = SourceSessionExchangeStage(preferences.sourceSessions, sourceSessionExchange, clock)
    val authSourceSessionPort: mihon.data.sync.session.AuthSourceSessionExchangePort? =
        sourceSessionExchange as? mihon.data.sync.session.AuthSourceSessionExchangePort

    suspend fun activeAuthExchangeContext(): SourceSessionExchangeContext? {
        val connection = connection() ?: return null
        if (!connection.enabled) return null
        val stored = onboarding.storage.connection(connection.spaceId, connection.generation) ?: return null
        val material = stored.material.material()
        if (material.descriptor.protection !is mihon.domain.sync.crypto.SyncSpaceProtection.Password) return null
        val session = try {
            onboarding.session(stored.accountId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        }
        val transport = onboarding.transport(
            session.accessToken,
            material,
            repositoryId = stored.repositoryId,
            manifestStore = SyncSnapshotManifestStore(handler),
            manifestBinding = stored.snapshotManifestBinding(),
            persistentObjectCacheDirectory = persistentObjectCacheDirectory,
            requestGate = accountHttpRequestGate(stored.accountId),
        )
        return SourceSessionExchangeContext(
            repository = connection.repository,
            actorId = stored.actorId,
            material = material,
            transport = transport,
        )
    }

    internal suspend fun resolveSourceSessionConflict(sourceId: Long, choice: AuthConflictChoice) {
        connectionMutex.withLock {
            val port = authSourceSessionPort ?: return@withLock
            val epoch = credentials.authorizationEpoch.value
            val context = activeAuthExchangeContext() ?: return@withLock
            val descriptor = context.material.descriptor
            val expectedMaterial = StoredSyncMaterial.from(context.material)
            val candidate = port.candidates(descriptor.spaceId, descriptor.generation)
                .singleOrNull { it.scope.source.sourceId == sourceId } ?: return@withLock
            val lease = sourceSessions.confirmedActionLease(
                descriptor,
                candidate,
                stillConnected = {
                    val current = rawConnection()
                    val binding = onboarding.storage.connection(descriptor.spaceId, descriptor.generation)
                    current?.enabled == true && current.spaceId == descriptor.spaceId &&
                        current.generation == descriptor.generation && current.repository == context.repository &&
                        credentials.authorizationEpoch.value == epoch &&
                        binding != null && binding.material == expectedMaterial && binding.actorId == context.actorId
                },
                owner = currentCoroutineContext().job,
                nativeCommitUnderConnectionLock = true,
            ) ?: return@withLock
            port.resolveConflict(
                material = context.material,
                repository = context.repository,
                transport = context.transport,
                actorId = context.actorId,
                candidate = candidate,
                choice = choice,
                lease = lease,
            )
        }
    }

    val credentials = PersistentGitHubCredentialStore(secureStore)
    private val authorizationGate = SyncProfileAuthorizationGate(preferenceStore, clock) {
        try {
            rawConnection()?.let { onboarding.storage.connection(it.spaceId, it.generation) }
                ?.accountId?.let(::accountHttpRequestGate)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }
    val authorization =
        GitHubAuthClient(
            productionClient,
            endpoints,
            nowMillis = clock,
            requestGate = authorizationGate,
            diagnosticContext = diagnosticJournal?.let { SyncJournalContext(it, SyncJournalStage.AUTHORIZATION) },
        )
    internal fun authorizationNotBeforeMillis(): Long = authorizationGate.notBeforeMillis()
    internal val instanceId: String = UUID.randomUUID().toString()
    private val externalRecoveryOrigin = preferenceStore.getString("sync.recovery.external-origin-unverified", "")
    val coordinator = SyncCoordinator(this)
    private val mutableLocalOperation = MutableStateFlow<SyncOperationProgress?>(null)
    val localOperation: StateFlow<SyncOperationProgress?> = mutableLocalOperation

    private suspend fun trackLocalOperation(runId: String, block: suspend () -> Boolean): Boolean {
        val operation = SyncOperationProgress("local:${UUID.randomUUID()}", localOnly = true, runId = runId)
        mutableLocalOperation.value = operation
        try {
            val value = block()
            val saved = runCatching { runStore.get(runId) }.getOrNull()
            val durableSuccess = value && saved?.state == SyncRunState.SUCCEEDED
            val result = SyncRunResult(
                when {
                    value == false -> SyncRunStatus.SKIPPED
                    else -> when (saved?.state) {
                        SyncRunState.SUCCEEDED -> SyncRunStatus.SUCCESS
                        SyncRunState.PARTIAL -> SyncRunStatus.PARTIAL
                        else -> SyncRunStatus.FAILED
                    }
                },
            )
            val current = mutableLocalOperation.value ?: operation
            mutableLocalOperation.value = (
                if (result.status == SyncRunStatus.SUCCESS) {
                    current.advance(SyncOperationStage.PERSISTING)
                } else {
                    current
                }
                ).copy(durableSuccess = durableSuccess).finish(result)
            return value
        } catch (failure: Exception) {
            mutableLocalOperation.value = (mutableLocalOperation.value ?: operation)
                .finish(SyncRunResult(SyncRunStatus.FAILED))
            throw failure
        }
    }

    private fun localStage(stage: SyncOperationStage, completed: Double = 1.0) {
        mutableLocalOperation.value = mutableLocalOperation.value?.advance(stage, completed)
    }
    val runStore = SyncRunStore(handler, clock, diagnosticJournal = diagnosticJournal)
    val diagnostics = SyncDiagnostics(this, diagnosticDirectory, diagnosticEnvironment, clock)
    private val failureReportStore = failureLogDirectory?.let { SyncFailureReportStore(handler, it) }
    private val failureReportMutex = Mutex()
    private val failureReports = mutableMapOf<String, Pair<FailureReportVersion, SyncFailureLogStatus?>>()
    private val mutableLiveProgress = MutableStateFlow<SyncProgressFact?>(null)
    val liveProgress: StateFlow<SyncProgressFact?> = mutableLiveProgress

    @Volatile private var liveSession: SyncLiveProgressSession? = null
    internal fun progressFor(runId: String): SyncProgressFact? =
        liveSession?.takeIf { liveProgress.value?.scope?.startsWith("$runId:") == true }
            ?.let { runCatching { it.snapshot() }.getOrNull() }
    private val panelDelegate = lazy { SyncPanelController(this, handler, clock = clock) }
    val panel: SyncPanel get() = panelDelegate.value
    fun markExternalUnverifiedRecoveryOrigin(label: String) {
        require(label.isNotBlank() && label.length <= 4096)
        if (externalRecoveryOrigin.get().isEmpty()) externalRecoveryOrigin.set(label)
        diagnosticJournal?.record(
            SyncJournalEventKind.UNVERIFIED_SCOPE,
            SyncJournalStage.RECOVERY,
            code = SyncJournalCode.UNVERIFIED_OLD_SCOPE,
        )
    }
    internal fun externalRecoveryOrigin(): String? = externalRecoveryOrigin.get().takeIf(String::isNotEmpty)
    val baseline = SyncBaselineStore(handler, bootstrap)
    val projector =
        SyncInboxProjector(
            handler,
            SyncRemoteProjectionWriter(
                handler,
                creatorIndexWriter,
                creatorRepository,
                bootstrap,
                sourceAvailable,
                clock,
                defaultCategoryFlags = {
                    val sort = tachiyomi.domain.library.service.LibraryPreferences(preferenceStore).sortingMode().get()
                    sort.type.flag or sort.direction.flag
                },
                extractCreators = extractCreators,
            ),
        )
    private val refresher = GitHubTokenRefresher(
        authorization,
        object : GitHubCredentialStore by credentials {
            override suspend fun replace(expectedRevision: Long?, value: GitHubAccessToken) =
                credentials.replaceRefreshed(expectedRevision, value)
        },
        clock,
    )
    private val connectionMutex = Mutex()
    private val sourceBindingVersion = AtomicLong()
    private data class DirtyScope(
        val stamp: SourceSessionPolicyStamp,
        val authorizationVersion: String,
        val retries: Int = 0,
        val nextRetryAt: Long = 0L,
    )

    private data class DirtySourceSessions(
        val connection: SyncConnection,
        val scopes: Map<String, DirtyScope>,
    )

    private var dirtySourceSessions: DirtySourceSessions? = null
    private val mutableSourceSessionWake = MutableStateFlow(0L)
    val sourceSessionWake = mutableSourceSessionWake.asStateFlow()

    private fun localCookieAuthorizationVersion(): String = buildString {
        append(sourceBindingVersion.get()).append(':')
        append(credentials.authorizationEpoch.value).append(':')
        append(preferences.sourceSessions.localChangeVersion()).append(':')
        append(sourceSessions.localCookieCatalogVersion())
    }

    private inline fun <T> reviseSourceBinding(action: () -> T): T {
        sourceBindingVersion.incrementAndGet()
        dirtySourceSessions = null
        try {
            return action()
        } finally {
            sourceBindingVersion.incrementAndGet()
        }
    }

    /** App scheduler owns this local observer for its lifetime. It never contacts Git. */
    suspend fun observeLocalSourceChanges() {
        var observed = emptyMap<String, LocalCookieChange>()
        sourceSessions.localCookieChanges(::localCookieAuthorizationVersion).collect { revisions ->
            val changed = revisions.filter { (scope, revision) -> observed[scope] != revision }
            observed = revisions
            if (changed.isEmpty()) return@collect
            connectionMutex.withLock {
                val version = localCookieAuthorizationVersion()
                val eligible = changed.filterValues { it.authorizationVersion == version }.keys
                if (eligible.isEmpty()) return@withLock
                val connection = rawConnection() ?: return@withLock
                if (recoveryBlocked(connection)) return@withLock
                val stored = authorizedSourceBinding(connection) ?: return@withLock
                val stamps = sourceSessions.authorizedLocalChanges(stored.material.material().descriptor, eligible)
                if (stamps.isEmpty() || localCookieAuthorizationVersion() != version) return@withLock
                val previous = dirtySourceSessions?.takeIf { it.connection == connection }?.scopes.orEmpty()
                val updated = previous + stamps.mapValues { DirtyScope(it.value, version) }
                dirtySourceSessions = DirtySourceSessions(connection, updated)
                mutableSourceSessionWake.value++
            }
        }
    }

    internal val recoveryWorkflow by lazy { SyncRecoveryWorkflow(this, handler, clock) }

    internal suspend fun recoveryBinding(): SyncRecoveryBinding = connectionMutex.withLock {
        val connection = rawConnection() ?: throw SyncSecureStoreException()
        if (connection.unsupportedFormat) throw UnsupportedSyncSpace()
        val stored =
            onboarding.storage.connection(connection.spaceId, connection.generation) ?: throw SyncSecureStoreException()
        SyncRecoveryBinding(stored, credentials.read()?.revision)
    }
    private data class FailureReportVersion(val state: SyncRunState, val attemptId: Long, val updatedAt: Long)

    internal suspend fun failureLogFor(run: SyncRunSnapshot, force: Boolean = false): SyncFailureLogStatus? {
        val store = failureReportStore ?: return null
        if (run.state !in setOf(
                SyncRunState.SUCCEEDED,
                SyncRunState.PARTIAL,
                SyncRunState.FAILED,
                SyncRunState.BLOCKED,
                SyncRunState.CANCELLED,
            )
        ) {
            return null
        }
        val version = FailureReportVersion(run.state, run.attemptId, run.updatedAt)
        return failureReportMutex.withLock {
            val cached = failureReports[run.runId]
            val readyExists = (cached?.second as? SyncFailureLogStatus.Ready)?.let { ready ->
                runCatching { store.exists(ready.path) }.getOrDefault(false)
            } != false
            if (cached?.first == version && readyExists &&
                (!force || cached.second !is SyncFailureLogStatus.SaveFailed)
            ) {
                return@withLock cached.second
            }
            val report = try {
                store.generate(run)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                SyncFailureLogStatus.SaveFailed(run.runId, 0)
            }
            failureReports[run.runId] = version to report
            report
        }
    }
    internal val onboarding =
        SyncOnboarding(
            this,
            productionClient,
            endpoints.apiBaseUrl,
            SyncSetupStorage(secureStore),
            SyncSnapshotManifestStore(handler),
            clock,
        )

    internal fun accountHttpRequestGate(accountId: Long) = SyncAccountHttpRequestGate(runStore, accountId, clock)

    /** Authorization callers hold connectionMutex; archived unsupported records remain untouched. */
    private suspend fun authorizationRecoveryBinding(): StoredSyncConnection? {
        val facts = rawConnectionFacts()
        val connection = facts.projection ?: return null
        if (facts.exchangeEnabled == false && facts.decode == SyncBindingDecode.UNSUPPORTED) return null
        if (facts.decode == SyncBindingDecode.UNSUPPORTED) throw UnsupportedSyncSpace()
        if (facts.decode == SyncBindingDecode.READ_FAILED) throw SyncSecureStoreException()
        return onboarding.storage.connection(connection.spaceId, connection.generation)
    }

    internal suspend fun acceptAuthorization(revision: Long?, token: mihon.domain.sync.auth.GitHubAccessToken) {
        coordinator.cancelAndJoin()
        connectionMutex.withLock {
            val stored = authorizationRecoveryBinding()
            // A browser response cannot replace the original account's credential before identity verification.
            onboarding.session(stored?.accountId, token.accessToken)
            val credential = credentials.replace(revision, token)
            if (stored != null) {
                onboarding.storage.updateRecoveryObservation(stored) {
                    it.copy(
                        credentialRevision = credential.revision,
                        authorization = SyncRecoveryAuthorization.CONFIRMED,
                        authorizationConfirmedAtMillis = clock(),
                    )
                }
            }
        }
    }

    internal suspend fun recoveryObservation(): StoredSyncRecoveryObservation? {
        val connection = rawConnection() ?: return null
        if (!connection.enabled || connection.unsupportedFormat) return null
        val stored = onboarding.storage.connection(connection.spaceId, connection.generation) ?: return null
        val observation = onboarding.storage.recoveryObservation(stored) ?: return null
        if (observation.credentialRevision != credentials.read()?.revision) {
            return observation.copy(
                authorizationConfirmedAtMillis = null,
                authorization = SyncRecoveryAuthorization.IDLE,
            )
        }
        return observation.copy(
            authorization = when (observation.authorization) {
                SyncRecoveryAuthorization.CHECKING,
                SyncRecoveryAuthorization.WAITING,
                SyncRecoveryAuthorization.VERIFYING,
                -> SyncRecoveryAuthorization.CANCELLED
                else -> observation.authorization
            },
        )
    }

    internal suspend fun recordRecoveryAuthorization(
        status: SyncRecoveryAuthorization,
        clearConfirmation: Boolean = false,
    ) = connectionMutex.withLock {
        val stored = authorizationRecoveryBinding() ?: return@withLock
        val revision = credentials.read()?.revision
        onboarding.storage.updateRecoveryObservation(stored) {
            it.copy(
                credentialRevision = revision,
                authorization = status,
                authorizationConfirmedAtMillis = when {
                    clearConfirmation -> null
                    status == SyncRecoveryAuthorization.CONFIRMED -> clock()
                    it.credentialRevision != revision -> null
                    else -> it.authorizationConfirmedAtMillis
                },
            )
        }
    }

    internal suspend fun checkRecoveryAuthorization(): SyncRecoveryAuthorizationCheck {
        return try {
            connectionMutex.withLock {
                val connection = rawConnection()
                val stored = connection?.let { onboarding.storage.connection(it.spaceId, it.generation) }
                val currentCredential = credentials.read()
                    ?: return@withLock SyncRecoveryAuthorizationCheck(required = true)
                if (connection?.enabled == true && stored != null &&
                    onboarding.storage.recovery(stored)?.reason == SyncSpaceRecoveryReason.AUTHORIZATION_REQUIRED &&
                    verifiedAuthorizationRejection == VerifiedAuthorizationRejection(
                        stored.snapshotManifestBinding().connectionRevision,
                        currentCredential.revision,
                        credentials.authorizationEpoch.value,
                    )
                ) {
                    return@withLock SyncRecoveryAuthorizationCheck(required = true)
                }
                val session = onboarding.session(stored?.accountId)
                val credential = requireNotNull(credentials.read())
                require(credentials.authorizationEpoch.value == session.authorizationEpoch) {
                    "sync credential changed"
                }
                if (stored != null) {
                    onboarding.storage.updateRecoveryObservation(stored) {
                        it.copy(
                            credentialRevision = credential.revision,
                            authorization = SyncRecoveryAuthorization.CONFIRMED,
                            authorizationConfirmedAtMillis = clock(),
                        )
                    }
                }
                SyncRecoveryAuthorizationCheck(confirmed = true)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val required = (failure is mihon.data.sync.http.SyncHttpException && failure.code == 401) ||
                (failure is GitHubAuthException && failure.requiresReauthorization)
            SyncRecoveryAuthorizationCheck(required = required, problem = failure.syncProblem())
        }
    }

    internal suspend fun cancelRecoverySwitch() = connectionMutex.withLock {
        val intent = activeSwitch() ?: return@withLock
        require(intent.stage == SyncSpaceSwitchStage.PREPARING) { "sync switch already committed" }
        val active = requireNotNull(rawConnection())
        val current = requireNotNull(onboarding.storage.connection(active.spaceId, active.generation))
        require(current.snapshotManifestBinding().connectionRevision == intent.oldBindingRevision)
        onboarding.storage.saveSwitch(intent.copy(stage = SyncSpaceSwitchStage.CANCELLED), intent)
    }

    internal suspend fun bindSetup(setup: StoredSyncSetup) {
        require(repositoryScope.accepts(setup.repository)) { "sync repository is outside the configured scope" }
        coordinator.cancelAndJoin()
        connectionMutex.withLock {
            if (setup.switchIntentId != null) {
                activateSwitch(setup)
                return@withLock
            }
            val material = setup.material.material()
            val descriptor = material.descriptor
            val stored = onboarding.storage.connection(descriptor.spaceId, descriptor.generation)
            require(
                stored == null || (
                    stored.accountId == setup.accountId &&
                        stored.repositoryId == setup.repositoryId &&
                        stored.material.material().descriptor == setup.material.material().descriptor
                    ),
            ) {
                "sync binding cannot be replaced"
            }
            val current = handler.await {
                sync_journalQueries.getCurrentActor(descriptor.spaceId, descriptor.generation).executeAsOneOrNull()
            }
            val identity = when {
                current == null -> SyncLocalIdentity(UUID.randomUUID().toString(), 1)
                stored?.actorId == current.actor_id && stored.epoch == current.epoch ->
                    SyncLocalIdentity(current.actor_id, current.epoch)
                else -> SyncLocalJournal(handler).renewIdentity(descriptor.spaceId, descriptor.generation)
            }
            reviseSourceBinding {
                onboarding.storage.bind(
                    StoredSyncConnection(
                        accountId = setup.accountId,
                        accountLogin = setup.accountLogin,
                        repositoryId = requireNotNull(setup.repositoryId),
                        owner = setup.owner,
                        repository = setup.repository,
                        branch = setup.branch,
                        material = setup.material,
                        actorId = identity.actorId,
                        epoch = identity.epoch,
                    ),
                    stored,
                )
                baseline.connectAndImport(
                    descriptor.spaceId,
                    descriptor.generation,
                    setup.repository(),
                    identity.actorId,
                    identity.epoch,
                )
            }
        }
    }

    internal suspend fun activeSwitch(): StoredSyncSpaceSwitch? {
        val facts = rawConnectionFacts()
        val connection = facts.projection ?: return null
        // A disabled projection deliberately hides the unsupported-format warning. The raw
        // decoder still protects an archived legacy binding from being interpreted as a switch.
        if (facts.decode == SyncBindingDecode.UNSUPPORTED) return null
        val stored = onboarding.storage.connection(connection.spaceId, connection.generation) ?: return null
        return onboarding.storage.activeSwitch(stored.accountId)?.takeIf {
            it.stage in setOf(SyncSpaceSwitchStage.PREPARING, SyncSpaceSwitchStage.ACTIVATING)
        }
    }

    /** Re-enables only the same sealed identity after authenticated remote verification. */
    internal suspend fun restoreDisabledConnection() {
        coordinator.cancelAndJoin()
        connectionMutex.withLock {
            val connection = rawConnection() ?: throw SyncSecureStoreException()
            if (connection.unsupportedFormat) throw UnsupportedSyncSpace()
            val stored = onboarding.storage.connection(connection.spaceId, connection.generation)
                ?: throw SyncSecureStoreException()
            val session = onboarding.session(stored.accountId)
            onboarding.verifyRepository(session, stored.repository(), stored.repositoryId)
            val material = stored.material.material()
            onboarding.transport(
                session.accessToken,
                material,
                repositoryId = stored.repositoryId,
                requestGate = accountHttpRequestGate(stored.accountId),
            )
                .readSnapshot(stored.repository(), connection.spaceId, connection.generation).getOrThrow()
            require(onboarding.storage.connection(connection.spaceId, connection.generation) == stored)
            reviseSourceBinding {
                mihon.data.sync.journal.SyncLocalJournal(handler).connect(
                    connection.spaceId,
                    connection.generation,
                    stored.repository(),
                    stored.actorId,
                    stored.epoch,
                )
            }
        }
    }

    internal suspend fun beginSwitch(purpose: SyncSpaceSwitchPurpose): StoredSyncSpaceSwitch {
        coordinator.cancelAndJoin()
        return connectionMutex.withLock {
            recoverSwitchActivation()
            val connection = requireNotNull(rawConnection())
            val stored = requireNotNull(onboarding.storage.connection(connection.spaceId, connection.generation))
            onboarding.session(stored.accountId)
            val previous = onboarding.storage.activeSwitch(stored.accountId)
            if (previous?.stage in setOf(SyncSpaceSwitchStage.PREPARING, SyncSpaceSwitchStage.ACTIVATING)) {
                // A new explicit choice archives its own checkpoint; it never retargets an initialized attempt.
                require(previous?.targetConnection == null)
                verifySwitch(requireNotNull(previous))
                onboarding.storage.saveSwitch(previous.copy(stage = SyncSpaceSwitchStage.CANCELLED), previous)
            }
            StoredSyncSpaceSwitch(
                intentId = UUID.randomUUID().toString(),
                accountId = stored.accountId,
                oldConnection = stored,
                oldBindingRevision = stored.snapshotManifestBinding().connectionRevision,
                oldPending = onboarding.storage.pendingForConnection(stored),
                purpose = purpose,
                previousIntentId = previous?.intentId,
            ).also { onboarding.storage.startSwitch(it) }
        }
    }

    internal suspend fun verifySwitch(intent: StoredSyncSpaceSwitch) {
        require(onboarding.storage.activeSwitch(intent.accountId) == intent) { "sync switch changed" }
        onboarding.session(intent.accountId)
        val active = requireNotNull(rawConnection())
        val old = intent.oldConnection.material.material().descriptor
        require(active.spaceId == old.spaceId && active.generation == old.generation)
        val current = requireNotNull(onboarding.storage.connection(old.spaceId, old.generation))
        require(current.snapshotManifestBinding().connectionRevision == intent.oldBindingRevision)
    }

    internal suspend fun confirmSwitch(intent: StoredSyncSpaceSwitch): StoredSyncSetup = connectionMutex.withLock {
        verifySwitch(intent)
        require(intent.stage == SyncSpaceSwitchStage.PREPARING)
        val setup = requireNotNull(intent.target)
        require(onboarding.storage.setupFor(setup) == setup)
        onboarding.storage.saveSwitch(intent.copy(stage = SyncSpaceSwitchStage.ACTIVATING), intent)
        setup
    }

    /** No remote requests here: a verified activation can only finish its frozen local transaction. */
    private suspend fun recoverSwitchActivation() {
        recoverAddressUpdate()
        val active = rawConnection() ?: return
        if (!active.enabled || active.unsupportedFormat) return
        val stored = onboarding.storage.connection(active.spaceId, active.generation) ?: return
        val intent = onboarding.storage.activeSwitch(stored.accountId) ?: return
        if (intent.stage == SyncSpaceSwitchStage.ACTIVATING && intent.targetConnection != null) {
            finishSwitchActivation(intent)
        }
    }

    private suspend fun recoverAddressUpdate() {
        val active = handler.await { sync_journalQueries.getActiveSpace().executeAsOneOrNull() } ?: return
        val update = onboarding.storage.addressUpdate(active.space_id, active.generation) ?: return
        if (update.complete) return
        val before = update.before
        val after = update.after
        require(
            before.accountId == after.accountId && before.repositoryId == after.repositoryId &&
                before.material == after.material && before.actorId == after.actorId && before.epoch == after.epoch,
        )
        val stored = onboarding.storage.connection(active.space_id, active.generation)
        require(stored == before || stored == after)
        require(active.repository_branch == before.branch && after.branch == before.branch)
        require(
            (active.repository_owner == before.owner && active.repository_name == before.repository) ||
                (active.repository_owner == after.owner && active.repository_name == after.repository),
        )
        reviseSourceBinding {
            if (stored != after) onboarding.storage.bind(after, before)
            handler.await(inTransaction = true) {
                sync_journalQueries.updateRepositoryAddress(
                    after.owner,
                    after.repository,
                    active.space_id,
                    active.generation,
                    before.owner,
                    before.repository,
                    before.branch,
                )
                val changed = sync_journalQueries.getActiveSpace().executeAsOne()
                require(changed.repository_owner == after.owner && changed.repository_name == after.repository)
            }
        }
        update.pendingBefore?.let { pending ->
            val current = requireNotNull(onboarding.storage.setupFor(pending))
            val next = pending.copy(owner = after.owner, repository = after.repository)
            require(current == pending || current == next)
            if (current != next) onboarding.storage.save(next, pending)
        }
        onboarding.storage.saveAddressUpdate(update.copy(complete = true), update)
    }

    private suspend fun activateSwitch(setup: StoredSyncSetup) {
        var intent = requireNotNull(onboarding.storage.activeSwitch(setup.accountId))
        require(intent.intentId == setup.switchIntentId && intent.stage == SyncSpaceSwitchStage.ACTIVATING)
        val frozen = requireNotNull(intent.target)
        require(
            frozen.copy(
                stage = setup.stage,
                confirmedBootstrapCommitSha = setup.confirmedBootstrapCommitSha,
                confirmedBootstrapTreeSha = setup.confirmedBootstrapTreeSha,
            ) == setup,
        ) { "sync target changed" }
        if (intent.targetConnection == null) {
            verifySwitch(intent)
            val descriptor = setup.material.material().descriptor
            val existing = onboarding.storage.connection(descriptor.spaceId, descriptor.generation)
            require(
                existing == null || (
                    existing.accountId == setup.accountId &&
                        existing.repositoryId == setup.repositoryId && existing.material == setup.material &&
                        existing.repository() == setup.repository()
                    ),
            )
            val actor = handler.await {
                sync_journalQueries.getCurrentActor(descriptor.spaceId, descriptor.generation).executeAsOneOrNull()
            }
            require(actor == null || (actor.actor_id == existing?.actorId && actor.epoch == existing.epoch))
            val target = StoredSyncConnection(
                accountId = setup.accountId, accountLogin = setup.accountLogin,
                repositoryId = setup.repositoryId, owner = setup.owner, repository = setup.repository,
                branch = setup.branch, material = setup.material,
                actorId = actor?.actor_id ?: UUID.randomUUID().toString(), epoch = actor?.epoch ?: 1,
                switchIntentId = intent.intentId,
            )
            val next = intent.copy(targetConnection = target)
            onboarding.storage.saveSwitch(next, intent)
            intent = next
        }
        finishSwitchActivation(intent)
    }

    private suspend fun finishSwitchActivation(intent: StoredSyncSpaceSwitch) {
        val target = requireNotNull(intent.targetConnection)
        val setup = requireNotNull(intent.target)
        val old = intent.oldConnection.material.material().descriptor
        val descriptor = target.material.material().descriptor
        val active = requireNotNull(rawConnection())
        require(
            (active.spaceId == old.spaceId && active.generation == old.generation) ||
                (active.spaceId == descriptor.spaceId && active.generation == descriptor.generation),
        )
        val currentOld = requireNotNull(onboarding.storage.connection(old.spaceId, old.generation))
        require(currentOld.snapshotManifestBinding().connectionRevision == intent.oldBindingRevision)
        val existing = onboarding.storage.connection(descriptor.spaceId, descriptor.generation)
        reviseSourceBinding {
            if (existing != target) {
                require(
                    existing == null || (
                        existing.accountId == target.accountId &&
                            existing.repositoryId == target.repositoryId && existing.material == target.material &&
                            existing.repository() == target.repository()
                        ),
                )
                onboarding.storage.bind(target, existing)
            }
            baseline.switchAndImport(
                intent.intentId,
                old.spaceId,
                old.generation,
                descriptor.spaceId,
                descriptor.generation,
                target.repository(),
                target.actorId,
                target.epoch,
            )
        }
        val checkpoint = requireNotNull(onboarding.storage.setupFor(setup))
        if (checkpoint.stage != SyncInitializationStage.CONNECTED) {
            onboarding.storage.save(
                checkpoint.copy(stage = SyncInitializationStage.CONNECTED),
                checkpoint,
            )
        }
        val completed = intent.copy(stage = SyncSpaceSwitchStage.COMPLETE)
        try {
            onboarding.storage.saveSwitch(completed, intent)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (onboarding.storage.switchIntent(intent.intentId) != completed) throw failure
        }
    }

    init {
        if (preferences.scheduleAnchor.get() == 0L) preferences.scheduleAnchor.set(clock())
    }

    suspend fun stopPanel() {
        if (panelDelegate.isInitialized()) panelDelegate.value.stop()
    }

    suspend fun finishCredentialRotation() = refresher.finishRotations()

    private val localResumeMutex = Mutex()
    private val localProjectionLock = Any()
    private var localProjectionEpoch = 0L
    private var localProjectionJob: Job? = null
    private var localProjectionRunId: String? = null

    @Volatile private var localProjectionStopping = false

    @Volatile private var localProjectionStoppedRunId: String? = null

    @Volatile private var localProjectionNotBefore: Pair<String, Long>? = null

    private fun localProjectionDeadline(run: SyncRunSnapshot): Long =
        localProjectionNotBefore?.takeIf { it.first == run.runId }?.second ?: 0L

    private data class LocalProjectionStop(val job: Job?)

    private fun requestLocalProjectionStop(
        expectedRunId: String? = null,
        requireMatch: Boolean = false,
    ): LocalProjectionStop? = synchronized(localProjectionLock) {
        if (requireMatch && localProjectionRunId != null && localProjectionRunId != expectedRunId) {
            return null
        }
        localProjectionStopping = true
        localProjectionEpoch++
        localProjectionRunId?.let { localProjectionStoppedRunId = it }
        LocalProjectionStop(localProjectionJob)
    }

    private suspend fun stopLocalProjection() {
        requireNotNull(requestLocalProjectionStop()).job?.cancelAndJoin()
    }

    private suspend fun isResumable(run: SyncRunSnapshot): Boolean = run.state in RESUMABLE_STATES ||
        (run.state == SyncRunState.PARTIAL && runStore.hasPlannedWork(run.runId)) ||
        (isLocalProjectionCandidate(run) && runStore.hasAcceptedLocalReceipts(run.runId)) ||
        runStore.hasLegacyUploadReconciliation(run.runId)

    private fun isLocalProjectionCandidate(run: SyncRunSnapshot): Boolean =
        run.phase == SyncRunPhase.MERGING && (
            (
                run.ownerSession == null && run.state == SyncRunState.BLOCKED &&
                    run.stopReason in setOf("UNKNOWN", "local_projection_storage")
                ) ||
                (run.ownerSession == null && run.state == SyncRunState.WAITING_RETRY && run.stopReason == "STORAGE") ||
                (
                    run.state in setOf(SyncRunState.RUNNING, SyncRunState.WAITING_SYSTEM) &&
                        run.stopReason == "local_projection"
                    )
            )

    private val mutableAuthorizationVerificationRevision = MutableStateFlow(0L)
    val authorizationVerificationRevision: StateFlow<Long> = mutableAuthorizationVerificationRevision
    private var authorizationCheckBinding: String? = null
    private var authorizationCheckFallback: Pair<VerifiedAuthorizationRejection, Long>? = null
    private data class VerifiedAuthorizationRejection(val binding: String, val revision: Long?, val epoch: Long)
    private var verifiedAuthorizationRejection: VerifiedAuthorizationRejection? = null

    private suspend fun authorizationRecoveryTarget(connection: SyncConnection): StoredSyncConnection? {
        return try {
            if (!connection.enabled || connection.unsupportedFormat) return null
            val stored = onboarding.storage.connection(connection.spaceId, connection.generation) ?: return null
            val recovery = onboarding.storage.recovery(stored)
            if (recovery?.reason != SyncSpaceRecoveryReason.AUTHORIZATION_REQUIRED) return null
            if (onboarding.storage.activeSwitch(stored.accountId)?.stage in
                setOf(SyncSpaceSwitchStage.PREPARING, SyncSpaceSwitchStage.ACTIVATING)
            ) {
                return null
            }
            val proof = VerifiedAuthorizationRejection(
                stored.snapshotManifestBinding().connectionRevision,
                credentials.read()?.revision,
                credentials.authorizationEpoch.value,
            )
            if (verifiedAuthorizationRejection == proof) return null
            stored
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Unknown/future recovery or credential records remain gated by recoveryBlocked.
            null
        }
    }

    private suspend fun authorizationRecheckDeadline(stored: StoredSyncConnection): Long {
        val binding = stored.snapshotManifestBinding().connectionRevision
        val observation = onboarding.storage.recoveryObservation(stored)
        val revision = credentials.read()?.revision
        val saved = observation?.takeIf {
            it.credentialRevision == revision && it.lastCheckProblem == SyncRunProblem.NETWORK
        }?.lastCheckedAtMillis?.let { it + AUTHORIZATION_RECHECK_DELAY_MILLIS } ?: 0L
        val key = VerifiedAuthorizationRejection(binding, revision, credentials.authorizationEpoch.value)
        return maxOf(
            saved,
            authorizationCheckFallback?.takeIf { it.first == key }?.second ?: 0L,
            authorizationNotBeforeMillis(),
            runStore.accountHttpNotBefore(stored.accountId),
        )
    }

    /** Only fresh evidence in this runtime can display a definite authorization rejection. */
    private suspend fun authorizationVerificationFor(stored: StoredSyncConnection): SyncAuthorizationVerification? {
        val binding = stored.snapshotManifestBinding().connectionRevision
        if (authorizationCheckBinding == binding) return SyncAuthorizationVerification.CHECKING
        val proof = VerifiedAuthorizationRejection(
            binding,
            credentials.read()?.revision,
            credentials.authorizationEpoch.value,
        )
        if (verifiedAuthorizationRejection == proof) return null
        val observation = onboarding.storage.recoveryObservation(stored)
        return if (observation?.lastCheckProblem != null && observation.credentialRevision == proof.revision) {
            SyncAuthorizationVerification.WAITING_NETWORK
        } else {
            SyncAuthorizationVerification.CHECKING
        }
    }

    /** A binding-scoped, read-only health check; it never resumes a user pause or publishes Git objects. */
    suspend fun recheckAuthorizationIfNeeded(): Boolean = try {
        connectionMutex.withLock { recheckAuthorizationLocked() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        diagnosticJournal?.record(SyncJournalEventKind.EXCEPTION, SyncJournalStage.AUTHORIZATION, failure = failure)
        mutableAuthorizationVerificationRevision.update { it + 1 }
        false
    }

    private suspend fun recheckAuthorizationLocked(): Boolean {
        if (coordinator.activity.value.running || localProjectionStopping) return false
        val connection = rawConnection() ?: return false
        val stored = authorizationRecoveryTarget(connection) ?: return false
        if (authorizationRecheckDeadline(stored) > clock()) return true
        val binding = stored.snapshotManifestBinding().connectionRevision
        val initialCredential = credentials.read()
        val initialCredentialRevision = initialCredential?.revision
        val epoch = credentials.authorizationEpoch.value
        authorizationCheckBinding = binding
        verifiedAuthorizationRejection = null
        mutableAuthorizationVerificationRevision.update { it + 1 }
        return try {
            var checked: SyncSpaceRecoveryCheck
            try {
                // Local absence/expiry cannot prove whether the configured GitHub route is usable.
                val credential = initialCredential
                val url = endpoints.apiBaseUrl.trimEnd('/') + "/user"
                val http = mihon.data.sync.http.SyncHttpClient(
                    productionClient,
                    setOf(url.toHttpUrl().host),
                    requestGate = accountHttpRequestGate(stored.accountId),
                    diagnosticContext = diagnosticJournal?.let {
                        SyncJournalContext(it, SyncJournalStage.AUTHORIZATION)
                    },
                )
                val response = http.execute(
                    http.request(
                        url,
                        "GET",
                        headers = buildMap {
                            put("Accept", "application/vnd.github+json")
                            credential?.credential?.accessToken?.let { put("Authorization", "Bearer $it") }
                        },
                    ),
                )
                if (response.code !in 200..299 && response.code !in setOf(401, 403)) {
                    response.requireSyncSuccess()
                }
                if (response.code == 403) {
                    try {
                        response.requireSyncSuccess()
                    } catch (failure: mihon.data.sync.http.SyncHttpException) {
                        if (failure.failureClass == mihon.data.sync.http.SyncHttpFailureClass.RATE_LIMITED) {
                            throw failure
                        }
                    }
                }
                val shapeValid = runCatching {
                    val body = Json.parseToJsonElement(response.body.decodeToString()) as? JsonObject
                    if (response.code in 200..299) {
                        val login = body?.get("login") as? JsonPrimitive
                        body?.get("id")?.jsonPrimitive?.longOrNull?.let { it > 0 } == true &&
                            login?.isString == true && login.content.matches(Regex("[A-Za-z0-9-]{1,39}"))
                    } else {
                        val message = body?.get("message") as? JsonPrimitive
                        val documentationField = body?.get("documentation_url") as? JsonPrimitive
                        val documentation = documentationField?.content?.toHttpUrlOrNull()
                        message?.isString == true && message.content.isNotBlank() &&
                            documentation?.isHttps == true && documentation.host == "docs.github.com"
                    }
                }.getOrDefault(false)
                if (!shapeValid) {
                    throw mihon.data.sync.http.SyncHttpException(
                        code = response.code,
                        message = "authorization route response malformed",
                        retryable = true,
                        failureClass = mihon.data.sync.http.SyncHttpFailureClass.NETWORK,
                    )
                }
                checked = checkSpace(
                    connection,
                    stored,
                    accessTokenRejected = credential != null && response.code == 401,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                diagnosticJournal?.record(
                    SyncJournalEventKind.EXCEPTION,
                    SyncJournalStage.AUTHORIZATION,
                    failure = failure,
                )
                checked = SyncSpaceRecoveryCheck(problem = failure.syncProblem())
            }
            // An explicit new login or a replaced binding invalidates every result from this check.
            val currentConnection = rawConnection() ?: return true
            val current = onboarding.storage.connection(connection.spaceId, connection.generation) ?: return true
            if (currentConnection.spaceId != connection.spaceId ||
                currentConnection.generation != connection.generation ||
                current.snapshotManifestBinding().connectionRevision != binding ||
                credentials.authorizationEpoch.value != epoch
            ) {
                return true
            }
            val revision = credentials.read()?.revision
            val evidenceRevision = checked.authorizationCredentialRevision ?: initialCredentialRevision
            if (revision != evidenceRevision) return true
            val next = clock() + AUTHORIZATION_RECHECK_DELAY_MILLIS
            authorizationCheckFallback = VerifiedAuthorizationRejection(binding, revision, epoch) to next
            val authorizationRejected = checked.recovery?.reason == SyncSpaceRecoveryReason.AUTHORIZATION_REQUIRED
            onboarding.storage.updateRecoveryObservation(current) {
                it.copy(
                    lastCheckedAtMillis = clock(),
                    lastCheckSucceeded = checked.problem == null,
                    lastCheckProblem = checked.problem,
                    lastCheckReason = checked.recovery?.reason,
                    credentialRevision = revision,
                    authorization = if (authorizationRejected) SyncRecoveryAuthorization.IDLE else it.authorization,
                    authorizationConfirmedAtMillis = it.authorizationConfirmedAtMillis.takeUnless { _ ->
                        it.credentialRevision != revision || authorizationRejected
                    },
                )
            }
            if (checked.problem == null) {
                if (checked.recovery == null) {
                    // Keep the secure gate until the conditional DB transition is durable.
                    // A concurrent user pause cannot be overwritten by this query.
                    runStore.active(connection.spaceId, connection.generation)?.let {
                        runStore.queueVerifiedAuthorizationRecovery(it.runId)
                    }
                }
                if (credentials.authorizationEpoch.value != epoch || credentials.read()?.revision != revision) {
                    return true
                }
                onboarding.storage.setRecovery(current, checked.recovery?.reason)
                if (checked.recovery?.reason == SyncSpaceRecoveryReason.AUTHORIZATION_REQUIRED) {
                    verifiedAuthorizationRejection = VerifiedAuthorizationRejection(binding, revision, epoch)
                }
            }
            diagnosticJournal?.record(
                SyncJournalEventKind.AUTHORIZATION,
                SyncJournalStage.AUTHORIZATION,
                code = when (checked.recovery?.reason) {
                    SyncSpaceRecoveryReason.AUTHORIZATION_REQUIRED -> SyncJournalCode.AUTHORIZATION
                    SyncSpaceRecoveryReason.SPACE_UNAVAILABLE -> SyncJournalCode.SPACE_UNAVAILABLE
                    SyncSpaceRecoveryReason.SPACE_DATA_INVALID -> SyncJournalCode.INVALID_DATA
                    SyncSpaceRecoveryReason.SWITCH_PENDING -> SyncJournalCode.FAILED
                    null -> when (checked.problem) {
                        null -> SyncJournalCode.SUCCESS
                        SyncRunProblem.NETWORK -> SyncJournalCode.WAITING_RETRY
                        SyncRunProblem.STORAGE -> SyncJournalCode.STORAGE
                        else -> SyncJournalCode.FAILED
                    }
                },
                networkPhase = checked.networkPhase,
                httpStatus = checked.httpStatus,
            )
            true
        } finally {
            authorizationCheckBinding = null
            mutableAuthorizationVerificationRevision.update { it + 1 }
        }
    }

    /** Resumes only an accepted system-interrupted run; a user pause remains paused. */
    suspend fun hasResumableRun(): Boolean {
        val connection = connection() ?: return false
        if (authorizationRecoveryTarget(connection) != null) return true
        if (recoveryBlocked(connection)) return false
        return runStore.active(connection.spaceId, connection.generation)?.let {
            connection.enabled && !connection.unsupportedFormat && isResumable(it)
        } == true
    }

    /** Returns whether an accepted automatic run is allowed to make its next attempt now. */
    suspend fun isRecoveryDue(): Boolean = scheduledRecoveryDelayMillis() == 0L

    /** Delay used when the platform schedules the durable recovery wake-up. */
    suspend fun recoveryDelayMillis(): Long = scheduledRecoveryDelayMillis(includeSourceSessions = false) ?: 0L

    /** Null means there is no authorized work to schedule. */
    suspend fun scheduledRecoveryDelayMillis(includeSourceSessions: Boolean = true): Long? {
        val connection = connection() ?: return null
        if (!connection.enabled || connection.unsupportedFormat) return null
        authorizationRecoveryTarget(connection)?.let {
            return (authorizationRecheckDeadline(it) - clock()).coerceAtLeast(0L)
        }
        if (recoveryBlocked(connection)) return null
        val run = runStore.active(connection.spaceId, connection.generation)
        val retryAt = if (run != null) {
            if (!isResumable(run)) return null
            maxOf(run.nextRetryAt, localProjectionDeadline(run))
        } else {
            if (!includeSourceSessions || authSourceSessionPort == null) return null
            connectionMutex.withLock {
                if (rawConnection() != connection || recoveryBlocked(connection) ||
                    runStore.active(connection.spaceId, connection.generation) != null ||
                    automaticRetryExhausted(connection)
                ) {
                    return@withLock null
                }
                sourceRecoveryDueAt(connection)
            } ?: return null
        }
        return (maxOf(retryAt, scheduledAccountHttpNotBefore(connection)) - clock()).coerceAtLeast(0L)
    }

    private suspend fun automaticRetryExhausted(connection: SyncConnection): Boolean =
        runStore.latest(connection.spaceId, connection.generation)?.let {
            it.state == SyncRunState.FAILED && it.stopReason == "retry_exhausted"
        } == true

    private suspend fun accountHttpNotBefore(connection: SyncConnection): Long =
        try {
            onboarding.storage.connection(connection.spaceId, connection.generation)
                ?.let { runStore.accountHttpNotBefore(it.accountId) }
                ?: 0L
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw SyncSecureStoreException()
        }

    private suspend fun scheduledAccountHttpNotBefore(connection: SyncConnection): Long =
        try {
            accountHttpNotBefore(connection)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            0L
        }

    /** Must be evaluated while the active connection is serialized. It performs no Git I/O. */
    private suspend fun authorizedSourceBinding(connection: SyncConnection): StoredSyncConnection? {
        if (authSourceSessionPort == null || !connection.enabled || connection.unsupportedFormat ||
            connection.protectionMode != "password"
        ) {
            return null
        }
        val stored = onboarding.storage.connection(connection.spaceId, connection.generation) ?: return null
        if (stored.repository() != connection.repository) return null
        val actor = handler.await {
            sync_journalQueries.getCurrentActor(connection.spaceId, connection.generation).executeAsOneOrNull()
        } ?: return null
        return stored.takeIf { actor.actor_id == it.actorId && actor.epoch == it.epoch }
    }

    private suspend fun sourceRecoveryDueAt(connection: SyncConnection): Long? {
        val stored = authorizedSourceBinding(connection) ?: return null
        val material = stored.material.material()
        if (sourceSessions.hasAuthorizedQueuedPublish(material, stored.actorId)) return 0L
        val dirty = dirtySourceSessions?.takeIf { it.connection == connection }
            ?: return null
        val version = localCookieAuthorizationVersion()
        val authorized = sourceSessions.authorizedLocalChanges(material.descriptor, dirty.scopes.keys)
        if (localCookieAuthorizationVersion() != version) return null
        return dirty.scopes.entries.filter { (scope, state) ->
            state.retries <= RETRY_DELAYS.size && state.authorizationVersion == version &&
                state.stamp == authorized[scope]
        }.minOfOrNull { it.value.nextRetryAt }
    }

    private fun finishLocalSourceChanges(connection: SyncConnection, retryable: Set<String>) {
        val dirty = dirtySourceSessions?.takeIf { it.connection == connection } ?: return
        val retrying = dirty.scopes.filterKeys { it in retryable }.mapValues { (_, state) ->
            val delay = RETRY_DELAYS.getOrNull(state.retries) ?: 0L
            state.copy(retries = state.retries + 1, nextRetryAt = clock() + delay)
        }
        dirtySourceSessions = dirty.copy(scopes = retrying).takeIf { retrying.isNotEmpty() }
        if (retrying.values.any { it.retries <= RETRY_DELAYS.size }) mutableSourceSessionWake.value++
    }

    /** Resumes only an accepted system-interrupted run; a user pause remains paused. */
    suspend fun resumeIfNeeded(): Boolean {
        return localResumeMutex.withLock {
            if (localProjectionStopping) return false
            val localEpoch = synchronized(localProjectionLock) { localProjectionEpoch }
            val connection = connection() ?: return false
            if (authorizationRecoveryTarget(connection) != null) {
                recheckAuthorizationIfNeeded()
                if (recoveryBlocked(connection)) return true
            }
            if (recoveryBlocked(connection)) return false
            recoverPersistedSourceSessions(connection)
            if (runStore.active(connection.spaceId, connection.generation) == null) {
                completePendingSetupIfSettled()
            }
            var run = runStore.active(connection.spaceId, connection.generation)
            if (run == null) {
                val delayMillis = scheduledRecoveryDelayMillis() ?: return false
                if (delayMillis == 0L) coordinator.synchronize(SyncTrigger.RECOVERY)
                return true
            }
            if (localProjectionStoppedRunId == run.runId) return false
            if (isLocalProjectionCandidate(run)) return recoverLocalProjection(connection, run, localEpoch)
            if (runStore.hasLegacyUploadReconciliation(run.runId)) {
                if (!connection.enabled || connection.unsupportedFormat ||
                    !runStore.queueLegacyUploadReconciliation(run.runId)
                ) {
                    return false
                }
                run = runStore.get(run.runId) ?: return false
            }
            if (recoverLocalOrphanDecisions(connection, run)) return true
            if (settleLocalReceipts(connection.spaceId, connection.generation)) return true
            if (!isResumable(run)) return false
            if (maxOf(run.nextRetryAt, scheduledAccountHttpNotBefore(connection)) > clock()) return true
            if (!coordinator.activity.value.running && run.state in setOf(
                    SyncRunState.RUNNING,
                    SyncRunState.WAITING_NETWORK,
                    SyncRunState.WAITING_RETRY,
                )
            ) {
                runStore.releaseForRecovery(run.runId)
            }
            coordinator.synchronize(SyncTrigger.RECOVERY)
            true
        }
    }

    /** An old unclassified merge failure is probed locally before normal exchange can be resumed. */
    private suspend fun recoverLocalProjection(connection: SyncConnection, run: SyncRunSnapshot, epoch: Long): Boolean =
        coroutineScope {
            val task = async(start = CoroutineStart.LAZY) { recoverLocalProjectionOwned(connection, run) }
            val accepted = synchronized(localProjectionLock) {
                if (localProjectionStopping || localProjectionEpoch != epoch ||
                    localProjectionJob?.isCompleted == false
                ) {
                    false
                } else {
                    localProjectionJob = task
                    localProjectionRunId = run.runId
                    true
                }
            }
            if (!accepted) {
                task.cancel()
                return@coroutineScope false
            }
            try {
                task.await()
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                true
            } finally {
                synchronized(localProjectionLock) {
                    if (localProjectionJob === task) {
                        localProjectionJob = null
                        localProjectionRunId = null
                    }
                }
            }
        }

    private suspend fun recoverLocalProjectionOwned(connection: SyncConnection, run: SyncRunSnapshot): Boolean =
        connectionMutex.withLock {
            if (!connection.enabled || connection.unsupportedFormat) return@withLock false
            if (coordinator.activity.value.running || rawConnection() != connection) return@withLock false
            if (maxOf(run.nextRetryAt, localProjectionDeadline(run)) > clock()) return@withLock true
            trackLocalOperation(run.runId) {
                val owner = UUID.randomUUID().toString()
                try {
                    if (!runStore.claimLocalProjectionRecovery(run.runId, owner)) return@trackLocalOperation false
                    localStage(SyncOperationStage.CHECKING)
                    localStage(SyncOperationStage.ITEMS, 0.0)
                    projector.retryOrphanDecisions(connection.spaceId, connection.generation)
                    while (projector.project(connection.spaceId, connection.generation) == 50) {
                        kotlinx.coroutines.yield()
                    }
                    localStage(SyncOperationStage.ITEMS)
                    runStore.confirmReceived(run.runId, owner)
                    runStore.reconcilePublishedPlan(run.runId, owner)
                    val pending = projector.pending(connection.spaceId, connection.generation, limit = 1).isNotEmpty()
                    val unfinished =
                        runStore.hasUnconfirmedDownloads(run.runId, owner) || runStore.hasPlannedWork(run.runId)
                    localStage(SyncOperationStage.INTEGRITY)
                    runStore.finish(
                        run.runId,
                        if (pending || unfinished) SyncRunState.PARTIAL else SyncRunState.SUCCEEDED,
                        if (pending) {
                            "pending_decision"
                        } else if (unfinished) {
                            "projection_pending"
                        } else {
                            null
                        },
                        owner,
                    )
                } catch (cancelled: CancellationException) {
                    withContext(NonCancellable) {
                        runStore.finish(run.runId, SyncRunState.BLOCKED, "local_projection_storage", owner)
                    }
                    throw cancelled
                } catch (failure: Exception) {
                    diagnosticJournal?.record(
                        SyncJournalEventKind.EXCEPTION,
                        SyncJournalStage.MERGING,
                        run.runId,
                        failure = failure,
                        attemptId = run.attemptId + 1,
                        trigger = SyncTrigger.RECOVERY,
                    )
                    val deadline = clock() + LOCAL_DATABASE_RETRY_MILLIS
                    localProjectionNotBefore = run.runId to deadline
                    // The database may still be locked at claim/persist time. Preserve the old facts and
                    // keep an in-process cooldown if the durable deadline cannot yet be written.
                    try {
                        val current = runStore.get(run.runId)
                        if (current?.ownerSession == owner) {
                            val transient = failure.isRetryableSyncDatabaseFailure()
                            val nextState = if (transient) SyncRunState.WAITING_RETRY else SyncRunState.BLOCKED
                            val reason = if (transient) "STORAGE" else "local_projection_storage"
                            runStore.progress(
                                run.runId, SyncRunPhase.MERGING, current.processed, current.total,
                                current.completed, current.skipped, current.failed,
                                attemptId = current.attemptId, nextRetryAt = deadline,
                                state = nextState, reason = reason, ownerSession = owner,
                            )
                            runStore.finish(run.runId, nextState, reason, owner)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // No new authority is granted when storage cannot persist a recovery result.
                    }
                }
                true
            }
        }

    /** Retry only already persisted source sessions after the platform source catalog becomes ready. */
    suspend fun recoverPersistedSourceSessions() {
        val connection = connection() ?: return
        if (recoveryBlocked(connection)) return
        recoverPersistedSourceSessions(connection)
    }

    private suspend fun recoverPersistedSourceSessions(connection: SyncConnection) {
        if (!connection.enabled || connection.unsupportedFormat) return
        connectionMutex.withLock {
            val current = rawConnection()
            if (current?.enabled != true || current.spaceId != connection.spaceId ||
                current.generation != connection.generation || current.repository != connection.repository
            ) {
                return@withLock
            }
            val authorizationEpoch = credentials.authorizationEpoch.value
            val stored = onboarding.storage.connection(connection.spaceId, connection.generation)
            val actor = handler.await {
                sync_journalQueries.getCurrentActor(connection.spaceId, connection.generation).executeAsOneOrNull()
            }
            if (stored != null && stored.repository() == connection.repository &&
                actor?.actor_id == stored.actorId && actor.epoch == stored.epoch
            ) {
                val material = stored.material.material()
                sourceSessions.run(material, localOnly = true, nativeCommitUnderConnectionLock = true) {
                    val current = rawConnection()
                    current?.enabled == true && current.spaceId == connection.spaceId &&
                        current.generation == connection.generation && current.repository == connection.repository &&
                        credentials.authorizationEpoch.value == authorizationEpoch &&
                        onboarding.storage.connection(connection.spaceId, connection.generation) == stored &&
                        handler.await {
                            sync_journalQueries.getCurrentActor(connection.spaceId, connection.generation)
                                .executeAsOneOrNull()?.let {
                                    it.actor_id == stored.actorId && it.epoch == stored.epoch
                                } == true
                        }
                }
            }
        }
    }

    /** A local choice can complete an accepted receipt without loading connection secrets or contacting the server. */
    internal suspend fun settleLocalReceipts(spaceId: String, generation: Long): Boolean =
        handler.await(inTransaction = true) {
            val active = sync_journalQueries.getActiveSpace().executeAsOneOrNull()
            if (active?.space_id != spaceId || active.generation != generation) return@await false
            val run = runStore.active(spaceId, generation)
                ?.takeIf { it.state == SyncRunState.PARTIAL && it.ownerSession == null }
                ?: return@await false
            val confirmable = sync_runtimeQueries.getPendingRuntimeReceipts(run.runId).executeAsList().any {
                sync_inboxQueries.canConfirmReceivedBatch(spaceId, generation, it.batch_id).executeAsOneOrNull() != null
            }
            if (!confirmable) return@await false
            val owner = UUID.randomUUID().toString()
            if (!runStore.claim(run.runId, owner, run.attemptId + 1)) return@await false
            runStore.confirmReceived(run.runId, owner)
            val pending = sync_inboxQueries.countPendingDecisions(spaceId, generation).executeAsOne() > 0
            val unfinished = sync_runtimeQueries.hasUnfinishedRuntimePlan(run.runId).executeAsOneOrNull() != null ||
                runStore.hasUnconfirmedDownloads(run.runId, owner)
            sync_runtimeQueries.updateRuntimeStateOwned(
                if (unfinished || pending) SyncRunState.PARTIAL.name else SyncRunState.SUCCEEDED.name,
                if (pending) {
                    "pending_decision"
                } else if (unfinished) {
                    "projection_pending"
                } else {
                    null
                },
                null,
                clock(),
                run.runId,
                owner,
            )
            true
        }

    /** Repair only accepted local fields; a pending receipt alone never authorizes another network exchange. */
    private suspend fun recoverLocalOrphanDecisions(connection: SyncConnection, run: SyncRunSnapshot): Boolean =
        connectionMutex.withLock {
            if (coordinator.activity.value.running || rawConnection() != connection) return@withLock false
            val current = runStore.active(connection.spaceId, connection.generation)
                ?.takeIf { it.runId == run.runId && it.state == SyncRunState.PARTIAL && it.ownerSession == null }
                ?: return@withLock false
            if (!projector.hasOrphanDecisions(connection.spaceId, connection.generation)) return@withLock false
            val owner = UUID.randomUUID().toString()
            if (!runStore.claim(current.runId, owner, current.attemptId + 1)) return@withLock false
            trackLocalOperation(current.runId) {
                try {
                    localStage(SyncOperationStage.CHECKING)
                    localStage(SyncOperationStage.ITEMS, 0.0)
                    projector.retryOrphanDecisions(connection.spaceId, connection.generation)
                    while (projector.project(connection.spaceId, connection.generation) == 50) {
                        kotlinx.coroutines.yield()
                    }
                    localStage(SyncOperationStage.ITEMS)
                    runStore.confirmReceived(current.runId, owner)
                    val pending = projector.pending(connection.spaceId, connection.generation, limit = 1).isNotEmpty()
                    val unfinished = runStore.hasUnconfirmedDownloads(current.runId, owner) ||
                        runStore.hasPlannedWork(current.runId)
                    localStage(SyncOperationStage.INTEGRITY)
                    runStore.finish(
                        current.runId,
                        if (unfinished || pending) SyncRunState.PARTIAL else SyncRunState.SUCCEEDED,
                        if (pending) {
                            "pending_decision"
                        } else if (unfinished) {
                            "projection_pending"
                        } else {
                            null
                        },
                        owner,
                    )
                } catch (cancelled: CancellationException) {
                    withContext(NonCancellable) { runStore.releaseForRecovery(current.runId) }
                    throw cancelled
                } catch (failure: Exception) {
                    runStore.finish(current.runId, SyncRunState.PARTIAL, "projection_pending", owner)
                    throw failure
                }
                true
            }
        }

    suspend fun cancelSync() {
        try {
            stopLocalProjection()
            localProjectionStoppedRunId = connection()?.let { runStore.active(it.spaceId, it.generation)?.runId }
            connection()?.let { runStore.active(it.spaceId, it.generation)?.let { runStore.cancel(it.runId) } }
            coordinator.cancelAndJoin()
        } finally {
            localProjectionStopping = false
        }
    }

    private val pauseMutex = Mutex()

    suspend fun pauseSync(target: SyncPauseTarget? = null) = pauseMutex.withLock {
        val operationId = if (target == null) {
            coordinator.activity.value.operation?.takeIf { it.running }?.id
        } else {
            target.operationId
        }
        if (target != null && operationId == null && coordinator.activity.value.running) return@withLock
        if (target?.operationId != null &&
            coordinator.activity.value.operation?.id != target.operationId
        ) {
            return@withLock
        }
        val stop = requestLocalProjectionStop(target?.runId, requireMatch = target != null) ?: return@withLock
        try {
            stop.job?.cancelAndJoin()
            val active = handler.await { sync_journalQueries.getActiveSpace().executeAsOneOrNull() } ?: return@withLock
            if (target != null &&
                (active.space_id != target.spaceId || active.generation != target.generation)
            ) {
                return@withLock
            }
            val run = runStore.active(active.space_id, active.generation)
            if (target?.runId != null && run?.runId != target.runId) return@withLock
            if (target != null && coordinator.activity.value.running &&
                coordinator.activity.value.operation?.id != operationId
            ) {
                return@withLock
            }
            localProjectionStoppedRunId = run?.runId
            val session = run?.let { selected -> liveSession?.takeIf { it.belongsTo(selected.runId) } }
            session?.hold(SyncProgressHold.PAUSING)
            if (operationId != null) coordinator.cancelAndJoin(operationId)
            if (run != null && runStore.pauseIfActive(run)) {
                session?.hold(SyncProgressHold.PAUSED)
            }
        } finally {
            localProjectionStopping = false
        }
    }

    suspend fun accessToken(): String {
        if (credentials.read() == null) {
            throw GitHubAuthException(
                GitHubAuthFailure(GitHubAuthFailureReason.REVOKED, "GitHub authorization required", false),
            )
        }
        return refresher.refreshIfNeeded(CLIENT_ID).getOrElse {
            if (it is CancellationException) throw it
            if (it is GitHubAuthException) throw it
            throw SyncSecureStoreException()
        }.credential.accessToken
    }

    suspend fun connection(): SyncConnection? = connectionFacts().projection

    private suspend fun rawConnection(): SyncConnection? = rawConnectionFacts().projection

    /** Shares the production raw lookup and decoder without reading authorization credentials. */
    internal suspend fun connectionFacts(): SyncConnectionFacts {
        recoverLocalConnectionIfIdle()
        return rawConnectionFacts()
    }

    private suspend fun recoverLocalConnectionIfIdle() {
        if (!connectionMutex.tryLock()) return
        try {
            recoverSwitchActivation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Keep the old local projection readable. Recovery checks still fail closed and report storage trouble.
        } finally {
            connectionMutex.unlock()
        }
    }

    /** Pure lookup for diagnostics: capture the active identity before decoding its sealed binding. */
    internal suspend fun rawConnectionFacts(): SyncConnectionFacts {
        val active = handler.await { sync_journalQueries.getActiveSpace().executeAsOneOrNull() }
            ?: return SyncConnectionFacts(null, null, SyncBindingDecode.MISSING)
        var decode = SyncBindingDecode.MISSING
        val stored = try {
            onboarding.storage.connection(active.space_id, active.generation)?.also { decode = SyncBindingDecode.OK }
        } catch (_: UnsupportedSyncSpace) {
            decode = SyncBindingDecode.UNSUPPORTED
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            decode = SyncBindingDecode.READ_FAILED
            null
        }
        val unsupported = decode == SyncBindingDecode.UNSUPPORTED
        val projection = SyncConnection(
            active.space_id,
            active.generation,
            SyncRepository(active.repository_owner, active.repository_name, active.repository_branch),
            active.exchange_enabled && !unsupported && repositoryScope.accepts(active.repository_name),
            stored?.material?.material()?.descriptor?.mode,
            stored?.accountLogin,
            unsupportedFormat = unsupported && active.exchange_enabled,
        )
        return SyncConnectionFacts(projection, active.exchange_enabled, decode)
    }

    internal suspend fun diagnosticPending(connection: SyncConnection): Pair<Long, Long> = handler.await {
        sync_inboxQueries.countPendingDecisions(connection.spaceId, connection.generation).executeAsOne() to
            sync_importQueries.countPendingImports(connection.spaceId, connection.generation).executeAsOne()
    }

    /** Reads local durable facts only; network authorization is rechecked when work resumes. */
    internal suspend fun pendingSetup(connection: SyncConnection): StoredSyncSetup? {
        if (!connection.enabled || connection.unsupportedFormat) return null
        val stored = onboarding.storage.connection(connection.spaceId, connection.generation) ?: return null
        if (stored.repository() != connection.repository) return null
        return onboarding.storage.pendingForConnection(stored)?.takeIf {
            // A crash can follow the DB commit but precede the final connected-marker CAS.
            it.repositoryId == stored.repositoryId && it.repository() == stored.repository() &&
                it.material == stored.material
        }
    }

    /** Completes a connected setup after its durable import queue has drained. */
    internal suspend fun completePendingSetupIfSettled(): Boolean {
        val connection = connection() ?: return false
        return completePendingSetupIfSettled(connection)
    }

    private suspend fun completePendingSetupIfSettled(connection: SyncConnection): Boolean {
        val setup = pendingSetup(connection) ?: return false
        val latest = runStore.latest(connection.spaceId, connection.generation)
        if (latest?.state != SyncRunState.SUCCEEDED) return false
        val remaining = handler.await {
            sync_importQueries.countPendingImports(connection.spaceId, connection.generation).executeAsOne()
        }
        if (remaining != 0L) return false
        onboarding.complete(setup)
        return true
    }

    suspend fun disconnect() {
        coordinator.cancelAndJoin()
        liveSession = null
        mutableLiveProgress.value = null
        connectionMutex.withLock {
            reviseSourceBinding {
                rawConnection()?.let {
                    runStore.active(it.spaceId, it.generation)?.let { run -> runStore.cancel(run.runId) }
                    SyncLocalJournal(handler).disconnect(it.spaceId, it.generation)
                }
                credentials.clear()
            }
        }
    }

    /** A persisted decision belongs to the exact sealed binding revision, never merely a repository name. */
    suspend fun spaceRecovery(): SyncSpaceRecovery? {
        recoverLocalConnectionIfIdle()
        return rawConnection()?.let { recoveryFor(it) }
    }

    private suspend fun recoveryFor(connection: SyncConnection): SyncSpaceRecovery? {
        if (!connection.enabled || connection.unsupportedFormat) return null
        val stored = onboarding.storage.connection(connection.spaceId, connection.generation) ?: return null
        onboarding.storage.addressUpdate(connection.spaceId, connection.generation)?.let {
            if (!it.complete) throw SyncSecureStoreException()
        }
        val switching = onboarding.storage.activeSwitch(stored.accountId)
        val recovery = if (switching?.stage in setOf(SyncSpaceSwitchStage.PREPARING, SyncSpaceSwitchStage.ACTIVATING)) {
            SyncSpaceRecovery(SyncSpaceRecoveryReason.SWITCH_PENDING)
        } else {
            onboarding.storage.recovery(stored)
        } ?: return null
        val observation = recoveryObservation()
        if (observation == null) {
            return recovery.copy(
                authorizationVerification = if (recovery.reason == SyncSpaceRecoveryReason.AUTHORIZATION_REQUIRED) {
                    authorizationVerificationFor(stored)
                } else {
                    null
                },
            )
        }
        return recovery.copy(
            lastCheckedAtMillis = observation.lastCheckedAtMillis,
            lastCheckProblem = observation.lastCheckProblem,
            lastCheckReason = observation.lastCheckReason,
            lastCheckSucceeded = observation.lastCheckSucceeded,
            authorizationConfirmedAtMillis = observation.authorizationConfirmedAtMillis,
            authorizationVerification = if (recovery.reason == SyncSpaceRecoveryReason.AUTHORIZATION_REQUIRED) {
                authorizationVerificationFor(stored)
            } else {
                null
            },
        )
    }

    private suspend fun recoveryBlocked(connection: SyncConnection): Boolean = try {
        recoveryFor(connection) != null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // A corrupt/future secure decision must not become permission to start new work.
        true
    }

    /** Explicit recovery is read-only: authenticate, inspect the current App grant, then validate the fixed space. */
    suspend fun recheckSpace(authorizationRestore: Boolean = false): SyncSpaceRecoveryCheck {
        if (authorizationRestore) {
            val recovery = spaceRecovery()
            if (recovery?.reason != SyncSpaceRecoveryReason.AUTHORIZATION_REQUIRED) {
                return SyncSpaceRecoveryCheck(recovery)
            }
        } else {
            coordinator.cancelAndJoin()
        }
        return connectionMutex.withLock {
            recoverSwitchActivation()
            val connection = rawConnection() ?: return@withLock SyncSpaceRecoveryCheck()
            val stored = onboarding.storage.connection(connection.spaceId, connection.generation)
                ?: throw SyncSecureStoreException()
            val previousRecovery = try {
                onboarding.storage.recovery(stored)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@withLock SyncSpaceRecoveryCheck(problem = SyncRunProblem.STORAGE)
            }
            // The foreground scheduler can already have verified the newly accepted credential.
            // Reuse that outcome and leave any resumed run alone.
            if (authorizationRestore && previousRecovery?.reason != SyncSpaceRecoveryReason.AUTHORIZATION_REQUIRED) {
                return@withLock SyncSpaceRecoveryCheck(recoveryFor(connection))
            }
            val switching = onboarding.storage.activeSwitch(stored.accountId)
            if (switching?.stage == SyncSpaceSwitchStage.ACTIVATING) {
                return@withLock SyncSpaceRecoveryCheck(recoveryFor(connection), SyncRunProblem.STORAGE)
            }
            val checked = checkSpace(connection, stored, allowRename = true)
            if (checked.problem == null) {
                val current = requireNotNull(onboarding.storage.connection(connection.spaceId, connection.generation))
                if (previousRecovery?.reason == SyncSpaceRecoveryReason.AUTHORIZATION_REQUIRED &&
                    checked.recovery == null && checked.authorizationConfirmed &&
                    credentials.read()?.revision == checked.authorizationCredentialRevision
                ) {
                    runStore.active(connection.spaceId, connection.generation)?.let {
                        runStore.queueVerifiedAuthorizationRecovery(it.runId)
                    }
                }
                onboarding.storage.setRecovery(current, checked.recovery?.reason)
            }
            val current = requireNotNull(onboarding.storage.connection(connection.spaceId, connection.generation))
            val credentialRevision = credentials.read()?.revision
            val authorizationConfirmed = checked.authorizationConfirmed &&
                checked.authorizationCredentialRevision != null &&
                checked.authorizationCredentialRevision == credentialRevision
            try {
                onboarding.storage.updateRecoveryObservation(current) {
                    val authorizationRequired =
                        checked.recovery?.reason == SyncSpaceRecoveryReason.AUTHORIZATION_REQUIRED
                    it.copy(
                        lastCheckedAtMillis = clock(),
                        lastCheckSucceeded = checked.problem == null,
                        lastCheckProblem = checked.problem,
                        lastCheckReason = if (checked.problem == null) checked.recovery?.reason else it.lastCheckReason,
                        credentialRevision = credentialRevision,
                        authorizationConfirmedAtMillis = when {
                            authorizationRequired -> null
                            authorizationConfirmed -> clock()
                            it.credentialRevision != credentialRevision -> null
                            else -> it.authorizationConfirmedAtMillis
                        },
                        authorization = when {
                            authorizationRequired -> SyncRecoveryAuthorization.IDLE
                            authorizationConfirmed -> SyncRecoveryAuthorization.CONFIRMED
                            it.credentialRevision != credentialRevision -> SyncRecoveryAuthorization.IDLE
                            else -> it.authorization
                        },
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@withLock SyncSpaceRecoveryCheck(problem = SyncRunProblem.STORAGE)
            }
            val recovery = try {
                recoveryFor(requireNotNull(rawConnection()))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@withLock SyncSpaceRecoveryCheck(problem = SyncRunProblem.STORAGE)
            }
            checked.copy(recovery = recovery, authorizationConfirmed = authorizationConfirmed)
        }
    }

    private suspend fun checkSpace(
        connection: SyncConnection,
        stored: StoredSyncConnection,
        allowRename: Boolean = false,
        accessTokenRejected: Boolean = false,
    ): SyncSpaceRecoveryCheck {
        var authorizationConfirmed = false
        var authorizationCredentialRevision: Long? = null
        return try {
            val session = onboarding.session(stored.accountId)
            authorizationCredentialRevision =
                credentials.read()?.takeIf {
                    credentials.authorizationEpoch.value == session.authorizationEpoch
                }?.revision
            authorizationConfirmed = authorizationCredentialRevision != null
            val inventory = session.http.authorizedRepositoryObjects(stored.accountId)
            val matches = inventory.filter { it["id"]?.jsonPrimitive?.longOrNull == stored.repositoryId }
            require(matches.size <= 1)
            val repository = matches.singleOrNull()
                ?: return SyncSpaceRecoveryCheck(
                    SyncSpaceRecovery(SyncSpaceRecoveryReason.SPACE_UNAVAILABLE),
                    authorizationConfirmed = true,
                    authorizationCredentialRevision = authorizationCredentialRevision,
                )
            if (allowRename) {
                val name = repository["full_name"]?.jsonPrimitive?.content?.split('/')
                if (name != null && name.size == 2) {
                    val candidate = SyncRepository(name[0], name[1], connection.repository.branch)
                    if (candidate != connection.repository) {
                        // Repository identity and full authenticated content are checked before either local write.
                        onboarding.verifyRepository(session, candidate, stored.repositoryId)
                        val material = stored.material.material()
                        onboarding.transport(
                            session.accessToken,
                            material,
                            repositoryId = stored.repositoryId,
                            requestGate = accountHttpRequestGate(stored.accountId),
                        ).readSnapshot(
                            candidate,
                            material.descriptor.spaceId,
                            material.descriptor.generation,
                        ).getOrThrow()
                        require(candidate.owner.equals(session.account.login, ignoreCase = true))
                        val pending = onboarding.storage.pendingForConnection(stored)
                        require(pending == null || pending.stage == SyncInitializationStage.CONNECTED)
                        val update = StoredSyncAddressUpdate(
                            before = stored,
                            after = stored.copy(owner = candidate.owner, repository = candidate.name),
                            pendingBefore = pending,
                        )
                        val previous = onboarding.storage.addressUpdate(connection.spaceId, connection.generation)
                        require(previous == null || previous.complete)
                        onboarding.storage.saveAddressUpdate(update, previous)
                        recoverAddressUpdate()
                        return SyncSpaceRecoveryCheck(
                            spaceAddressUpdated = true,
                            authorizationConfirmed = authorizationConfirmed,
                            authorizationCredentialRevision = authorizationCredentialRevision,
                        )
                    }
                }
            }
            onboarding.verifyRepository(session, connection.repository, stored.repositoryId)
            onboarding.transport(
                session.accessToken,
                stored.material.material(),
                repositoryId = stored.repositoryId,
                requestGate = accountHttpRequestGate(stored.accountId),
            ).readSnapshot(connection.repository, connection.spaceId, connection.generation).getOrThrow()
            SyncSpaceRecoveryCheck(
                authorizationConfirmed = authorizationConfirmed,
                authorizationCredentialRevision = authorizationCredentialRevision,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val reason = when (failure) {
                is mihon.data.sync.http.SyncRequiredResourceUnavailable -> when (failure.resource) {
                    mihon.data.sync.http.SyncRequiredResource.REPOSITORY -> SyncSpaceRecoveryReason.SPACE_UNAVAILABLE
                    mihon.data.sync.http.SyncRequiredResource.SPACE_DATA -> SyncSpaceRecoveryReason.SPACE_DATA_INVALID
                }
                is mihon.data.sync.http.SyncHttpException -> when {
                    failure.code == 401 -> SyncSpaceRecoveryReason.AUTHORIZATION_REQUIRED
                    failure.code == 403 && !failure.retryable &&
                        failure.failureClass != mihon.data.sync.http.SyncHttpFailureClass.RATE_LIMITED ->
                        SyncSpaceRecoveryReason.SPACE_UNAVAILABLE
                    else -> null
                }
                is mihon.data.sync.transport.SyncRemoteDataInvalid,
                is mihon.domain.sync.crypto.SyncCryptoException,
                -> SyncSpaceRecoveryReason.SPACE_DATA_INVALID
                is GitHubAuthException -> if (failure.requiresReauthorization ||
                    (accessTokenRejected && failure.failure.reason == GitHubAuthFailureReason.REFRESH_CLIENT_REJECTED)
                ) {
                    SyncSpaceRecoveryReason.AUTHORIZATION_REQUIRED
                } else {
                    null
                }
                else -> null
            }
            if (reason != null) {
                SyncSpaceRecoveryCheck(
                    SyncSpaceRecovery(reason),
                    authorizationConfirmed =
                    authorizationConfirmed && reason != SyncSpaceRecoveryReason.AUTHORIZATION_REQUIRED,
                    authorizationCredentialRevision = authorizationCredentialRevision,
                    discoveryProblem = (failure as? SyncSetupException)?.problem,
                    networkPhase = (failure as? mihon.data.sync.http.SyncHttpException)?.networkPhase,
                    httpStatus = (failure as? mihon.data.sync.http.SyncHttpException)?.code,
                )
            } else {
                SyncSpaceRecoveryCheck(
                    problem = failure.syncProblem(),
                    authorizationConfirmed = authorizationConfirmed,
                    authorizationCredentialRevision = authorizationCredentialRevision,
                    discoveryProblem = (failure as? SyncSetupException)?.problem,
                    networkPhase = (failure as? mihon.data.sync.http.SyncHttpException)?.networkPhase,
                    httpStatus = (failure as? mihon.data.sync.http.SyncHttpException)?.code,
                )
            }
        }
    }

    override suspend fun exchange(trigger: SyncTrigger): SyncRunResult = connectionMutex.withLock {
        val operation = coordinator.activity.value.operation?.token
        coordinator.reportProgress(operation, SyncOperationStage.CHECKING, 0.0)
        diagnosticJournal?.record(
            SyncJournalEventKind.RUN_START,
            SyncJournalStage.RUNTIME,
            code = SyncJournalCode.BEGIN,
            trigger = trigger,
        )
        try {
            recoverSwitchActivation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            diagnosticJournal?.record(SyncJournalEventKind.EXCEPTION, SyncJournalStage.RECOVERY, failure = failure)
            // Preserve an unavailable binding's storage feedback while unknown intents remain a closed gate.
            val problem = if (rawConnectionFacts().decode == SyncBindingDecode.READ_FAILED) {
                SyncRunProblem.STORAGE
            } else {
                null
            }
            return@withLock SyncRunResult(
                if (problem == null) SyncRunStatus.SKIPPED else SyncRunStatus.FAILED,
                problem = problem,
            )
        }
        val connection = rawConnection()?.takeIf { it.enabled || it.unsupportedFormat }
            ?: return@withLock diagnosticSkip(SyncJournalCode.NO_CONNECTION, trigger = trigger)
        if (recoveryBlocked(
                connection,
            )
        ) {
            return@withLock diagnosticSkip(SyncJournalCode.RECOVERY_BLOCKED, trigger = trigger)
        }
        val active = runStore.active(connection.spaceId, connection.generation)
        if (trigger == SyncTrigger.MANUAL) localProjectionStoppedRunId = null
        if (trigger == SyncTrigger.MANUAL && active != null && runStore.hasLegacyUploadReconciliation(active.runId)) {
            if (!runStore.queueLegacyUploadReconciliation(active.runId)) {
                return@withLock diagnosticSkip(SyncJournalCode.CLAIM_REJECTED, active.runId, trigger)
            }
        }
        val sourceRecoveryVersion = if (trigger == SyncTrigger.RECOVERY && active == null) {
            localCookieAuthorizationVersion()
        } else {
            null
        }
        if (trigger == SyncTrigger.STARTUP && active != null) {
            // Startup is a recovery probe. It must never create a second run over a
            // paused, blocked, or still owned run; the scheduler will resume an
            // eligible run separately.
            return@withLock diagnosticSkip(SyncJournalCode.STARTUP_ACTIVE, active?.runId, trigger)
        }
        if (trigger == SyncTrigger.STARTUP && active == null && automaticRetryExhausted(connection)) {
            return@withLock diagnosticSkip(SyncJournalCode.RETRY_EXHAUSTED, active?.runId, trigger)
        }
        if (trigger == SyncTrigger.RECOVERY) {
            val ready = if (active == null) {
                sourceRecoveryDueAt(connection)?.let { it <= clock() } == true
            } else {
                isResumable(active)
            }
            if (!ready) return@withLock diagnosticSkip(SyncJournalCode.NOT_RESUMABLE, active?.runId, trigger)
        }
        if (trigger in setOf(SyncTrigger.RECOVERY, SyncTrigger.PERIODIC) &&
            active?.state in setOf(SyncRunState.PAUSED_USER, SyncRunState.BLOCKED)
        ) {
            return@withLock diagnosticSkip(SyncJournalCode.PAUSED_OR_BLOCKED, active?.runId, trigger)
        }
        if (trigger in setOf(SyncTrigger.RECOVERY, SyncTrigger.PERIODIC) &&
            active?.nextRetryAt?.takeIf { it > 0 }?.let { it > clock() } == true
        ) {
            return@withLock diagnosticSkip(SyncJournalCode.RETRY_NOT_DUE, active?.runId, trigger)
        }
        if (trigger in setOf(SyncTrigger.RECOVERY, SyncTrigger.PERIODIC) && active == null &&
            automaticRetryExhausted(connection)
        ) {
            return@withLock diagnosticSkip(SyncJournalCode.RETRY_EXHAUSTED, active?.runId, trigger)
        }
        if (trigger == SyncTrigger.MANUAL && active?.state == SyncRunState.BLOCKED) {
            runStore.finish(active.runId, SyncRunState.CANCELLED, "superseded_by_manual_retry")
        }
        val existing = active?.takeIf {
            it.state == SyncRunState.QUEUED ||
                (trigger in setOf(SyncTrigger.RECOVERY, SyncTrigger.PERIODIC) && isResumable(it)) ||
                (
                    trigger in setOf(SyncTrigger.MANUAL, SyncTrigger.PERIODIC) &&
                        it.state == SyncRunState.PARTIAL
                    ) ||
                (trigger == SyncTrigger.MANUAL && it.state == SyncRunState.RUNNING)
        }
        val run = existing ?: runStore.start(connection.spaceId, connection.generation, trigger)
        coordinator.reportProgress(operation, SyncOperationStage.CHECKING, runId = run.runId)
        coordinator.reportProgress(operation, SyncOperationStage.AUTHORIZATION, 0.0, run.runId)
        val accountNotBefore = try {
            if (connection.unsupportedFormat) 0L else accountHttpNotBefore(connection)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val problem = failure.syncProblem()
            runStore.finish(run.runId, SyncRunState.BLOCKED, problem.name)
            return@withLock SyncRunResult(SyncRunStatus.FAILED, problem = problem)
        }
        if (accountNotBefore > clock() && runStore.deferUntilAccountHttpGate(run.runId, accountNotBefore)) {
            return@withLock SyncRunResult(
                SyncRunStatus.FAILED,
                problem = SyncRunProblem.NETWORK,
                retryAfterMillis = accountNotBefore - clock(),
            )
        }
        val ownerSession = UUID.randomUUID().toString()
        val attemptId = run.attemptId + 1
        if (!runStore.claim(run.runId, ownerSession, attemptId)) {
            return@withLock diagnosticSkip(SyncJournalCode.CLAIM_REJECTED, run.runId, trigger)
        }
        val progressSession = if (progressTelemetryEnabled) {
            lateinit var current: SyncLiveProgressSession
            current = SyncLiveProgressSession(
                run.runId,
                mutableLiveProgress,
                canPublish = { liveSession === current },
                onWorkflowProgress = { fraction ->
                    coordinator.reportProgress(operation, SyncOperationStage.ITEMS, fraction, run.runId)
                },
                confirmedBaseline = run.confirmedItems.takeUnless {
                    existing != null && run.confirmedItems == 0L && run.downloaded > 0L
                },
            )
            liveSession = current
            runCatching { current.activate() }
            current
        } else {
            liveSession = null
            mutableLiveProgress.value = null
            null
        }
        if (existing != null && existing.state != SyncRunState.QUEUED) {
            progressSession?.hold(SyncProgressHold.RECOVERING)
        }
        val resumeProgress = runStore.get(run.runId)
        runStore.progress(
            run.runId,
            SyncRunPhase.CHECKING,
            run.processed,
            run.total,
            run.completed,
            run.skipped,
            run.failed,
            attemptId = attemptId,
            ownerSession = ownerSession,
        )
        var diagnosticStage = SyncJournalStage.AUTHORIZATION
        var result = try {
            preferences.lastAttempt.set(clock())
            val stored = onboarding.storage.connection(connection.spaceId, connection.generation)
                ?: throw SyncSecureStoreException()
            require(stored.repository() == connection.repository) { "sync repository binding changed" }
            diagnosticJournal?.record(
                SyncJournalEventKind.AUTHORIZATION,
                diagnosticStage,
                run.runId,
                SyncJournalCode.BEGIN,
                attemptId = attemptId,
                trigger = trigger,
            )
            val session = onboarding.session(
                stored.accountId,
                diagnosticRunId = run.runId,
                diagnosticAttemptId = attemptId,
                diagnosticTrigger = trigger,
            )
            diagnosticJournal?.record(
                SyncJournalEventKind.AUTHORIZATION,
                diagnosticStage,
                run.runId,
                SyncJournalCode.SUCCESS,
                attemptId = attemptId,
                trigger = trigger,
            )
            diagnosticStage = SyncJournalStage.SPACE_CHECK
            diagnosticJournal?.record(
                SyncJournalEventKind.SPACE_CHECK,
                diagnosticStage,
                run.runId,
                SyncJournalCode.BEGIN,
                attemptId = attemptId,
                trigger = trigger,
            )
            onboarding.verifyRepository(session, connection.repository, stored.repositoryId)
            diagnosticJournal?.record(
                SyncJournalEventKind.SPACE_CHECK,
                diagnosticStage,
                run.runId,
                SyncJournalCode.SUCCESS,
                attemptId = attemptId,
                trigger = trigger,
            )
            coordinator.reportProgress(operation, SyncOperationStage.AUTHORIZATION, runId = run.runId)
            diagnosticStage = SyncJournalStage.EXCHANGE
            val actor = handler.await {
                sync_journalQueries.getCurrentActor(connection.spaceId, connection.generation).executeAsOne()
            }
            if (stored.actorId != actor.actor_id || stored.epoch != actor.epoch) throw SyncSecureStoreException()
            val material = stored.material.material()
            val verifiedDescriptor = stored.material.descriptor
            val exchangeTransport = onboarding.transport(
                session.accessToken,
                material,
                repositoryId = stored.repositoryId,
                manifestStore = SyncSnapshotManifestStore(handler),
                manifestBinding = stored.snapshotManifestBinding(),
                persistentObjectCacheDirectory = persistentObjectCacheDirectory,
                requestGate = accountHttpRequestGate(stored.accountId),
                bodyObserver = progressSession,
                diagnosticContext = diagnosticJournal?.let {
                    SyncJournalContext(it, SyncJournalStage.EXCHANGE, run.runId, attemptId, trigger)
                },
            )
            val retryableSourceChanges = mutableSetOf<String>()
            sourceSessions.run(
                material = material,
                nativeCommitUnderConnectionLock = true,
                exchangeContext = SourceSessionExchangeContext(
                    repository = connection.repository,
                    actorId = actor.actor_id,
                    material = material,
                    transport = exchangeTransport,
                    reportTransientFailure = { retryableSourceChanges += it },
                ),
            ) {
                val current = rawConnection()
                current?.enabled == true && current.spaceId == connection.spaceId &&
                    current.generation == connection.generation && current.repository == connection.repository &&
                    credentials.authorizationEpoch.value == session.authorizationEpoch &&
                    (sourceRecoveryVersion == null || sourceRecoveryVersion == localCookieAuthorizationVersion()) &&
                    onboarding.storage.connection(connection.spaceId, connection.generation)?.material?.descriptor ==
                    verifiedDescriptor
            }
            // Local observation enters under the same connection lock. Writes arriving during this
            // exchange will be admitted as the next batch after the lock is released.
            finishLocalSourceChanges(connection, retryableSourceChanges)
            SyncDatabaseExchange(
                handler,
                baseline,
                projector,
                exchangeTransport,
                spaceMaterial = material,
                allowImport = { !preferences.importPaused.get() },
                progress = runStore.reporter(run.runId, ownerSession),
                initialUploaded = resumeProgress?.uploaded ?: 0,
                initialDownloaded = resumeProgress?.downloaded ?: 0,
                uploadedBaseline = resumeProgress?.uploadedBaseline ?: 0,
                downloadedBaseline = resumeProgress?.downloadedBaseline ?: 0,
                reconcileTotalsOnStart = existing != null && existing.state != SyncRunState.QUEUED,
                metrics = syncMetrics,
                snapshotOwner = SyncSnapshotWriteOwner(run.runId, ownerSession, attemptId),
                allowPublish = !runStore.requiresUploadReconciliation(run.runId),
                liveProgress = progressSession,
                onOperationProgress = { stage, fraction ->
                    coordinator.reportProgress(operation, stage, fraction, run.runId)
                },
                diagnosticContext = diagnosticJournal?.let {
                    SyncJournalContext(it, SyncJournalStage.EXCHANGE, run.runId, attemptId, trigger)
                },
            )
                .exchange(connection.spaceId, connection.generation, connection.repository)
        } catch (cancelled: CancellationException) {
            diagnosticJournal?.record(
                SyncJournalEventKind.TERMINAL,
                diagnosticStage,
                run.runId,
                SyncJournalCode.CANCELLED,
                attemptId = attemptId,
                trigger = trigger,
            )
            withContext(NonCancellable) {
                val current = runStore.get(run.runId)
                if (current?.state !in setOf(SyncRunState.PAUSED_USER, SyncRunState.CANCELLED)) {
                    runStore.finish(run.runId, SyncRunState.WAITING_SYSTEM, "cancelled", ownerSession)
                }
            }
            throw cancelled
        } catch (failure: Exception) {
            diagnosticJournal?.record(
                SyncJournalEventKind.EXCEPTION,
                diagnosticStage,
                run.runId,
                failure = failure,
                attemptId = attemptId,
                trigger = trigger,
                networkPhase = (failure as? mihon.data.sync.http.SyncHttpException)?.networkPhase,
                httpStatus = (failure as? mihon.data.sync.http.SyncHttpException)?.code,
            )
            SyncRunResult(
                SyncRunStatus.FAILED,
                problem = failure.syncProblem(),
                retryAfterMillis = LOCAL_DATABASE_RETRY_MILLIS.takeIf { failure.isRetryableSyncDatabaseFailure() },
                networkPhase = (failure as? mihon.data.sync.http.SyncHttpException)?.networkPhase,
                httpStatus = (failure as? mihon.data.sync.http.SyncHttpException)?.code,
            )
        }
        if (!connection.unsupportedFormat && result.problem in setOf(
                SyncRunProblem.SPACE_UNAVAILABLE,
                SyncRunProblem.AUTHORIZATION,
                SyncRunProblem.INVALID_DATA,
            )
        ) {
            val stored = onboarding.storage.connection(connection.spaceId, connection.generation)
                ?: throw SyncSecureStoreException()
            val checked = checkSpace(connection, stored)
            if (checked.recovery != null) {
                onboarding.storage.setRecovery(stored, checked.recovery.reason)
                result = result.copy(
                    problem = when (checked.recovery.reason) {
                        SyncSpaceRecoveryReason.AUTHORIZATION_REQUIRED -> SyncRunProblem.AUTHORIZATION
                        SyncSpaceRecoveryReason.SPACE_DATA_INVALID -> SyncRunProblem.INVALID_DATA
                        else -> SyncRunProblem.SPACE_UNAVAILABLE
                    },
                )
            } else if (result.problem == SyncRunProblem.SPACE_UNAVAILABLE) {
                // A missing-resource response alone is insufficient to create a durable block.
                result = result.copy(problem = checked.problem ?: SyncRunProblem.NETWORK)
            }
        }
        val networkFailureCount = if (result.problem == SyncRunProblem.NETWORK) {
            runStore.recordNetworkFailure(run.runId, ownerSession)
        } else {
            runStore.get(run.runId)?.networkFailureCount ?: run.networkFailureCount
        }
        val retryAvailable = result.problem == SyncRunProblem.NETWORK ||
            result.problem == SyncRunProblem.REMOTE_CHANGED ||
            (result.problem == SyncRunProblem.STORAGE && result.retryAfterMillis != null)
        if (result.status == SyncRunStatus.SUCCESS) {
            val completedSnapshot = runStore.get(run.runId)
            val completedItems = (completedSnapshot?.uploaded ?: result.uploaded.toLong()) +
                (completedSnapshot?.downloaded ?: result.downloaded.toLong())
            if (completedItems == 0L) {
                progressSession?.begin(
                    progressSession.scope("empty"),
                    SyncProgressStage.CONFIRMING,
                    SyncProgressDirection.UPLOAD,
                    totalItems = 0,
                )
            }
            runStore.progress(
                run.runId,
                SyncRunPhase.COMPLETE,
                completedItems,
                completedItems,
                completed = completedItems,
                ownerSession = ownerSession,
            )
            if (progressSession != null) {
                progressSession.completeConfirmed(completedSnapshot?.confirmedItems ?: 0L)
            }
        } else if (result.status == SyncRunStatus.PARTIAL && result.problem == null) {
            progressSession?.completeConfirmed(runStore.get(run.runId)?.confirmedItems ?: 0L)
        } else if (retryAvailable) {
            val snapshot = runStore.get(run.runId)
            if (snapshot != null) {
                val delayIndex = (networkFailureCount - 1)
                    .coerceIn(0L, RETRY_DELAYS.lastIndex.toLong())
                    .toInt()
                runStore.progress(
                    run.runId,
                    snapshot.phase,
                    snapshot.processed,
                    snapshot.total,
                    snapshot.completed,
                    snapshot.skipped,
                    snapshot.failed,
                    attemptId = snapshot.attemptId,
                    nextRetryAt = clock() + maxOf(
                        if (result.problem == SyncRunProblem.REMOTE_CHANGED ||
                            networkFailureCount >= MAX_NETWORK_FAILURES
                        ) {
                            LOCAL_DATABASE_RETRY_MILLIS
                        } else {
                            RETRY_DELAYS[delayIndex]
                        },
                        result.retryAfterMillis?.coerceAtLeast(0L) ?: 0L,
                    ),
                    state = SyncRunState.WAITING_RETRY,
                    reason = "network",
                    ownerSession = ownerSession,
                )
            }
        }
        if (result.status == SyncRunStatus.SUCCESS) {
            coordinator.reportProgress(operation, SyncOperationStage.PERSISTING, 0.0, run.runId)
        }
        if (result.problem == null) runStore.completeUploadReconciliation(run.runId, ownerSession)
        runStore.finish(
            run.runId,
            when {
                result.status == SyncRunStatus.SUCCESS -> SyncRunState.SUCCEEDED
                result.status == SyncRunStatus.PARTIAL && result.problem == null -> SyncRunState.PARTIAL
                retryAvailable ->
                    SyncRunState.WAITING_RETRY
                result.problem == SyncRunProblem.NETWORK -> SyncRunState.FAILED
                else -> SyncRunState.BLOCKED
            },
            if (result.problem == SyncRunProblem.NETWORK && !retryAvailable) {
                "retry_exhausted"
            } else if (result.status == SyncRunStatus.PARTIAL && result.problem == null) {
                if (result.pending > 0) "pending_decision" else "projection_pending"
            } else {
                result.problem?.name
            },
            ownerSession,
        )
        runStore.get(run.runId)?.let { failureLogFor(it) }
        if (result.status == SyncRunStatus.SUCCESS) completePendingSetupIfSettled(connection)
        if (result.status == SyncRunStatus.SUCCESS) preferences.lastSuccess.set(clock())
        preferences.history.set(Json.encodeToString((records() + SyncRunRecord(clock(), trigger, result)).takeLast(20)))
        if (result.status == SyncRunStatus.SUCCESS && runStore.get(run.runId)?.state == SyncRunState.SUCCEEDED) {
            coordinator.reportProgress(
                operation,
                SyncOperationStage.PERSISTING,
                runId = run.runId,
                durableSuccess = true,
            )
        }
        result
    }

    private fun diagnosticSkip(
        code: SyncJournalCode,
        runId: String? = null,
        trigger: SyncTrigger? = null,
    ): SyncRunResult {
        diagnosticJournal?.record(
            SyncJournalEventKind.AUTO_SKIP,
            SyncJournalStage.RUNTIME,
            runId,
            code,
            trigger = trigger,
        )
        return SyncRunResult(SyncRunStatus.SKIPPED)
    }

    fun records(): List<SyncRunRecord> = runCatching {
        Json.decodeFromString<List<SyncRunRecord>>(preferences.history.get())
    }.getOrDefault(emptyList())

    companion object {
        const val CLIENT_ID = "Iv23liNtj6rhGAXJEwCS"
        const val APP_SLUG = "mihon-desktop"

        private const val AUTHORIZATION_RECHECK_DELAY_MILLIS = 60_000L

        /** After the short retry sequence, retain low-frequency automatic recovery. */
        private const val MAX_NETWORK_FAILURES = 4L
        private val RETRY_DELAYS = longArrayOf(10_000L, 30_000L, 120_000L)

        private val RESUMABLE_STATES = setOf(
            SyncRunState.QUEUED,
            SyncRunState.RUNNING,
            SyncRunState.WAITING_NETWORK,
            SyncRunState.WAITING_RETRY,
            SyncRunState.WAITING_SYSTEM,
        )
    }
}
