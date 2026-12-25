package com.nuvio.app.wayland.player

import androidx.compose.ui.unit.IntRect
import co.touchlab.kermit.Logger
import com.nuvio.app.wayland.WaylandHost
import com.nuvio.app.wayland.gpu.GpuDevice
import com.nuvio.app.wayland.gpu.Vk
import com.nuvio.app.wayland.gpu.vkCheck
import com.nuvio.app.wayland.mpv.Mpv
import com.nuvio.app.wayland.wl.ColorDescription
import com.nuvio.app.wayland.wl.Subsurface
import com.nuvio.app.wayland.wl.SurfaceColor
import org.lwjgl.vulkan.EXTSwapchainColorspace
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.KHRSurface.*
import org.lwjgl.vulkan.KHRSwapchain.*
import org.lwjgl.vulkan.KHRWaylandSurface
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VkClearColorValue
import org.lwjgl.vulkan.VkCommandBufferBeginInfo
import org.lwjgl.vulkan.VkPresentInfoKHR
import org.lwjgl.vulkan.VkSurfaceCapabilitiesKHR
import org.lwjgl.vulkan.VkSurfaceFormatKHR
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR
import org.lwjgl.vulkan.VkWaylandSurfaceCreateInfoKHR
import java.lang.foreign.Arena
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.foreign.MemorySegment
import java.util.concurrent.locks.LockSupport
import kotlin.math.roundToInt

/**
 * A player's video: its own subsurface below the window, which mpv renders
 * into directly (the swapchain images are mpv's render targets), on its own
 * thread, as frames come.
 *
 * Every binary semaphore stays with the host: mpv waits on and signals
 * timeline values only, so a render that fails, which may or may not have
 * touched its semaphores (render_vk.h leaves that open), cannot leave a
 * binary semaphore in an unknown state.
 */
internal class VideoOutput(private val mpv: Mpv) : AutoCloseable {
    private val log = Logger.withTag("WaylandVideo")
    private val gpu: GpuDevice = WaylandHost.gpu
    private val subsurface = Subsurface(WaylandHost.globals, WaylandHost.wlSurface, above = false)
    private val vkSurface: Long = stackPush().use { s ->
        val handle = s.mallocLong(1)
        vkCheck(
            KHRWaylandSurface.vkCreateWaylandSurfaceKHR(
                gpu.instance,
                VkWaylandSurfaceCreateInfoKHR.calloc(s)
                    .sType(KHRWaylandSurface.VK_STRUCTURE_TYPE_WAYLAND_SURFACE_CREATE_INFO_KHR)
                    .display(WaylandHost.wlDisplay)
                    .surface(subsurface.surface.address()),
                null, handle,
            ),
            "vkCreateWaylandSurfaceKHR",
        )
        handle.get(0)
    }
    private val render = mpv.RenderContext(gpu, WaylandHost.wlDisplay) { wake() }

    // With a colour manager the surface is always pass-through and described
    // by us (no description is sRGB), so a driver never attaches its own.
    private val color: SurfaceColor? = WaylandHost.globals.takeIf { it.colorManager != MemorySegment.NULL }
        ?.let { SurfaceColor(it, subsurface.surface) }
    private var description: ColorDescription? = null
    private var colorDecided = false

    private val pool = Vk.commandPool(gpu)
    private val commands = Vk.commandBuffer(gpu, pool)
    private val commandsDone = Vk.fence(gpu, signaled = true)
    // An acquire semaphore is free again once the submit that waited on it
    // has run, which is when [ready] reaches the value that submit signalled.
    private val acquired = LongArray(ACQUIRE_SEMAPHORES) { Vk.semaphore(gpu) }
    private val acquiredUntil = LongArray(ACQUIRE_SEMAPHORES)
    private var nextAcquire = 0
    private val ready = Vk.semaphore(gpu, timeline = true)
    private val rendered = Vk.semaphore(gpu, timeline = true)
    private var readyValue = 0L
    private var renderedValue = 0L
    private val fbo: MemorySegment = Arena.ofAuto().allocate(Mpv.FBO_SIZE)

