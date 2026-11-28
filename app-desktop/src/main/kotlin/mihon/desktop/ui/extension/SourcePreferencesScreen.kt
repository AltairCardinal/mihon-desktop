package mihon.desktop.ui.extension

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.PreferenceScreen
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourcePreferenceScreenSetup
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.source.preference.CheckBoxPreference
import eu.kanade.tachiyomi.source.preference.EditTextPreference
import eu.kanade.tachiyomi.source.preference.JvmPreferenceItem
import eu.kanade.tachiyomi.source.preference.ListPreference
import eu.kanade.tachiyomi.source.preference.MultiSelectListPreference
import eu.kanade.tachiyomi.source.preference.PreferenceCategoryItem
import eu.kanade.tachiyomi.source.preference.SwitchPreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mihon.data.sync.runtime.enqueueSourceLogout
import mihon.data.sync.runtime.prepareSourceLogout
import mihon.data.sync.runtime.sourceLogoutStillAllowed
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.extension.DesktopSourcePreferenceContextFactory
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.core.common.preference.DesktopPreferenceStore
import tachiyomi.i18n.MR
import tachiyomi.i18n.session.SourceSessionMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.prefs.Preferences as JvmPrefs

internal sealed interface SourcePreferencesState {
    data object Loading : SourcePreferencesState
    data object Unavailable : SourcePreferencesState
    data object Missing : SourcePreferencesState
    data object NonConfigurable : SourcePreferencesState
    data class SetupFailure(val error: Throwable) : SourcePreferencesState {
        override fun toString() = "SetupFailure(<redacted>)"
    }
    data object Empty : SourcePreferencesState
    data class Content(val items: List<JvmPreferenceItem>) : SourcePreferencesState
}

internal fun resolveSourcePreferencesState(
    source: Source?,
    contextFactory: (Source) -> Any? = DesktopSourcePreferenceContextFactory::create,
): SourcePreferencesState = when (source) {
    null -> SourcePreferencesState.Missing
    !is ConfigurableSource -> SourcePreferencesState.NonConfigurable
    else -> {
        val screen = PreferenceScreen()
        try {
            contextFactory(source)?.let(screen::setContext)
        } catch (_: Exception) {
            // Context is optional compatibility wiring; setup decides actual availability.
        } catch (_: LinkageError) {
            // Missing optional Android compatibility classes must not block JVM descriptors.
        }
        when (val setup = DesktopAndroidPreferenceAdapter.setupPreferenceScreen(source, screen)) {
            SourcePreferenceScreenSetup.Success -> screen.preferences.takeIf { it.isNotEmpty() }
                ?.let(SourcePreferencesState::Content)
                ?: SourcePreferencesState.Empty
            is SourcePreferenceScreenSetup.Failure -> SourcePreferencesState.SetupFailure(setup.error)
            SourcePreferenceScreenSetup.Missing -> SourcePreferencesState.Missing
            SourcePreferenceScreenSetup.NonConfigurable -> SourcePreferencesState.NonConfigurable
        }
    }
}

internal val LocalSourcePreferencesStateResolver = staticCompositionLocalOf<(Source?) -> SourcePreferencesState> {
    { source -> resolveSourcePreferencesState(source) }
}

/**
 * Displays configurable preferences for a single source.
 * Only sources implementing [ConfigurableSource] with JVM-compatible
 * [eu.kanade.tachiyomi.source.preference.JvmPreferenceItem] descriptors will show settings.
 */
