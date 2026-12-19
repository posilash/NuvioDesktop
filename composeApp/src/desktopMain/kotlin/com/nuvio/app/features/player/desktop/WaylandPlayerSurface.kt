package com.nuvio.app.features.player.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import com.nuvio.app.features.autosync.AutoSyncMpvCoordinator
import com.nuvio.app.features.autosync.DesktopAutoSyncMpvPlatform
import com.nuvio.app.features.player.AudioTrack
import com.nuvio.app.core.ui.AppPresenceState
import com.nuvio.app.core.ui.PresenceSnapshot
import com.nuvio.app.features.player.LinuxMediaCommand
import com.nuvio.app.features.player.LinuxMprisPlayer
import com.nuvio.app.features.player.clearKeyLavfOptions
import kotlinx.coroutines.launch
import com.nuvio.app.features.player.sanitizePlaybackHeaders
import com.nuvio.app.features.player.PlayerChapter
import com.nuvio.app.features.player.PlayerMediaInfo
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.player.mpvMediaInfo
import com.nuvio.app.features.player.PlayerEngineController
import com.nuvio.app.features.player.PlayerPlaybackSnapshot
import com.nuvio.app.features.player.PlayerResizeMode
import com.nuvio.app.features.player.SubtitleFontResolver
import com.nuvio.app.features.player.SubtitleStyleState
import com.nuvio.app.features.player.SubtitleTrack
import com.nuvio.app.features.player.findPreferredAudioTrackIndex
import kotlinx.coroutines.delay

/**
 * Player surface for hosts that render video themselves, underneath Compose.
 *
 * Draws no video. The host composites the actual frames beneath the scene at
 * its own cadence; this composable reports where the video belongs, punches
 * the transparent hole it shows through, drives playback through
 * [WaylandVideoBridge], and reports state back to the player UI. With no
 * component to embed there is no `SwingPanel`, and therefore no AWT.
 */
