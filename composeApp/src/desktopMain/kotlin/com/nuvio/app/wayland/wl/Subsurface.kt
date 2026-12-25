package com.nuvio.app.wayland.wl

import java.lang.foreign.MemorySegment

/**
 * A wl_subsurface of the app's window, for content the compositor blends
 * with it instead of the app drawing it: the video below the window (seen
 * through the scene's transparent hole), the player controls above it.
 *
 * Desynchronized, so its frames are shown as they come, independently of the
 * window. It takes no input: the region is empty and the window below or
 * behind it receives every event, which the host routes.
 *
 * Its position is window state, applied with the window's next commit.
 */
internal class Subsurface(
    private val globals: WaylandGlobals,
    parent: Long,
    above: Boolean,
    /** Stacked right above this sibling instead of next to the parent. */
    aboveSibling: MemorySegment? = null,
) : AutoCloseable {
    val surface: MemorySegment = WaylandClient.request(globals.compositor, COMPOSITOR_CREATE_SURFACE, WaylandClient.iface("wl_surface"), null)
    private val parentSurface = MemorySegment.ofAddress(parent)
    private val subsurface: MemorySegment = WaylandClient.request(
        globals.subcompositor, SUBCOMPOSITOR_GET_SUBSURFACE, WaylandClient.iface("wl_subsurface"), null, surface, parentSurface,
    )
    private val viewport: MemorySegment = if (globals.viewporter != MemorySegment.NULL) {
        WaylandClient.request(globals.viewporter, VIEWPORTER_GET_VIEWPORT, ProtocolInterface.viewport.segment, null, surface)
    } else {
        MemorySegment.NULL
    }

    private var x = Int.MIN_VALUE
    private var y = Int.MIN_VALUE
    private var width = 0
    private var height = 0

    init {
        WaylandClient.request(subsurface, SUBSURFACE_SET_DESYNC, null)
        when {
            aboveSibling != null -> WaylandClient.request(subsurface, SUBSURFACE_PLACE_ABOVE, null, aboveSibling)
            above -> WaylandClient.request(subsurface, SUBSURFACE_PLACE_ABOVE, null, parentSurface)
            else -> WaylandClient.request(subsurface, SUBSURFACE_PLACE_BELOW, null, parentSurface)
        }
        val region = WaylandClient.request(globals.compositor, COMPOSITOR_CREATE_REGION, WaylandClient.iface("wl_region"), null)
        WaylandClient.request(surface, SURFACE_SET_INPUT_REGION, null, region)
        WaylandClient.request(region, REGION_DESTROY, null)
        WaylandClient.destroy(region)
        WaylandClient.request(surface, SURFACE_COMMIT, null)
        globals.flush()
    }

    /**
     * Places it at ([x], [y]) in the window, [width] x [height] in surface
     * (logical) units; its buffer is mapped onto that, whatever its pixel size.
     * Returns whether the position changed, which needs a window commit.
     */
    @Synchronized
    fun place(x: Int, y: Int, width: Int, height: Int): Boolean {
        val moved = x != this.x || y != this.y
        if (moved) {
            this.x = x
            this.y = y
            WaylandClient.request(subsurface, SUBSURFACE_SET_POSITION, null, x, y)
        }
        if ((width != this.width || height != this.height) && viewport != MemorySegment.NULL && width > 0 && height > 0) {
            this.width = width
            this.height = height
            WaylandClient.request(viewport, VIEWPORT_SET_DESTINATION, null, width, height)
        }
        globals.flush()
        return moved
    }

    /** Unmaps it: a commit with no buffer. */
    @Synchronized
    fun hide() {
        WaylandClient.request(surface, SURFACE_ATTACH, null, MemorySegment.NULL, 0, 0)
        WaylandClient.request(surface, SURFACE_COMMIT, null)
        globals.flush()
    }

    /** Shows [buffer] (a wl_buffer), stretched over the surface by its viewport. */
    @Synchronized
    fun show(buffer: MemorySegment) {
        WaylandClient.request(surface, SURFACE_ATTACH, null, buffer, 0, 0)
        WaylandClient.request(surface, SURFACE_DAMAGE_BUFFER, null, 0, 0, Int.MAX_VALUE, Int.MAX_VALUE)
        WaylandClient.request(surface, SURFACE_COMMIT, null)
        globals.flush()
    }

    val canStretch: Boolean get() = viewport != MemorySegment.NULL

    override fun close() {
        if (viewport != MemorySegment.NULL) {
            WaylandClient.request(viewport, VIEWPORT_DESTROY, null)
            WaylandClient.destroy(viewport)
        }
        WaylandClient.request(subsurface, SUBSURFACE_DESTROY, null)
        WaylandClient.destroy(subsurface)
        WaylandClient.request(surface, SURFACE_DESTROY, null)
        WaylandClient.destroy(surface)
        globals.flush()
    }

    private companion object {
        const val COMPOSITOR_CREATE_SURFACE = 0
        const val COMPOSITOR_CREATE_REGION = 1
        const val SUBCOMPOSITOR_GET_SUBSURFACE = 1
        const val SUBSURFACE_DESTROY = 0
        const val SUBSURFACE_SET_POSITION = 1
        const val SUBSURFACE_PLACE_ABOVE = 2
        const val SUBSURFACE_PLACE_BELOW = 3
        const val SUBSURFACE_SET_DESYNC = 5
        const val SURFACE_DESTROY = 0
        const val SURFACE_ATTACH = 1
        const val SURFACE_DAMAGE_BUFFER = 9
        const val SURFACE_SET_INPUT_REGION = 5
        const val SURFACE_COMMIT = 6
        const val REGION_DESTROY = 0
        const val VIEWPORTER_GET_VIEWPORT = 1
        const val VIEWPORT_DESTROY = 0
        const val VIEWPORT_SET_DESTINATION = 2
    }
}
