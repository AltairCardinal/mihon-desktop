package androidx.preference

import android.content.Context
import android.widget.EditText

/**
 * Desktop stub for androidx.preference.EditTextPreference.
 */
open class EditTextPreference(context: Context) : DialogPreference(context) {

    private var textValue: String? = null
    private var textSet = false
    var text: String?
        get() = desktopString(if (textSet) textValue else defaultValue as? String ?: textValue)
        set(value) {
            textSet = true
            textValue = value
            persistDesktopValue(value)
        }

    private var onBindEditTextListener: OnBindEditTextListener? = null

    fun setOnBindEditTextListener(listener: OnBindEditTextListener?) {
        onBindEditTextListener = listener
    }

    fun desktopIsSensitive(): Boolean {
        val editText = EditText(context)
        onBindEditTextListener?.onBindEditText(editText)
        val type = editText.inputType
        val variation = type and 0xff0
        return (type and 0xf == 1 && variation in setOf(0x80, 0x90, 0xe0)) ||
            (type and 0xf == 2 && variation == 0x10)
    }

    internal fun desktopValidator(): ((String) -> String?)? {
        val listener = onBindEditTextListener ?: return null
        return { candidate ->
            EditText(context).run {
                listener.onBindEditText(this)
                setText(candidate)
                error?.toString()
            }
        }
    }

    fun interface OnBindEditTextListener {
        fun onBindEditText(editText: EditText)
    }
}
