package com.nuvio.wayland

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.focusable as androidxFocusable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.lwjgl.glfw.GLFW.*
import org.lwjgl.glfw.GLFWErrorCallback
import org.lwjgl.system.MemoryUtil.NULL
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.scene.CanvasLayersComposeScene
import kotlin.system.exitProcess

// Overridable so chrome cost can be measured against pixel area by launching
// at different sizes, rather than by resizing the user's live window.
private val INITIAL_WIDTH =
    System.getProperty("nuvio.wayland.winW")?.toIntOrNull() ?: 1280
private val INITIAL_HEIGHT =
    System.getProperty("nuvio.wayland.winH")?.toIntOrNull() ?: 800

/** The user's real mpv.conf: $XDG_CONFIG_HOME/mpv, ~/.config/mpv, ~/.mpv. */
private fun userMpvConfPath(): String? {
    val candidates = buildList {
        System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotEmpty() }
            ?.let { add("$it/mpv/mpv.conf") }
        System.getenv("HOME")?.let {
            add("$it/.config/mpv/mpv.conf")
            add("$it/.mpv/mpv.conf")
        }
    }
    return candidates.firstOrNull { java.io.File(it).isFile }
}

/**
 * Whether to compose the app rather than the input-echo harness.
 *
 * The app is the default: an installed launcher should not have to pass a flag
 * to get normal behaviour. -Dnuvio.wayland.harness=true selects the diagnostic
 * scene, and -Dnuvio.wayland.realApp=false still does too, since every script
 * and note from this port passes realApp explicitly.
 */
/** Desktop identity. Must match the installed nuvio.desktop, or nothing matches. */
private const val APP_ID = "nuvio"

private fun runRealApp(): Boolean {
    if (System.getProperty("nuvio.wayland.harness")?.toBoolean() == true) return false
    return System.getProperty("nuvio.wayland.realApp")?.toBoolean() ?: true
}

/** Command line, for the deep links the app's own startup would handle. */
private var launchArgs: Array<String> = emptyArray()

/** Resident set size in MB, for the SIGKILL investigation: evidence, not theory. */
private fun rssMb(): Long = runCatching {
    java.io.File("/proc/self/status").useLines { lines ->
        lines.firstOrNull { it.startsWith("VmRSS:") }
            ?.filter { it.isDigit() }?.toLongOrNull()?.div(1024)
    } ?: -1
}.getOrDefault(-1)

