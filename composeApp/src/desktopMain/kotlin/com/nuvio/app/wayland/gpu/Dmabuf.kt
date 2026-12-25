package com.nuvio.app.wayland.gpu

import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.EXTExternalMemoryDmaBuf
import org.lwjgl.vulkan.EXTImageDrmFormatModifier
import org.lwjgl.vulkan.EXTPhysicalDeviceDrm
import org.lwjgl.vulkan.KHRExternalMemoryFd
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VkDrmFormatModifierPropertiesEXT
import org.lwjgl.vulkan.VkDrmFormatModifierPropertiesListEXT
import org.lwjgl.vulkan.VkExternalImageFormatProperties
import org.lwjgl.vulkan.VkExternalMemoryImageCreateInfo
import org.lwjgl.vulkan.VkFormatProperties2
import org.lwjgl.vulkan.VkImageCreateInfo
import org.lwjgl.vulkan.VkImageDrmFormatModifierExplicitCreateInfoEXT
import org.lwjgl.vulkan.VkImageFormatProperties2
import org.lwjgl.vulkan.VkImportMemoryFdInfoKHR
import org.lwjgl.vulkan.VkMemoryAllocateInfo
import org.lwjgl.vulkan.VkMemoryDedicatedAllocateInfo
import org.lwjgl.vulkan.VkMemoryFdPropertiesKHR
import org.lwjgl.vulkan.VkMemoryRequirements
import org.lwjgl.vulkan.VkPhysicalDeviceDrmPropertiesEXT
import org.lwjgl.vulkan.VkPhysicalDeviceExternalImageFormatInfo
import org.lwjgl.vulkan.VkPhysicalDeviceImageDrmFormatModifierInfoEXT
import org.lwjgl.vulkan.VkPhysicalDeviceImageFormatInfo2
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2
import org.lwjgl.vulkan.VkSubresourceLayout

/**
 * dma-bufs from another driver (WebKit's frames) as Vulkan images.
 *
 * The other side has to render on the same GPU and pick a layout Vulkan can
 * import, so the host tells it both: the GPU's render node, and the
 * modifiers it can import and blit from.
 */
internal object Dmabuf {
    /** DRM_FORMAT_ARGB8888: premultiplied BGRA in memory, which is VK_FORMAT_B8G8R8A8_UNORM. */
    const val FOURCC_ARGB8888 = 0x34325241

    fun isSupported(gpu: GpuDevice): Boolean = listOf(
        "VK_KHR_external_memory_fd",
        "VK_EXT_external_memory_dma_buf",
        "VK_EXT_image_drm_format_modifier",
        "VK_EXT_queue_family_foreign",
    ).all(gpu::hasExtension)

