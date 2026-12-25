@file:OptIn(ExperimentalComposeUiApi::class)

package com.nuvio.app.wayland.input

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.text.input.CommitTextCommand
import androidx.compose.ui.text.input.SetComposingTextCommand
import com.nuvio.app.wayland.window.GlfwThread
import java.awt.EventQueue
import kotlin.math.roundToInt
import kotlinx.coroutines.awaitCancellation
import org.lwjgl.glfw.GLFW.GLFW_FALSE
import org.lwjgl.glfw.GLFW.GLFW_IME
import org.lwjgl.glfw.GLFW.GLFW_TRUE
import org.lwjgl.glfw.GLFW.glfwResetPreeditText
import org.lwjgl.glfw.GLFW.glfwSetInputMode
import org.lwjgl.glfw.GLFW.glfwSetPreeditCallback
import org.lwjgl.glfw.GLFW.glfwSetPreeditCursorRectangle
import org.lwjgl.system.MemoryUtil

/**
 * Input methods (fcitx5, IBus: composed CJK text, emoji pickers) for the
 * scene's text fields, through GLFW's (text-input-v3 on Wayland).
 *
 * Compose starts a session when a text field takes focus; the input method
 * is on for as long as it lasts, told where the caret is for its candidate
 * window. The text being composed is the field's composition; finished text
 * arrives as typed characters ([commit]).
 *
 * Sessions and edits are on the AWT event thread, GLFW calls on its thread.
 */
internal class TextInputMethod(private val window: Long, private val scale: () -> Float) {
    private var request: PlatformTextInputMethodRequest? = null
    private var composing = false
    private var caret: List<Int>? = null

    init {
        GlfwThread.post {
            glfwSetInputMode(window, GLFW_IME, GLFW_FALSE)
            glfwSetPreeditCallback(window) { _, count, codePoints, _, _, _, _ ->
                val text = buildString { for (i in 0 until count) appendCodePoint(MemoryUtil.memGetInt(codePoints + 4L * i)) }
                EventQueue.invokeLater { preedit(text) }
            }
        }
    }

    val isActive: Boolean get() = request != null

    /** A text field's input session, for as long as Compose keeps it. */
    suspend fun session(request: PlatformTextInputMethodRequest): Nothing {
        this.request = request
        composing = false
        caret = null
        GlfwThread.post { glfwSetInputMode(window, GLFW_IME, GLFW_TRUE) }
        sync()
        try {
            awaitCancellation()
        } finally {
            if (this.request === request) {
                this.request = null
                composing = false
                GlfwThread.post {
                    glfwResetPreeditText(window)
                    glfwSetInputMode(window, GLFW_IME, GLFW_FALSE)
                }
            }
        }
    }

    /** After each scene frame: keeps the candidate window at the caret. */
    fun sync() {
        val rect = request?.focusedRectInRoot() ?: return
        val s = scale()
        val place = listOf(
            (rect.left / s).roundToInt(), (rect.top / s).roundToInt(),
            (rect.width / s).roundToInt().coerceAtLeast(1), (rect.height / s).roundToInt().coerceAtLeast(1),
        )
        if (place == caret) return
        caret = place
        GlfwThread.post { glfwSetPreeditCursorRectangle(window, place[0], place[1], place[2], place[3]) }
    }

    private fun preedit(text: String) {
        val request = request ?: return
        if (text.isEmpty() && !composing) return
        composing = text.isNotEmpty()
        request.onEditCommand(listOf(SetComposingTextCommand(text, 1)))
    }

    /**
     * A typed character, when it is the input method's to place: it replaces
     * the text being composed, and a character outside the BMP cannot travel
     * as one AWT key event. Returns whether it was handled here.
     */
    fun commit(codePoint: Int): Boolean {
        val request = request ?: return false
        if (!composing && !Character.isSupplementaryCodePoint(codePoint)) return false
        composing = false
        request.onEditCommand(listOf(CommitTextCommand(String(Character.toChars(codePoint)), 1)))
        return true
    }
}
