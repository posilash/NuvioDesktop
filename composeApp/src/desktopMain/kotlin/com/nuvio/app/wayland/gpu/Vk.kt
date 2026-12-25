package com.nuvio.app.wayland.gpu

import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo
import org.lwjgl.vulkan.VkCommandPoolCreateInfo
import org.lwjgl.vulkan.VkFenceCreateInfo
import org.lwjgl.vulkan.VkImageMemoryBarrier
import org.lwjgl.vulkan.VkImageSubresourceRange
import org.lwjgl.vulkan.VkSemaphoreCreateInfo
import org.lwjgl.vulkan.VkSemaphoreTypeCreateInfo
import org.lwjgl.vulkan.VkSubmitInfo
import org.lwjgl.vulkan.VkTimelineSemaphoreSubmitInfo

/** Small Vulkan object helpers shared by the presenters. */
internal object Vk {
    fun semaphore(gpu: GpuDevice, timeline: Boolean = false): Long = stackPush().use { s ->
        val info = VkSemaphoreCreateInfo.calloc(s).sType(VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO)
        if (timeline) {
            info.pNext(
                VkSemaphoreTypeCreateInfo.calloc(s)
                    .sType(VK12.VK_STRUCTURE_TYPE_SEMAPHORE_TYPE_CREATE_INFO)
                    .semaphoreType(VK12.VK_SEMAPHORE_TYPE_TIMELINE)
                    .address(),
            )
        }
        val handle = s.mallocLong(1)
        vkCheck(vkCreateSemaphore(gpu.device, info, null, handle), "vkCreateSemaphore")
        handle.get(0)
    }

    fun fence(gpu: GpuDevice, signaled: Boolean = false): Long = stackPush().use { s ->
        val handle = s.mallocLong(1)
        vkCheck(
            vkCreateFence(
                gpu.device,
                VkFenceCreateInfo.calloc(s)
                    .sType(VK_STRUCTURE_TYPE_FENCE_CREATE_INFO)
                    .flags(if (signaled) VK_FENCE_CREATE_SIGNALED_BIT else 0),
                null, handle,
            ),
            "vkCreateFence",
        )
        handle.get(0)
    }

    fun commandPool(gpu: GpuDevice): Long = stackPush().use { s ->
        val handle = s.mallocLong(1)
        vkCheck(
            vkCreateCommandPool(
                gpu.device,
                VkCommandPoolCreateInfo.calloc(s)
                    .sType(VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                    .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                    .queueFamilyIndex(gpu.graphics.index),
                null, handle,
            ),
            "vkCreateCommandPool",
        )
        handle.get(0)
    }

    fun commandBuffer(gpu: GpuDevice, pool: Long): VkCommandBuffer = stackPush().use { s ->
        val handle = s.mallocPointer(1)
        vkCheck(
            vkAllocateCommandBuffers(
                gpu.device,
                VkCommandBufferAllocateInfo.calloc(s)
                    .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                    .commandPool(pool)
                    .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                    .commandBufferCount(1),
                handle,
            ),
            "vkAllocateCommandBuffers",
        )
        VkCommandBuffer(handle.get(0), gpu.device)
    }

    fun colorRange(s: MemoryStack): VkImageSubresourceRange =
        VkImageSubresourceRange.calloc(s).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1)

    fun barrier(
        s: MemoryStack, commands: VkCommandBuffer, image: Long, from: Int, to: Int,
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

    /** A semaphore operation: [value] is used for timeline semaphores, ignored for binary ones. */
    class Sem(val semaphore: Long, val value: Long = 0)

    /**
     * Submits on the host queue (under its lock): waits, an optional command
     * buffer, signals, an optional fence.
     */
    fun submit(
        gpu: GpuDevice,
        waits: List<Sem> = emptyList(),
        commands: VkCommandBuffer? = null,
        signals: List<Sem> = emptyList(),
        fence: Long = VK_NULL_HANDLE,
    ) = stackPush().use { s ->
        val timeline = VkTimelineSemaphoreSubmitInfo.calloc(s)
            .sType(VK12.VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO)
            .waitSemaphoreValueCount(waits.size)
            .pWaitSemaphoreValues(if (waits.isEmpty()) null else s.longs(*waits.map { it.value }.toLongArray()))
            .signalSemaphoreValueCount(signals.size)
            .pSignalSemaphoreValues(if (signals.isEmpty()) null else s.longs(*signals.map { it.value }.toLongArray()))
        val info = VkSubmitInfo.calloc(s)
            .sType(VK_STRUCTURE_TYPE_SUBMIT_INFO)
            .pNext(timeline.address())
            .waitSemaphoreCount(waits.size)
            .pWaitSemaphores(if (waits.isEmpty()) null else s.longs(*waits.map { it.semaphore }.toLongArray()))
            .pWaitDstStageMask(if (waits.isEmpty()) null else s.ints(*IntArray(waits.size) { VK_PIPELINE_STAGE_ALL_COMMANDS_BIT }))
            .pCommandBuffers(commands?.let { s.pointers(it) })
            .pSignalSemaphores(if (signals.isEmpty()) null else s.longs(*signals.map { it.semaphore }.toLongArray()))
        gpu.onHostQueue { vkCheck(vkQueueSubmit(gpu.hostQueue, info, fence), "vkQueueSubmit") }
    }
}
