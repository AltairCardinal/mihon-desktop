package eu.kanade.tachiyomi.data.sync

import android.app.Application
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.fragment.app.FragmentActivity
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.sourcePreferences
import eu.kanade.tachiyomi.ui.browse.extension.details.SourcePreferencesFragment
import io.mockk.every
import io.mockk.mockk
import mihon.domain.sync.session.SourceSessionAccountIdentity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidPluginAccountSessionsTest {
    private lateinit var previousInjekt: InjektScope

    @Before
    fun setUp() {
        previousInjekt = Injekt
        Injekt = InjektScope(DefaultRegistrar())
    }

    @After
    fun tearDown() {
        Injekt = previousInjekt
    }

    @Test
    fun `SourcePreferencesFragment edit invalidates old capture and bounds failures`() {
        val application = RuntimeEnvironment.getApplication() as Application
        val source = FakeZaimanhuaLikeSource()
        Injekt.addSingleton<Application>(application)
        Injekt.addSingleton<SourceManager>(
            mockk {
                every { getOrStub(source.id) } returns source
            },
        )
        val prefs = source.sourcePreferences()
        prefs.edit().clear()
            .putString("USERNAME", "fixture-account-a")
            .putString("PASSWORD", "secret-a")
            .putString("TOKEN", "fixture-token-a")
            .commit()

        val declaration = AndroidPluginAccountSessions.zaimanhuaDeclaration(
            source = source,
            signerSha256 = AndroidPluginAccountSessions.ZAIMANHUA_SIGNER_SHA256,
        )
        val watch = AndroidPluginAccountSessions.watch(source, declaration)!!
        try {
            val initialAttempt = AndroidPluginAccountSessions.begin(watch)
            val authA = AndroidPluginAccountSessions.recordProtectedAuthResult(
                watch = watch,
                capture = initialAttempt,
                httpSuccess = true,
                responseCode = 200,
            ) as AndroidPluginAccountObservation.Authenticated
            assertEquals(SourceSessionAccountIdentity.Known("fixture-account-a"), authA.account)
            assertEquals("fixture-token-a", authA.token)

            val activity = Robolectric.buildActivity(FragmentActivity::class.java).setup().get()
            val container = FrameLayout(activity).apply { id = View.generateViewId() }
            activity.setContentView(container)
            val fragment = HeadlessFragment().apply {
                arguments = SourcePreferencesFragment.getInstance(source.id).arguments
            }
            activity.supportFragmentManager.beginTransaction().add(container.id, fragment).commitNow()

            // Unrelated preference toggle must not invalidate active capture.
            val commentsPref = fragment.preferenceScreen.findPreference<SwitchPreferenceCompat>("COMMENTS")!!
            assertTrue(commentsPref.callChangeListener(true))
            assertTrue(
                AndroidPluginAccountSessions.collect(watch, initialAttempt)
                    is AndroidPluginAccountObservation.Authenticated,
            )

            // Rejected listener change must not invalidate active capture.
            val usernamePref = fragment.preferenceScreen.findPreference<EditTextPreference>("USERNAME")!!
            val oldCaptureAcrossEdit = AndroidPluginAccountSessions.begin(watch)
            assertTrue(usernamePref.callChangeListener("fixture-account-b"))
            usernamePref.text = "fixture-account-b"

            assertEquals("", prefs.getString("TOKEN", null))
            assertEquals(
                "Old capture crossing account edit must become Stale",
                AndroidPluginAccountObservation.Stale,
                AndroidPluginAccountSessions.collect(watch, oldCaptureAcrossEdit),
            )
            assertEquals(
                "Old capture must not authenticate after account edit",
                AndroidPluginAccountObservation.Stale,
                AndroidPluginAccountSessions.recordProtectedAuthResult(
                    watch = watch,
                    capture = oldCaptureAcrossEdit,
                    httpSuccess = true,
                    responseCode = 200,
                ),
            )

            // Failed login after edit must stay Unauthenticated and not mint a new epoch.
            val failedAttempt = AndroidPluginAccountSessions.begin(watch)
            assertEquals(
                AndroidPluginAccountObservation.Unauthenticated,
                AndroidPluginAccountSessions.recordProtectedAuthResult(
                    watch = watch,
                    capture = failedAttempt,
                    httpSuccess = false,
                    responseCode = 401,
                ),
            )

            // Re-authenticating as account B mints a new epoch distinct from A.
            prefs.edit().putString("TOKEN", "fixture-token-b").commit()
            val newAttempt = AndroidPluginAccountSessions.begin(watch)
            val authB = AndroidPluginAccountSessions.recordProtectedAuthResult(
                watch = watch,
                capture = newAttempt,
                httpSuccess = true,
                responseCode = 200,
            ) as AndroidPluginAccountObservation.Authenticated
            assertNotEquals(authA.loginEpoch, authB.loginEpoch)
            assertEquals(SourceSessionAccountIdentity.Known("fixture-account-b"), authB.account)
            assertEquals("fixture-token-b", authB.token)
        } finally {
            AndroidPluginAccountSessions.close(watch)
        }
    }

    private class FakeZaimanhuaLikeSource : ConfigurableSource {
        override val id: Long = 8247510192837465L
        override val name: String = "ZaimanhuaFixture"
        override val lang: String = "zh"

        override suspend fun getMangaDetails(manga: SManga): SManga = manga
        override suspend fun getChapterList(manga: SManga): List<SChapter> = emptyList()
        override suspend fun getPageList(chapter: SChapter) = emptyList<eu.kanade.tachiyomi.source.model.Page>()

        override fun setupPreferenceScreen(screen: PreferenceScreen) {
            val prefs = sourcePreferences()
            SwitchPreferenceCompat(screen.context).apply {
                key = "COMMENTS"
                title = "章末吐槽页"
            }.let(screen::addPreference)
            EditTextPreference(screen.context).apply {
                key = "USERNAME"
                title = "用户名"
                setOnPreferenceChangeListener { _, _ ->
                    prefs.edit().putString("TOKEN", "").apply()
                    true
                }
            }.let(screen::addPreference)
            EditTextPreference(screen.context).apply {
                key = "PASSWORD"
                title = "密码"
                setOnPreferenceChangeListener { _, _ ->
                    prefs.edit().putString("TOKEN", "").apply()
                    true
                }
            }.let(screen::addPreference)
        }
    }

    class HeadlessFragment : SourcePreferencesFragment() {
        override fun onCreateView(
            inflater: LayoutInflater,
            container: ViewGroup?,
            savedInstanceState: Bundle?,
        ): View {
            val context = inflater.context
            val list = RecyclerView(context).apply {
                id = androidx.preference.R.id.recycler_view
                layoutManager = LinearLayoutManager(context)
            }
            androidx.preference.PreferenceFragmentCompat::class.java
                .getDeclaredField("mList")
                .apply { isAccessible = true }
                .set(this, list)
            return FrameLayout(context).apply {
                addView(
                    list,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
            }
        }
    }
}
