package eu.kanade.tachiyomi.ui.browse.extension.details

import android.content.Context
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import androidx.appcompat.view.ContextThemeWrapper
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.os.bundleOf
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentContainerView
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.FragmentTransaction
import androidx.fragment.app.commit
import androidx.lifecycle.lifecycleScope
import androidx.preference.DialogPreference
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceScreen
import androidx.preference.forEach
import androidx.preference.getOnBindEditTextListener
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.core.util.ifSourcesLoaded
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.preference.SharedPreferencesDataStore
import eu.kanade.tachiyomi.data.sync.AndroidPluginAccountSessions
import eu.kanade.tachiyomi.data.sync.AndroidSourceLogoutResult
import eu.kanade.tachiyomi.extension.util.AndroidCopyMangaBrowserAuthorization
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.SourcePreferenceScreenSetup
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.source.setupSourcePreferenceScreen
import eu.kanade.tachiyomi.source.sourcePreferences
import eu.kanade.tachiyomi.widget.TachiyomiTextInputEditText.Companion.setIncognito
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import mihon.data.sync.runtime.enqueueSourceLogout
import mihon.data.sync.runtime.prepareSourceLogout
import mihon.data.sync.runtime.sourceLogoutStillAllowed
import mihon.data.sync.session.SourceLogoutEnqueueResult
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import tachiyomi.i18n.session.SourceSessionMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.screens.LoadingScreen
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import eu.kanade.tachiyomi.source.PreferenceScreen as SourcePreferenceScreen
import eu.kanade.tachiyomi.source.Source as TachiyomiSource

class SourcePreferencesScreen(val sourceId: Long) : Screen() {

    @Composable
    override fun Content() {
        if (!ifSourcesLoaded()) {
            LoadingScreen()
            return
        }

        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow

        Scaffold(
            topBar = {
                AppBar(
                    title = Injekt.get<SourceManager>().getOrStub(sourceId).toString(),
                    navigateUp = navigator::pop,
                    scrollBehavior = it,
                )
            },
        ) { contentPadding ->
            FragmentContainer(
                fragmentManager = (context as FragmentActivity).supportFragmentManager,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(contentPadding),
            ) {
                add(it, SourcePreferencesFragment.getInstance(sourceId), null)
            }
        }
    }

    /**
     * From https://stackoverflow.com/questions/60520145/fragment-container-in-jetpack-compose/70817794#70817794
     */
    @Composable
    private fun FragmentContainer(
        fragmentManager: FragmentManager,
        modifier: Modifier = Modifier,
        commit: FragmentTransaction.(containerId: Int) -> Unit,
    ) {
        val containerId by rememberSaveable {
            mutableIntStateOf(View.generateViewId())
        }
        var initialized by rememberSaveable { mutableStateOf(false) }
        AndroidView(
            modifier = modifier,
            factory = { context ->
                FragmentContainerView(context)
                    .apply { id = containerId }
            },
            update = { view ->
                if (!initialized) {
                    fragmentManager.commit { commit(view.id) }
                    initialized = true
                } else {
                    fragmentManager.onContainerAvailable(view)
                }
            },
        )
    }

    /** Access to package-private method in FragmentManager through reflection */
    private fun FragmentManager.onContainerAvailable(view: FragmentContainerView) {
        val method = FragmentManager::class.java.getDeclaredMethod(
            "onContainerAvailable",
            FragmentContainerView::class.java,
        )
        method.isAccessible = true
        method.invoke(this, view)
    }
}

open class SourcePreferencesFragment : PreferenceFragmentCompat() {

    override fun getContext(): Context? {
        val superCtx = super.getContext() ?: return null
        val tv = TypedValue()
        superCtx.theme.resolveAttribute(R.attr.preferenceTheme, tv, true)
        return ContextThemeWrapper(superCtx, tv.resourceId)
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceScreen = populateScreen()
    }

