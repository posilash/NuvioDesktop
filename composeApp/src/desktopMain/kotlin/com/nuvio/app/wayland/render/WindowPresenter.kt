package com.nuvio.app.wayland.render

import co.touchlab.kermit.Logger
import com.nuvio.app.wayland.gpu.GpuDevice
import com.nuvio.app.wayland.gpu.GpuImage
import com.nuvio.app.wayland.gpu.vkCheck
import com.nuvio.app.wayland.wl.FrameCallback
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.KHRSurface.*
import org.lwjgl.vulkan.KHRSwapchain.*
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VkClearColorValue
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo
import org.lwjgl.vulkan.VkCommandBufferBeginInfo
import org.lwjgl.vulkan.VkCommandPoolCreateInfo
import org.lwjgl.vulkan.VkFenceCreateInfo
import org.lwjgl.vulkan.VkImageCopy
import org.lwjgl.vulkan.VkImageMemoryBarrier
import org.lwjgl.vulkan.VkImageSubresourceRange
import org.lwjgl.vulkan.VkPresentInfoKHR
import org.lwjgl.vulkan.VkSemaphoreCreateInfo
import org.lwjgl.vulkan.VkSubmitInfo
import org.lwjgl.vulkan.VkSurfaceCapabilitiesKHR
import org.lwjgl.vulkan.VkSurfaceFormatKHR
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR
import java.lang.foreign.MemorySegment
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Where the presenter takes the scene's newest frame from. */
internal interface SceneFrames {
    /** Held while a frame is picked and its copy submitted, and while frames are retired. */
    val lock: ReentrantLock

    /** The newest complete frame, in COLOR_ATTACHMENT_OPTIMAL, or null before the first. */
    fun latest(): GpuImage?
}

/**
 * Presents the window: the scene's newest frame copied into the swapchain,
 * the app background around it while a resize catches up.
 *
 * Runs on its own thread. Presents are paced by the surface's frame
 * callbacks, so they never block, and never inside the queue lock.
 *
 * The scene renders on the same queue, so its frame and this copy are ordered
 * by submission order; the barriers here make the copy wait for the scene's
 * writes and the scene's next writes wait for the copy.
 */
