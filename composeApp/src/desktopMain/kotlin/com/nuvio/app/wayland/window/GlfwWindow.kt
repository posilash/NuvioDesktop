package com.nuvio.app.wayland.window

import org.lwjgl.glfw.GLFW.*
import org.lwjgl.glfw.GLFWErrorCallback
import org.lwjgl.glfw.GLFWNativeWayland
import org.lwjgl.glfw.GLFWVulkan
import org.lwjgl.system.Configuration
import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.system.MemoryUtil.NULL
import org.lwjgl.vulkan.VkInstance
import co.touchlab.kermit.Logger

/** Window events, delivered on the GLFW thread. Positions are in framebuffer pixels. */
internal interface WindowListener {
    fun onResized(width: Int, height: Int, scale: Float)
    fun onPointerMoved(x: Double, y: Double)
    fun onPointerButton(button: Int, pressed: Boolean, mods: Int)
    fun onScroll(dx: Double, dy: Double)
    fun onPointerEntered(entered: Boolean)
    fun onKey(key: Int, scancode: Int, action: Int, mods: Int)
    fun onCharacter(codePoint: Int)
    fun onFocusChanged(focused: Boolean)
    fun onMaximizedChanged(maximized: Boolean)
    fun onCloseRequested()
}

/** The app's toplevel: a native Wayland window with no client API; Vulkan presents to it. */
internal class GlfwWindow(
    title: String,
    widthDp: Int,
    heightDp: Int,
    maximized: Boolean,
    private val listener: WindowListener,
) : AutoCloseable {
    val handle: Long

    init {
        check(GlfwThread.isCurrent) { "the window must be created on the GLFW thread" }
        glfwDefaultWindowHints()
        glfwWindowHint(GLFW_CLIENT_API, GLFW_NO_API)
        glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE)
        glfwWindowHint(GLFW_MAXIMIZED, if (maximized) GLFW_TRUE else GLFW_FALSE)
        // The buffer carries the output's physical pixels, at fractional scales too.
        glfwWindowHint(GLFW_SCALE_FRAMEBUFFER, GLFW_TRUE)
        // The desktop entry's StartupWMClass, which compositors match app ids against.
        glfwWindowHintString(GLFW_WAYLAND_APP_ID, APP_ID)
        handle = glfwCreateWindow(widthDp, heightDp, title, NULL, NULL)
        check(handle != NULL) { "glfwCreateWindow failed" }
        glfwSetWindowSizeLimits(handle, MIN_WIDTH, MIN_HEIGHT, GLFW_DONT_CARE, GLFW_DONT_CARE)
        installCallbacks()
    }

    val wlDisplay: Long get() = GLFWNativeWayland.glfwGetWaylandDisplay()
    val wlSurface: Long get() = GLFWNativeWayland.glfwGetWaylandWindow(handle)

    fun show() = glfwShowWindow(handle)

    fun createSurface(instance: VkInstance): Long = stackPush().use { s ->
        val surface = s.mallocLong(1)
        val result = GLFWVulkan.glfwCreateWindowSurface(instance, handle, null, surface)
        check(result == 0) { "glfwCreateWindowSurface failed: VkResult $result" }
        surface.get(0)
    }

    /** Framebuffer size in pixels and the output scale, read on the GLFW thread. */
    fun framebuffer(): Triple<Int, Int, Float> = stackPush().use { s ->
        val w = s.mallocInt(1)
        val h = s.mallocInt(1)
        glfwGetFramebufferSize(handle, w, h)
        val sx = s.mallocFloat(1)
        val sy = s.mallocFloat(1)
        glfwGetWindowContentScale(handle, sx, sy)
        Triple(w.get(0), h.get(0), sx.get(0))
    }

    val isMaximized: Boolean get() = glfwGetWindowAttrib(handle, GLFW_MAXIMIZED) == GLFW_TRUE
    val isFullscreen: Boolean get() = glfwGetWindowMonitor(handle) != NULL
    val isFocused: Boolean get() = glfwGetWindowAttrib(handle, GLFW_FOCUSED) == GLFW_TRUE

    /**
     * Whether the window is fullscreen, as the compositor has it: it fills a
     * monitor. GLFW only knows what it asked for, and the compositor can end
     * fullscreen (another window taking over, its own key binding) or start it.
     */
    fun fillsAMonitor(width: Int, height: Int): Boolean {
        val monitors = glfwGetMonitors() ?: return false
        return (0 until monitors.limit()).any { i ->
            glfwGetVideoMode(monitors.get(i))?.let { it.width() == width && it.height() == height } == true
        }
    }

    fun setFullscreen(fullscreen: Boolean) {
        val (width, height) = framebuffer()
        if (fullscreen == fillsAMonitor(width, height) && fullscreen == isFullscreen) return
        // Wayland has no window position; the compositor fullscreens on the
        // output the window is on whatever monitor is named, which GLFW
        // requires and the protocol only treats as a preference.
        val monitor = glfwGetPrimaryMonitor()
        val mode = glfwGetVideoMode(monitor) ?: return
        if (fullscreen) {
            glfwSetWindowMonitor(handle, monitor, 0, 0, mode.width(), mode.height(), GLFW_DONT_CARE)
        } else {
            // GLFW asks the compositor to leave fullscreen only if it thinks the
            // window is fullscreen, not when the compositor made it so.
            if (!isFullscreen) glfwSetWindowMonitor(handle, monitor, 0, 0, mode.width(), mode.height(), GLFW_DONT_CARE)
            glfwSetWindowMonitor(handle, NULL, 0, 0, restoreWidth, restoreHeight, GLFW_DONT_CARE)
            if (restoreMaximized) glfwMaximizeWindow(handle)
        }
    }

    /** The compositor ended fullscreen: GLFW, which asked for it, still thinks it is. */
    fun forgetFullscreen() {
        if (isFullscreen) glfwSetWindowMonitor(handle, NULL, 0, 0, restoreWidth, restoreHeight, GLFW_DONT_CARE)
    }

    private var restoreWidth = widthDp
    private var restoreHeight = heightDp
    private var restoreMaximized = maximized

    /** Logical (dp) size while floating, for restoring it. */
    fun windowedSize(): Pair<Int, Int> = restoreWidth to restoreHeight

    fun setTitle(title: String) = glfwSetWindowTitle(handle, title)

    fun requestClose() = glfwSetWindowShouldClose(handle, true)

    val shouldClose: Boolean get() = glfwWindowShouldClose(handle)

    private fun installCallbacks() {
        // Pointer positions arrive in surface coordinates; the scene works in
        // buffer pixels, and at fractional scales the two differ.
        fun toPixels(x: Double, y: Double): Pair<Double, Double> = stackPush().use { s ->
            val ww = s.mallocInt(1); val wh = s.mallocInt(1)
            val fw = s.mallocInt(1); val fh = s.mallocInt(1)
            glfwGetWindowSize(handle, ww, wh)
            glfwGetFramebufferSize(handle, fw, fh)
            val sx = if (ww.get(0) > 0) fw.get(0).toDouble() / ww.get(0) else 1.0
            val sy = if (wh.get(0) > 0) fh.get(0).toDouble() / wh.get(0) else 1.0
            x * sx to y * sy
        }
        glfwSetFramebufferSizeCallback(handle) { _, _, _ ->
            val (w, h, scale) = framebuffer()
            listener.onResized(w, h, scale)
        }
        glfwSetWindowContentScaleCallback(handle) { _, _, _ ->
            val (w, h, scale) = framebuffer()
            listener.onResized(w, h, scale)
        }
        glfwSetWindowSizeCallback(handle) { _, w, h ->
            if (!isFullscreen && !isMaximized && w > 0 && h > 0) {
                restoreWidth = w
                restoreHeight = h
            }
        }
        glfwSetCursorPosCallback(handle) { _, x, y ->
            val (px, py) = toPixels(x, y)
            listener.onPointerMoved(px, py)
        }
        glfwSetMouseButtonCallback(handle) { _, button, action, mods ->
            listener.onPointerButton(button, action == GLFW_PRESS, mods)
        }
        glfwSetScrollCallback(handle) { _, dx, dy -> listener.onScroll(dx, dy) }
        glfwSetCursorEnterCallback(handle) { _, entered -> listener.onPointerEntered(entered) }
        glfwSetKeyCallback(handle) { _, key, scancode, action, mods -> listener.onKey(key, scancode, action, mods) }
        glfwSetCharCallback(handle) { _, codePoint -> listener.onCharacter(codePoint) }
        glfwSetWindowFocusCallback(handle) { _, focused -> listener.onFocusChanged(focused) }
        glfwSetWindowMaximizeCallback(handle) { _, maximized ->
            if (!isFullscreen) restoreMaximized = maximized
            listener.onMaximizedChanged(maximized)
        }
        glfwSetWindowCloseCallback(handle) { _ ->
            // The app decides (it may hide to the tray); the window stays until told.
            glfwSetWindowShouldClose(handle, false)
            listener.onCloseRequested()
        }
    }

    override fun close() {
        glfwDestroyWindow(handle)
    }

    companion object {
        const val APP_ID = "com-nuvio-app-MainKt"
        private const val MIN_WIDTH = 640
        private const val MIN_HEIGHT = 400
        private const val STACK_SIZE_KIB = 512
        private val log = Logger.withTag("WaylandWindow")

        /** Initializes GLFW for Wayland on the current thread, which becomes the GLFW thread. */
        fun initialize() {
            // Vulkan setup builds large structures on LWJGL's per-thread stack,
            // whose 64 KiB default creating an instance's capabilities outgrows.
            Configuration.STACK_SIZE.set(STACK_SIZE_KIB)
            GlfwThread.bind()
            GLFWErrorCallback.create { code, description ->
                log.w { "GLFW error $code: ${GLFWErrorCallback.getDescription(description)}" }
            }.set()
            glfwInitHint(GLFW_PLATFORM, GLFW_PLATFORM_WAYLAND)
            check(glfwInit()) { "GLFW could not connect to the Wayland compositor" }
            check(GLFWVulkan.glfwVulkanSupported()) { "no Vulkan loader or driver" }
        }

        fun terminate() {
            glfwTerminate()
            glfwSetErrorCallback(null)?.free()
        }
    }
}
