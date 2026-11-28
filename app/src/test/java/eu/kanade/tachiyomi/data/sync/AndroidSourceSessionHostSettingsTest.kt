package eu.kanade.tachiyomi.data.sync

import android.content.Context
import android.os.Bundle
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.browse.extension.details.SourcePreferencesFragment
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import mihon.data.sync.runtime.SyncConnection
import mihon.data.sync.runtime.SyncPanel
import mihon.data.sync.runtime.SyncPanelState
import mihon.data.sync.runtime.SyncRuntime
import mihon.domain.sync.runtime.SourceSessionPreferences
import mihon.domain.sync.runtime.SyncPreferences
import mihon.domain.sync.transport.SyncRepository
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tachiyomi.core.common.preference.CommittedPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.session.SourceSessionMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton
import java.util.concurrent.ConcurrentHashMap

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidSourceSessionHostSettingsTest {

    @Test
    fun `non-ConfigurableSource HttpSource renders host session toggle and persists opt out to SyncPreferences`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val nonConfigurableSource = NonConfigurableStubSource(id = 8866L, baseUrl = "https://example.test")
        val sourceManager = mockk<SourceManager>(relaxed = true) {
            every { getOrStub(8866L) } returns nonConfigurableSource
        }
        val prefStore = committedInMemoryPrefs()
        val syncPrefs = SyncPreferences(prefStore)
        val connection = SyncConnection(
            spaceId = "space-android",
            generation = 1L,
            repository = SyncRepository("owner", "mihon-sync", "main"),
            protectionMode = "password",
            enabled = true,
        )
        val mockPanel = mockk<SyncPanel>(relaxed = true) {
            every { state } returns MutableStateFlow(SyncPanelState(connection = connection))
        }
        val mockRuntime = mockk<SyncRuntime>(relaxed = true) {
            every { preferences } returns syncPrefs
            every { panel } returns mockPanel
            every { authSourceSessionPort } returns null
        }
        Injekt.addSingleton<SourceManager>(sourceManager)
        Injekt.addSingleton<SyncRuntime>(mockRuntime)

        val fragment = HeadlessSourcePreferencesFragment(context).apply {
            arguments = Bundle().apply { putLong("source_id", 8866L) }
        }
        fragment.triggerCreatePreferences()

        val screen = fragment.preferenceScreen
        assertNotNull(screen)
        val toggle = screen.findPreference<SwitchPreferenceCompat>("mihon_host_source_session_sync_8866")
        val localClear = screen.findPreference<Preference>("mihon_host_source_session_local_clear_8866")
        val revoke = screen.findPreference<Preference>("mihon_host_source_session_revoke_8866")

        assertNotNull("Host per-source toggle must exist even for non-ConfigurableSource", toggle)
        assertTrue("Per-source toggle must default to enabled", toggle!!.isChecked)
        assertEquals(
            SourceSessionMR.strings.sync_source_sessions_status_needs_adapter.getString(context),
            toggle.summary.toString(),
        )
        assertNotNull("Local clear preference must exist separately from cross-device revoke", localClear)
        assertNotNull("Cross-device revoke preference must exist for Password space", revoke)

        // Flip toggle OFF -> must durably commit false into SyncPreferences.sourceSessions!
        val accepted = toggle.onPreferenceChangeListener?.onPreferenceChange(toggle, false) ?: false
        assertTrue(accepted)
        val key = SourceSessionPreferences.SourceKey(
            spaceId = "space-android",
            generation = 1L,
            sourceId = 8866L,
            ownerPackage = "builtin.source",
            signer = AndroidSourceSessionPlatformAdapter.BUILTIN_SIGNER_SHA256,
        )
        assertFalse(syncPrefs.sourceSessions.source(key).requested)
        assertEquals("mihon_host_source_session_local_clear_8866", localClear!!.key)
    }

    private fun committedInMemoryPrefs(): PreferenceStore {
        val defaults = InMemoryPreferenceStore()
        val strings = ConcurrentHashMap<String, tachiyomi.core.common.preference.Preference<String>>()
        val booleans = ConcurrentHashMap<String, tachiyomi.core.common.preference.Preference<Boolean>>()
        val longs = ConcurrentHashMap<String, tachiyomi.core.common.preference.Preference<Long>>()
        val ints = ConcurrentHashMap<String, tachiyomi.core.common.preference.Preference<Int>>()
        return object : CommittedPreferenceStore, PreferenceStore by defaults {
            override fun getBoolean(key: String, defaultValue: Boolean) =
                booleans.computeIfAbsent(key) { defaults.getBoolean(key, defaultValue) }
            override fun getLong(key: String, defaultValue: Long) =
                longs.computeIfAbsent(key) { defaults.getLong(key, defaultValue) }
            override fun getInt(key: String, defaultValue: Int) =
                ints.computeIfAbsent(key) { defaults.getInt(key, defaultValue) }
            override fun getString(key: String, defaultValue: String) =
                strings.computeIfAbsent(key) { defaults.getString(key, defaultValue) }
            override fun readStringUnrepaired(key: String): String? =
                getString(key, "").takeIf { it.isSet() }?.get()
            override fun readBooleanUnrepaired(key: String): Boolean? =
                getBoolean(key, false).takeIf { it.isSet() }?.get()
            override fun putCommittedString(key: String, value: String) = getString(key, "").set(value)
        }
    }

    private class HeadlessSourcePreferencesFragment(
        private val hostContext: Context,
    ) : SourcePreferencesFragment() {
        override fun getContext(): Context = hostContext
        fun triggerCreatePreferences() {
            val field = PreferenceFragmentCompat::class.java.getDeclaredField("mList")
            field.isAccessible = true
            field.set(this, RecyclerView(hostContext))
            val pmField = PreferenceFragmentCompat::class.java.getDeclaredField("mPreferenceManager")
            pmField.isAccessible = true
            pmField.set(this, androidx.preference.PreferenceManager(hostContext))
            onCreatePreferences(null, null)
        }
    }

    private class NonConfigurableStubSource(
        override val id: Long,
        override val baseUrl: String,
    ) : HttpSource() {
        override val name: String = "RS06 NonConfigurable Source"
        override val lang: String = "en"
        override val supportsLatest: Boolean = false
        override fun popularMangaRequest(page: Int): Request = throw UnsupportedOperationException()
        override fun popularMangaParse(response: Response): MangasPage = throw UnsupportedOperationException()
        override fun latestUpdatesRequest(page: Int): Request = throw UnsupportedOperationException()
        override fun latestUpdatesParse(response: Response): MangasPage = throw UnsupportedOperationException()
        override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request =
            throw UnsupportedOperationException()
        override fun searchMangaParse(response: Response): MangasPage = throw UnsupportedOperationException()
        override fun mangaDetailsParse(response: Response): SManga = throw UnsupportedOperationException()
        override fun chapterListParse(response: Response): List<SChapter> = throw UnsupportedOperationException()
        override fun chapterPageParse(response: Response): SChapter = throw UnsupportedOperationException()
        override fun pageListParse(response: Response): List<Page> = throw UnsupportedOperationException()
        override fun imageUrlParse(response: Response): String = throw UnsupportedOperationException()
    }
}
