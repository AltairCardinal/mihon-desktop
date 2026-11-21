package eu.kanade.tachiyomi.data.sync

import android.content.Context
import android.os.Build
import androidx.work.WorkManager
import androidx.work.await
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import mihon.data.sync.runtime.SyncRuntime
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektRegistrar
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.get
import java.lang.reflect.Type

/** The application and the loopback runtime must never claim the same durable run concurrently. */
internal suspend fun stopStockSyncForLiveSourcePair(context: Context) {
    check(context.packageName == "app.mihon.desktop.fork.dev" && Build.HARDWARE in setOf("ranchu", "goldfish"))
    val scheduler = Injekt.get<AndroidSyncScheduler>()
    val field = AndroidSyncScheduler::class.java.getDeclaredField("running").apply { isAccessible = true }
    val stockJob = withTimeout(15_000) {
        var running = synchronized(scheduler) { field.get(scheduler) as? Job }
        while (running == null) {
            delay(25)
            running = synchronized(scheduler) { field.get(scheduler) as? Job }
        }
        running
    }
    stockJob.cancelAndJoin()
    val workers = WorkManager.getInstance(context)
    workers.cancelUniqueWork(AndroidSyncScheduler.WORK_NAME).await()
    workers.cancelUniqueWork(AndroidSyncScheduler.RECOVERY_WORK_NAME).await()
    Injekt.get<SyncRuntime>().coordinator.cancelAndJoin()
}

internal fun bindLiveSourcePairRuntime(context: Context, runtime: SyncRuntime): () -> Unit {
    val previous = Injekt
    val scheduler = AndroidSyncScheduler(context, runtime)
    Injekt = InjektScope(object : InjektRegistrar by previous.registrar {
        @Suppress("UNCHECKED_CAST")
        override fun <R : Any> getInstance(forType: Type): R = when (forType) {
            SyncRuntime::class.java -> runtime as R
            AndroidSyncScheduler::class.java -> scheduler as R
            else -> previous.getInstance(forType)
        }
    })
    return { Injekt = previous }
}
