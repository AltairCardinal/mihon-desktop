package android.widget

import android.content.Context
import mihon.desktop.domain.DesktopNotification
import mihon.desktop.domain.DesktopNotificationService
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/** Original plugin text notifications use the same in-app snackbar bus as the home UI. */
class Toast private constructor(
    private val message: String,
    private val notifications: DesktopNotificationService,
) {
    fun show() {
        notifications.post(DesktopNotification(title = "", message = message))
    }

    companion object {
        const val LENGTH_SHORT = 0
        const val LENGTH_LONG = 1

        @JvmStatic
        @Suppress("UNUSED_PARAMETER")
        fun makeText(context: Context, text: CharSequence?, duration: Int): Toast =
            Toast(text?.toString().orEmpty(), Injekt.get())
    }
}