    /** The GPU's DRM primary and render nodes (/dev/dri/cardN, /dev/dri/renderDN), for the other side to render on. */
    fun nodes(gpu: GpuDevice): Pair<String, String>? = stackPush().use { s ->
        val available = s.mallocInt(1).also {
            vkEnumerateDeviceExtensionProperties(gpu.physicalDevice, null as java.nio.ByteBuffer?, it, null)
        }
        val props = org.lwjgl.vulkan.VkExtensionProperties.malloc(available.get(0), s)
        vkEnumerateDeviceExtensionProperties(gpu.physicalDevice, null as java.nio.ByteBuffer?, available, props)
        val hasDrm = (0 until available.get(0)).any { props.get(it).extensionNameString() == "VK_EXT_physical_device_drm" }
        if (!hasDrm) return null
        val drm = VkPhysicalDeviceDrmPropertiesEXT.calloc(s).sType(EXTPhysicalDeviceDrm.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRM_PROPERTIES_EXT)
        val properties = VkPhysicalDeviceProperties2.calloc(s)
            .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2)
            .pNext(drm.address())
        VK11.vkGetPhysicalDeviceProperties2(gpu.physicalDevice, properties)
        if (!drm.hasRender() || !drm.hasPrimary()) return null
        "/dev/dri/card${drm.primaryMinor()}" to "/dev/dri/renderD${drm.renderMinor()}"
    }

    /** Modifiers of [format] Vulkan can import as a single plane and blit from. */
    fun importableModifiers(gpu: GpuDevice, format: Int): List<Long> = stackPush().use { s ->
        val list = VkDrmFormatModifierPropertiesListEXT.calloc(s)
            .sType(EXTImageDrmFormatModifier.VK_STRUCTURE_TYPE_DRM_FORMAT_MODIFIER_PROPERTIES_LIST_EXT)
        val properties = VkFormatProperties2.calloc(s).sType(VK11.VK_STRUCTURE_TYPE_FORMAT_PROPERTIES_2).pNext(list.address())
        VK11.vkGetPhysicalDeviceFormatProperties2(gpu.physicalDevice, format, properties)
        val count = list.drmFormatModifierCount()
        if (count == 0) return emptyList()
        // Returned-only in LWJGL: the output array is handed over by address.
        val storage = s.calloc(VkDrmFormatModifierPropertiesEXT.ALIGNOF, count * VkDrmFormatModifierPropertiesEXT.SIZEOF)
        org.lwjgl.system.MemoryUtil.memPutAddress(
            list.address() + VkDrmFormatModifierPropertiesListEXT.PDRMFORMATMODIFIERPROPERTIES,
            org.lwjgl.system.MemoryUtil.memAddress(storage),
        )
        VK11.vkGetPhysicalDeviceFormatProperties2(gpu.physicalDevice, format, properties)
        val entries = VkDrmFormatModifierPropertiesEXT.create(org.lwjgl.system.MemoryUtil.memAddress(storage), count)
        val needed = VK11.VK_FORMAT_FEATURE_TRANSFER_SRC_BIT or VK_FORMAT_FEATURE_BLIT_SRC_BIT
        (0 until count).map { entries.get(it) }
            .filter { it.drmFormatModifierPlaneCount() == 1 && it.drmFormatModifierTilingFeatures() and needed == needed }
            .map { it.drmFormatModifier() }
            .filter { importable(gpu, format, it) }
    }

    private fun importable(gpu: GpuDevice, format: Int, modifier: Long): Boolean = stackPush().use { s ->
        val modifierInfo = VkPhysicalDeviceImageDrmFormatModifierInfoEXT.calloc(s)
            .sType(EXTImageDrmFormatModifier.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_DRM_FORMAT_MODIFIER_INFO_EXT)
            .drmFormatModifier(modifier)
            .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
        val external = VkPhysicalDeviceExternalImageFormatInfo.calloc(s)
            .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_IMAGE_FORMAT_INFO)
            .pNext(modifierInfo.address())
            .handleType(EXTExternalMemoryDmaBuf.VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT)
        val info = VkPhysicalDeviceImageFormatInfo2.calloc(s)
            .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_FORMAT_INFO_2)
            .pNext(external.address())
            .format(format)
            .type(VK_IMAGE_TYPE_2D)
            .tiling(EXTImageDrmFormatModifier.VK_IMAGE_TILING_DRM_FORMAT_MODIFIER_EXT)
            .usage(VK_IMAGE_USAGE_TRANSFER_SRC_BIT)
        val externalProperties = VkExternalImageFormatProperties.calloc(s)
            .sType(VK11.VK_STRUCTURE_TYPE_EXTERNAL_IMAGE_FORMAT_PROPERTIES)
        val result = VkImageFormatProperties2.calloc(s)
            .sType(VK11.VK_STRUCTURE_TYPE_IMAGE_FORMAT_PROPERTIES_2)
            .pNext(externalProperties.address())
        VK11.vkGetPhysicalDeviceImageFormatProperties2(gpu.physicalDevice, info, result) == VK_SUCCESS &&
            externalProperties.externalMemoryProperties().externalMemoryFeatures() and
            VK11.VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT != 0
    }

    /** One imported buffer. The image is in the foreign queue family until taken over. */
    class Image(private val gpu: GpuDevice, val image: Long, private val memory: Long, val width: Int, val height: Int) : AutoCloseable {
        override fun close() {
            vkDestroyImage(gpu.device, image, null)
            vkFreeMemory(gpu.device, memory, null)
        }
    }

    /** Imports a single-plane dma-buf; [fd] stays the caller's (it is duplicated). */
    fun import(gpu: GpuDevice, fd: Int, format: Int, modifier: Long, offset: Int, stride: Int, width: Int, height: Int): Image =
        stackPush().use { s ->
            val layout = VkSubresourceLayout.calloc(1, s)
            layout.get(0).offset(offset.toLong()).rowPitch(stride.toLong())
            val explicit = VkImageDrmFormatModifierExplicitCreateInfoEXT.calloc(s)
                .sType(EXTImageDrmFormatModifier.VK_STRUCTURE_TYPE_IMAGE_DRM_FORMAT_MODIFIER_EXPLICIT_CREATE_INFO_EXT)
                .drmFormatModifier(modifier)
                .pPlaneLayouts(layout)
            val external = VkExternalMemoryImageCreateInfo.calloc(s)
                .sType(VK11.VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO)
                .pNext(explicit.address())
                .handleTypes(EXTExternalMemoryDmaBuf.VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT)
            val info = VkImageCreateInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                .pNext(external.address())
                .imageType(VK_IMAGE_TYPE_2D)
                .format(format)
                .mipLevels(1)
                .arrayLayers(1)
                .samples(VK_SAMPLE_COUNT_1_BIT)
                .tiling(EXTImageDrmFormatModifier.VK_IMAGE_TILING_DRM_FORMAT_MODIFIER_EXT)
                .usage(VK_IMAGE_USAGE_TRANSFER_SRC_BIT)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
                .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
            info.extent().width(width).height(height).depth(1)
            val handle = s.mallocLong(1)
            vkCheck(vkCreateImage(gpu.device, info, null, handle), "vkCreateImage(dmabuf)")
            val image = handle.get(0)

            val owned = Libc.dup(fd)
            check(owned >= 0) { "dup failed" }
            try {
                val fdProperties = VkMemoryFdPropertiesKHR.calloc(s).sType(KHRExternalMemoryFd.VK_STRUCTURE_TYPE_MEMORY_FD_PROPERTIES_KHR)
                vkCheck(
                    KHRExternalMemoryFd.vkGetMemoryFdPropertiesKHR(
                        gpu.device, EXTExternalMemoryDmaBuf.VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT, owned, fdProperties,
                    ),
                    "vkGetMemoryFdPropertiesKHR",
                )
                val requirements = VkMemoryRequirements.malloc(s)
                vkGetImageMemoryRequirements(gpu.device, image, requirements)
                val bits = requirements.memoryTypeBits() and fdProperties.memoryTypeBits()
                check(bits != 0) { "no memory type can hold the dma-buf" }
                val import = VkImportMemoryFdInfoKHR.calloc(s)
                    .sType(KHRExternalMemoryFd.VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR)
                    .handleType(EXTExternalMemoryDmaBuf.VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT)
                    .fd(owned)
                val dedicated = VkMemoryDedicatedAllocateInfo.calloc(s)
                    .sType(VK11.VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO)
                    .pNext(import.address())
                    .image(image)
                val allocate = VkMemoryAllocateInfo.calloc(s)
                    .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                    .pNext(dedicated.address())
                    .allocationSize(requirements.size())
                    .memoryTypeIndex(Integer.numberOfTrailingZeros(bits))
                val memory = s.mallocLong(1)
                vkCheck(vkAllocateMemory(gpu.device, allocate, null, memory), "vkAllocateMemory(dmabuf)")
                // The import took ownership of the descriptor.
                vkCheck(vkBindImageMemory(gpu.device, image, memory.get(0), 0), "vkBindImageMemory(dmabuf)")
                Image(gpu, image, memory.get(0), width, height)
            } catch (error: Throwable) {
                vkDestroyImage(gpu.device, image, null)
                Libc.close(owned)
                throw error
            }
        }
}

