package com.nuvio.app.wayland.wl

import co.touchlab.kermit.Logger
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import kotlin.math.roundToInt

/** How a surface's pixels are to be read, in color-management-v1 terms. */
internal data class ColorDescription(
    val primaries: Int,
    val transfer: Int,
    /** cd/m². */
    val minLuminance: Double,
    /** Null leaves the luminances to the compositor's defaults for the transfer. */
    val maxLuminance: Int?,
    val referenceLuminance: Int,
    /** Mastering display red, green, blue, white as CIE 1931 xy, or null. */
    val mastering: List<Double>?,
    val masteringMinLuminance: Double,
    val masteringMaxLuminance: Int,
    val maxCll: Int,
    val maxFall: Int,
)

/**
 * A surface's colour description (wp_color_management_surface_v1). The
 * surface's swapchain uses the pass-through colour space, so this is the only
 * description it has: none means sRGB.
 */
internal class SurfaceColor(private val globals: WaylandGlobals, surface: MemorySegment) : AutoCloseable {
    private val log = Logger.withTag("WaylandColor")
    private val arena = Arena.ofShared()
    private val managed: MemorySegment = synchronized(globals) {
        WaylandClient.request(globals.colorManager, MANAGER_GET_SURFACE, ProtocolInterface.colorManagementSurface.segment, null, surface)
    }
    private var description: MemorySegment? = null
    @Volatile private var outcome = 0

    @Suppress("unused") private fun failed(data: MemorySegment, d: MemorySegment, cause: Int, message: MemorySegment) {
        log.w { "the compositor refused the colour description: ${message.reinterpret(Long.MAX_VALUE).getString(0)}" }
        outcome = -1
    }

    @Suppress("unused") private fun ready(data: MemorySegment, d: MemorySegment, identity: Int) {
        outcome = 1
    }

    private val listener = run {
        val lookup = MethodHandles.lookup()
        WaylandClient.listener(
            arena,
            WaylandClient.upcall(
                arena,
                lookup.findVirtual(
                    SurfaceColor::class.java, "failed",
                    MethodType.methodType(Void.TYPE, MemorySegment::class.java, MemorySegment::class.java, Int::class.java, MemorySegment::class.java),
                ).bindTo(this),
                FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT, ADDRESS),
            ),
            WaylandClient.upcall(
                arena,
                lookup.findVirtual(
                    SurfaceColor::class.java, "ready",
                    MethodType.methodType(Void.TYPE, MemorySegment::class.java, MemorySegment::class.java, Int::class.java),
                ).bindTo(this),
                FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT),
            ),
        )
    }

    /**
     * Describes the surface (takes effect with its next commit), or, with null,
     * goes back to no description. Returns whether the compositor accepted it.
     */
    fun describe(color: ColorDescription?): Boolean = synchronized(globals) {
        if (color == null) {
            WaylandClient.request(managed, SURFACE_UNSET, null)
            dropDescription()
            globals.flush()
            return true
        }
        val creator = WaylandClient.request(globals.colorManager, MANAGER_CREATE_PARAMETRIC, ProtocolInterface.imageDescriptionCreatorParams.segment, null)
        WaylandClient.request(creator, CREATOR_SET_PRIMARIES_NAMED, null, color.primaries)
        WaylandClient.request(creator, CREATOR_SET_TF_NAMED, null, color.transfer)
        if (color.maxLuminance != null && FEATURE_SET_LUMINANCES in globals.colorFeatures) {
            WaylandClient.request(
                creator, CREATOR_SET_LUMINANCES, null,
                (color.minLuminance * 10000).roundToInt(), color.maxLuminance, color.referenceLuminance,
            )
        }
        if (FEATURE_SET_MASTERING_DISPLAY_PRIMARIES in globals.colorFeatures) {
            color.mastering?.let { p ->
                WaylandClient.request(creator, CREATOR_SET_MASTERING_PRIMARIES, null, *p.map { (it * 1_000_000).roundToInt() as Any? }.toTypedArray())
            }
            if (color.masteringMaxLuminance > 0) {
                WaylandClient.request(
                    creator, CREATOR_SET_MASTERING_LUMINANCE, null,
                    (color.masteringMinLuminance * 10000).roundToInt(), color.masteringMaxLuminance,
                )
            }
        }
        if (color.maxCll > 0) WaylandClient.request(creator, CREATOR_SET_MAX_CLL, null, color.maxCll)
        if (color.maxFall > 0) WaylandClient.request(creator, CREATOR_SET_MAX_FALL, null, color.maxFall)
        val created = WaylandClient.request(creator, CREATOR_CREATE, ProtocolInterface.imageDescription.segment, null)
        WaylandClient.destroy(creator)
        WaylandClient.addListener(created, listener)
        outcome = 0
        while (outcome == 0) {
            if (WaylandClient.roundtrip(globals.display, globals.queue) < 0) break
        }
        if (outcome != 1) {
            WaylandClient.request(created, DESCRIPTION_DESTROY, null)
            WaylandClient.destroy(created)
            return false
        }
        WaylandClient.request(managed, SURFACE_SET_DESCRIPTION, null, created, INTENT_PERCEPTUAL)
        dropDescription()
        description = created
        globals.flush()
        true
    }

    private fun dropDescription() {
        description?.let {
            WaylandClient.request(it, DESCRIPTION_DESTROY, null)
            WaylandClient.destroy(it)
        }
        description = null
    }

    override fun close() = synchronized(globals) {
        dropDescription()
        WaylandClient.request(managed, SURFACE_DESTROY, null)
        WaylandClient.destroy(managed)
        globals.flush()
        arena.close()
    }

    companion object {
        private const val MANAGER_GET_SURFACE = 2
        private const val MANAGER_CREATE_PARAMETRIC = 5
        private const val SURFACE_DESTROY = 0
        private const val SURFACE_SET_DESCRIPTION = 1
        private const val SURFACE_UNSET = 2
        private const val CREATOR_CREATE = 0
        private const val CREATOR_SET_TF_NAMED = 1
        private const val CREATOR_SET_PRIMARIES_NAMED = 3
        private const val CREATOR_SET_LUMINANCES = 5
        private const val CREATOR_SET_MASTERING_PRIMARIES = 6
        private const val CREATOR_SET_MASTERING_LUMINANCE = 7
        private const val CREATOR_SET_MAX_CLL = 8
        private const val CREATOR_SET_MAX_FALL = 9
        private const val DESCRIPTION_DESTROY = 0
        const val INTENT_PERCEPTUAL = 0

        const val FEATURE_PARAMETRIC = 1
        const val FEATURE_SET_LUMINANCES = 4
        const val FEATURE_SET_MASTERING_DISPLAY_PRIMARIES = 5

        const val TF_PQ = 11
        const val TF_HLG = 13

        /** mpv's primaries names in color-management-v1's, as mpv's wayland_common.c maps them. */
        val PRIMARIES = mapOf(
            "bt.709" to 1, "bt.470m" to 2, "bt.601-625" to 3, "bt.601-525" to 4, "film-c" to 5,
            "bt.2020" to 6, "dci-p3" to 8, "display-p3" to 9, "adobe" to 10,
        )

        /** Whether the compositor can take a description of these primaries and transfer. */
        fun supports(globals: WaylandGlobals, primaries: Int, transfer: Int): Boolean =
            globals.colorManager != MemorySegment.NULL &&
                FEATURE_PARAMETRIC in globals.colorFeatures &&
                INTENT_PERCEPTUAL in globals.colorIntents &&
                primaries in globals.colorPrimaries &&
                transfer in globals.colorTransfers
    }
}