@Composable
internal fun WaylandPlayerSurface(
    sourceUrl: String,
    sourceAudioUrl: String?,
    sourceHeaders: Map<String, String>,
    externalSubtitles: List<com.nuvio.app.features.streams.StreamSubtitle>,
    clearKeys: String?,
    modifier: Modifier,
    playWhenReady: Boolean,
    resizeMode: PlayerResizeMode,
    initialPositionMs: Long,
    initialPositionRequestKey: String?,
    playerControlsState: com.nuvio.app.features.player.PlayerControlsState,
    onPlayerControlsAction: (com.nuvio.app.features.player.PlayerControlsAction) -> Boolean,
    onPlayerControlsEvent: (String, Double) -> Boolean,
    onPlayerControlsScrubChange: (Long) -> Boolean,
    onPlayerControlsScrubFinished: (Long) -> Boolean,
    onInitialPositionHandled: (key: String, handled: Boolean) -> Unit,
    onControllerReady: (PlayerEngineController) -> Unit,
    onSnapshot: (PlayerPlaybackSnapshot) -> Unit,
    onError: (String?) -> Unit,
) {
    val bridge = WaylandVideoBridge.delegate
    if (bridge == null) {
        // Should not happen: PlatformPlayerSurface only routes here when a
        // delegate is installed. Fail loudly rather than showing a black box.
        LaunchedEffect(Unit) { onError("No Wayland video host is installed") }
        return
    }

    // The party panel's local profile picture is encoded off-thread
    // (WebviewImages); when it lands the controls are pushed again with it.
    var imagesReady by remember { mutableIntStateOf(0) }
    val onImageReady: () -> Unit = { imagesReady++ }

    // AutoSync of external subtitles, wired as stock's NativePlayerSurface
    // does: it wraps the controller, with the audio-sampling fallback built
    // on this bridge rather than stock's native controller.
    val latestExternalSubtitles = rememberUpdatedState(externalSubtitles)
    val autoSyncScope = rememberCoroutineScope()
    val playbackHeaders = remember(sourceHeaders) { sanitizePlaybackHeaders(sourceHeaders) }
    val controller = remember(bridge) { WaylandPlayerController(bridge) }
    val autoSyncCoordinator = remember(sourceUrl, playbackHeaders, autoSyncScope) {
        val subtitleHeaders: (String) -> Map<String, String> = { subtitleUrl ->
            latestExternalSubtitles.value.firstOrNull { it.url == subtitleUrl }?.headers.orEmpty()
        }
        AutoSyncMpvCoordinator(
            scope = autoSyncScope,
            sourceUrl = sourceUrl,
            sourceHeaders = playbackHeaders,
            getSubtitleHeaders = subtitleHeaders,
            getPreferredLanguage = { PlayerSettingsRepository.uiState.value.preferredSubtitleLanguage },
            platform = DesktopAutoSyncMpvPlatform,
            audioFallbackFactory = {
                createWaylandAudioSyncFallback(
                    scope = autoSyncScope,
                    bridge = bridge,
                    controller = controller,
                    sourceUrl = sourceUrl,
                    sourceHeaders = playbackHeaders,
                    getSubtitleHeaders = subtitleHeaders,
                )
            },
        )
    }
    DisposableEffect(autoSyncCoordinator) {
        onDispose { autoSyncCoordinator.dispose() }
    }
    val controlsState = playerControlsState

    // Stock's full chain (handlePlayerEvent): the raw event first, then the
    // PlayerControlsAction mapping, then the engine-level fallback. Routing
    // only the first leg silently dropped every action-mapped button on the
    // chrome (play/pause, skip, panes...).
    val dispatchControlsEvent: (String, Double) -> Unit = { type, value ->
        if (!onPlayerControlsEvent(type, value)) {
            val action = type.toPlayerControlsAction()
            if (action != null && !onPlayerControlsAction(action)) {
                handleWaylandFallbackAction(action, bridge)
            }
        }
    }

    // Media keys and headset buttons over MPRIS, as stock's NativePlayerSurface
    // does: commands arrive on the D-Bus thread and run on the UI thread.
    val mprisPlayer = remember {
        LinuxMprisPlayer(onCommand = { command ->
            autoSyncScope.launch {
                val paused = !bridge.snapshot().isPlaying
                val play = when (command) {
                    LinuxMediaCommand.Play -> true
                    LinuxMediaCommand.Pause, LinuxMediaCommand.Stop -> false
                    LinuxMediaCommand.PlayPause -> null
                }
                if (play == null || play == paused) dispatchControlsEvent("keyboardToggle", 0.0)
            }
        })
    }
    DisposableEffect(mprisPlayer) {
        mprisPlayer.start()
        onDispose { mprisPlayer.close() }
    }
    LaunchedEffect(mprisPlayer) {
        AppPresenceState.current.collect { snapshot ->
            val player = snapshot as? PresenceSnapshot.Player
            mprisPlayer.setMetadata(player?.title, player?.episodeLabel, player?.posterUrl)
        }
    }
    // Read here, in the composable body, so the commit-phase effect below can
    // hand the chrome this session's state in the same breath as open().
    val fullscreenNow = com.nuvio.app.core.ui.isFullscreenActionActive()

    DisposableEffect(sourceUrl, clearKeys) {
        // ClearKey keys for FFmpeg's demuxers, as stock passes them; cleared
        // for a clear stream so the last file's keys do not linger.
        bridge.setProperty("demuxer-lavf-o", clearKeys?.let(::clearKeyLavfOptions).orEmpty())
        WaylandVideoLog.log("surface: open url=$sourceUrl playWhenReady=$playWhenReady pos=$initialPositionMs")
        bridge.open(
            url = sourceUrl,
            headers = sourceHeaders.map { (k, v) -> "$k: $v" },
            startPositionMs = initialPositionMs,
            playWhenReady = playWhenReady,
            audioUrl = sourceAudioUrl,
            subtitles = externalSubtitles.map {
                WaylandVideoBridge.ExternalSubtitle(
                    url = it.url,
                    language = it.language,
                    title = it.name,
                )
            },
        )
        // Straight after open, in the same commit: the host's chrome cannot
        // show anything until it has this session's state, so every hop
        // between the two is time the player spends black. The structural
        // effect below re-pushes the identical payload a dispatch later,
        // which is a no-op for the page but keeps the dedup honest.
        if (WaylandVideoBridge.webChromeActive) {
            bridge.pushControlsJson(controlsState.withVolume(bridge).toControlsJson(fullscreenNow, onImageReady))
        }
        // The runtime tracks whether the resume position was actually applied
        // and re-requests it until told. open() passed it to mpv above.
        if (initialPositionRequestKey != null) {
            onInitialPositionHandled(initialPositionRequestKey, initialPositionMs > 0)
        }
        onDispose {
            WaylandVideoLog.log("surface: disposed")
            bridge.stop()
        }
    }

    val readyController = remember(controller, autoSyncCoordinator) {
        // setSubtitleUri replaces the external subtitles, so the retimed copy takes the original's place.
        autoSyncCoordinator.wrap(controller) { _, path -> controller.setSubtitleUri(path) }
    }
    LaunchedEffect(sourceUrl) {
        // Deliberately asynchronous, not in the DisposableEffect above: the
        // player runtime resets its controller from a source-keyed
        // LaunchedEffect, written for the stock surface whose controller
        // arrives only after native init. A controller handed over
        // synchronously in the commit phase lands *before* that reset and is
        // silently wiped -- keys and controls then no-op against a null
        // controller while playback runs fine. Runtime effects launch first
        // (they compose first), so delivering from a coroutine here orders
        // this after the reset.
        onControllerReady(readyController)
        var lastError: String? = null
        var lastPushed: PlayerPlaybackSnapshot? = null
        while (true) {
            val s = bridge.snapshot() // pure cache reads; never touches the core
            // Seek-hold: right after a seek, mpv still reports the old
            // position for a few hundred ms, which made the seek bar bounce
            // back before jumping to the target. Report the target until
            // playback catches up (or the hold times out).
            val seekTarget = controller.pendingSeekTargetMs
            val position = if (
                seekTarget >= 0 &&
                System.nanoTime() - controller.pendingSeekAtNs < 1_500_000_000L &&
                kotlin.math.abs(s.positionMs - seekTarget) > 800
            ) {
                seekTarget
            } else {
                if (seekTarget >= 0) controller.clearPendingSeek()
                s.positionMs
            }
            // Quantize what recomposition can see: with the chrome hidden,
            // sub-second position ticks still recomposed the whole player
            // screen 10x/s, and at ~20ms a scene render that is most of the
            // measured judder. Whole seconds recompose once per second; every
            // state the UI shows survives unchanged.
            val snapshot = PlayerPlaybackSnapshot(
                isLoading = s.isBuffering,
                isPlaying = s.isPlaying,
                isEnded = s.hasEnded,
                durationMs = s.durationMs,
                positionMs = (position / 1000) * 1000,
                bufferedPositionMs = (s.bufferedMs / 1000) * 1000,
                playbackSpeed = s.playbackSpeed,
                volumeLevel = s.volumeLevel,
            )
            controller.syncSubtitleTrackOverride()
            if (snapshot != lastPushed) {
                lastPushed = snapshot
                onSnapshot(snapshot)
                mprisPlayer.setPlaying(snapshot.isPlaying)
            }
            if (s.error != null && s.error != lastError) {
                lastError = s.error
                onError(s.error)
            }
            delay(POLL_INTERVAL_MS)
        }
    }

    LaunchedEffect(resizeMode) {
        bridge.setResizeMode(resizeMode)
    }

    // The chrome's play/pause flows through shouldPlay -> playWhenReady, not
    // through a controller call -- same as stock, which drives the engine
    // from exactly this effect.
    //
    // Gated like upstream's `if (!sourceAvailable) return@LaunchedEffect`:
    // the runtime computes playWhenReady as `shouldPlay && currentSource !=
    // null`, so it also goes false while a source is being switched, with
    // the surface still composed against the retained one. Acting on that
    // paused the new file the moment it opened ("sometimes the video starts
    // paused"). Only the first composition for a given source is skipped;
    // real pause/play transitions after it still apply.
    LaunchedEffect(sourceUrl, playWhenReady) {
        // A false here can mean "user paused" OR "source momentarily
        // unavailable", because the runtime computes playWhenReady as
        // `shouldPlay && currentSource != null`. Upstream keeps those
        // separate and returns early when the source is not available; the
        // equivalent state here is the host still opening the file, and
        // acting on it paused the stream ~200ms after it started.
        if (!playWhenReady && bridge.isOpening()) return@LaunchedEffect
        if (playWhenReady) bridge.play() else bridge.pause()
    }

    if (WaylandVideoBridge.webChromeActive) {
        // Stock chrome mode: the page draws the controls; this side feeds it
        // state and routes its events with exactly the stock controller's
        // table (NativePlayerController.handlePlayerEvent).
        val isFullscreen = com.nuvio.app.core.ui.isFullscreenActionActive()
        // Push only on STRUCTURAL changes, exactly like stock's
        // NativeControlsStructureKey dedup: position/duration/loading tick
        // through playerUpdate instead. Re-pushing the whole controls JSON on
        // every position tick made the page rebuild its DOM once a second --
        // visible as flicker whenever the sources/episodes panes were open.
        // Stock order (NativePlayerController.updateControls): fill the level
        // first, then key off the filled state. Nothing in common code ever
        // sets volumeLevel -- it is the platform's to report -- so keying off
        // the raw state means the key never moves when the volume does, and
        // the page keeps whatever number it was first told.
        val stateWithVolume = controlsState.withVolume(bridge)
        val structureKey = stateWithVolume.nativeControlsStructureKey()
        LaunchedEffect(structureKey, isFullscreen, imagesReady) {
            bridge.pushControlsJson(stateWithVolume.toControlsJson(isFullscreen, onImageReady))
        }
        DisposableEffect(Unit) {
            WaylandVideoBridge.onChromeEvent = { type, value ->
                when (type) {
                    "scrubChange" -> {
                        if (!onPlayerControlsScrubChange(value.toLong())) Unit
                    }
                    "scrubFinish" -> {
                        if (!onPlayerControlsScrubFinished(value.toLong())) {
                            bridge.seekTo(value.toLong())
                        }
                    }
                    "toggleFullscreen" -> com.nuvio.app.core.ui.toggleFullscreenAction()
                    // Hold-to-speed, unless the runtime claims it (a watch
                    // party syncs the speed), as in stock's controller.
                    "setPlaybackSpeed" -> {
                        if (!onPlayerControlsEvent(type, value)) bridge.setSpeed(value.toFloat())
                    }
                    // The chrome sends a level, not a percentage: 1.0 is 100% and
                    // the boosted half of the slider runs to 2.0.
                    "volumeChange" ->
                        bridge.setVolumeFraction(value.toFloat().coerceDesktopPlayerVolumeLevel())
                    "volumeChangeTemporary" ->
                        bridge.setVolumeFraction(value.toFloat().coerceDesktopPlayerVolumeLevel())
                    else -> dispatchControlsEvent(type, value)
                }
            }
            onDispose { WaylandVideoBridge.onChromeEvent = null }
        }
    }

    Canvas(
        modifier
            .fillMaxSize()
            // The video is composited by the host, underneath the scene; the
            // draw below only punches the transparent hole it shows through.
            // Layout is what knows where that hole is. Input deliberately
            // lives at the screen level (PlayerScreenDesktopInput): gesture
            // overlays cover this node, so nothing pointed here would arrive.
            .onGloballyPositioned { coordinates ->
                val bounds = coordinates.boundsInWindow()
                bridge.setVideoRect(bounds.left, bounds.top, bounds.width, bounds.height)
            },
    ) {
        if (WaylandVideoLog.enabled) WaylandVideoLog.noteDraw(size.width, size.height)
        drawIntoCanvas { canvas ->
            bridge.drawVideo(canvas.nativeCanvas, size.width, size.height)
        }
    }
}

