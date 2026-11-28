package eu.kanade.tachiyomi.network

import android.os.Looper
import android.util.Log
import android.webkit.WebView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Process-owned native releases. Values remain exclusively in CookieManager, never in this queue. */
object AndroidCookieWebViewReleases {
    private class Pending(val view: WebView, val onReleased: () -> Unit) {
        var attempts = 0
        var job: Job? = null
    }
    private val pending = IdentityHashMap<WebView, Pending>()
    private val released = Collections.newSetFromMap(WeakHashMap<WebView, Boolean>())
    private val count = AtomicInteger()
    private var processScope: CoroutineScope? = null

    val hasPending: Boolean get() = count.get() != 0

    /** The real App installs its existing ProcessLifecycleOwner scope once. Helpers cannot replace it. */
    fun install(scope: CoroutineScope) {
        mainThread()
        if (processScope == null) processScope = scope
        kick(resetBudget = false)
    }

    /** Foreground re-entry retries only still-owned peers, with a fresh bounded budget. */
    fun retryPending() {
        mainThread()
        kick(resetBudget = true)
    }

    fun release(view: WebView, onReleased: () -> Unit): Boolean {
        mainThread()
        if (view in released) return true
        if (pending.containsKey(view)) return false
        val entry = Pending(view, onReleased)
        pending[view] = entry
        count.incrementAndGet()
        if (attempt(entry)) return true
        schedule(entry)
        return false
    }

    private fun kick(resetBudget: Boolean) {
        pending.values.toList().filter { it.job?.isActive != true }.forEach { entry ->
            if (resetBudget) entry.attempts = 0
            schedule(entry)
        }
    }

    private fun schedule(entry: Pending) {
        if (entry.attempts >= MAX_ATTEMPTS || entry.job?.isActive == true) return
        val scope = processScope ?: return
        entry.job = scope.launch {
            try {
                while (entry.attempts < MAX_ATTEMPTS && pending[entry.view] === entry) {
                    delay(250L * entry.attempts.coerceAtLeast(1))
                    if (attempt(entry)) break
                }
            } finally {
                entry.job = null
            }
        }
    }

    private fun attempt(entry: Pending): Boolean {
        mainThread()
        entry.attempts++
        try {
            // A stopLoading failure does not excuse skipping the actual native destroy.
            try {
                entry.view.stopLoading()
            } catch (_: RuntimeException) { /* Still destroy the owned peer. */ }
            entry.view.destroy()
        } catch (_: RuntimeException) {
            Log.w("CookieObservation", "Native release remains pending; attempt=${entry.attempts}")
            return false
        }
        pending.remove(entry.view)
        count.decrementAndGet()
        released.add(entry.view)
        entry.onReleased()
        return true
    }

    private fun mainThread() {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Native WebView release requires Main" }
    }
    private const val MAX_ATTEMPTS = 3
}
