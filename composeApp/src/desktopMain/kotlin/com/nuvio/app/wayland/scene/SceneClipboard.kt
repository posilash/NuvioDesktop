@file:OptIn(ExperimentalComposeUiApi::class)

package com.nuvio.app.wayland.scene

import androidx.compose.ui.ExperimentalComposeUiApi

import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The Wayland clipboard (through GLFW), for text, which is all the app puts
 * on it. Compose Desktop's ClipEntry carries an AWT Transferable.
 */
internal class SceneClipboard(private val window: SceneWindow) : Clipboard {
    override suspend fun getClipEntry(): ClipEntry? = withContext(Dispatchers.IO) {
        window.clipboardText()?.let { ClipEntry(StringSelection(it)) }
    }

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        val transferable = clipEntry?.nativeClipEntry as? Transferable ?: return
        val text = runCatching {
            transferable.getTransferData(DataFlavor.stringFlavor) as? String
        }.getOrNull() ?: return
        withContext(Dispatchers.IO) { window.setClipboardText(text) }
    }
}