data class SourcePreferencesScreen(
    val sourceId: Long,
    val sourceName: String,
) : Screen {

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val sourceManager = LocalDesktopUiDependencies.current.sourceManager

        val source = remember(sourceId) { sourceManager.get(sourceId) }
        val stateResolver = LocalSourcePreferencesStateResolver.current
        var state by remember(sourceId, source, stateResolver) {
            mutableStateOf<SourcePreferencesState>(SourcePreferencesState.Loading)
        }
        val runtime = remember(sourceId, source, sourceManager) {
            SourcePreferenceBindingRuntime(
                sourceIsCurrent = { source != null && sourceManager.get(sourceId) === source },
                source = source,
            )
        }
        val bindingBusy by runtime.busy.collectAsState()
        DisposableEffect(runtime) { onDispose { runtime.close() } }
        LaunchedEffect(sourceId, source, stateResolver) {
            val resolved = withContext(Dispatchers.IO) {
                if (sourceManager.get(sourceId) === source) {
                    stateResolver(source)
                } else {
                    SourcePreferencesState.Unavailable
                }
            }
            state = if (sourceManager.get(sourceId) === source) resolved else SourcePreferencesState.Unavailable
        }

        val prefStore = remember(sourceId) {
            lazy {
                DesktopPreferenceStore(
                    JvmPrefs.userRoot().node("/mihon/source_$sourceId"),
                )
            }
        }

        Scaffold(
            topBar = {
                Column {
                    TopAppBar(
                        title = { Text(sourceName) },
                        navigationIcon = {
                            IconButton(onClick = { navigator.pop() }) {
                                Icon(
                                    Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = MR.strings.action_bar_up_description.localized(),
                                )
                            }
                        },
                    )
                    if (bindingBusy) {
                        Text(
                            SourceSessionMR.strings.desktop_source_preferences_action_busy.localized(),
                            Modifier.padding(horizontal = 16.dp),
                        )
                    }
                }
            },
        ) { padding ->
            val httpSource = source as? HttpSource
            when (val currentState = state) {
                SourcePreferencesState.Loading -> SourcePreferencesStatus(
                    MR.strings.loading.localized(),
                    Modifier.padding(padding),
                )
                SourcePreferencesState.Unavailable -> SourcePreferencesStatus(
                    SourceSessionMR.strings.desktop_source_preferences_action_unavailable.localized(),
                    Modifier.padding(padding),
                )
                SourcePreferencesState.Missing -> SourcePreferencesStatus(
                    MR.strings.desktop_source_preferences_missing.localized(),
                    Modifier.padding(padding),
                )
                SourcePreferencesState.NonConfigurable -> if (httpSource != null) {
                    LazyColumn(modifier = Modifier.fillMaxSize().padding(padding)) {
                        item("host-source-session-sync") {
                            DesktopSourceSessionHostSection(source = httpSource)
                        }
                        item("non-configurable-note") {
                            Text(
                                MR.strings.desktop_source_preferences_non_configurable.localized(),
                                modifier = Modifier.padding(16.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else {
                    SourcePreferencesStatus(
                        MR.strings.desktop_source_preferences_non_configurable.localized(),
                        Modifier.padding(padding),
                    )
                }
                is SourcePreferencesState.SetupFailure -> SourcePreferencesStatus(
                    MR.strings.desktop_source_preferences_setup_failed.localized(),
                    Modifier.padding(padding),
                )
                SourcePreferencesState.Empty -> if (httpSource != null) {
                    LazyColumn(modifier = Modifier.fillMaxSize().padding(padding)) {
                        item("host-source-session-sync") {
                            DesktopSourceSessionHostSection(source = httpSource)
                        }
                        item("empty-note") {
                            Text(
                                MR.strings.desktop_source_preferences_empty.localized(),
                                modifier = Modifier.padding(16.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else {
                    SourcePreferencesStatus(
                        MR.strings.desktop_source_preferences_empty.localized(),
                        Modifier.padding(padding),
                    )
                }
                is SourcePreferencesState.Content -> LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(padding),
                ) {
                    if (httpSource != null) {
                        item("host-source-session-sync") {
                            DesktopSourceSessionHostSection(source = httpSource)
                        }
                    }
                    items(currentState.items, key = { "${it::class.simpleName}:${it.key}:${it.title}" }) { item ->
                        if (item.binding != null) {
                            SourcePreferenceBindingRow(item, runtime)
                        } else {
                            PreferenceItemRow(item = item, prefStore = prefStore.value)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DesktopSourceSessionHostSection(source: HttpSource) {
    val syncRuntime = remember { runCatching { Injekt.get<mihon.data.sync.runtime.SyncRuntime>() }.getOrNull() }
        ?: return
    val networkHelper =
        remember { runCatching { Injekt.get<mihon.desktop.platform.DesktopNetworkHelper>() }.getOrNull() }
    val extensionManager =
        remember { runCatching { Injekt.get<mihon.desktop.extension.DesktopExtensionManager>() }.getOrNull() }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val panelState by syncRuntime.panel.state.collectAsState()
    val scopeStatesFlow = syncRuntime.authSourceSessionPort?.scopeStates
        ?: remember {
            kotlinx.coroutines.flow.MutableStateFlow<Map<Long, mihon.data.sync.session.AuthScopeRuntimeProjection>>(
                emptyMap(),
            )
        }
    val scopeStates by scopeStatesFlow.collectAsState()
    val connection = panelState.connection
    val identity = extensionManager?.sourceSessionTrust(source)?.identity
        ?: mihon.desktop.sync.DesktopSourceSessionPlatformAdapter.defaultTrustResolver({ null })(source).identity
    val candidate = runCatching {
        syncRuntime.authSourceSessionPort?.candidates(connection?.spaceId.orEmpty(), connection?.generation ?: 0)
            ?.singleOrNull { it.scope.source == identity }
    }.getOrNull()
    val supported = candidate?.let {
        it.adapterSupported && it.scope.problem() == null && it.trustedSources.containsAll(it.scope.sharingSources)
    } == true
    val sourceKey = remember(connection?.spaceId, connection?.generation, identity) {
        connection?.let {
            mihon.domain.sync.runtime.SourceSessionPreferences.SourceKey(
                spaceId = it.spaceId,
                generation = it.generation,
                sourceId = identity.sourceId,
                ownerPackage = identity.ownerPackage,
                signer = identity.signerSha256,
            )
        }
    }
    var enabled by remember(sourceKey) {
        mutableStateOf(
            sourceKey?.let { key ->
                runCatching { syncRuntime.preferences.sourceSessions.source(key).requested }.getOrDefault(true)
            } ?: true,
        )
    }
    var saveError by remember(sourceKey) { mutableStateOf(false) }
    var showRevokeConfirm by remember { mutableStateOf(false) }
    var localClearNotice by remember { mutableStateOf(false) }
    val logoutAdapter = remember {
        runCatching {
            Injekt.get<mihon.data.sync.session.SourceSessionPlatformAdapter>()
                as? mihon.desktop.sync.DesktopSourceSessionPlatformAdapter
        }.getOrNull()
    }
    val logoutContract = candidate?.let { logoutAdapter?.logoutContract(it) }
    var logoutDialog by remember {
        mutableStateOf<
            Triple<
                mihon.data.sync.runtime.SourceSessionExchangeCandidate,
                mihon.domain.sync.session.SourceSessionLogoutTicket,
                mihon.domain.sync.session.SourceSessionLogoutProof?,
                >?,
            >(null)
    }
    var logoutBusy by remember { mutableStateOf(false) }
    var logoutNotice by remember { mutableStateOf<String?>(null) }
    val logoutFailed = SourceSessionMR.strings.source_session_site_logout_failed.localized()
    val logoutQueued = SourceSessionMR.strings.source_session_site_logout_queued.localized()
    val logoutRetry = SourceSessionMR.strings.source_session_site_logout_retry.localized()

    val projection = scopeStates[source.id]

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag("source-session-host-section-${source.id}"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = SourceSessionMR.strings.sync_source_sessions_group.localized(),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = SourceSessionMR.strings.sync_source_sessions_per_source_title.localized(),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyLarge,
            )
            Switch(
                checked = enabled,
                onCheckedChange = { next ->
                    val key = sourceKey
                    if (key == null) {
                        enabled = next
                    } else {
                        val ok = runCatching {
                            syncRuntime.preferences.sourceSessions.setSource(key, next)
                            true
                        }.getOrDefault(false)
                        if (ok) {
                            enabled = next
                            saveError = false
                        } else {
                            saveError = true
                        }
                    }
                },
                modifier = Modifier.testTag("source-session-sync-toggle-${source.id}"),
            )
        }
        if (saveError) {
            Text(
                text = SourceSessionMR.strings.sync_source_sessions_save_error.localized(),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        val statusText = when {
            !panelState.sourceSessionsEnabled -> SourceSessionMR.strings.sync_source_sessions_per_source_global_off.localized()
            connection?.protectionMode == "none" -> SourceSessionMR.strings.sync_source_sessions_requires_password_hint.localized()
            !supported -> SourceSessionMR.strings.sync_source_sessions_status_needs_adapter.localized()
            projection != null -> when (projection.deliveryState) {
                mihon.data.sync.session.AuthScopeDeliveryState.READY ->
                    SourceSessionMR.strings.sync_source_sessions_status_ready.localized()
                mihon.data.sync.session.AuthScopeDeliveryState.RECEIVED_PENDING ->
                    SourceSessionMR.strings.sync_source_sessions_status_pending.localized()
                mihon.data.sync.session.AuthScopeDeliveryState.NEEDS_RESTART ->
                    SourceSessionMR.strings.sync_source_sessions_status_needs_restart.localized()
                mihon.data.sync.session.AuthScopeDeliveryState.NEEDS_ADAPTER ->
                    SourceSessionMR.strings.sync_source_sessions_status_needs_adapter.localized()
                mihon.data.sync.session.AuthScopeDeliveryState.APPLIED ->
                    SourceSessionMR.strings.sync_source_sessions_status_applied.localized()
                mihon.data.sync.session.AuthScopeDeliveryState.CONFLICT ->
                    SourceSessionMR.strings.sync_source_sessions_status_conflict.localized()
                mihon.data.sync.session.AuthScopeDeliveryState.REVOKED ->
                    SourceSessionMR.strings.sync_source_sessions_status_revoked.localized()
                mihon.data.sync.session.AuthScopeDeliveryState.PAUSED_BUDGET ->
                    SourceSessionMR.strings.sync_source_sessions_status_paused_budget.localized()
                mihon.data.sync.session.AuthScopeDeliveryState.REPAIR_REQUIRED ->
                    SourceSessionMR.strings.sync_source_sessions_status_repair.localized()
                mihon.data.sync.session.AuthScopeDeliveryState.FAILED ->
                    SourceSessionMR.strings.sync_source_sessions_status_failed.localized()
            }
            else -> SourceSessionMR.strings.sync_source_sessions_status_ready.localized()
        }
        Text(
            text = statusText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("source-session-status-${source.id}"),
        )
        if (logoutContract != null && candidate != null && logoutAdapter != null &&
            connection?.protectionMode == "password"
        ) {
            TextButton(
                enabled = supported && enabled && panelState.sourceSessionsEnabled && !logoutBusy,
                onClick = {
                    if (!logoutBusy) {
                        val frozen = candidate
                        logoutBusy = true
                        logoutNotice = null
                        scope.launch {
                            try {
                                val retry = logoutAdapter.pendingLogout(frozen)
                                val ticket =
                                    retry?.ticket ?: syncRuntime.prepareSourceLogout(frozen, scope.coroutineContext.job)
                                if (ticket != null && syncRuntime.sourceLogoutStillAllowed(frozen, ticket)) {
                                    logoutDialog = Triple(frozen, ticket, retry)
                                } else {
                                    logoutNotice = logoutFailed
                                }
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                logoutNotice = logoutFailed
                            } finally {
                                logoutBusy = false
                            }
                        }
                    }
                },
                modifier = Modifier.testTag("source-session-account-logout-${source.id}"),
            ) { Text(SourceSessionMR.strings.source_session_site_logout_action.localized()) }
        }
        logoutNotice?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("source-session-account-logout-result"),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    val host = runCatching { source.baseUrl.toHttpUrlOrNull()?.host }.getOrNull()
                    if (host != null && networkHelper != null) {
                        scope.launch(Dispatchers.IO) {
                            networkHelper.cookieJar.clearDomains(setOf(host))
                            localClearNotice = true
                        }
                    }
                },
                modifier = Modifier.testTag("source-session-local-clear-${source.id}"),
            ) {
                Text(SourceSessionMR.strings.sync_source_sessions_local_clear.localized())
            }
            if (connection?.protectionMode == "password") {
                TextButton(
                    onClick = { showRevokeConfirm = true },
                    modifier = Modifier.testTag("source-session-cross-revoke-${source.id}"),
                ) {
                    Text(SourceSessionMR.strings.sync_source_sessions_revoke_action.localized())
                }
            }
        }
        if (localClearNotice) {
            Text(
                text = SourceSessionMR.strings.sync_source_sessions_local_clear_summary.localized(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        HorizontalDivider(modifier = Modifier.padding(top = 8.dp))
    }

    logoutDialog?.let { (frozen, ticket, retry) ->
        fun dismissLogout() {
            logoutDialog = null
            scope.launch { syncRuntime.authSourceSessionPort?.cancelSourceLogout(ticket) }
        }
        AlertDialog(
            onDismissRequest = ::dismissLogout,
            title = { Text(SourceSessionMR.strings.source_session_site_logout_title.localized()) },
            text = { Text(SourceSessionMR.strings.source_session_site_logout_body.localized()) },
            confirmButton = {
                TextButton(
                    onClick = {
                        logoutDialog = null
                        logoutBusy = true
                        scope.launch {
                            try {
                                val result = retry?.let { mihon.desktop.sync.DesktopSourceLogoutResult.Verified(it) }
                                    ?: logoutAdapter?.executeLogout(frozen, ticket) {
                                        syncRuntime.sourceLogoutStillAllowed(frozen, ticket)
                                    }
                                if (result is mihon.desktop.sync.DesktopSourceLogoutResult.Verified) {
                                    logoutNotice = when (syncRuntime.enqueueSourceLogout(frozen, result.proof)) {
                                        is mihon.data.sync.session.SourceLogoutEnqueueResult.Queued -> logoutQueued
                                        mihon.data.sync.session.SourceLogoutEnqueueResult.StorageFailure -> logoutRetry
                                        mihon.data.sync.session.SourceLogoutEnqueueResult.Stale -> logoutFailed
                                    }
                                } else {
                                    logoutNotice = logoutFailed
                                    syncRuntime.authSourceSessionPort?.cancelSourceLogout(ticket)
                                }
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                logoutNotice = logoutFailed
                            } finally {
                                logoutBusy = false
                            }
                        }
                    },
                    modifier = Modifier.testTag("source-session-account-logout-confirm"),
                ) { Text(SourceSessionMR.strings.source_session_site_logout_action.localized()) }
            },
            dismissButton = {
                TextButton(
                    onClick = ::dismissLogout,
                    modifier = Modifier.testTag("source-session-account-logout-cancel"),
                ) {
                    Text(MR.strings.action_cancel.localized())
                }
            },
        )
    }

    if (showRevokeConfirm) {
        AlertDialog(
            onDismissRequest = { showRevokeConfirm = false },
            title = { Text(SourceSessionMR.strings.sync_source_sessions_revoke_confirm_title.localized()) },
            text = { Text(SourceSessionMR.strings.sync_source_sessions_revoke_confirm_body.localized()) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRevokeConfirm = false
                        syncRuntime.panel.dispatch(
                            mihon.data.sync.runtime.SyncPanelAction.RevokeSourceSessionAcrossDevices(source.id),
                        )
                    },
                    modifier = Modifier.testTag("source-session-cross-revoke-confirm"),
                ) { Text(SourceSessionMR.strings.sync_source_sessions_revoke_action.localized()) }
            },
            dismissButton = {
                TextButton(
                    onClick = { showRevokeConfirm = false },
                ) { Text(MR.strings.action_cancel.localized()) }
            },
        )
    }
}

@Composable
private fun SourcePreferencesStatus(text: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun PreferenceItemRow(
    item: JvmPreferenceItem,
    prefStore: DesktopPreferenceStore,
) {
    if (!item.isVisible) return

    when (item) {
        is eu.kanade.tachiyomi.source.preference.ActionPreference -> Column(Modifier.padding(16.dp)) {
            Text(item.title)
            Text(SourceSessionMR.strings.desktop_source_preferences_action_unavailable.localized())
        }
        is PreferenceCategoryItem -> CategoryHeader(item)
        is SwitchPreference -> SwitchRow(item, prefStore)
        is CheckBoxPreference -> CheckBoxRow(item, prefStore)
        is EditTextPreference -> EditTextRow(item, prefStore)
        is ListPreference -> ListRow(item, prefStore)
        is MultiSelectListPreference -> MultiSelectRow(item, prefStore)
    }
}

@Composable
private fun CategoryHeader(item: PreferenceCategoryItem) {
    Column {
        HorizontalDivider()
        Text(
            text = item.title,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun SwitchRow(item: SwitchPreference, prefStore: DesktopPreferenceStore) {
    val pref = remember(item.key) { prefStore.getBoolean(item.key, item.defaultValue) }
    var checked by remember(item.key) { mutableStateOf(pref.get()) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = item.isEnabled) {
                checked = !checked
                pref.set(checked)
            }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(item.title, style = MaterialTheme.typography.bodyLarge)
            item.summary?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = { v ->
                checked = v
                pref.set(v)
            },
            enabled = item.isEnabled,
        )
    }
}

@Composable
private fun CheckBoxRow(item: CheckBoxPreference, prefStore: DesktopPreferenceStore) {
    val pref = remember(item.key) { prefStore.getBoolean(item.key, item.defaultValue) }
    var checked by remember(item.key) { mutableStateOf(pref.get()) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = item.isEnabled) {
                checked = !checked
                pref.set(checked)
            }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(item.title, style = MaterialTheme.typography.bodyLarge)
            item.summary?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Checkbox(
            checked = checked,
            onCheckedChange = { v ->
                checked = v
                pref.set(v)
            },
            enabled = item.isEnabled,
        )
    }
}

@Composable
private fun EditTextRow(item: EditTextPreference, prefStore: DesktopPreferenceStore) {
    val pref = remember(item.key) { prefStore.getString(item.key, item.defaultValue) }
    var showDialog by remember { mutableStateOf(false) }
    var storedValue by remember(item.key) { mutableStateOf(pref.get()) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = item.isEnabled) { showDialog = true }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(item.title, style = MaterialTheme.typography.bodyLarge)
            val hint = item.summary ?: storedValue.takeIf { it.isNotEmpty() }
            hint?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    if (showDialog) {
        var draft by remember { mutableStateOf(storedValue) }
        var validationError by remember { mutableStateOf(item.validator?.invoke(storedValue)) }
        AlertDialog(
            onDismissRequest = { showDialog = false },
            title = { Text(item.dialogTitle ?: item.title) },
            text = {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { value ->
                        draft = value
                        validationError = item.validator?.invoke(value)
                    },
                    singleLine = true,
                    isError = validationError != null,
                    supportingText = validationError?.let { error ->
                        { Text(error) }
                    },
                )
            },
            confirmButton = {
                TextButton(
                    enabled = validationError == null,
                    onClick = {
                        if (validationError == null) {
                            storedValue = draft
                            pref.set(draft)
                            showDialog = false
                        }
                    },
                ) { Text(MR.strings.action_ok.localized()) }
            },
            dismissButton = {
                TextButton(onClick = { showDialog = false }) { Text(MR.strings.action_cancel.localized()) }
            },
        )
    }
}

@Composable
private fun ListRow(item: ListPreference, prefStore: DesktopPreferenceStore) {
    val pref = remember(item.key) { prefStore.getString(item.key, item.defaultValue ?: "") }
    var showDialog by remember { mutableStateOf(false) }
    var selected by remember(item.key) { mutableStateOf(pref.get()) }

    val displayValue = remember(selected) {
        val idx = item.entryValues.indexOf(selected)
        if (idx >= 0) item.entries.getOrNull(idx) else selected
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = item.isEnabled) { showDialog = true }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(item.title, style = MaterialTheme.typography.bodyLarge)
            val hint = item.summary ?: displayValue
            hint?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    if (showDialog) {
        AlertDialog(
            onDismissRequest = { showDialog = false },
            title = { Text(item.title) },
            text = {
                LazyColumn {
                    items(item.entries.zip(item.entryValues)) { (entry, value) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selected = value
                                    pref.set(value)
                                    showDialog = false
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = selected == value, onClick = null)
                            Text(entry, modifier = Modifier.padding(start = 8.dp))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showDialog = false }) { Text(MR.strings.action_cancel.localized()) }
            },
        )
    }
}

@Composable
private fun MultiSelectRow(item: MultiSelectListPreference, prefStore: DesktopPreferenceStore) {
    val pref = remember(item.key) { prefStore.getStringSet(item.key, item.defaultValue) }
    var showDialog by remember { mutableStateOf(false) }
    val selected =
        remember(item.key) {
            mutableStateMapOf<String, Boolean>().also { map ->
                pref.get().forEach {
                    map[it] =
                        true
                }
            }
        }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = item.isEnabled) { showDialog = true }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(item.title, style = MaterialTheme.typography.bodyLarge)
            item.summary?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    if (showDialog) {
        AlertDialog(
            onDismissRequest = { showDialog = false },
            title = { Text(item.title) },
            text = {
                LazyColumn {
                    items(item.entries.zip(item.entryValues)) { (entry, value) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { selected[value] = !(selected[value] ?: false) }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = selected[value] ?: false,
                                onCheckedChange = { v -> selected[value] = v },
                            )
                            Text(entry, modifier = Modifier.padding(start = 8.dp))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    pref.set(selected.filter { it.value }.keys.toSet())
                    showDialog = false
                }) { Text(MR.strings.action_ok.localized()) }
            },
            dismissButton = {
                TextButton(onClick = { showDialog = false }) { Text(MR.strings.action_cancel.localized()) }
            },
        )
    }
}
