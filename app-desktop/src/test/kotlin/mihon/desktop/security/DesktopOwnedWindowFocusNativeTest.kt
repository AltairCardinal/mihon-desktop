package mihon.desktop.security

import mihon.desktop.DesktopWindowFocusRegistration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.awt.EventQueue
import java.awt.Frame
import java.awt.event.WindowEvent

@Tag("native-window")
class DesktopOwnedWindowFocusNativeTest {
    private class Lifecycle : DesktopAppLockLifecycle {
        val events = mutableListOf<String>()
        override fun onApplicationStarted() {
            events += "started"
        }
        override fun onApplicationStopped() {
            events += "stopped"
        }
    }

    @Test
    fun `same owner window handoff does not stop the app while other owners and null keep normal lifecycle`() {
        EventQueue.invokeAndWait {
            val main = Frame()
            val browser = Frame()
            val anotherOwner = Frame()
            val lifecycle = Lifecycle()
            val otherLifecycle = Lifecycle()
            val mainRegistration = register(main, lifecycle)
            val browserRegistration = register(browser, lifecycle)
            val otherRegistration = register(anotherOwner, otherLifecycle)
            try {
                lost(main, browser)
                gained(browser, main)
                lost(browser, main)
                gained(main, browser)
                assertEquals(
                    emptyList<String>(),
                    lifecycle.events,
                    "An app-owned browser must not create an AppStopped transition",
                )
                lost(browser, anotherOwner)
                gained(browser, anotherOwner)
                lost(main, null)
                gained(main, null)
                assertEquals(listOf("stopped", "started", "stopped", "started"), lifecycle.events)
                assertEquals(emptyList<String>(), otherLifecycle.events)
            } finally {
                mainRegistration.close()
                browserRegistration.close()
                otherRegistration.close()
                main.dispose()
                browser.dispose()
                anotherOwner.dispose()
            }
        }
    }

    @Test
    fun `closed browser permits one exact return but never suppresses later or external focus lifecycle`() {
        EventQueue.invokeAndWait {
            val main = Frame()
            val browser = Frame()
            val lifecycle = Lifecycle()
            val mainRegistration = register(main, lifecycle)
            val browserRegistration = register(browser, lifecycle)
            try {
                browserRegistration.close()
                browserRegistration.close()
                assertEquals(0, browser.windowFocusListeners.size)
                gained(main, browser)
                assertEquals(emptyList<String>(), lifecycle.events)
                gained(main, browser)
                assertEquals(listOf("started"), lifecycle.events)
                register(browser, lifecycle).close()
                lost(main, null)
                gained(main, browser)
                assertEquals(listOf("started", "stopped", "started"), lifecycle.events)
            } finally {
                mainRegistration.close()
                browserRegistration.close()
                main.dispose()
                browser.dispose()
            }
        }
    }

    private fun register(window: Frame, lifecycle: Lifecycle) = DesktopWindowFocusRegistration(
        lifecycle = lifecycle,
        removeListener = window::removeWindowFocusListener,
        addListener = window::addWindowFocusListener,
        window = window,
    )

    private fun lost(from: Frame, to: Frame?) = from.windowFocusListeners.single().windowLostFocus(
        WindowEvent(from, WindowEvent.WINDOW_LOST_FOCUS, to),
    )

    private fun gained(to: Frame, from: Frame?) = to.windowFocusListeners.single().windowGainedFocus(
        WindowEvent(to, WindowEvent.WINDOW_GAINED_FOCUS, from),
    )
}
