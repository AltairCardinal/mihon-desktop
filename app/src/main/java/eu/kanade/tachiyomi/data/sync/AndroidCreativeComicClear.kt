package eu.kanade.tachiyomi.data.sync

import android.content.Context
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.util.CreativeComicAndroidClient
import eu.kanade.tachiyomi.extension.util.CreativeComicAndroidClient.ClearAdmissionStatus
import eu.kanade.tachiyomi.network.AndroidCookieSessions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

internal object AndroidCreativeComicClear {
    private const val HOST = "www.creative-comic.tw"

    suspend fun request(page: HttpUrl): Boolean = withContext(Dispatchers.IO) {
        AndroidCreativeComicSessionOperations.mutex.withLock {
            try {
                if (!CreativeComicAndroidClient.isSiteUrl(page) ||
                    !AndroidCookieSessions.canScheduleDefaultBrowserClear(HOST) ||
                    !Injekt.get<ExtensionManager>().hasPinnedCreativeComic()
                ) {
                    return@withContext false
                }
                CreativeComicAndroidClient.recordConfirmedClear(Injekt.get(), page)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }
    }

    suspend fun recover(context: Context, owner: AndroidCookieSessions.ColdStart) {
        AndroidCreativeComicSessionOperations.mutex.withLock {
            fun isCurrent(): Boolean = owner.ownsDefaultRoute(HOST) &&
                CreativeComicAndroidClient.clearAdmissionStatus == ClearAdmissionStatus.Reading
            CreativeComicAndroidClient.initializeClearAdmission(
                Injekt.get(),
                completeConfirmedClear = { pending ->
                    if (isCurrent()) {
                        Injekt.get<ExtensionManager>().replaceCreativeComicAfterClear(
                            finish = pending::finish,
                        ) { isCurrentExtension, write ->
                            fun canClear() = isCurrent() && isCurrentExtension()
                            fun authorize(submit: () -> Unit) = isCurrent() && write(submit)
                            owner.clearHostOnlyCookies(pending.page, ::canClear, ::authorize) &&
                                AndroidCreativeComicSiteStorage.clear(context, ::authorize, ::canClear) &&
                                canClear() && AndroidCreativeComicReturnStorage.clear()
                        }
                    }
                },
                clearSiteStorage = { AndroidCreativeComicSiteStorage.clear(context, isCurrent = ::isCurrent) },
            )
        }
    }
}