/** The bits of libc the host needs. */
internal object Libc {
    private val linker = java.lang.foreign.Linker.nativeLinker()
    private val dupHandle = linker.downcallHandle(
        linker.defaultLookup().find("dup").orElseThrow(),
        java.lang.foreign.FunctionDescriptor.of(java.lang.foreign.ValueLayout.JAVA_INT, java.lang.foreign.ValueLayout.JAVA_INT),
    )

    private val closeHandle = linker.downcallHandle(
        linker.defaultLookup().find("close").orElseThrow(),
        java.lang.foreign.FunctionDescriptor.of(java.lang.foreign.ValueLayout.JAVA_INT, java.lang.foreign.ValueLayout.JAVA_INT),
    )

    fun dup(fd: Int): Int = dupHandle.invokeExact(fd) as Int

    private val fstatHandle = linker.downcallHandle(
        linker.defaultLookup().find("fstat").orElseThrow(),
        java.lang.foreign.FunctionDescriptor.of(
            java.lang.foreign.ValueLayout.JAVA_INT, java.lang.foreign.ValueLayout.JAVA_INT, java.lang.foreign.ValueLayout.ADDRESS,
        ),
    )

    /** The inode behind [fd] (struct stat's st_ino, after the 8-byte st_dev on 64-bit Linux), or -1. */
    fun inode(fd: Int): Long = java.lang.foreign.Arena.ofConfined().use { a ->
        val stat = a.allocate(256)
        if (fstatHandle.invokeExact(fd, stat) as Int != 0) -1L else stat.get(java.lang.foreign.ValueLayout.JAVA_LONG, 8)
    }

