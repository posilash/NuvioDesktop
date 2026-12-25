package com.nuvio.app.wayland.input

import org.lwjgl.glfw.GLFW.*
import java.awt.event.InputEvent
import java.awt.event.KeyEvent

/**
 * GLFW keys as AWT key events, which is what Compose Desktop and the app's
 * AWT shortcut code both read.
 *
 * GLFW names keys by their US-layout position. AWT names letter and digit
 * keys by what the active layout produces, so for those the layout's own
 * character decides, as it does under AWT on X11 (Ctrl+Z is Ctrl+Z on AZERTY).
 */
internal object KeyMapping {
    fun awtModifiers(mods: Int): Int {
        var m = 0
        if (mods and GLFW_MOD_SHIFT != 0) m = m or InputEvent.SHIFT_DOWN_MASK
        if (mods and GLFW_MOD_CONTROL != 0) m = m or InputEvent.CTRL_DOWN_MASK
        if (mods and GLFW_MOD_ALT != 0) m = m or InputEvent.ALT_DOWN_MASK
        if (mods and GLFW_MOD_SUPER != 0) m = m or InputEvent.META_DOWN_MASK
        return m
    }

    /** The AWT key code for a GLFW key; [layoutName] is glfwGetKeyName's result for it. */
    fun keyCode(key: Int, layoutName: String?): Int {
        layoutName?.singleOrNull()?.uppercaseChar()?.let { c ->
            if (c in 'A'..'Z' || c in '0'..'9') return c.code
        }
        return CODES[key] ?: KeyEvent.VK_UNDEFINED
    }

    fun location(key: Int): Int = when (key) {
        GLFW_KEY_LEFT_SHIFT, GLFW_KEY_LEFT_CONTROL, GLFW_KEY_LEFT_ALT, GLFW_KEY_LEFT_SUPER -> KeyEvent.KEY_LOCATION_LEFT
        GLFW_KEY_RIGHT_SHIFT, GLFW_KEY_RIGHT_CONTROL, GLFW_KEY_RIGHT_ALT, GLFW_KEY_RIGHT_SUPER -> KeyEvent.KEY_LOCATION_RIGHT
        in GLFW_KEY_KP_0..GLFW_KEY_KP_EQUAL -> KeyEvent.KEY_LOCATION_NUMPAD
        else -> KeyEvent.KEY_LOCATION_STANDARD
    }

    /** keyChar of a press, as AWT reports it for keys that produce control characters. */
    fun pressChar(key: Int): Char = when (key) {
        GLFW_KEY_ENTER, GLFW_KEY_KP_ENTER -> '\n'
        GLFW_KEY_TAB -> '\t'
        GLFW_KEY_BACKSPACE -> '\b'
        GLFW_KEY_ESCAPE -> 27.toChar()
        GLFW_KEY_DELETE -> 127.toChar()
        else -> KeyEvent.CHAR_UNDEFINED
    }