    private fun populateScreen(): PreferenceScreen {
        val sourceId = requireArguments().getLong(SOURCE_ID)
        val source = Injekt.get<SourceManager>().getOrStub(sourceId)
        val sourceScreen = preferenceManager.createPreferenceScreen(requireContext())

        if (source is ConfigurableSource) {
            val dataStore = SharedPreferencesDataStore(source.sourcePreferences())
            preferenceManager.preferenceDataStore = dataStore
        }

        when (val setup = AndroidSourcePreferencesAdapter.setupPreferenceScreen(source, sourceScreen)) {
            SourcePreferenceScreenSetup.Missing,
            SourcePreferenceScreenSetup.NonConfigurable,
            -> Unit
            SourcePreferenceScreenSetup.Success -> {
                sourceScreen.forEach { pref ->
                    pref.isIconSpaceReserved = false
                    pref.isSingleLineTitle = false
                    if (pref is DialogPreference && pref.dialogTitle.isNullOrEmpty()) {
                        pref.dialogTitle = pref.title
                    }

                    // Apply incognito IME for EditTextPreference
                    if (pref is EditTextPreference) {
                        val setListener = pref.getOnBindEditTextListener()
                        pref.setOnBindEditTextListener {
                            setListener?.onBindEditText(it)
                            it.setIncognito(lifecycleScope)
                        }
                    }
                }
                if (source is ConfigurableSource) {
                    AndroidPluginAccountSessions.attachPreferenceListeners(source, sourceScreen)
                    eu.kanade.tachiyomi.data.sync.AndroidZaimanhuaSessionAuthority.attachPreferenceListeners(
                        source,
                        sourceScreen,
                    )
                }
            }
            is SourcePreferenceScreenSetup.Failure -> throw setup.error
        }

        if (source is eu.kanade.tachiyomi.source.online.HttpSource) {
            attachHostSourceSessionPreferences(source, sourceScreen)
        }

        return sourceScreen
    }