    private val pollHandle = linker.downcallHandle(
        linker.defaultLookup().find("poll").orElseThrow(),
        java.lang.foreign.FunctionDescriptor.of(
            java.lang.foreign.ValueLayout.JAVA_INT, java.lang.foreign.ValueLayout.ADDRESS,
            java.lang.foreign.ValueLayout.JAVA_LONG, java.lang.foreign.ValueLayout.JAVA_INT,
        ),
    )

    /** Blocks until [fd] is readable (a sync file: signalled), at most a second. */
    fun waitReadable(fd: Int) {
        java.lang.foreign.Arena.ofConfined().use { a ->
            val pfd = a.allocate(8)
            pfd.set(java.lang.foreign.ValueLayout.JAVA_INT, 0, fd)
            pfd.set(java.lang.foreign.ValueLayout.JAVA_SHORT, 4, 1)
            pollHandle.invokeExact(pfd, 1L, 1000) as Int
        }
    }
    fun close(fd: Int): Int = closeHandle.invokeExact(fd) as Int

    private val memfdCreateHandle = linker.downcallHandle(
        linker.defaultLookup().find("memfd_create").orElseThrow(),
        java.lang.foreign.FunctionDescriptor.of(java.lang.foreign.ValueLayout.JAVA_INT, java.lang.foreign.ValueLayout.ADDRESS, java.lang.foreign.ValueLayout.JAVA_INT),
    )
    private val writeHandle = linker.downcallHandle(
        linker.defaultLookup().find("write").orElseThrow(),
        java.lang.foreign.FunctionDescriptor.of(java.lang.foreign.ValueLayout.JAVA_LONG, java.lang.foreign.ValueLayout.JAVA_INT, java.lang.foreign.ValueLayout.ADDRESS, java.lang.foreign.ValueLayout.JAVA_LONG),
    )

    /** An anonymous shared-memory file holding [bytes], or -1. */
    fun memfd(name: String, bytes: ByteArray): Int = java.lang.foreign.Arena.ofConfined().use { a ->
        val fd = memfdCreateHandle.invokeExact(a.allocateFrom(name), MFD_CLOEXEC) as Int
        if (fd < 0) return -1
        val data = a.allocate(bytes.size.toLong())
        java.lang.foreign.MemorySegment.copy(bytes, 0, data, java.lang.foreign.ValueLayout.JAVA_BYTE, 0L, bytes.size)
        if (writeHandle.invokeExact(fd, data, bytes.size.toLong()) as Long != bytes.size.toLong()) {
            close(fd)
            return -1
        }
        fd
    }

    private const val MFD_CLOEXEC = 1
}
