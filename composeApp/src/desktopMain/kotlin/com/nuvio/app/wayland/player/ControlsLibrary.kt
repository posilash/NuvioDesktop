package com.nuvio.app.wayland.player

import co.touchlab.kermit.Logger
import com.nuvio.app.core.storage.DesktopCache
import com.nuvio.app.features.player.desktop.NativePlayerBridge
import com.nuvio.app.wayland.WaylandHost
import com.nuvio.app.wayland.gpu.Dmabuf
import com.nuvio.app.wayland.gpu.Libc
import java.io.File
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
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** What a controls page reports; called on the WebKit thread. */
internal interface ControlsPageEvents {
    fun onFrame(buffer: Long, fd: Int, fourcc: Int, modifier: Long, offset: Int, stride: Int, width: Int, height: Int, fence: Int)
    fun onBuffersChanged(buffers: Set<Long>)
    fun onMessage(type: String, value: Double)
    fun onCursor(name: String)
    fun onLoaded(ok: Boolean)
}

/**
 * libnuvio_wayland_controls.so (native/linux-wayland/wpe_controls.c): the
 * controls page in WPE WebKit. Loaded and started on the first player; when
 * it is missing, players have video and no controls.
 */
internal object ControlsLibrary {
    private const val NAME = "libnuvio_wayland_controls.so"
    private val log = Logger.withTag("WaylandControls")
    private val linker = Linker.nativeLinker()

