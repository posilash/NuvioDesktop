package com.nuvio.wayland

import com.nuvio.wayland.wpe.WpeChrome
import java.lang.foreign.MemorySegment

/**
 * The web chrome on its own surface above the window, presented by the
 * presenting thread.
 *
 * WebKit's dmabuf is imported as a VkImage on the presenter's device and
 * blitted onto the chrome's swapchain, so nothing per-frame is O(pixels) on
 * the CPU.
 *
 * If WebKit falls back to shared-memory buffers there is nothing to import, so
 * those frames are drained and acked (the page must keep rendering) and the
 * chrome stays hidden; [report] counts it as errs.
 *
 * Threading: every method here runs on the presenting thread. [WpeChrome]
 * hands frames over through its own atomics, so the GLib thread never touches
 * the GPU.
 */
class ChromeLayer(private val chrome: WpeChrome, private val vk: VkPresenter) {

    private var texW = 0
    private var texH = 0

    /** Held so WPE cannot reuse the buffer while it is still being sampled. */
    private var displayedImage: MemorySegment? = null

    /** False until a frame has actually landed; nothing is drawn before that. */
    @Volatile private var haveContent = false

    // ---- telemetry (read by report()) ----
    @Volatile private var updates = 0L
    @Volatile private var updateNanos = 0L
    @Volatile private var maxUpdateNanos = 0L
    @Volatile private var drawNanos = 0L
    @Volatile private var importErrors = 0L

    /**
     * The page's frame budget, not our cost: WPE renders the next frame only
     * when acked, so this is what paces it.
     */
    // 120fps. A frame costs ~0.1ms and copies nothing, so a lower cap is pure
    // input latency: at 30fps the page measured 15-21fps while visible, which
    // is what makes hover and scrubbing feel laggy.
    private val ackDelayMs = 1000 / 120

    /**
     * Adopt the newest exported chrome frame, if there is one. Returns true
     * when what the chrome's surface should show changed; [present] shows it.
     */
    fun update(): Boolean {
        // A clear IS a change: dropping the chrome has to produce one more
        // frame without it. Reporting "nothing changed" here skipped the
        // re-present and left the chrome on screen after playback ended.
        //
        // It must not SHORT-CIRCUIT the update, though: returning early here
        // skipped adopting the waiting frame and, with it, the ack that is
        // the page's permission to render the next one -- after the first
        // hide the chrome could never come back.
        val dirty = dirtySincePublish
        dirtySincePublish = false
        if (!chrome.visible && !chrome.priming) {
            // Hidden: never adopt. WpeChrome drops exports while hidden, but
            // one queued microseconds before the flag flipped is still
            // waiting here -- adopting it puts the chrome straight back on
            // screen after the clear, which is exactly why leaving a stream
            // sometimes left the chrome up and sometimes did not. Drain it.
            //
            // Draining is not enough: that frame was exported while still
            // visible, so WpeChrome took its visible branch and scheduled no
            // ack for it. WPE renders the next frame only once acked, so
            // dropping this one silently froze the page FOREVER -- its frame
            // counter stopped, the reveal gate (framesExported past a mark)
            // could never be met again, and every stream after the first had
            // no chrome at all. Ack it on the same slow trickle WpeChrome
            // uses while hidden: the page keeps breathing at ~5fps, which
            // costs nothing and keeps it revealable.
            val drained = chrome.takeBuffer()?.let { chrome.releaseBufferAsync(it); true } ?: false
            if (drained) chrome.ackFrameAfter(HIDDEN_ACK_MS)
            return dirty
        }
        val start = System.nanoTime()
        val changed = updateFromDmabuf()
        if (changed) {
            val ns = System.nanoTime() - start
            updates++
            updateNanos += ns
            if (ns > maxUpdateNanos) maxUpdateNanos = ns
            // The ack is the page's permission to render the next frame, and
            // it is only ever valid once per export -- see WpeChrome.
            //
            // Unpaced while priming: those frames are the ones a reveal is
            // waiting on, and pacing them is time the user spends looking at
            // black. The window is a handful of frames long, so the storm the
            // pacing exists to prevent cannot get going.
            if (composited) chrome.ackFrameAfter(ackDelayMs) else chrome.ackFrame()
            StartupTrace.mark(
                "layer took chrome frame taken=${chrome.framesTaken} " +
                    "${texW}x$texH composited=$composited",
            )
        }
        // A frame adopted while priming changes the texture but not the
        // screen, so it is not a reason to present.
        return (changed && composited) || dirty
    }

    /**
     * Whether the adopted frame is drawn at all.
     *
     * Separate from having content on purpose: through the session-start
     * window the layer takes the page's frames without showing them, so that
     * when the reveal comes the texture already holds this session's opening
     * overlay and the reveal is a draw rather than a wait. That wait was the
     * black flash between clicking a stream and the loading page.
     */
    @Volatile private var composited = false

    /** For the startup trace: read from the presenting and UI threads. */
    val isComposited: Boolean get() = composited
    val hasContent: Boolean get() = haveContent

    /**
     * Start or stop drawing what the layer already holds.
     *
     * Either direction changes the composite without a new frame arriving, so
     * both have to present one: the loop presents only when something says it
     * must, and "the chrome appeared" and "the chrome went away" are
     * both that something.
     */
    fun setComposited(on: Boolean) {
        if (on == composited) return
        composited = on
        if (haveContent) dirtySincePublish = true
    }

