package com.nuvio.app.wayland.player

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.IntRect
import com.nuvio.app.features.player.desktop.NativePlayerController
import com.nuvio.app.features.player.desktop.NativePlayerHost
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Where a player's video and controls go in the window: the area the player
 * surface lays out, in window pixels. The bridge's hostViewPtr names a slot.
 */
internal class PlayerSlot(val id: Long) {
    @Volatile var bounds: IntRect? = null
        private set

    private var listener: ((IntRect?) -> Unit)? = null

    val isPlaced: Boolean get() = bounds?.let { it.width > 1 && it.height > 1 } == true

    /**
     * Event thread: the slot moved. The listener hears every change in order;
     * the player is created on another thread, and a change must never be
     * overtaken by an older value.
     */
    fun update(bounds: IntRect?): Unit = synchronized(this) {
        if (bounds == this.bounds) return
        this.bounds = bounds
        listener?.invoke(bounds)
    }

    /** The same bounds again: they are in pixels, and what they mean changed (the window's scale). */
    fun redeliver(): Unit = synchronized(this) { listener?.invoke(bounds) }

    /** Listens to the bounds, starting with the current ones; null stops. */
    fun listen(listener: ((IntRect?) -> Unit)?): Unit = synchronized(this) {
        this.listener = listener
        listener?.invoke(bounds)
    }
}

internal object WaylandPlayerSlots {
    private val ids = AtomicLong(1)
    private val byHost = java.util.WeakHashMap<NativePlayerHost, PlayerSlot>()
    private val byId = ConcurrentHashMap<Long, PlayerSlot>()

    fun of(host: NativePlayerHost): PlayerSlot = synchronized(byHost) {
        byHost.getOrPut(host) { PlayerSlot(ids.getAndIncrement()).also { byId[it.id] = it } }
    }

    fun byId(id: Long): PlayerSlot? = byId[id]

    /** The window's scale changed: every player places itself again. */
    fun scaleChanged() = byId.values.forEach(PlayerSlot::redeliver)

    /** The desktop player controller, with the slot standing in for the AWT host's native view. */
    fun controller(host: NativePlayerHost): NativePlayerController {
        val slot = of(host)
        return NativePlayerController(
            host = host,
            isHostDisplayable = { slot.isPlaced },
            resolveHostView = { slot.id },
        )
    }
}

/**
 * The player surface's native view in the Wayland mode: reports where the
 * player is, and leaves the scene transparent there so the video subsurface
 * below the window shows through. Fires the host's paint and peer callbacks
 * the AWT canvas would, which is what starts playback.
 */
@Composable
internal fun WaylandPlayerSlot(host: NativePlayerHost, modifier: Modifier) {
    val slot = remember(host) { WaylandPlayerSlots.of(host) }
    DisposableEffect(slot) {
        onDispose { slot.update(null) }
    }
    Box(
        modifier = modifier
            .onGloballyPositioned { coordinates ->
                val origin: Offset = coordinates.positionInWindow()
                val size = coordinates.size
                val bounds = IntRect(
                    left = origin.x.toInt(),
                    top = origin.y.toInt(),
                    right = origin.x.toInt() + size.width,
                    bottom = origin.y.toInt() + size.height,
                )
                if (bounds == slot.bounds) return@onGloballyPositioned
                val wasPlaced = slot.isPlaced
                slot.update(bounds)
                if (!wasPlaced && slot.isPlaced) {
                    host.onFirstPaint?.invoke()
                    host.onFirstFullSizePaint?.invoke()
                    host.onPeerReady?.invoke()
                }
            }
            .drawBehind { drawRect(Color.Transparent, blendMode = BlendMode.Clear) },
    )
}
