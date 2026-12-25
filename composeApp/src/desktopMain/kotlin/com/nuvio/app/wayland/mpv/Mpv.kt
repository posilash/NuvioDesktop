package com.nuvio.app.wayland.mpv

import com.nuvio.app.wayland.gpu.GpuDevice
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_DOUBLE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType

/** One mpv instance. Its client API is thread-safe; the render calls are not (render.h). */
internal class Mpv(private val lib: LibMpv) : AutoCloseable {
    private val arena = Arena.ofShared()
    val handle: MemorySegment = run {
        // mpv refuses any numeric locale but C (decimal commas would corrupt
        // its option parsing), as every desktop bridge arranges first. The
        // JVM formats numbers through java.util.Locale, so this is not felt.
        Arena.ofConfined().use { a -> setlocale.invokeExact(LC_NUMERIC, a.allocateFrom("C")) as MemorySegment }
        lib.create.invokeExact() as MemorySegment
    }

    init {
        check(handle != MemorySegment.NULL) { "mpv_create failed" }
    }

    // The client API is called from several threads (the controller's, the
    // event loop, the video); none may still be in a call, or start one,
    // once the handle is destroyed.
    private val lifecycle = java.util.concurrent.locks.ReentrantReadWriteLock()
    private var closed = false

    private inline fun <T> live(otherwise: T, block: () -> T): T {
        val lock = lifecycle.readLock()
        lock.lock()
        try {
            return if (closed) otherwise else block()
        } finally {
            lock.unlock()
        }
    }

    private fun check(result: Int, what: String): Int {
        if (result < 0) throw IllegalStateException("$what: ${lib.describe(result)}")
        return result
    }

    fun setOption(name: String, value: String) = Arena.ofConfined().use { a ->
        check(lib.setOptionString.invokeExact(handle, a.allocateFrom(name), a.allocateFrom(value)) as Int, "option $name")
    }

    fun initialize() = check(lib.initialize.invokeExact(handle) as Int, "mpv_initialize")

    /** Applies a config file's options and profiles now, as if each were set with [setOption]; mpv's result. */
    fun loadConfigFile(path: String): Int = Arena.ofConfined().use { a ->
        lib.loadConfigFile.invokeExact(handle, a.allocateFrom(path)) as Int
    }

    fun requestLogMessages(level: String) = live(-1) {
        Arena.ofConfined().use { a ->
            lib.requestLogMessages.invokeExact(handle, a.allocateFrom(level)) as Int
        }
    }

    /** Sets a property from its string form; returns mpv's result (negative on error). */
    fun set(name: String, value: String): Int = live(-1) {
        Arena.ofConfined().use { a ->
            lib.setPropertyString.invokeExact(handle, a.allocateFrom(name), a.allocateFrom(value)) as Int
        }
    }

    fun setFlag(name: String, value: Boolean): Int = live(-1) {
        Arena.ofConfined().use { a ->
            val v = a.allocate(JAVA_INT).also { it.set(JAVA_INT, 0, if (value) 1 else 0) }
            lib.setProperty.invokeExact(handle, a.allocateFrom(name), FORMAT_FLAG, v) as Int
        }
    }

    fun setDouble(name: String, value: Double): Int = live(-1) {
        Arena.ofConfined().use { a ->
            val v = a.allocate(JAVA_DOUBLE).also { it.set(JAVA_DOUBLE, 0, value) }
            lib.setProperty.invokeExact(handle, a.allocateFrom(name), FORMAT_DOUBLE, v) as Int
        }
    }

    fun setLong(name: String, value: Long): Int = live(-1) {
        Arena.ofConfined().use { a ->
            val v = a.allocate(JAVA_LONG).also { it.set(JAVA_LONG, 0, value) }
            lib.setProperty.invokeExact(handle, a.allocateFrom(name), FORMAT_INT64, v) as Int
        }
    }

    fun string(name: String): String? = live(null) {
        Arena.ofConfined().use { a ->
            val result = lib.getPropertyString.invokeExact(handle, a.allocateFrom(name)) as MemorySegment
            if (result == MemorySegment.NULL) return null
            try {
                result.reinterpret(Long.MAX_VALUE).getString(0)
            } finally {
                lib.free.invoke(result)
            }
        }
    }

    fun double(name: String): Double? = live(null) {
        Arena.ofConfined().use { a ->
            val v = a.allocate(JAVA_DOUBLE)
            if ((lib.getProperty.invokeExact(handle, a.allocateFrom(name), FORMAT_DOUBLE, v) as Int) < 0) null
            else v.get(JAVA_DOUBLE, 0)
        }
    }

    fun long(name: String): Long? = live(null) {
        Arena.ofConfined().use { a ->
            val v = a.allocate(JAVA_LONG)
            if ((lib.getProperty.invokeExact(handle, a.allocateFrom(name), FORMAT_INT64, v) as Int) < 0) null
            else v.get(JAVA_LONG, 0)
        }
    }

