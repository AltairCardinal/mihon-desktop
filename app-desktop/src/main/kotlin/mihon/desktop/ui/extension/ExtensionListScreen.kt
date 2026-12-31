package mihon.desktop.ui.extension

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.tachiyomi.network.HttpException
import kotlinx.coroutines.launch
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.LocalExtensionScreenModel
import mihon.desktop.extension.ApkConversionException
import mihon.desktop.extension.ApkConversionStage
import mihon.desktop.extension.DesktopAvailableExtension
import mihon.desktop.extension.InstalledExtension
import mihon.desktop.extension.isExtensionAvailableOnDesktop
import mihon.desktop.platform.DesktopUrlOpener
import mihon.desktop.ui.browse.SourceBrowseScreen
import mihon.desktop.ui.settings.ExtensionRepoScreen
import mihon.desktop.ui.source.desktopSourceErrorMessage
import mihon.domain.error.AppError
import mihon.domain.extension.model.ExtensionCompatibility
import mihon.domain.extension.presentation.ExtensionPresentationInstallStep
import mihon.domain.extension.presentation.ExtensionPresentationOptions
import mihon.domain.extension.presentation.extensionActionEligibility
import tachiyomi.i18n.MR
import java.util.Locale

/** Lists installed extensions and available extensions from registered repositories. */
data class ExtensionListScreen(val initialTab: Int = 0) : Screen {
    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        ExtensionListContent(
            model = LocalExtensionScreenModel.current(),
            onBack = navigator::pop,
            onRepositories = navigator::pushExtensionRepository,
            onOpen = navigator::pushExtensionDetails,
            onSuggestionMigration = { navigator.push(suggestionMigrationDestination(it)) },
            initialTab = initialTab,
        )
    }
}

internal fun extensionListDestination(initialTab: Int = 0) = ExtensionListScreen(initialTab)

internal fun extensionDetailsDestination(jarPath: String) = ExtensionDetailsScreen(jarPath)

internal fun sourcePreferencesDestination(sourceId: Long, sourceName: String) =
    SourcePreferencesScreen(sourceId, sourceName)

internal fun sourceBrowseDestination(sourceId: Long) = SourceBrowseScreen(sourceId)

internal fun extensionRepositoryDestination() = ExtensionRepoScreen()

internal fun suggestionMigrationDestination(sourceId: Long) =
    mihon.desktop.ui.migration.MigrationMangaScreen(sourceId, sourceId.toString())

internal fun Navigator.pushExtensionDetails(extension: InstalledExtension) {
    push(extensionDetailsDestination(extension.jarFile.absolutePath))
}

internal fun Navigator.pushSourcePreferences(sourceId: Long, sourceName: String) {
    push(sourcePreferencesDestination(sourceId, sourceName))
}

