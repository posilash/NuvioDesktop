package com.nuvio.app.wayland.player

import com.nuvio.app.features.player.desktop.NativePlayerEventSink
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * The NativePlayerBridge contract for the native Wayland mode. The bridge's
 * native library (native/linux-wayland/player_bridge.c) forwards each entry
 * point here, by name and signature.
 *
 * A handle names one [WaylandPlayer]. Calls the AWT window owns on other
 * systems (window chrome, aspect, borderless fullscreen) are the Wayland
 * host's business and do nothing here.
 */
@Suppress("UNUSED_PARAMETER")
internal object WaylandPlayerBridge {
    private val players = ConcurrentHashMap<Long, WaylandPlayer>()
    private val handles = AtomicLong(1)

    private fun player(handle: Long): WaylandPlayer? = players[handle]

    /** The players alive now, for the host (layout, presentation). */
    val active: Collection<WaylandPlayer> get() = players.values

    /** At exit: closes players their controllers did not get to. */
    fun closeAll() {
        players.keys.toList().forEach(::dispose)
    }

    // -- Process-wide. -------------------------------------------------------

    /** No GTK in this mode: nothing to initialize. */
    @JvmStatic fun initGtkEarly(): Boolean = true

    /** The controls page engine starts with the first player. */
    // Upstream's Linux bridge warms its controls page through this entry point too.
    @JvmStatic fun warmupWebView2(controlsPageUrl: String): Boolean {
        ControlsLibrary.requestWarmUp(controlsPageUrl)
        return true
    }
    @JvmStatic fun shutdownWebView2Warmup() = Unit
    @JvmStatic fun setWindowsDisplaySleepInhibited(inhibited: Boolean): Boolean = false
    @JvmStatic fun macosVideoApplications(): Array<String> = emptyArray()
    @JvmStatic fun setMacosWindowFullscreen(windowViewPtr: Long, fullscreen: Boolean) = Unit
    @JvmStatic fun setWindowResizable(windowHwnd: Long, enabled: Boolean) = Unit
    @JvmStatic fun setWindowAspectRatio(windowHwnd: Long, ratio: Float) = Unit
    @JvmStatic fun applyWindowChrome(windowHwnd: Long, darkMode: Boolean, captionColorRgb: Int, borderColorRgb: Int, textColorRgb: Int) = Unit
    @JvmStatic fun setWindowBorderlessFullscreen(windowHwnd: Long, fullscreen: Boolean, x: Int, y: Int, width: Int, height: Int) = Unit

    // -- Lifecycle. ----------------------------------------------------------

    @JvmStatic fun create(
        hostViewPtr: Long,
        sourceUrl: String,
        headerLines: Array<String>,
        lavfOptions: String,
        playWhenReady: Boolean,
        initialPositionMs: Long,
        initialProgressFraction: Float,
        controlsPageUrl: String,
        decoderPriority: Int,
        nvidiaRtxSuperResolutionEnabled: Boolean,
        nvidiaRtxHdrEnabled: Boolean,
        eventSink: NativePlayerEventSink,
    ): Long {
        val player = WaylandPlayer.create(
            WaylandPlayer.Options(
                slotId = hostViewPtr,
                sourceUrl = sourceUrl,
                headerLines = headerLines.toList(),
                lavfOptions = lavfOptions,
                playWhenReady = playWhenReady,
                initialPositionMs = initialPositionMs,
                initialProgressFraction = initialProgressFraction,
                controlsPageUrl = controlsPageUrl,
                decoderPriority = decoderPriority,
            ),
            eventSink,
        )
        val handle = handles.getAndIncrement()
        players[handle] = player
        return handle
    }

    /** The player leaves [active] only once it is closed: the host waits on that at exit. */
    @JvmStatic fun dispose(handle: Long) {
        val player = players[handle] ?: return
        player.close()
        players.remove(handle, player)
    }

    @JvmStatic fun reparentSurfaceNative(handle: Long, hostViewPtr: Long) = Unit
    @JvmStatic fun layoutNativeSubviews(handle: Long) = Unit
    @JvmStatic fun requestFocus(handle: Long) { player(handle)?.requestFocus() }
    @JvmStatic fun beginWindowDrag(handle: Long) = Unit
    @JvmStatic fun setNowPlayingMetadata(handle: Long, title: String, subtitle: String, artworkUrl: String) = Unit

