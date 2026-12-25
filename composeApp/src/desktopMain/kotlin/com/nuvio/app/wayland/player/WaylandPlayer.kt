package com.nuvio.app.wayland.player

import co.touchlab.kermit.Logger
import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.player.desktop.NativePlayerEventSink
import com.nuvio.app.wayland.mpv.LibMpv
import com.nuvio.app.wayland.mpv.Mpv

/**
 * One playback: mpv on the shared device, its video subsurface and its
 * controls page. mpv is configured as the other desktop bridges configure it,
 * so a file plays the same here as on macOS or Windows.
 */
internal class WaylandPlayer private constructor(
    private val options: Options,
    private val events: NativePlayerEventSink,
    private val slot: PlayerSlot,
) : AutoCloseable {
    data class Options(
        val slotId: Long,
        val sourceUrl: String,
        val headerLines: List<String>,
        val lavfOptions: String,
        val playWhenReady: Boolean,
        val initialPositionMs: Long,
        val initialProgressFraction: Float,
        val controlsPageUrl: String,
        val decoderPriority: Int,
    )

    private val log = Logger.withTag("WaylandPlayer")
    private val mpv = Mpv(LibMpv.loaded ?: error("libmpv with the Vulkan render API is not loaded"))
    private val video: VideoOutput
    private val controls: ControlsPage?

    @Volatile private var ended = false
    @Volatile private var firstFrameShown = false
    @Volatile private var audioErrorSeen = false
    @Volatile private var running = true
    private val eventThread: Thread

    private fun configure() {
        fun set(name: String, value: String) = mpv.setOption(name, value)
        set("config", "no")
        // The app's defaults, which the user's mpv.conf may change.
        set("osd-level", "0")
        set("cursor-autohide", "no")
        set("sub-ass-override", "no")
        set("audio-channels", "auto")
        set("hwdec", "auto")
        set("vd-lavc-software-fallback", "yes")
        set("vd-lavc-threads", "0")
        set("target-colorspace-hint", "yes")
        set("target-colorspace-hint-mode", "source")
        set("demuxer-max-bytes", "150MiB")
        set(
            "stream-lavf-o",
            "reconnect=1,reconnect_on_network_error=1,reconnect_on_http_error=%23%408,429,500,502,503,504,reconnect_delay_max=15",
        )
        UserMpvConfig.file?.let { file ->
            val result = mpv.loadConfigFile(file.absolutePath)
            if (result < 0) log.w { "mpv.conf at $file did not load fully ($result)" } else log.i { "mpv.conf: $file" }
        }
        // What the player needs whatever the config says: mpv draws into the
        // app's surface, the app owns input, the on-screen controls and resume.
        set("vo", "libmpv")
        set("osc", "no")
        set("input-default-bindings", "no")
        set("input-vo-keyboard", "no")
        set("input-cursor", "no")
        set("force-window", "no")
        set("keep-open", "yes")
        set("idle", "yes")
        set("save-position-on-quit", "no")
        set("resume-playback", "no")
        set("stop-playback-on-init-failure", "no")
        set("force-seekable", "yes")
        set("volume-max", MAX_VOLUME_PERCENT.toInt().toString())
        // The app's decoder setting, when it is not the default.
        when (options.decoderPriority) {
            0 -> set("vd-lavc-software-fallback", "no")
            2 -> {
                set("hwdec", "no")
                set("vd-lavc-software-fallback", "yes")
            }
        }
        // libmpv's config=no leaves it no cache directory, which turns the
        // shader cache off; keep compiled shaders with the app's cache unless
        // the config chose a place.
        if (mpv.string("gpu-shader-cache-dir").isNullOrEmpty()) {
            set("gpu-shader-cache-dir", DesktopStorage.cacheDir.resolve("mpv-shaders").toString())
        }
        // This playback.
        if (options.headerLines.isNotEmpty()) {
            set(
                "http-header-fields",
                options.headerLines.joinToString(",") { it.replace("\\", "\\\\").replace(",", "\\,") },
            )
        }
        // ClearKey keys; never logged.
        if (options.lavfOptions.isNotEmpty()) set("demuxer-lavf-o", options.lavfOptions)
        if (options.initialPositionMs > 0) {
            set("start", "%.3f".format(java.util.Locale.ROOT, options.initialPositionMs / 1000.0))
        } else if (options.initialProgressFraction > 0f) {
            set("start", "%.4f%%".format(java.util.Locale.ROOT, options.initialProgressFraction * 100.0))
        }
        set("pause", if (options.playWhenReady) "no" else "yes")
    }

    private var lastStatusPush = 0L
    private var filesStarted = 0

    private fun drainEvents() {
        while (running) {
            val now = System.nanoTime()
            if (now - lastStatusPush >= STATUS_INTERVAL_NANOS) {
                lastStatusPush = now
                runCatching { pushStatus() }
            }
            when (val event = mpv.waitEvent(EVENT_WAIT_SECONDS)) {
                Mpv.Event.None, Mpv.Event.Other, Mpv.Event.FileLoaded -> Unit
                is Mpv.Event.PropertyChange -> when (event.id) {
                    OBSERVE_SUB_CODEC -> syncSubtitleOverride()
                    OBSERVE_COLOR -> video.colorInputsChanged()
                }
                Mpv.Event.Shutdown -> running = false
                Mpv.Event.StartFile -> {
                    ended = false
                    firstFrameShown = false
                    // The first file's START_FILE can be read after its first
                    // frame is already up; only a later file starts over.
                    if (++filesStarted > 1) video.resetFirstFrame()
                }
                Mpv.Event.PlaybackRestart -> firstFrameShown = true
                is Mpv.Event.EndFile -> {
                    if (event.reason == Mpv.END_FILE_EOF) ended = true
                    if (event.reason == Mpv.END_FILE_ERROR) {
                        events.onPlayerEvent(if (audioErrorSeen) "mpvEndFileAudioError" else "mpvEndFileError", event.error.toDouble())
                    }
                }
                is Mpv.Event.Log -> {
                    if (event.level <= Mpv.LOG_ERROR && (event.prefix.startsWith("ad") || event.prefix.startsWith("ao"))) {
                        val text = event.text.lowercase()
                        if ("audio decoder" in text || "audio output" in text) audioErrorSeen = true
                    }
                    events.onPlayerLog(event.prefix, event.level, event.text)
                }
            }
        }
    }

    /** Playback state for the page, as every desktop bridge sends it. */
    private fun pushStatus() {
        val page = controls ?: return
        val duration = mpv.double("duration") ?: 0.0
        val position = mpv.double("time-pos") ?: 0.0
        val buffered = maxOf(mpv.double("demuxer-cache-time") ?: 0.0, position, 0.0)
        val volume = ((mpv.double("volume") ?: 0.0) / 100.0).coerceIn(0.0, MAX_VOLUME_PERCENT / 100.0)
        val script = "window.playerUpdate&&window.playerUpdate({" +
            "duration:${fmt(duration)},position:${fmt(position)},bufferedPosition:${fmt(buffered)}," +
            "volumeLevel:${fmt(volume)},paused:${isPaused()},loading:${isLoading()}," +
            "audioTracks:${tracksJson("audio")},subtitleTracks:${tracksJson("sub")}})"
        page.update(script)
    }

    private fun fmt(v: Double) = "%.3f".format(java.util.Locale.ROOT, v)

    /** A message from the page: a few are the bridge's own, as on macOS; the rest go to the controller. */
    private fun onPageMessage(type: String, value: Double) {
        when (type) {
            "controlsReady" -> lastStatusPush = 0L
            "selectSubtitleTrack" -> {
                selectTrack("sid", Math.round(value).toInt())
                lastStatusPush = 0L
            }
            "setPlaybackState", "setPlaybackStateQuiet" -> {
                val play = value >= 0.5
                if (play && isEnded()) seekTo(0)
                setPaused(!play)
                events.onPlayerEvent(type, if (play) 1.0 else 0.0)
            }
            // Moving and resizing the window belong to the compositor here.
            "dragWindow", "resizeWindow" -> Unit
            else -> events.onPlayerEvent(type, value)
        }
    }

    // -- The bridge contract. ---------------------------------------------------

    fun requestFocus() {
        controls?.focus(true)
    }

    fun updateControls(json: String) {
        controls?.updateControls(json)
    }

    fun setPaused(paused: Boolean) {
        mpv.setFlag("pause", paused)
    }

    fun seekTo(positionMs: Long) {
        mpv.command("seek", seconds(positionMs), "absolute")
        ended = false
    }

    // Exact: mpv keeps relative seeks on keyframes, which can overshoot by a GOP.
    fun seekBy(offsetMs: Long) {
        mpv.command("seek", seconds(offsetMs), "relative+exact")
        ended = false
    }

    fun setSpeed(speed: Float) {
        mpv.setDouble("speed", speed.toDouble())
    }

    fun setVolume(level: Float) {
        mpv.setDouble("volume", (level * 100.0).coerceIn(0.0, MAX_VOLUME_PERCENT))
    }

    fun adjustVolume(delta: Float) {
        val current = mpv.double("volume") ?: return
        mpv.setDouble("volume", (current + delta * 100.0).coerceIn(0.0, MAX_VOLUME_PERCENT))
    }

    fun volume(): Float = ((mpv.double("volume") ?: 0.0) / 100.0).toFloat()

    /** 0 fit, 1 fill, 2 zoom, 3 stretch. */
    fun setResizeMode(mode: Int) {
        val (keepAspect, panscan) = when (mode) {
            3 -> "no" to "0.0"
            1, 2 -> "yes" to "1.0"
            else -> "yes" to "0.0"
        }
        mpv.set("keepaspect", keepAspect)
        mpv.set("panscan", panscan)
        mpv.set("video-unscaled", "no")
    }

    fun durationMs(): Long = ((mpv.double("duration") ?: 0.0) * 1000).toLong()
    fun positionMs(): Long = ((mpv.double("time-pos") ?: 0.0) * 1000).toLong()

    fun bufferedPositionMs(): Long {
        val position = mpv.double("time-pos") ?: 0.0
        val cache = mpv.double("demuxer-cache-time") ?: 0.0
        return (maxOf(cache, position) * 1000).toLong()
    }

    /**
     * Loading through the whole open, until the first frame is shown, so the
     * app's opening overlay outlives mpv's flag flicker during open and the
     * resume seek; after that, while mpv waits for data.
     */
    fun isLoading(): Boolean {
        if (!firstFrameShown) return true
        val paused = mpv.flag("pause") == true
        val eof = mpv.flag("eof-reached") == true
        val idle = mpv.flag("core-idle") == true
        val buffering = mpv.flag("paused-for-cache") == true
        val fileReady = (mpv.double("duration") ?: 0.0) > 0.0 || (mpv.long("track-list/count") ?: 0L) > 0L
        return !fileReady || (idle && !paused && !eof) || buffering
    }

    // keep-open pauses at the end instead of unloading, so eof-reached is what flips.
    fun isEnded(): Boolean = mpv.flag("eof-reached") == true || ended
    fun isPaused(): Boolean = mpv.flag("pause") == true
    fun speed(): Float = (mpv.double("speed") ?: 1.0).toFloat()

    fun tracksJson(type: String): String = MpvTracks.json(mpv, type)
    fun stringProperty(name: String): String = mpv.string(name).orEmpty()

    fun selectTrack(property: String, id: Int) {
        if (id < 0) mpv.set(property, "no") else mpv.setLong(property, id.toLong())
    }

    fun setAudioLanguages(languages: String) {
        mpv.set("alang", languages)
        mpv.set("aid", "auto")
    }

    fun addSubtitleUrl(url: String) {
        mpv.command("sub-add", url, "select")
    }

    fun clearExternalSubtitles(select: Int?) {
        mpv.command("sub-remove")
        select?.let { selectTrack("sid", it) }
    }

    fun setSubtitleVisible(visible: Boolean) {
        mpv.set("sub-visibility", if (visible) "yes" else "no")
    }

    fun setSubtitleDelayMs(delayMs: Int) {
        mpv.setDouble("sub-delay", delayMs / 1000.0)
    }

    fun applySubtitleStyle(
        textColor: String, backgroundColor: String, outlineColor: String, outlineSize: Float,
        bold: Boolean, fontSize: Float, subPos: Int, useLibass: Boolean, stripSdh: Boolean,
    ) {
        val size = fontSize.toDouble().coerceIn(18.0, 120.0)
        subtitleStyle = SubtitleStyle(useLibass, bold, size, subPos.coerceIn(0, 150))
        syncSubtitleOverride(force = true)
        mpv.set("sub-color", textColor)
        mpv.set("sub-border-color", outlineColor)
        val background = backgroundColor.ifEmpty { "#00000000" }
        mpv.set("sub-back-color", background)
        mpv.set("sub-border-style", if (background.startsWith("#00")) "outline-and-shadow" else "background-box")
        mpv.set("sub-border-size", outlineSize.toString())
        mpv.set("sub-bold", if (bold) "yes" else "no")
        mpv.setDouble("sub-font-size", size)
        // Strip captions written for deaf and hard-of-hearing viewers.
        mpv.set("sub-filter-sdh", if (stripSdh) "yes" else "no")
        mpv.set("sub-filter-sdh-harder", if (stripSdh) "yes" else "no")
    }

    fun setSubtitleAppearance(font: String, fontsDir: String, shadowColor: String, shadowOffset: Float, shadowBlur: Float) {
        if (fontsDir.isNotEmpty()) mpv.set("sub-fonts-dir", fontsDir)
        mpv.set("sub-font", font)
        mpv.set("sub-shadow-color", shadowColor)
        mpv.set("sub-shadow-offset", shadowOffset.toString())
        mpv.set("sub-blur", shadowBlur.toString())
    }

    private data class SubtitleStyle(val useLibass: Boolean, val bold: Boolean, val fontSize: Double, val position: Int)
    private data class AppliedOverride(val assOverride: String, val styleOverride: String, val scale: Double, val position: Int)
    @Volatile private var subtitleStyle: SubtitleStyle? = null
    private var appliedOverride: AppliedOverride? = null

    /**
     * How the user's subtitle style meets an ASS/SSA track's own: forced over
     * it when libass styling is off, otherwise scaled to the chosen size.
     * Re-run when the subtitle track's codec changes.
     */
    @Synchronized
    private fun syncSubtitleOverride(force: Boolean = false) {
        val style = subtitleStyle ?: return
        val codec = mpv.string("current-tracks/sub/codec").orEmpty().lowercase()
        val isAss = codec == "ass" || codec == "ssa"
        val assScale = style.fontSize / DEFAULT_SUBTITLE_SIZE
        val assOverride = when {
            !isAss -> "no"
            !style.useLibass -> "force"
            kotlin.math.abs(assScale - 1.0) <= 0.001 -> "no"
            else -> "scale"
        }
        val wanted = AppliedOverride(
            assOverride = assOverride,
            styleOverride = if (assOverride == "force") (if (style.bold) "Bold=1" else "Bold=0") else "",
            scale = if (assOverride == "scale") assScale else 1.0,
            position = if (assOverride == "scale") 100 else style.position,
        )
        val applied = appliedOverride.takeUnless { force }
        if (applied?.assOverride != wanted.assOverride) mpv.set("sub-ass-override", wanted.assOverride)
        if (applied?.assOverride != wanted.assOverride || applied?.styleOverride != wanted.styleOverride) {
            if (wanted.styleOverride.isEmpty()) {
                mpv.command("change-list", "sub-ass-style-overrides", "clr", "")
            } else {
                mpv.command("change-list", "sub-ass-style-overrides", "set", wanted.styleOverride)
            }
        }
        if (applied?.scale != wanted.scale) mpv.setDouble("sub-scale", wanted.scale)
        if (applied?.position != wanted.position) mpv.set("sub-pos", wanted.position.toString())
        appliedOverride = wanted
    }

    private var closed = false

    /** Idempotent: the controller's dispose and the host's exit may both get here. */
    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        running = false
        slot.listen(null)
        controls?.close()
        video.close()
        mpv.wakeup()
        eventThread.join(2000)
        mpv.close()
    }

    private fun seconds(ms: Long) = "%.3f".format(java.util.Locale.ROOT, ms / 1000.0)

    // Last, after every property: the thread started here uses them.
    init {
        // A player that fails to come up leaves nothing behind: the bridge
        // never learns of it, so nothing else would close it.
        var createdVideo: VideoOutput? = null
        var createdControls: ControlsPage? = null
        try {
            configure()
            mpv.requestLogMessages("info")
            mpv.initialize()
            mpv.observe(OBSERVE_SUB_CODEC, "current-tracks/sub/codec", Mpv.FORMAT_STRING)
            // What the video's colour depends on: the user's target options (profiles change them) and the video.
            for (name in VideoOutput.COLOR_INPUTS) mpv.observe(OBSERVE_COLOR, name, Mpv.FORMAT_STRING)
            val host = slot.acquireHost()
            createdVideo = try {
                VideoOutput(mpv, host)
            } catch (e: Throwable) {
                host.releaseVideo()
                throw e
            }
            createdControls = ControlsPage.open(options.controlsPageUrl, host.surface, ::onPageMessage)
            if (createdControls == null) log.w { "no player controls: video only" }
            video = createdVideo
            controls = createdControls
            slot.listen { bounds ->
                video.place(bounds)
                controls?.place(bounds)
            }
            eventThread = Thread(::drainEvents, "nuvio-wayland-mpv-events").apply {
                isDaemon = true
                start()
            }
            val result = mpv.command("loadfile", options.sourceUrl)
            check(result >= 0) { "mpv loadfile failed: $result" }
        } catch (e: Throwable) {
            running = false
            slot.listen(null)
            createdControls?.close()
            createdVideo?.close()
            mpv.wakeup()
            mpv.close()
            throw e
        }
    }

    companion object {
        private const val MAX_VOLUME_PERCENT = 200.0
        private const val EVENT_WAIT_SECONDS = 0.1
        private const val STATUS_INTERVAL_NANOS = 200_000_000L
        private const val OBSERVE_SUB_CODEC = 1L
        private const val OBSERVE_COLOR = 2L
        // libass's reference size: a style at this size is used unscaled.
        private const val DEFAULT_SUBTITLE_SIZE = 54.0

        fun create(options: Options, events: NativePlayerEventSink): WaylandPlayer {
            val slot = WaylandPlayerSlots.byId(options.slotId) ?: error("no player slot ${options.slotId}")
            return WaylandPlayer(options, events, slot)
        }
    }
}
