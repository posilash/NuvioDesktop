package com.nuvio.app.wayland.input

import org.lwjgl.glfw.GLFW.*

/**
 * GLFW keys as XKB keycodes and keysyms, which is what WebKit's keyboard
 * events take. The keysym of a printable key is what the active layout
 * produces (glfwGetKeyName); the rest have fixed keysyms.
 */
internal object Keysyms {
    /** Wayland's key codes are evdev codes; XKB's are offset by 8. */
    fun keycode(scancode: Int): Int = scancode + 8

    fun keysym(key: Int, layoutName: String?, shift: Boolean): Int {
        layoutName?.takeIf { it.codePointCount(0, it.length) == 1 }?.let { name ->
            var cp = name.codePointAt(0)
            if (shift && Character.isLetter(cp)) cp = Character.toUpperCase(cp)
            // Latin-1 keysyms are the code points; the rest are Unicode keysyms.
            return if (cp in 0x20..0x7e || cp in 0xa0..0xff) cp else 0x01000000 or cp
        }
        return FIXED[key] ?: 0
    }

    /** WPE modifier bits: control, shift, alt, meta. */
    fun modifiers(mods: Int): Int {
        var m = 0
        if (mods and GLFW_MOD_CONTROL != 0) m = m or 1
        if (mods and GLFW_MOD_SHIFT != 0) m = m or 2
        if (mods and GLFW_MOD_ALT != 0) m = m or 4
        if (mods and GLFW_MOD_SUPER != 0) m = m or 8
        if (mods and GLFW_MOD_CAPS_LOCK != 0) m = m or 16
        return m
    }

    private val FIXED: Map<Int, Int> = buildMap {
        put(GLFW_KEY_SPACE, 0x20)
        put(GLFW_KEY_ESCAPE, 0xff1b)
        put(GLFW_KEY_ENTER, 0xff0d)
        put(GLFW_KEY_TAB, 0xff09)
        put(GLFW_KEY_BACKSPACE, 0xff08)
        put(GLFW_KEY_INSERT, 0xff63)
        put(GLFW_KEY_DELETE, 0xffff)
        put(GLFW_KEY_RIGHT, 0xff53)
        put(GLFW_KEY_LEFT, 0xff51)
        put(GLFW_KEY_DOWN, 0xff54)
        put(GLFW_KEY_UP, 0xff52)
        put(GLFW_KEY_PAGE_UP, 0xff55)
        put(GLFW_KEY_PAGE_DOWN, 0xff56)
        put(GLFW_KEY_HOME, 0xff50)
        put(GLFW_KEY_END, 0xff57)
        put(GLFW_KEY_CAPS_LOCK, 0xffe5)
        put(GLFW_KEY_SCROLL_LOCK, 0xff14)
        put(GLFW_KEY_NUM_LOCK, 0xff7f)
        put(GLFW_KEY_PRINT_SCREEN, 0xff61)
        put(GLFW_KEY_PAUSE, 0xff13)
        for (i in 0..24) put(GLFW_KEY_F1 + i, 0xffbe + i)
        for (i in 0..9) put(GLFW_KEY_KP_0 + i, 0xffb0 + i)
        put(GLFW_KEY_KP_DECIMAL, 0xffae)
        put(GLFW_KEY_KP_DIVIDE, 0xffaf)
        put(GLFW_KEY_KP_MULTIPLY, 0xffaa)
        put(GLFW_KEY_KP_SUBTRACT, 0xffad)
        put(GLFW_KEY_KP_ADD, 0xffab)
        put(GLFW_KEY_KP_ENTER, 0xff8d)
        put(GLFW_KEY_KP_EQUAL, 0xffbd)
        put(GLFW_KEY_LEFT_SHIFT, 0xffe1)
        put(GLFW_KEY_RIGHT_SHIFT, 0xffe2)
        put(GLFW_KEY_LEFT_CONTROL, 0xffe3)
        put(GLFW_KEY_RIGHT_CONTROL, 0xffe4)
        put(GLFW_KEY_LEFT_ALT, 0xffe9)
        put(GLFW_KEY_RIGHT_ALT, 0xffea)
        put(GLFW_KEY_LEFT_SUPER, 0xffeb)
        put(GLFW_KEY_RIGHT_SUPER, 0xffec)
        put(GLFW_KEY_MENU, 0xff67)
    }
}