internal fun Navigator.pushExtensionRepository() {
    push(extensionRepositoryDestination())
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ExtensionListContent(
    model: ExtensionsScreenModel,
    onBack: () -> Unit = {},
    onRepositories: (() -> Unit)? = null,
    onOpen: (InstalledExtension) -> Unit = {},
    title: String? = null,
    showBackButton: Boolean = true,
    primaryNavigation: (@Composable () -> Unit)? = null,
    initialTab: Int = 0,
    onSuggestionMigration: (Long) -> Unit = {},
) {
    val state by model.state.collectAsState()
    val copy = remember { extensionListCopy() }
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var selectedTab by remember(initialTab) { mutableStateOf(initialTab.coerceIn(0, 1)) }
    var pendingRemoval by remember { mutableStateOf<DesktopExtensionItem?>(null) }
    var showLangFilter by remember { mutableStateOf(false) }
    val ui = remember(state) { state.toExtensionListUiProjection(state.searchQuery) }
    val installedCount = state.presentation?.let { it.updates.size + it.installed.size } ?: 0
    val installedExtensions = state.projection?.installed.orEmpty().mapNotNull(DesktopExtensionItem::installed)
    val languageInventory = remember(state.projection) {
        state.projection?.let { projection ->
            (projection.installed + projection.available).flatMap { item ->
                listOfNotNull(item.presentation.language) + item.presentation.sources.map { it.language }
            }.filter(String::isNotBlank).toSet()
        }.orEmpty()
    }
    val currentTabLangs = remember(selectedTab, state.projection) {
        (if (selectedTab == 0) state.projection?.installed.orEmpty() else state.projection?.available.orEmpty())
            .flatMap { item ->
                listOfNotNull(item.presentation.language) + item.presentation.sources.map { it.language }
            }.filter(String::isNotBlank).distinct().sorted()
    }

    LaunchedEffect(model) { model.refreshIfStale() }

    LaunchedEffect(state.reloadError) {
        state.reloadError?.let { error ->
            snackbarHostState.showSnackbar(
                MR.strings.desktop_extension_reload_failed.localized(
                    Locale.getDefault(),
                    error.message?.takeIf(String::isNotBlank) ?: MR.strings.unknown_error.localized(),
                ),
            )
            model.acknowledgeReloadError(error)
        }
    }

    pendingRemoval?.let { item ->
        val ext = requireNotNull(item.installed)
        AlertDialog(
            onDismissRequest = { pendingRemoval = null },
            title = { Text(MR.strings.ext_confirm_remove.localized()) },
            text = { Text(MR.strings.desktop_extension_remove_confirmation.localized(Locale.getDefault(), ext.name)) },
            confirmButton = {
                TextButton(onClick = {
                    if (!model.uninstall(item)) {
                        scope.launch {
                            snackbarHostState.showSnackbar(MR.strings.desktop_extension_uninstall_failed.localized())
                        }
                    }
                    pendingRemoval = null
                }) { Text(MR.strings.ext_uninstall.localized(), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingRemoval = null }) { Text(MR.strings.action_cancel.localized()) }
            },
        )
    }

    state.pendingTrust?.let { pending ->
        AlertDialog(
            onDismissRequest = { model.dismissTrust() },
            title = { Text(MR.strings.untrusted_extension.localized()) },
            text = {
                Text(
                    MR.strings.desktop_extension_trust_changed.localized(
                        Locale.getDefault(),
                        pending.request.existingFingerprint,
                        pending.request.incomingFingerprint,
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = { model.confirmTrust() }) { Text(MR.strings.ext_trust.localized()) }
            },
            dismissButton = {
                TextButton(
                    onClick = { model.dismissTrust() },
                    modifier = Modifier.semantics {
                        contentDescription = listOf(
                            MR.strings.action_cancel.localized(),
                            MR.strings.untrusted_extension.localized(),
                        ).joinToString(" ")
                    },
                ) { Text(MR.strings.action_cancel.localized()) }
            },
        )
    }

    if (showLangFilter) {
        LanguageFilterDialog(
            langs = currentTabLangs,
            selectedLangs = state.options.enabledLanguages,
            showNsfw = state.options.showNsfw,
            onApply = { languages, showNsfw ->
                model.setOptions(ExtensionPresentationOptions(showNsfw, languages.ifEmpty { languageInventory }))
            },
            onDismiss = { showLangFilter = false },
        )
    }

    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    title = { Text(title ?: copy.title) },
                    navigationIcon = {
                        if (showBackButton) {
                            IconButton(onClick = onBack) {
                                Icon(
                                    Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = MR.strings.action_bar_up_description.localized(),
                                )
                            }
                        }
                    },
                    actions = {
                        onRepositories?.let {
                            TextButton(onClick = it) {
                                Text(MR.strings.label_extension_repos.localized())
                            }
                        }
                        if (currentTabLangs.isNotEmpty()) {
                            val languageFilterLabel = MR.strings.desktop_extension_filter_by_language.localized()
                            IconButton(onClick = { showLangFilter = true }) {
                                if (state.options.enabledLanguages.isNotEmpty()) {
                                    BadgedBox(badge = { Badge { Text("${state.options.enabledLanguages.size}") } }) {
                                        Icon(
                                            Icons.Default.FilterList,
                                            contentDescription = languageFilterLabel,
                                        )
                                    }
                                } else {
                                    Icon(
                                        Icons.Default.FilterList,
                                        contentDescription = languageFilterLabel,
                                    )
                                }
                            }
                        }
                        if (selectedTab == 0) {
                            IconButton(onClick = { model.reloadInstalled() }) {
                                Icon(
                                    Icons.Default.Refresh,
                                    contentDescription = MR.strings.desktop_extension_reload_installed.localized(),
                                )
                            }
                        } else {
                            IconButton(onClick = { model.refresh() }) {
                                Icon(
                                    Icons.Default.Refresh,
                                    contentDescription = MR.strings.desktop_extension_refresh_available.localized(),
                                )
                            }
                        }
                    },
                )
                primaryNavigation?.invoke()
                TabRow(selectedTabIndex = selectedTab) {
                    Tab(
                        selected = selectedTab == 0,
                        onClick = {
                            if (selectedTab != 0) {
                                selectedTab = 0
                                model.search("")
                            }
                        },
                        text = {
                            Text("${MR.strings.ext_installed.localized()} ($installedCount)")
                        },
                    )
                    Tab(
                        selected = selectedTab == 1,
                        onClick = {
                            if (selectedTab != 1) {
                                selectedTab = 1
                                model.search("")
                            }
                        },
                        text = {
                            if (ui.updates.isNotEmpty()) {
                                BadgedBox(badge = { Badge { Text("${ui.updates.size}") } }) {
                                    Text(copy.available)
                                }
                            } else {
                                Text(copy.available)
                            }
                        },
                    )
                }
                OutlinedTextField(
                    value = state.searchQuery,
                    onValueChange = {
                        mihon.domain.easteregg.PigEasterEggTrigger.check(it)
                        model.search(it)
                    },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    singleLine = true,
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    placeholder = { Text(copy.search) },
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (selectedTab == 0 && state.loadFailures.isNotEmpty()) {
                ElevatedCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        state.loadFailures.forEach { failure ->
                            val metadata = failure.metadata
                            Text(
                                if (metadata != null) {
                                    "${metadata.name.ifBlank { MR.strings.unknown.localized() }} · " +
                                        metadata.versionName.ifBlank { MR.strings.unknown.localized() }
                                } else {
                                    "${MR.strings.unknown.localized()} · ${failure.jarName}"
                                },
                                style = MaterialTheme.typography.titleSmall,
                            )
                            Text(
                                failure.error?.let { desktopSourceErrorMessage(it) }
                                    ?: MR.strings.unknown_error.localized(),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }
            state.refreshError?.let { error ->
                ElevatedCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        Text(
                            MR.strings.desktop_extension_refresh_failed.localized(
                                Locale.getDefault(),
                                error.message?.takeIf(String::isNotBlank) ?: error.toString(),
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        TextButton(onClick = model::refresh, modifier = Modifier.align(Alignment.End)) {
                            Text(copy.retry)
                        }
                    }
                }
            }
            if (ui.failures.isNotEmpty()) {
                ElevatedCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        Text(copy.repositoryFailure, style = MaterialTheme.typography.titleSmall)
                        ui.failures.forEach {
                            Text(
                                MR.strings.desktop_extension_repository_error.localized(
                                    Locale.getDefault(),
                                    it.repository.name.ifBlank {
                                        it.repository.baseUrl
                                    },
                                    catalogErrorMessage(it.error),
                                ),
                            )
                        }
                        TextButton(onClick = model::refresh, modifier = Modifier.align(Alignment.End)) {
                            Text(copy.retry)
                        }
                    }
                }
            }
            if (selectedTab == 1 && state.hasLoadedCatalog && state.actions.isRefreshing) {
                Column(Modifier.fillMaxWidth()) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(
                        copy.refreshingCached,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            when (selectedTab) {
                0 -> {
                    val batchContent = extensionSuggestionBatchContent(model)
                    val suggestionContent = extensionSuggestionContent(
                        state.suggestionPanel, model.suggestionPanel,
                        onInstall = { model.installSuggestion(it) },
                        onWebsite = { source ->
                            DesktopUrlOpener.open(source.baseUrl).onFailure { error ->
                                scope.launch {
                                    snackbarHostState.showSnackbar(
                                        MR.strings.desktop_extension_open_link_failed.localized(
                                            Locale.getDefault(),
                                            error.message.orEmpty(),
                                        ),
                                    )
                                }
                            }
                        },
                        onRepositories = onRepositories ?: {},
                        onMigrate = onSuggestionMigration,
                        onDiagnose = {
                            scope.launch {
                                model.reloadInstalled().join()
                                if (model.state.value.reloadError == null) {
                                    snackbarHostState.showSnackbar(MR.strings.extension_suggestions_checked.localized())
                                }
                            }
                        },
                        onRefresh = { model.refresh() },
                        errors = state.installErrors,
                    )
                    InstalledTab(
                        extensions = ui.installed,
                        onUninstall = { pendingRemoval = it },
                        onOpen = onOpen,
                        emptyCopy = copy,
                        leadingContent = {
                            item(key = "extension-suggestion-batch") { batchContent() }
                            suggestionContent()
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                1 -> AvailableTab(
                    extensions = ui.updates + ui.available,
                    loadState = state.availableExtensionLoadState((ui.updates + ui.available).isNotEmpty()),
                    installedExtensions = installedExtensions,
                    updatableExtensions = ui.updates,
                    installSteps = state.installSteps,
                    installErrors = state.installErrors,
                    onInstall = model::install,
                    onUpdate = { model.update(it) },
                    onRetry = { model.retry(it) },
                    onCancel = { model.cancel(it.operationPackageName) },
                    onOpenUrl = { url ->
                        DesktopUrlOpener.open(url)
                            .onFailure {
                                scope.launch {
                                    snackbarHostState.showSnackbar(
                                        MR.strings.desktop_extension_open_link_failed.localized(
                                            Locale.getDefault(),
                                            it.message.orEmpty(),
                                        ),
                                    )
                                }
                            }
                    },
                    onUpdateAll = {
                        val jobs = model.updateAll()
                        scope.launch {
                            snackbarHostState.showSnackbar(
                                MR.strings.desktop_extension_updating_message.localized(Locale.getDefault(), jobs.size),
                            )
                        }
                    },
                    onRepositories = onRepositories,
                    emptyCopy = copy,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

private fun catalogErrorMessage(error: AppError): String = when {
    (error.cause as? HttpException)?.code == 404 -> MR.strings.desktop_extension_catalog_not_found.localized()
    error is AppError.MalformedData -> MR.strings.desktop_extension_repo_invalid_metadata.localized()
    error is AppError.Network -> MR.strings.desktop_extension_repo_unavailable.localized()
    else -> desktopSourceErrorMessage(error)
}

internal enum class AvailableExtensionLoadState {
    Loading,
    NoRepositories,
    Failed,
    Empty,
    Content,
}

internal fun DesktopExtensionsState.availableExtensionLoadState(
    hasContent: Boolean,
): AvailableExtensionLoadState = when {
    configuredRepositoryCount == 0 -> AvailableExtensionLoadState.NoRepositories
    !hasLoadedCatalog && refreshError == null -> AvailableExtensionLoadState.Loading
    hasContent -> AvailableExtensionLoadState.Content
    refreshError != null || !projection?.failures.isNullOrEmpty() -> AvailableExtensionLoadState.Failed
    else -> AvailableExtensionLoadState.Empty
}

@Composable
private fun InstalledTab(
    extensions: List<DesktopExtensionItem>,
    onUninstall: (DesktopExtensionItem) -> Unit,
    onOpen: (InstalledExtension) -> Unit,
    emptyCopy: ExtensionListCopy,
    leadingContent: LazyListScope.() -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(modifier = modifier.fillMaxSize()) {
        leadingContent()
        if (extensions.isEmpty()) {
            item(key = "installed-empty") {
                EmptyExtensions(emptyCopy, modifier = Modifier.fillMaxWidth().padding(16.dp))
            }
        } else {
            items(extensions, key = { requireNotNull(it.installed).jarFile.absolutePath }) { item ->
                val ext = requireNotNull(item.installed)
                Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                    ExtensionCard(
                        extension = ext,
                        compatibility = item.compatibility,
                        onUninstall = { onUninstall(item) },
                        onOpen = { onOpen(ext) },
                    )
                }
            }
        }
    }
}

@Composable
private fun AvailableTab(
    extensions: List<DesktopExtensionItem>,
    loadState: AvailableExtensionLoadState,
    installedExtensions: List<InstalledExtension>,
    updatableExtensions: List<DesktopExtensionItem>,
    installSteps: Map<String, ExtensionPresentationInstallStep>,
    installErrors: Map<String, AppError>,
    onInstall: (DesktopExtensionItem) -> Unit,
    onUpdate: (DesktopExtensionItem) -> Unit,
    onRetry: (DesktopExtensionItem) -> Unit,
    onCancel: (DesktopExtensionItem) -> Unit,
    onOpenUrl: (String) -> Unit,
    onUpdateAll: () -> Unit,
    onRepositories: (() -> Unit)?,
    emptyCopy: ExtensionListCopy,
    modifier: Modifier = Modifier,
) {
    when (loadState) {
        AvailableExtensionLoadState.Loading -> Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator()
                Text(text = emptyCopy.loading, modifier = Modifier.padding(top = 8.dp))
            }
        }
        AvailableExtensionLoadState.NoRepositories -> Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    emptyCopy.noRepositories,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                onRepositories?.let { openRepositories ->
                    OutlinedButton(onClick = openRepositories, modifier = Modifier.padding(top = 12.dp)) {
                        Text(MR.strings.label_extension_repos.localized())
                    }
                }
            }
        }
        AvailableExtensionLoadState.Failed -> Unit // The repository error and retry action are already visible.
        AvailableExtensionLoadState.Empty -> Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                emptyCopy.emptyAvailable,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        AvailableExtensionLoadState.Content -> LazyColumn(
            modifier = modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        ) {
            if (updatableExtensions.isNotEmpty()) {
                item {
                    Button(
                        onClick = onUpdateAll,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(),
                    ) {
                        Text("${MR.strings.ext_update_all.localized()} (${updatableExtensions.size})")
                    }
                }
            }
            items(extensions, key = { it.presentation.packageName }) { item ->
                val isInstalled = isExtensionAvailableOnDesktop(item.operationPackageName, installedExtensions)
                val hasUpdate = item.presentation.hasUpdate ||
                    updatableExtensions.any { it.operationPackageName == item.operationPackageName }
                AvailableExtensionCard(
                    item = item,
                    isInstalled = isInstalled,
                    hasUpdate = hasUpdate,
                    onInstall = { onInstall(item) },
                    onUpdate = { onUpdate(item) },
                    onRetry = { onRetry(item) },
                    onCancel = { onCancel(item) },
                    installStep = installSteps[item.operationPackageName],
                    installError = installErrors[item.operationPackageName],
                    onOpenUrl = onOpenUrl,
                )
            }
        }
    }
}

@Composable
private fun ExtensionCard(
    extension: InstalledExtension,
    compatibility: ExtensionCompatibility?,
    onUninstall: () -> Unit,
    onOpen: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ExtensionIcon(
                iconUrl = extension.iconUrl,
                loadIcon = LocalDesktopUiDependencies.current.extensionApi::loadExtensionIcon,
                modifier = Modifier.size(48.dp).padding(end = 12.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(text = extension.name, style = MaterialTheme.typography.titleSmall)
                ExtensionCompatibilityWarning(compatibility)
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = extension.sources.joinToString(", ") {
                        MR.strings.desktop_extension_source_language.localized(Locale.getDefault(), it.name, it.lang)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = extension.jarFile.name,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                )
            }
            IconButton(onClick = onOpen) {
                Icon(Icons.Default.Settings, contentDescription = MR.strings.action_settings.localized())
            }
            IconButton(onClick = onUninstall) {
                Icon(
                    Icons.Default.Delete,
                    contentDescription = MR.strings.ext_uninstall.localized(),
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun AvailableExtensionCard(
    item: DesktopExtensionItem,
    isInstalled: Boolean,
    hasUpdate: Boolean,
    onInstall: () -> Unit,
    onUpdate: () -> Unit,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
    installStep: ExtensionPresentationInstallStep?,
    installError: AppError?,
    onOpenUrl: (String) -> Unit,
) {
    val extension = requireNotNull(item.available)
    val presentation = item.presentation
    val eligibility = extensionActionEligibility(installStep, installError != null)
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ExtensionIcon(
                iconUrl = extension.iconUrl,
                loadIcon = LocalDesktopUiDependencies.current.extensionApi::loadExtensionIcon,
                modifier = Modifier.size(48.dp).padding(end = 12.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = presentation.name, style = MaterialTheme.typography.titleSmall)
                    if (presentation.isNsfw) {
                        Text(
                            text = MR.strings.ext_nsfw_short.localized(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(start = 6.dp),
                        )
                    }
                }
                Text(
                    text = MR.strings.desktop_extension_language_version.localized(
                        Locale.getDefault(),
                        presentation.language.orEmpty(),
                        extension.versionName,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = presentation.packageName,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                )
                ExtensionCompatibilityWarning(extension.compatibility)
                extensionInstallStepCopy(installStep)?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
                installError?.let {
                    Text(extensionInstallErrorCopy(presentation.name, it), color = MaterialTheme.colorScheme.error)
                }
            }
            presentation.sources.firstOrNull { it.baseUrl?.startsWith("http") == true }?.let { source ->
                IconButton(onClick = { onOpenUrl(requireNotNull(source.baseUrl)) }) {
                    Icon(
                        Icons.Default.Public,
                        contentDescription = MR.strings.desktop_extension_open_source_website.localized(
                            Locale.getDefault(),
                            source.name,
                        ),
                    )
                }
            }
            when {
                extension.compatibility != ExtensionCompatibility.Compatible -> OutlinedButton(
                    onClick = {},
                    enabled = false,
                ) { Text(MR.strings.action_install.localized()) }
                eligibility.canCancel -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(24.dp))
                    TextButton(
                        onClick = onCancel,
                        modifier = Modifier.semantics {
                            contentDescription = "${MR.strings.action_cancel.localized()} ${presentation.name}"
                        },
                    ) { Text(MR.strings.action_cancel.localized()) }
                }
                eligibility.canRetry ->
                    Button(
                        onClick = onRetry,
                        modifier = Modifier.semantics {
                            contentDescription = "${MR.strings.action_retry.localized()} ${presentation.name}"
                        },
                    ) { Text(MR.strings.action_retry.localized()) }
                hasUpdate && eligibility.canStart -> OutlinedButton(
                    onClick = onUpdate,
                    modifier = Modifier.semantics {
                        contentDescription = "${MR.strings.ext_update.localized()} ${presentation.name}"
                    },
                ) { Text(MR.strings.ext_update.localized()) }
                isInstalled -> OutlinedButton(onClick = {
                }, enabled = false) { Text(MR.strings.ext_installed.localized()) }
                eligibility.canStart -> Button(
                    onClick = onInstall,
                    modifier = Modifier.semantics {
                        contentDescription = "${MR.strings.action_install.localized()} ${presentation.name}"
                    },
                ) {
                    Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.padding(end = 4.dp))
                    Text(MR.strings.action_install.localized())
                }
                else -> Unit
            }
        }
    }
}

@Composable
private fun ExtensionCompatibilityWarning(compatibility: ExtensionCompatibility?) {
    if (compatibility is ExtensionCompatibility.UnsupportedLib) {
        Text(
            text = MR.strings.extension_unsupported_api.localized(
                Locale.getDefault(),
                compatibility.libVersion.toString(),
                compatibility.minimum.toString(),
                compatibility.maximum.toString(),
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

internal fun extensionInstallErrorCopy(name: String, error: AppError, locale: Locale = Locale.getDefault()): String {
    val detail = error.cause?.message.orEmpty()
    val conversion = (error as? AppError.MalformedData)?.cause as? ApkConversionException
    return when {
        error is AppError.ExtensionIncompatible -> desktopSourceErrorMessage(error, locale)
        conversion != null -> MR.strings.desktop_extension_conversion_failed_detailed.localized(
            locale,
            name,
            conversion.failure.stage.localized(locale),
            conversion.failure.attempts,
            conversion.failure.error.userFacingConversionReason(),
        )
        error is AppError.MalformedData && detail.startsWith(
            "Android-only",
        ) -> MR.strings.desktop_extension_android_only.localized(locale, name)
        error is AppError.MalformedData && detail.startsWith(
            "APK convert failed",
        ) -> MR.strings.desktop_extension_conversion_failed.localized(locale, name)
        else -> MR.strings.desktop_extension_install_failed.localized(locale, detail.ifBlank { error.toString() })
    }
}

private fun ApkConversionStage.localized(locale: Locale): String = when (this) {
    ApkConversionStage.INSPECT_INPUT -> MR.strings.desktop_extension_conversion_stage_inspect_input.localized(locale)
    ApkConversionStage.PREPARE_WORKSPACE -> MR.strings.desktop_extension_conversion_stage_prepare_workspace.localized(
        locale,
    )
    ApkConversionStage.TRANSLATE_DEX -> MR.strings.desktop_extension_conversion_stage_translate_dex.localized(locale)
    ApkConversionStage.REWRITE_BYTECODE -> MR.strings.desktop_extension_conversion_stage_rewrite_bytecode.localized(
        locale,
    )
    ApkConversionStage.COPY_ASSETS -> MR.strings.desktop_extension_conversion_stage_copy_assets.localized(locale)
    ApkConversionStage.PUBLISH_OUTPUT -> MR.strings.desktop_extension_conversion_stage_publish_output.localized(locale)
    ApkConversionStage.CLEANUP -> MR.strings.desktop_extension_conversion_stage_cleanup.localized(locale)
}

private fun Throwable.userFacingConversionReason(): String {
    val root = generateSequence(this) { it.cause }.last()
    val type = root::class.simpleName ?: root.javaClass.simpleName.ifBlank { "Error" }
    val message = root.message.orEmpty().lineSequence().firstOrNull().orEmpty().trim()
    return if (message.isBlank()) type else "$type: $message"
}

internal fun extensionInstallStepCopy(
    step: ExtensionPresentationInstallStep?,
    locale: Locale = Locale.getDefault(),
): String? = when (step) {
    ExtensionPresentationInstallStep.Pending -> MR.strings.ext_pending.localized(locale)
    ExtensionPresentationInstallStep.Downloading -> MR.strings.ext_downloading.localized(locale)
    ExtensionPresentationInstallStep.Installing -> MR.strings.ext_installing.localized(locale)
    else -> null
}

@Composable
private fun EmptyExtensions(copy: ExtensionListCopy, modifier: Modifier = Modifier) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                copy.emptyInstalled,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                copy.emptyInstalledHint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LanguageFilterDialog(
    langs: List<String>,
    selectedLangs: Set<String>,
    showNsfw: Boolean = false,
    onApply: (Set<String>, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var pending by remember(selectedLangs) { mutableStateOf(selectedLangs) }
    var pendingNsfw by remember(showNsfw) { mutableStateOf(showNsfw) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(MR.strings.action_filter.localized()) },
        text = {
            LazyColumn {
                // NSFW toggle at top
                item {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    ) {
                        Checkbox(
                            checked = pendingNsfw,
                            onCheckedChange = { pendingNsfw = it },
                        )
                        Text(
                            text = MR.strings.desktop_extension_show_nsfw.localized(),
                            modifier = Modifier.padding(start = 8.dp),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                items(langs) { lang ->
                    val displayName = remember(lang) {
                        try {
                            java.util.Locale.forLanguageTag(lang).getDisplayLanguage(java.util.Locale.ENGLISH)
                                .replaceFirstChar { it.uppercase() }
                                .takeIf { it.isNotBlank() } ?: lang
                        } catch (_: Exception) {
                            lang
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                    ) {
                        Checkbox(
                            checked = lang in pending,
                            onCheckedChange = { checked ->
                                pending = if (checked) pending + lang else pending - lang
                            },
                        )
                        Text(
                            text = "$displayName ($lang)",
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onApply(pending, pendingNsfw)
                onDismiss()
            }) { Text(MR.strings.action_apply.localized()) }
        },
        dismissButton = {
            Row {
                TextButton(onClick = {
                    onApply(emptySet(), false)
                    onDismiss()
                }) { Text(MR.strings.action_reset.localized()) }
                TextButton(onClick = onDismiss) { Text(MR.strings.action_cancel.localized()) }
            }
        },
    )
}
