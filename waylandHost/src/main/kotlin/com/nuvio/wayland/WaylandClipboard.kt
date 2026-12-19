package com.nuvio.wayland

import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.text.AnnotatedString
import org.lwjgl.glfw.GLFW.glfwGetClipboardString
import org.lwjgl.glfw.GLFW.glfwPostEmptyEvent
import org.lwjgl.glfw.GLFW.glfwSetClipboardString
import java.awt.datatransfer.ClipboardOwner
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

/**
 * The system clipboard, through GLFW's Wayland data device.
 *
 * Compose's desktop clipboard is AWT's, which on Linux is X11, and the
 * compositor only hands the clipboard to X11 while an X11 window has focus.
 *
 * Compose's text fields reach the clipboard through `Clipboard.nativeClipboard`
 * cast to an AWT [java.awt.datatransfer.Clipboard] (that is how the context
 * menu decides whether Paste is enabled), so the bridge is one.
 *
 * GLFW's clipboard calls are main-thread only, so calls from other threads are
 * queued for the main loop ([drain]) and the loop is woken to run them.
 * Construct on the main thread.
 */
class WaylandClipboard(private val window: Long) {
    private val mainThread = Thread.currentThread()
    private val tasks = ConcurrentLinkedQueue<Runnable>()

    /** Run on the main thread, once per loop iteration. */
    fun drain() {
        while (true) (tasks.poll() ?: return).run()
    }

    // Briefly, and never forever if the loop is busy tearing down.
    private fun <T> onMain(block: () -> T): T? {
        if (Thread.currentThread() === mainThread) return block()
        val result = CompletableFuture<T>()
        tasks.add { result.complete(block()) }
        glfwPostEmptyEvent()
        return runCatching { result.get(500, TimeUnit.MILLISECONDS) }.getOrNull()
    }

    private fun readText(): String? = onMain { glfwGetClipboardString(window) }

    private fun writeText(text: String) {
        if (Thread.currentThread() === mainThread) {
            glfwSetClipboardString(window, text)
        } else {
            tasks.add { glfwSetClipboardString(window, text) }
            glfwPostEmptyEvent()
        }
    }

    private fun Transferable.text(): String? =
        takeIf { it.isDataFlavorSupported(DataFlavor.stringFlavor) }
            ?.getTransferData(DataFlavor.stringFlavor) as? String

    private fun ClipEntry.text(): String? = (nativeClipEntry as? Transferable)?.text()

    private val awt = object : java.awt.datatransfer.Clipboard("wayland") {
        override fun getContents(requestor: Any?): Transferable? = readText()?.let(::StringSelection)

        override fun setContents(contents: Transferable?, owner: ClipboardOwner?) {
            writeText(contents?.text().orEmpty())
        }

        override fun getAvailableDataFlavors(): Array<DataFlavor> =
            if (readText().isNullOrEmpty()) emptyArray() else arrayOf(DataFlavor.stringFlavor)

        override fun isDataFlavorAvailable(flavor: DataFlavor): Boolean =
            flavor == DataFlavor.stringFlavor && !readText().isNullOrEmpty()

        override fun getData(flavor: DataFlavor): Any =
            if (flavor == DataFlavor.stringFlavor) readText().orEmpty()
            else throw UnsupportedFlavorException(flavor)
    }

    /** For text fields, LocalClipboard and every layer's platform context. */
    val clipboard: Clipboard = object : Clipboard {
        override suspend fun getClipEntry(): ClipEntry? = awt.getContents(null)?.let(::ClipEntry)

        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            writeText(clipEntry?.text().orEmpty())
        }

        override val nativeClipboard: Any get() = awt
    }

    /** For LocalClipboardManager, which the app still uses to copy links. */
    @Suppress("DEPRECATION")
    val manager: ClipboardManager = object : ClipboardManager {
        override fun setText(annotatedString: AnnotatedString) = writeText(annotatedString.text)

        override fun getText(): AnnotatedString? = readText()?.let(::AnnotatedString)

        override fun getClip(): ClipEntry? = readText()?.let { ClipEntry(StringSelection(it)) }

        override fun setClip(clipEntry: ClipEntry?) = writeText(clipEntry?.text().orEmpty())
    }
}