    private var swapchain = VK_NULL_HANDLE
    private var images = LongArray(0)
    private var presentable = LongArray(0)
    private var format = VK_FORMAT_B8G8R8A8_UNORM
    private var colorSpace = VK_COLOR_SPACE_SRGB_NONLINEAR_KHR
    private var width = 0
    private var height = 0
    private val usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT or VK_IMAGE_USAGE_TRANSFER_DST_BIT

    @Volatile private var bounds: IntRect? = null
    @Volatile private var frameDue = false
    @Volatile private var layoutChanged = false
    @Volatile private var running = true
    private val thread = Thread(::run, "nuvio-wayland-video")

    /** Called once the first frame of a file is on screen. */
    @Volatile var onFirstFrame: (() -> Unit)? = null
    private var frameShown = false
    private var presented = 0L

    /** Event thread: where the player is now, or null when it is not on screen. */
    fun place(bounds: IntRect?) {
        this.bounds = bounds
        layoutChanged = true
        wake()
    }

    /** A new file: the next frame shown is its first, and its colours are decided anew. */
    fun resetFirstFrame() {
        frameShown = false
        colorDecided = false
    }

    /** Event thread: an option or video parameter the colours depend on changed. */
    fun colorInputsChanged() {
        colorDecided = false
        wake()
    }

    // Target options this output set in mpv, with the value set. A different
    // value is the user's (their config or a profile), and wins.
    private val written = HashMap<String, String>()

    /** The user's value of a target option: "auto" where only this output has set it. */
    private fun userValue(name: String): String? {
        val value = mpv.string(name) ?: return null
        if (written[name] == value) return "auto"
        written.remove(name)
        return value
    }

    private fun setTarget(name: String, value: String) {
        if (mpv.set(name, value) >= 0) written[name] = value
    }

    /** Puts back what the user had ("auto") where this output set a target option. */
    private fun restoreTargets() {
        for ((name, value) in written) {
            if (mpv.string(name) == value) mpv.set(name, "auto")
        }
        written.clear()
    }

    /**
     * The surface's colours, as standalone mpv on Wayland decides them for its
     * window: with target-colorspace-hint on and hint mode source, HDR video
     * is shown as it is and described to the compositor, which maps it to the
     * display; the user's target-prim, target-trc and target-peak take the
     * place of the source's. mpv renders to the same target. Null is sRGB.
     * Decided once video-params can be read, which is not before the first
     * frame.
     */
    private fun decideColor(): ColorDescription? {
        val gamma = mpv.string("video-params/gamma") ?: return null
        val sourcePrimaries = mpv.string("video-params/primaries") ?: return null
        colorDecided = true
        val hint = mpv.string("target-colorspace-hint")
        val hintOn = hint == "yes" || (hint == "auto" && color != null)
        // Hint mode target would describe the display's own colour space,
        // which the render API does not know; such a surface stays sRGB.
        if (color == null || !hintOn || mpv.string("target-colorspace-hint-mode") == "target") {
            restoreTargets()
            return null
        }
        val userPrimaries = userValue("target-prim") ?: "auto"
        val userTransfer = userValue("target-trc") ?: "auto"
        val primariesName = if (userPrimaries == "auto") sourcePrimaries else userPrimaries
        val transferName = if (userTransfer == "auto") gamma else userTransfer
        val transfer = when (transferName) {
            "pq" -> SurfaceColor.TF_PQ
            "hlg" -> SurfaceColor.TF_HLG
            else -> null
        }
        if (transfer == null) {
            // SDR output: the surface keeps its sRGB.
            restoreTargets()
            return null
        }
        val primaries = SurfaceColor.PRIMARIES[primariesName]
        if (primaries == null || !SurfaceColor.supports(WaylandHost.globals, primaries, transfer)) {
            log.i { "HDR video ($primariesName/$transferName) is tone mapped: the compositor cannot take it as it is" }
            restoreTargets()
            return null
        }
        if (userPrimaries == "auto") setTarget("target-prim", primariesName)
        if (userTransfer == "auto") setTarget("target-trc", transferName)

        fun d(name: String) = mpv.double("video-params/$name") ?: 0.0
        val mastering = listOf("red-x", "red-y", "green-x", "green-y", "blue-x", "blue-y", "white-x", "white-y")
            .map { d("prim-$it") }
            .takeIf { p -> p.all { it > 0.0 } }
        val sourcePeak = d("max-luma")
        val targetPeak = mpv.string("target-peak")?.toDoubleOrNull()?.takeIf { it > 0.0 }
        val peak = targetPeak ?: sourcePeak
        var maxCll = d("max-cll")
        var maxFall = d("max-fall")
        // Tone mapped down to the target peak: the content is no brighter than it.
        if (targetPeak != null && sourcePeak > targetPeak) {
            maxCll = targetPeak
            maxFall = 0.0
        }
        if (maxCll <= 0.0) maxCll = peak
        if (maxFall > maxCll) maxFall = 0.0
        return ColorDescription(
            primaries = primaries,
            transfer = transfer,
            minLuminance = 0.0,
            // PQ is absolute: 0 to 10000 cd/m², SDR white at 203. HLG keeps the compositor's defaults.
            maxLuminance = if (transfer == SurfaceColor.TF_PQ) 10000 else null,
            referenceLuminance = REFERENCE_WHITE,
            mastering = mastering,
            masteringMinLuminance = d("min-luma"),
            masteringMaxLuminance = peak.roundToInt(),
            maxCll = maxCll.roundToInt(),
            maxFall = maxFall.roundToInt(),
        )
    }