@OptIn(ExperimentalComposeUiApi::class)
fun main(args: Array<String>) {
    launchArgs = args
    // LWJGL's per-thread MemoryStack default (64KB) is captured when the
    // class first loads -- which happens at glfwInit, so raising it later
    // (as the Vulkan pipeline needs: VkInstance enumerates ~230 device
    // extensions on the stack) has no effect. It must be first.
    org.lwjgl.system.Configuration.STACK_SIZE.set(512)
    GLFWErrorCallback.createPrint(System.err).set()

    // Ask for Wayland explicitly rather than letting GLFW autodetect, so that
    // falling back to XWayland is a visible failure instead of a silent one.
    if (System.getenv("WAYLAND_DISPLAY") != null)
        glfwInitHint(GLFW_PLATFORM, GLFW_PLATFORM_WAYLAND)
    if (!glfwInit()) error("glfwInit failed")

    val platform = glfwGetPlatform()
    val platformName = when (platform) {
        GLFW_PLATFORM_WAYLAND -> "Wayland"
        GLFW_PLATFORM_X11 -> "X11"
        else -> "other($platform)"
    }
    println("GLFW platform: $platformName")

    // A Vulkan surface needs the window to have no client API: one wl_surface
    // has one buffer producer, and GLFW's EGL surface would be it.
    glfwWindowHint(GLFW_VISIBLE, GLFW_TRUE)
    glfwWindowHint(GLFW_CLIENT_API, GLFW_NO_API)

    // How the desktop identifies this window, and the reason it was showing a
    // Java icon and no class: on Wayland the identity is the xdg-toplevel
    // app_id, GLFW only sends one if asked, and a compositor with nothing to
    // match falls back to the window title and a generic icon. It has to equal
    // the .desktop basename -- nuvio.desktop, per the PKGBUILD -- or the match
    // still fails. The X11 pair is the same thing for the XWayland fallback,
    // where it becomes WM_CLASS.
    glfwWindowHintString(GLFW_WAYLAND_APP_ID, APP_ID)
    glfwWindowHintString(GLFW_X11_CLASS_NAME, APP_ID)
    glfwWindowHintString(GLFW_X11_INSTANCE_NAME, APP_ID)

    // The title is what the user sees in a task switcher, so it is the product
    // name, not the name of this executable.
    val window = glfwCreateWindow(INITIAL_WIDTH, INITIAL_HEIGHT, "Nuvio", NULL, NULL)
    val waylandClipboard = WaylandClipboard(window)
    // The UI's frame clock follows the display: a fixed 60 on a 165Hz panel
    // showed each frame for 2 or 3 refreshes in turn. -Pnuvio.wayland.uiFps
    // still overrides; the UI only renders when something changed, so this
    // costs nothing while idle.
    if (System.getProperty("nuvio.wayland.uiFps") == null) {
        val refresh = glfwGetVideoMode(glfwGetPrimaryMonitor())?.refreshRate() ?: 0
        if (refresh > 0) System.setProperty("nuvio.wayland.uiFps", refresh.toString())
        println("ui: frame clock ${System.getProperty("nuvio.wayland.uiFps") ?: 60}fps")
    }
    if (window == NULL) {
        glfwTerminate()
        error("glfwCreateWindow failed")
    }

    // GLFW insists on owning the real main thread for event polling, so the
    // EDT presents and the main thread only polls and forwards input.
    //
    // Note this is AWT the event loop, not AWT the window system: no Canvas, no
    // JAWT, nothing that would drag us back onto X11.

    // How the loop is paced. 2, the default, holds the commit to the refresh
    // grid itself, which is the shape mpv uses (context_wayland.c). 1 leaves it
    // to the swapchain's FIFO. 0 leaves it uncapped, which is how the loop's
    // own cost was measured: 443fps, 2.2ms of work.
    val vsyncMode = System.getProperty("nuvio.wayland.vsync")?.toIntOrNull() ?: 2
    val vblankNs = run {
        val mon = glfwGetPrimaryMonitor()
        val hz = if (mon != NULL) glfwGetVideoMode(mon)?.refreshRate() ?: 0 else 0
        if (hz > 0) 1_000_000_000L / hz else 1_000_000_000L / 60
    }
    // The grid the next commit is due on; 0 until the first frame anchors it.
    var nextSwapDueNs = 0L
    /** The source description the target was last computed from. */
    var lastColorSourceKey = "none"
    /** Set by the shutdown hook so a signal leaves through the normal teardown. */
    val quitRequested = java.util.concurrent.atomic.AtomicBoolean(false)
    val shutdownComplete = java.util.concurrent.CountDownLatch(1)
    println("pace: vsyncMode=$vsyncMode vblank=${"%.2f".format(vblankNs / 1e6)}ms")

    // AWT ends an EDT that sits idle for a second with no window open -- this
    // host has none -- and the presenter's Graphite recorder belongs to the
    // thread that made it. The timer keeps the EDT alive.
    var presentThread: Thread? = null
    java.awt.EventQueue.invokeAndWait {
        presentThread = Thread.currentThread()
        javax.swing.Timer(250) { }.apply { isRepeats = true; start() }
    }

    // The window's swapchain, and one device shared by mpv, Skia and it.
    val presenter = VkPresenter(window)
    java.awt.EventQueue.invokeAndWait {
        val fw = IntArray(1); val fh = IntArray(1)
        glfwGetFramebufferSize(window, fw, fh)
        presenter.init(maxOf(fw[0], 1), maxOf(fh[0], 1))
        presenter.initGraphite()
    }
    // The video's own wl_surface, below the window: the only thing that ever
    // goes HDR. See VideoSubsurface.
    val videoSurface: VideoSubsurface? = if (presenter.videoSubsurfaceMode) {
        runCatching {
            VideoSubsurface(
                org.lwjgl.glfw.GLFWNativeWayland.glfwGetWaylandDisplay(),
                org.lwjgl.glfw.GLFWNativeWayland.glfwGetWaylandWindow(window),
            ).also { presenter.attachVideoSurface(org.lwjgl.glfw.GLFWNativeWayland.glfwGetWaylandDisplay(), it.surface.address()) }
        }.onFailure { println("vk-video-surface: unavailable ($it)") }.getOrNull()
    } else {
        null
    }

    // Optional video layer. mpv renders on its own thread, on the presenter's
    // device, via the render API -- no embedded window, no "wid", no
    // XComposite capture of an overlay.
    val mediaUrl = System.getProperty("nuvio.wayland.media")
    val mpvPath = System.getProperty("nuvio.wayland.libmpv")
    val runRealAppEarly = runRealApp()
    var mpv: Mpv? = null
    var pipeline: VideoPipelineVk? = null
    var videoHost: WaylandVideoHost? = null
    val videoFrameReady = java.util.concurrent.atomic.AtomicBoolean(false)
    if (mediaUrl != null || runRealAppEarly) {
        if (!Mpv.load(mpvPath)) {
            System.err.println(
                "FAIL: could not load libmpv (nuvio.wayland.libmpv=$mpvPath) " +
                    "-- ${Mpv.lastLoadError}",
            )
            exitProcess(1)
        }
        mpv = Mpv.create().apply {
            // NuvioLinux's config scheme, adopted because it is the better
            // one: parse the user's ACTUAL mpv.conf explicitly with
            // mpv_load_config_file -- at a moment we choose -- then apply the
            // embedding invariants after it, so they always win. No config=yes
            // trap (that file is parsed at initialize() and silently
            // overwrites earlier API sets), no separate app-specific conf.
            setOption("config", "no")
            setOption("load-scripts", "no")
            setOption("terminal", "yes")
            setOption("msg-level", "all=info")
            // Defaults the user's conf may override:
            setOption("hwdec", "auto")
            if (!runRealAppEarly) setOption("audio", "no")
            if (System.getProperty("nuvio.wayland.videoLog")?.toBoolean() == true) {
                setOption("msg-level", "all=v")
                // Timestamps on mpv's own lines, so its startup phases can be
                // lined up against the host's [session] traces.
                setOption("msg-time", "yes")
            }
            val userConf = userMpvConfPath()
            if (userConf != null) {
                val ok = loadConfigFile(userConf)
                println("mpv config: $userConf ${if (ok) "loaded" else "FAILED"}")
            } else {
                // NuvioLinux's built-in defaults, which it applies for exactly
                // this case: a user config is taken wholesale, and without one
                // the player would otherwise run on stock mpv defaults. Its
                // terminal and msg-level are left out -- this host logs through
                // them, and videoLog already decides how loud that is.
                println("mpv config: none found, applying built-in defaults")
                // Preferences, not invariants: an option this mpv does not
                // have is skipped rather than fatal. NuvioLinux also sets
                // vd-queue-min-bytes, which no mpv has -- the real queue
                // options are enable/max-secs/max-bytes/max-samples -- and
                // never notices because it ignores the return.
                for ((name, value) in listOf(
                    "cache" to "yes",
                    "cache-secs" to "300",
                    "demuxer-max-bytes" to "500M",
                    "demuxer-max-back-bytes" to "100M",
                    "keep-open" to "no",
                    "audio-file-auto" to "no",
                    "sub-auto" to "no",
                    "osd-level" to "0",
                    "input-default-bindings" to "no",
                    "input-vo-keyboard" to "no",
                    "video-sync" to "display-resample",
                    "video-sync-max-video-change" to "5",
                    // Frame queue: smooths out decode bursts.
                    "vd-queue-enable" to "yes",
                    "vd-queue-max-bytes" to "50000000",
                    "vd-queue-max-samples" to "30",
                )) {
                    runCatching { setOption(name, value) }
                        .onFailure { println("mpv default $name skipped: ${it.message}") }
                }
            }
            // Embedding invariants, applied after the user config so no
            // config can break the player (same set NuvioLinux enforces):
            // vo=libmpv (a user vo opens mpv's own window), force-window=no,
            // idle=yes (a conf-driven core quit would strand the session),
            // and no watch-later (the app manages resume itself).
            setOption("vo", "libmpv")
            setOption("force-window", "no")
            setOption("idle", "yes")
            setOption("save-position-on-quit", "no")
            // Keep the video when an audio track fails to initialise (a
            // missing ClearKey audio key, say), as stock's bridge does, so the
            // app can offer to play without audio.
            setOption("stop-playback-on-init-failure", "no")
            // The chrome's volume slider runs to 200%, so mpv's default ceiling
            // of 100 would silently clamp the boosted half of its range.
            setOption("volume-max", "200")
            // The host presents only when something changed, so when the UI
            // is static mpv's swap feedback sees frame-rate cadence, not
            // vsync cadence. Left to estimate the display rate from that,
            // mpv concluded "display FPS: 12", paced its renders to it, and
            // locked a death spiral (renders slow -> presents slow -> the
            // estimate stays low; measured as 14fps presents and hundreds of
            // dropped frames whenever startup jitter seeded a low estimate).
            // Tell it the real refresh rate instead.
            // Free-run does not need the hint, but without it mpv has no
            // display clock at all: no "Refresh Rate (specified)" in its
            // stats, video-sync stuck on audio, and A-V reported as residual
            // drift rather than driven to zero. GLFW reads the mode from the
            // system, so this is the monitor's real rate, not a guess.
            // -Pnuvio.wayland.displayFps=0 turns it off again.
            run {
                val mon = glfwGetPrimaryMonitor()
                val detected =
                    if (mon != NULL) glfwGetVideoMode(mon)?.refreshRate() ?: 0 else 0
                val hz = System.getProperty("nuvio.wayland.displayFps")?.toIntOrNull() ?: detected
                if (hz > 0) {
                    setOption("display-fps-override", hz.toString())
                    println("mpv display-fps-override=$hz (monitor reports $detected)")
                }
            }
            System.getProperty("nuvio.wayland.hwdec")?.let { setOption("hwdec", it) }
            initialize()
            // Now the config has been parsed, so video-sync is whatever the
            // user actually set. Nothing has created a render context yet,
            // which is the last moment this can be decided.
            val videoSync = getProperty("video-sync")
            Mpv.resolvePacedMode(videoSync)
            println(
                "mpv render: " + if (Mpv.pacedMode) {
                    "advanced control (video-sync=$videoSync) -- a stalled " +
                        "render is fatal here, not a repeated frame"
                } else {
                    "free-run (video-sync=$videoSync)"
                },
            )
            // Event loop owns the queue; observed properties feed the state
            // cache. Log forwarding rides the same thread under videoLog.
            for (prop in WaylandVideoHost.OBSERVED_PROPERTIES) observeProperty(prop)
            startEventLoop(
                if (System.getProperty("nuvio.wayland.videoLog")?.toBoolean() == true) {
                    { line: String -> println(line) }
                } else {
                    null
                },
            )
            if (System.getProperty("nuvio.wayland.videoLog")?.toBoolean() == true) {
                requestLogMessages("v")
            }
        }
        // mpv renders on the presenter's own device, so its frames, the scene
        // and the swapchain share one VkDevice and nothing is exported.
        pipeline = VideoPipelineVk(mpv!!, presenter.sharedDevice()).apply {
            onFrame = {
                videoFrameReady.set(true)
                glfwPostEmptyEvent()
            }
            start()
        }
        // The render context is created on the pipeline's thread; loading a
        // file before it exists makes video-output init fail.
        pipeline!!.awaitReady()
        System.getProperty("nuvio.wayland.mpvExtra")?.split(';')?.forEach { kv ->
            val (k, v) = kv.split('=', limit = 2)
            mpv!!.setProperty(k, v)
            println("mpvExtra: $k=$v")
        }
        if (mediaUrl != null) mpv!!.command("loadfile", mediaUrl)
        println("mpv render context: ${Mpv.MPV_RENDER_API_TYPE_VULKAN} (video thread)")
        // Hand the app a video sink so its player surface stops reaching
        // for SwingPanel, which needs an AWT-backed scene we do not have.
        videoHost = WaylandVideoHost(mpv!!, pipeline!!)
        if (runRealAppEarly) {
            com.nuvio.app.features.player.desktop.WaylandVideoBridge.delegate = videoHost
            if (System.getProperty("nuvio.wayland.noPlayerUi")?.toBoolean() == true) {
                // Diagnostic: tell the app the platform owns the player
                // chrome (so Compose draws none) without starting the web
                // chrome either -- video with no controls at all, to see
                // what the video path does with nothing drawn over it.
                com.nuvio.app.features.player.desktop.WaylandVideoBridge.webChromeActive = true
                println("player UI: DISABLED (no compose chrome, no web chrome)")
            }
            println("video bridge: installed")
        }
        if (mediaUrl != null) videoHost!!.markLoaded()
    }

    var width = INITIAL_WIDTH
    var height = INITIAL_HEIGHT

    var frames by mutableStateOf(0)
    val videoLog = System.getProperty("nuvio.wayland.videoLog")?.toBoolean() ?: false

    // Density must be the output's real scale, not 1: Compose sizes everything
    // in dp, so density 1 on a fractionally scaled display lays the whole UI
    // out visibly smaller than the stock (AWT) build, which gets the system
    // scale from the toolkit. Framebuffer/window ratio is exactly that scale.
    fun currentScale(): Float {
        val ww = IntArray(1); val wh = IntArray(1)
        val fw = IntArray(1); val fh = IntArray(1)
        val cx = FloatArray(1); val cy = FloatArray(1)
        glfwGetWindowSize(window, ww, wh)
        glfwGetFramebufferSize(window, fw, fh)
        glfwGetWindowContentScale(window, cx, cy)
        val scale = if (ww[0] > 0) fw[0].toFloat() / ww[0] else 1f
        // Optional override for comparing UI sizing: the stock build runs
        // XWayland at density 1 regardless of the output's real scale, so its
        // UI is smaller than any native-scale app. -Pnuvio.wayland.uiScale=1.0
        // reproduces that look; unset means the display's true scale.
        val override = System.getProperty("nuvio.wayland.uiScale")?.toFloatOrNull()
        println(
            "[wayland-scale] window=${ww[0]}x${wh[0]} fb=${fw[0]}x${fh[0]} " +
                "contentScale=${cx[0]} -> density=${override ?: scale}" +
                if (override != null) " (override)" else "",
        )
        return override ?: scale
    }

    val initialScale = currentScale()
    // Set by the UI thread on publish; the analogue of videoFrameReady.
    val uiFrameReady = java.util.concurrent.atomic.AtomicBoolean(false)

    // Popup and dialog layers place themselves against WindowInfo.containerSize,
    // and the stock context reports zero, so they centre on the origin: the exit
    // modal measured 700x194 at -350,-97, a quarter of it on screen. Read live,
    // since a resize relayouts the scene and the layers re-place with it.
    val scenePlatformContext = object :
        androidx.compose.ui.platform.PlatformContext by androidx.compose.ui.platform.PlatformContext.Empty() {
        override val windowInfo = object : androidx.compose.ui.platform.WindowInfo {
            override val isWindowFocused: Boolean
                get() = glfwGetWindowAttrib(window, GLFW_FOCUSED) == GLFW_TRUE
            override val containerSize: androidx.compose.ui.unit.IntSize
                get() = androidx.compose.ui.unit.IntSize(width, height)
        }
        // Every layer, dialogs and popups included, takes its clipboard from here.
        override val clipboard: androidx.compose.ui.platform.Clipboard
            get() = waylandClipboard.clipboard
    }

    // 1.12.10 made the graphics backend pluggable and stopped registering it
    // itself: without this the scene fails to build with "Registered
    // implementation is null". It is also where Graphite would be selected.
    androidx.compose.ui.platform.registerSkikoComposeImplementation()

    // The scene is CONSTRUCTED on the UI thread, with a dispatcher that posts
    // back to it: everything Compose launches -- effects, animations,
    // recomposition -- then runs on the one thread that is allowed to touch the
    // scene. MainUIDispatcher/the EDT is out of the picture entirely.
    val uiPipeline = UiPipeline(presenter)
    uiPipeline.onFrame = {
        uiFrameReady.set(true)
        // Wake the host loop even if it is idle in glfwWaitEventsTimeout.
        glfwPostEmptyEvent()
    }
    uiPipeline.start(width, height, initialScale) { recomposer ->
        CanvasLayersComposeScene(
            frameRecomposer = recomposer,
            density = Density(initialScale),
            size = androidx.compose.ui.unit.IntSize(width, height),
            platformContext = scenePlatformContext,
        )
    }
    uiPipeline.awaitReady()
    val scene: ComposeScene = uiPipeline.scene
    println("ui: threaded rasterization (nuvio-ui thread)")

    // Every scene touch goes through these, so the owning thread is decided in
    // exactly one place.
    fun onSceneThread(block: () -> Unit) = uiPipeline.post(block)
    fun onSceneThreadAndWait(block: () -> Unit) = uiPipeline.invokeAndWait(block)

    val runRealApp = runRealApp()
    // Drives the app's own player surface directly, so playback can be
    // exercised without clicking through the UI. Mirrors Main.kt's
    // smokePlayerUrl harness.
    val smokePlayerUrl = System.getProperty("nuvio.wayland.smokePlayer")
    onSceneThreadAndWait {
    if (runRealApp) {
        // The preamble Main.kt runs before showing its window: QuickJS for
        // plugins, the URI handler, launch args, cached profiles, Discord.
        // What it leaves out, and why, is documented there.
        com.nuvio.app.startDesktopRuntimeWithoutWindow(launchArgs)
        if (smokePlayerUrl != null) {
            scene.setContent {
                com.nuvio.app.core.ui.NuvioTheme {
                    com.nuvio.app.features.player.PlatformPlayerSurface(
                        sourceUrl = smokePlayerUrl,
                        modifier = Modifier.fillMaxSize(),
                        onControllerReady = {},
                        onSnapshot = {},
                        onError = { println("player error: $it") },
                    )
                }
            }
            println("content: player smoke harness")
        } else {
            scene.setContent {
                @Suppress("DEPRECATION")
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.ui.platform.LocalClipboardManager provides waylandClipboard.manager,
                ) { com.nuvio.app.App() }
            }
            println("content: real Nuvio app")
        }
    } else {
        scene.setContent {
            // Echoes what Compose itself receives, which is the only proof that
            // input survives the whole GLFW -> InputRouter -> scene path. The
            // router's own counters stop at "we called sendPointerEvent".
            val focusRequester = androidx.compose.runtime.remember {
                androidx.compose.ui.focus.FocusRequester()
            }
            androidx.compose.runtime.LaunchedEffect(Unit) {
                runCatching { focusRequester.requestFocus() }
            }
            Box(
                Modifier.fillMaxSize()
                    .focusRequester(focusRequester)
                    .androidxFocusable()
                    .onKeyEvent { e ->
                        println("[wayland-input] compose key: ${e.key} ${e.type}")
                        true
                    }
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val ev = awaitPointerEvent()
                                // Moves would flood; presses are the signal.
                                if (ev.type != androidx.compose.ui.input.pointer.PointerEventType.Move) {
                                    val at = ev.changes.firstOrNull()?.position
                                    println("[wayland-input] compose pointer: ${ev.type} at $at")
                                }
                            }
                        }
                    },
            ) {
                val vh = videoHost
                if (vh != null) {
                    androidx.compose.foundation.Canvas(
                        Modifier.fillMaxSize()
                            .onGloballyPositioned { coords ->
                                val b = coords.boundsInWindow()
                                vh.setVideoRect(b.left, b.top, b.width, b.height)
                            },
                    ) {
                        drawIntoCanvas { c ->
                            vh.drawVideo(c.nativeCanvas, size.width, size.height)
                        }
                    }
                }
                Column(Modifier.padding(32.dp)) {
                    Text("Compose on Wayland, without AWT", color = Color(0xFFE0E0E0))
                    Text("GLFW platform: $platformName", color = Color(0xFF9AD29A))
                    Text("frames: $frames", color = Color(0xFF9AA0D2))
                }
            }
        }
        println("content: demo")
    }
    }

    // The app's fullscreen button resolves through DesktopAppFullscreen, whose
    // stock handler drives an AWT window that does not exist here. GLFW's
    // window-monitor calls belong to the main thread, and the app invokes the
    // toggle from the EDT, so the handler blocks briefly on a main-thread
    // hop -- the main loop wakes on the posted event and applies it.
    val fullscreenApplied = java.util.concurrent.atomic.AtomicBoolean(false)
    val fullscreenRequests = java.util.concurrent.ConcurrentLinkedQueue<java.util.concurrent.CountDownLatch>()
    var windowedX = 0; var windowedY = 0
    var windowedW = INITIAL_WIDTH; var windowedH = INITIAL_HEIGHT
    if (runRealAppEarly) {
        com.nuvio.app.features.player.desktop.WaylandVideoBridge.registerFullscreenToggle(
            handler = {
                val latch = java.util.concurrent.CountDownLatch(1)
                fullscreenRequests.add(latch)
                glfwPostEmptyEvent()
                latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
            },
            isFullscreen = { fullscreenApplied.get() },
        )
    }
    // Cursor, applied on this thread: GLFW's cursor calls are main-thread only.
    // The shape is the chrome's CSS cursor, which WebKit reports on the GLib
    // thread. Visibility is ours: WebKit only reports a cursor on pointer
    // moves, so the page's idle `cursor: none` never arrives while the mouse
    // is still -- the one time it matters. The rule is the page's own: hidden
    // while the controls are, during playback.
    val pageCursor = java.util.concurrent.atomic.AtomicReference("default")
    val cursorIdleHidden = java.util.concurrent.atomic.AtomicBoolean(false)
    val cursorDirty = java.util.concurrent.atomic.AtomicBoolean(false)
    val standardCursors = HashMap<Int, Long>()
    fun applyCursor() {
        if (!cursorDirty.getAndSet(false)) return
        val name = when {
            // Outside playback the page is not on screen; whatever it last
            // asked for must not leave the app's own screens without a pointer.
            videoHost?.hasFile != true -> "default"
            cursorIdleHidden.get() -> "none"
            else -> pageCursor.get()
        }
        if (name == "none") {
            glfwSetInputMode(window, GLFW_CURSOR, GLFW_CURSOR_HIDDEN)
            return
        }
        glfwSetInputMode(window, GLFW_CURSOR, GLFW_CURSOR_NORMAL)
        val shape = when (name) {
            "pointer", "grab", "grabbing" -> GLFW_POINTING_HAND_CURSOR
            "text", "vertical-text" -> GLFW_IBEAM_CURSOR
            "crosshair" -> GLFW_CROSSHAIR_CURSOR
            "not-allowed", "no-drop" -> GLFW_NOT_ALLOWED_CURSOR
            "ew-resize", "col-resize", "e-resize", "w-resize" -> GLFW_RESIZE_EW_CURSOR
            "ns-resize", "row-resize", "n-resize", "s-resize" -> GLFW_RESIZE_NS_CURSOR
            "move", "all-scroll" -> GLFW_RESIZE_ALL_CURSOR
            else -> 0
        }
        val cursor = if (shape == 0) 0L else standardCursors.getOrPut(shape) { glfwCreateStandardCursor(shape) }
        glfwSetCursor(window, cursor)
    }
    fun applyFullscreenRequests() {
        while (true) {
            val latch = fullscreenRequests.poll() ?: return
            if (!fullscreenApplied.get()) {
                val x = IntArray(1); val y = IntArray(1)
                val w = IntArray(1); val h = IntArray(1)
                glfwGetWindowPos(window, x, y)
                glfwGetWindowSize(window, w, h)
                windowedX = x[0]; windowedY = y[0]; windowedW = w[0]; windowedH = h[0]
                val monitor = glfwGetPrimaryMonitor()
                val mode = glfwGetVideoMode(monitor)
                if (mode != null) {
                    glfwSetWindowMonitor(
                        window, monitor, 0, 0, mode.width(), mode.height(), mode.refreshRate(),
                    )
                    fullscreenApplied.set(true)
                }
            } else {
                glfwSetWindowMonitor(
                    window, NULL, windowedX, windowedY, windowedW, windowedH, 0,
                )
                fullscreenApplied.set(false)
            }
            latch.countDown()
        }
    }

    // Milestone harness for the web chrome: bring WPE up against the real
    // controls page and count exported frames. Compositing and input arrive
    // in later stages; this proves the engine half.
    var wpeChrome: com.nuvio.wayland.wpe.WpeChrome? = null
    var chromeLayer: ChromeLayer? = null
    var chromeShown = true
    // Defeats the activity gate so chrome cost can be measured against rolling
    // video. Diagnostic only; the gate's real semantics are untouched.
    val chromeAlwaysOn = System.getProperty("nuvio.wayland.chromeAlwaysOn")?.toBoolean() ?: false
    // Multiplies the chrome's device scale factor, so WebKit rasters and
    // exports a LARGER buffer while the window stays exactly where it is.
    // Purely a measurement lever: under a tiling compositor the window size
    // is not ours to choose, and driving the compositor to get one is off
    // limits, but chrome cost has to be shown against pixel area somehow.
    val chromeScaleMul =
        System.getProperty("nuvio.wayland.chromeScaleMul")?.toFloatOrNull() ?: 1f
    // Nanotime until which the chrome layer is considered active. The linux
    // branch's rule, copied: composite only while loading/paused/interacting
    // (plus fade grace) -- "normal watching pays nothing".
    val chromeActiveUntilNs = java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE)
    // When the chrome may be shown is WpeChrome's own gate now: it is armed
    // where this session's state is pushed into the page, and opens when the
    // layer holds a frame painted from it. See WpeChrome's reveal gate.
    var chromeEpochSeen = 0L
    // The stock web chrome is the player UI: it renders on the GPU, costs
    // ~0.09ms a frame regardless of window size, and leaves Compose with
    // nothing to draw during playback. -Pnuvio.wayland.webChrome=false falls
    // back to Compose-drawn controls.
    if (System.getProperty("nuvio.wayland.webChrome")?.toBoolean() != false) {
        // Resolve the page against the repo root regardless of working dir.
        // An installed build has no repo, so the override is checked first --
        // looking for the source tree and failing before reading it left the
        // packaged host dead on arrival.
        // The app's own exporter: it unpacks the page to a versioned cache with
        // the @font-face rules and the JetBrains Sans faces substituted in.
        // Reading controls.css off the source tree instead left the
        // __NUVIO_PLAYER_FONT_FACES__ placeholder unreplaced, so the chrome
        // rendered in fallback fonts.
        val pageUri = System.getProperty("nuvio.wayland.chromePage")
            ?: com.nuvio.app.desktopControlsPageUrl()
        wpeChrome = com.nuvio.wayland.wpe.WpeChrome(
            width = INITIAL_WIDTH,
            height = INITIAL_HEIGHT,
            drmDevice = System.getProperty("nuvio.wayland.chromeDrmDevice")
                ?: com.nuvio.wayland.wpe.WpeChrome.renderNodeFor(presenter.pciVendorId, presenter.pciDeviceId),
            onMessage = { json ->
                // {type,value} in either field order; value optional.
                val type = Regex("\u0022type\u0022[ \t]*:[ \t]*\u0022([^\u0022]*)\u0022")
                    .find(json)?.groupValues?.get(1)
                val value = Regex("\u0022value\u0022[ \t]*:[ \t]*(-?[0-9.]+)")
                    .find(json)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
                if (type != null) {
                    if (System.getProperty("nuvio.wayland.videoLog")?.toBoolean() == true) {
                        println("[wpe] event: $type=$value")
                    }
                    // The linux branch's overlayActive latch, verbatim: the
                    // page's own signals say when the chrome is on screen.
                    when (type) {
                        "keepChromeVisible", "cursorActivity", "toggleChrome",
                        "controlsReady" ->
                            chromeActiveUntilNs.set(System.nanoTime() + 5_000_000_000L)
                        "hideChrome" ->
                            // Fade grace: the hide animation still needs frames.
                            // Clamped, never extended -- the page runs its own
                            // auto-hide timer, and when the host's activity
                            // window expires first the chrome is already gone by
                            // the time this arrives. A plain set() then revives
                            // it for 600ms, which is the flash a second or two
                            // after it correctly disappears. "Please hide" must
                            // never grant more visibility than is already owed.
                            chromeActiveUntilNs.updateAndGet { current ->
                                minOf(current, System.nanoTime() + 600_000_000L)
                            }
                    }
                    if (type == "controlsReady") {
                        // A fresh page context. Everything painted before it
                        // belongs to a page that no longer exists, so the gate
                        // shuts and is re-armed from here.
                        wpeChrome?.closeReveal()
                        // Only feed a page that has a session to show. The
                        // controls page starts with isLoading=true and shows
                        // its opening overlay while `!hasReceivedPlayerControls`
                        // -- and receiving ANY controls JSON clears that flag,
                        // so a warm-up push is what makes a fresh page render
                        // controls instead of the overlay.
                        if (videoHost?.hasFile == true) {
                            // Re-arms on the push, so the reveal waits for a
                            // frame painted from THIS session's state. Covers
                            // the race where the session's own push landed on
                            // a page that had not finished loading.
                            videoHost?.flushControlsToChrome()
                        } else {
                            // No session to feed: the page's own paint is all
                            // there will be (host-only chrome).
                            wpeChrome?.armReveal()
                        }
                    }
                    java.awt.EventQueue.invokeLater {
                        com.nuvio.app.features.player.desktop.WaylandVideoBridge
                            .onChromeEvent?.invoke(type, value)
                    }
                }
            },
        ).also { chrome ->
            chrome.start(pageUri)
        }
        videoHost?.chrome = wpeChrome
        // Chrome frames are consumed on the PRESENTING thread, not the UI one.
        //
        // The UI thread rasterizes Compose, and a Compose frame is not
        // bounded: measured at 370ms on a screen with many dated items, all of
        // it inside scene.render(). Adopting chrome frames there meant the
        // controls froze for exactly as long, even though the chrome's own
        // work is 0.09ms. The AWT build never showed this because its chrome
        // is a separate GTK window that Compose cannot stall.
        chromeLayer = ChromeLayer(wpeChrome!!, presenter)
        wpeChrome!!.onFrame = { glfwPostEmptyEvent() }
        wpeChrome!!.onCursor = { name ->
            if (pageCursor.getAndSet(name) != name) {
                cursorDirty.set(true)
                glfwPostEmptyEvent()
            }
        }
        if (runRealAppEarly) {
            com.nuvio.app.features.player.desktop.WaylandVideoBridge.webChromeActive = true
            println("web chrome: ACTIVE (stock controls.html via WPE)")
        }
    }

    val input = InputRouter(window, scene)
    // GLFW callbacks still fire on the main thread; they must hand off to
    // whichever thread owns the scene, which is no longer necessarily the EDT.
    input.dispatch = { block -> uiPipeline.post(block) }
    input.install()
    // Only while something is playing: off the player these are plain Back and
    // Forward, and MainAppContent already pops the back stack on one of them.
    input.onThumbButton = { type ->
        if (videoHost?.hasFile == true) {
            java.awt.EventQueue.invokeLater {
                com.nuvio.app.features.player.desktop.WaylandVideoBridge
                    .onChromeEvent?.invoke(type, 0.0)
            }
        }
    }
    wpeChrome?.let { c ->
        input.chrome = c
        // Long enough for the page's 1400ms toast and its fade. Compositing a
        // page whose controls are hidden draws only the toast, so this shows
        // no more than upstream does with its always-composited view.
        input.onChromeInput = {
            chromeActiveUntilNs.set(System.nanoTime() + 2_000_000_000L)
        }
        // WPEPlatform hit-tests in logical pixels, whatever the scale factor;
        // InputRouter turns its framebuffer-pixel cursor back into those.
        input.chromeScaleX = 1f
        input.chromeScaleY = 1f
    }

    // Keyboard needs an owner. On the AWT path the window grants Compose focus
    // when it gains it; with a bare scene nothing does, so every key event is
    // delivered and then dropped by the focus system. Mirror what a window
    // does: take focus now, and follow the compositor's focus from then on.
    onSceneThread {
        scene.focusManager.takeFocus(androidx.compose.ui.focus.FocusDirection.Next)
    }
    glfwSetWindowFocusCallback(window) { _, focused ->
        onSceneThread {
            if (focused) {
                scene.focusManager.takeFocus(androidx.compose.ui.focus.FocusDirection.Next)
            } else {
                scene.focusManager.releaseFocus()
            }
        }
    }

    var exitCode = 0
    var lastChromeTickNs = 0L
    var lastUiReportNs = System.nanoTime()
    val timings = FrameTimings()

    // Cadence evidence for judder: how far apart video presents actually land.
    // A 24fps source on a 165Hz panel should alternate cleanly between 7- and
    // 6-vsync intervals (42.4/36.4ms); anything outside that pattern is
    // latency of ours, not arithmetic.
    var lastVideoPresentNs = 0L
    val cadenceBuckets = IntArray(12)
    var cadenceReportNs = 0L
    fun noteVideoPresent(now: Long) {
        if (lastVideoPresentNs != 0L) {
            val ms = (now - lastVideoPresentNs) / 1e6
            val bucket = (ms / 6.06).toInt().coerceIn(0, cadenceBuckets.size - 1)
            cadenceBuckets[bucket]++
        }
        lastVideoPresentNs = now
        if (videoLog && now - cadenceReportNs > 5_000_000_000L) {
            if (cadenceReportNs != 0L) {
                val body = cadenceBuckets.withIndex()
                    .filter { it.value > 0 }
                    .joinToString(" ") { "${it.index}v=${it.value}" }
                println("[wayland-video] cadence(vsyncs): $body")
                cadenceBuckets.fill(0)
            }
            cadenceReportNs = now
        }
    }
    // The demo path is self-terminating so it can be run unattended; long
    // enough to produce several per-second timing reports.
    val demoFrames = System.getProperty("nuvio.wayland.demoFrames")?.toInt() ?: 120

    // Forces a repaint regardless of invalidation state: after a resize the
    // surface is new and holds nothing, so "nothing changed" would leave the
    // window blank.
    var forceRepaint = true
    // The presenter only learns the window's size when it presents, and the
    // host presents only when something changed -- so a resize alone went
    // unnoticed, and the compositor stretched the old frame until a hover
    // happened to repaint. GLFW calls these on this thread, inside poll.
    glfwSetFramebufferSizeCallback(window) { _, _, _ -> forceRepaint = true }
    glfwSetWindowSizeCallback(window) { _, _, _ -> forceRepaint = true }
    glfwSetWindowContentScaleCallback(window) { _, _, _ -> forceRepaint = true }
    // Which swapchain the scene was last laid out for.
    var presenterGeneration = 0
    var graphiteComposeCanvas: androidx.compose.ui.graphics.Canvas? = null
    var graphiteCanvasFor: org.jetbrains.skia.Canvas? = null
    // Bisects the graphite frame: clear, flush and present, drawing nothing.
    // What is left is the swapchain machinery alone.
    val graphiteClearOnly = System.getProperty("nuvio.wayland.vkClear")?.toBoolean() == true
    // Why a frame drew no video. "The video is black" has four causes on this
    // path and they look identical on screen.
    // Stage timings for the graphite frame, so "it got slow" names a stage.
    var gVideoNs = 0L
    var gSceneNs = 0L
    var gFlushNs = 0L
    var gPresentNs = 0L
    var gDispatchNs = 0L
    var gLoopStartNs = 0L
    var gReportNs = 0L
    var lastUiDrawNs = 0L
    var gUiNull = 0L
    val uiFrameIntervalNs =
        1_000_000_000L / (System.getProperty("nuvio.wayland.uiFps")?.toIntOrNull() ?: 60)
    var gFrames = 0L
    var gVideoNoPipeline = 0L
    var gVideoNoFile = 0L
    var gVideoNoRect = 0L
    var gVideoNoFrame = 0L

    /**
     * The chrome's session gating: activity, reveal, priming and the acks that
     * go with them.
     */
    fun updateChromeSession(): Boolean {
        var chromeChanged = false
        wpeChrome?.let { chrome ->
            // Activity gate (linux-branch parity): while video plays with the
            // chrome hidden, the page is starved down to a trickle and this
            // loop does no chrome work at all. Paused/loading playback is
            // free for mpv, so the chrome runs whenever video is not rolling.
            val playing = videoHost?.hasFile == true && !(videoHost?.isPausedOrLoading() ?: true)
            // chromeAlwaysOn is a measurement lever, not a behaviour change:
            // the gate normally hides the chrome seconds into playback, which
            // is correct but leaves nothing to measure. Holding it visible
            // over rolling video is the case the user actually complains
            // about, so it is the case the numbers have to come from.
            val active = chromeAlwaysOn ||
                !playing || System.nanoTime() < chromeActiveUntilNs.get()
            // A reload resets the page to bootstrap: hide it again until it
            // reports ready and has drawn the state we push.
            if (chrome.sessionEpoch != chromeEpochSeen) {
                chromeEpochSeen = chrome.sessionEpoch
                chrome.closeReveal()
            }
            val chromeDrawn = chrome.revealReady
            val wantChrome = (!runRealApp || videoHost?.hasFile == true) &&
                active && chromeDrawn
            if (videoLog && wantChrome != chromeShown) {
                println(
                    "[session] chrome ${if (wantChrome) "SHOW" else "hide"} " +
                        "(hasFile=${videoHost?.hasFile} active=$active " +
                        "playing=$playing ${videoHost?.pauseReason()} " +
                        "windowMs=${(chromeActiveUntilNs.get() - System.nanoTime()) / 1_000_000} " +
                        "drawn=$chromeDrawn taken=${chrome.framesTaken})",
                )
                StartupTrace.mark(
                    "chrome ${if (wantChrome) "SHOW" else "hide"} " +
                        "(layerHasContent=${chromeLayer?.hasContent})",
                )
            }
            if (wantChrome != chromeShown) {
                chromeShown = wantChrome
                chrome.visible = wantChrome
                cursorIdleHidden.set(!wantChrome && videoHost?.hasFile == true)
                chrome.cursorHidden = cursorIdleHidden.get()
                cursorDirty.set(true)
                // The session-start window is over either way: shown means the
                // layer has what it was primed for, hidden means there is
                // nothing worth keeping.
                chrome.priming = false
                if (!wantChrome) {
                    // Two different hides. The inactivity one happens many
                    // times a session -- the controls fade out, the mouse
                    // moves, they come back -- and there the last frame is
                    // the page's own faded-out one, which is exactly what
                    // the next reveal should draw. Throwing it away made
                    // every re-show blank until a fresh frame arrived.
                    // Only the end of a SESSION invalidates the texture,
                    // because only then does it belong to a stream that is
                    // no longer playing.
                    //
                    // This thread owns the layer now, so the teardown is a
                    // plain call: no posting, and none of the racing that
                    // came with it.
                    val sessionOver = videoHost?.hasFile != true
                    chromeLayer?.let { if (sessionOver) it.clear() else it.setComposited(false) }
                    chromeChanged = true
                } else {
                    // Nothing to wait for: priming already put this session's
                    // opening overlay in the texture, so the reveal is just
                    // permission to draw it. The ack keeps the page running
                    // now that its frames are worth having again.
                    chromeLayer?.setComposited(true)
                    chromeChanged = true
                    chrome.ackFrame()
                }
            }
            // The layer adopts, and acks, only inside a present. Over rolling
            // video every vblank is one; paused or loading, a waiting frame has
            // to ask for its own, or the page renders at whatever rate
            // something else happens to present.
            if (chrome.hasPendingFrame) chromeChanged = true
        }
        return chromeChanged
    }

    /**
     * Draw and submit one Vulkan frame: the scene on the thread that owns it,
     * with the video under the hole it punches and the chrome above.
     *
     * This is the compositing step, not a render loop. It used to be an early
     * return at the top of renderOneFrame, which quietly skipped everything
     * around it -- the dirty gating, the session gating, the swap pacing and
     * the per-commit report_swap mpv times against. Every behaviour that had
     * been fixed on the GL path came back as a bug here: judder, a stale frame
     * before a new stream, chrome that never composited. Backends differ in how
     * a frame is drawn and presented, and in nothing else.
     */
    // Where the video surface was last put, in logical pixels.
    var videoSurfaceRect = IntArray(0)
    // Set when the surface moved or resized, so the frame is presented again
    // even if mpv has nothing new.
    var videoSurfaceStale = true

    fun placeVideoSurface(surface: VideoSubsurface, rect: org.jetbrains.skia.Rect) {
        val ww = IntArray(1); val wh = IntArray(1)
        glfwGetWindowSize(window, ww, wh)
        val scale = if (ww[0] > 0) presenter.width.toFloat() / ww[0] else 1f
        val logical = intArrayOf(
            Math.round(rect.left / scale), Math.round(rect.top / scale),
            Math.round(rect.width / scale), Math.round(rect.height / scale),
        )
        if (logical.contentEquals(videoSurfaceRect)) return
        videoSurfaceRect = logical
        surface.setPosition(logical[0], logical[1])
        surface.setDestination(logical[2], logical[3])
        videoSurfaceStale = true
    }

    fun drawGraphiteFrame(presenter: VkPresenter): Boolean {
            var drew = false
            val tDispatch = System.nanoTime()
            if (gLoopStartNs == 0L) gLoopStartNs = tDispatch
            // On the calling thread, not the scene's. Everything here belongs
            // to the host now that the scene is published rather than drawn:
            // its own recorder, its own target, the video handoff, the chrome.
            // Waiting on the scene thread meant waiting on Compose and on the
            // Graphite lock it holds, and a host that stops answering the
            // compositor gets SIGKILLed for being unresponsive.
            run {
                val canvas = presenter.beginFrameGraphite()
                if (canvas != null) {
                    // No resize handling here: renderOneFrame does it at the
                    // top, for both backends, and it is the one that also tells
                    // WPE and UiPipeline. This used to duplicate it because the
                    // early return skipped it -- which left two places setting
                    // the scene size, one of them calling GLFW off the main
                    // thread.
                    canvas.clear(0x00000000)
                    if (graphiteClearOnly) {
                        // A known colour, so the pixel probe can tell "the
                        // compositing works and the layer is empty" from
                        // "nothing reaches the target at all".
                        canvas.clear(0xFFFF00FF.toInt())
                        presenter.flushGraphite()
                        drew = true
                        return@run
                    }
                    val tVideo = System.nanoTime()
                    val vp = pipeline
                    val host = videoHost
                    // The buffer handoff. On a fresh frame the consumer
                    // inherits mpv's render-done wait, and owes the buffer it
                    // replaces a consumer-done signal before mpv may write
                    // there again. Both semaphores ride on Skia's own submit.
                    var waitSem = 0L
                    var signalSem = 0L
                    var retired: VideoPipelineVk.Buffer? = null
                    var pendingVideo: VideoPipelineVk.DisplayFrame? = null
                    var pendingRect: org.jetbrains.skia.Rect? = null
                    when {
                        vp == null -> gVideoNoPipeline++
                        host == null || !host.hasFile -> gVideoNoFile++
                        else -> {
                            // Through the host, not straight to the pipeline:
                            // it owns the first-frame and stream-change gating
                            // that the controls page reads as "loading".
                            val got = host.acquireVulkanFrame()
                            if (got == null) {
                                gVideoNoFrame++
                            } else {
                                val f = got.frame
                                // Owed whether or not the frame is drawn.
                                if (f.fresh) {
                                    waitSem = f.buffer.semaphore
                                    retired = f.retired
                                    signalSem = retired?.glDoneSemaphore ?: 0L
                                }
                                if (got.draw) {
                                    val r = host.videoRect
                                    pendingVideo = f
                                    pendingRect = org.jetbrains.skia.Rect
                                        .makeXYWH(r[0], r[1], r[2], r[3])
                                }
                            }
                        }
                    }
                    val tScene = System.nanoTime()
                    gVideoNs += tScene - tVideo
                    // The scene goes into its own layer, and only when it has
                    // something new. Drawing it on every present cost 9-29ms a
                    // frame and dropped the loop to 29-67fps; the present now
                    // costs one image draw whatever Compose is doing.
                    // The scene is not drawn here. It is rasterized on the
                    // UI thread and published, and this only ever draws the
                    // newest one. Compose costs 16-28ms a frame (measured);
                    // what makes it survivable is never waiting for it.
                    val tFlush = System.nanoTime()
                    gSceneNs += tFlush - tScene
                    // Layer first, then the video underneath it with DST_OVER.
                    // The scene does not punch its hole here -- measured,
                    // punches/s=0 on both paths -- so the video's place is
                    // simply wherever the layer left alpha, and DST_OVER is
                    // what fills exactly that.
                    uiPipeline.acquireVkFrame()
                    presenter.drawUiLayerLatest(canvas)
                    val pv = pendingVideo
                    val pr = pendingRect
                    if (videoSurface == null && pv != null && pr != null) {
                        presenter.drawVideoFrame(
                            canvas = canvas,
                            image = pv.buffer.image,
                            srcWidth = pv.buffer.width,
                            srcHeight = pv.buffer.height,
                            generation = pv.buffer.generation,
                            format = pv.buffer.format,
                            dst = pr,
                        )
                    }
                    // The hole stays transparent so the video surface below
                    // shows through it; everywhere else gets the black.
                    val hole = if (videoSurface != null && host?.hasFile == true) host.videoRect else null
                    if (hole != null && hole[2] > 0f && hole[3] > 0f) {
                        canvas.save()
                        canvas.clipRect(
                            org.jetbrains.skia.Rect.makeXYWH(hole[0], hole[1], hole[2], hole[3]),
                            org.jetbrains.skia.ClipMode.DIFFERENCE,
                        )
                        presenter.fillBackground(canvas)
                        canvas.restore()
                    } else {
                        presenter.fillBackground(canvas)
                    }
                    chromeLayer?.let { l ->
                        l.update()
                        l.drawInto(canvas, presenter.width, presenter.height)
                    }
                    if (videoSurface != null) {
                        presenter.flushGraphite(waitSemaphore = 0L, signalSemaphore = 0L)
                        val frame = pv
                        if (frame != null && pr != null) {
                            placeVideoSurface(videoSurface, pr)
                            if (frame.fresh || videoSurfaceStale) {
                                videoSurfaceStale = false
                                presenter.presentVideo(
                                    image = frame.buffer.image,
                                    width = frame.buffer.width,
                                    height = frame.buffer.height,
                                    waitSemaphore = waitSem,
                                    signalSemaphore = signalSem,
                                )
                            }
                        } else if (waitSem != 0L || signalSem != 0L) {
                            // A fresh frame not drawn still owes mpv its handoff.
                            presenter.presentVideo(0L, 0, 0, waitSem, signalSem)
                        }
                    } else {
                        presenter.flushGraphite(waitSemaphore = waitSem, signalSemaphore = signalSem)
                    }
                    // Only now is the signal on the queue, so only now may the
                    // buffer go back into mpv's rotation. Ordering matters: the
                    // render thread waits this semaphore on the strength of the
                    // flag, and a wait whose signal never reached a queue hangs
                    // the device.
                    retired?.let { vp?.notifyGlDone(it) }
                    gFlushNs += System.nanoTime() - tFlush
                    drew = true
                }
            }
        gDispatchNs += System.nanoTime() - tDispatch
        if (drew) gFrames++
        // Host-side counterpart to the video thread's publish histogram: what
        // each stage of OUR frame costs, and how fast the loop actually turns.
        // "The video is late" is either mpv delivering late or us presenting
        // late, and only both halves together say which.
        if (videoLog && System.nanoTime() - gReportNs > 5_000_000_000L) {
            val secs = (System.nanoTime() - gReportNs) / 1e9
            if (gReportNs != 0L && gFrames > 0) {
                println(
                    ("[wayland-video] host: fps=%.0f video=%.2fms scene=%.2fms " +
                        "flush=%.2fms present=%.2fms dispatch=%.2fms noFrame=%d " +
                        "uiDrawn=%d uiNull=%d wrapFail=%d noRec=%d")
                        .format(
                            gFrames / secs,
                            gVideoNs / 1e6 / gFrames, gSceneNs / 1e6 / gFrames,
                            gFlushNs / 1e6 / gFrames, gPresentNs / 1e6 / gFrames,
                            gDispatchNs / 1e6 / gFrames, gVideoNoFrame,
                            presenter.uiDrawn, gUiNull,
                            presenter.uiWrapFailed, presenter.uiNoRecorder,
                        ),
                )
            }
            gReportNs = System.nanoTime()
            gFrames = 0; gVideoNs = 0; gSceneNs = 0; gFlushNs = 0
            gPresentNs = 0; gDispatchNs = 0; gVideoNoFrame = 0; gUiNull = 0
        }
        return drew
    }

    /** Returns true if this iteration actually presented a frame. */
    fun renderOneFrame(): Boolean {
        // The window has no framebuffer to measure; the surface's extent is
        // the size, and the presenter reports it.
        val targetChanged = presenter.generation != presenterGeneration
        if (presenter.width != width || presenter.height != height || targetChanged) {
            presenterGeneration = presenter.generation
            width = presenter.width; height = presenter.height
            if (width > 0 && height > 0) {
                forceRepaint = true
                // Pointer positions arrive in window coordinates but the
                // scene works in framebuffer pixels; on a fractionally
                // scaled output those differ. The same ratio is the UI
                // density, which can change when the window moves outputs.
                val scale = currentScale()
                input.scale = scale
                // Size and density are scene state, so they are applied on the
                // scene's own thread; the pipeline reallocates its buffers to
                // match on the next frame.
                uiPipeline.resize(width, height, scale)
                val logicalW = Math.round(width / scale)
                val logicalH = Math.round(height / scale)
                if (videoLog) {
                    println("[chrome-size] fb=${width}x$height logical=${logicalW}x$logicalH scale=$scale")
                }
                // set_size IS the CSS layout size (WPEWebViewLegacy:
                // set_size -> view.setSize verbatim), so it must be LOGICAL;
                // the scale factor makes WebKit raster it at logical*scale =
                // physical, which this scene then draws 1:1.
                wpeChrome?.dispatchScale(scale * chromeScaleMul)
                wpeChrome?.dispatchSize(logicalW, logicalH)
            }
        }

        if (videoLog) {
            wpeChrome?.let { chrome ->
                if (frames % 120 == 0) {
                    println("[wpe] exported=${chrome.framesExported} err=${chrome.lastError}")
                }
            }
            videoHost?.report(System.nanoTime())?.let {
                println("[wayland-video] $it rss=${rssMb()}MB heap=${Runtime.getRuntime().let { r -> (r.totalMemory() - r.freeMemory()) / 1_048_576 }}MB")
            }
            // Scene cost is reported from the thread that pays it; it no
            // longer appears anywhere on this present path.
            if (System.nanoTime() - lastUiReportNs > 1_000_000_000L) {
                val elapsed = (System.nanoTime() - lastUiReportNs) / 1e9
                lastUiReportNs = System.nanoTime()
                println("[wayland-video] ${uiPipeline.report(elapsed)}")
                // perMpx is the number that matters: it is what used to grow
                // with the window and made fullscreen chrome lag.
                chromeLayer?.let { l -> println("[wayland-video] ${l.report(elapsed)}") }
            }
            input.report(System.nanoTime())?.let { println("[wayland-video] $it") }
            timings.report(System.nanoTime())?.let { println("[wayland-video] $it") }
        }

        // Present when there is something new: a video frame the pipeline
        // published, a published scene, or a surface that was just rebuilt.
        // Video presents reuse the last UI layer as-is and never wait on a
        // scene rasterization.
        val videoChanged = videoFrameReady.getAndSet(false)

        // Follow the source's colour space, per file.
        pipeline?.let { vp ->
            val m = mpv
            // Not before the surface's offered list is known.
            val offered = if (videoSurface != null) presenter.videoOfferedColorSpaces else presenter.offeredColorSpaces
            if (m != null && offered.isNotEmpty()) {
                val prim = m.cachedString("video-params/primaries")
                val trc = m.cachedString("video-params/gamma")
                // Keyed on the source, and recomputed only when the source
                // changes. Deciding every frame let one momentary read flip the
                // answer back, and since each flip rebuilds the swapchain the
                // result was a hard flicker that outlived the stream -- the
                // target follows the file, so it should only move when the file
                // does. Unknown is not a change: these go null across a load or
                // a seek and must not be read as "SDR".
                // sRGB when there is no file: the UI is sRGB and is
                // over-saturated in an HDR target. Either property missing is
                // an incomplete reading, not a new one -- they arrive
                // separately, and "bt.2020/null" used to flip it out of HDR.
                val key = when {
                    videoHost?.hasFile != true -> "none"
                    prim == null || trc == null -> lastColorSourceKey
                    else -> "$prim/$trc"
                }
                if (key != lastColorSourceKey) {
                    lastColorSourceKey = key
                    val want = if (key == "none") {
                        TargetColorSpace.SDR
                    } else {
                        TargetColorSpace.forSource(prim, trc, offered)
                    }
                    if (want != vp.targetColorSpace) {
                        println(
                            "video: source $key -> target " +
                                "prim=${want.primaries} trc=${want.transfer} vk=${want.vk}",
                        )
                        vp.targetColorSpace = want
                        // With its own surface, only the video changes; the
                        // window (the UI) never leaves sRGB.
                        if (videoSurface != null) presenter.videoColorSpace = want.vk
                        else presenter.targetColorSpace = want.vk
                    }
                }
            }
        }
        val chromeChanged = updateChromeSession()
        // This thread never asks the scene anything -- hasInvalidations() would
        // be a cross-thread read of Compose internals. The UI thread's publish
        // is the signal instead.
        val uiChanged = uiFrameReady.getAndSet(false)
        val sceneDirty = forceRepaint || uiChanged
        // Stremio's presentation model, completed: while video plays, present
        // EVERY iteration -- vsync-paced by the swap -- and sample mpv's
        // latest frame. Present-on-arrival exposed the core's frame-delivery
        // jitter as a visible wobble (frames landing a vsync early/late);
        // continuous presents give 24-in-165 the steady pulldown a sampling
        // player is supposed to have. Safe now that free-run mode reports no
        // swaps to mpv: the old continuous-present experiment spiralled only
        // because paced mode fed those noisy timestamps back as vsync hints.
        // Idle (no file, or paused beyond a grace) stays demand-driven.
        val videoRolling = videoHost?.hasFile == true &&
            !(videoHost?.isPausedOrLoading() ?: true) && !Mpv.pacedMode
        if (!videoChanged && !sceneDirty && !chromeChanged && !videoRolling) return false

        // The stock bridge's periodic playback push, off the property cache.
        if (wpeChrome != null && System.nanoTime() - lastChromeTickNs > 300_000_000L) {
            lastChromeTickNs = System.nanoTime()
            videoHost?.pushPlaybackUpdate()
        }

        var t = System.nanoTime()
        if (!drawGraphiteFrame(presenter)) return false
        timings.add("composite", System.nanoTime() - t)

        // What this present actually put on screen. A run of these with no
        // video and no chrome is the flash.
        if (StartupTrace.active) {
            StartupTrace.present(
                "video=${if (videoHost?.drewVideo == true) "yes" else "no "} " +
                    "chrome=${if (chromeLayer?.isComposited == true) "on " else "off"}",
            )
        }

        // Hold the commit to the refresh grid before swapping, not after: the
        // deadline is when the buffer must be on the compositor's queue, so
        // waiting here lands every commit on the grid whatever the frame cost.
        if (vsyncMode == 2) {
            val now = System.nanoTime()
            // A stall longer than a frame means the grid is stale; re-anchor
            // rather than burning a burst of catch-up commits.
            if (nextSwapDueNs == 0L || now > nextSwapDueNs + vblankNs) {
                nextSwapDueNs = now
            } else {
                val remain = nextSwapDueNs - now
                // parkNanos overshoots by about a millisecond, which is a sixth
                // of the interval here, so it only covers the bulk of the wait.
                if (remain > 300_000L) {
                    java.util.concurrent.locks.LockSupport.parkNanos(remain - 300_000L)
                }
                while (System.nanoTime() < nextSwapDueNs) Thread.onSpinWait()
            }
            nextSwapDueNs += vblankNs
        }
        t = System.nanoTime()
        presenter.presentGraphite()
        gPresentNs += System.nanoTime() - t
        timings.add("swap", System.nanoTime() - t)
        // The owed repaint is this present of the published layer; left set it
        // re-presented every vblank on an idle screen.
        forceRepaint = false
        // Vsync feedback: with ADVANCED_CONTROL this is the clock mpv times
        // against, and its contract is one call per swap -- what a real VO gets
        // from its swapchain. Reporting only when a video frame changed made
        // the estimate circular: mpv counted our reports as vsyncs, so it
        // measured the display at the rate it was feeding us. It settled on
        // 81Hz against a real 165 and mistimed every frame it scheduled.
        mpv?.reportSwap()
        if (videoChanged) noteVideoPresent(System.nanoTime())

        timings.endFrame()

        frames++
        if (!runRealApp && frames == demoFrames) {
        println("RESULT: rendered $demoFrames frames on $platformName")
        if (platformName != "Wayland") {
            System.err.println("FAIL: not running on Wayland")
            exitCode = 1
        }
        glfwSetWindowShouldClose(window, true)
        }
        return true
    }

    // The chrome view must match the window from the first frame, not only
    // after a resize -- a stale 1280x800 view under a differently-sized
    // window skews every click through the stretch factor. Logical size: the
    // subsurface buffer is 1:1 with surface coordinates.
    run {
        val ww = IntArray(1); val wh = IntArray(1)
        glfwGetWindowSize(window, ww, wh)
        val fw = IntArray(1); val fh = IntArray(1)
        glfwGetFramebufferSize(window, fw, fh)
        if (ww[0] > 0) {
            // Logical size + scale factor: see the resize handler.
            wpeChrome?.dispatchScale(currentScale() * chromeScaleMul)
            wpeChrome?.dispatchSize(ww[0], wh[0])
        }
    }

    var presented = true
    try {
        // SIGINT and SIGTERM take the same road out as the close button.
        // Without this the JVM shuts down under the running loop, the Vulkan
        // device and the Graphite context are never destroyed, and the driver
        // faults on the way out -- SIGSEGV on the VMThread at the Exit
        // safepoint. The process then sits in its crash handler writing
        // hs_err, stops answering the compositor's ping, and the user gets an
        // "application is not responding" dialog for what was meant to be a
        // clean exit. glfwPostEmptyEvent is the only GLFW call documented
        // thread-safe, so the flag does the talking and it just wakes the loop.
        // Test lever: quit as if the close button were pressed, after a delay.
        // The demo path exercises teardown but with a fraction of the real
        // app's Skia objects alive, so it cannot answer "does closing the real
        // app crash" -- and that is the only close the user actually performs.
        System.getProperty("nuvio.wayland.exitAfterMs")?.toLongOrNull()?.let { ms ->
            Thread({
                Thread.sleep(ms)
                println("exitAfterMs: requesting close")
                quitRequested.set(true)
                glfwPostEmptyEvent()
            }, "nuvio-exit-timer").apply { isDaemon = true }.start()
        }

        // A signal handler, NOT a shutdown hook. A hook runs with the JVM
        // already shutting down, so Skia's cleaners fire concurrently with the
        // teardown's own close() calls and the pair double-frees -- SIGSEGV
        // inside _nInvokeFinalizer. Handling the signal instead starts no
        // shutdown: the loop simply ends, the normal teardown runs, and main
        // returns.
        runCatching {
            for (name in listOf("INT", "TERM")) {
                sun.misc.Signal.handle(sun.misc.Signal(name)) {
                    quitRequested.set(true)
                    glfwPostEmptyEvent()
                }
            }
        }.onFailure { println("signals: no handler installed ($it)") }

        while (!glfwWindowShouldClose(window) && !quitRequested.get()) {
            // Input callbacks fire from here, on the main thread, and are
            // forwarded to the EDT by InputRouter.
            val beforePoll = System.nanoTime()
            // When the last iteration presented, the swap paces us -- on the
            // grid in mode 2, blocking in mode 1. When it did not, there is
            // nothing to wait on, so wait for input with a short timeout
            // instead of spinning -- Compose's own
            // invalidations do not wake GLFW, hence the timeout rather than an
            // indefinite wait.
            if (presented) glfwPollEvents() else glfwWaitEventsTimeout(0.004)
            waylandClipboard.drain()
            applyFullscreenRequests()
            applyCursor()
            val afterPoll = System.nanoTime()
            timings.add("poll", afterPoll - beforePoll)
            java.awt.EventQueue.invokeAndWait {
                // How long the render task sat in the AWT queue behind Compose's
                // own work. This is the cost of the main/EDT split, measured
                // rather than assumed.
                timings.add("edtWait", System.nanoTime() - afterPoll)
                presented = renderOneFrame()
            }
        }
    } finally {
        // Teardown runs on a worker so the MAIN thread can keep answering the
        // compositor for its whole duration -- scene.close() alone can take
        // seconds for the full app tree, and a client that goes quiet after a
        // close request gets flagged unresponsive and SIGKILLed ("crash on
        // close", exit 137). Ordering within the worker still matters: scene
        // first (its disposals stop playback through a live mpv), then quit
        // and await the core's shutdown event, then the render context on its
        // owning thread, then the handle. The window dies last, on this
        // thread, which owns GLFW.
        glfwHideWindow(window)
        val teardownDone = java.util.concurrent.CountDownLatch(1)
        Thread({
            runCatching {
                // The scene and its Skia context are owned by whichever thread
                // rasterized them and must die there. Ordering is unchanged:
                // scene first (its disposals stop playback through a live mpv),
                // then the core, then the video pipeline.
                if (videoLog) println("[teardown] scene/ui stop")
                uiPipeline.stop()
                if (videoLog) println("[teardown] scene/ui stopped")
                if (videoLog) println("[teardown] mpv quit")
                mpv?.quitAndAwaitShutdown()
                if (videoLog) println("[teardown] mpv quit done")
                pipeline?.stop()
                mpv?.close()
                if (videoLog) println("[teardown] mpv closed")
                // exitNow skips shutdown hooks, and P2P's is what closes the engine.
                if (runRealApp) runCatching { com.nuvio.app.stopDesktopRuntime() }
                if (videoLog) println("[teardown] runtime stopped")
                // Vulkan is deliberately NOT unwound here. Closing the
                // Graphite context, its recorders and the device at exit
                // faults inside the driver every way round -- close the
                // images first and vkDestroyImage faults, close the context
                // first and _nInvokeFinalizer does. Six orderings, six crash
                // dumps and an "application is not responding" dialog on what
                // should be a clean exit. The process is ending; the kernel
                // reclaims the device either way, and mpv (the one thing with
                // state worth flushing) has already stopped above.
            }.onFailure { it.printStackTrace() }
            if (videoLog) println("[teardown] worker done")
            teardownDone.countDown()
        }, "nuvio-teardown").start()
        while (!teardownDone.await(10, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            glfwPollEvents()
        }
        if (videoLog) println("[teardown] main: worker joined")
        glfwDestroyWindow(window)
        if (videoLog) println("[teardown] windows destroyed")
        glfwTerminate()
        if (videoLog) println("[teardown] glfwTerminate done")
        shutdownComplete.countDown()
        // And skip the JVM's own shutdown with it. Its Exit safepoint runs
        // Skia's cleaners over peers whose device is still live, which is the
        // SIGSEGV on the VMThread inside libnvidia-eglcore. Nothing after this
        // point needs to run: teardown is done and stdout is flushed.
        System.out.flush()
        System.err.flush()
        if (videoLog) println("[teardown] exit")
        VideoPipelineVk.Posix.exitNow(0)
    }
    println("OK: clean shutdown")
    exitProcess(exitCode)
}
