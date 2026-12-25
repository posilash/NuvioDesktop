package com.nuvio.wayland

import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Dispatchers
import java.awt.EventQueue
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The UI half of the host: the Compose scene and its own Skia context, on the
 * AWT event thread, as in stock Compose Desktop.
 *
 * The measured problem it exists to solve: `ComposeScene.render()` is not just
 * a rasterization -- it applies snapshot changes, recomposes, runs effects and
 * then draws, and at fullscreen that whole frame costs 2-70ms. Running it on
 * the thread that also composites and presents means every scene frame delays
 * a video present, which the eye reads as judder (the vsync-gap histogram
 * spreads from a clean 6v/7v pattern to 1v-11v).
 *
 * So the scene publishes finished buffers and the presenting thread only ever
 * draws the newest one, at constant cost. Buffers are triple: one being
 * rendered into, one published, one possibly still being read by the
 * presenting thread.
 *
 * Construction, setContent, size/density changes, input, render and close all
 * happen on the EDT, which is also what Dispatchers.Main and Skiko's
 * MainUIDispatcher post to.
 */
class UiPipeline(private val vk: VkPresenter, fps: Int) {

    private val lock = Object()

    /** The Compose scene. Only touch it on the EDT (see [post]/[invokeAndWait]). */
    lateinit var scene: ComposeScene

    /**
     * Owns the frame clock: recomposition, effects and animations run from
     * performFrame(), and the scene only draws.
     */
    lateinit var frameRecomposer: androidx.compose.ui.platform.FrameRecomposer
        private set

    // Requested framebuffer size and density, written by the presenting thread.
    @Volatile private var targetWidth = 0
    @Volatile private var targetHeight = 0
    @Volatile private var targetDensity = 1f
    @Volatile private var sizeDirty = false

