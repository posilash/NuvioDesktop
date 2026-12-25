package com.nuvio.app.wayland.wl

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_SHORT
import java.lang.invoke.MethodHandle

/**
 * The parts of libwayland-client the host needs beyond GLFW: its own event
 * queues (so its objects never dispatch on GLFW's), requests by opcode, and
 * listeners. GLFW's wl_display is shared; libwayland is thread-safe across
 * queues when each reader uses prepare_read/read_events.
 */
internal object WaylandClient {
    private val linker = Linker.nativeLinker()
    private val lib = SymbolLookup.libraryLookup("libwayland-client.so.0", Arena.global())
    private val libc = linker.defaultLookup()

    private fun fn(name: String, descriptor: FunctionDescriptor, vararg options: Linker.Option): MethodHandle =
        linker.downcallHandle(lib.find(name).orElseThrow(), descriptor, *options)

    /** A wl_interface, which libwayland exports as data. */
    fun iface(name: String): MemorySegment = lib.find("${name}_interface").orElseThrow()

    private val createQueue = fn("wl_display_create_queue", FunctionDescriptor.of(ADDRESS, ADDRESS))
    private val destroyQueue = fn("wl_event_queue_destroy", FunctionDescriptor.ofVoid(ADDRESS))
    private val createWrapper = fn("wl_proxy_create_wrapper", FunctionDescriptor.of(ADDRESS, ADDRESS))
    private val destroyWrapper = fn("wl_proxy_wrapper_destroy", FunctionDescriptor.ofVoid(ADDRESS))
    private val setQueue = fn("wl_proxy_set_queue", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS))
    private val proxyVersion = fn("wl_proxy_get_version", FunctionDescriptor.of(JAVA_INT, ADDRESS))
    private val proxyDestroy = fn("wl_proxy_destroy", FunctionDescriptor.ofVoid(ADDRESS))
    private val addListener = fn("wl_proxy_add_listener", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS))
    private val dispatchPending = fn("wl_display_dispatch_queue_pending", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
    private val prepareRead = fn("wl_display_prepare_read_queue", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
    private val readEvents = fn("wl_display_read_events", FunctionDescriptor.of(JAVA_INT, ADDRESS))
    private val cancelRead = fn("wl_display_cancel_read", FunctionDescriptor.ofVoid(ADDRESS))
    private val flush = fn("wl_display_flush", FunctionDescriptor.of(JAVA_INT, ADDRESS))
    private val displayFd = fn("wl_display_get_fd", FunctionDescriptor.of(JAVA_INT, ADDRESS))
    private val roundtripQueue = fn("wl_display_roundtrip_queue", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
    private val poll = linker.downcallHandle(
        libc.find("poll").orElseThrow(),
        FunctionDescriptor.of(JAVA_INT, ADDRESS, ValueLayout.JAVA_LONG, JAVA_INT),
    )

    // wl_proxy_marshal_flags(proxy, opcode, interface, version, flags, ...): the
    // variadic arguments are the request's, in order; new_id is passed as NULL.
    private val marshalCache = HashMap<List<MemoryLayout>, MethodHandle>()

    private fun marshalHandle(args: List<MemoryLayout>): MethodHandle = synchronized(marshalCache) {
        marshalCache.getOrPut(args) {
            fn(
                "wl_proxy_marshal_flags",
                FunctionDescriptor.of(ADDRESS, *(listOf(ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT) + args).toTypedArray()),
                Linker.Option.firstVariadicArg(5),
            )
        }
    }

    /**
     * Sends request [opcode] on [proxy]. [newInterface] is the interface of the
     * object it creates, if any (returned); [args] are the request's arguments,
     * Int or MemorySegment, with null standing for the new_id slot.
     */
    fun request(proxy: MemorySegment, opcode: Int, newInterface: MemorySegment?, vararg args: Any?): MemorySegment =
        requestVersioned(proxy, opcode, newInterface, version(proxy), *args)

    /** As [request], creating the new object at [version] (wl_registry.bind). */
    fun requestVersioned(proxy: MemorySegment, opcode: Int, newInterface: MemorySegment?, version: Int, vararg args: Any?): MemorySegment {
        val layouts = args.map { if (it is Int) JAVA_INT else ADDRESS }
        val values = args.map { it ?: MemorySegment.NULL }
        val handle = marshalHandle(layouts)
        val all = listOf<Any>(proxy, opcode, newInterface ?: MemorySegment.NULL, version, 0) + values
        return handle.invokeWithArguments(all) as MemorySegment
    }

    fun version(proxy: MemorySegment): Int = proxyVersion.invokeExact(proxy) as Int
    fun destroy(proxy: MemorySegment) { proxyDestroy.invoke(proxy) }

    fun createQueue(display: MemorySegment): MemorySegment = createQueue.invokeExact(display) as MemorySegment
    fun destroyQueue(queue: MemorySegment) { destroyQueue.invoke(queue) }

    /** A wrapper of [proxy] whose new objects are created on [queue]. */
    fun wrapper(proxy: MemorySegment, queue: MemorySegment): MemorySegment {
        val wrapper = createWrapper.invokeExact(proxy) as MemorySegment
        setQueue.invoke(wrapper, queue)
        return wrapper
    }

    fun destroyWrapper(wrapper: MemorySegment) { destroyWrapper.invoke(wrapper) }
    fun setQueue(proxy: MemorySegment, queue: MemorySegment) { setQueue.invoke(proxy, queue) }

    fun addListener(proxy: MemorySegment, implementation: MemorySegment): Int =
        addListener.invokeExact(proxy, implementation, MemorySegment.NULL) as Int

    fun flush(display: MemorySegment): Int = flush.invokeExact(display) as Int

    fun roundtrip(display: MemorySegment, queue: MemorySegment): Int =
        roundtripQueue.invokeExact(display, queue) as Int

    /**
     * Reads and dispatches [queue]'s events, waiting up to [timeoutMs] for
     * some to arrive. Returns false if the connection failed.
     */
    fun dispatch(display: MemorySegment, queue: MemorySegment, timeoutMs: Int): Boolean {
        // Events already queued: dispatch them and return, as wl_display_dispatch_queue does;
        // polling now would sleep through the timeout with what the caller waits for in hand.
        if ((prepareRead.invokeExact(display, queue) as Int) != 0) {
            return (dispatchPending.invokeExact(display, queue) as Int) >= 0
        }
        flush.invokeExact(display) as Int
        Arena.ofConfined().use { a ->
            val pfd = a.allocate(8)
            pfd.set(JAVA_INT, 0, displayFd.invokeExact(display) as Int)
            pfd.set(JAVA_SHORT, 4, POLLIN)
            val ready = poll.invokeExact(pfd, 1L, timeoutMs) as Int
            if (ready > 0) {
                if ((readEvents.invokeExact(display) as Int) < 0) return false
            } else {
                cancelRead.invoke(display)
            }
        }
        return (dispatchPending.invokeExact(display, queue) as Int) >= 0
    }

    private const val POLLIN: Short = 1

    /**
     * A listener table of [count] slots; slot i calls [handlers]`[i]`. Each
     * handler is (data, proxy, args...) as the protocol defines; unused slots
     * point at a no-op.
     */
    fun listener(arena: Arena, vararg handlers: MemorySegment): MemorySegment {
        val table = arena.allocate(ADDRESS, handlers.size.toLong())
        handlers.forEachIndexed { i, h -> table.setAtIndex(ADDRESS, i.toLong(), h) }
        return table
    }

    /** A native function pointer that calls [target], with the given native signature. */
    fun upcall(arena: Arena, target: MethodHandle, descriptor: FunctionDescriptor): MemorySegment =
        linker.upcallStub(target, descriptor, arena)
}
