package androidx.preference

import android.content.Context

/**
 * Desktop stub for androidx.preference.MultiSelectListPreference.
 */
open class MultiSelectListPreference(context: Context) : DialogPreference(context) {

    var entries: Array<CharSequence>? = null
    var entryValues: Array<CharSequence>? = null
    private var storedValues: Set<String> = emptySet()
    private var valuesSet = false
    var values: Set<String>
        get() {
            @Suppress("UNCHECKED_CAST")
            val fallback = if (valuesSet) storedValues else defaultValue as? Set<String> ?: storedValues
            return desktopStrings(fallback)
        }
        set(value) {
            valuesSet = true
            storedValues = value.toSet()
            persistDesktopValue(storedValues)
        }

    fun findIndexOfValue(value: String?): Int =
        entryValues?.indexOfFirst { it.toString() == value } ?: -1
}