    @Volatile private var running = true
    @Volatile private var closed = false
    /** Set by Compose's invalidate callback and by resizes. */
    @Volatile private var framePending = true
    /** A tick is queued on the EDT or on [clock]. */
    private val tickScheduled = AtomicBoolean(false)
    /** Delays the next tick to the frame interval; the tick itself runs on the EDT. */
    private val clock = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "nuvio-ui-clock").apply { isDaemon = true }
    }

    /** Called (on the EDT) after each publish; wired to wake the host loop. */
    @Volatile var onFrame: (() -> Unit)? = null

    // The scene costs 16-28ms a frame (measured), and what makes that
    // survivable is that it is paid HERE and published, never waited on by the
    // thread that presents. Drawing it inside the host's frame instead dropped
    // that loop from 165fps to 22-33.
    private var skia: org.jetbrains.skia.DirectContext? = null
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

    /**
     * Where the video shows through, in framebuffer pixels; null when there is
     * no video. Everything else the scene leaves transparent is filled black.
     */
    @Volatile var hole: List<Float>? = null
        set(v) {
            if (v == field) return
            field = v
            requestFrame()
        }

    private val backgroundPaint = org.jetbrains.skia.Paint().apply {
        color = 0xFF000000.toInt()
        blendMode = org.jetbrains.skia.BlendMode.DST_OVER
    }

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
    private val frameIntervalNs: Long = 1_000_000_000L / fps

    // ---- producer API (any thread) ----

    /**
     * Compose's invalidate hook, and the general "there is something to draw"
     * signal. Cheap and idempotent.
     */
    fun requestFrame() {
        framePending = true
        scheduleTick(0L)
    }

    /** Queue work for the EDT; dropped once the scene is closed. */
    fun post(task: Runnable) = EventQueue.invokeLater {
        if (closed) return@invokeLater
        try {
            task.run()
        } catch (t: Throwable) {
            System.err.println("[wayland-ui] task failed")
            t.printStackTrace()
        }
    }

    /** Run [block] on the EDT and wait. */
    fun <T> invokeAndWait(block: () -> T): T {
        if (EventQueue.isDispatchThread()) return block()
        var result: T? = null
        try {
            EventQueue.invokeAndWait { result = block() }
        } catch (e: InvocationTargetException) {
            throw e.cause ?: e
        }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    /**
     * New framebuffer size / display scale, in framebuffer pixels. Called from
     * the presenting thread; the EDT applies it to the scene and reallocates
     * its buffers.
     */
    fun resize(width: Int, height: Int, density: Float) {
        if (width == targetWidth && height == targetHeight && density == targetDensity) return
        targetWidth = width
        targetHeight = height
        targetDensity = density
        sizeDirty = true
        requestFrame()
    }

    /** Build the scene on the EDT. Blocks until it exists. */
    fun start(
        width: Int,
        height: Int,
        density: Float,
        sceneFactory: (androidx.compose.ui.platform.FrameRecomposer) -> ComposeScene,
    ) {
        targetWidth = width
        targetHeight = height
        targetDensity = density
        try {
            invokeAndWait {
                // AWT ends an EDT that sits idle with no window open -- this
                // host has none -- and the scene and its Skia context belong
                // to this one.
                javax.swing.Timer(250) { }.apply { isRepeats = true; start() }
                frameRecomposer = androidx.compose.ui.platform.FrameRecomposer(Dispatchers.Main) { requestFrame() }
                scene = sceneFactory(frameRecomposer)
            }
        } catch (t: Throwable) {
            running = false
            throw IllegalStateException("UI pipeline failed to start", t)
        }
        requestFrame()
    }

    fun stop() {
        running = false
        clock.shutdownNow()
        invokeAndWait { close() }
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

    // ---- the EDT ----

    private fun scheduleTick(delayNs: Long) {
        if (!running || !tickScheduled.compareAndSet(false, true)) return
        if (delayNs <= 0L) {
            EventQueue.invokeLater(::tick)
        } else {
            runCatching {
                clock.schedule({ EventQueue.invokeLater(::tick) }, delayNs, TimeUnit.NANOSECONDS)
            }.onFailure { tickScheduled.set(false) }
        }
    }

    private var lastRenderNs = 0L

    private fun tick() {
        tickScheduled.set(false)
        if (!running || !framePending) return

        // Steady cadence rather than a spin: animations keep invalidating,
        // and without this the scene would rasterize as fast as the GPU
        // allows and burn a core for frames nobody presents.
        val now = System.nanoTime()
        val due = lastRenderNs + frameIntervalNs
        if (lastRenderNs != 0L && now < due) {
            scheduleTick(due - now)
            return
        }

        // Cleared BEFORE rendering: invalidations raised during the render
        // must re-arm it rather than be swallowed.
        framePending = false
        applyPendingSize()

        val w = targetWidth
        val h = targetHeight
        if (w <= 0 || h <= 0) return

        renderVulkanScene(w, h)
    }

    private fun close() {
        closed = true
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
        skia?.let { ctx -> runCatching { vk.closeUiContext(ctx) }.onFailure { it.printStackTrace() } }
        skia = null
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
        val ctx = skia ?: vkp.makeUiContext().also { skia = it }
        val target = pickVkBuffer(vkp, ctx, w, h) ?: return

        lastRenderNs = System.nanoTime()
        val t = lastRenderNs
        // Transparent: the video shows through wherever the scene drew nothing.
        // A throw from render() used to kill this thread outright, which
        // presents as "the app drew one frame and froze". A scene-side fault
        // now degrades the UI and leaves the host alive.
        val canvas = target.surface.canvas
        canvas.clear(0x00000000)
        try {
            frameRecomposer.performFrame(System.nanoTime())
            scene.draw(canvas.asComposeCanvas())
            val h = hole
            if (h != null && h[2] > 0f && h[3] > 0f) {
                canvas.save()
                canvas.clipRect(org.jetbrains.skia.Rect.makeXYWH(h[0], h[1], h[2], h[3]), org.jetbrains.skia.ClipMode.DIFFERENCE)
                canvas.drawPaint(backgroundPaint)
                canvas.restore()
            } else {
                canvas.drawPaint(backgroundPaint)
            }
        } catch (err: Throwable) {
            if (renderErrors++ == 0L) {
                firstRenderError = "${err::class.simpleName}: ${err.message}"
                System.err.println("[wayland-ui] scene.render failed (first occurrence)")
                err.printStackTrace()
            }
        }
        val composeNs = System.nanoTime() - t
        // Waited for here, on the EDT: the window copies only finished pixels,
        // and blocking the scene thread costs the presenter nothing.
        vkp.submitUi(ctx, target.surface)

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
        if (frameRecomposer.hasPendingWork()) requestFrame()
    }

    /** A buffer that is neither published nor displayed, at the right size. */
    private fun pickVkBuffer(
        vkp: VkPresenter,
        ctx: org.jetbrains.skia.DirectContext,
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
        val made = vkp.createUiBuffer(ctx, w, h) ?: return null
        vkBuffers[idx] = made
        return made
    }
}