    private fun attachHostSourceSessionPreferences(
        source: eu.kanade.tachiyomi.source.online.HttpSource,
        sourceScreen: PreferenceScreen,
        observeBinding: Boolean = true,
    ) {
        val syncRuntime = runCatching { Injekt.get<mihon.data.sync.runtime.SyncRuntime>() }.getOrNull() ?: return
        val ctx = requireContext()
        val extensions = runCatching { Injekt.get<eu.kanade.tachiyomi.extension.ExtensionManager>() }.getOrNull()
        val networkHelper = runCatching { Injekt.get<eu.kanade.tachiyomi.network.NetworkHelper>() }.getOrNull()
        val panelState = syncRuntime.panel.state.value
        val connection = panelState.connection
        val identity = extensions?.sourceSessionTrust(source)?.identity
            ?: eu.kanade.tachiyomi.data.sync.AndroidSourceSessionPlatformAdapter.defaultTrustResolver({
                null
            })(source).identity
        val candidate = runCatching {
            syncRuntime.authSourceSessionPort?.candidates(connection?.spaceId.orEmpty(), connection?.generation ?: 0)
                ?.singleOrNull { it.scope.source == identity }
        }.getOrNull()
        val supported = candidate?.let {
            it.adapterSupported && it.scope.problem() == null && it.trustedSources.containsAll(it.scope.sharingSources)
        } == true
        val sourceKey = connection?.let {
            mihon.domain.sync.runtime.SourceSessionPreferences.SourceKey(
                spaceId = it.spaceId,
                generation = it.generation,
                sourceId = identity.sourceId,
                ownerPackage = identity.ownerPackage,
                signer = identity.signerSha256,
            )
        }

        val category = androidx.preference.PreferenceCategory(ctx).apply {
            title = SourceSessionMR.strings.sync_source_sessions_group.getString(ctx)
            isIconSpaceReserved = false
            order = -100
        }
        sourceScreen.addPreference(category)

        if (observeBinding && connection?.protectionMode == null) {
            lifecycleScope.launch {
                syncRuntime.panel.state.first { it.connection?.protectionMode != null }
                sourceScreen.removePreference(category)
                attachHostSourceSessionPreferences(source, sourceScreen, observeBinding = false)
            }
        }

        val togglePref = androidx.preference.SwitchPreferenceCompat(ctx).apply {
            key = "mihon_host_source_session_sync_${source.id}"
            title = SourceSessionMR.strings.sync_source_sessions_per_source_title.getString(ctx)
            isPersistent = false
            isIconSpaceReserved = false
            val initial = sourceKey?.let { key ->
                runCatching { syncRuntime.preferences.sourceSessions.source(key).requested }.getOrDefault(true)
            } ?: true
            isChecked = initial
            val projection = syncRuntime.authSourceSessionPort?.scopeStates?.value?.get(source.id)
            summary = when {
                !panelState.sourceSessionsEnabled ->
                    SourceSessionMR.strings.sync_source_sessions_per_source_global_off.getString(ctx)
                connection?.protectionMode == "none" ->
                    SourceSessionMR.strings.sync_source_sessions_requires_password_hint.getString(ctx)
                !supported -> SourceSessionMR.strings.sync_source_sessions_status_needs_adapter.getString(ctx)
                projection != null -> when (projection.deliveryState) {
                    mihon.data.sync.session.AuthScopeDeliveryState.READY ->
                        SourceSessionMR.strings.sync_source_sessions_status_ready.getString(ctx)
                    mihon.data.sync.session.AuthScopeDeliveryState.RECEIVED_PENDING ->
                        SourceSessionMR.strings.sync_source_sessions_status_pending.getString(ctx)
                    mihon.data.sync.session.AuthScopeDeliveryState.NEEDS_RESTART ->
                        SourceSessionMR.strings.sync_source_sessions_status_needs_restart.getString(ctx)
                    mihon.data.sync.session.AuthScopeDeliveryState.NEEDS_ADAPTER ->
                        SourceSessionMR.strings.sync_source_sessions_status_needs_adapter.getString(ctx)
                    mihon.data.sync.session.AuthScopeDeliveryState.APPLIED ->
                        SourceSessionMR.strings.sync_source_sessions_status_applied.getString(ctx)
                    mihon.data.sync.session.AuthScopeDeliveryState.CONFLICT ->
                        SourceSessionMR.strings.sync_source_sessions_status_conflict.getString(ctx)
                    mihon.data.sync.session.AuthScopeDeliveryState.REVOKED ->
                        SourceSessionMR.strings.sync_source_sessions_status_revoked.getString(ctx)
                    mihon.data.sync.session.AuthScopeDeliveryState.PAUSED_BUDGET ->
                        SourceSessionMR.strings.sync_source_sessions_status_paused_budget.getString(ctx)
                    mihon.data.sync.session.AuthScopeDeliveryState.REPAIR_REQUIRED ->
                        SourceSessionMR.strings.sync_source_sessions_status_repair.getString(ctx)
                    mihon.data.sync.session.AuthScopeDeliveryState.FAILED ->
                        SourceSessionMR.strings.sync_source_sessions_status_failed.getString(ctx)
                }
                else -> SourceSessionMR.strings.sync_source_sessions_status_ready.getString(ctx)
            }
            setOnPreferenceChangeListener { _, newValue ->
                val enabled = newValue as? Boolean ?: return@setOnPreferenceChangeListener false
                val key = sourceKey ?: return@setOnPreferenceChangeListener true
                runCatching {
                    syncRuntime.preferences.sourceSessions.setSource(key, enabled)
                    true
                }.getOrElse {
                    summary = SourceSessionMR.strings.sync_source_sessions_save_error.getString(ctx)
                    false
                }
            }
        }
        category.addPreference(togglePref)

        val logoutAdapter = runCatching {
            Injekt.get<mihon.data.sync.session.SourceSessionPlatformAdapter>()
                as? eu.kanade.tachiyomi.data.sync.AndroidSourceSessionPlatformAdapter
        }.getOrNull()
        if (candidate != null && logoutAdapter?.logoutContract(candidate) != null &&
            connection?.protectionMode == "password"
        ) {
            val logoutPreference = androidx.preference.Preference(ctx).apply {
                key = "mihon_host_source_session_logout_${source.id}"
                title = SourceSessionMR.strings.source_session_site_logout_action.getString(ctx)
                isPersistent = false
                isIconSpaceReserved = false
                isEnabled = supported && panelState.sourceSessionsEnabled &&
                    (sourceKey?.let { syncRuntime.preferences.sourceSessions.source(it).requested } ?: false)
            }
            logoutPreference.setOnPreferenceClickListener {
                logoutPreference.isEnabled = false
                lifecycleScope.launch {
                    try {
                        val proof = logoutAdapter.pendingLogout(candidate)
                        val ticket =
                            proof?.ticket
                                ?: syncRuntime.prepareSourceLogout(candidate, lifecycleScope.coroutineContext.job)
                        if (ticket == null || !syncRuntime.sourceLogoutStillAllowed(candidate, ticket)) {
                            logoutPreference.summary =
                                SourceSessionMR.strings.source_session_site_logout_failed.getString(ctx)
                            logoutPreference.isEnabled = true
                            return@launch
                        }
                        androidx.appcompat.app.AlertDialog.Builder(ctx)
                            .setTitle(SourceSessionMR.strings.source_session_site_logout_title.getString(ctx))
                            .setMessage(SourceSessionMR.strings.source_session_site_logout_body.getString(ctx))
                            .setNegativeButton(tachiyomi.i18n.MR.strings.action_cancel.getString(ctx)) { _, _ ->
                                lifecycleScope.launch { syncRuntime.authSourceSessionPort?.cancelSourceLogout(ticket) }
                                logoutPreference.isEnabled = true
                            }
                            .setOnCancelListener {
                                lifecycleScope.launch { syncRuntime.authSourceSessionPort?.cancelSourceLogout(ticket) }
                                logoutPreference.isEnabled = true
                            }
                            .setPositiveButton(
                                SourceSessionMR.strings.source_session_site_logout_action.getString(ctx),
                            ) {
                                    _,
                                    _,
                                ->
                                lifecycleScope.launch {
                                    try {
                                        val result =
                                            proof?.let {
                                                AndroidSourceLogoutResult.Verified(it)
                                            }
                                                ?: logoutAdapter.executeLogout(candidate, ticket) {
                                                    syncRuntime.sourceLogoutStillAllowed(candidate, ticket)
                                                }
                                        logoutPreference.summary =
                                            if (result is AndroidSourceLogoutResult.Verified) {
                                                when (syncRuntime.enqueueSourceLogout(candidate, result.proof)) {
                                                    is SourceLogoutEnqueueResult.Queued ->
                                                        SourceSessionMR.strings.source_session_site_logout_queued
                                                            .getString(ctx)
                                                    SourceLogoutEnqueueResult.StorageFailure ->
                                                        SourceSessionMR.strings.source_session_site_logout_retry
                                                            .getString(ctx)
                                                    SourceLogoutEnqueueResult.Stale ->
                                                        SourceSessionMR.strings.source_session_site_logout_failed
                                                            .getString(ctx)
                                                }
                                            } else {
                                                syncRuntime.authSourceSessionPort?.cancelSourceLogout(ticket)
                                                SourceSessionMR.strings.source_session_site_logout_failed.getString(
                                                    ctx,
                                                )
                                            }
                                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        logoutPreference.summary =
                                            SourceSessionMR.strings.source_session_site_logout_failed.getString(ctx)
                                    } finally {
                                        logoutPreference.isEnabled = true
                                    }
                                }
                            }.show()
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        logoutPreference.summary =
                            SourceSessionMR.strings.source_session_site_logout_failed.getString(ctx)
                        logoutPreference.isEnabled = true
                    }
                }
                true
            }
            category.addPreference(logoutPreference)
        }

        val localClearPref = androidx.preference.Preference(ctx).apply {
            key = "mihon_host_source_session_local_clear_${source.id}"
            title = SourceSessionMR.strings.sync_source_sessions_local_clear.getString(ctx)
            summary = SourceSessionMR.strings.sync_source_sessions_local_clear_summary.getString(ctx)
            isPersistent = false
            isIconSpaceReserved = false
            setOnPreferenceClickListener {
                val url = okhttp3.HttpUrl.Companion.run { source.baseUrl.toHttpUrlOrNull() }
                if (url != null && networkHelper != null) {
                    runCatching { networkHelper.cookieJar.remove(url) }.onFailure {
                        summary = SourceSessionMR.strings.sync_source_sessions_status_needs_restart.getString(ctx)
                    }
                }
                true
            }
        }
        category.addPreference(localClearPref)

        if (connection?.protectionMode == "password") {
            val revokePref = androidx.preference.Preference(ctx).apply {
                key = "mihon_host_source_session_revoke_${source.id}"
                title = SourceSessionMR.strings.sync_source_sessions_revoke_action.getString(ctx)
                isPersistent = false
                isIconSpaceReserved = false
                setOnPreferenceClickListener {
                    androidx.appcompat.app.AlertDialog.Builder(ctx)
                        .setTitle(SourceSessionMR.strings.sync_source_sessions_revoke_confirm_title.getString(ctx))
                        .setMessage(SourceSessionMR.strings.sync_source_sessions_revoke_confirm_body.getString(ctx))
                        .setPositiveButton(
                            SourceSessionMR.strings.sync_source_sessions_revoke_action.getString(ctx),
                        ) { _, _ ->
                            syncRuntime.panel.dispatch(
                                mihon.data.sync.runtime.SyncPanelAction.RevokeSourceSessionAcrossDevices(source.id),
                            )
                        }
                        .setNegativeButton(tachiyomi.i18n.MR.strings.action_cancel.getString(ctx), null)
                        .show()
                    true
                }
            }
            category.addPreference(revokePref)
        }
    }

    companion object {
        private const val SOURCE_ID = "source_id"

        fun getInstance(sourceId: Long): SourcePreferencesFragment {
            return SourcePreferencesFragment().apply {
                arguments = bundleOf(SOURCE_ID to sourceId)
            }
        }
    }
}

internal object AndroidSourcePreferencesAdapter {
    fun setupPreferenceScreen(
        source: TachiyomiSource?,
        screen: SourcePreferenceScreen,
    ): SourcePreferenceScreenSetup {
        val setup = setupSourcePreferenceScreen(source, screen)
        if (setup == SourcePreferenceScreenSetup.Success && source is HttpSource) {
            AndroidCopyMangaBrowserAuthorization.bindLoginPreference(source, screen)
        }
        return setup
    }
}