    private fun wake() {
        frameDue = true
        LockSupport.unpark(thread)
    }

    private fun run() {
        while (running) {
            if (!frameDue && !layoutChanged) {
                LockSupport.park()
                continue
            }
            frameDue = false
            runCatching { step() }
                .onSuccess { failing = false }
                .onFailure {
                    // Logged once per run of failures; a frame comes every refresh.
                    if (!failing) log.e(it) { "video frame failed" }
                    failing = true
                }
        }
    }

    private var failing = false

    private fun step() = stackPush().use { s ->
        val area = bounds
        if (layoutChanged) {
            layoutChanged = false
            if (area == null || area.width <= 1 || area.height <= 1) {
                destroySwapchain()
                subsurface.hide()
                return
            }
            val scale = WaylandHost.scale
            if (subsurface.place(
                    (area.left / scale).roundToInt(),
                    (area.top / scale).roundToInt(),
                    (area.width / scale).roundToInt(),
                    (area.height / scale).roundToInt(),
                )
            ) {
                WaylandHost.requestWindowCommit()
            }
            if (area.width != width || area.height != height || swapchain == VK_NULL_HANDLE) {
                try {
                    createSwapchain(s, area.width, area.height)
                } catch (e: Exception) {
                    // Tried again with the next frame, not left black for the rest of playback.
                    layoutChanged = true
                    throw e
                }
            }
            draw(s)
            return
        }
        if (swapchain == VK_NULL_HANDLE) return
        if (render.update() and UPDATE_FRAME == 0L) return
        draw(s)
    }

    /** Settles the surface's colours before a frame is drawn, rebuilding the swapchain between 8 and 10 bits. */
    private fun settleColor(s: MemoryStack) {
        if (colorDecided) return
        val wanted = decideColor()
        if (!colorDecided || wanted == description) return
        val described = when {
            wanted != null -> color?.describe(wanted) == true
            description != null -> { color?.describe(null); false }
            else -> false
        }
        if (wanted != null && !described) restoreTargets()
        val wasDescribed = description != null
        description = if (described) wanted else null
        if (described != wasDescribed) createSwapchain(s, width, height)
        log.i { if (described) "video is HDR, described to the compositor: $wanted" else "video is SDR" }
    }