private const val POLL_INTERVAL_MS = 100L

private class WaylandPlayerController(
    private val bridge: WaylandVideoBridge.Delegate,
) : PlayerEngineController {

    // Seek-hold state, read by the surface's snapshot loop; see there.
    @Volatile var pendingSeekTargetMs: Long = -1L
        private set
    @Volatile var pendingSeekAtNs: Long = 0L
        private set

    fun clearPendingSeek() { pendingSeekTargetMs = -1L }

    override fun play() = bridge.play()
    override fun pause() = bridge.pause()
    override fun seekTo(positionMs: Long) {
        pendingSeekTargetMs = positionMs
        pendingSeekAtNs = System.nanoTime()
        bridge.seekTo(positionMs)
    }
    override fun seekBy(offsetMs: Long) = bridge.seekBy(offsetMs)
    override fun setPlaybackSpeed(speed: Float) = bridge.setSpeed(speed)
    override fun setMuted(muted: Boolean) = bridge.setMuted(muted)

    // Stock's adjustFallbackVolume: a step on the chrome's 0..2 level scale.
    override fun adjustVolumeBy(deltaFraction: Float): Boolean {
        val current = bridge.snapshot().volumeLevel ?: 1f
        bridge.setVolumeFraction((current + deltaFraction).coerceDesktopPlayerVolumeLevel())
        return true
    }

    override fun retry() {
        // mpv recovers from transient stream errors on its own; a seek to the
        // current position is the cheapest nudge that forces a re-read.
        bridge.seekBy(0)
    }

    override fun getAudioTracks(): List<AudioTrack> = bridge.audioTracks()
    override fun getSubtitleTracks(): List<SubtitleTrack> = bridge.subtitleTracks()

    // Position -> mpv id resolution, exactly as the stock controller does it
    // (resolveTrackId): the UI's index is a list position; only a resolved id
    // reaches mpv, and a stale or unknown position is a no-op rather than a
    // deselection. Negative still means "off", passed straight through.
    override fun selectAudioTrack(index: Int) {
        if (index < 0) return bridge.selectAudioTrack(-1)
        val id = bridge.audioTracks().getOrNull(index)?.id?.toIntOrNull() ?: return
        bridge.selectAudioTrack(id)
    }

    // Same as the stock controller: mpv gets the languages too, so its own
    // pick covers untagged tracks; then the first preference any track
    // satisfies wins, by exact language or a regional variant of it.
    override fun applyAudioLanguagePreferences(languages: List<String>) {
        bridge.setProperty("alang", languages.joinToString(","))
        bridge.setProperty("aid", "auto")
        val index = findPreferredAudioTrackIndex(getAudioTracks(), languages)
        if (index >= 0) selectAudioTrack(index)
    }

    override fun selectSubtitleTrack(index: Int) {
        if (index < 0) return bridge.selectSubtitleTrack(-1)
        val id = bridge.subtitleTracks().getOrNull(index)?.id?.toIntOrNull() ?: return
        bridge.selectSubtitleTrack(id)
    }

    override fun setSubtitleUri(url: String) = bridge.setSubtitleUrl(url)
    override fun clearExternalSubtitle() = bridge.clearExternalSubtitles()
    override fun clearExternalSubtitleAndSelect(trackIndex: Int) {
        bridge.clearExternalSubtitles()
        selectSubtitleTrack(trackIndex)
    }

    // The same properties stock's Linux bridge sets (applySubtitleStyle and
    // setSubtitleAppearance in player_bridge.cpp). They override the user's
    // mpv.conf styling whenever the style panel applies.
    override fun applySubtitleStyle(style: SubtitleStyleState, useLibass: Boolean) {
        val shadow = style.toMpvSubtitleShadow()
        val background = style.backgroundColor.toMpvColorString()
        bridge.setProperty("sub-color", style.textColor.toMpvColorString())
        bridge.setProperty("sub-border-color", shadow.outlineColor)
        bridge.setProperty("sub-back-color", background)
        bridge.setProperty(
            "sub-border-style",
            if (background.startsWith("#00")) "outline-and-shadow" else "background-box",
        )
        bridge.setProperty("sub-border-size", shadow.outlineSize.toString())
        bridge.setProperty("sub-bold", if (style.bold) "yes" else "no")
        bridge.setProperty("sub-font-size", style.toMpvSubtitleFontSize().toString())
        bridge.setProperty("sub-filter-sdh", if (style.stripSdh) "yes" else "no")
        bridge.setProperty("sub-filter-sdh-harder", if (style.stripSdh) "yes" else "no")
        val fontsDir = SubtitleFontResolver.fontsDir()
        if (fontsDir.isNotEmpty()) bridge.setProperty("sub-fonts-dir", fontsDir)
        bridge.setProperty("sub-font", SubtitleFontResolver.mpvFontName(style.appearance.fontId))
        bridge.setProperty("sub-shadow-color", shadow.color)
        bridge.setProperty("sub-shadow-offset", shadow.offset.toString())
        bridge.setProperty("sub-blur", shadow.blur.toString())
        appliedStyle = AppliedSubtitleStyle(
            useLibass = useLibass,
            bold = style.bold,
            fontSize = style.toMpvSubtitleFontSize(),
            position = style.toMpvSubtitlePosition(),
        )
        trackOverride = null
        syncSubtitleTrackOverride()
    }

    private data class AppliedSubtitleStyle(
        val useLibass: Boolean,
        val bold: Boolean,
        val fontSize: Float,
        val position: Int,
    )

    private data class TrackOverride(
        val assOverride: String,
        val styleOverride: String,
        val scale: Double,
        val position: Int,
    )

    @Volatile private var appliedStyle: AppliedSubtitleStyle? = null
    @Volatile private var trackOverride: TrackOverride? = null

    /**
     * Stock's syncLinuxSubtitleTrackOverride: text subtitles take the app's
     * position and size; ASS keeps its own styling, scaled to the app's size,
     * or is forced to the app's style when libass rendering is off. Depends
     * on the selected track's codec, so it runs from the snapshot loop and
     * only writes what changed.
     */
    fun syncSubtitleTrackOverride() {
        val style = appliedStyle ?: return
        val codec = bridge.cachedProperty("current-tracks/sub/codec")?.lowercase().orEmpty()
        val isAss = codec == "ass" || codec == "ssa"
        val assScale = style.fontSize / 54.0
        val assOverride = when {
            !isAss -> "no"
            !style.useLibass -> "force"
            kotlin.math.abs(assScale - 1.0) <= 0.001 -> "no"
            else -> "scale"
        }
        val wanted = TrackOverride(
            assOverride = assOverride,
            styleOverride = if (assOverride == "force") (if (style.bold) "Bold=1" else "Bold=0") else "",
            scale = if (assOverride == "scale") assScale else 1.0,
            position = if (assOverride == "scale") 100 else style.position,
        )
        val applied = trackOverride
        if (applied == wanted) return
        if (applied?.assOverride != wanted.assOverride) bridge.setProperty("sub-ass-override", wanted.assOverride)
        if (applied?.styleOverride != wanted.styleOverride) {
            bridge.setProperty("sub-ass-style-overrides", wanted.styleOverride)
        }
        if (applied?.scale != wanted.scale) bridge.setProperty("sub-scale", wanted.scale.toString())
        if (applied?.position != wanted.position) bridge.setProperty("sub-pos", wanted.position.toString())
        trackOverride = wanted
    }

    override fun setSubtitleDelayMs(delayMs: Int) = bridge.setSubtitleDelayMs(delayMs)

    // Stock reloads the stream with audio disabled; here the core kept the
    // video when the audio track failed (stop-playback-on-init-failure=no),
    // so turning audio off is enough.
    override fun playWithoutAudio() = bridge.selectAudioTrack(-1)

    override fun setSubtitleVisible(visible: Boolean) =
        bridge.setProperty("sub-visibility", if (visible) "yes" else "no")

    override suspend fun getChapters(): List<PlayerChapter> {
        if (!PlayerSettingsRepository.uiState.value.androidExoChaptersEnabled) return emptyList()
        val count = bridge.property("chapter-list/count")?.toIntOrNull() ?: return emptyList()
        return (0 until count).mapNotNull { index ->
            val seconds = bridge.property("chapter-list/$index/time")?.toDoubleOrNull() ?: return@mapNotNull null
            PlayerChapter(
                startMs = (seconds * 1000.0).toLong(),
                title = bridge.property("chapter-list/$index/title")?.takeIf { it.isNotBlank() },
            )
        }
    }

    override suspend fun getMediaInfo(): PlayerMediaInfo =
        mpvMediaInfo { name -> bridge.property(name)?.takeIf { it.isNotBlank() } }
}

