package com.nuvio.app.wayland

import co.touchlab.kermit.Logger
import com.nuvio.app.features.player.desktop.DesktopHostOs

/**
 * Whether the app runs natively on Wayland instead of through XWayland.
 *
 * Opted into with `-Dnuvio.display=wayland` or `NUVIO_DISPLAY=wayland`, and
 * only taken on Linux inside a Wayland session. Decided once, before anything
 * loads a native library, because it picks the player bridge.
 */
internal object WaylandMode {
    private val requested: Boolean by lazy { decide() }
    @Volatile private var unavailable = false

    val enabled: Boolean get() = requested && !unavailable

    /** The native mode could not start (no usable GPU, say): the app runs as it does by default. */
    fun fallBack() {
        unavailable = true
    }

    /** libmpv with the Vulkan render API, by path or soname. */
    val libmpv: String by lazy {
        (System.getProperty("nuvio.libmpv") ?: System.getenv("NUVIO_LIBMPV"))
            ?.takeIf(String::isNotBlank)
            ?: "libmpv.so.2"
    }

    private fun decide(): Boolean {
        val requested = (System.getProperty("nuvio.display") ?: System.getenv("NUVIO_DISPLAY"))
            ?.trim()?.lowercase()
        if (requested != "wayland") return false
        if (DesktopHostOs.current != DesktopHostOs.LINUX) {
            Logger.withTag("WaylandMode").w { "nuvio.display=wayland is Linux-only; using the default display" }
            return false
        }
        if (System.getenv("WAYLAND_DISPLAY").isNullOrBlank()) {
            Logger.withTag("WaylandMode").w { "nuvio.display=wayland outside a Wayland session; using X11" }
            return false
        }
        return true
    }
}