    private fun draw(s: MemoryStack) {
        settleColor(s)
        val slot = nextAcquire
        awaitTimeline(ready, acquiredUntil[slot])
        val acquireSemaphore = acquired[slot]
        val index = s.mallocInt(1)
        when (val r = vkAcquireNextImageKHR(gpu.device, swapchain, ACQUIRE_TIMEOUT_NANOS, acquireSemaphore, VK_NULL_HANDLE, index)) {
            VK_SUCCESS, VK_SUBOPTIMAL_KHR -> Unit
            VK_ERROR_OUT_OF_DATE_KHR -> { width = 0; layoutChanged = true; return }
            VK_TIMEOUT, VK_NOT_READY -> return
            else -> vkCheck(r, "vkAcquireNextImageKHR")
        }
        val image = images[index.get(0)]
        // The acquire becomes a timeline value mpv can wait on.
        Vk.submit(gpu, waits = listOf(Vk.Sem(acquireSemaphore)), signals = listOf(Vk.Sem(ready, ++readyValue)))
        acquiredUntil[slot] = readyValue
        nextAcquire = (slot + 1) % ACQUIRE_SEMAPHORES

        fbo.set(JAVA_LONG, 0, image)
        fbo.set(JAVA_INT, 8, format)
        fbo.set(JAVA_INT, 12, usage)
        fbo.set(JAVA_INT, 16, width)
        fbo.set(JAVA_INT, 20, height)
        fbo.set(JAVA_INT, 24, VK_IMAGE_LAYOUT_UNDEFINED)
        fbo.set(JAVA_INT, 28, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR)
        fbo.set(JAVA_LONG, 32, ready)
        fbo.set(JAVA_LONG, 40, readyValue)
        fbo.set(JAVA_LONG, 48, rendered)
        fbo.set(JAVA_LONG, 56, renderedValue + 1)
        val result = render.render(fbo)
        val done = presentable[index.get(0)]
        if (result >= 0) {
            renderedValue++
            Vk.submit(gpu, waits = listOf(Vk.Sem(rendered, renderedValue)), signals = listOf(Vk.Sem(done)))
        } else {
            log.w { "mpv could not render (${result}); showing black" }
            clear(s, image, done)
        }
        val present = VkPresentInfoKHR.calloc(s)
            .sType(VK_STRUCTURE_TYPE_PRESENT_INFO_KHR)
            .pWaitSemaphores(s.longs(done))
            .swapchainCount(1)
            .pSwapchains(s.longs(swapchain))
            .pImageIndices(s.ints(index.get(0)))
        when (val r = gpu.onHostQueue { vkQueuePresentKHR(gpu.hostQueue, present) }) {
            VK_SUCCESS -> Unit
            VK_SUBOPTIMAL_KHR, VK_ERROR_OUT_OF_DATE_KHR -> { width = 0; layoutChanged = true }
            else -> vkCheck(r, "vkQueuePresentKHR")
        }
        render.reportSwap()
        if (result >= 0) presented++
        if (result >= 0 && !frameShown && mpv.string("video-params/w") != null) {
            frameShown = true
            log.i {
                "first video frame on screen: ${mpv.string("video-params/w")}x${mpv.string("video-params/h")} " +
                    "${mpv.string("video-params/hw-pixelformat") ?: mpv.string("video-params/pixelformat")}, " +
                    "hwdec ${mpv.string("hwdec-current")}, ${mpv.string("video-params/primaries")}/${mpv.string("video-params/gamma")}"
            }
            onFirstFrame?.invoke()
        }
    }

