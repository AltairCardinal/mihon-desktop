package androidx.preference

import android.content.Context

/**
 * Desktop stub for androidx.preference.TwoStatePreference.
 */
open class TwoStatePreference(context: Context) : Preference(context) {

    private var checkedValue = false
    private var checkedSet = false
    var isChecked: Boolean
        get() = desktopBoolean(if (checkedSet) checkedValue else defaultValue as? Boolean ?: checkedValue)
        set(value) {
            checkedSet = true
            checkedValue = value
            persistDesktopValue(value)
        }

    var summaryOn: CharSequence? = null
    var summaryOff: CharSequence? = null
}
