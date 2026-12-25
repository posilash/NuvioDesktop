package com.nuvio.app.wayland.mpv

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_DOUBLE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandle

/**
 * libmpv, bound with the Foreign Function & Memory API.
 *
 * The library is loaded by path or soname once for the process; every later
 * dlopen of libmpv.so.2 (the audio-sync reader's, for one) gets the same one.
 */
internal class LibMpv private constructor(private val lookup: SymbolLookup) {
    private val linker = Linker.nativeLinker()

    private fun handle(name: String, descriptor: FunctionDescriptor): MethodHandle? =
        lookup.find(name).map { linker.downcallHandle(it, descriptor) }.orElse(null)

    private fun required(name: String, descriptor: FunctionDescriptor): MethodHandle =
        handle(name, descriptor) ?: error("libmpv has no $name")

    private val minApiVersion = handle("mpv_vulkan_min_api_version", FunctionDescriptor.of(JAVA_INT))
    private val requiredFeatures = handle("mpv_vulkan_required_features", FunctionDescriptor.of(ADDRESS))

    /** Whether this libmpv has the Vulkan render API (mpv-player/mpv#18952). */
    val hasVulkanRenderApi: Boolean
        get() = minApiVersion != null && requiredFeatures != null && vulkanMinApiVersion != 0

    /** The Vulkan version an instance and device given to mpv need, 0 without Vulkan. */
    val vulkanMinApiVersion: Int by lazy { minApiVersion?.let { it.invokeExact() as Int } ?: 0 }

    /** The VkPhysicalDeviceFeatures2 chain an imported device must enable; static in libmpv. */
    val vulkanRequiredFeatures: Long by lazy {
        requiredFeatures?.let { (it.invokeExact() as MemorySegment).address() } ?: 0L
    }

    /**
     * libplacebo's own list of the features it uses when a device has them
     * (pl_vulkan_recommended_features), from the libplacebo this libmpv
     * loaded; 0 if it cannot be found (a static build). An imported device
     * gets them where the GPU supports them, as one mpv creates would.
     */
    val placeboRecommendedFeatures: Long by lazy {
        runCatching {
            val path = java.io.File("/proc/self/maps").useLines { lines ->
                lines.map { it.substringAfterLast(' ') }.firstOrNull { "/libplacebo.so" in it }
            } ?: return@runCatching 0L
            SymbolLookup.libraryLookup(java.nio.file.Path.of(path), Arena.global())
                .find("pl_vulkan_recommended_features").map { it.address() }.orElse(0L)
        }.getOrDefault(0L)
    }

    // -- Client API (client.h). Void functions are called with invoke, which
    // adapts the result; everything else with invokeExact.
    val create = required("mpv_create", FunctionDescriptor.of(ADDRESS))
    val initialize = required("mpv_initialize", FunctionDescriptor.of(JAVA_INT, ADDRESS))
    val terminateDestroy = required("mpv_terminate_destroy", FunctionDescriptor.ofVoid(ADDRESS))
    val setOptionString = required("mpv_set_option_string", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS))
    val loadConfigFile = required("mpv_load_config_file", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
    val setPropertyString = required("mpv_set_property_string", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS))
    val setProperty = required("mpv_set_property", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS))
    val getProperty = required("mpv_get_property", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS))
    val getPropertyString = required("mpv_get_property_string", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS))
    val command = required("mpv_command", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
    val observeProperty = required("mpv_observe_property", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS, JAVA_INT))
    val waitEvent = required("mpv_wait_event", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_DOUBLE))
    val wakeup = required("mpv_wakeup", FunctionDescriptor.ofVoid(ADDRESS))
    val requestLogMessages = required("mpv_request_log_messages", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
    val free = required("mpv_free", FunctionDescriptor.ofVoid(ADDRESS))
    val errorString = required("mpv_error_string", FunctionDescriptor.of(ADDRESS, JAVA_INT))

    // -- Render API (render.h).
    val renderContextCreate = required("mpv_render_context_create", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS))
    val renderContextFree = required("mpv_render_context_free", FunctionDescriptor.ofVoid(ADDRESS))
    val renderContextRender = required("mpv_render_context_render", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
    val renderContextUpdate = required("mpv_render_context_update", FunctionDescriptor.of(JAVA_LONG, ADDRESS))
    val renderContextReportSwap = required("mpv_render_context_report_swap", FunctionDescriptor.ofVoid(ADDRESS))
    val renderContextSetUpdateCallback = required(
        "mpv_render_context_set_update_callback",
        FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS),
    )

    fun describe(error: Int): String =
        (errorString.invokeExact(error) as MemorySegment).reinterpret(Long.MAX_VALUE).getString(0)

    companion object {
        @Volatile private var instance: LibMpv? = null

        /** Loads libmpv once; throws with the loader's reason when it cannot. */
        fun load(path: String): LibMpv = instance ?: synchronized(this) {
            instance ?: LibMpv(SymbolLookup.libraryLookup(path, Arena.global())).also { instance = it }
        }

        /** The libmpv loaded at startup, if any. */
        val loaded: LibMpv? get() = instance
    }
}
