package com.nuvio.wayland

import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CoroutineDispatcher
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.locks.LockSupport
import kotlin.coroutines.CoroutineContext

/**
 * The UI half of the host: a dedicated thread that owns the whole Compose
 * scene and its own Graphite recorder.
 *
 * The measured problem it exists to solve: `ComposeScene.render()` is not just
 * a rasterization -- it applies snapshot changes, recomposes, runs effects and
 * then draws, and at fullscreen that whole frame costs 2-70ms. Running it on
 * the thread that also composites and presents means every scene frame delays
 * a video present, which the eye reads as judder (the vsync-gap histogram
 * spreads from a clean 6v/7v pattern to 1v-11v). Freezing the scene fixed the
 * video and froze the app, so the coupling had to be broken rather than tuned.
 *
 * Here the scene lives entirely on this thread and publishes finished
 * buffers. The presenting thread only ever draws the newest one, at constant
 * cost. Buffers are triple: one being rendered into, one published, one
 * possibly still being read by the presenting thread.
 *
 * Thread ownership is absolute: construction, setContent, size/density changes,
 * input, render and close all happen on [thread]. Nothing else may touch the
 * scene.
 */
class UiPipeline(private val vk: VkPresenter) {

    private val lock = Object()

    /** The Compose scene. Only touch it from [thread] (see [post]/[invokeAndWait]). */
    lateinit var scene: ComposeScene

    /**
     * Owns the frame clock in 1.12: recomposition, effects and animations run
     * from performFrame(), and the scene only draws. Lives here because it must
     * share the thread and dispatcher the scene is confined to.
     */
    lateinit var frameRecomposer: androidx.compose.ui.platform.FrameRecomposer
        private set

    // Requested framebuffer size and density, written by the presenting thread.
    @Volatile private var targetWidth = 0
    @Volatile private var targetHeight = 0
    @Volatile private var targetDensity = 1f
    @Volatile private var sizeDirty = false

    @Volatile private var running = true
    /** Set by Compose's invalidate callback, by resizes, and by posted work. */
    @Volatile private var framePending = true
    private var thread: Thread? = null
    private val ready = CountDownLatch(1)
    @Volatile private var initError: Throwable? = null

    /** Work queued for the UI thread: the Compose dispatcher and input both use it. */
    private val tasks = ConcurrentLinkedQueue<Runnable>()

    /** Called (from this thread) after each publish; wired to wake the host loop. */
    @Volatile var onFrame: (() -> Unit)? = null

    // The scene costs 16-28ms a frame (measured), and what makes that
    // survivable is that it is paid HERE and published, never waited on by the
    // thread that presents. Drawing it inside the host's frame instead dropped
    // that loop from 165fps to 22-33.
    private var vkRecorder: org.jetbrains.skia.gpu.graphite.Recorder? = null
    private val vkBuffers = arrayOfNulls<VkPresenter.UiBuffer>(3)
    private var vkVersion = 0L
    private var vkFront: VkPresenter.UiBuffer? = null
    private var vkDisplayed: VkPresenter.UiBuffer? = null

    /** Newest published scene image, for the presenting thread. Null before the first. */
    fun acquireVkFrame(): VkPresenter.UiBuffer? {
        synchronized(lock) {
            val f = vkFront
            if (f != null) { vkFront = null; vkDisplayed = f }
            return vkDisplayed
        }
    }

    // The chrome used to be composited into this thread's buffer. It is drawn
    // by the presenting thread now: a Compose frame has no upper bound, and
    // the controls must not wait on one. See where ChromeLayer is created.

    // Telemetry, read by report(). This is where scene cost is now reported --
    // it no longer exists anywhere on the present path.
    @Volatile private var renders = 0L
    @Volatile private var renderNanos = 0L
    // "The scene is slow" is two problems: Compose recomposing and drawing,
    // versus this thread blocking in the driver behind everything else on the
    // GPU. One number cannot tell them apart.
    @Volatile private var composeNanos = 0L
    @Volatile private var flushNanos = 0L
    @Volatile private var maxRenderNanos = 0L
    @Volatile private var lastGeneration = 0
    @Volatile private var renderErrors = 0L
    @Volatile private var firstRenderError: String? = null

    /** Cap on scene frames per second; animations need a steady clock, not a spin. */
    private val frameIntervalNs: Long =
        1_000_000_000L / (System.getProperty("nuvio.wayland.uiFps")?.toIntOrNull() ?: 60)

    // ---- producer API (any thread) ----

    /**
     * Compose's invalidate hook, and the general "there is something to draw"
     * signal. Cheap and idempotent.
     */
    fun requestFrame() {
        framePending = true
        thread?.let { LockSupport.unpark(it) }
    }

    /** Queue work for the UI thread. */
    fun post(task: Runnable) {
        tasks.add(task)
        thread?.let { LockSupport.unpark(it) }
    }

