package eu.kanade.tachiyomi.data.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.util.CreativeComicAndroidClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.data.sync.session.PlatformSessionApplyOutcome
import mihon.domain.sync.security.SyncSecureStore
import okhttp3.Request
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/** Real signed APK and its response-body admission, confined to the existing TLS loopback fixture. */
@RunWith(AndroidJUnit4::class)
class AndroidCreativeComicAccessDrainInstrumentationTest {
    @Test
    fun timedOutReplacementKeepsTheUnchangedOriginalPluginUsable() = runBlocking {
        AndroidCreativeComicStorageContractInstrumentationTest().exerciseSignedFixture(pendingClear = null) {
                source,
                _,
            ->
            withContext(Dispatchers.IO) {
                val context = InstrumentationRegistry.getInstrumentation().targetContext
                val manager = Injekt.get<ExtensionManager>()
                val secure = Injekt.get<SyncSecureStore>()
                val key = AndroidCreativeComicReturnStorage.KEY
                val beforeRecord = secure.read(key)
                check(beforeRecord == null)
                val authority = checkNotNull(
                    AndroidCreativeComicAccessAuthority.registration(context, source, manager, secure),
                )
                val before = checkNotNull(authority.snapshot())
                check(before.token != null)
                val request = Request.Builder().url("https://api.creative-comic.tw/fixture-drain").build()
                try {
                    source.client.newCall(request).execute().use { heldResponse ->
                        check(heldResponse.isSuccessful)
                        // Leave the original response body open: the real gate must reach its drain timeout.
                        val outcome = authority.replace(before, null, null) { true }
                        check(outcome == PlatformSessionApplyOutcome.Busy)
                        check(secure.read(key) == beforeRecord)
                        check(Injekt.get<SourceManager>().get(source.id) === source)
                        check(manager.pinCreativeComicPublication(source)?.invoke() == true)
                        // Busy abandoned an unchanged replacement. Its old source must still work while
                        // the earlier response remains owned; a retry must not require restarting the app.
                        check(source.getPopularManga(1).mangas.isEmpty())
                        val cancelled = launch { authority.replace(before, null, null) { true } }
                        withTimeout(2_000) {
                            while (runCatching {
                                    CreativeComicAndroidClient.requestGate.enter { true }.close()
                                }.isSuccess
                            ) {
                                delay(10)
                            }
                        }
                        cancelled.cancelAndJoin()
                        check(cancelled.isCancelled)
                        check(secure.read(key) == beforeRecord)
                        check(manager.pinCreativeComicPublication(source)?.invoke() == true)
                        check(source.getPopularManga(1).mangas.isEmpty())
                    }
                    check(source.getPopularManga(1).mangas.isEmpty())
                    check(secure.read(key) == beforeRecord)
                    check(manager.pinCreativeComicPublication(source)?.invoke() == true)
                } finally {
                    // This test never mutates authority. Restore only its own temporary closed admission
                    // so the existing fixture can retire the real plugin after a failing assertion.
                    if (secure.read(key) == beforeRecord &&
                        manager.pinCreativeComicPublication(source)?.invoke() == true
                    ) {
                        CreativeComicAndroidClient.requestGate.resumeUnchanged()
                    }
                }
            }
            false
        }
    }
}