    // -- Controls page. --------------------------------------------------------

    @JvmStatic fun updateControls(handle: Long, controlsJson: String) { player(handle)?.updateControls(controlsJson) }

    // -- Playback. -------------------------------------------------------------

    @JvmStatic fun setPaused(handle: Long, paused: Boolean) { player(handle)?.setPaused(paused) }
    @JvmStatic fun seekTo(handle: Long, positionMs: Long) { player(handle)?.seekTo(positionMs) }
    @JvmStatic fun seekBy(handle: Long, offsetMs: Long) { player(handle)?.seekBy(offsetMs) }
    @JvmStatic fun setSpeed(handle: Long, speed: Float) { player(handle)?.setSpeed(speed) }
    @JvmStatic fun adjustVolume(handle: Long, delta: Float) { player(handle)?.adjustVolume(delta) }
    @JvmStatic fun setVolume(handle: Long, level: Float) { player(handle)?.setVolume(level) }
    @JvmStatic fun volume(handle: Long): Float = player(handle)?.volume() ?: 0f
    @JvmStatic fun setResizeMode(handle: Long, mode: Int) { player(handle)?.setResizeMode(mode) }
    @JvmStatic fun durationMs(handle: Long): Long = player(handle)?.durationMs() ?: 0L
    @JvmStatic fun positionMs(handle: Long): Long = player(handle)?.positionMs() ?: 0L
    @JvmStatic fun bufferedPositionMs(handle: Long): Long = player(handle)?.bufferedPositionMs() ?: 0L
    @JvmStatic fun isLoading(handle: Long): Boolean = player(handle)?.isLoading() ?: false
    @JvmStatic fun isEnded(handle: Long): Boolean = player(handle)?.isEnded() ?: false
    @JvmStatic fun isPaused(handle: Long): Boolean = player(handle)?.isPaused() ?: true
    @JvmStatic fun speed(handle: Long): Float = player(handle)?.speed() ?: 1f

    // -- Tracks and subtitles. -------------------------------------------------

    @JvmStatic fun audioTracksJson(handle: Long): String = player(handle)?.tracksJson("audio") ?: "[]"
    @JvmStatic fun subtitleTracksJson(handle: Long): String = player(handle)?.tracksJson("sub") ?: "[]"
    @JvmStatic fun stringProperty(handle: Long, name: String): String = player(handle)?.stringProperty(name) ?: ""
    @JvmStatic fun selectAudioTrack(handle: Long, trackId: Int) { player(handle)?.selectTrack("aid", trackId) }
    @JvmStatic fun setAudioLanguages(handle: Long, languages: String) { player(handle)?.setAudioLanguages(languages) }
    @JvmStatic fun selectSubtitleTrack(handle: Long, trackId: Int) { player(handle)?.selectTrack("sid", trackId) }
    @JvmStatic fun addSubtitleUrl(handle: Long, url: String) { player(handle)?.addSubtitleUrl(url) }
    @JvmStatic fun clearExternalSubtitles(handle: Long) { player(handle)?.clearExternalSubtitles(null) }
    @JvmStatic fun clearExternalSubtitlesAndSelect(handle: Long, trackId: Int) { player(handle)?.clearExternalSubtitles(trackId) }
    @JvmStatic fun setSubtitleVisible(handle: Long, visible: Boolean) { player(handle)?.setSubtitleVisible(visible) }
    @JvmStatic fun setSubtitleDelayMs(handle: Long, delayMs: Int) { player(handle)?.setSubtitleDelayMs(delayMs) }

    @JvmStatic fun applySubtitleStyle(
        handle: Long,
        textColor: String,
        backgroundColor: String,
        outlineColor: String,
        outlineSize: Float,
        bold: Boolean,
        fontSize: Float,
        subPos: Int,
        useLibass: Boolean,
        stripSdh: Boolean,
    ) {
        player(handle)?.applySubtitleStyle(
            textColor, backgroundColor, outlineColor, outlineSize, bold, fontSize, subPos, useLibass, stripSdh,
        )
    }

    @JvmStatic fun setSubtitleAppearance(
        handle: Long,
        font: String,
        fontsDir: String,
        shadowColor: String,
        shadowOffset: Float,
        shadowBlur: Float,
    ) {
        player(handle)?.setSubtitleAppearance(font, fontsDir, shadowColor, shadowOffset, shadowBlur)
    }
}