    fun flag(name: String): Boolean? = live(null) {
        Arena.ofConfined().use { a ->
            val v = a.allocate(JAVA_INT)
            if ((lib.getProperty.invokeExact(handle, a.allocateFrom(name), FORMAT_FLAG, v) as Int) < 0) null
            else v.get(JAVA_INT, 0) != 0
        }
    }

    fun command(vararg args: String): Int = live(-1) {
        Arena.ofConfined().use { a ->
            val argv = a.allocate(ADDRESS, args.size + 1L)
            args.forEachIndexed { i, s -> argv.setAtIndex(ADDRESS, i.toLong(), a.allocateFrom(s)) }
            argv.setAtIndex(ADDRESS, args.size.toLong(), MemorySegment.NULL)
            lib.command.invokeExact(handle, argv) as Int
        }
    }

    fun observe(id: Long, name: String, format: Int) = live(-1) {
        Arena.ofConfined().use { a ->
            lib.observeProperty.invokeExact(handle, id, a.allocateFrom(name), format) as Int
        }
    }

    /** An mpv event, copied out of mpv's storage before the next wait. */
    sealed interface Event {
        data object None : Event
        data object Shutdown : Event
        data object StartFile : Event
        data object FileLoaded : Event
        data object PlaybackRestart : Event
        data class EndFile(val reason: Int, val error: Int) : Event
        data class Log(val prefix: String, val level: Int, val text: String) : Event
        data class PropertyChange(val id: Long, val name: String) : Event
        data object Other : Event
    }

    fun waitEvent(timeoutSeconds: Double): Event = live(Event.Shutdown) { readEvent(timeoutSeconds) }

    private fun readEvent(timeoutSeconds: Double): Event {
        val event = (lib.waitEvent.invokeExact(handle, timeoutSeconds) as MemorySegment).reinterpret(24)
        val data = event.get(ADDRESS, 16)
        return when (event.get(JAVA_INT, 0)) {
            0 -> Event.None
            1 -> Event.Shutdown
            6 -> Event.StartFile
            8 -> Event.FileLoaded
            21 -> Event.PlaybackRestart
            7 -> data.reinterpret(8).let { Event.EndFile(it.get(JAVA_INT, 0), it.get(JAVA_INT, 4)) }
            2 -> data.reinterpret(32).let {
                Event.Log(cString(it.get(ADDRESS, 0)), it.get(JAVA_INT, 24), cString(it.get(ADDRESS, 16)))
            }
            22 -> Event.PropertyChange(event.get(JAVA_LONG, 8), cString(data.reinterpret(8).get(ADDRESS, 0)))
            else -> Event.Other
        }
    }

    fun wakeup() = live(Unit) { lib.wakeup.invoke(handle) }

    private fun cString(p: MemorySegment): String =
        if (p == MemorySegment.NULL) "" else p.reinterpret(Long.MAX_VALUE).getString(0)

    override fun close() {
        val lock = lifecycle.writeLock()
        lock.lock()
        try {
            if (closed) return
            closed = true
            lib.terminateDestroy.invoke(handle)
        } finally {
            lock.unlock()
        }
        arena.close()
    }

