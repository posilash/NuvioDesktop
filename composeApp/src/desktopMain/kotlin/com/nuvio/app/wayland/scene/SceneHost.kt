@file:OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)

package com.nuvio.app.wayland.scene

import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.TaskDispatchers
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.registerSkikoComposeImplementation
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import co.touchlab.kermit.Logger
import com.nuvio.app.wayland.gpu.GpuDevice
import com.nuvio.app.wayland.gpu.GpuImage
import com.nuvio.app.wayland.input.AwtFocusBridge
import com.nuvio.app.wayland.input.TextInputMethod
import com.nuvio.app.wayland.render.SceneFrames
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.swing.Swing
import org.jetbrains.skia.BackendRenderTarget
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.DirectContext
import org.jetbrains.skia.Surface
import org.jetbrains.skia.SurfaceColorFormat
import org.jetbrains.skia.SurfaceOrigin
import org.jetbrains.skia.SurfaceProps
import org.lwjgl.vulkan.VK
import org.lwjgl.vulkan.VK10.*
import java.awt.EventQueue
import java.awt.event.KeyEvent
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** What the scene needs from the window, which lives on the GLFW thread. */
internal interface SceneWindow {
    fun setPointerIcon(icon: PointerIcon)
    /** Whether the pointer is over something clickable: a hand where the scene's cursor is the default. */
    fun setOverClickable(over: Boolean)
    fun clipboardText(): String?
    fun setClipboardText(text: String)
    fun openUri(uri: String)
}

/**
 * The app's Compose scene, driven directly instead of through an AWT window.
 *
 * Everything here runs on the AWT event thread, as Compose Desktop does, so
 * Dispatchers.Main and every assumption the app makes about it hold. Frames
 * render into images on the shared device; the presenter copies the newest.
 * At most one frame is ahead of the presenter: a frame is rendered only once
 * the previous one was presented, which paces the scene by the compositor.
 */