    internal class Bound(private val lookup: SymbolLookup) {
        fun fn(name: String, d: FunctionDescriptor): MethodHandle = linker.downcallHandle(lookup.find(name).orElseThrow(), d)
        val init = fn("nuvio_wpe_init", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_INT))
        val create = fn("nuvio_controls_new", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS))
        val resize = fn("nuvio_controls_resize", FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT, JAVA_INT, JAVA_DOUBLE))
        val evaluate = fn("nuvio_controls_evaluate", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS))
        val pointer = fn("nuvio_controls_pointer", FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_INT, JAVA_INT, JAVA_INT))
        val scroll = fn("nuvio_controls_scroll", FunctionDescriptor.ofVoid(ADDRESS, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_INT, JAVA_INT))
        val key = fn("nuvio_controls_key", FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT))
        val focus = fn("nuvio_controls_focus", FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT))
        val rendered = fn("nuvio_controls_buffer_rendered", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS))
        val released = fn("nuvio_controls_buffer_released", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS))
        val free = fn("nuvio_controls_free", FunctionDescriptor.ofVoid(ADDRESS))
        val shutdown = fn("nuvio_wpe_shutdown", FunctionDescriptor.ofVoid())
    }

    private val pages = ConcurrentHashMap<Long, ControlsPageEvents>()
    private val ids = AtomicLong(1)
    private val arena = Arena.global()

    private val bound: Bound? by lazy { runCatching { start() }.onFailure { log.e(it) { "player controls unavailable" } }.getOrNull() }

    val available: Boolean get() = bound != null

    @Volatile private var started = false

    /** At exit, after the last page closed: WebKit's objects go on its own thread. */
    fun shutdown() {
        synchronized(this) { warm?.page?.close(); warm = null }
        if (!started) return
        bound?.shutdown?.invoke()
    }

    private fun locate(): File? {
        NativePlayerBridge.nativeLibraryDirectory?.resolve(NAME)?.takeIf(File::isFile)?.let { return it }
        val resource = ControlsLibrary::class.java.getResource("/native/linux/$NAME") ?: return null
        return DesktopCache.installVersionedResources("wayland-controls", mapOf(NAME to resource)).toFile().resolve(NAME)
    }

    private fun start(): Bound {
        val gpu = WaylandHost.gpu
        check(Dmabuf.isSupported(gpu)) { "the GPU cannot import dma-bufs" }
        val file = locate() ?: error("$NAME is not installed (built without WPE WebKit)")
        val library = Bound(SymbolLookup.libraryLookup(file.toPath(), arena))
        val (primary, render) = Dmabuf.nodes(gpu) ?: error("cannot find the GPU's DRM nodes")
        val modifiers = Dmabuf.importableModifiers(gpu, org.lwjgl.vulkan.VK10.VK_FORMAT_B8G8R8A8_UNORM)
        check(modifiers.isNotEmpty()) { "no importable layout for the page's frames" }
        val fourccs = arena.allocate(JAVA_INT, modifiers.size.toLong())
        val mods = arena.allocate(JAVA_LONG, modifiers.size.toLong())
        modifiers.forEachIndexed { i, m ->
            fourccs.setAtIndex(JAVA_INT, i.toLong(), Dmabuf.FOURCC_ARGB8888)
            mods.setAtIndex(JAVA_LONG, i.toLong(), m)
        }
        val result = library.init.invokeExact(arena.allocateFrom(primary), arena.allocateFrom(render), fourccs, mods, modifiers.size) as Int
        check(result == 0) { "WPE WebKit could not start" }
        started = true
        log.i { "player controls on $render, ${modifiers.size} importable layouts" }
        return library
    }

    // Upcalls: ctx is the page's id.
    private val bufferFn by lazy {
        upcall("onFrame", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT),
            MethodType.methodType(Void.TYPE, MemorySegment::class.java, MemorySegment::class.java, Int::class.java, Int::class.java, Long::class.java, Int::class.java, Int::class.java, Int::class.java, Int::class.java, Int::class.java))
    }
    private val buffersFn by lazy {
        upcall("onBuffers", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT),
            MethodType.methodType(Void.TYPE, MemorySegment::class.java, MemorySegment::class.java, Int::class.java))
    }
    private val messageFn by lazy {
        upcall("onMessage", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_DOUBLE),
            MethodType.methodType(Void.TYPE, MemorySegment::class.java, MemorySegment::class.java, Double::class.java))
    }
    private val cursorFn by lazy {
        upcall("onCursor", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS),
            MethodType.methodType(Void.TYPE, MemorySegment::class.java, MemorySegment::class.java))
    }
    private val loadedFn by lazy {
        upcall("onLoaded", FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT), MethodType.methodType(Void.TYPE, MemorySegment::class.java, Int::class.java))
    }

    private fun upcall(name: String, descriptor: FunctionDescriptor, type: MethodType): MemorySegment =
        linker.upcallStub(MethodHandles.lookup().findStatic(ControlsLibrary::class.java, name, type), descriptor, arena)

    private fun page(ctx: MemorySegment): ControlsPageEvents? = pages[ctx.address()]

    private fun text(p: MemorySegment): String = if (p == MemorySegment.NULL) "" else p.reinterpret(Long.MAX_VALUE).getString(0)

    @JvmStatic private fun onFrame(ctx: MemorySegment, buffer: MemorySegment, fd: Int, fourcc: Int, modifier: Long, offset: Int, stride: Int, width: Int, height: Int, fence: Int) {
        val page = page(ctx)
        if (page == null) {
            if (fence >= 0) Libc.close(fence)
            return
        }
        page.onFrame(buffer.address(), fd, fourcc, modifier, offset, stride, width, height, fence)
    }

    @JvmStatic private fun onBuffers(ctx: MemorySegment, buffers: MemorySegment, count: Int) {
        val list = buffers.reinterpret(ADDRESS.byteSize() * count)
        page(ctx)?.onBuffersChanged((0 until count).map { list.getAtIndex(ADDRESS, it.toLong()).address() }.toSet())
    }

    @JvmStatic private fun onMessage(ctx: MemorySegment, type: MemorySegment, value: Double) {
        page(ctx)?.onMessage(text(type), value)
    }

    @JvmStatic private fun onCursor(ctx: MemorySegment, name: MemorySegment) {
        page(ctx)?.onCursor(text(name))
    }

    @JvmStatic private fun onLoaded(ctx: MemorySegment, ok: Int) {
        page(ctx)?.onLoaded(ok != 0)
    }

    // Run in every controls page: the tooltips a browser would draw.
    private val pageScript: String? by lazy {
        ControlsLibrary::class.java.getResource("/wayland/controls-tooltips.js")?.readText()
    }

    /** A page handle, or null when the controls are unavailable. */
    /** A page for a player: adopted from the warm-up when there is one, so already loaded. */
    class Opened(val page: Page, val loaded: Boolean?, val ready: Boolean)

    fun open(url: String, events: ControlsPageEvents): Opened? {
        adopt(url, events)?.let { return it }
        return create(url, events)?.let { Opened(it, loaded = null, ready = false) }
    }

    private fun create(url: String, events: ControlsPageEvents): Page? {
        val library = bound ?: return null
        val id = ids.getAndIncrement()
        pages[id] = events
        val handle = Arena.ofConfined().use { a ->
            val script = pageScript?.let(a::allocateFrom) ?: MemorySegment.NULL
            library.create.invokeExact(a.allocateFrom(url), script, bufferFn, buffersFn, messageFn, cursorFn, loadedFn, MemorySegment.ofAddress(id)) as MemorySegment
        }
        if (handle == MemorySegment.NULL) {
            pages.remove(id)
            return null
        }
        return Page(library, handle, id)
    }

    // -- The warm-up, as upstream's Linux bridge does it ------------------------
    // A hidden page loads the controls page at start; the next player adopts
    // it, already parsed and rendering, and a new one is warmed for the open
    // after. Until adopted, its frames go straight back to WebKit.

    @Volatile private var warmUrl: String? = null
    @Volatile private var hostReady = false
    private var warm: Warm? = null // guarded by this

    private class Warm(val url: String, val id: Long, val page: Page, val events: WarmEvents)

    private class WarmEvents : ControlsPageEvents {
        @Volatile var loaded: Boolean? = null
        @Volatile var ready = false
        private var page: Page? = null
        private val early = mutableListOf<Long>()

        @Synchronized fun attach(page: Page) {
            this.page = page
            early.forEach { page.rendered(it); page.released(it) }
            early.clear()
        }

        @Synchronized override fun onFrame(buffer: Long, fd: Int, fourcc: Int, modifier: Long, offset: Int, stride: Int, width: Int, height: Int, fence: Int) {
            if (fence >= 0) Libc.close(fence)
            val page = page ?: return run { early += buffer }
            page.rendered(buffer)
            page.released(buffer)
        }

        override fun onBuffersChanged(buffers: Set<Long>) = Unit
        override fun onMessage(type: String, value: Double) { if (type == "controlsReady") ready = true }
        override fun onCursor(name: String) = Unit
        override fun onLoaded(ok: Boolean) { loaded = ok }
    }

    /** The bridge's warm-up, asked for at app start, possibly before the window exists. */
    fun requestWarmUp(url: String) {
        warmUrl = url
        if (hostReady) warmUp()
    }

    /** The host can now make pages (its GPU is known). */
    fun hostAttached() {
        hostReady = true
        warmUp()
    }

    private fun warmUp() {
        val url = warmUrl ?: return
        Thread({
            synchronized(this) {
                if (warm != null) return@Thread
                val events = WarmEvents()
                val page = create(url, events) ?: return@Thread
                events.attach(page)
                warm = Warm(url, page.id, page, events)
            }
        }, "nuvio-wayland-controls-warmup").apply { isDaemon = true; start() }
    }

    private fun adopt(url: String, events: ControlsPageEvents): Opened? {
        val adopted = synchronized(this) {
            val w = warm?.takeIf { it.url == url } ?: return null
            warm = null
            pages[w.id] = events
            w
        }
        warmUp()
        return Opened(adopted.page, adopted.events.loaded, adopted.events.ready)
    }

    class Page internal constructor(private val l: Bound, private val handle: MemorySegment, internal val id: Long) : AutoCloseable {
        // Called from several threads (the window's input, the player, the
        // output); none may reach the native page once it is freed.
        private val lifecycle = java.util.concurrent.locks.ReentrantReadWriteLock()
        private var freed = false

        private inline fun live(block: () -> Unit) {
            val lock = lifecycle.readLock()
            lock.lock()
            try {
                if (!freed) block()
            } finally {
                lock.unlock()
            }
        }

        fun resize(width: Int, height: Int, scale: Double) = live { l.resize.invoke(handle, width, height, scale) }
        fun evaluate(script: String) = live { Arena.ofConfined().use { a -> l.evaluate.invoke(handle, a.allocateFrom(script)) } }
        fun pointer(kind: Int, x: Double, y: Double, dx: Double, dy: Double, button: Int, modifiers: Int, time: Int) = live {
            l.pointer.invoke(handle, kind, x, y, dx, dy, button, modifiers, time)
        }
        fun scroll(x: Double, y: Double, dx: Double, dy: Double, modifiers: Int, time: Int) = live {
            l.scroll.invoke(handle, x, y, dx, dy, modifiers, time)
        }
        fun key(down: Boolean, keycode: Int, keyval: Int, modifiers: Int, time: Int) = live {
            l.key.invoke(handle, if (down) 1 else 0, keycode, keyval, modifiers, time)
        }
        fun focus(focused: Boolean) = live { l.focus.invoke(handle, if (focused) 1 else 0) }
        fun rendered(buffer: Long) = live { l.rendered.invoke(handle, MemorySegment.ofAddress(buffer)) }
        fun released(buffer: Long) = live { l.released.invoke(handle, MemorySegment.ofAddress(buffer)) }

        override fun close() {
            // Calls already queued on WebKit's thread run before the free, which is queued after them.
            val lock = lifecycle.writeLock()
            lock.lock()
            try {
                if (freed) return
                freed = true
            } finally {
                lock.unlock()
            }
            l.free.invoke(handle)
            pages.remove(id)
        }
    }

    const val POINTER_MOVE = 0
    const val POINTER_DOWN = 1
    const val POINTER_UP = 2
    const val POINTER_ENTER = 3
    const val POINTER_LEAVE = 4
}