    private val CODES: Map<Int, Int> = buildMap {
        put(GLFW_KEY_SPACE, KeyEvent.VK_SPACE)
        put(GLFW_KEY_APOSTROPHE, KeyEvent.VK_QUOTE)
        put(GLFW_KEY_COMMA, KeyEvent.VK_COMMA)
        put(GLFW_KEY_MINUS, KeyEvent.VK_MINUS)
        put(GLFW_KEY_PERIOD, KeyEvent.VK_PERIOD)
        put(GLFW_KEY_SLASH, KeyEvent.VK_SLASH)
        for (i in 0..9) put(GLFW_KEY_0 + i, KeyEvent.VK_0 + i)
        put(GLFW_KEY_SEMICOLON, KeyEvent.VK_SEMICOLON)
        put(GLFW_KEY_EQUAL, KeyEvent.VK_EQUALS)
        for (i in 0..25) put(GLFW_KEY_A + i, KeyEvent.VK_A + i)
        put(GLFW_KEY_LEFT_BRACKET, KeyEvent.VK_OPEN_BRACKET)
        put(GLFW_KEY_BACKSLASH, KeyEvent.VK_BACK_SLASH)
        put(GLFW_KEY_RIGHT_BRACKET, KeyEvent.VK_CLOSE_BRACKET)
        put(GLFW_KEY_GRAVE_ACCENT, KeyEvent.VK_BACK_QUOTE)
        put(GLFW_KEY_WORLD_1, KeyEvent.VK_LESS)
        put(GLFW_KEY_ESCAPE, KeyEvent.VK_ESCAPE)
        put(GLFW_KEY_ENTER, KeyEvent.VK_ENTER)
        put(GLFW_KEY_TAB, KeyEvent.VK_TAB)
        put(GLFW_KEY_BACKSPACE, KeyEvent.VK_BACK_SPACE)
        put(GLFW_KEY_INSERT, KeyEvent.VK_INSERT)
        put(GLFW_KEY_DELETE, KeyEvent.VK_DELETE)
        put(GLFW_KEY_RIGHT, KeyEvent.VK_RIGHT)
        put(GLFW_KEY_LEFT, KeyEvent.VK_LEFT)
        put(GLFW_KEY_DOWN, KeyEvent.VK_DOWN)
        put(GLFW_KEY_UP, KeyEvent.VK_UP)
        put(GLFW_KEY_PAGE_UP, KeyEvent.VK_PAGE_UP)
        put(GLFW_KEY_PAGE_DOWN, KeyEvent.VK_PAGE_DOWN)
        put(GLFW_KEY_HOME, KeyEvent.VK_HOME)
        put(GLFW_KEY_END, KeyEvent.VK_END)
        put(GLFW_KEY_CAPS_LOCK, KeyEvent.VK_CAPS_LOCK)
        put(GLFW_KEY_SCROLL_LOCK, KeyEvent.VK_SCROLL_LOCK)
        put(GLFW_KEY_NUM_LOCK, KeyEvent.VK_NUM_LOCK)
        put(GLFW_KEY_PRINT_SCREEN, KeyEvent.VK_PRINTSCREEN)
        put(GLFW_KEY_PAUSE, KeyEvent.VK_PAUSE)
        for (i in 0..11) put(GLFW_KEY_F1 + i, KeyEvent.VK_F1 + i)
        for (i in 0..11) put(GLFW_KEY_F13 + i, KeyEvent.VK_F13 + i)
        for (i in 0..9) put(GLFW_KEY_KP_0 + i, KeyEvent.VK_NUMPAD0 + i)
        put(GLFW_KEY_KP_DECIMAL, KeyEvent.VK_DECIMAL)
        put(GLFW_KEY_KP_DIVIDE, KeyEvent.VK_DIVIDE)
        put(GLFW_KEY_KP_MULTIPLY, KeyEvent.VK_MULTIPLY)
        put(GLFW_KEY_KP_SUBTRACT, KeyEvent.VK_SUBTRACT)
        put(GLFW_KEY_KP_ADD, KeyEvent.VK_ADD)
        put(GLFW_KEY_KP_ENTER, KeyEvent.VK_ENTER)
        put(GLFW_KEY_KP_EQUAL, KeyEvent.VK_EQUALS)
        put(GLFW_KEY_LEFT_SHIFT, KeyEvent.VK_SHIFT)
        put(GLFW_KEY_RIGHT_SHIFT, KeyEvent.VK_SHIFT)
        put(GLFW_KEY_LEFT_CONTROL, KeyEvent.VK_CONTROL)
        put(GLFW_KEY_RIGHT_CONTROL, KeyEvent.VK_CONTROL)
        put(GLFW_KEY_LEFT_ALT, KeyEvent.VK_ALT)
        put(GLFW_KEY_RIGHT_ALT, KeyEvent.VK_ALT)
        put(GLFW_KEY_LEFT_SUPER, KeyEvent.VK_META)
        put(GLFW_KEY_RIGHT_SUPER, KeyEvent.VK_META)
        put(GLFW_KEY_MENU, KeyEvent.VK_CONTEXT_MENU)
    }
}
