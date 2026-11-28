package eu.kanade.tachiyomi.network

import android.webkit.CookieManager
import androidx.webkit.CookieManagerCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

internal class AndroidCookieImportEngine(
    private val journal: AndroidCookieJournal,
    private val activationJournal: AndroidCookieJournal?,
    private var beforeFirstReady: (suspend (AndroidCookieSessions.ColdStart) -> Unit)?,
) {
    private val gate = AndroidCookieSessions
    private val limits = CookieLimits(maxCookies = 16, maxCookieBytes = 1024, maxTotalBytes = 8192)
    private val recovery = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reservationMutex = Mutex()
    private val reservedThisProcess = mutableSetOf<String>()
    private var restoredReservations = emptyMap<AndroidCookieActivationState.Profile, CookieManager>()
    private class RuntimeRetirement(
        val record: AndroidCookieActivationState.Retirement,
        val previous: CookieManager,
        var failed: Boolean = false,
    )
    private val runtimeRetirements = mutableListOf<RuntimeRetirement>()
    private val retirementSignals = Channel<Unit>(Channel.CONFLATED)

    @Volatile private var activationRead = activationJournal == null

    @Volatile private var hasRunnableRetirements = false

    fun initialize() {
        if (activationJournal != null) {
            recovery.launch {
                for (signal in retirementSignals) {
                    reservationMutex.withLock { retireReleasedBackends(activationJournal) }
                }
            }
        }
        recovery.launch {
            try {
                val routes = activationJournal?.let { AndroidCookieActivationState.restore(it) }
                if (activationJournal != null) {
                    if (routes != null) {
                        restoredReservations = routes.state.reservedProfiles.mapNotNull { reservation ->
                            routes.namedManagers[reservation.profile]?.let { reservation.profile to it }
                        }.toMap()
                    }
                    gate.restoreActivationRoutes(routes)
                    activationRead = true
                }
                if (journal.read() == null) {
                    if (routes != null && !retireGroups(checkNotNull(activationJournal), routes)) {
                        gate.repair()
                        return@launch
                    }
                    finishFirstRecovery(AndroidCookieImportResult.Applied)
                } else {
                    recover(startup = true)
                }
            } catch (_: Exception) {
                gate.repair()
            }
        }
    }

    suspend fun prepareHotProfile(scope: CookieScope): AndroidCookieImportResult = owned { caller ->
        val host = scope.allowedHosts.singleOrNull()?.takeIf { AndroidCookieActivationState.validHost(it) }
            ?: return@owned AndroidCookieImportResult.NeedsAdapter
        val activation = activationJournal ?: return@owned AndroidCookieImportResult.NeedsAdapter
        when (gate.status) {
            AndroidCookieSessionStatus.Ready -> Unit
            AndroidCookieSessionStatus.RepairRequired -> return@owned AndroidCookieImportResult.RepairRequired
            else -> return@owned AndroidCookieImportResult.Busy
        }
        if (!reservationMutex.tryLock()) return@owned AndroidCookieImportResult.Busy
        try {
            val recorded = activation.read()
            val state = AndroidCookieActivationState.decode(recorded)
            if (host in reservedThisProcess ||
                state.reservedProfiles.any { it.host == host && !it.writeStarted && it.profile in restoredReservations }
            ) {
                return@owned AndroidCookieImportResult.NeedsRestart
            }
            if (!state.canReserve(host)) return@owned AndroidCookieImportResult.BudgetExceeded
            val name = "mihon-auth-${UUID.randomUUID().toString().replace("-", "")}"
            val profile = AndroidCookieActivationState.referenceForNewProfile(name)
                ?: return@owned AndroidCookieImportResult.NeedsAdapter
            val reservation = AndroidCookieActivationState.Reservation(host, profile)
            val next = state.copy(reservedProfiles = state.reservedProfiles + reservation).encode()
            caller.ensureActive()
            if (!activation.compareAndSet(recorded, next)) return@owned AndroidCookieImportResult.StorageFailure
            reservedThisProcess += host
            caller.ensureActive()
            if (AndroidCookieActivationState.createEmptyProfile(reservation)) {
                AndroidCookieImportResult.NeedsRestart
            } else {
                AndroidCookieImportResult.NativeFailure
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            AndroidCookieImportResult.StorageFailure
        } finally {
            reservationMutex.unlock()
        }
    }

    suspend fun activatePreparedProfile(
        scope: CookieScope,
        cookies: List<SessionCookie>,
        expected: List<SessionCookie>,
        preserve: Set<CookieKey>,
        deletes: Set<CookieKey>,
        authorizeNativeWrite: ((operation: () -> Unit) -> Boolean)?,
        authorizeCommit: suspend (operation: () -> AndroidCookieImportResult) -> AndroidCookieImportResult,
        canCommit: () -> Boolean,
    ): AndroidCookieImportResult = owned { caller ->
        val host = scope.allowedHosts.singleOrNull() ?: return@owned AndroidCookieImportResult.NeedsAdapter
        val activation = activationJournal ?: return@owned AndroidCookieImportResult.NeedsAdapter
        val managed = cookies.mapTo(linkedSetOf()) { it.key } + deletes
        val keys = managed + preserve
        if (keys.size > limits.maxCookies) return@owned AndroidCookieImportResult.BudgetExceeded
        if (managed.isEmpty() || managed.size != cookies.size + deletes.size ||
            (cookies.isNotEmpty() && deletes.isNotEmpty()) ||
            expected.size != expected.map { it.key }.toSet().size ||
            expected.any { it.key !in managed } || managed.any { it in preserve } ||
            !supported(scope, keys, cookies) || !supported(scope, keys, expected)
        ) {
            return@owned AndroidCookieImportResult.NeedsAdapter
        }
        if (!reservationMutex.tryLock()) return@owned AndroidCookieImportResult.Busy
        try {
            gate.beginHot()?.let { return@owned it }
            try {
                val recorded = activation.read()
                val state = AndroidCookieActivationState.decode(recorded)
                val standby = state.reservedProfiles.firstOrNull {
                    it.host == host && !it.writeStarted && it.profile in restoredReservations
                } ?: return@owned AndroidCookieImportResult.NeedsRestart
                val manager = restoredReservations.getValue(standby.profile)
                val current = gate.managerFor(host, CookieManager.getInstance())
                    ?: return@owned AndroidCookieImportResult.NeedsAdapter
                val revision = gate.hotWriteRevision() ?: return@owned AndroidCookieImportResult.Busy
                val old = read(keys, current) ?: return@owned AndroidCookieImportResult.NeedsAdapter
                if (!supported(scope, keys, old) || read(keys, manager)?.isEmpty() != true) {
                    return@owned AndroidCookieImportResult.NeedsAdapter
                }
                if (old.filter { it.key in managed }.toSet() != expected.toSet()) {
                    return@owned AndroidCookieImportResult.Conflict
                }
                val desired = cookies + old.filter { it.key in preserve }
                val before = snapshot(scope, keys, old)
                val validation = SourceSessionMerge.validateImport(
                    before,
                    before.copy(cookies = desired, explicitDeletes = deletes),
                    limits = limits,
                )
                if (validation != null) {
                    return@owned AndroidCookieImportResult.NeedsAdapter
                }
                val stagedReservations = state.reservedProfiles.map {
                    if (it == standby) it.copy(writeStarted = true) else it
                }
                val staged = state.copy(
                    reservedProfiles = stagedReservations,
                ).encode()
                val previous = state.activeRoutes[host]
                if (previous?.generation == Long.MAX_VALUE) return@owned AndroidCookieImportResult.BudgetExceeded
                val generation = previous?.generation ?: 0L
                val activeRoute = AndroidCookieActivationState.Route(generation + 1, standby.profile, deletes)
                val retirement = AndroidCookieActivationState.Retirement(
                    host,
                    generation,
                    managed,
                    profile = previous?.profile,
                )
                val next = state.copy(
                    activeRoutes = state.activeRoutes + (host to activeRoute),
                    pendingRetirements = state.pendingRetirements + retirement,
                    reservedProfiles = state.reservedProfiles - standby,
                ).encode()
                caller.ensureActive()
                if (!canCommit()) return@owned AndroidCookieImportResult.Conflict
                if (!activation.compareAndSet(recorded, staged)) return@owned AndroidCookieImportResult.StorageFailure
                val writeDenied = AtomicBoolean()
                val authorize = authorizeNativeWrite?.let { check ->
                    { operation: () -> Unit ->
                        val permitted = check(operation)
                        if (!permitted) writeDenied.set(true)
                        permitted
                    }
                }
                if (!write(keys, desired, manager, authorize)) {
                    return@owned if (writeDenied.get()) {
                        AndroidCookieImportResult.Conflict
                    } else {
                        AndroidCookieImportResult.NativeFailure
                    }
                }
                if (read(keys, current)?.toSet() != old.toSet()) return@owned AndroidCookieImportResult.Conflict
                val result = authorizeCommit {
                    gate.publishHot(
                        host,
                        AndroidCookieSessions.NamedBackend(activeRoute, manager),
                        revision,
                        canCommit = {
                            caller.ensureActive()
                            canCommit()
                        },
                        persist = { activation.compareAndSet(staged, next) },
                    )
                }
                if (result == AndroidCookieImportResult.Applied) {
                    runtimeRetirements += RuntimeRetirement(retirement, current)
                    hasRunnableRetirements = true
                    checkRuntimeRetirements()
                }
                result
            } finally {
                gate.endHot()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            AndroidCookieImportResult.StorageFailure
        } finally {
            reservationMutex.unlock()
        }
    }

    fun checkRuntimeRetirements() {
        if (hasRunnableRetirements) retirementSignals.trySend(Unit)
    }

    private suspend fun retireReleasedBackends(activation: AndroidCookieJournal) {
        val remaining = runtimeRetirements.iterator()
        while (remaining.hasNext()) {
            val pending = remaining.next()
            if (pending.failed) continue
            val active = gate.beginRetirement(pending.record) ?: continue
            val cleared = try {
                val raw = activation.read()
                val state = AndroidCookieActivationState.decode(raw)
                val confirmed = withTimeoutOrNull(5_000) {
                    if (pending.record !in state.pendingRetirements) return@withTimeoutOrNull false
                    val route = state.activeRoutes.getValue(pending.record.host)
                    pending.previous.flush()
                    if (!retireGroup(pending.record, active, pending.previous, route.clearedKeys)) {
                        return@withTimeoutOrNull false
                    }
                    val next = state.pendingRetirements.map {
                        if (it == pending.record) it.copy(cleared = true) else it
                    }
                    activation.compareAndSet(raw, state.copy(pendingRetirements = next).encode())
                }
                confirmed == true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            } finally {
                gate.finishRetirement()
            }
            if (cleared) remaining.remove() else pending.failed = true
        }
        hasRunnableRetirements = runtimeRetirements.any { !it.failed }
    }

    private suspend fun retireGroups(
        journal: AndroidCookieJournal,
        routes: AndroidCookieActivationState.Restored,
    ): Boolean {
        val recorded = routes.state.pendingRetirements
        val retirements = recorded.toMutableList()
        withTimeoutOrNull(5_000) {
            for ((index, retirement) in recorded.withIndex()) {
                val active = routes.managers[retirement.host] ?: continue
                if (retirement.cleared) continue
                val cleared = try {
                    val old = if (retirement.profile == null) {
                        CookieManager.getInstance()
                    } else {
                        routes.namedManagers[retirement.profile]
                    }
                    val route = routes.state.activeRoutes.getValue(retirement.host)
                    old != null && old !== active && retireGroup(retirement, active, old, route.clearedKeys)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                if (cleared) retirements[index] = retirement.copy(cleared = true)
            }
        }
        return retirements == recorded || journal.compareAndSet(
            routes.recorded,
            routes.state.copy(pendingRetirements = retirements).encode(),
        )
    }

    private suspend fun retireGroup(
        retirement: AndroidCookieActivationState.Retirement,
        active: CookieManager,
        previous: CookieManager,
        clearedKeys: Set<CookieKey>,
    ): Boolean {
        val scope = CookieScope("retire:${retirement.host}", setOf(retirement.host))
        val keys = retirement.keys
        if (!supported(scope, keys, emptyList(), expired = true)) return false
        val live = read(keys, active) ?: return false
        val liveKeys = live.mapTo(mutableSetOf()) { it.key }
        val verifiedClear = liveKeys.isEmpty() && keys == clearedKeys
        if ((liveKeys != keys && !verifiedClear) || !supported(scope, keys, live)) return false
        val old = read(keys, previous) ?: return false
        if (!supported(scope, keys, old, expired = true)) return false
        return old.isEmpty() || write(keys, emptyList(), previous)
    }

    suspend fun apply(
        scope: CookieScope,
        cookies: List<SessionCookie>,
        deletes: Set<CookieKey>,
        expected: List<SessionCookie>,
        exactSiteDomain: Boolean,
        copyMangaWebsite: Boolean = false,
        expectedGeneration: Long? = null,
        authorizeNativeWrite: ((() -> Unit) -> Boolean)? = null,
        authorizeCommit: (suspend (() -> Boolean) -> Boolean)? = null,
    ): AndroidCookieImportResult =
        owned { caller ->
            caller.ensureActive()
            val keys = cookies.mapTo(linkedSetOf()) { it.key } + deletes
            if (keys.isEmpty() || keys.size > 16) return@owned AndroidCookieImportResult.BudgetExceeded
            for (group in listOf(cookies, expected)) {
                val validation = runCatching {
                    SourceSessionMerge.validate(snapshot(scope, keys, group), limits = limits)
                }.getOrNull()
                if (validation == CookieRejection.BudgetExceeded) return@owned AndroidCookieImportResult.BudgetExceeded
            }
            fun valid(group: List<SessionCookie>) = supported(
                scope,
                keys,
                group,
                exactSiteDomain = exactSiteDomain,
                copyMangaWebsite = copyMangaWebsite,
            )
            if (!valid(cookies) || !valid(expected)) {
                return@owned AndroidCookieImportResult.NeedsAdapter
            }
            caller.ensureActive()
            if (expectedGeneration != null &&
                AndroidCookieChanges.hostOperationGeneration(scope.allowedHosts.single()) != expectedGeneration
            ) {
                return@owned AndroidCookieImportResult.Conflict
            }
            gate.claim(copyMangaWebsite = copyMangaWebsite)?.let { return@owned it }
            if (expectedGeneration != null &&
                AndroidCookieChanges.hostOperationGeneration(scope.allowedHosts.single()) != expectedGeneration
            ) {
                return@owned gate.finish(AndroidCookieImportResult.Conflict)
            }
            AndroidCookieChanges.authorityBoundary()
            var pending: String? = null
            try {
                val backend = try {
                    gate.activeNamedBackend(scope.allowedHosts.single())
                } catch (_: java.io.IOException) {
                    return@owned gate.finish(AndroidCookieImportResult.NeedsAdapter)
                }
                // Named profiles and retirement were only verified for host-only keys.
                if (exactSiteDomain && backend != null) {
                    return@owned gate.finish(AndroidCookieImportResult.NeedsAdapter)
                }
                val native = backend?.manager
                val old = if (copyMangaWebsite) {
                    readCopyMangaWebsiteCookies()
                } else {
                    read(keys, native, exactKeysOnly = true)
                } ?: return@owned gate.finish(AndroidCookieImportResult.NeedsAdapter)
                if (!valid(old)) {
                    return@owned gate.finish(AndroidCookieImportResult.NeedsAdapter)
                }
                if (old.associateBy { it.key } !=
                    expected.associateBy { it.key }
                ) {
                    return@owned gate.finish(AndroidCookieImportResult.Conflict)
                }
                val next = (old.associateBy { it.key } - deletes + cookies.associateBy { it.key }).values.toList()
                val before = snapshot(scope, keys, old)
                if (SourceSessionMerge.validateImport(before, before.copy(cookies = next), limits = limits) != null) {
                    return@owned gate.finish(AndroidCookieImportResult.NeedsAdapter)
                }
                val record = Pending(
                    scope,
                    keys,
                    old,
                    next,
                    version = when {
                        copyMangaWebsite -> 4
                        exactSiteDomain -> 3
                        backend != null -> 2
                        else -> 1
                    },
                    namedRoute = backend?.route,
                )
                val raw = Json.encodeToString(record)
                if (raw.toByteArray().size >
                    MAX_PENDING_BYTES
                ) {
                    return@owned gate.finish(AndroidCookieImportResult.BudgetExceeded)
                }
                pending = raw
                if (!journal.compareAndSet(null, raw)) return@owned gate.repair()
                var denied = false
                val written = write(
                    record.keys,
                    next,
                    native,
                    authorizeNativeWrite = authorizeNativeWrite?.let { authority ->
                        { submit -> authority(submit).also { denied = !it } }
                    },
                    exactSiteDomain = exactSiteDomain,
                    exactKeysOnly = true,
                    copyMangaWebsite = copyMangaWebsite,
                )
                val commit = { journal.compareAndSet(raw, null) }
                if (written && (authorizeCommit?.invoke(commit) ?: commit())) {
                    gate.finish(AndroidCookieImportResult.Applied)
                } else if (denied) {
                    if (commit()) gate.finish(AndroidCookieImportResult.Conflict) else gate.repair()
                } else {
                    if (gate.nativeSettled() &&
                        write(
                            record.keys,
                            old,
                            native,
                            exactSiteDomain = exactSiteDomain,
                            exactKeysOnly = true,
                            copyMangaWebsite = copyMangaWebsite,
                        ) &&
                        journal.compareAndSet(raw, null)
                    ) {
                        gate.finish(AndroidCookieImportResult.NativeFailure)
                    } else {
                        gate.repair()
                    }
                }
            } catch (_: Exception) {
                if (pending == null) gate.finish(AndroidCookieImportResult.StorageFailure) else gate.repair()
            }
        }

    suspend fun recover(): AndroidCookieImportResult = recover(startup = false)

    private suspend fun recover(startup: Boolean): AndroidCookieImportResult = owned { caller ->
        caller.ensureActive()
        if (!activationRead) {
            return@owned if (gate.status == AndroidCookieSessionStatus.Initializing) {
                AndroidCookieImportResult.Busy
            } else {
                AndroidCookieImportResult.RepairRequired
            }
        }
        if (!eu.kanade.tachiyomi.util.system.WebViewUtil.storageAccessible) {
            return@owned if (gate.status ==
                AndroidCookieSessionStatus.Ready
            ) {
                AndroidCookieImportResult.NeedsAdapter
            } else {
                gate.repair()
            }
        }
        gate.claim(recovery = true, startup = startup)?.let { return@owned it }
        AndroidCookieChanges.authorityBoundary()
        try {
            val raw = journal.read() ?: return@owned gate.repair()
            if (raw.toByteArray().size > MAX_PENDING_BYTES) return@owned gate.repair()
            val record = Json.decodeFromString<Pending>(raw)
            val copyMangaWebsite = record.version == 4
            val exactSiteDomain = record.version == 3 || copyMangaWebsite
            fun valid(group: List<SessionCookie>) = supported(
                record.scope,
                record.keys,
                group,
                expired = true,
                exactSiteDomain = exactSiteDomain,
                copyMangaWebsite = copyMangaWebsite,
            )
            if (record.version !in 1..4 || (record.version == 2) != (record.namedRoute != null) ||
                !valid(record.old) || !valid(record.next)
            ) {
                return@owned gate.repair()
            }
            val backend = gate.activeNamedBackend(record.scope.allowedHosts.single())
            if (record.namedRoute != backend?.route) return@owned gate.repair()
            if (write(
                    record.keys,
                    record.old,
                    backend?.manager,
                    exactSiteDomain = exactSiteDomain,
                    exactKeysOnly = true,
                    copyMangaWebsite = copyMangaWebsite,
                ) &&
                journal.compareAndSet(raw, null)
            ) {
                finishFirstRecovery(AndroidCookieImportResult.Restored)
            } else {
                gate.repair()
            }
        } catch (_: Exception) {
            gate.repair()
        }
    }

    private suspend fun finishFirstRecovery(result: AndroidCookieImportResult): AndroidCookieImportResult {
        // A failed startup rollback leaves this action installed for the first successful retry.
        beforeFirstReady?.let { recoverBrowser ->
            val owner = AndroidCookieSessions.ColdStart(::clearColdHostCookies)
            try {
                recoverBrowser(owner)
            } finally {
                owner.release()
            }
        }
        beforeFirstReady = null
        return gate.finish(result)
    }

    private fun supported(
        scope: CookieScope,
        keys: Set<CookieKey>,
        cookies: List<SessionCookie>,
        expired: Boolean = false,
        exactSiteDomain: Boolean = false,
        copyMangaWebsite: Boolean = false,
    ): Boolean =
        runCatching { supportedNative(scope, keys, cookies, expired, exactSiteDomain, copyMangaWebsite) }
            .getOrDefault(false)

    private fun supportedNative(
        scope: CookieScope,
        keys: Set<CookieKey>,
        cookies: List<SessionCookie>,
        expired: Boolean,
        exactSiteDomain: Boolean,
        copyMangaWebsite: Boolean,
    ): Boolean {
        if (!eu.kanade.tachiyomi.util.system.WebViewUtil.storageAccessible ||
            scope.allowedHosts.any { SourceSessionMerge.canonicalCookieDomain(it) != it }
        ) {
            return false
        }
        val host = scope.allowedHosts.singleOrNull() ?: return false
        if (exactSiteDomain && HttpUrl.Builder().scheme("https").host(host).build().topPrivateDomain() != host) {
            return false
        }
        if (':' in host) return false
        val tail = host.substringAfterLast('.')
        if (tail.all { it in '0'..'9' } || tail.startsWith("0x", ignoreCase = true)) {
            val parts = host.split('.')
            if (parts.size != 4 || parts.any { part ->
                    part.isEmpty() || part.length > 3 || part.any { it !in '0'..'9' } ||
                        (part.length > 1 && part.startsWith('0')) || part.toInt() !in 0..255
                }
            ) {
                return false
            }
        }
        if (scope.allowedHosts.size != 1 || keys.isEmpty() || keys.size > 16 || keys.any {
                it.canonicalDomain !in scope.allowedHosts || it.partitionKey != null ||
                    SourceSessionMerge.canonicalCookieDomain(it.canonicalDomain) != it.canonicalDomain ||
                    it.path.length > 2048 ||
                    !it.name.matches(Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")) ||
                    !it.path.startsWith('/') || it.path.any { c -> c <= ' ' || c >= '\u007f' || c in ";?#\\" } ||
                    url(it).encodedPath != it.path
            }
        ) {
            return false
        }
        if (copyMangaWebsite && (
                !exactSiteDomain || keys != setOf(AndroidCookieSessions.copyMangaWebsiteKey) ||
                    cookies.any { it.secure || it.httpOnly }
                )
        ) {
            return false
        }
        if (cookies.any {
                it.hostOnly == exactSiteDomain || (exactSiteDomain && !copyMangaWebsite && !it.secure) ||
                    it.key !in keys || it.expiresAt == null || it.expiresAt % 1000 != 0L ||
                    (!expired && it.expiresAt <= System.currentTimeMillis()) ||
                    it.partitionKnowledge != CookiePartitionKnowledge.UNPARTITIONED ||
                    it.sameSite == SessionCookieSameSite.UNKNOWN ||
                    it.value.any { c -> c <= ' ' || c >= '\u007f' || c in "\",;\\" }
            }
        ) {
            return false
        }
        val view = snapshot(scope, keys, cookies).copy(explicitDeletes = keys - cookies.map { it.key }.toSet())
        return SourceSessionMerge.validate(view, limits = limits) == null
    }

    private fun snapshot(scope: CookieScope, keys: Set<CookieKey>, cookies: List<SessionCookie>) = CookieSnapshot(
        scope,
        0,
        "native-patch-validation-only",
        System.currentTimeMillis(),
        cookies,
        CookieCoverage.Urls(keys.mapTo(linkedSetOf(), ::url)),
    )

    /** Native WebView can attest URL coverage, not all paths or partition keys for a domain. */
    private suspend fun clearColdHostCookies(
        page: HttpUrl,
        isCurrent: () -> Boolean,
        authorizeWrite: (() -> Unit) -> Boolean,
    ): Boolean {
        if (!isCurrent() || page.scheme != "https" || page.port != 443 || page.query != null ||
            page.fragment != null || page.username.isNotEmpty() || page.password.isNotEmpty() ||
            !eu.kanade.tachiyomi.util.system.WebViewUtil.storageAccessible ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)
        ) {
            return false
        }
        val manager = CookieManager.getInstance()
        val coverage = setOf(page.newBuilder().encodedPath("/").build(), page)
        val before = readHostCookies(manager, page.host, coverage) ?: return false
        if (SourceSessionMerge.validate(
                CookieSnapshot(
                    CookieScope("cold-browser-clear", setOf(page.host)),
                    0,
                    "cold-browser-clear",
                    System.currentTimeMillis(),
                    before,
                    CookieCoverage.Urls(coverage),
                ),
                limits = limits,
            ) != null ||
            before.any { ';' in it.path || url(it.key).encodedPath != it.path }
        ) {
            return false
        }
        return withTimeoutOrNull(10_000) {
            for (cookie in before) {
                val deletion = buildString {
                    append("${cookie.name}=; Path=${cookie.path}; Max-Age=0")
                    if (cookie.secure) append("; Secure")
                    if (cookie.httpOnly) append("; HttpOnly")
                }
                val accepted = setNativeCookie(manager, url(cookie.key), deletion) { submit ->
                    isCurrent() && authorizeWrite(submit)
                }
                if (!accepted) return@withTimeoutOrNull false
            }
            if (!isCurrent()) return@withTimeoutOrNull false
            manager.flush()
            isCurrent() && readHostCookies(manager, page.host, coverage)?.isEmpty() == true && isCurrent()
        } == true
    }

    private fun readHostCookies(
        manager: CookieManager,
        host: String,
        coverage: Set<HttpUrl>,
    ): List<SessionCookie>? {
        val found = linkedMapOf<CookieKey, SessionCookie>()
        for (target in coverage) {
            val lines = CookieManagerCompat.getCookieInfo(manager, target.toString())
            if (lines.size > CookieLimits().maxCookies) return null
            for (line in lines) {
                val cookie = AndroidNativeCookieInfo.parse(target, line) ?: return null
                if (!cookie.hostOnly || cookie.canonicalDomain != host) continue
                val previous = found.put(cookie.key, cookie)
                if ((previous != null && previous != cookie) || found.size > limits.maxCookies) return null
            }
        }
        return found.values.toList()
    }

    private fun read(
        keys: Set<CookieKey>,
        backend: CookieManager? = null,
        exactKeysOnly: Boolean = false,
    ): List<SessionCookie>? {
        if (!eu.kanade.tachiyomi.util.system.WebViewUtil.storageAccessible) return null
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) return null
        val manager = backend ?: CookieManager.getInstance()
        val found = linkedMapOf<CookieKey, SessionCookie>()
        for (target in keys.mapTo(linkedSetOf(), ::url)) {
            if (!eu.kanade.tachiyomi.util.system.WebViewUtil.storageAccessible) return null
            val lines = CookieManagerCompat.getCookieInfo(manager, target.toString())
            if (!AndroidNativeCookieInfo.collect(target, lines, found, keys, ignoreUnrelatedNames = exactKeysOnly)) {
                return null
            }
        }
        return found.values.toList()
    }

    /** These are native metadata reads only. The site may have a distinct host-only token on www. */
    fun readCopyMangaWebsiteCookies(): List<SessionCookie>? {
        if (!eu.kanade.tachiyomi.util.system.WebViewUtil.storageAccessible ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)
        ) {
            return null
        }
        val key = AndroidCookieSessions.copyMangaWebsiteKey
        val root = url(key)
        val website = root.newBuilder().host("www.${key.canonicalDomain}").build()
        val paths = listOf("/", "/h5", "/web/person/home", "/api/v2/web/user/info")
        val native = CookieManager.getInstance()
        var rootRead: List<SessionCookie>? = null
        for (target in listOf(root) + paths.map { website.newBuilder().encodedPath(it).build() }) {
            val lines = CookieManagerCompat.getCookieInfo(native, target.toString())
            if (lines.size > limits.maxCookies) return null
            val match = lines.filter { it.substringBefore(';').substringBefore('=').trim() == key.name }
                .map { AndroidNativeCookieInfo.parse(target, it) ?: return null }
            if (match.size > 1 || match.any { it.key != key || it.hostOnly }) return null
            if (rootRead != null && rootRead != match) return null
            rootRead = match
        }
        return rootRead
    }

    private suspend fun write(
        keys: Set<CookieKey>,
        target: List<SessionCookie>,
        backend: CookieManager? = null,
        authorizeNativeWrite: ((operation: () -> Unit) -> Boolean)? = null,
        exactSiteDomain: Boolean = false,
        exactKeysOnly: Boolean = false,
        copyMangaWebsite: Boolean = false,
    ): Boolean {
        if (!eu.kanade.tachiyomi.util.system.WebViewUtil.storageAccessible) return false
        val manager = backend ?: CookieManager.getInstance()
        val desired = target.filter { checkNotNull(it.expiresAt) > System.currentTimeMillis() }.associateBy { it.key }
        for (key in keys) {
            val cookie = desired[key]
            val line = if (cookie == null) {
                val suffix = when {
                    copyMangaWebsite -> "; Domain=${key.canonicalDomain}"
                    exactSiteDomain -> "; Domain=${key.canonicalDomain}; Secure"
                    else -> ""
                }
                "${key.name}=; Path=${key.path}; Max-Age=0$suffix"
            } else {
                serialize(cookie)
            }
            if (!setNativeCookie(manager, url(key), line, authorizeNativeWrite)) return false
        }
        if (!eu.kanade.tachiyomi.util.system.WebViewUtil.storageAccessible) return false
        manager.flush()
        val observed = if (copyMangaWebsite) readCopyMangaWebsiteCookies() else read(keys, manager, exactKeysOnly)
        return observed?.associateBy { it.key } == desired
    }

    private suspend fun setNativeCookie(
        manager: CookieManager,
        target: HttpUrl,
        line: String,
        authorizeNativeWrite: ((operation: () -> Unit) -> Boolean)?,
    ): Boolean = withTimeout(10_000) {
        withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine { continuation ->
                if (!eu.kanade.tachiyomi.util.system.WebViewUtil.storageAccessible) {
                    continuation.resume(false)
                    return@suspendCancellableCoroutine
                }
                val submit: () -> Unit = {
                    gate.nativeStart()
                    try {
                        manager.setCookie(target.toString(), line) {
                            gate.nativeEnd()
                            if (continuation.isActive) continuation.resume(it)
                        }
                    } catch (_: RuntimeException) {
                        gate.nativeEnd()
                        if (continuation.isActive) continuation.resume(false)
                    }
                }
                if (authorizeNativeWrite == null) {
                    submit()
                } else if (!authorizeNativeWrite(submit) && continuation.isActive) {
                    continuation.resume(false)
                }
            }
        }
    }

    private fun serialize(cookie: SessionCookie): String = buildString {
        append(cookie.name).append('=').append(cookie.value).append("; Path=").append(cookie.path)
        if (!cookie.hostOnly) append("; Domain=").append(cookie.canonicalDomain)
        val date = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply {
            timeZone =
                TimeZone.getTimeZone("GMT")
        }
        append("; Expires=").append(date.format(Date(checkNotNull(cookie.expiresAt))))
        if (cookie.secure) append("; Secure")
        if (cookie.httpOnly) append("; HttpOnly")
        when (cookie.sameSite) {
            SessionCookieSameSite.LAX -> append("; SameSite=Lax")
            SessionCookieSameSite.STRICT -> append("; SameSite=Strict")
            SessionCookieSameSite.NONE -> append("; SameSite=None")
            else -> {}
        }
    }

    private fun url(key: CookieKey): HttpUrl = HttpUrl.Builder().scheme(
        "https",
    ).host(key.canonicalDomain).encodedPath(key.path).build()

    @Serializable
    private data class Pending(
        val scope: CookieScope,
        val keys: Set<CookieKey>,
        val old: List<SessionCookie>,
        val next: List<SessionCookie>,
        val version: Int = 1,
        val namedRoute: AndroidCookieActivationState.Route? = null,
    ) {
        override fun toString() = "Pending(<redacted>)"
    }
    private suspend fun owned(
        action: suspend (kotlin.coroutines.CoroutineContext) -> AndroidCookieImportResult,
    ): AndroidCookieImportResult {
        val caller = currentCoroutineContext()
        return withContext(NonCancellable) {
            withContext(Dispatchers.IO) {
                caller.ensureActive()
                action(caller)
            }
        }
    }
    private companion object {
        const val MAX_PENDING_BYTES = 24 * 1024
    }
}
