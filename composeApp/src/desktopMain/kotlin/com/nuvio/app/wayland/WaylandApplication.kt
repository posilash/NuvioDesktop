package com.nuvio.app.wayland

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerIcon
import co.touchlab.kermit.Logger
import com.nuvio.app.App
import com.nuvio.app.LocalLaunchIcon
import com.nuvio.app.MiddleClickAutoscroll
import com.nuvio.app.core.diagnostics.SentryInitializer
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.core.ui.ProvideDesktopWindowInsets
import com.nuvio.app.features.discordrpc.DiscordPresenceManager
import com.nuvio.app.features.p2p.P2pStreamingEngine
import com.nuvio.app.features.player.PlatformPlayerSurface
import com.nuvio.app.features.player.desktop.DesktopWindowGeometry
import com.nuvio.app.features.player.desktop.DesktopWindowModeStorage
import com.nuvio.app.features.player.desktop.installDesktopAppFullscreenShortcuts
import com.nuvio.app.features.player.desktop.registerDesktopAppFullscreenToggle
import com.nuvio.app.features.settings.AppIconRepository
import com.nuvio.app.features.settings.LocalAppIconPreview
import com.nuvio.app.features.settings.windowsIconPreview
import com.nuvio.app.wayland.gpu.GpuDevice
import com.nuvio.app.wayland.input.AwtFocusBridge
import com.nuvio.app.wayland.input.KeyMapping
import com.nuvio.app.wayland.input.Keysyms
import com.nuvio.app.wayland.input.TextInputMethod
import com.nuvio.app.wayland.mpv.LibMpv
import com.nuvio.app.wayland.player.ControlsPage
import com.nuvio.app.wayland.player.WaylandPlayerBridge
import com.nuvio.app.wayland.player.WaylandPlayerSlots
import com.nuvio.app.wayland.render.SceneFrames
import com.nuvio.app.wayland.render.WindowPresenter
import com.nuvio.app.wayland.scene.SceneHost
import com.nuvio.app.wayland.scene.SceneWindow
import com.nuvio.app.wayland.window.GlfwThread
import com.nuvio.app.wayland.window.GlfwWindow
import com.nuvio.app.wayland.window.WindowListener
import java.awt.Cursor
import java.awt.EventQueue
import java.awt.event.KeyEvent
import kotlin.system.exitProcess
import org.lwjgl.glfw.GLFW.*
import org.lwjgl.system.MemoryUtil.NULL
import org.lwjgl.vulkan.VK10.vkDestroyInstance

/** The app's background, behind everything the scene draws (the same as the AWT window's). */
private const val BACKGROUND = 0xFF0D0D0D.toInt()

private val log = Logger.withTag("WaylandApplication")

/**
 * Runs the app in a native Wayland window. Called by main() in place of
 * Compose's application {}, after the same startup; does not return.
 */
/**
 * Runs the app natively on Wayland, and exits when it closes. Returns only if
 * the native mode cannot start, after undoing what it set up and switching
 * the mode off, so the app starts as it does by default.
 */
