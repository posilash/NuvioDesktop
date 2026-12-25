package com.nuvio.wayland

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType

/**
 * A wl_surface of the window's own: the video's, stacked below it, or the web
 * chrome's, stacked above it. Neither takes input; it falls through to the
 * window.
 *
 * Only the video's surface is ever presented in an HDR colour space. The window keeps
 * its sRGB swapchain and leaves a transparent hole where the video is, so the
 * compositor treats the UI like any other SDR window and only the video as
 * HDR. With one surface for both, an HDR file switched the whole window,
 * and every UI pixel was read on the PQ curve.
 *
 * libwayland-client through FFM, non-variadic marshalling only
 * (wl_proxy_marshal_array_flags). Everything is created on a private event
 * queue so GLFW's dispatch of the default queue never sees these objects.
 * wp_viewporter is not in libwayland-client, so its wl_interface structs are
 * built here: the buffer is in physical pixels, the surface in logical ones,
 * and at a fractional scale only a viewport can map one onto the other.
 *
 * Position and stacking are subsurface state, applied on the parent's next
 * commit -- the window presents continuously, so that is the next frame.
 *
 * The video's colour is described here (color-management-v1) on a
 * pass-through swapchain, as standalone mpv describes its own surface. The
 * chrome's is left to the Vulkan driver, which describes its sRGB swapchains
 * itself.
 */
class Subsurface(display: Long, parentSurface: Long, above: Boolean = false) : AutoCloseable {
    private companion object {
        const val FEATURE_PARAMETRIC = 1
        const val FEATURE_SET_LUMINANCES = 4
        const val FEATURE_MASTERING = 5
    }

    private val arena = Arena.ofShared()
    private val linker = Linker.nativeLinker()
    private val lib = SymbolLookup.libraryLookup("libwayland-client.so.0", arena)

    private fun fn(name: String, d: FunctionDescriptor) =
        linker.downcallHandle(lib.find(name).orElseThrow { IllegalStateException("libwayland-client: no $name") }, d)