internal class SceneHost(
    private val gpu: GpuDevice,
    private val format: Int,
    private val window: SceneWindow,
    width: Int,
    height: Int,
    scale: Float,
    private val background: Int,
    private val requestPresent: () -> Unit,
) : SceneFrames {
    private val log = Logger.withTag("WaylandScene")

    override val lock = ReentrantLock()

    private class Target(val image: GpuImage, val renderTarget: BackendRenderTarget, val surface: Surface) : AutoCloseable {
        override fun close() {
            surface.close()
            renderTarget.close()
            image.close()
        }
    }

    private var front: Target? = null
    private var back: Target? = null
    private val retired = mutableListOf<Target>()

    override fun latest(): GpuImage? = front?.image

    private val context: DirectContext
    private var density = Density(scale)
    private val windowInfo = object : WindowInfo {
        override var isWindowFocused by mutableStateOf(false)
        override var keyboardModifiers by mutableStateOf(PointerKeyboardModifiers())
        override var containerSize by mutableStateOf(IntSize(width, height))
        override val containerDpSize: DpSize get() = with(density) { containerSize.toSize().toDpSize() }
    }
    // Compose's text engine is pluggable; its own windows register Skiko's.
    private val fontFamilyResolver = run {
        registerSkikoComposeImplementation()
        createFontFamilyResolver()
    }
    private val inputModes = object : InputModeManager {
        override var inputMode: InputMode = InputMode.Keyboard
        override fun requestInputMode(inputMode: InputMode): Boolean {
            this.inputMode = inputMode
            return true
        }
    }
    private val recomposer: FrameRecomposer
    private val scene: ComposeScene
    private var size = IntSize(width, height)

    /** Input methods for the scene's text fields, set once the window exists. */
    var textInputMethod: TextInputMethod? = null

    // The hand over clickables (below). Declared before the scene, which
    // reports its semantics owners while it is being made.
    // Later owners are layers drawn above earlier ones (popups, dialogs).
    private val semanticsOwners = java.util.concurrent.CopyOnWriteArrayList<SemanticsOwner>()
    private var handShown = false
    private var lastLookupNanos = 0L
    private var lastLookupAt: Offset? = null
    private var lastScrollNanos = 0L
    private val handTimer = javax.swing.Timer(0) { updateHand(force = true) }.apply { isRepeats = false }

    private var wantFrame = true
    private var awaitingPresent = false
    private var closed = false

    init {
        check(EventQueue.isDispatchThread()) { "the scene runs on the AWT event thread" }
        val provider = VK.getFunctionProvider()
        context = DirectContext.makeVulkan(
            instancePtr = gpu.instance.address(),
            physicalDevicePtr = gpu.physicalDevice.address(),
            devicePtr = gpu.device.address(),
            queuePtr = gpu.hostQueue.address(),
            graphicsQueueIndex = gpu.graphics.index,
            instanceProcAddr = provider.getFunctionAddress("vkGetInstanceProcAddr"),
            deviceProcAddr = provider.getFunctionAddress("vkGetDeviceProcAddr"),
            apiVersion = gpu.apiVersion,
        )
        recomposer = FrameRecomposer(Dispatchers.Swing, ::requestFrame)
        scene = CanvasLayersComposeScene(
            frameRecomposer = recomposer,
            density = density,
            layoutDirection = LayoutDirection.Ltr,
            size = size,
            platformContext = platformContext(),
            invalidateLayout = ::requestFrame,
            invalidateDraw = ::requestFrame,
        )
    }

    fun setContent(content: @Composable () -> Unit) {
        scene.setContent(recomposer.compositionContext, content)
        requestFrame()
    }

    private fun platformContext() = object : PlatformContext {
        override val windowInfo: WindowInfo get() = this@SceneHost.windowInfo
        override val taskDispatchers = object : TaskDispatchers {
            override val Default: CoroutineDispatcher = Dispatchers.Default
            override val IO: CoroutineDispatcher = Dispatchers.IO
        }
        override val inputModeManager: InputModeManager get() = inputModes
        override val clipboard = SceneClipboard(window)
        override val uriHandler = object : androidx.compose.ui.platform.UriHandler {
            override fun openUri(uri: String) = window.openUri(uri)
        }
        override val fontFamilyResolver: FontFamily.Resolver get() = this@SceneHost.fontFamilyResolver
        override fun setPointerIcon(pointerIcon: PointerIcon) = window.setPointerIcon(pointerIcon)
        override fun requestFocus(): Boolean = true

        // The scene's semantics, for the hand cursor over clickables.
        override val semanticsOwnerListener = object : PlatformContext.SemanticsOwnerListener {
            override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) { semanticsOwners += semanticsOwner }
            override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) { semanticsOwners -= semanticsOwner }
            override fun onSemanticsChange(semanticsOwner: SemanticsOwner) = Unit
            override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) = Unit
        }

        // A focused text field's input method session (IME).
        override suspend fun startInputMethod(request: PlatformTextInputMethodRequest): Nothing =
            textInputMethod?.session(request) ?: awaitCancellation()
    }

    private var renderPosted = false
    private val requestPosted = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Any thread: the scene has something new to show. Only schedules; a
     * frame never renders inside the call, since Compose invalidates from
     * within a frame too.
     */
    fun requestFrame() {
        if (!EventQueue.isDispatchThread()) {
            if (requestPosted.compareAndSet(false, true)) {
                EventQueue.invokeLater {
                    requestPosted.set(false)
                    requestFrame()
                }
            }
            return
        }
        wantFrame = true
        scheduleRender()
    }

    /** Presenter thread: the last frame reached the screen. */
    fun onPresented() {
        EventQueue.invokeLater {
            awaitingPresent = false
            scheduleRender()
        }
    }

    private fun scheduleRender() {
        if (renderPosted || !wantFrame || awaitingPresent || closed) return
        renderPosted = true
        EventQueue.invokeLater {
            renderPosted = false
            if (!wantFrame || awaitingPresent || closed) return@invokeLater
            wantFrame = false
            runCatching { render() }.onFailure { log.e(it) { "frame failed" } }
        }
    }

    private fun render() {
        if (size.width <= 0 || size.height <= 0) return
        val target = back?.takeIf { it.image.width == size.width && it.image.height == size.height }
            ?: newTarget().also { back?.let(retired::add) }
        recomposer.performFrame(System.nanoTime())
        scene.measureAndLayout()
        val canvas = target.surface.canvas
        canvas.clear(background)
        scene.draw(canvas.asComposeCanvas())
        context.flush(target.surface)
        gpu.onHostQueue { context.submit(false) }
        textInputMethod?.sync()
        lock.withLock {
            val previous = front
            front = target
            back = previous?.takeIf { it.image.width == size.width && it.image.height == size.height }
            if (previous != null && back == null) retired += previous
        }
        awaitingPresent = true
        requestPresent()
        retire()
    }

    // Targets of an old size, once nothing can still be reading them.
    private fun retire() {
        if (retired.isEmpty()) return
        lock.withLock {
            gpu.onHostQueue { vkQueueWaitIdle(gpu.hostQueue) }
            retired.forEach(Target::close)
            retired.clear()
        }
    }

    private fun newTarget(): Target {
        val image = GpuImage(gpu, size.width, size.height, format, TARGET_USAGE)
        val renderTarget = BackendRenderTarget.makeVulkan(
            width = size.width,
            height = size.height,
            imagePtr = image.image,
            imageTiling = VK_IMAGE_TILING_OPTIMAL,
            imageLayout = VK_IMAGE_LAYOUT_UNDEFINED,
            format = format,
            imageUsageFlags = TARGET_USAGE,
            sampleCnt = 1,
            levelCnt = 1,
        )
        val colorFormat = if (format == VK_FORMAT_B8G8R8A8_UNORM) SurfaceColorFormat.BGRA_8888 else SurfaceColorFormat.RGBA_8888
        val surface = Surface.makeFromBackendRenderTarget(
            context, renderTarget, SurfaceOrigin.TOP_LEFT, colorFormat, ColorSpace.sRGB, SurfaceProps(),
        ) ?: error("Skia cannot render into the window's format")
        return Target(image, renderTarget, surface)
    }

    fun resize(width: Int, height: Int, scale: Float) {
        size = IntSize(width, height)
        scene.size = size
        density = Density(scale)
        scene.density = density
        windowInfo.containerSize = size
        requestFrame()
    }

    // -- Input, already on the event thread. --------------------------------

    private var buttons = 0
    private var position = Offset.Zero
    private var modifiers = 0

    fun setFocused(focused: Boolean) {
        windowInfo.isWindowFocused = focused
        AwtFocusBridge.setFocused(focused)
        requestFrame()
    }

    // -- The hand over clickables, as upstream's ClickableHandCursor finds it. --


    private fun scheduleHand(delayMs: Int) {
        handTimer.initialDelay = delayMs.coerceAtLeast(1)
        handTimer.restart()
    }

    private fun onPointerActivity(type: PointerEventType) {
        val now = System.nanoTime()
        when {
            type == PointerEventType.Scroll -> {
                // No semantics walk while the wheel turns; once after it rests.
                lastScrollNanos = now
                scheduleHand(HAND_WHEEL_QUIET_MS)
            }
            type == PointerEventType.Exit || buttons != 0 -> {
                handTimer.stop()
                lastLookupAt = null
                showHand(false)
            }
            type == PointerEventType.Move -> {
                val sinceScroll = now - lastScrollNanos
                if (sinceScroll < HAND_WHEEL_QUIET_MS * 1_000_000L) {
                    scheduleHand((HAND_WHEEL_QUIET_MS - sinceScroll / 1_000_000L).toInt())
                    return
                }
                val sinceLookup = now - lastLookupNanos
                if (sinceLookup < HAND_THROTTLE_MS * 1_000_000L) {
                    scheduleHand((HAND_THROTTLE_MS - sinceLookup / 1_000_000L).toInt())
                    return
                }
                handTimer.stop()
                updateHand(force = false)
            }
            else -> {
                handTimer.stop()
                updateHand(force = true)
            }
        }
    }

    private fun updateHand(force: Boolean) {
        if (closed || buttons != 0) return
        val at = position
        val previous = lastLookupAt
        val minMove = HAND_MIN_MOVE_DP * density.density
        if (!force && previous != null && kotlin.math.abs(at.x - previous.x) < minMove && kotlin.math.abs(at.y - previous.y) < minMove) return
        lastLookupNanos = System.nanoTime()
        lastLookupAt = at
        showHand(isOverClickable(at))
    }

    private fun showHand(over: Boolean) {
        if (over == handShown) return
        handShown = over
        window.setOverClickable(over)
    }

    private fun isOverClickable(at: Offset): Boolean {
        val target = runCatching {
            val owner = semanticsOwners.lastOrNull { it.rootSemanticsNode.boundsInWindow.contains(at) } ?: return false
            findClickable(owner.rootSemanticsNode, at)
        }.getOrNull() ?: return false
        val config = target.config
        return !config.contains(SemanticsProperties.Disabled) &&
            !config.contains(SemanticsProperties.EditableText) &&
            !config.contains(SemanticsActions.SetText)
    }

    /** The deepest clickable node under [at], preferring children drawn last (on top). */
    private fun findClickable(node: SemanticsNode, at: Offset): SemanticsNode? {
        val children = node.children
        for (index in children.indices.reversed()) {
            val child = children[index]
            if (child.boundsInWindow.contains(at)) findClickable(child, at)?.let { return it }
        }
        return node.takeIf { it.config.contains(SemanticsActions.OnClick) }
    }

    fun pointerMoved(x: Double, y: Double) {
        position = Offset(x.toFloat(), y.toFloat())
        sendPointer(PointerEventType.Move)
    }

    fun pointerEntered(entered: Boolean) {
        sendPointer(if (entered) PointerEventType.Enter else PointerEventType.Exit)
    }

    /** [index] is GLFW's: left, right, middle, back, forward. */
    fun pointerButton(index: Int, pressed: Boolean, awtModifiers: Int) {
        if (index !in 0..4) return
        modifiers = awtModifiers
        buttons = if (pressed) buttons or (1 shl index) else buttons and (1 shl index).inv()
        sendPointer(if (pressed) PointerEventType.Press else PointerEventType.Release, PointerButton(index))
    }

    fun scroll(dx: Double, dy: Double) {
        // GLFW reports scrolling up/left as positive, Compose expects the opposite.
        sendPointer(PointerEventType.Scroll, scrollDelta = Offset(-dx.toFloat(), -dy.toFloat()))
    }

    private fun sendPointer(type: PointerEventType, button: PointerButton? = null, scrollDelta: Offset = Offset.Zero) {
        scene.sendPointerEvent(
            eventType = type,
            position = position,
            scrollDelta = scrollDelta,
            timeMillis = System.nanoTime() / 1_000_000,
            type = PointerType.Mouse,
            buttons = PointerButtons(
                isPrimaryPressed = buttons and 1 != 0,
                isSecondaryPressed = buttons and 2 != 0,
                isTertiaryPressed = buttons and 4 != 0,
                isBackPressed = buttons and 8 != 0,
                isForwardPressed = buttons and 16 != 0,
            ),
            keyboardModifiers = keyboardModifiers(),
            button = button,
        )
        // After Compose handled it, so its own cursor choice is in place.
        onPointerActivity(type)
    }

    private fun keyboardModifiers() = PointerKeyboardModifiers(
        isCtrlPressed = modifiers and java.awt.event.InputEvent.CTRL_DOWN_MASK != 0,
        isMetaPressed = modifiers and java.awt.event.InputEvent.META_DOWN_MASK != 0,
        isAltPressed = modifiers and java.awt.event.InputEvent.ALT_DOWN_MASK != 0,
        isShiftPressed = modifiers and java.awt.event.InputEvent.SHIFT_DOWN_MASK != 0,
    )

    /** An AWT key event: offered to the app's AWT dispatchers first, as AWT does, then to Compose. */
    fun key(event: KeyEvent) {
        modifiers = event.modifiersEx
        windowInfo.keyboardModifiers = keyboardModifiers()
        if (AwtFocusBridge.offer(event)) return
        scene.sendKeyEvent(composeKeyEvent(event))
    }

    // Compose Desktop's own conversion of an AWT key event, which the app's
    // shortcut code reads back with awtEventOrNull.
    private fun composeKeyEvent(event: KeyEvent) = androidx.compose.ui.input.key.KeyEvent(
        key = Key(event.keyCode, if (event.keyLocation == KeyEvent.KEY_LOCATION_UNKNOWN) KeyEvent.KEY_LOCATION_STANDARD else event.keyLocation),
        type = when (event.id) {
            KeyEvent.KEY_PRESSED -> KeyEventType.KeyDown
            KeyEvent.KEY_RELEASED -> KeyEventType.KeyUp
            else -> KeyEventType.Unknown
        },
        codePoint = event.keyChar.code,
        isCtrlPressed = event.isControlDown,
        isMetaPressed = event.isMetaDown,
        isAltPressed = event.isAltDown,
        isShiftPressed = event.isShiftDown,
        nativeEvent = event,
    )

    fun close() {
        closed = true
        handTimer.stop()
        scene.close()
        recomposer.close()
        lock.withLock {
            gpu.onHostQueue { vkQueueWaitIdle(gpu.hostQueue) }
            listOfNotNull(front, back).forEach(Target::close)
            retired.forEach(Target::close)
            front = null
            back = null
            retired.clear()
        }
        gpu.onHostQueue { context.close() }
    }

    private companion object {
        // Upstream's ClickableHandCursor timings.
        const val HAND_THROTTLE_MS = 32
        const val HAND_WHEEL_QUIET_MS = 120
        const val HAND_MIN_MOVE_DP = 2f
        // Skia wraps a VkImage only with both transfer bits (GrVkGpu check_image_info).
        const val TARGET_USAGE = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT or VK_IMAGE_USAGE_TRANSFER_SRC_BIT or
            VK_IMAGE_USAGE_TRANSFER_DST_BIT or VK_IMAGE_USAGE_SAMPLED_BIT
    }
}
