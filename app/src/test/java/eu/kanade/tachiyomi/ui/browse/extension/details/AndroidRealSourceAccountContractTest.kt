package eu.kanade.tachiyomi.ui.browse.extension.details

import android.app.Application
import android.content.Context
import android.view.View
import android.webkit.CookieManager
import android.widget.FrameLayout
import androidx.fragment.app.FragmentActivity
import androidx.preference.EditTextPreference
import eu.kanade.tachiyomi.network.AndroidCookieJar
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.NetworkPreferences
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.source.sourcePreferences
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidRealSourceAccountContractTest {
    @Test
    fun `original APK callback sends CookieManager expiry through Fragment and AndroidJar`() {
        val contract = checkNotNull(
            javaClass.classLoader?.getResourceAsStream("source/sb07-account-change-contract.json"),
        )
            .bufferedReader(Charsets.UTF_8).use { Json.parseToJsonElement(it.readText()).jsonObject }
        assertEquals(1, contract.getValue("schemaVersion").jsonPrimitive.content.toInt())
        assertEquals(
            "b0353107338f4d7eb110a70f0c5ff83f83f75fba",
            contract.getValue("sourceCommit").jsonPrimitive.content,
        )
        val sample = contract.getValue("cases").jsonObject.getValue("hanabimanga").jsonObject
        fun input(key: String) = sample.getValue(key).jsonPrimitive.content
        assertEquals("1.6.7", input("version"))
        val expiredNames = sample.getValue("expiredCookieNames").jsonArray.map { it.jsonPrimitive.content }
        val previous = Injekt
        Injekt = InjektScope(DefaultRegistrar())
        val application = RuntimeEnvironment.getApplication() as Application
        val networkPreferences = application.getSharedPreferences("sb07-native-network", Context.MODE_PRIVATE)
        val helper = NetworkHelper(
            application,
            NetworkPreferences(AndroidPreferenceStore(application, networkPreferences)),
        )
        Injekt.addSingleton<Application>(application)
        Injekt.addSingleton(helper)
        Injekt.addSingleton(
            Json {
                ignoreUnknownKeys = true
                explicitNulls = false
            },
        )
        try {
            AndroidRealSourceAccountFixture.hanabi().use { fixture ->
                val source = fixture.source as HttpSource
                val configurable = source as ConfigurableSource
                assertSame(AndroidCookieJar::class.java, helper.cookieJar.javaClass)
                assertSame(helper.cookieJar, source.client.cookieJar)
                val preferences = configurable.sourcePreferences()
                preferences.edit().clear()
                    .putString(input("accountKey"), input("accountA"))
                    .putString(input("passwordKey"), input("passwordA")).commit()
                Injekt.addSingleton<SourceManager>(
                    mockk { every { getOrStub(source.id) } returns source },
                )
                val activity = Robolectric.buildActivity(FragmentActivity::class.java).setup().get()
                try {
                    val container = FrameLayout(activity).apply { id = View.generateViewId() }
                    activity.setContentView(container)
                    val fragment = AndroidSourcePreferencesAdapterTest.HeadlessSourcePreferencesFragment().apply {
                        arguments = SourcePreferencesFragment.getInstance(source.id).arguments
                    }
                    activity.supportFragmentManager.beginTransaction().add(container.id, fragment).commitNow()
                    val account = checkNotNull(fragment.findPreference<EditTextPreference>(input("accountKey")))
                    val password = checkNotNull(fragment.findPreference<EditTextPreference>(input("passwordKey")))
                    assertEquals(input("accountA"), account.text)
                    assertEquals(input("passwordA"), password.text)
                    val url = input("cookieUrl").toHttpUrl()
                    val manager = CookieManager.getInstance()
                    val expiryCommands = mutableListOf<Pair<String, String>>()
                    mockkObject(manager)
                    every { manager.setCookie(any<String>(), any<String>()) } answers {
                        expiryCommands += firstArg<String>() to secondArg<String>()
                        callOriginal()
                    }
                    try {
                        fun seed() {
                            expiredNames.forEach { name ->
                                manager.setCookie(url.toString(), "$name=${input("oldCookieValue")}; Path=/")
                            }
                            manager.setCookie(
                                url.toString(),
                                "${input("retainedCookie")}=${input("retainedCookieValue")}; Path=/",
                            )
                            expiredNames.forEach { name ->
                                assertEquals(
                                    input("oldCookieValue"),
                                    helper.cookieJar.get(url).single {
                                        it.name == name
                                    }.value,
                                )
                            }
                            expiryCommands.clear()
                        }
                        fun assertCleared() {
                            val cookies = helper.cookieJar.get(url)
                            val states = cookies.map { "${it.name}:empty=${it.value.isEmpty()}" }
                            val rawNames = manager.getCookie(url.toString()).orEmpty().split(';')
                                .map { it.substringBefore('=') }
                            val diagnostic = "cookieStates=$states, rawNames=$rawNames"
                            expiredNames.forEach { name ->
                                val command = expiryCommands.single { it.second.substringBefore('=') == name }
                                assertEquals(url.toString(), command.first)
                                assertTrue(command.second.startsWith("$name=;"))
                                assertTrue(command.second.split(';').any { it.trim().equals("max-age=0", true) })
                                // RoboCookieManager does not parse Max-Age. Preserve its behavior rather than fake deletion.
                                assertTrue(diagnostic, cookies.filter { it.name == name }.all { it.value.isEmpty() })
                            }
                            assertEquals(
                                input("retainedCookieValue"),
                                cookies.single {
                                    it.name == input("retainedCookie")
                                }.value,
                            )
                        }
                        seed()
                        assertTrue(account.callChangeListener(input("accountB")))
                        account.text = input("accountB")
                        assertEquals(input("accountB"), preferences.getString(input("accountKey"), null))
                        assertCleared()
                        seed()
                        assertTrue(password.callChangeListener(input("passwordB")))
                        password.text = input("passwordB")
                        assertEquals(input("passwordB"), preferences.getString(input("passwordKey"), null))
                        assertCleared()
                    } finally {
                        unmockkObject(manager)
                    }
                } finally {
                    activity.finish()
                }
            }
        } finally {
            helper.client.cache?.close()
            Injekt = previous
        }
    }
}
