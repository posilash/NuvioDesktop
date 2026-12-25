package com.nuvio.app.wayland.input

import co.touchlab.kermit.Logger
import java.awt.Component
import java.awt.DefaultKeyboardFocusManager
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.KeyboardFocusManager
import java.awt.Window
import java.awt.event.KeyEvent

/**
 * Stands in for AWT's focus model while the app's window is a Wayland one.
 *
 * The app's desktop code listens to AWT: keyboard shortcuts are
 * KeyEventDispatchers, foreground tracking watches the focus manager's
 * active window. Through AWT's public focus API this keeps both working
 * without touching that code: key events are offered to the dispatchers
 * before Compose sees them, as AWT does, and the active window follows the
 * Wayland window's keyboard focus.
 */
internal object AwtFocusBridge {
    private val log = Logger.withTag("WaylandAwtFocus")

    /** The source of synthesized key events: a lightweight component, never shown. */
    val eventSource: Component = object : Component() {}

    private var manager: Manager? = null

    // A Window can only exist with a display; headless, the active window
    // stays unset and the app sees itself as in the background.
    /** The Wayland window as AWT sees it: a Frame never shown, the target of focus. */
    val window: Window? = if (GraphicsEnvironment.isHeadless()) null else Frame("Nuvio")

    private class Manager : DefaultKeyboardFocusManager() {
        fun offer(event: KeyEvent): Boolean = keyEventDispatchers.orEmpty().any { it.dispatchKeyEvent(event) }

        fun activate(window: Window?) {
            setGlobalActiveWindow(window)
            setGlobalFocusedWindow(window)
        }
    }

    fun install() {
        if (manager != null) return
        manager = Manager().also(KeyboardFocusManager::setCurrentKeyboardFocusManager)
        if (window == null) log.w { "AWT is headless; the app's foreground tracking sees no window" }
    }

    /** Offers [event] to the app's AWT key dispatchers; true if one consumed it. */
    fun offer(event: KeyEvent): Boolean = manager?.offer(event) ?: false

    fun setFocused(focused: Boolean) {
        manager?.activate(if (focused) window else null)
    }
}