    /** The imported frame currently on screen. */
    private var current: VkPresenter.ChromeBuffer? = null

    /**
     * WebKit's buffers, imported once each, keyed by WPEBuffer address. WebKit
     * renders into a small fixed set and only replaces it on a resize, so this
     * stays at two or three entries. Each holds a reference on its buffer, so
     * the address cannot come back as a different one while it is cached.
     */
    private var importsTotal = 0L
    private val importCache = LinkedHashMap<Long, Pair<MemorySegment, VkPresenter.ChromeBuffer>>()

    private fun importedBuffer(presenter: VkPresenter, image: MemorySegment): VkPresenter.ChromeBuffer? {
        val w = chrome.bufferWidth(image)
        val h = chrome.bufferHeight(image)
        importCache[image.address()]?.second?.let { if (it.width == w && it.height == h) return it }
        // A new size means WebKit replaced its buffers; the old ones are done.
        if (importCache.values.any { it.second.width != w || it.second.height != h }) evictImports(presenter)
        val dmabuf = chrome.exportDmabuf(image) ?: return null
        val buffer = presenter.importChromeBuffer(dmabuf)
        if (buffer == null) {
            VideoPipelineVk.Posix.close(dmabuf.fd)
            return null
        }
        // The fd belongs to the driver now: importing transferred ownership.
        chrome.retainBuffer(image)
        importsTotal++
        importCache[image.address()] = image to buffer
        while (importCache.size > MAX_IMPORTS) {
            val oldest = importCache.keys.first()
            importCache.remove(oldest)?.let { (buf, b) ->
                presenter.retireChromeBuffer(b)
                chrome.dropBufferAsync(buf)
            }
        }
        return buffer
    }

    private fun evictImports(presenter: VkPresenter) {
        for ((buf, b) in importCache.values) {
            presenter.retireChromeBuffer(b)
            chrome.dropBufferAsync(buf)
        }
        importCache.clear()
    }

    /** Adopt WebKit's newest buffer, imported once per buffer (see [importedBuffer]). */
    private fun updateFromDmabuf(): Boolean {
        val presenter = vk
        val image = chrome.takeBuffer() ?: return false
        val buffer = importedBuffer(presenter, image)
        if (buffer == null) {
            chrome.releaseBufferAsync(image)
            if (importErrors++ == 0L) {
                System.err.println("[chrome] dmabuf import failed; the player controls cannot be shown")
            }
            // Still ack: an export that goes unanswered stops the page
            // rendering for good.
            chrome.ackFrameAfter(ackDelayMs)
            return false
        }
        texW = buffer.width
        texH = buffer.height

        current = buffer
        displayedImage?.let { chrome.releaseBufferAsync(it) }
        displayedImage = image
        haveContent = true
        return true
    }

    /**
     * Show the adopted frame, or nothing. The surface's viewport maps the
     * page's buffer onto the window's logical size.
     */
    fun present() {
        val t = System.nanoTime()
        vk.presentChrome(current.takeIf { composited && haveContent })
        drawNanos += System.nanoTime() - t
    }

    /**
     * Stop drawing and give any held buffer back. Called when the activity
     * gate hides the chrome, so a hidden chrome costs nothing at all -- no
     * quad, and no WPE buffer pinned by us.
     */
    fun clear() {
        if (System.getProperty("nuvio.wayland.videoLog")?.toBoolean() == true) {
            println("[chrome-layer] clear(haveContent=$haveContent)")
        }
        // Only worth a repaint if something was actually on screen.
        setComposited(false)
        haveContent = false
        displayedImage?.let { chrome.releaseBufferAsync(it) }
        displayedImage = null
        // The session is over; its buffers will not be seen again.
        current = null
        evictImports(vk)
    }

    /**
     * Set when the composite changed without a frame doing it -- revealed,
     * hidden, cleared. Consumed by [update].
     */
    private var dirtySincePublish = false

    private companion object {
        /** Hidden-page ack pacing, matching WpeChrome's own hidden trickle. */
        const val HIDDEN_ACK_MS = 200

        /** WebKit cycles two or three buffers; more than this is stale. */
        const val MAX_IMPORTS = 4
    }

    /** Per-second telemetry. This is where chrome cost is paid and reported. */
    fun report(elapsedSeconds: Double): String {
        val u = updates; updates = 0
        val ns = updateNanos; updateNanos = 0
        val mx = maxUpdateNanos; maxUpdateNanos = 0
        val dn = drawNanos; drawNanos = 0
        val mpx = texW.toDouble() * texH / 1e6
        val avgMs = if (u > 0) ns / 1e6 / u else 0.0
        val drawMs = if (u > 0) dn / 1e6 / u else 0.0
        return (
            "chrome: frames/s=%.1f adopt=%.2fms adoptMax=%.2fms blit=%.2fms " +
                "size=%dx%d (%.2fMpx) perMpx=%.2fms errs=%d imports=%d"
            ).format(
            u / elapsedSeconds, avgMs, mx / 1e6, drawMs,
            texW, texH, mpx,
            if (mpx > 0) avgMs / mpx else 0.0,
            importErrors,
            importsTotal,
        )
    }
}