    /**
     * The Vulkan render context, on the host's device (MPV_RENDER_PARAM_VULKAN_IMPORT_PARAMS).
     * mpv takes the host's queue locks for every queue operation of its own.
     */
    inner class RenderContext(
        private val gpu: GpuDevice,
        wlDisplay: Long,
        private val onUpdate: () -> Unit,
    ) : AutoCloseable {
        private val contextArena = Arena.ofShared()
        val context: MemorySegment

        @Suppress("unused") // native upcalls
        private fun lock(ctx: MemorySegment, family: Int, index: Int) = gpu.lockQueue(family, index)
        @Suppress("unused")
        private fun unlock(ctx: MemorySegment, family: Int, index: Int) = gpu.unlockQueue(family, index)
        @Suppress("unused")
        private fun updated(ctx: MemorySegment) = onUpdate()

        init {
            val a = contextArena
            val lookup = MethodHandles.lookup()
            val lockType = MethodType.methodType(Void.TYPE, MemorySegment::class.java, Int::class.java, Int::class.java)
            val lockDescriptor = FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT, JAVA_INT)
            val linker = Linker.nativeLinker()
            val lockFn = linker.upcallStub(lookup.findVirtual(RenderContext::class.java, "lock", lockType).bindTo(this), lockDescriptor, a)
            val unlockFn = linker.upcallStub(lookup.findVirtual(RenderContext::class.java, "unlock", lockType).bindTo(this), lockDescriptor, a)

            fun strings(list: List<String>): MemorySegment {
                val array = a.allocate(ADDRESS, maxOf(1, list.size).toLong())
                list.forEachIndexed { i, s -> array.setAtIndex(ADDRESS, i.toLong(), a.allocateFrom(s)) }
                return array
            }

            val import = a.allocate(IMPORT_SIZE)
            import.set(ADDRESS, 0, MemorySegment.ofAddress(gpu.instance.address()))
            import.set(ADDRESS, 8, MemorySegment.ofAddress(org.lwjgl.vulkan.VK.getFunctionProvider().getFunctionAddress("vkGetInstanceProcAddr")))
            import.set(ADDRESS, 16, strings(gpu.instanceExtensions))
            import.set(JAVA_INT, 24, gpu.instanceExtensions.size)
            import.set(ADDRESS, 32, MemorySegment.ofAddress(gpu.physicalDevice.address()))
            import.set(ADDRESS, 40, MemorySegment.ofAddress(gpu.device.address()))
            import.set(ADDRESS, 48, strings(gpu.deviceExtensions))
            import.set(JAVA_INT, 56, gpu.deviceExtensions.size)
            import.set(ADDRESS, 64, MemorySegment.ofAddress(gpu.enabledFeatures))
            // mpv renders on the graphics family's first queue; the host keeps the second.
            putQueue(import, 72, gpu.graphics.index, 1)
            gpu.compute?.let { putQueue(import, 84, it.index, it.count) }
            gpu.transfer?.let { putQueue(import, 96, it.index, it.count) }
            // The decode family, for the "vulkan" hwdec.
            gpu.decode?.let {
                val extra = a.allocate(QUEUE_SIZE)
                putQueue(extra, 0, it.index, it.count)
                import.set(ADDRESS, 112, extra)
                import.set(JAVA_INT, 120, 1)
            }
            import.set(ADDRESS, 128, lockFn)
            import.set(ADDRESS, 136, unlockFn)

            val params = a.allocate(16L * 4)
            fun param(i: Int, type: Int, data: MemorySegment) {
                params.set(JAVA_INT, i * 16L, type)
                params.set(ADDRESS, i * 16L + 8, data)
            }
            param(0, PARAM_API_TYPE, a.allocateFrom("vulkan"))
            param(1, PARAM_VULKAN_IMPORT_PARAMS, import)
            param(2, PARAM_WL_DISPLAY, MemorySegment.ofAddress(wlDisplay))
            param(3, PARAM_INVALID, MemorySegment.NULL)
            val out = a.allocate(ADDRESS)
            check(lib.renderContextCreate.invokeExact(out, handle, params) as Int, "mpv_render_context_create")
            context = out.get(ADDRESS, 0)

            val updateFn = linker.upcallStub(
                lookup.findVirtual(RenderContext::class.java, "updated", MethodType.methodType(Void.TYPE, MemorySegment::class.java)).bindTo(this),
                FunctionDescriptor.ofVoid(ADDRESS),
                a,
            )
            lib.renderContextSetUpdateCallback.invoke(context, updateFn, MemorySegment.NULL)
        }

        private fun putQueue(s: MemorySegment, offset: Long, family: Int, count: Int) {
            s.set(JAVA_INT, offset, family)
            s.set(JAVA_INT, offset + 4, count)
            s.set(JAVA_INT, offset + 8, 0)
        }

        /** MPV_RENDER_UPDATE_* flags; a frame is due when bit 0 is set. */
        fun update(): Long = lib.renderContextUpdate.invokeExact(context) as Long

        /** Renders the current frame into [fbo] (an mpv_vulkan_fbo). */
        fun render(fbo: MemorySegment): Int = Arena.ofConfined().use { a ->
            val params = a.allocate(16L * 3)
            params.set(JAVA_INT, 0, PARAM_VULKAN_FBO)
            params.set(ADDRESS, 8, fbo)
            params.set(JAVA_INT, 16, PARAM_BLOCK_FOR_TARGET_TIME)
            params.set(ADDRESS, 24, a.allocate(JAVA_INT).also { it.set(JAVA_INT, 0, 0) })
            params.set(JAVA_INT, 32, PARAM_INVALID)
            lib.renderContextRender.invokeExact(context, params) as Int
        }

        fun reportSwap() { lib.renderContextReportSwap.invoke(context) }

        override fun close() {
            lib.renderContextSetUpdateCallback.invoke(context, MemorySegment.NULL, MemorySegment.NULL)
            lib.renderContextFree.invoke(context)
            contextArena.close()
        }
    }

    companion object {
        private const val LC_NUMERIC = 1 // glibc and musl
        private val setlocale = Linker.nativeLinker().let { linker ->
            linker.downcallHandle(linker.defaultLookup().find("setlocale").orElseThrow(), FunctionDescriptor.of(ADDRESS, JAVA_INT, ADDRESS))
        }

        const val FORMAT_STRING = 1
        const val FORMAT_FLAG = 3
        const val FORMAT_INT64 = 4
        const val FORMAT_DOUBLE = 5

        const val END_FILE_EOF = 0
        const val END_FILE_ERROR = 4

        const val LOG_ERROR = 20

        private const val IMPORT_SIZE = 152L
        private const val QUEUE_SIZE = 12L
        const val FBO_SIZE = 64L
        private const val PARAM_INVALID = 0
        private const val PARAM_API_TYPE = 1
        private const val PARAM_WL_DISPLAY = 9
        private const val PARAM_BLOCK_FOR_TARGET_TIME = 12
        private const val PARAM_VULKAN_FBO = 25
        private const val PARAM_VULKAN_IMPORT_PARAMS = 27
    }
}
