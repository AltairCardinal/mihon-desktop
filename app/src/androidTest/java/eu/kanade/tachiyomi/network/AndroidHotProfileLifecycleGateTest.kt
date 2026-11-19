package eu.kanade.tachiyomi.network

import android.os.Build
import android.os.Process
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import eu.kanade.tachiyomi.network.SessionApplicationResearch.cookie
import eu.kanade.tachiyomi.network.SessionApplicationResearch.main
import eu.kanade.tachiyomi.network.SessionApplicationResearch.ready
import eu.kanade.tachiyomi.network.SessionApplicationResearch.report
import eu.kanade.tachiyomi.network.SessionApplicationResearch.set
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Invoke each method separately, in order, keeping app data and restarting the target process. */
class AndroidHotProfileLifecycleGateTest {

    @Test
    fun createIndependentRecoveryAndRetirementSamples() = runBlocking<Unit> {
        verifyEnvironment("create")
        main {
            val store = ProfileStore.getInstance()
            assertFalse(RECOVERY in store.allProfileNames)
            assertFalse(RETIREMENT in store.allProfileNames)
        }
        val recovery = createProfile(RECOVERY, "recovery")
        val retirement = createProfile(RETIREMENT, "retirement")
        main {
            assertTrue(cookie(recovery, url, COOKIE, "recovery"))
            assertFalse(cookie(recovery, url, COOKIE, "retirement"))
            assertTrue(cookie(retirement, url, COOKIE, "retirement"))
            assertFalse(cookie(retirement, url, COOKIE, "recovery"))
            assertDefaultIsolated()
            assertTrue(ProfileStore.getInstance().allProfileNames.containsAll(listOf(RECOVERY, RETIREMENT)))
        }
        writeProcessId("create")
        // CookieManager.flush() does not flush Chromium's separate profile registry preferences.
        val registry = withTimeoutOrNull(15_000) {
            var file = findPersistedRegistry()
            while (file == null) {
                delay(250)
                file = findPersistedRegistry()
            }
            file
        }
        report("h0-profile-registry", "fileWithBothNames" to registry)
    }

    @Test
    fun recoverThroughNonCreatingLookup() = runBlocking<Unit> {
        verifyEnvironment("recover")
        verifyFreshProcess("create")
        writeProcessId("recover")
        main {
            val store = ProfileStore.getInstance()
            val listed = RECOVERY in store.allProfileNames
            val lookup = runCatching { store.getProfile(RECOVERY) }
            report(
                "h0-recovery-lookup",
                "recoveryListed" to listed,
                "nonCreatingLookupReturnedProfile" to (lookup.getOrNull() != null),
                "lookupException" to lookup.exceptionOrNull()?.javaClass?.name,
            )
            val profile = requireNotNull(lookup.getOrThrow()) { "Non-creating recovery returned null" }
            assertTrue("Recovery profile persisted in the registry", listed)
            assertEquals(RECOVERY, profile.name)
            val manager = profile.cookieManager
            assertTrue("Recovered profile serves its persisted Cookie", cookie(manager, url, COOKIE, "recovery"))
            assertFalse(cookie(manager, url, COOKIE, "retirement"))
            assertDefaultIsolated()
        }
    }

    @Test
    fun retireBeforeEnumeratingOrLoadingProfile() = runBlocking<Unit> {
        verifyEnvironment("retire")
        verifyFreshProcess("create", "recover")
        writeProcessId("retire")
        main {
            val store = ProfileStore.getInstance()
            val deletion = runCatching { store.deleteProfile(RETIREMENT) }
            val names = store.allProfileNames
            report(
                "h0-retirement-result",
                "deleteAccepted" to deletion.getOrNull(),
                "deleteException" to deletion.exceptionOrNull()?.javaClass?.name,
                "retirementListedAfter" to (RETIREMENT in names),
                "recoveryStillListed" to (RECOVERY in names),
            )
            assertTrue("Direct deletion of the untouched persisted profile must succeed", deletion.getOrThrow())
            assertFalse(RETIREMENT in names)
            assertTrue(RECOVERY in names)
        }
    }