/** Stock's null-volume fill, against the Wayland bridge instead of the handle. */
private fun com.nuvio.app.features.player.PlayerControlsState.withVolume(
    bridge: WaylandVideoBridge.Delegate,
): com.nuvio.app.features.player.PlayerControlsState =
    if (volumeLevel == null) {
        copy(volumeLevel = (bridge.snapshot().volumeLevel ?: 1f).coerceIn(0f, 1f))
    } else {
        this
    }

/**
 * Stock handleFallbackAction, expressed against the Wayland bridge: the
 * last-resort behaviours the engine owes the chrome when neither the screen's
 * event handler nor its action handler claims an action.
 */
private fun handleWaylandFallbackAction(
    action: com.nuvio.app.features.player.PlayerControlsAction,
    bridge: WaylandVideoBridge.Delegate,
) {
    when (action) {
        com.nuvio.app.features.player.PlayerControlsAction.TogglePlayback,
        com.nuvio.app.features.player.PlayerControlsAction.KeyboardTogglePlayback -> {
            val s = bridge.snapshot()
            when {
                s.hasEnded -> {
                    bridge.seekTo(0L)
                    bridge.play()
                }
                s.isPlaying -> bridge.pause()
                else -> bridge.play()
            }
        }
        com.nuvio.app.features.player.PlayerControlsAction.SeekBack,
        com.nuvio.app.features.player.PlayerControlsAction.KeyboardSeekBack ->
            bridge.seekBy(-10_000L)
        com.nuvio.app.features.player.PlayerControlsAction.SeekForward,
        com.nuvio.app.features.player.PlayerControlsAction.KeyboardSeekForward ->
            bridge.seekBy(10_000L)
        com.nuvio.app.features.player.PlayerControlsAction.KeyboardVolumeDown ->
            bridge.setVolumeFraction(
                ((bridge.snapshot().volumeLevel ?: 1f) - 0.05f).coerceDesktopPlayerVolumeLevel(),
            )
        // Keyboard stops at 100%, as the chrome's own key handler does; the
        // boosted range is reachable from the slider.
        com.nuvio.app.features.player.PlayerControlsAction.KeyboardVolumeUp ->
            bridge.setVolumeFraction(((bridge.snapshot().volumeLevel ?: 1f) + 0.05f).coerceIn(0f, 1f))
        else -> Unit
    }
}