    private val marshal = fn(
        "wl_proxy_marshal_array_flags",
        FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS),
    )
    private val getVersion = fn("wl_proxy_get_version", FunctionDescriptor.of(JAVA_INT, ADDRESS))
    private val createWrapper = fn("wl_proxy_create_wrapper", FunctionDescriptor.of(ADDRESS, ADDRESS))
    private val wrapperDestroy = fn("wl_proxy_wrapper_destroy", FunctionDescriptor.ofVoid(ADDRESS))
    private val setQueue = fn("wl_proxy_set_queue", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS))
    private val addListener = fn("wl_proxy_add_listener", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS))
    private val proxyDestroy = fn("wl_proxy_destroy", FunctionDescriptor.ofVoid(ADDRESS))
    private val createQueue = fn("wl_display_create_queue", FunctionDescriptor.of(ADDRESS, ADDRESS))
    private val queueDestroy = fn("wl_event_queue_destroy", FunctionDescriptor.ofVoid(ADDRESS))
    private val roundtripQueue = fn("wl_display_roundtrip_queue", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
    private val dispatchPending = fn("wl_display_dispatch_queue_pending", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
    private val flush = fn("wl_display_flush", FunctionDescriptor.of(JAVA_INT, ADDRESS))

    private fun iface(name: String): MemorySegment = lib.find(name).orElseThrow().reinterpret(40)

    private val registryIface = iface("wl_registry_interface")
    private val compositorIface = iface("wl_compositor_interface")
    private val subcompositorIface = iface("wl_subcompositor_interface")
    private val surfaceIface = iface("wl_surface_interface")
    private val subsurfaceIface = iface("wl_subsurface_interface")
    private val regionIface = iface("wl_region_interface")

    // struct wl_message { const char *name, *signature; const wl_interface **types; }
    // struct wl_interface { const char *name; int version, method_count;
    //   const wl_message *methods; int event_count; const wl_message *events; }
    private val messageLayout = MemoryLayout.structLayout(ADDRESS, ADDRESS, ADDRESS)
    private val interfaceLayout = MemoryLayout.structLayout(
        ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, MemoryLayout.paddingLayout(4), ADDRESS,
    )

    private fun messages(vararg m: Triple<String, String, List<MemorySegment>>): MemorySegment {
        val seg = arena.allocate(messageLayout, m.size.toLong())
        m.forEachIndexed { i, (name, sig, types) ->
            val base = i * messageLayout.byteSize()
            val typeArray = arena.allocate(ADDRESS, maxOf(types.size, 1).toLong())
            types.forEachIndexed { t, ty -> typeArray.setAtIndex(ADDRESS, t.toLong(), ty) }
            seg.set(ADDRESS, base, arena.allocateFrom(name))
            seg.set(ADDRESS, base + 8, arena.allocateFrom(sig))
            seg.set(ADDRESS, base + 16, typeArray)
        }
        return seg
    }

    private fun defineInterface(
        seg: MemorySegment,
        name: String,
        methods: MemorySegment,
        count: Int,
        events: MemorySegment = MemorySegment.NULL,
        eventCount: Int = 0,
        version: Int = 1,
    ) {
        seg.set(ADDRESS, 0, arena.allocateFrom(name))
        seg.set(JAVA_INT, 8, version)
        seg.set(JAVA_INT, 12, count)
        seg.set(ADDRESS, 16, methods)
        seg.set(JAVA_INT, 24, eventCount)
        seg.set(ADDRESS, 32, events)
    }

    private val viewportIface = arena.allocate(interfaceLayout)
    private val viewporterIface = arena.allocate(interfaceLayout)
    private val colorManagerIface = arena.allocate(interfaceLayout)
    private val colorSurfaceIface = arena.allocate(interfaceLayout)
    private val creatorIface = arena.allocate(interfaceLayout)
    private val imageDescriptionIface = arena.allocate(interfaceLayout)

    init {
        val nul = MemorySegment.NULL
        defineInterface(
            viewportIface, "wp_viewport",
            messages(
                Triple("destroy", "", emptyList()),
                Triple("set_source", "ffff", listOf(nul, nul, nul, nul)),
                Triple("set_destination", "ii", listOf(nul, nul)),
            ),
            3,
        )
        defineInterface(
            viewporterIface, "wp_viewporter",
            messages(
                Triple("destroy", "", emptyList()),
                Triple("get_viewport", "no", listOf(viewportIface, surfaceIface)),
            ),
            2,
        )
        // color-management-v1, up to version 2. Events must be declared even
        // unheard: libwayland rejects an opcode the interface does not list.
        defineInterface(
            imageDescriptionIface, "wp_image_description_v1",
            messages(Triple("destroy", "", emptyList()), Triple("get_information", "n", listOf(nul))),
            2,
            messages(
                Triple("failed", "us", listOf(nul, nul)),
                Triple("ready", "u", listOf(nul)),
                Triple("ready2", "2uu", listOf(nul, nul)),
            ),
            3,
            version = 2,
        )
        defineInterface(
            creatorIface, "wp_image_description_creator_params_v1",
            messages(
                Triple("create", "n", listOf(imageDescriptionIface)),
                Triple("set_tf_named", "u", listOf(nul)),
                Triple("set_tf_power", "u", listOf(nul)),
                Triple("set_primaries_named", "u", listOf(nul)),
                Triple("set_primaries", "iiiiiiii", List(8) { nul }),
                Triple("set_luminances", "uuu", listOf(nul, nul, nul)),
                Triple("set_mastering_display_primaries", "iiiiiiii", List(8) { nul }),
                Triple("set_mastering_luminance", "uu", listOf(nul, nul)),
                Triple("set_max_cll", "u", listOf(nul)),
                Triple("set_max_fall", "u", listOf(nul)),
            ),
            10,
            version = 2,
        )
        defineInterface(
            colorSurfaceIface, "wp_color_management_surface_v1",
            messages(
                Triple("destroy", "", emptyList()),
                Triple("set_image_description", "ou", listOf(imageDescriptionIface, nul)),
                Triple("unset_image_description", "", emptyList()),
            ),
            3,
            version = 2,
        )
        defineInterface(
            colorManagerIface, "wp_color_manager_v1",
            messages(
                Triple("destroy", "", emptyList()),
                Triple("get_output", "no", listOf(nul, nul)),
                Triple("get_surface", "no", listOf(colorSurfaceIface, surfaceIface)),
                Triple("get_surface_feedback", "no", listOf(nul, surfaceIface)),
                Triple("create_icc_creator", "n", listOf(nul)),
                Triple("create_parametric_creator", "n", listOf(creatorIface)),
                Triple("create_windows_scrgb", "n", listOf(imageDescriptionIface)),
                Triple("get_image_description", "2no", listOf(imageDescriptionIface, nul)),
            ),
            8,
            messages(
                Triple("supported_intent", "u", listOf(nul)),
                Triple("supported_feature", "u", listOf(nul)),
                Triple("supported_tf_named", "u", listOf(nul)),
                Triple("supported_primaries_named", "u", listOf(nul)),
                Triple("done", "", emptyList()),
            ),
            5,
            version = 2,
        )
    }

    private val display = MemorySegment.ofAddress(display)
    private val parent = MemorySegment.ofAddress(parentSurface)
    private val queue: MemorySegment = createQueue.invokeExact(this.display) as MemorySegment

    private var compositor = MemorySegment.NULL
    private var subcompositor = MemorySegment.NULL
    private var viewporter = MemorySegment.NULL
    private var colorManager = MemorySegment.NULL
    private var colorSurface = MemorySegment.NULL
    private val features = HashSet<Int>()
    private val transfers = HashSet<Int>()
    private val primaries = HashSet<Int>()
    /** 0 while the image description is pending, 1 ready, -1 failed. */
    private var descriptionState = 0
    private var descriptionError = ""

    /** wl_argument is a union of 8 bytes; one per argument, in signature order. */
    private fun args(vararg a: Any?): MemorySegment {
        val seg = arena.allocate(JAVA_LONG, maxOf(a.size, 1).toLong())
        a.forEachIndexed { i, v ->
            when (v) {
                null -> seg.setAtIndex(ADDRESS, i.toLong(), MemorySegment.NULL)
                is MemorySegment -> seg.setAtIndex(ADDRESS, i.toLong(), v)
                is Int -> seg.setAtIndex(JAVA_INT, i * 2L, v)
                else -> error("unsupported wl_argument $v")
            }
        }
        return seg
    }

    private fun request(proxy: MemorySegment, opcode: Int, vararg a: Any?, flags: Int = 0) {
        marshal.invokeExact(proxy, opcode, MemorySegment.NULL, getVersion.invokeExact(proxy) as Int, flags, args(*a))
            as MemorySegment
    }

    private fun create(
        proxy: MemorySegment,
        opcode: Int,
        iface: MemorySegment,
        version: Int,
        vararg a: Any?,
        flags: Int = 0,
    ): MemorySegment = marshal.invokeExact(proxy, opcode, iface, version, flags, args(*a)) as MemorySegment

    private fun destroyRequest(proxy: MemorySegment, opcode: Int) {
        if (proxy == MemorySegment.NULL) return
        // WL_MARSHAL_FLAG_DESTROY: the request and the proxy's destruction in one.
        marshal.invokeExact(proxy, opcode, MemorySegment.NULL, getVersion.invokeExact(proxy) as Int, 1, args())
            as MemorySegment
    }

    @Suppress("unused")
    private fun onGlobal(data: MemorySegment, registry: MemorySegment, name: Int, iface: MemorySegment, version: Int) {
        when (iface.reinterpret(64).getString(0)) {
            "wl_compositor" -> compositor = bind(registry, name, compositorIface, minOf(version, 4))
            "wl_subcompositor" -> subcompositor = bind(registry, name, subcompositorIface, 1)
            "wp_viewporter" -> viewporter = bind(registry, name, viewporterIface, 1)
            "wp_color_manager_v1" -> colorManager = bind(registry, name, colorManagerIface, minOf(version, 2))
        }
    }

    @Suppress("unused") private fun onIntent(data: MemorySegment, proxy: MemorySegment, v: Int) {}
    @Suppress("unused") private fun onFeature(data: MemorySegment, proxy: MemorySegment, v: Int) { features += v }
    @Suppress("unused") private fun onTransfer(data: MemorySegment, proxy: MemorySegment, v: Int) { transfers += v }
    @Suppress("unused") private fun onPrimaries(data: MemorySegment, proxy: MemorySegment, v: Int) { primaries += v }
    @Suppress("unused") private fun onDone(data: MemorySegment, proxy: MemorySegment) {}

    @Suppress("unused")
    private fun onFailed(data: MemorySegment, proxy: MemorySegment, cause: Int, msg: MemorySegment) {
        descriptionError = "$cause ${msg.reinterpret(1024).getString(0)}"
        descriptionState = -1
    }
    @Suppress("unused") private fun onReady(data: MemorySegment, proxy: MemorySegment, id: Int) { descriptionState = 1 }
    @Suppress("unused") private fun onReady2(data: MemorySegment, proxy: MemorySegment, hi: Int, lo: Int) { descriptionState = 1 }

    private val upcalls = MethodHandles.lookup()
    private fun upcall(name: String, vararg ints: Int): MemorySegment {
        val params: List<Class<*>> = listOf(MemorySegment::class.java, MemorySegment::class.java) + ints.map {
            if (it == 0) Int::class.javaPrimitiveType!! else MemorySegment::class.java
        }
        val layouts = listOf(ADDRESS, ADDRESS) + ints.map { if (it == 0) JAVA_INT else ADDRESS }
        return linker.upcallStub(
            upcalls.bind(this, name, MethodType.methodType(Void.TYPE, params)),
            FunctionDescriptor.ofVoid(*layouts.toTypedArray()),
            arena,
        )
    }
    private fun listener(vararg fns: MemorySegment): MemorySegment =
        arena.allocate(ADDRESS, fns.size.toLong()).also { l -> fns.forEachIndexed { i, f -> l.setAtIndex(ADDRESS, i.toLong(), f) } }

    // 0 marks a uint argument, 1 a pointer.
    private val colorManagerListener by lazy {
        listener(upcall("onIntent", 0), upcall("onFeature", 0), upcall("onTransfer", 0), upcall("onPrimaries", 0), upcall("onDone"))
    }
    private val descriptionListener by lazy {
        listener(upcall("onFailed", 0, 1), upcall("onReady", 0), upcall("onReady2", 0, 0))
    }

    @Suppress("unused")
    private fun onGlobalRemove(data: MemorySegment, registry: MemorySegment, name: Int) {}

    private fun bind(registry: MemorySegment, name: Int, iface: MemorySegment, version: Int): MemorySegment {
        val ifaceName = iface.get(ADDRESS, 0)
        return marshal.invokeExact(registry, 0, iface, version, 0, args(name, ifaceName, version, null))
            as MemorySegment
    }

    val surface: MemorySegment
    private val registry: MemorySegment
    private val subsurface: MemorySegment
    private val viewport: MemorySegment

    init {
        val wrapper = createWrapper.invokeExact(this.display) as MemorySegment
        setQueue.invokeExact(wrapper, queue)
        // wl_display.get_registry, opcode 1, "n".
        registry = create(wrapper, 1, registryIface, 1, null)
        wrapperDestroy.invokeExact(wrapper)

        val lookup = MethodHandles.lookup()
        val global = linker.upcallStub(
            lookup.bind(
                this, "onGlobal",
                MethodType.methodType(
                    Void.TYPE, MemorySegment::class.java, MemorySegment::class.java,
                    Int::class.javaPrimitiveType, MemorySegment::class.java, Int::class.javaPrimitiveType,
                ),
            ),
            FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT),
            arena,
        )
        val globalRemove = linker.upcallStub(
            lookup.bind(
                this, "onGlobalRemove",
                MethodType.methodType(Void.TYPE, MemorySegment::class.java, MemorySegment::class.java, Int::class.javaPrimitiveType),
            ),
            FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT),
            arena,
        )
        val listener = arena.allocate(ADDRESS, 2)
        listener.setAtIndex(ADDRESS, 0, global)
        listener.setAtIndex(ADDRESS, 1, globalRemove)
        addListener.invokeExact(registry, listener, MemorySegment.NULL) as Int
        roundtripQueue.invokeExact(this.display, queue) as Int

        check(compositor != MemorySegment.NULL) { "no wl_compositor" }
        check(subcompositor != MemorySegment.NULL) { "no wl_subcompositor" }
        check(viewporter != MemorySegment.NULL) { "no wp_viewporter" }
        if (colorManager != MemorySegment.NULL) {
            addListener.invokeExact(colorManager, colorManagerListener, MemorySegment.NULL) as Int
            roundtripQueue.invokeExact(this.display, queue) as Int
        }

        // wl_compositor.create_surface, opcode 0, "n".
        surface = create(compositor, 0, surfaceIface, getVersion.invokeExact(compositor) as Int, null)
        // wl_subcompositor.get_subsurface, opcode 1, "noo".
        subsurface = create(subcompositor, 1, subsurfaceIface, 1, null, surface, parent)
        // wp_viewporter.get_viewport, opcode 1, "no".
        viewport = create(viewporter, 1, viewportIface, 1, null, surface)
        // wp_color_manager_v1.get_surface, opcode 2, "no". Created before any
        // swapchain: a driver that describes its own swapchains takes this
        // object itself, and a second one is a fatal protocol error.
        if (!above && colorManager != MemorySegment.NULL && FEATURE_PARAMETRIC in features) {
            colorSurface = create(colorManager, 2, colorSurfaceIface, getVersion.invokeExact(colorManager) as Int, null, surface)
        }

        // The video goes below the window, showing through the UI's transparent
        // hole; the chrome goes above it.
        request(subsurface, if (above) 2 else 3, parent) // place_above / place_below
        request(subsurface, 5) // set_desync: frames here do not wait for the window's commits

        // Input belongs to the window; an empty region lets it fall through.
        val region = create(compositor, 1, regionIface, getVersion.invokeExact(compositor) as Int, null)
        request(surface, 5, region) // set_input_region
        destroyRequest(region, 0)
        request(surface, 6) // commit
        flush.invokeExact(this.display) as Int
    }

    /** Logical position within the window; takes effect on the window's next commit. */
    fun setPosition(x: Int, y: Int) {
        request(subsurface, 1, x, y)
    }

    /** Logical size the physical-pixel buffer is shown at. Latched by this surface's commit. */
    fun setDestination(width: Int, height: Int) {
        request(viewport, 2, width.coerceAtLeast(1), height.coerceAtLeast(1))
    }

    /** An HDR image description, in color-management-v1's units. */
    data class Description(
        val primaries: Int,
        val transfer: Int,
        val pq: Boolean,
        /** cd/m² * 10000. */
        val minLum: Int,
        val maxLum: Int,
        val maxCll: Int,
        val maxFall: Int,
        /** Mastering display red, green, blue and white xy, * 1000000. */
        val mastering: List<Int>?,
    )

    /** Leave the surface's colour management to the Vulkan driver. */
    fun releaseColorManagement() {
        destroyRequest(colorSurface, 0)
        colorSurface = MemorySegment.NULL
    }

    /** True when the host describes this surface's content itself. */
    val colorManaged: Boolean get() = colorSurface != MemorySegment.NULL

    /**
     * Describe the surface's content, or with null leave the compositor's
     * default, sRGB. Latched by the next commit. False if the compositor
     * declined it, which also leaves the default.
     */
    fun describe(d: Description?): Boolean {
        if (colorSurface == MemorySegment.NULL) return false
        if (d == null || d.primaries !in primaries || d.transfer !in transfers) {
            request(colorSurface, 2) // unset_image_description
            return d == null
        }
        val version = getVersion.invokeExact(colorManager) as Int
        // create_parametric_creator, opcode 5.
        val params = create(colorManager, 5, creatorIface, version, null)
        request(params, 3, d.primaries)
        request(params, 1, d.transfer)
        // As mpv's set_color_management: the PQ range, then the metadata,
        // dropped when version 1 would reject it.
        var maxCll = d.maxCll
        var maxFall = d.maxFall
        val metadata = d.minLum / 10000.0 < d.maxLum
        if (version == 1) {
            if (maxCll * 10000 <= d.minLum || maxCll > d.maxLum) maxCll = 0
            if (maxFall * 10000 <= d.minLum || maxFall > d.maxLum) maxFall = 0
        }
        if (maxCll != 0 && maxFall > maxCll) { maxCll = 0; maxFall = 0 }
        if (FEATURE_SET_LUMINANCES in features && d.pq) request(params, 5, 0, 10000, 203)
        if (metadata) {
            if (FEATURE_MASTERING in features) {
                d.mastering?.let { m -> request(params, 6, *m.toTypedArray()) }
                request(params, 7, d.minLum, d.maxLum)
            }
            request(params, 8, maxCll)
            request(params, 9, maxFall)
        }
        descriptionState = 0
        // create, opcode 0: destroys the creator.
        val description = create(params, 0, imageDescriptionIface, version, null, flags = 1)
        addListener.invokeExact(description, descriptionListener, MemorySegment.NULL) as Int
        var rounds = 0
        while (descriptionState == 0 && rounds++ < 10) roundtripQueue.invokeExact(display, queue) as Int
        val ready = descriptionState == 1
        if (ready) {
            request(colorSurface, 1, description, 0) // set_image_description, perceptual
        } else {
            System.err.println("vk-video-surface: image description declined: $descriptionError")
            request(colorSurface, 2)
        }
        destroyRequest(description, 0)
        return ready
    }

    /** Drop events nobody listens to (enter/leave), so the private queue cannot grow. */
    fun drain() {
        dispatchPending.invokeExact(display, queue) as Int
    }

    fun flush() {
        flush.invokeExact(display) as Int
    }

    override fun close() {
        destroyRequest(colorSurface, 0)
        destroyRequest(colorManager, 0)
        destroyRequest(viewport, 0)
        destroyRequest(subsurface, 0)
        destroyRequest(surface, 0)
        destroyRequest(viewporter, 0)
        if (subcompositor != MemorySegment.NULL) destroyRequest(subcompositor, 0)
        if (compositor != MemorySegment.NULL) proxyDestroy.invokeExact(compositor)
        proxyDestroy.invokeExact(registry)
        flush.invokeExact(display) as Int
        queueDestroy.invokeExact(queue)
        arena.close()
    }
}