    @Test
    fun verifyRetirementInAnotherNewProcess() = runBlocking<Unit> {
        verifyEnvironment("verify-retirement")
        verifyFreshProcess("create", "recover", "retire")
        main {
            val store = ProfileStore.getInstance()
            val names = store.allProfileNames
            val lookup = runCatching { store.getProfile(RETIREMENT) }
            val materialRead = lookup.getOrNull()?.let { profile ->
                runCatching { cookie(profile.cookieManager, url, COOKIE, "retirement") }
            }
            report(
                "h0-retirement-readback",
                "retirementListed" to (RETIREMENT in names),
                "nonCreatingLookupReturnedProfile" to (lookup.getOrNull() != null),
                "lookupException" to lookup.exceptionOrNull()?.javaClass?.name,
                "retirementCookieObserved" to materialRead?.getOrNull(),
                "materialReadException" to materialRead?.exceptionOrNull()?.javaClass?.name,
                "recoveryStillListed" to (RECOVERY in names),
            )
            assertFalse("Retired profile cannot reappear after restarting", RETIREMENT in names)
            assertNull(lookup.getOrThrow())
            assertTrue(RECOVERY in names)
            assertDefaultIsolated()
        }
    }

    private suspend fun verifyEnvironment(phase: String) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("rs03cLabel") == "h0-profile-lifecycle")
        ready()
        val provider = WebView.getCurrentWebViewPackage()
        report(
            "h0-$phase",
            "pid" to Process.myPid(),
            "api" to Build.VERSION.SDK_INT,
            "webViewProvider" to provider?.packageName,
            "webViewVersion" to provider?.versionName,
        )
        assertTrue(main { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) })
    }

    private fun createProfile(name: String, value: String): CookieManager {
        val manager = main { ProfileStore.getInstance().getOrCreateProfile(name).cookieManager }
        assertTrue(set(manager, url, "$COOKIE=$value; Path=/; Max-Age=3600; HttpOnly; SameSite=Lax"))
        main { manager.flush() }
        return manager
    }

    private fun assertDefaultIsolated() {
        val default = CookieManager.getInstance()
        assertFalse(cookie(default, url, COOKIE, "recovery"))
        assertFalse(cookie(default, url, COOKIE, "retirement"))
    }

    private fun writeProcessId(phase: String) {
        phaseFile(phase).writeText(Process.myPid().toString(), Charsets.UTF_8)
    }

    private fun verifyFreshProcess(vararg earlierPhases: String) {
        earlierPhases.forEach { phase ->
            assertNotEquals(
                "Phase $phase ran in the current process",
                phaseFile(phase).readText(Charsets.UTF_8).toInt(),
                Process.myPid(),
            )
        }
    }

    private fun phaseFile(phase: String) = InstrumentationRegistry.getInstrumentation()
        .targetContext.filesDir.resolve("hot-profile-lifecycle-$phase")

    private fun findPersistedRegistry(): String? {
        val webViewDir = File(InstrumentationRegistry.getInstrumentation().targetContext.dataDir, "app_webview")
        return webViewDir.walkTopDown().maxDepth(2).take(100).firstOrNull { file ->
            file.isFile && file.length() in 1L..1_000_000L &&
                (file.name == "Local State" || file.name.endsWith("Preferences")) &&
                runCatching { file.readText(Charsets.UTF_8).let { RECOVERY in it && RETIREMENT in it } }
                    .getOrDefault(false)
        }?.relativeTo(webViewDir)?.invariantSeparatorsPath
    }

    private val url = "http://127.0.0.1/".toHttpUrl()

    private companion object {
        const val RECOVERY = "mihon_h0_recovery"
        const val RETIREMENT = "mihon_h0_retirement"
        const val COOKIE = "mihon_h0_auth"
    }
}
