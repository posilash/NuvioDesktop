package com.nuvio.app.wayland.wl

import co.touchlab.kermit.Logger
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType

/**
 * The compositor globals the host uses beyond GLFW's, bound once on the
 * host's own event queue: subsurfaces, viewports, and (for HDR video) colour
 * management.
 */
internal class WaylandGlobals private constructor(val display: MemorySegment) {
    private val log = Logger.withTag("WaylandGlobals")
    private val arena = Arena.global()
    val queue: MemorySegment = WaylandClient.createQueue(display)

    var compositor: MemorySegment = MemorySegment.NULL; private set
    var subcompositor: MemorySegment = MemorySegment.NULL; private set
    var viewporter: MemorySegment = MemorySegment.NULL; private set
    var colorManager: MemorySegment = MemorySegment.NULL; private set
    var shm: MemorySegment = MemorySegment.NULL; private set

    /** What the colour manager supports (color-management-v1 enums). */
    val colorFeatures = mutableSetOf<Int>()
    val colorTransfers = mutableSetOf<Int>()
    val colorPrimaries = mutableSetOf<Int>()
    val colorIntents = mutableSetOf<Int>()

    @Suppress("unused") private fun supportedIntent(data: MemorySegment, manager: MemorySegment, value: Int) { colorIntents += value }
    @Suppress("unused") private fun supportedFeature(data: MemorySegment, manager: MemorySegment, value: Int) { colorFeatures += value }
    @Suppress("unused") private fun supportedTransfer(data: MemorySegment, manager: MemorySegment, value: Int) { colorTransfers += value }
    @Suppress("unused") private fun supportedPrimaries(data: MemorySegment, manager: MemorySegment, value: Int) { colorPrimaries += value }
    @Suppress("unused") private fun colorDone(data: MemorySegment, manager: MemorySegment) = Unit

    private class Global(val name: Int, val iface: String, val version: Int)
    private val globals = mutableListOf<Global>()

    @Suppress("unused") // wl_registry.global
    private fun global(data: MemorySegment, registry: MemorySegment, name: Int, iface: MemorySegment, version: Int) {
        globals += Global(name, iface.reinterpret(Long.MAX_VALUE).getString(0), version)
    }

    @Suppress("unused") // wl_registry.global_remove
    private fun globalRemove(data: MemorySegment, registry: MemorySegment, name: Int) = Unit

    init {
        val displayWrapper = WaylandClient.wrapper(display, queue)
        val registry = WaylandClient.request(displayWrapper, WL_DISPLAY_GET_REGISTRY, WaylandClient.iface("wl_registry"), null)
        WaylandClient.destroyWrapper(displayWrapper)
        val lookup = MethodHandles.lookup()
        val listener = WaylandClient.listener(
            arena,
            WaylandClient.upcall(
                arena,
                lookup.findVirtual(
                    WaylandGlobals::class.java, "global",
                    MethodType.methodType(Void.TYPE, MemorySegment::class.java, MemorySegment::class.java, Int::class.java, MemorySegment::class.java, Int::class.java),
                ).bindTo(this),
                FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT),
            ),
            WaylandClient.upcall(
                arena,
                lookup.findVirtual(
                    WaylandGlobals::class.java, "globalRemove",
                    MethodType.methodType(Void.TYPE, MemorySegment::class.java, MemorySegment::class.java, Int::class.java),
                ).bindTo(this),
                FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT),
            ),
        )
        WaylandClient.addListener(registry, listener)
        WaylandClient.roundtrip(display, queue)

        fun bind(name: String, iface: MemorySegment, maxVersion: Int): MemorySegment {
            val global = globals.firstOrNull { it.iface == name } ?: return MemorySegment.NULL
            val version = minOf(global.version, maxVersion)
            val nameString = arena.allocateFrom(name)
            return WaylandClient.requestVersioned(registry, WL_REGISTRY_BIND, iface, version, global.name, nameString, version, null)
        }
        compositor = bind("wl_compositor", WaylandClient.iface("wl_compositor"), 4)
        subcompositor = bind("wl_subcompositor", WaylandClient.iface("wl_subcompositor"), 1)
        viewporter = bind("wp_viewporter", ProtocolInterface.viewporter.segment, 1)
        colorManager = bind("wp_color_manager_v1", ProtocolInterface.colorManager.segment, 1)
        shm = bind("wl_shm", WaylandClient.iface("wl_shm"), 1)
        if (colorManager != MemorySegment.NULL) {
            val valueType = MethodType.methodType(Void.TYPE, MemorySegment::class.java, MemorySegment::class.java, Int::class.java)
            val valueDescriptor = FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT)
            fun handler(name: String) = WaylandClient.upcall(
                arena, lookup.findVirtual(WaylandGlobals::class.java, name, valueType).bindTo(this), valueDescriptor,
            )
            WaylandClient.addListener(
                colorManager,
                WaylandClient.listener(
                    arena,
                    handler("supportedIntent"),
                    handler("supportedFeature"),
                    handler("supportedTransfer"),
                    handler("supportedPrimaries"),
                    WaylandClient.upcall(
                        arena,
                        lookup.findVirtual(
                            WaylandGlobals::class.java, "colorDone",
                            MethodType.methodType(Void.TYPE, MemorySegment::class.java, MemorySegment::class.java),
                        ).bindTo(this),
                        FunctionDescriptor.ofVoid(ADDRESS, ADDRESS),
                    ),
                ),
            )
        }
        WaylandClient.roundtrip(display, queue)
        check(compositor != MemorySegment.NULL && subcompositor != MemorySegment.NULL) {
            "the compositor has no wl_subcompositor"
        }
        if (viewporter == MemorySegment.NULL) log.w { "no wp_viewporter: video is scaled by the compositor at fractional scales" }
    }

    /** The interfaces the compositor advertises, by name, with their versions. */
    fun advertised(name: String): Int? = globals.firstOrNull { it.iface == name }?.version

    fun flush() { WaylandClient.flush(display) }

    companion object {
        private const val WL_DISPLAY_GET_REGISTRY = 1
        private const val WL_REGISTRY_BIND = 0

        @Volatile private var instance: WaylandGlobals? = null

        fun of(display: Long): WaylandGlobals = instance ?: synchronized(this) {
            instance ?: WaylandGlobals(MemorySegment.ofAddress(display)).also { instance = it }
        }
    }
}
