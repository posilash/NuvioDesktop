package com.nuvio.app.wayland.gpu

import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VkImageCreateInfo
import org.lwjgl.vulkan.VkMemoryAllocateInfo
import org.lwjgl.vulkan.VkMemoryDedicatedAllocateInfo
import org.lwjgl.vulkan.VkMemoryRequirements
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties

/**
 * A 2D, single-mip, device-local image with its own dedicated memory.
 * [sharedWith] lists the queue families it is used from when more than one.
 */
internal class GpuImage(
    private val gpu: GpuDevice,
    val width: Int,
    val height: Int,
    val format: Int,
    val usage: Int,
    sharedWith: List<Int> = emptyList(),
) : AutoCloseable {
    val image: Long
    val memory: Long

    init {
        stackPush().use { s ->
            val info = VkImageCreateInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                .imageType(VK_IMAGE_TYPE_2D)
                .format(format)
                .mipLevels(1)
                .arrayLayers(1)
                .samples(VK_SAMPLE_COUNT_1_BIT)
                .tiling(VK_IMAGE_TILING_OPTIMAL)
                .usage(usage)
                .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
            info.extent().width(width).height(height).depth(1)
            if (sharedWith.distinct().size > 1) {
                info.sharingMode(VK_SHARING_MODE_CONCURRENT).pQueueFamilyIndices(s.ints(*sharedWith.distinct().toIntArray()))
            } else {
                info.sharingMode(VK_SHARING_MODE_EXCLUSIVE)
            }
            val handle = s.mallocLong(1)
            vkCheck(vkCreateImage(gpu.device, info, null, handle), "vkCreateImage")
            image = handle.get(0)

            val requirements = VkMemoryRequirements.malloc(s)
            vkGetImageMemoryRequirements(gpu.device, image, requirements)
            val dedicated = VkMemoryDedicatedAllocateInfo.calloc(s)
                .sType(VK11.VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO)
                .image(image)
            val allocate = VkMemoryAllocateInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                .pNext(dedicated.address())
                .allocationSize(requirements.size())
                .memoryTypeIndex(memoryType(requirements.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT))
            val mem = s.mallocLong(1)
            val result = vkAllocateMemory(gpu.device, allocate, null, mem)
            if (result != VK_SUCCESS) {
                vkDestroyImage(gpu.device, image, null)
                vkCheck(result, "vkAllocateMemory")
            }
            memory = mem.get(0)
            vkCheck(vkBindImageMemory(gpu.device, image, memory, 0), "vkBindImageMemory")
        }
    }

    private fun memoryType(bits: Int, wanted: Int): Int = stackPush().use { s ->
        val props = VkPhysicalDeviceMemoryProperties.malloc(s)
        vkGetPhysicalDeviceMemoryProperties(gpu.physicalDevice, props)
        (0 until props.memoryTypeCount()).firstOrNull { i ->
            bits and (1 shl i) != 0 && props.memoryTypes(i).propertyFlags() and wanted == wanted
        } ?: error("no device-local memory type for the image")
    }

    /** The image must no longer be in use by the GPU. */
    override fun close() {
        vkDestroyImage(gpu.device, image, null)
        vkFreeMemory(gpu.device, memory, null)
    }
}