internal fun runWaylandApplication() {
    val started = runCatching {
        GlfwWindow.initialize()
        val created = GpuDevice.createInstance(0)
        if (GpuDevice.deviceCount(created.first) == 0) {
            vkDestroyInstance(created.first, null)
            error("the Vulkan driver offers no GPU")
        }
        vkDestroyInstance(created.first, null)
    }
    if (started.isFailure) {
        log.w { "the native Wayland mode cannot start (${started.exceptionOrNull()?.message}); running through XWayland" }
        runCatching { GlfwWindow.terminate() }
        WaylandMode.fallBack()
        return
    }
    val libmpv = runCatching { LibMpv.load(WaylandMode.libmpv) }
        .onFailure { log.e(it) { "cannot load libmpv (${WaylandMode.libmpv}); video playback is unavailable" } }
        .getOrNull()
        ?.takeIf {
            it.hasVulkanRenderApi.also { has ->
                if (!has) log.e { "${WaylandMode.libmpv} has no Vulkan render API (mpv-player/mpv#18952); video playback is unavailable" }
            }
        }

    val (instance, instanceExtensions) = GpuDevice.createInstance(libmpv?.vulkanMinApiVersion ?: 0)

    val geometry = DesktopWindowModeStorage.loadWindowedGeometry()
    val startFullscreen = DesktopWindowModeStorage.loadWasFullscreen()
    val startMaximized = DesktopWindowModeStorage.loadWasMaximized() != false || geometry == null

    lateinit var scene: SceneHost
    lateinit var presenter: WindowPresenter
    lateinit var window: GlfwWindow
    val quitting = java.util.concurrent.atomic.AtomicBoolean(false)
    val fullscreen = mutableStateOf(startFullscreen)

    fun quit() {
        if (!quitting.compareAndSet(false, true)) return
        glfwPostEmptyEvent()
        // What main()'s quit does. Each on its own: during a JVM shutdown one
        // that was never initialized cannot be (its initializer may register
        // a shutdown hook), and that must not keep the rest from running.
        runCatching { P2pStreamingEngine.shutdown() }
        runCatching { DiscordPresenceManager.shutdown() }
        runCatching { SentryInitializer.close() }
    }

    // A signal (logout, Ctrl+C) quits the way closing the window does, and the
    // JVM waits for the teardown before it halts.
    val tornDown = java.util.concurrent.CountDownLatch(1)
    val signalled = java.util.concurrent.atomic.AtomicBoolean(false)

    val sceneWindow = object : SceneWindow {
        // (also the page's cursor, by CSS name)
        private val cursors = HashMap<Int, Long>()

        @Volatile private var sceneCursor: Cursor? = null
        @Volatile private var overClickable = false

        override fun setOverClickable(over: Boolean) {
            overClickable = over
            GlfwThread.post { applyCursor(sceneCursor) }
        }

        override fun setPointerIcon(icon: PointerIcon) {
            // Compose Desktop's PointerIcon is an AWT cursor; its class is
            // internal, its getter a plain public method.
            val cursor = runCatching { icon.javaClass.getMethod("getCursor").invoke(icon) as? Cursor }.getOrNull()
            sceneCursor = cursor
            GlfwThread.post { applyCursor(cursor) }
        }

        /** Back from the controls page: the scene only reports its cursor when it changes. */
        fun restoreSceneCursor() = applyCursor(sceneCursor)

        private fun applyCursor(cursor: Cursor?) {
            // The app only makes custom cursors to hide the pointer.
            if (cursor?.type == Cursor.CUSTOM_CURSOR) {
                glfwSetInputMode(window.handle, GLFW_CURSOR, GLFW_CURSOR_HIDDEN)
                return
            }
            val shape = when (cursor?.type) {
                // Upstream's hand over clickables, only where the scene chose no cursor of its own.
                null, Cursor.DEFAULT_CURSOR -> if (overClickable) GLFW_POINTING_HAND_CURSOR else 0
                Cursor.HAND_CURSOR -> GLFW_POINTING_HAND_CURSOR
                Cursor.TEXT_CURSOR -> GLFW_IBEAM_CURSOR
                Cursor.CROSSHAIR_CURSOR -> GLFW_CROSSHAIR_CURSOR
                Cursor.MOVE_CURSOR -> GLFW_RESIZE_ALL_CURSOR
                Cursor.N_RESIZE_CURSOR, Cursor.S_RESIZE_CURSOR -> GLFW_RESIZE_NS_CURSOR
                Cursor.E_RESIZE_CURSOR, Cursor.W_RESIZE_CURSOR -> GLFW_RESIZE_EW_CURSOR
                Cursor.NW_RESIZE_CURSOR, Cursor.SE_RESIZE_CURSOR -> GLFW_RESIZE_NWSE_CURSOR
                Cursor.NE_RESIZE_CURSOR, Cursor.SW_RESIZE_CURSOR -> GLFW_RESIZE_NESW_CURSOR
                else -> 0
            }
            applyShape(shape)
        }

        fun applyShape(shape: Int) {
            glfwSetInputMode(window.handle, GLFW_CURSOR, GLFW_CURSOR_NORMAL)
            val handle = if (shape == 0) NULL else cursors.getOrPut(shape) { glfwCreateStandardCursor(shape) }
            glfwSetCursor(window.handle, handle)
        }

        /** A CSS cursor name, as the controls page reports it. */
        fun applyCss(name: String) {
            if (name == "none") {
                glfwSetInputMode(window.handle, GLFW_CURSOR, GLFW_CURSOR_HIDDEN)
                return
            }
            applyShape(
                when (name) {
                    "pointer" -> GLFW_POINTING_HAND_CURSOR
                    "text", "vertical-text" -> GLFW_IBEAM_CURSOR
                    "crosshair" -> GLFW_CROSSHAIR_CURSOR
                    "move", "all-scroll", "grab", "grabbing" -> GLFW_RESIZE_ALL_CURSOR
                    "ew-resize", "col-resize", "e-resize", "w-resize" -> GLFW_RESIZE_EW_CURSOR
                    "ns-resize", "row-resize", "n-resize", "s-resize" -> GLFW_RESIZE_NS_CURSOR
                    "nwse-resize", "nw-resize", "se-resize" -> GLFW_RESIZE_NWSE_CURSOR
                    "nesw-resize", "ne-resize", "sw-resize" -> GLFW_RESIZE_NESW_CURSOR
                    "not-allowed", "no-drop" -> GLFW_NOT_ALLOWED_CURSOR
                    else -> 0
                },
            )
        }

        override fun clipboardText(): String? = GlfwThread.call { glfwGetClipboardString(window.handle) }
        override fun setClipboardText(text: String) = GlfwThread.call { glfwSetClipboardString(window.handle, text) }

        override fun openUri(uri: String) {
            runCatching { ProcessBuilder("xdg-open", uri).inheritIO().start() }
                .onFailure { log.e(it) { "cannot open $uri" } }
        }
    }

    val listener = object : WindowListener {
        // Input over a player's controls goes to the page, the rest to the scene.
        private var compositorFullscreen = startFullscreen
        private var hoverPage: ControlsPage? = null
        private var capturePage: ControlsPage? = null
        private var pointerX = 0.0
        private var pointerY = 0.0
        private var heldButtons = 0
        private var mods = 0

        override fun onResized(width: Int, height: Int, scale: Float) {
            // Fullscreen as the compositor has it, which it can change on its own.
            val fills = window.fillsAMonitor(width, height)
            if (!fills) window.forgetFullscreen()
            if (fills != compositorFullscreen) {
                compositorFullscreen = fills
                EventQueue.invokeLater {
                    if (fullscreen.value != fills) {
                        fullscreen.value = fills
                        DesktopWindowModeStorage.saveWasFullscreen(fills)
                    }
                }
            }
            val scaleChanged = scale != WaylandHost.scale
            WaylandHost.scale = scale
            presenter.resize(width, height)
            EventQueue.invokeLater { scene.resize(width, height, scale) }
            // Player areas are in pixels: at the same size they would not move, but their logical size did.
            if (scaleChanged) WaylandPlayerSlots.scaleChanged()
        }

        override fun onPointerMoved(x: Double, y: Double) {
            pointerX = x
            pointerY = y
            val page = capturePage ?: ControlsPage.at(x, y)
            if (page !== hoverPage) {
                hoverPage?.pointerEntered(false, x, y, Keysyms.modifiers(mods))
                if (hoverPage == null) EventQueue.invokeLater { scene.pointerEntered(false) }
                if (page == null) {
                    sceneWindow.restoreSceneCursor()
                    EventQueue.invokeLater { scene.pointerEntered(true) }
                }
                page?.pointerEntered(true, x, y, Keysyms.modifiers(mods))
                hoverPage = page
            }
            if (page != null) page.pointerMoved(x, y, Keysyms.modifiers(mods)) else EventQueue.invokeLater { scene.pointerMoved(x, y) }
        }

        override fun onPointerEntered(entered: Boolean) {
            if (!entered) {
                hoverPage?.pointerEntered(false, pointerX, pointerY, Keysyms.modifiers(mods))
                hoverPage = null
            }
            EventQueue.invokeLater { scene.pointerEntered(entered) }
        }

        override fun onPointerButton(button: Int, pressed: Boolean, mods: Int) {
            this.mods = mods
            heldButtons = if (pressed) heldButtons or (1 shl button) else heldButtons and (1 shl button).inv()
            val page = capturePage ?: hoverPage
            if (page != null) {
                // The thumb buttons seek, as upstream's Linux bridge has them: the
                // page's own back/forward handler never sees them on Linux.
                if (button == GLFW_MOUSE_BUTTON_4 || button == GLFW_MOUSE_BUTTON_5) {
                    if (pressed) page.onMessage(if (button == GLFW_MOUSE_BUTTON_4) "seekBack" else "seekForward", 0.0)
                    return
                }
                // The page numbers buttons as X does: 1 left, 2 middle, 3 right.
                val pageButton = when (button) { 0 -> 1; 1 -> 3; 2 -> 2; else -> 0 }
                if (pageButton != 0) page.pointerButton(pageButton, pressed, pointerX, pointerY, Keysyms.modifiers(mods))
                capturePage = if (heldButtons != 0) page else null
                return
            }
            val awt = KeyMapping.awtModifiers(mods)
            EventQueue.invokeLater { scene.pointerButton(button, pressed, awt) }
        }

        override fun onScroll(dx: Double, dy: Double) {
            val page = capturePage ?: hoverPage
            if (page != null) page.scroll(pointerX, pointerY, dx, dy, Keysyms.modifiers(mods))
            else EventQueue.invokeLater { scene.scroll(dx, dy) }
        }

        override fun onKey(key: Int, scancode: Int, action: Int, mods: Int) {
            if (key == GLFW_KEY_UNKNOWN) return
            this.mods = mods
            val name = glfwGetKeyName(key, scancode)
            ControlsPage.keyboardTarget?.let { page ->
                page.key(
                    down = action != GLFW_RELEASE,
                    keycode = Keysyms.keycode(scancode),
                    keyval = Keysyms.keysym(key, name, mods and GLFW_MOD_SHIFT != 0),
                    modifiers = Keysyms.modifiers(mods),
                )
                return
            }
            val code = KeyMapping.keyCode(key, name)
            val event = KeyEvent(
                AwtFocusBridge.eventSource,
                if (action == GLFW_RELEASE) KeyEvent.KEY_RELEASED else KeyEvent.KEY_PRESSED,
                System.currentTimeMillis(),
                KeyMapping.awtModifiers(mods),
                code,
                KeyMapping.pressChar(key),
                KeyMapping.location(key),
            )
            EventQueue.invokeLater { scene.key(event) }
        }

        override fun onCharacter(codePoint: Int) {
            // WebKit makes its own text from the key events.
            if (ControlsPage.keyboardTarget != null) return
            val modifiers = KeyMapping.awtModifiers(mods and (GLFW_MOD_SHIFT or GLFW_MOD_ALT))
            val time = System.currentTimeMillis()
            EventQueue.invokeLater {
                // Text from an input method may be its to place in the field.
                if (scene.textInputMethod?.commit(codePoint) == true) return@invokeLater
                for (c in Character.toChars(codePoint)) {
                    scene.key(
                        KeyEvent(
                            AwtFocusBridge.eventSource, KeyEvent.KEY_TYPED, time,
                            modifiers, KeyEvent.VK_UNDEFINED, c, KeyEvent.KEY_LOCATION_UNKNOWN,
                        ),
                    )
                }
            }
        }

        override fun onFocusChanged(focused: Boolean) {
            ControlsPage.keyboardTarget?.focus(focused)
            EventQueue.invokeLater { scene.setFocused(focused) }
        }

        override fun onMaximizedChanged(maximized: Boolean) {
            if (!window.isFullscreen) DesktopWindowModeStorage.saveWasMaximized(maximized)
        }

        override fun onCloseRequested() = quit()
    }

    window = GlfwWindow(
        title = "Nuvio",
        widthDp = geometry?.width?.toInt() ?: 1280,
        heightDp = geometry?.height?.toInt() ?: 820,
        maximized = startMaximized,
        listener = listener,
    )
    val surface = window.createSurface(instance)
    val gpu = GpuDevice.create(
        instance = instance,
        instanceExtensions = instanceExtensions,
        surface = surface,
        requiredFeatures = libmpv?.vulkanRequiredFeatures ?: 0L,
        recommendedFeatures = libmpv?.placeboRecommendedFeatures ?: 0L,
        preferredDevice = System.getProperty("nuvio.vulkan.device") ?: System.getenv("NUVIO_VULKAN_DEVICE"),
    )

    Runtime.getRuntime().addShutdownHook(
        Thread({
            signalled.set(true)
            quit()
            tornDown.await(SHUTDOWN_WAIT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
        }, "nuvio-wayland-shutdown"),
    )

    val frames = object : SceneFrames {
        override val lock get() = scene.lock
        override fun latest() = scene.latest()
    }
    presenter = WindowPresenter(gpu, window.wlDisplay, window.wlSurface, surface, frames, BACKGROUND) {
        scene.onPresented()
    }


    val (fbWidth, fbHeight, scale) = window.framebuffer()
    WaylandHost.attach(gpu, window.wlDisplay, window.wlSurface, presenter::requestPresent)
    com.nuvio.app.wayland.player.ControlsLibrary.hostAttached()
    WaylandHost.setCursor = { name -> GlfwThread.post { sceneWindow.applyCss(name) } }
    WaylandHost.scale = scale
    EventQueue.invokeAndWait {
        AwtFocusBridge.install()
        scene = SceneHost(gpu, presenter.format, sceneWindow, fbWidth, fbHeight, scale, BACKGROUND, presenter::requestPresent)
        scene.textInputMethod = TextInputMethod(window.handle) { WaylandHost.scale }
        registerDesktopAppFullscreenToggle(
            // Only asks: the state follows the window when the compositor
            // resizes it (onResized), as upstream's follows its window.
            handler = { _ ->
                val target = !fullscreen.value
                GlfwThread.post { window.setFullscreen(target) }
            },
            isFullscreen = { _ -> fullscreen.value },
        )
        AwtFocusBridge.window?.let(::installDesktopAppFullscreenShortcuts)
        scene.setContent { WaylandAppContent(fullscreen.value) }
    }
    presenter.resize(fbWidth, fbHeight)
    // Fullscreen only once the window is on screen: asked for before it is
    // mapped, GLFW (with libdecor) may never map it, or not fullscreen it.
    if (startFullscreen) presenter.onFirstFrame = { GlfwThread.post { window.setFullscreen(true) } }
    presenter.start()
    window.show()
    log.i { "running natively on Wayland, ${gpu.deviceName}" }

    while (!quitting.get()) {
        glfwWaitEventsTimeout(EVENT_WAIT_SECONDS)
        GlfwThread.drain()
    }

    if (!window.isFullscreen && !window.isMaximized) {
        val (w, h) = window.windowedSize()
        DesktopWindowModeStorage.saveWindowedGeometry(DesktopWindowGeometry(0f, 0f, w.toFloat(), h.toFloat()))
    }
    val closing = System.nanoTime()
    // Closing the scene disposes the player surfaces, whose controllers then
    // dispose their players; anything still alive after that goes now, since
    // everything on the device has to before the device does.
    EventQueue.invokeAndWait { scene.close() }
    log.i { "scene closed after ${(System.nanoTime() - closing) / 1_000_000} ms, ${WaylandPlayerBridge.active.size} players open" }
    val deadline = System.nanoTime() + PLAYER_DISPOSE_WAIT_NANOS
    while (WaylandPlayerBridge.active.isNotEmpty() && System.nanoTime() < deadline) Thread.sleep(20)
    WaylandPlayerBridge.closeAll()
    com.nuvio.app.wayland.player.ControlsLibrary.shutdown()
    presenter.close()
    gpu.close()
    window.close()
    GlfwWindow.terminate()
    log.i { "closed in ${(System.nanoTime() - closing) / 1_000_000} ms" }
    tornDown.countDown()
    // During a JVM shutdown (a signal) exiting again would deadlock.
    if (!signalled.get()) exitProcess(0)
    while (true) Thread.sleep(Long.MAX_VALUE)
}

private const val EVENT_WAIT_SECONDS = 0.5
private const val SHUTDOWN_WAIT_SECONDS = 10L
private const val PLAYER_DISPOSE_WAIT_NANOS = 3_000_000_000L

/** What main()'s window shows, minus what only an AWT window can do. */
@Composable
private fun WaylandAppContent(isFullscreen: Boolean) {
    // main()'s player smoke harness: the player alone, on a source given at launch.
    val smokePlayerUrl = (System.getProperty("nuvio.desktop.smokePlayerUrl") ?: System.getenv("NUVIO_DESKTOP_SMOKE_PLAYER_URL"))
        ?.takeIf { it.isNotBlank() }
    if (smokePlayerUrl != null) {
        NuvioTheme {
            PlatformPlayerSurface(
                sourceUrl = smokePlayerUrl,
                modifier = Modifier.fillMaxSize(),
                onControllerReady = {},
                onSnapshot = {},
                onError = {},
            )
        }
        return
    }
    val appIconState by AppIconRepository.state.collectAsState()
    ProvideDesktopWindowInsets(isFullscreen = isFullscreen) {
        CompositionLocalProvider(
            LocalLaunchIcon provides appIconState.selected,
            LocalAppIconPreview provides ::windowsIconPreview,
        ) {
            MiddleClickAutoscroll { App() }
        }
    }
}
