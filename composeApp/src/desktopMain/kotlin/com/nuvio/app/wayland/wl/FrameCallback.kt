package com.nuvio.app.wayland.wl

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType

/**
 * Paces presentation of one surface the Wayland way: a frame is requested
 * before each present, and the next present waits until the compositor says
 * it is time for a new one. While the surface is hidden none arrive, so
 * nothing is drawn and nothing blocks inside a queue lock.
 *
 * Used from one thread, the surface's presenter.
 */
internal class FrameCallback(private val display: MemorySegment, surface: MemorySegment) : AutoCloseable {
    private val arena = Arena.ofShared()
    private val queue = WaylandClient.createQueue(display)
    private val surface = WaylandClient.wrapper(surface, queue)
    private val callbackIface = WaylandClient.iface("wl_callback")
    private var pending: MemorySegment? = null
    private var pendingSince = 0L

    private val listener = WaylandClient.listener(
        arena,
        WaylandClient.upcall(
            arena,
            MethodHandles.lookup().findVirtual(
                FrameCallback::class.java,
                "done",
                MethodType.methodType(Void.TYPE, MemorySegment::class.java, MemorySegment::class.java, Int::class.java),
            ).bindTo(this),
            FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT),
        ),
    )

    @Suppress("unused") // wl_callback.done
    private fun done(data: MemorySegment, callback: MemorySegment, time: Int) {
        WaylandClient.destroy(callback)
        if (pending?.address() == callback.address()) pending = null
    }

    /** Asks for a frame callback; takes effect with the surface's next commit (the present). */
    fun request() {
        if (pending != null) return
        val callback = WaylandClient.request(surface, WL_SURFACE_FRAME, callbackIface, null)
        WaylandClient.addListener(callback, listener)
        pending = callback
        pendingSince = System.nanoTime()
    }

    /**
     * Waits until the requested frame is due, up to [timeoutMs]. Returns true
     * once it is (or none was requested); false on timeout, which is normal
     * while the surface is hidden.
     */
    fun await(timeoutMs: Int): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (pending != null) {
            val left = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
            if (left <= 0) return false
            if (!WaylandClient.dispatch(display, queue, left)) return false
        }
        return true
    }

    /** Drops an outstanding request, so the next present is not held back by it. */
    fun forget() {
        pending?.let(WaylandClient::destroy)
        pending = null
    }

    override fun close() {
        forget()
        WaylandClient.destroyWrapper(surface)
        WaylandClient.destroyQueue(queue)
        arena.close()
    }

    private companion object {
        const val WL_SURFACE_FRAME = 3
    }
}
