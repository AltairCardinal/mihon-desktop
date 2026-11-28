package mihon.desktop.ui.browser

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import mihon.desktop.BindDesktopWindowLifecycle
import mihon.desktop.platform.browser.DesktopSourceBrowserController
import mihon.desktop.privacy.DesktopWindowPrivacy
import mihon.desktop.privacy.DesktopWindowPrivacyController
import mihon.desktop.security.DesktopAppLock
import mihon.desktop.settings.DesktopAppPreferences
import java.awt.Window

@Composable
fun DesktopSourceBrowserRuntimeHost(
    controller: DesktopSourceBrowserController,
    appLock: DesktopAppLock,
    securityPreferences: SecurityPreferences,
    appPreferences: DesktopAppPreferences,
    visible: Boolean = true,
) {
    val session by controller.activeSession.collectAsState()
    val lockState by appLock.state.collectAsState()
    session?.let { current ->
        var bound by remember(current) { mutableStateOf(false) }
        val privacy = remember(current) {
            DesktopWindowPrivacyController(securityPreferences, appPreferences, DesktopWindowPrivacy())
        }
        val primaryWindow = remember(current) { java.util.concurrent.atomic.AtomicReference<Window?>() }
        val protection by privacy.state.collectAsState()
        DesktopSourceBrowserWindow(
            current,
            visible = visible && bound && !lockState.requiresUnlock &&
                (!protection.shouldProtect || protection.appliedProtected == true),
            controller = controller,
            windowBinding = { window ->
                val windowPrivacy = remember(window) {
                    if (primaryWindow.compareAndSet(null, window) || primaryWindow.get() === window) {
                        privacy
                    } else {
                        DesktopWindowPrivacyController(securityPreferences, appPreferences, DesktopWindowPrivacy())
                    }
                }
                BindDesktopWindowLifecycle(window, appLock, windowPrivacy)
                SideEffect { if (primaryWindow.get() === window) bound = true }
            },
            onClosed = { controller.windowClosed(current) },
        )
    }
}

@Composable
internal fun BindSourceBrowserWindow(
    window: Window,
    appLock: DesktopAppLock,
    securityPreferences: SecurityPreferences,
    appPreferences: DesktopAppPreferences,
    onBound: () -> Unit = {},
) {
    val privacy = remember(window) {
        DesktopWindowPrivacyController(securityPreferences, appPreferences, DesktopWindowPrivacy())
    }
    BindDesktopWindowLifecycle(window, appLock, privacy)
    SideEffect(onBound)
}
