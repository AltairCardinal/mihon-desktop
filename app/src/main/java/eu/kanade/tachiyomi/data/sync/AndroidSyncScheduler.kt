package eu.kanade.tachiyomi.data.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import logcat.LogPriority
import logcat.logcat
import mihon.data.sync.runtime.SyncRuntime
import mihon.domain.sync.runtime.SyncPreferences
import mihon.domain.sync.runtime.SyncTrigger
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.TimeUnit

class AndroidSyncScheduler(
    private val context: Context,
    private val runtime: SyncRuntime,
    private val sourceReadiness: () -> StateFlow<Boolean> = { Injekt.get<SourceManager>().isInitialized },
) {
    private var running: Job? = null
    private var foregroundRecovery: Job? = null
    private val recoveryQueue = Mutex()

    @Synchronized
    fun start(scope: CoroutineScope): Job {
        running?.takeIf { it.isActive }?.let { return it }
        val initialCompletion = runtime.coordinator.activity.value.completion
        return scope.launch(Dispatchers.IO) {
            launch { runtime.observeLocalSourceChanges() }
            launch {
                val wake = runtime.sourceSessionWake
                var observed = 0L
                wake.collect { revision ->
                    if (revision == observed) return@collect
                    delay(750L)
                    observed = wake.value
                    scheduleRecoveryIfNeeded()
                }
            }
            launch {
                try {
                    sourceReadiness().first { it }
                    runtime.recoverPersistedSourceSessions()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Keep ordinary scheduling independent; later resume can retry the local inbox.
                }
            }
            launch {
                var observedCompletion = initialCompletion
                runtime.coordinator.activity.collect { activity ->
                    if (activity.completion == observedCompletion) return@collect
                    observedCompletion = activity.completion
                    scheduleRecoveryIfNeeded(includeSourceSessions = activity.completedTrigger != SyncTrigger.RECOVERY)
                }
            }
            launch {
                val preferences = runtime.preferences
                combine(
                    preferences.periodMinutes.changes(),
                    preferences.scheduleAnchor.changes(),
                    preferences.lastAttempt.changes(),
                    preferences.lastSuccess.changes(),
                ) { minutes, anchor, attempt, success ->
                    val period = minutes.takeIf(SyncPreferences.intervals::contains) ?: 0
                    period to if (period == 0) {
                        0L
                    } else {
                        maxOf(anchor, attempt, success) +
                            TimeUnit.MINUTES.toMillis(period.toLong())
                    }
                }
                    .distinctUntilChanged()
                    .collect { (minutes, deadline) -> schedule(minutes, deadline) }
            }
            launch {
                val resumed = runtime.resumeIfNeeded()
                if (!resumed && runtime.preferences.startup.get()) {
                    runtime.coordinator.synchronize(SyncTrigger.STARTUP)
                }
                scheduleRecoveryIfNeeded()
            }
        }.also { running = it }
    }

    /** Called from ProcessLifecycleOwner when the app becomes interactive again. */
    @Synchronized
    fun resumeIfNeeded(scope: CoroutineScope): Job {
        foregroundRecovery?.takeIf { it.isActive }?.let { return it }
        return scope.launch(Dispatchers.IO) {
            runtime.resumeIfNeeded()
            scheduleRecoveryIfNeeded()
        }.also { foregroundRecovery = it }
    }

    private suspend fun scheduleRecoveryIfNeeded(includeSourceSessions: Boolean = true) {
        try {
            runtime.scheduledRecoveryDelayMillis(includeSourceSessions)?.let { enqueueRecovery(it) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            logcat(LogPriority.ERROR) { "Unable to schedule synchronization recovery" }
        }
    }

    private suspend fun enqueueRecovery(delayMillis: Long): Unit = recoveryQueue.withLock {
        val manager = WorkManager.getInstance(context)
        val work = manager.getWorkInfosForUniqueWorkFlow(RECOVERY_WORK_NAME).first()
        if (work.any { it.state in setOf(WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED) }) return@withLock
        val policy = if (work.any { it.state == WorkInfo.State.RUNNING }) {
            ExistingWorkPolicy.APPEND_OR_REPLACE
        } else {
            ExistingWorkPolicy.KEEP
        }
        manager.enqueueUniqueWork(
            RECOVERY_WORK_NAME,
            policy,
            OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
                .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
                .setInputData(androidx.work.workDataOf(SyncWorker.RECOVERY_KEY to true))
                .build(),
        ).await()
    }

    private fun schedule(minutes: Int, deadline: Long) {
        val manager = WorkManager.getInstance(context)
        if (minutes == 0) {
            manager.cancelUniqueWork(WORK_NAME)
        } else {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(minutes.toLong(), TimeUnit.MINUTES)
                .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
                .setNextScheduleTimeOverride(deadline)
                .build()
            manager.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }
    }

    companion object {
        const val WORK_NAME = "mihon-sync-periodic"
        const val RECOVERY_WORK_NAME = "mihon-sync-recovery"
    }
}
