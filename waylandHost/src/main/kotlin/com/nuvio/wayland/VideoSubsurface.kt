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
 * The video's own wl_surface: a subsurface of the window, stacked below it.
 *
 * Only this surface is ever presented in an HDR colour space. The window keeps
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
 */
class VideoSubsurface(display: Long, parentSurface: Long) : AutoCloseable {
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

    private fun defineInterface(seg: MemorySegment, name: String, methods: MemorySegment, count: Int) {
        seg.set(ADDRESS, 0, arena.allocateFrom(name))
        seg.set(JAVA_INT, 8, 1)
        seg.set(JAVA_INT, 12, count)
        seg.set(ADDRESS, 16, methods)
        seg.set(JAVA_INT, 24, 0)
        seg.set(ADDRESS, 32, MemorySegment.NULL)
    }

    private val viewportIface = arena.allocate(interfaceLayout)
    private val viewporterIface = arena.allocate(interfaceLayout)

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
    }

    private val display = MemorySegment.ofAddress(display)
    private val parent = MemorySegment.ofAddress(parentSurface)
    private val queue: MemorySegment = createQueue.invokeExact(this.display) as MemorySegment

    private var compositor = MemorySegment.NULL
    private var subcompositor = MemorySegment.NULL
    private var viewporter = MemorySegment.NULL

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

    private fun create(proxy: MemorySegment, opcode: Int, iface: MemorySegment, version: Int, vararg a: Any?): MemorySegment =
        marshal.invokeExact(proxy, opcode, iface, version, 0, args(*a)) as MemorySegment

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
        }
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

        // wl_compositor.create_surface, opcode 0, "n".
        surface = create(compositor, 0, surfaceIface, getVersion.invokeExact(compositor) as Int, null)
        // wl_subcompositor.get_subsurface, opcode 1, "noo".
        subsurface = create(subcompositor, 1, subsurfaceIface, 1, null, surface, parent)
        // wp_viewporter.get_viewport, opcode 1, "no".
        viewport = create(viewporter, 1, viewportIface, 1, null, surface)

        // Below the window: the UI draws over the video and leaves it showing
        // through its own transparent hole.
        request(subsurface, 3, parent) // place_below
        request(subsurface, 5) // set_desync: video frames do not wait for UI commits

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

    /** Drop events nobody listens to (enter/leave), so the private queue cannot grow. */
    fun drain() {
        dispatchPending.invokeExact(display, queue) as Int
    }

    fun flush() {
        flush.invokeExact(display) as Int
    }

    override fun close() {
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
