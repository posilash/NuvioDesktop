package com.nuvio.app.wayland.player

import androidx.compose.ui.unit.IntRect
import co.touchlab.kermit.Logger
import com.nuvio.app.wayland.WaylandHost
import com.nuvio.app.wayland.gpu.Dmabuf
import com.nuvio.app.wayland.gpu.GpuDevice
import com.nuvio.app.wayland.gpu.Libc
import com.nuvio.app.wayland.gpu.Vk
import com.nuvio.app.wayland.gpu.vkCheck
import com.nuvio.app.wayland.wl.Subsurface
import java.lang.foreign.MemorySegment
import java.util.concurrent.locks.LockSupport
import kotlin.math.roundToInt
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.EXTQueueFamilyForeign.VK_QUEUE_FAMILY_FOREIGN_EXT
import org.lwjgl.vulkan.KHRExternalSemaphoreFd
import org.lwjgl.vulkan.KHRSurface.*
import org.lwjgl.vulkan.KHRSwapchain.*
import org.lwjgl.vulkan.KHRWaylandSurface
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VkClearColorValue
import org.lwjgl.vulkan.VkCommandBufferBeginInfo
import org.lwjgl.vulkan.VkExternalSemaphoreProperties
import org.lwjgl.vulkan.VkImageBlit
import org.lwjgl.vulkan.VkImageMemoryBarrier
import org.lwjgl.vulkan.VkImportSemaphoreFdInfoKHR
import org.lwjgl.vulkan.VkPhysicalDeviceExternalSemaphoreInfo
import org.lwjgl.vulkan.VkPresentInfoKHR
import org.lwjgl.vulkan.VkSurfaceCapabilitiesKHR
import org.lwjgl.vulkan.VkSurfaceFormatKHR
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR
import org.lwjgl.vulkan.VkWaylandSurfaceCreateInfoKHR

/**
 * The controls page's frames, shown on a subsurface right above the player's
 * host surface.
 *
 * Each WebKit buffer (a dma-buf) is imported once and blitted into this
 * surface's swapchain; WebKit's output is premultiplied, and so is the
 * surface. A buffer goes back to WebKit once a newer one is on screen and
 * the GPU has finished reading it.
 */