    /** Run [block] on the UI thread and wait. Never call this FROM the UI thread. */
    fun <T> invokeAndWait(block: () -> T): T {
        if (Thread.currentThread() === thread) return block()
        val latch = CountDownLatch(1)
        var result: T? = null
        var error: Throwable? = null
        post {
            try {
                result = block()
            } catch (t: Throwable) {
                error = t
            } finally {
                latch.countDown()
            }
        }
        latch.await()
        error?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    /** Coroutine dispatcher for the scene: everything Compose launches lands here. */
    val dispatcher: CoroutineDispatcher = UiThreadDispatcher { post(it) }

    /**
     * New framebuffer size / display scale, in framebuffer pixels. Called from
     * the presenting thread; the UI thread applies it to the scene and
     * reallocates its buffers.
     */
    fun resize(width: Int, height: Int, density: Float) {
        if (width == targetWidth && height == targetHeight && density == targetDensity) return
        targetWidth = width
        targetHeight = height
        targetDensity = density
        sizeDirty = true
        requestFrame()
    }

    /**
     * Start the thread and build the scene on it. [sceneFactory] runs on the UI
     * thread.
     */
    fun start(
        width: Int,
        height: Int,
        density: Float,
        sceneFactory: (androidx.compose.ui.platform.FrameRecomposer) -> ComposeScene,
    ) {
        targetWidth = width
        targetHeight = height
        targetDensity = density
        thread = Thread({ run(sceneFactory) }, "nuvio-ui").apply {
            isDaemon = true
            start()
        }
    }

    /** Blocks until the scene exists (or its construction failed). */
    fun awaitReady() {
        ready.await()
        initError?.let { throw IllegalStateException("UI pipeline failed to start", it) }
    }

    fun stop() {
        running = false
        thread?.let { LockSupport.unpark(it) }
        thread?.join(15_000)
    }

    /** Per-second telemetry line. Scene cost lives here now, not in the present path. */
    fun report(elapsedSeconds: Double): String {
        val r = renders; renders = 0
        val ns = renderNanos; renderNanos = 0
        val cns = composeNanos; composeNanos = 0
        val fns = flushNanos; flushNanos = 0
        val mx = maxRenderNanos; maxRenderNanos = 0
        val avgMs = if (r > 0) ns / 1e6 / r else 0.0
        val line = (
            "ui: scenes/s=%.0f sceneAvg=%.1fms compose=%.1fms flush=%.1fms " +
                "sceneMax=%.1fms size=%dx%d gen=%d errs=%d"
            ).format(
            r / elapsedSeconds, avgMs,
            if (r > 0) cns / 1e6 / r else 0.0,
            if (r > 0) fns / 1e6 / r else 0.0,
            mx / 1e6, targetWidth, targetHeight, lastGeneration, renderErrors,
        )
        // A black UI and a live host look the same; errs=N alone reads past.
        if (renderErrors > 0) {
            return "$line\n!! UI NOT DRAWING: $renderErrors scene render failures -- " +
                "first was: $firstRenderError"
        }
        return line
    }

    // ---- the UI thread ----

    private fun run(sceneFactory: (androidx.compose.ui.platform.FrameRecomposer) -> ComposeScene) {
        try {
            // Claim "main dispatcher thread" BEFORE anything composes: the
            // lifecycle registries Compose builds during the apply phase assert
            // against Dispatchers.Main.immediate, and they are constructed the
            // first time the scene renders. See NuvioMainDispatcher.
            NuvioMainDispatcher.uiThread = Thread.currentThread()
            NuvioMainDispatcher.post = { post(it) }
            // Compose's RectManager compacts its RectList from a debounced
            // callback posted to Skiko's MainUIDispatcher -- the EDT unless
            // overridden. Run there, it raced the scene: "LayoutNode N not
            // found in RectList", then no frame ever rendered again.
            org.jetbrains.skiko.mainUIDispatcherOverride = NuvioMainDispatcher

            frameRecomposer = androidx.compose.ui.platform.FrameRecomposer(dispatcher) { requestFrame() }
            scene = sceneFactory(frameRecomposer)
        } catch (t: Throwable) {
            initError = t
            running = false
            ready.countDown()
            return
        }
        ready.countDown()

        try {
            loop()
        } catch (t: Throwable) {
            System.err.println("[wayland-ui] UI thread died")
            t.printStackTrace()
        } finally {
            // Everything Skia and Compose own here must die on this thread.
            runCatching { scene.close() }.onFailure { it.printStackTrace() }
            // The scene buffers hold device memory the presenter is about to
            // be destroyed with.
            for (i in vkBuffers.indices) {
                vkBuffers[i]?.let { vk.destroyUiBuffer(it) }
                vkBuffers[i] = null
            }
            vkFront = null
            vkDisplayed = null
            // This thread's own Recorder. Left open, it outlives the Context
            // the host closes next, and the pair faults in _nInvokeFinalizer
            // on the way out. Everything Graphite here dies on this thread.
            runCatching { vkRecorder?.close() }.onFailure { it.printStackTrace() }
            vkRecorder = null
        }
    }

    private var lastRenderNs = 0L

    private fun loop() {
        while (running) {
            drainTasks()
            if (!running) return

            if (!framePending) {
                // Parked until an invalidation, a chrome frame, a resize or
                // posted work. The timeout is only a shutdown/robustness
                // backstop.
                LockSupport.parkNanos(100_000_000L)
                continue
            }

            // Steady cadence rather than a spin: animations keep invalidating,
            // and without this the thread would rasterize as fast as the GPU
            // allows and burn a core for frames nobody presents.
            val now = System.nanoTime()
            val due = lastRenderNs + frameIntervalNs
            if (lastRenderNs != 0L && now < due) {
                LockSupport.parkNanos(due - now)
                continue
            }

            // Cleared BEFORE rendering: invalidations raised during the render
            // (Compose's frame clock resumes animations inside render()) must
            // re-arm it rather than be swallowed.
            val sceneWanted = framePending
            framePending = false

            // Woken for nothing that changed a pixel.
            if (!sceneWanted && !sizeDirty) continue

            applyPendingSize()

            val w = targetWidth
            val h = targetHeight
            if (w <= 0 || h <= 0) continue

            renderVulkanScene(w, h)
        }
    }

    /** Apply a size/density the host asked for. Only ever on this thread. */
    private fun applyPendingSize() {
        if (!sizeDirty) return
        sizeDirty = false
        val w = targetWidth
        val h = targetHeight
        val d = targetDensity
        if (w > 0 && h > 0) {
            scene.size = IntSize(w, h)
            if (scene.density.density != d) scene.density = Density(d)
        }
    }

    private fun renderVulkanScene(w: Int, h: Int) {
        val vkp = vk
        val rec = vkRecorder ?: vkp.makeUiRecorder()?.also { vkRecorder = it } ?: return
        val target = pickVkBuffer(vkp, rec, w, h) ?: return

        lastRenderNs = System.nanoTime()
        val t = lastRenderNs
        // Transparent: the video shows through wherever the scene drew nothing.
        // A throw from render() used to kill this thread outright, which
        // presents as "the app drew one frame and froze". A scene-side fault
        // now degrades the UI and leaves the host alive.
        target.surface.canvas.clear(0x00000000)
        try {
            frameRecomposer.performFrame(System.nanoTime())
            scene.draw(target.surface.canvas.asComposeCanvas())
        } catch (err: Throwable) {
            if (renderErrors++ == 0L) {
                firstRenderError = "${err::class.simpleName}: ${err.message}"
                System.err.println("[wayland-ui] scene.render failed (first occurrence)")
                err.printStackTrace()
            }
        }
        val composeNs = System.nanoTime() - t
        // syncCpu here, on THIS thread: the copy below must see finished
        // pixels, and blocking the scene thread costs the host nothing.
        vkp.submitRecorder(rec, syncCpu = true)
        vkp.copyToUiLayer(target.image, target.width, target.height)

        val elapsed = System.nanoTime() - t
        renders++
        renderNanos += elapsed
        composeNanos += composeNs
        flushNanos += elapsed - composeNs
        if (elapsed > maxRenderNanos) maxRenderNanos = elapsed

        target.version = ++vkVersion
        synchronized(lock) { vkFront = target }
        lastGeneration = target.generation
        onFrame?.invoke()
        if (frameRecomposer.hasPendingWork()) framePending = true
    }

    /** A buffer that is neither published nor displayed, at the right size. */
    private fun pickVkBuffer(
        vkp: VkPresenter,
        rec: org.jetbrains.skia.gpu.graphite.Recorder,
        w: Int,
        h: Int,
    ): VkPresenter.UiBuffer? = synchronized(lock) {
        for (b in vkBuffers) {
            if (b != null && b !== vkFront && b !== vkDisplayed &&
                b.width == w && b.height == h && b.format == vkp.targetFormat
            ) {
                return b
            }
        }
        // None free at this size: take a free slot, reallocating if it held a
        // stale one. Only happens on the first frames and on a resize.
        val idx = vkBuffers.indexOfFirst { b ->
            b == null || (b !== vkFront && b !== vkDisplayed)
        }
        if (idx < 0) return null
        vkBuffers[idx]?.let { vkp.destroyUiBuffer(it) }
        vkBuffers[idx] = null
        val made = vkp.createUiBuffer(rec, w, h) ?: return null
        vkBuffers[idx] = made
        return made
    }

    private fun drainTasks() {
        while (true) {
            val task = tasks.poll() ?: return
            try {
                task.run()
            } catch (t: Throwable) {
                System.err.println("[wayland-ui] task failed")
                t.printStackTrace()
            }
        }
    }
}