    private fun clear(s: MemoryStack, image: Long, signal: Long) {
        vkWaitForFences(gpu.device, commandsDone, true, Long.MAX_VALUE)
        vkResetFences(gpu.device, commandsDone)
        vkResetCommandBuffer(commands, 0)
        vkBeginCommandBuffer(
            commands,
            VkCommandBufferBeginInfo.calloc(s).sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT),
        )
        Vk.barrier(s, commands, image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT)
        vkCmdClearColorImage(commands, image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            VkClearColorValue.calloc(s).float32(3, 1f), Vk.colorRange(s))
        Vk.barrier(s, commands, image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
            VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0)
        vkEndCommandBuffer(commands)
        Vk.submit(gpu, waits = listOf(Vk.Sem(ready, readyValue)), commands = commands, signals = listOf(Vk.Sem(signal)), fence = commandsDone)
    }

    private fun createSwapchain(s: MemoryStack, w: Int, h: Int) {
        val caps = VkSurfaceCapabilitiesKHR.malloc(s)
        vkCheck(vkGetPhysicalDeviceSurfaceCapabilitiesKHR(gpu.physicalDevice, vkSurface, caps), "surface capabilities")
        val formats = run {
            val n = s.mallocInt(1)
            vkCheck(vkGetPhysicalDeviceSurfaceFormatsKHR(gpu.physicalDevice, vkSurface, n, null), "surface formats")
            val list = VkSurfaceFormatKHR.malloc(n.get(0), s)
            vkCheck(vkGetPhysicalDeviceSurfaceFormatsKHR(gpu.physicalDevice, vkSurface, n, list), "surface formats")
            (0 until n.get(0)).map { list.get(it).format() to list.get(it).colorSpace() }
        }
        val wantedSpace = if (color != null) EXTSwapchainColorspace.VK_COLOR_SPACE_PASS_THROUGH_EXT else VK_COLOR_SPACE_SRGB_NONLINEAR_KHR
        val candidates = if (description != null) {
            listOf(VK_FORMAT_A2B10G10R10_UNORM_PACK32, VK_FORMAT_A2R10G10B10_UNORM_PACK32)
        } else {
            listOf(VK_FORMAT_B8G8R8A8_UNORM, VK_FORMAT_R8G8B8A8_UNORM)
        }
        val chosen = candidates.firstNotNullOfOrNull { f -> formats.firstOrNull { it.first == f && it.second == wantedSpace } }
            ?: formats.firstOrNull { it.first == VK_FORMAT_B8G8R8A8_UNORM && it.second == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR }
            ?: error("the video surface offers no usable format: $formats")
        format = chosen.first
        colorSpace = chosen.second
        val modes = run {
            val n = s.mallocInt(1)
            vkGetPhysicalDeviceSurfacePresentModesKHR(gpu.physicalDevice, vkSurface, n, null)
            val list = s.mallocInt(n.get(0))
            vkGetPhysicalDeviceSurfacePresentModesKHR(gpu.physicalDevice, vkSurface, n, list)
            (0 until n.get(0)).map(list::get)
        }
        // Frames are shown as mpv delivers them; the compositor latches the newest.
        val mode = listOf(VK_PRESENT_MODE_MAILBOX_KHR, VK_PRESENT_MODE_IMMEDIATE_KHR).firstOrNull { it in modes }
            ?: VK_PRESENT_MODE_FIFO_KHR
        val count = maxOf(caps.minImageCount() + 1, 3).let { if (caps.maxImageCount() > 0) minOf(it, caps.maxImageCount()) else it }
        val alpha = listOf(VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR, VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR, VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR)
            .first { caps.supportedCompositeAlpha() and it != 0 }
        val families = gpu.mpvFamilies
        val info = VkSwapchainCreateInfoKHR.calloc(s)
            .sType(VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR)
            .surface(vkSurface)
            .minImageCount(count)
            .imageFormat(format)
            .imageColorSpace(colorSpace)
            .imageArrayLayers(1)
            .imageUsage(usage)
            .preTransform(caps.currentTransform())
            .compositeAlpha(alpha)
            .presentMode(mode)
            .clipped(true)
            .oldSwapchain(swapchain)
        // mpv may write from each of its queue families.
        if (families.size > 1) {
            info.imageSharingMode(VK_SHARING_MODE_CONCURRENT).pQueueFamilyIndices(s.ints(*families.toIntArray()))
        } else {
            info.imageSharingMode(VK_SHARING_MODE_EXCLUSIVE)
        }
        info.imageExtent().width(w).height(h)
        val handle = s.mallocLong(1)
        vkCheck(vkCreateSwapchainKHR(gpu.device, info, null, handle), "vkCreateSwapchainKHR")
        destroySwapchain()
        swapchain = handle.get(0)
        val n = s.mallocInt(1)
        vkGetSwapchainImagesKHR(gpu.device, swapchain, n, null)
        val list = s.mallocLong(n.get(0))
        vkGetSwapchainImagesKHR(gpu.device, swapchain, n, list)
        images = LongArray(n.get(0)) { list.get(it) }
        presentable = LongArray(images.size) { Vk.semaphore(gpu) }
        width = w
        height = h
        log.i { "video swapchain ${w}x$h, format $format, colour space $colorSpace, ${images.size} images, present mode $mode" }
    }

    /** Waits until mpv's last render has finished on its own queues. */
    private fun awaitRendered() = awaitTimeline(rendered, renderedValue)

    private fun awaitTimeline(semaphore: Long, value: Long) {
        if (value == 0L) return
        stackPush().use { s ->
            val info = org.lwjgl.vulkan.VkSemaphoreWaitInfo.calloc(s)
                .sType(org.lwjgl.vulkan.VK12.VK_STRUCTURE_TYPE_SEMAPHORE_WAIT_INFO)
                .semaphoreCount(1)
                .pSemaphores(s.longs(semaphore))
                .pValues(s.longs(value))
            var r: Int
            do {
                r = org.lwjgl.vulkan.VK12.vkWaitSemaphores(gpu.device, info, 1_000_000_000L)
            } while (r == VK_TIMEOUT && running)
        }
    }

    private fun destroySwapchain() {
        if (swapchain == VK_NULL_HANDLE && presentable.isEmpty()) return
        awaitRendered()
        gpu.onHostQueue { vkQueueWaitIdle(gpu.hostQueue) }
        presentable.forEach { vkDestroySemaphore(gpu.device, it, null) }
        presentable = LongArray(0)
        if (swapchain != VK_NULL_HANDLE) vkDestroySwapchainKHR(gpu.device, swapchain, null)
        swapchain = VK_NULL_HANDLE
        images = LongArray(0)
        width = 0
        height = 0
    }

    override fun close() {
        running = false
        LockSupport.unpark(thread)
        thread.join(5000)
        log.i {
            "video closed: $presented frames presented, mpv dropped ${mpv.long("frame-drop-count") ?: 0}, " +
                "delayed ${mpv.long("vo-delayed-frame-count") ?: 0}"
        }
        // The render context first: it may still reference the images.
        render.close()
        destroySwapchain()
        gpu.onHostQueue { vkQueueWaitIdle(gpu.hostQueue) }
        vkDestroyFence(gpu.device, commandsDone, null)
        vkDestroyCommandPool(gpu.device, pool, null)
        (acquired.toList() + listOf(ready, rendered)).forEach { vkDestroySemaphore(gpu.device, it, null) }
        vkDestroySurfaceKHR(gpu.instance, vkSurface, null)
        color?.close()
        subsurface.close()
        WaylandHost.requestWindowCommit()
    }

    // Last, after every property: the thread started here uses them.
    init {
        stackPush().use { s ->
            val supported = s.mallocInt(1)
            vkGetPhysicalDeviceSurfaceSupportKHR(gpu.physicalDevice, gpu.graphics.index, vkSurface, supported)
            check(supported.get(0) == VK_TRUE) { "the GPU cannot present to the video surface" }
        }
        thread.start()
    }

    companion object {
        private const val UPDATE_FRAME = 1L
        private const val ACQUIRE_TIMEOUT_NANOS = 1_000_000_000L
        private const val ACQUIRE_SEMAPHORES = 4
        // SDR white in an HDR signal (ITU-R BT.2408), as mpv uses.
        private const val REFERENCE_WHITE = 203

        /** The properties the video's colours are decided from. */
        val COLOR_INPUTS = listOf(
            "target-colorspace-hint", "target-colorspace-hint-mode", "target-prim", "target-trc", "target-peak",
            "video-params/gamma", "video-params/primaries",
        )
    }
}