internal class ControlsOutput(
    /** The player's host surface, which the controls sit right above. */
    aboveSurface: MemorySegment,
    private val onRendered: (Long) -> Unit,
    private val onReleased: (Long) -> Unit,
) : AutoCloseable {
    private val log = Logger.withTag("WaylandControls")
    private val gpu: GpuDevice = WaylandHost.gpu
    private val subsurface = Subsurface(WaylandHost.globals, WaylandHost.wlSurface, above = true, aboveSibling = aboveSurface)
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

    private class Frame(val buffer: Long, val fd: Int, val modifier: Long, val offset: Int, val stride: Int, val width: Int, val height: Int) {
        /** WebKit's rendering fence (a sync file), until a submit waits on it. */
        var fence = -1
        /** Its import, once drawn: a redraw must not look at [fd] again, which WebKit may have reused. */
        var image: Dmabuf.Image? = null
        fun dropFence() {
            if (fence >= 0) Libc.close(fence)
            fence = -1
        }
    }

    private val pool = Vk.commandPool(gpu)
    private val commands = Vk.commandBuffer(gpu, pool)
    private val drawn = Vk.fence(gpu, signaled = true)
    private val acquired = Vk.semaphore(gpu)
    // WebKit's rendering fence, imported for one wait at a time.
    private val webRendered = Vk.semaphore(gpu)
    private val fencesImportable = gpu.hasExtension("VK_KHR_external_semaphore_fd") && stackPush().use { s ->
        val props = VkExternalSemaphoreProperties.calloc(s).sType(VK11.VK_STRUCTURE_TYPE_EXTERNAL_SEMAPHORE_PROPERTIES)
        VK11.vkGetPhysicalDeviceExternalSemaphoreProperties(
            gpu.physicalDevice,
            VkPhysicalDeviceExternalSemaphoreInfo.calloc(s)
                .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_SEMAPHORE_INFO)
                .handleType(VK11.VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT),
            props,
        )
        props.externalSemaphoreFeatures() and VK11.VK_EXTERNAL_SEMAPHORE_FEATURE_IMPORTABLE_BIT != 0
    }

    private var swapchain = VK_NULL_HANDLE
    private var images = LongArray(0)
    private var presentable = LongArray(0)
    private var width = 0
    private var height = 0

    // WebKit's buffers by address. WebKit frees and allocates buffers on a
    // resize, and a new one can get a freed one's address, so an import is
    // only reused for the same dma-buf with the same layout.
    private class Import(val key: List<Long>, val image: Dmabuf.Image)
    private val imports = HashMap<Long, Import>()

    private fun importOf(frame: Frame): Dmabuf.Image {
        val key = listOf(
            Libc.inode(frame.fd), frame.modifier, frame.offset.toLong(), frame.stride.toLong(),
            frame.width.toLong(), frame.height.toLong(),
        )
        imports[frame.buffer]?.let { if (it.key == key) return it.image }
        val image = Dmabuf.import(gpu, frame.fd, VK_FORMAT_B8G8R8A8_UNORM, frame.modifier, frame.offset, frame.stride, frame.width, frame.height)
        imports.put(frame.buffer, Import(key, image))?.let { replaced ->
            vkWaitForFences(gpu.device, drawn, true, Long.MAX_VALUE)
            replaced.image.close()
        }
        return image
    }
    private var shown: Frame? = null
    private val lock = Object()
    private var pending: Frame? = null
    private var stale: Set<Long>? = null

    @Volatile private var bounds: IntRect? = null
    @Volatile private var layoutChanged = false
    @Volatile private var running = true
    private val thread = Thread(::run, "nuvio-wayland-controls")

    /** WebKit thread: a new frame. The newest pending one is drawn; skipped ones go straight back. */
    fun frame(buffer: Long, fd: Int, modifier: Long, offset: Int, stride: Int, width: Int, height: Int, fence: Int) {
        if (!running) {
            // Closed: straight back, since nothing will show or release it.
            if (fence >= 0) Libc.close(fence)
            onRendered(buffer)
            onReleased(buffer)
            return
        }
        val skipped = synchronized(lock) {
            val previous = pending
            pending = Frame(buffer, fd, modifier, offset, stride, width, height).also { it.fence = fence }
            previous
        }
        if (skipped != null) {
            skipped.dropFence()
            onRendered(skipped.buffer)
            onReleased(skipped.buffer)
        }
        LockSupport.unpark(thread)
    }

    /** WebKit thread: the buffers WebKit renders into now; imports of others are dropped. */
    fun buffersChanged(buffers: Set<Long>) {
        synchronized(lock) { stale = buffers }
        LockSupport.unpark(thread)
    }

    fun place(bounds: IntRect?) {
        this.bounds = bounds
        layoutChanged = true
        LockSupport.unpark(thread)
    }

    private fun run() {
        while (running) {
            val next = synchronized(lock) { pending.also { pending = null } }
            val keep = synchronized(lock) { stale.also { stale = null } }
            if (next == null && !layoutChanged && keep == null) {
                LockSupport.park()
                continue
            }
            runCatching {
                if (keep != null) dropImports(keep)
                if (layoutChanged) relayout()
                if (next != null) show(next) else if (swapchain != VK_NULL_HANDLE) shown?.let(::draw)
            }.onFailure { log.e(it) { "controls frame failed" } }
        }
    }

    private fun relayout() = stackPush().use { s ->
        layoutChanged = false
        val area = bounds
        if (area == null || area.width <= 1 || area.height <= 1) {
            destroySwapchain()
            subsurface.hide()
            return
        }
        val scale = WaylandHost.scale
        if (subsurface.place(
                (area.left / scale).roundToInt(), (area.top / scale).roundToInt(),
                (area.width / scale).roundToInt(), (area.height / scale).roundToInt(),
            )
        ) {
            WaylandHost.requestWindowCommit()
        }
        if (area.width != width || area.height != height || swapchain == VK_NULL_HANDLE) createSwapchain(s, area.width, area.height)
    }

    private fun show(frame: Frame) {
        if (swapchain == VK_NULL_HANDLE) {
            // Nowhere to show it yet: it is the frame to show once there is,
            // and WebKit hears it is done, or it would wait for it forever.
            shown?.takeIf { it.buffer != frame.buffer }?.let { it.dropFence(); onReleased(it.buffer) }
            shown = frame
            onRendered(frame.buffer)
            return
        }
        draw(frame)
        val previous = shown
        shown = frame
        onRendered(frame.buffer)
        // The new frame's blit has finished reading by the time the fence
        // signals; the previous buffer is no longer needed for redraws.
        vkWaitForFences(gpu.device, drawn, true, Long.MAX_VALUE)
        if (previous != null && previous.buffer != frame.buffer) onReleased(previous.buffer)
    }

    private fun draw(frame: Frame) = stackPush().use { s ->
        val source = frame.image ?: importOf(frame).also { frame.image = it }
        vkWaitForFences(gpu.device, drawn, true, Long.MAX_VALUE)
        val index = s.mallocInt(1)
        when (val r = vkAcquireNextImageKHR(gpu.device, swapchain, ACQUIRE_TIMEOUT_NANOS, acquired, VK_NULL_HANDLE, index)) {
            VK_SUCCESS, VK_SUBOPTIMAL_KHR -> Unit
            VK_ERROR_OUT_OF_DATE_KHR -> { width = 0; layoutChanged = true; return }
            VK_TIMEOUT, VK_NOT_READY -> return
            else -> vkCheck(r, "vkAcquireNextImageKHR")
        }
        vkResetFences(gpu.device, drawn)
        val target = images[index.get(0)]
        record(s, source, target)
        val done = presentable[index.get(0)]
        // The blit reads the buffer only once WebKit's rendering into it is done.
        val waits = if (frame.fence >= 0 && importFence(s, frame)) listOf(Vk.Sem(acquired), Vk.Sem(webRendered)) else listOf(Vk.Sem(acquired))
        Vk.submit(gpu, waits = waits, commands = commands, signals = listOf(Vk.Sem(done)), fence = drawn)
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
    }

    /** Imports the frame's fence for the next wait on [webRendered]; the semaphore owns the fd after. */
    private fun importFence(s: MemoryStack, frame: Frame): Boolean {
        if (!fencesImportable) {
            // Without it, wait on the CPU: a sync file is readable once signalled.
            Libc.waitReadable(frame.fence)
            frame.dropFence()
            return false
        }
        val r = KHRExternalSemaphoreFd.vkImportSemaphoreFdKHR(
            gpu.device,
            VkImportSemaphoreFdInfoKHR.calloc(s)
                .sType(KHRExternalSemaphoreFd.VK_STRUCTURE_TYPE_IMPORT_SEMAPHORE_FD_INFO_KHR)
                .semaphore(webRendered)
                .flags(VK11.VK_SEMAPHORE_IMPORT_TEMPORARY_BIT)
                .handleType(VK11.VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT)
                .fd(frame.fence),
        )
        if (r != VK_SUCCESS) {
            Libc.waitReadable(frame.fence)
            frame.dropFence()
            return false
        }
        frame.fence = -1
        return true
    }

    private fun record(s: MemoryStack, source: Dmabuf.Image, target: Long) {
        vkResetCommandBuffer(commands, 0)
        vkBeginCommandBuffer(
            commands,
            VkCommandBufferBeginInfo.calloc(s).sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT),
        )
        // WebKit wrote it: take it over from the foreign queue family, contents kept.
        ownership(s, source.image, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            VK_QUEUE_FAMILY_FOREIGN_EXT, gpu.graphics.index, 0, VK_ACCESS_TRANSFER_READ_BIT,
            VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT)
        Vk.barrier(s, commands, target, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT)
        if (source.width != width || source.height != height) {
            // Mid-resize: the frame is for the old size; nothing around it.
            vkCmdClearColorImage(commands, target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VkClearColorValue.calloc(s), Vk.colorRange(s))
            Vk.barrier(s, commands, target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT)
        }
        val blit = VkImageBlit.calloc(1, s)
        blit.get(0).apply {
            srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1)
            dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1)
            // One to one: mid-resize the frame is drawn at its size, not stretched.
            srcOffsets(1).set(minOf(source.width, width), minOf(source.height, height), 1)
            dstOffsets(1).set(minOf(source.width, width), minOf(source.height, height), 1)
        }
        vkCmdBlitImage(commands, source.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, blit, VK_FILTER_NEAREST)
        // And back to WebKit.
        ownership(s, source.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
            gpu.graphics.index, VK_QUEUE_FAMILY_FOREIGN_EXT, VK_ACCESS_TRANSFER_READ_BIT, 0,
            VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT)
        Vk.barrier(s, commands, target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
            VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0)
        vkEndCommandBuffer(commands)
    }

    private fun ownership(
        s: MemoryStack, image: Long, from: Int, to: Int, srcFamily: Int, dstFamily: Int,
        srcAccess: Int, dstAccess: Int, srcStage: Int, dstStage: Int,
    ) {
        val b = VkImageMemoryBarrier.calloc(1, s)
        b.get(0)
            .sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
            .oldLayout(from).newLayout(to)
            .srcAccessMask(srcAccess).dstAccessMask(dstAccess)
            .srcQueueFamilyIndex(srcFamily).dstQueueFamilyIndex(dstFamily)
            .image(image)
            .subresourceRange(Vk.colorRange(s))
        vkCmdPipelineBarrier(commands, srcStage, dstStage, 0, null, null, b)
    }

    private fun dropImports(keep: Set<Long>) {
        val gone = imports.keys.filter { it !in keep && it != shown?.buffer }
        if (gone.isEmpty()) return
        vkWaitForFences(gpu.device, drawn, true, Long.MAX_VALUE)
        gone.forEach { imports.remove(it)?.image?.close() }
    }

    private fun createSwapchain(s: MemoryStack, w: Int, h: Int) {
        val caps = VkSurfaceCapabilitiesKHR.malloc(s)
        vkCheck(vkGetPhysicalDeviceSurfaceCapabilitiesKHR(gpu.physicalDevice, vkSurface, caps), "surface capabilities")
        val n = s.mallocInt(1)
        vkGetPhysicalDeviceSurfaceFormatsKHR(gpu.physicalDevice, vkSurface, n, null)
        val formats = VkSurfaceFormatKHR.malloc(n.get(0), s)
        vkGetPhysicalDeviceSurfaceFormatsKHR(gpu.physicalDevice, vkSurface, n, formats)
        val hasFormat = (0 until n.get(0)).any {
            formats.get(it).format() == VK_FORMAT_B8G8R8A8_UNORM && formats.get(it).colorSpace() == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR
        }
        check(hasFormat) { "the controls surface has no B8G8R8A8 format" }
        val modes = run {
            vkGetPhysicalDeviceSurfacePresentModesKHR(gpu.physicalDevice, vkSurface, n, null)
            val list = s.mallocInt(n.get(0))
            vkGetPhysicalDeviceSurfacePresentModesKHR(gpu.physicalDevice, vkSurface, n, list)
            (0 until n.get(0)).map(list::get)
        }
        val mode = listOf(VK_PRESENT_MODE_MAILBOX_KHR, VK_PRESENT_MODE_IMMEDIATE_KHR).firstOrNull { it in modes } ?: VK_PRESENT_MODE_FIFO_KHR
        val alpha = listOf(VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR, VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR)
            .firstOrNull { caps.supportedCompositeAlpha() and it != 0 }
            ?: error("the controls surface cannot be translucent")
        val count = maxOf(caps.minImageCount() + 1, 3).let { if (caps.maxImageCount() > 0) minOf(it, caps.maxImageCount()) else it }
        val info = VkSwapchainCreateInfoKHR.calloc(s)
            .sType(VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR)
            .surface(vkSurface)
            .minImageCount(count)
            .imageFormat(VK_FORMAT_B8G8R8A8_UNORM)
            .imageColorSpace(VK_COLOR_SPACE_SRGB_NONLINEAR_KHR)
            .imageArrayLayers(1)
            .imageUsage(VK_IMAGE_USAGE_TRANSFER_DST_BIT)
            .imageSharingMode(VK_SHARING_MODE_EXCLUSIVE)
            .preTransform(caps.currentTransform())
            .compositeAlpha(alpha)
            .presentMode(mode)
            .clipped(true)
            .oldSwapchain(swapchain)
        info.imageExtent().width(w).height(h)
        val handle = s.mallocLong(1)
        vkCheck(vkCreateSwapchainKHR(gpu.device, info, null, handle), "vkCreateSwapchainKHR")
        destroySwapchain()
        swapchain = handle.get(0)
        vkGetSwapchainImagesKHR(gpu.device, swapchain, n, null)
        val list = s.mallocLong(n.get(0))
        vkGetSwapchainImagesKHR(gpu.device, swapchain, n, list)
        images = LongArray(n.get(0)) { list.get(it) }
        presentable = LongArray(images.size) { Vk.semaphore(gpu) }
        width = w
        height = h
    }

    private fun destroySwapchain() {
        if (swapchain == VK_NULL_HANDLE && presentable.isEmpty()) return
        vkWaitForFences(gpu.device, drawn, true, Long.MAX_VALUE)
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
        thread.join(3000)
        destroySwapchain()
        vkWaitForFences(gpu.device, drawn, true, Long.MAX_VALUE)
        imports.values.forEach { it.image.close() }
        imports.clear()
        vkDestroyFence(gpu.device, drawn, null)
        vkDestroySemaphore(gpu.device, acquired, null)
        vkDestroySemaphore(gpu.device, webRendered, null)
        // Every buffer WebKit handed over goes back, or the host keeps it alive.
        synchronized(lock) { pending.also { pending = null } }?.let { it.dropFence(); onReleased(it.buffer) }
        shown?.let { it.dropFence(); onReleased(it.buffer) }
        shown = null
        vkDestroyCommandPool(gpu.device, pool, null)
        vkDestroySurfaceKHR(gpu.instance, vkSurface, null)
        subsurface.close()
        WaylandHost.requestWindowCommit()
    }

    // Last, after every property: the thread started here uses them.
    init {
        thread.start()
    }

    private companion object {
        const val ACQUIRE_TIMEOUT_NANOS = 1_000_000_000L
    }
}
