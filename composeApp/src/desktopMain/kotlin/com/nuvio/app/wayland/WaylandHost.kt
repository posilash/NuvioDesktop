package com.nuvio.app.wayland

import com.nuvio.app.wayland.gpu.GpuDevice
import com.nuvio.app.wayland.wl.WaylandGlobals

/**
 * What the players need from the running host: the device, the compositor
 * connection, the window they attach to, and its scale. Set once the window
 * is up; players only exist after that.
 */
internal object WaylandHost {
    lateinit var gpu: GpuDevice
        private set
    lateinit var globals: WaylandGlobals
        private set
    var wlDisplay: Long = 0L
        private set
    var wlSurface: Long = 0L
        private set

    /** Window pixels per surface unit. */
    @Volatile var scale: Float = 1f
        internal set

    private var commitWindow: () -> Unit = {}

    /** Sets the pointer's shape by CSS cursor name ("none" hides it). */
    @Volatile var setCursor: (String) -> Unit = {}

    fun attach(gpu: GpuDevice, wlDisplay: Long, wlSurface: Long, commitWindow: () -> Unit) {
        this.gpu = gpu
        this.wlDisplay = wlDisplay
        this.wlSurface = wlSurface
        this.globals = WaylandGlobals.of(wlDisplay)
        this.commitWindow = commitWindow
    }

    /** Subsurface positions are window state; this gets them applied. */
    fun requestWindowCommit() = commitWindow()
}
