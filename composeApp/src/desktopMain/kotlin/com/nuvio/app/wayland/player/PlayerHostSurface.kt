package com.nuvio.app.wayland.player

import androidx.compose.ui.unit.IntRect
import co.touchlab.kermit.Logger
import com.nuvio.app.wayland.WaylandHost
import com.nuvio.app.wayland.gpu.Libc
import com.nuvio.app.wayland.wl.Subsurface
import com.nuvio.app.wayland.wl.WaylandClient
import java.lang.foreign.MemorySegment
import kotlin.math.roundToInt

/**
 * What upstream's NativePlayerHost is to its native player, in this mode: a
 * surface above the app's window over the player's area, opaque black, which
 * the player's video draws into. Like the AWT host (a heavyweight), it covers
 * whatever the app draws there, and it is black whenever no video is on it.
 *
 * Shared by the slot, which places it, and the video, which renders into it;
 * it goes when neither uses it any more.
 */
internal class PlayerHostSurface : AutoCloseable {
    private val log = Logger.withTag("WaylandPlayerHost")
    private val globals = WaylandHost.globals
    private val subsurface = Subsurface(globals, WaylandHost.wlSurface, above = true)
    private val black: MemorySegment = blackBuffer()

    val surface: MemorySegment get() = subsurface.surface

    private var users = 1
    private var videoOwned = false
    private var placed = false

    init {
        // Stacking is window state.
        WaylandHost.requestWindowCommit()
    }

    /** Where the player is, in window pixels; null or empty hides it. */
    @Synchronized
    fun place(area: IntRect?) {
        if (area == null || area.width <= 1 || area.height <= 1) {
            placed = false
            // The video leaves its content on its own (its swapchain goes first).
            if (!videoOwned) subsurface.hide()
            return
        }
        val scale = WaylandHost.scale
        val moved = subsurface.place(
            (area.left / scale).roundToInt(), (area.top / scale).roundToInt(),
            (area.width / scale).roundToInt(), (area.height / scale).roundToInt(),
        )
        if (!placed && !videoOwned) subsurface.show(black)
        placed = true
        if (moved) WaylandHost.requestWindowCommit()
    }

    /** The video renders into it from now on (a swapchain on [surface]). */
    @Synchronized
    fun takeVideo() {
        users++
        videoOwned = true
    }

    /** The video's swapchain is gone: black again while placed. */
    @Synchronized
    fun releaseVideo() {
        videoOwned = false
        if (placed) subsurface.show(black) else subsurface.hide()
        release()
    }

    /** The video has no content for now (its swapchain is gone, the area is empty). */
    @Synchronized
    fun hideForVideo() = subsurface.hide()

    @Synchronized
    fun release() {
        if (--users == 0) close()
    }

    override fun close() {
        subsurface.close()
        if (black != MemorySegment.NULL) {
            WaylandClient.request(black, BUFFER_DESTROY, null)
            WaylandClient.destroy(black)
        }
        WaylandHost.requestWindowCommit()
    }

    // One opaque black pixel, stretched over the surface by its viewport.
    private fun blackBuffer(): MemorySegment {
        if (globals.shm == MemorySegment.NULL || !subsurface.canStretch) {
            log.w { "no wl_shm or wp_viewporter: the player's area is not covered before its video" }
            return MemorySegment.NULL
        }
        val fd = Libc.memfd("nuvio-player-host", byteArrayOf(0, 0, 0, 0xFF.toByte()))
        if (fd < 0) return MemorySegment.NULL
        val pool = WaylandClient.request(globals.shm, SHM_CREATE_POOL, WaylandClient.iface("wl_shm_pool"), null, fd, 4)
        Libc.close(fd)
        val buffer = WaylandClient.request(pool, POOL_CREATE_BUFFER, WaylandClient.iface("wl_buffer"), null, 0, 1, 1, 4, SHM_FORMAT_XRGB8888)
        WaylandClient.request(pool, POOL_DESTROY, null)
        WaylandClient.destroy(pool)
        globals.flush()
        return buffer
    }

    private companion object {
        const val SHM_CREATE_POOL = 0
        const val POOL_CREATE_BUFFER = 0
        const val POOL_DESTROY = 1
        const val BUFFER_DESTROY = 0
        const val SHM_FORMAT_XRGB8888 = 1
    }
}