/** Stock's createDesktopAudioSyncFallback, reading playback state from the bridge. */
private fun createWaylandAudioSyncFallback(
    scope: kotlinx.coroutines.CoroutineScope,
    bridge: WaylandVideoBridge.Delegate,
    controller: WaylandPlayerController,
    sourceUrl: String,
    sourceHeaders: Map<String, String>,
    getSubtitleHeaders: (String) -> Map<String, String>,
): com.nuvio.app.features.autosync.AutoSyncMpvAudioFallback? {
    com.nuvio.app.features.audiosync.ensureAudioSyncInitialized()
    if (!com.nuvio.app.features.audiosync.AudioSyncSettings.fallbackEnabled.value) return null
    val host = object : com.nuvio.app.features.audiosync.MpvSpotAudioSyncHost {
        override fun positionMs(): Long = bridge.snapshot().positionMs
        override fun durationMs(): Long = bridge.snapshot().durationMs
        override fun isPlaying(): Boolean = bridge.snapshot().isPlaying
        override fun selectedAudioLanguage(): String? =
            controller.getAudioTracks().firstOrNull { it.isSelected }?.language?.takeIf { it.isNotBlank() }
        override fun replaceSubtitle(replacedUrl: String, path: String) = controller.setSubtitleUri(path)
        override fun setSubtitleDelayMs(delayMs: Int) = controller.setSubtitleDelayMs(delayMs)
        override suspend fun writeSubtitleFile(fileName: String, stalePrefix: String, content: String): String? =
            DesktopAutoSyncMpvPlatform.writeSubtitleFile(fileName, stalePrefix, content)
    }
    val urls = Regex("""https?://[^\s]+""")
    val log = co.touchlab.kermit.Logger.withTag("NuvioAudioSync")
    return com.nuvio.app.features.audiosync.MpvSpotAudioSyncFallback(
        scope = scope,
        host = host,
        reader = com.nuvio.app.features.audiosync.LibmpvSpotReader,
        recognizers = com.nuvio.app.features.audiosync.DesktopAudioSyncRecognizers,
        sourceUrl = sourceUrl,
        sourceHeaders = sourceHeaders,
        getSubtitleHeaders = getSubtitleHeaders,
        log = { message -> log.d { urls.replace(message, "<url>") } },
    )
}
