package com.nuvio.app.wayland.player

import androidx.compose.ui.unit.IntRect
import com.nuvio.app.wayland.WaylandHost
import java.lang.foreign.MemorySegment
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * A player's controls: the shared controls page, over the player's area.
 * While it is up it owns the player's input, as the controls web view does
 * on every desktop system.
 */
private val log = co.touchlab.kermit.Logger.withTag("WaylandControls")

internal class ControlsPage private constructor(
    url: String,
    aboveSurface: MemorySegment,
    private val onMessage: (String, Double) -> Unit,
) : ControlsPageEvents, AutoCloseable {
    private val output = ControlsOutput(aboveSurface, onRendered = { page?.rendered(it) }, onReleased = { page?.released(it) })
    @Volatile private var page: ControlsLibrary.Page? = null
    @Volatile var bounds: IntRect? = null
        private set
    @Volatile private var loaded = false
    private var pendingControls: String? = null
    @Volatile private var lastUpdate: String? = null

    val isOpen: Boolean get() = page != null

    @Volatile private var failed = false

    fun place(bounds: IntRect?) {
        if (failed) return
        this.bounds = bounds
        output.place(bounds)
        val area = bounds ?: return
        val scale = WaylandHost.scale
        page?.resize((area.width / scale).roundToInt(), (area.height / scale).roundToInt(), scale.toDouble())
    }

    /** The controller's state (window.playerControls), kept until the page can take it. */
    @Synchronized
    fun updateControls(json: String) {
        if (!loaded) {
            pendingControls = json
            return
        }
        page?.evaluate("window.playerControls&&window.playerControls(JSON.parse(${MpvTracks.quote(json)}))")
    }

    /** Playback state (window.playerUpdate), sent when it changed. */
    @Synchronized
    fun update(script: String) {
        if (!loaded || script == lastUpdate) return
        lastUpdate = script
        page?.evaluate(script)
    }

    @Synchronized
    private fun flushControls() {
        loaded = true
        lastUpdate = null
        pendingControls?.let { json ->
            pendingControls = null
            page?.evaluate("window.playerControls&&window.playerControls(JSON.parse(${MpvTracks.quote(json)}))")
        }
    }

    // -- Page events, on the WebKit thread. ----------------------------------

    override fun onFrame(buffer: Long, fd: Int, fourcc: Int, modifier: Long, offset: Int, stride: Int, width: Int, height: Int, fence: Int) {
        if (!firstFrame) {
            firstFrame = true
            log.i { "first controls frame: ${width}x$height, modifier 0x${modifier.toULong().toString(16)}, rendering fence ${if (fence >= 0) "yes" else "no"}" }
        }
        output.frame(buffer, fd, modifier, offset, stride, width, height, fence)
    }

    private var firstFrame = false

    override fun onBuffersChanged(buffers: Set<Long>) = output.buffersChanged(buffers)

    override fun onMessage(type: String, value: Double) {
        // Any page message re-arms the status, as upstream's bridge does: the
        // next one is sent even when unchanged.
        lastUpdate = null
        if (type == "controlsReady") flushControls()
        // The pointer follows the chrome: hidden with it, back with any activity.
        val hide = type == "hideChrome"
        if (hide != cursorHidden) {
            cursorHidden = hide
            hiddenAt = null
            if (hide) WaylandHost.setCursor(CURSOR_HIDDEN)
        }
        onMessage.invoke(type, value)
    }

    override fun onCursor(name: String) {
        cursor = name
        if (!cursorHidden && hovered) WaylandHost.setCursor(name)
    }

    override fun onLoaded(ok: Boolean) {
        if (!ok) {
            // Without its page the player is video only, and the window's input is the app's again.
            log.w { "the controls page failed to load: video only" }
            failed = true
            bounds = null
            pages.remove(this)
            output.place(null)
            if (hovered) WaylandHost.setCursor("default")
            return
        }
        log.i { "controls page loaded" }
        flushControls()
    }

    // -- Input from the host, in window pixels. --------------------------------

    @Volatile private var cursor = "default"
    @Volatile private var cursorHidden = false
    private var hiddenAt: Pair<Double, Double>? = null
    private var hovered = false

    fun contains(x: Double, y: Double): Boolean =
        bounds?.let { x >= it.left && x < it.right && y >= it.top && y < it.bottom } == true

    private fun local(x: Double, y: Double): Pair<Double, Double> {
        val area = bounds ?: return x to y
        val scale = WaylandHost.scale
        return (x - area.left) / scale to (y - area.top) / scale
    }

    fun pointerMoved(x: Double, y: Double, modifiers: Int) {
        val (lx, ly) = local(x, y)
        if (cursorHidden) {
            // Hiding the pointer makes some compositors report a move nobody
            // made, which the page would read as activity: wait for real travel.
            val origin = hiddenAt ?: (lx to ly).also { hiddenAt = it }
            if (hypot(lx - origin.first, ly - origin.second) < HIDDEN_MOVE_THRESHOLD) return
            cursorHidden = false
            hiddenAt = null
            WaylandHost.setCursor(cursor)
        }
        page?.pointer(ControlsLibrary.POINTER_MOVE, lx, ly, 0.0, 0.0, 0, modifiers, now())
    }

    fun pointerEntered(entered: Boolean, x: Double, y: Double, modifiers: Int) {
        hovered = entered
        val (lx, ly) = local(x, y)
        page?.pointer(if (entered) ControlsLibrary.POINTER_ENTER else ControlsLibrary.POINTER_LEAVE, lx, ly, 0.0, 0.0, 0, modifiers, now())
        if (entered) WaylandHost.setCursor(if (cursorHidden) CURSOR_HIDDEN else cursor)
    }

    /** [button] is the page's: 1 left, 2 middle, 3 right. */
    fun pointerButton(button: Int, pressed: Boolean, x: Double, y: Double, modifiers: Int) {
        val (lx, ly) = local(x, y)
        page?.pointer(if (pressed) ControlsLibrary.POINTER_DOWN else ControlsLibrary.POINTER_UP, lx, ly, 0.0, 0.0, button, modifiers, now())
    }

    fun scroll(x: Double, y: Double, dx: Double, dy: Double, modifiers: Int) {
        val (lx, ly) = local(x, y)
        page?.scroll(lx, ly, dx, dy, modifiers, now())
    }

    fun key(down: Boolean, keycode: Int, keyval: Int, modifiers: Int) {
        page?.key(down, keycode, keyval, modifiers, now())
    }

    fun focus(focused: Boolean) {
        page?.focus(focused)
    }

    private fun now(): Int = (System.nanoTime() / 1_000_000).toInt()

    override fun close() {
        pages.remove(this)
        // The output first: it hands its buffers back to the page.
        output.close()
        page?.close()
        page = null
        if (hovered) WaylandHost.setCursor("default")
    }

    // Last, after every property: the page's callbacks, on WebKit's thread, use them.
    init {
        val opened = ControlsLibrary.open(url, this)
        page = opened?.page
        // Adopted from the warm-up: it may have loaded already.
        if (opened != null) {
            if (opened.ready) onMessage("controlsReady", 0.0)
            opened.loaded?.let(::onLoaded)
        }
    }

    companion object {
        const val CURSOR_HIDDEN = "none"
        private const val HIDDEN_MOVE_THRESHOLD = 8.0

        /** Pages on screen, newest last: input goes to the topmost one under the pointer. */
        val pages = CopyOnWriteArrayList<ControlsPage>()

        fun open(url: String, aboveSurface: MemorySegment, onMessage: (String, Double) -> Unit): ControlsPage? {
            if (!ControlsLibrary.available) return null
            val page = ControlsPage(url, aboveSurface, onMessage)
            if (!page.isOpen) {
                page.close()
                return null
            }
            pages += page
            return page
        }

        fun at(x: Double, y: Double): ControlsPage? = pages.lastOrNull { it.contains(x, y) }

        /** The page that takes the keyboard: the newest one on screen. */
        val keyboardTarget: ControlsPage? get() = pages.lastOrNull { it.bounds != null }
    }
}
