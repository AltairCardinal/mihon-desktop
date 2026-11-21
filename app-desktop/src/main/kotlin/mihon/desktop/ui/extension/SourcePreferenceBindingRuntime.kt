package mihon.desktop.ui.extension

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.preference.ActionPreference
import eu.kanade.tachiyomi.source.preference.CheckBoxPreference
import eu.kanade.tachiyomi.source.preference.EditTextPreference
import eu.kanade.tachiyomi.source.preference.JvmPreferenceItem
import eu.kanade.tachiyomi.source.preference.JvmPreferenceStorageUnavailableException
import eu.kanade.tachiyomi.source.preference.SwitchPreference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import mihon.desktop.extension.DesktopZaimanhuaSessionAuthority
import java.util.concurrent.atomic.AtomicBoolean

internal enum class PreferenceActionFeedback { Failed, Unavailable, Rejected, Busy }

internal class PreferenceBindingResult(
    val value: Any? = null,
    val feedback: PreferenceActionFeedback? = null,
    val validationError: String? = null,
) {
    override fun toString() = "PreferenceBindingResult(feedback=$feedback, value=<redacted>)"
}

/** One displayed source owns this admission gate; plugin work never holds a UI or store lock. */
internal class SourcePreferenceBindingRuntime(
    private val sourceIsCurrent: () -> Boolean,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val source: Source? = null,
) : AutoCloseable {
    private val active = AtomicBoolean(true)
    private val mutableBusy = MutableStateFlow(false)
    val busy = mutableBusy.asStateFlow()
    private val mutableRefreshVersion = MutableStateFlow(0)
    val refreshVersion = mutableRefreshVersion.asStateFlow()

    suspend fun load(item: JvmPreferenceItem): PreferenceBindingResult = guarded {
        if (!current()) return@guarded unavailable()
        val binding = item.binding ?: return@guarded unavailable()
        binding.refresh()
        if (!current()) return@guarded unavailable()
        PreferenceBindingResult(copyValue(binding.read()))
    }

    suspend fun execute(item: JvmPreferenceItem, candidate: Any?): PreferenceBindingResult {
        if (!mutableBusy.compareAndSet(
                false,
                true,
            )
        ) {
            return PreferenceBindingResult(feedback = PreferenceActionFeedback.Busy)
        }
        return try {
            guarded {
                val admission = source?.let { DesktopZaimanhuaSessionAuthority.enterSettings(it, item.key) }
                try {
                    if (!current()) return@guarded unavailable()
                    val binding = item.binding ?: return@guarded unavailable()
                    val before = copyValue(binding.read())
                    if (item is EditTextPreference) {
                        val error = item.validator?.invoke(candidate as String)
                        if (error != null) {
                            return@guarded PreferenceBindingResult(before, PreferenceActionFeedback.Rejected, error)
                        }
                    }
                    val accepted = if (item is ActionPreference) {
                        // False is Android's click propagation result, not an authentication failure.
                        binding.click()
                        true
                    } else {
                        binding.change(candidate)
                    }
                    if (!current()) return@guarded unavailable()
                    val afterCallback = copyValue(binding.read())
                    if (item !is ActionPreference && accepted && afterCallback == before &&
                        afterCallback != candidate
                    ) {
                        // A listener may have saved a canonical value or removed a credential itself.
                        if (!current()) return@guarded unavailable()
                        binding.write(copyValue(candidate))
                    }
                    if (!current()) return@guarded unavailable()
                    binding.refresh()
                    val transientBooleanAction =
                        item.key.isEmpty() && (item is SwitchPreference || item is CheckBoxPreference)
                    PreferenceBindingResult(
                        copyValue(binding.read()),
                        PreferenceActionFeedback.Rejected.takeUnless { accepted || transientBooleanAction },
                    )
                } finally {
                    admission?.close()
                }
            }
        } finally {
            mutableBusy.value = false
            // Callbacks may alter another preference or partially save before throwing.
            mutableRefreshVersion.update { it + 1 }
        }
    }

    private suspend fun current(): Boolean {
        currentCoroutineContext().ensureActive()
        return active.get() && sourceIsCurrent()
    }

    private suspend fun guarded(block: suspend () -> PreferenceBindingResult): PreferenceBindingResult = withContext(
        dispatcher,
    ) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: JvmPreferenceStorageUnavailableException) {
            unavailable()
        } catch (_: LinkageError) {
            unavailable()
        } catch (_: UnsupportedOperationException) {
            unavailable()
        } catch (_: Exception) {
            PreferenceBindingResult(feedback = PreferenceActionFeedback.Failed)
        }
    }

    override fun close() {
        active.set(false)
    }

    private fun unavailable() = PreferenceBindingResult(feedback = PreferenceActionFeedback.Unavailable)

    private fun copyValue(value: Any?): Any? = if (value is Set<*>) value.toSet() else value
}