internal class WindowPresenter(
    private val gpu: GpuDevice,
    wlDisplay: Long,
    wlSurface: Long,
    private val surface: Long,
    private val frames: SceneFrames,
    private val background: Int,
    private val onPresented: () -> Unit,
) : AutoCloseable {
    private val log = Logger.withTag("WaylandPresenter")
    private val frameCallback = FrameCallback(MemorySegment.ofAddress(wlDisplay), MemorySegment.ofAddress(wlSurface))

    /** The swapchain's format, which scene frames are rendered in so they can be copied. */
    val format: Int
    private val colorSpace: Int
    private val presentMode: Int
    private val compositeAlpha: Int

    /** Whether transparent pixels show what is below the window (the video). */
    val isTranslucent: Boolean get() = compositeAlpha != VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR

    private var swapchain = VK_NULL_HANDLE
    private var images = LongArray(0)
    private var renderFinished = LongArray(0)
    private var width = 0
    private var height = 0

    private val commandPool: Long
    private val commands: VkCommandBuffer
    private val acquired: Long
    private val submitted: Long
    private var everSubmitted = false
    private var firstScenePresented = false

    @Volatile private var desiredWidth = 0
    @Volatile private var desiredHeight = 0
    @Volatile private var dirty = true
    @Volatile private var running = true
    private val thread = Thread(::run, "nuvio-wayland-present")

    init {
        stackPush().use { s ->
            val formats = surfaceFormats(s)
            val chosen = PREFERRED_FORMATS.firstNotNullOfOrNull { wanted ->
                formats.firstOrNull { it.first == wanted && it.second == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR }
            } ?: error("the window surface offers no 8-bit UNORM format")
            format = chosen.first
            colorSpace = chosen.second

            val count = s.mallocInt(1)
            vkGetPhysicalDeviceSurfacePresentModesKHR(gpu.physicalDevice, surface, count, null)
            val modes = s.mallocInt(count.get(0))
            vkGetPhysicalDeviceSurfacePresentModesKHR(gpu.physicalDevice, surface, count, modes)
            val available = (0 until count.get(0)).map(modes::get)
            presentMode = listOf(VK_PRESENT_MODE_MAILBOX_KHR, VK_PRESENT_MODE_IMMEDIATE_KHR)
                .firstOrNull { it in available } ?: VK_PRESENT_MODE_FIFO_KHR

            val caps = VkSurfaceCapabilitiesKHR.malloc(s)
            vkCheck(vkGetPhysicalDeviceSurfaceCapabilitiesKHR(gpu.physicalDevice, surface, caps), "surface capabilities")
            compositeAlpha = listOf(
                VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR,
                VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR,
                VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR,
            ).first { caps.supportedCompositeAlpha() and it != 0 }
            if (compositeAlpha == VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR) {
                log.w { "the window cannot be translucent; video below it will not show" }
            }

            val pool = s.mallocLong(1)
            vkCheck(
                vkCreateCommandPool(
                    gpu.device,
                    VkCommandPoolCreateInfo.calloc(s)
                        .sType(VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                        .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                        .queueFamilyIndex(gpu.graphics.index),
                    null, pool,
                ),
                "vkCreateCommandPool",
            )
            commandPool = pool.get(0)
            val buffer = s.mallocPointer(1)
            vkCheck(
                vkAllocateCommandBuffers(
                    gpu.device,
                    VkCommandBufferAllocateInfo.calloc(s)
                        .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                        .commandPool(commandPool)
                        .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                        .commandBufferCount(1),
                    buffer,
                ),
                "vkAllocateCommandBuffers",
            )
            commands = VkCommandBuffer(buffer.get(0), gpu.device)
            acquired = semaphore(s)
            val fence = s.mallocLong(1)
            vkCheck(
                vkCreateFence(gpu.device, VkFenceCreateInfo.calloc(s).sType(VK_STRUCTURE_TYPE_FENCE_CREATE_INFO), null, fence),
                "vkCreateFence",
            )
            submitted = fence.get(0)
        }
        log.i { "window format $format, present mode $presentMode, composite alpha $compositeAlpha" }
    }

    /** Called once, on the presenter thread, when the window first shows a frame (it is mapped). */
    @Volatile var onFirstFrame: (() -> Unit)? = null

    fun start() = thread.start()

    /** The framebuffer size the window has now. */
    fun resize(width: Int, height: Int) {
        desiredWidth = width
        desiredHeight = height
        requestPresent()
    }

    /** There is a new scene frame (or the window needs redrawing). */
    fun requestPresent() {
        dirty = true
        LockSupport.unpark(thread)
    }

    private fun run() {
        while (running) {
            if (!dirty) {
                LockSupport.parkNanos(IDLE_WAIT_NANOS)
                continue
            }
            // Hidden: no frame is due, and nothing is drawn until one is.
            if (!frameCallback.await(FRAME_WAIT_MS)) continue
            dirty = false
            runCatching { presentOnce() }
                .onFailure { log.e(it) { "present failed" } }
            onPresented()
        }
    }

    private fun presentOnce() = stackPush().use { s ->
        val w = desiredWidth
        val h = desiredHeight
        if (w <= 0 || h <= 0) return
        if (swapchain == VK_NULL_HANDLE || w != width || h != height) createSwapchain(s, w, h)
        if (everSubmitted) {
            vkWaitForFences(gpu.device, submitted, true, Long.MAX_VALUE)
        }
        val index = s.mallocInt(1)
        val result = vkAcquireNextImageKHR(gpu.device, swapchain, ACQUIRE_TIMEOUT_NANOS, acquired, VK_NULL_HANDLE, index)
        when (result) {
            VK_SUCCESS, VK_SUBOPTIMAL_KHR -> Unit
            VK_ERROR_OUT_OF_DATE_KHR -> { width = 0; dirty = true; return }
            VK_TIMEOUT, VK_NOT_READY -> { dirty = true; return }
            else -> vkCheck(result, "vkAcquireNextImageKHR")
        }
        vkResetFences(gpu.device, submitted)
        val target = images[index.get(0)]

        frames.lock.withLock {
            val scene = frames.latest()
            record(s, target, scene)
            frameCallback.request()
            val submit = VkSubmitInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_SUBMIT_INFO)
                .waitSemaphoreCount(1)
                .pWaitSemaphores(s.longs(acquired))
                .pWaitDstStageMask(s.ints(VK_PIPELINE_STAGE_TRANSFER_BIT))
                .pCommandBuffers(s.pointers(commands))
                .pSignalSemaphores(s.longs(renderFinished[index.get(0)]))
            val present = VkPresentInfoKHR.calloc(s)
                .sType(VK_STRUCTURE_TYPE_PRESENT_INFO_KHR)
                .pWaitSemaphores(s.longs(renderFinished[index.get(0)]))
                .swapchainCount(1)
                .pSwapchains(s.longs(swapchain))
                .pImageIndices(s.ints(index.get(0)))
            val presented = gpu.onHostQueue {
                vkCheck(vkQueueSubmit(gpu.hostQueue, submit, submitted), "vkQueueSubmit")
                everSubmitted = true
                vkQueuePresentKHR(gpu.hostQueue, present)
            }
            if (scene != null && !firstScenePresented) {
                firstScenePresented = true
                log.i { "first frame on screen ${java.lang.management.ManagementFactory.getRuntimeMXBean().uptime} ms after start" }
                onFirstFrame?.invoke()
            }
            when (presented) {
                VK_SUCCESS -> Unit
                VK_SUBOPTIMAL_KHR, VK_ERROR_OUT_OF_DATE_KHR -> { width = 0; dirty = true }
                else -> vkCheck(presented, "vkQueuePresentKHR")
            }
        }
    }

    private fun record(s: MemoryStack, target: Long, scene: GpuImage?) {
        vkResetCommandBuffer(commands, 0)
        vkCheck(
            vkBeginCommandBuffer(
                commands,
                VkCommandBufferBeginInfo.calloc(s)
                    .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT),
            ),
            "vkBeginCommandBuffer",
        )
        barrier(
            s, target, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            VK_PIPELINE_STAGE_TRANSFER_BIT, 0, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
        )
        val covers = scene != null && scene.width == width && scene.height == height
        if (!covers) {
            val color = VkClearColorValue.calloc(s)
                .float32(0, ((background shr 16) and 0xFF) / 255f)
                .float32(1, ((background shr 8) and 0xFF) / 255f)
                .float32(2, (background and 0xFF) / 255f)
                .float32(3, 1f)
            vkCmdClearColorImage(commands, target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, color, colorRange(s))
            barrier(
                s, target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
            )
        }
        if (scene != null) {
            barrier(
                s, scene.image, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT,
            )
            val region = VkImageCopy.calloc(1, s)
            region.get(0).srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1)
            region.get(0).dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1)
            region.get(0).extent().set(minOf(scene.width, width), minOf(scene.height, height), 1)
            vkCmdCopyImage(
                commands, scene.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region,
            )
            // Back to where Skia left it, so its own record of the layout holds.
            barrier(
                s, scene.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                VK_PIPELINE_STAGE_TRANSFER_BIT, 0,
                VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                VK_ACCESS_COLOR_ATTACHMENT_READ_BIT or VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
            )
        }
        barrier(
            s, target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
            VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0,
        )
        vkCheck(vkEndCommandBuffer(commands), "vkEndCommandBuffer")
    }

    private fun barrier(
        s: MemoryStack, image: Long, from: Int, to: Int,
        srcStage: Int, srcAccess: Int, dstStage: Int, dstAccess: Int,
    ) {
        val b = VkImageMemoryBarrier.calloc(1, s)
        b.get(0)
            .sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
            .oldLayout(from).newLayout(to)
            .srcAccessMask(srcAccess).dstAccessMask(dstAccess)
            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            .image(image)
            .subresourceRange(colorRange(s))
        vkCmdPipelineBarrier(commands, srcStage, dstStage, 0, null, null, b)
    }

    private fun colorRange(s: MemoryStack) = VkImageSubresourceRange.calloc(s)
        .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1)

    private fun createSwapchain(s: MemoryStack, w: Int, h: Int) {
        val caps = VkSurfaceCapabilitiesKHR.malloc(s)
        vkCheck(vkGetPhysicalDeviceSurfaceCapabilitiesKHR(gpu.physicalDevice, surface, caps), "surface capabilities")
        // Wayland lets the client choose the size (currentExtent is 0xFFFFFFFF).
        val extentW = if (caps.currentExtent().width() == -1) w.coerceIn(caps.minImageExtent().width(), caps.maxImageExtent().width()) else caps.currentExtent().width()
        val extentH = if (caps.currentExtent().height() == -1) h.coerceIn(caps.minImageExtent().height(), caps.maxImageExtent().height()) else caps.currentExtent().height()
        val count = maxOf(caps.minImageCount() + 1, 3).let { if (caps.maxImageCount() > 0) minOf(it, caps.maxImageCount()) else it }
        val info = VkSwapchainCreateInfoKHR.calloc(s)
            .sType(VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR)
            .surface(surface)
            .minImageCount(count)
            .imageFormat(format)
            .imageColorSpace(colorSpace)
            .imageArrayLayers(1)
            .imageUsage(VK_IMAGE_USAGE_TRANSFER_DST_BIT or VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT)
            .imageSharingMode(VK_SHARING_MODE_EXCLUSIVE)
            .preTransform(caps.currentTransform())
            .compositeAlpha(compositeAlpha)
            .presentMode(presentMode)
            .clipped(true)
            .oldSwapchain(swapchain)
        info.imageExtent().width(extentW).height(extentH)
        val handle = s.mallocLong(1)
        // The old swapchain's last present may still be queued.
        gpu.onHostQueue { vkQueueWaitIdle(gpu.hostQueue) }
        vkCheck(vkCreateSwapchainKHR(gpu.device, info, null, handle), "vkCreateSwapchainKHR")
        destroySwapchainResources()
        swapchain = handle.get(0)
        val n = s.mallocInt(1)
        vkGetSwapchainImagesKHR(gpu.device, swapchain, n, null)
        val list = s.mallocLong(n.get(0))
        vkGetSwapchainImagesKHR(gpu.device, swapchain, n, list)
        images = LongArray(n.get(0)) { list.get(it) }
        renderFinished = LongArray(images.size) { semaphore(s) }
        width = extentW
        height = extentH
        frameCallback.forget()
        log.i { "window swapchain ${width}x$height, ${images.size} images" }
    }

    private var retiring = VK_NULL_HANDLE

    private fun destroySwapchainResources() {
        renderFinished.forEach { vkDestroySemaphore(gpu.device, it, null) }
        renderFinished = LongArray(0)
        if (swapchain != VK_NULL_HANDLE) vkDestroySwapchainKHR(gpu.device, swapchain, null)
        swapchain = VK_NULL_HANDLE
        retiring = VK_NULL_HANDLE
    }

    private fun semaphore(s: MemoryStack): Long {
        val handle = s.mallocLong(1)
        vkCheck(
            vkCreateSemaphore(gpu.device, VkSemaphoreCreateInfo.calloc(s).sType(VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO), null, handle),
            "vkCreateSemaphore",
        )
        return handle.get(0)
    }

    private fun surfaceFormats(s: MemoryStack): List<Pair<Int, Int>> {
        val count = s.mallocInt(1)
        vkGetPhysicalDeviceSurfaceFormatsKHR(gpu.physicalDevice, surface, count, null)
        val formats = VkSurfaceFormatKHR.malloc(count.get(0), s)
        vkGetPhysicalDeviceSurfaceFormatsKHR(gpu.physicalDevice, surface, count, formats)
        return (0 until count.get(0)).map { formats.get(it).format() to formats.get(it).colorSpace() }
    }

    override fun close() {
        running = false
        LockSupport.unpark(thread)
        thread.join(2000)
        gpu.onHostQueue { vkQueueWaitIdle(gpu.hostQueue) }
        destroySwapchainResources()
        vkDestroySemaphore(gpu.device, acquired, null)
        vkDestroyFence(gpu.device, submitted, null)
        vkDestroyCommandPool(gpu.device, commandPool, null)
        frameCallback.close()
        vkDestroySurfaceKHR(gpu.instance, surface, null)
    }

    private companion object {
        val PREFERRED_FORMATS = listOf(VK_FORMAT_B8G8R8A8_UNORM, VK_FORMAT_R8G8B8A8_UNORM)
        const val IDLE_WAIT_NANOS = 250_000_000L
        const val FRAME_WAIT_MS = 250
        const val ACQUIRE_TIMEOUT_NANOS = 1_000_000_000L
    }
}
