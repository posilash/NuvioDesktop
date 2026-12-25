package com.nuvio.app.wayland.gpu

import co.touchlab.kermit.Logger
import org.lwjgl.glfw.GLFWVulkan.glfwGetRequiredInstanceExtensions
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.KHRSurface
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VK13
import org.lwjgl.vulkan.VkApplicationInfo
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkDeviceCreateInfo
import org.lwjgl.vulkan.VkDeviceQueueCreateInfo
import org.lwjgl.vulkan.VkExtensionProperties
import org.lwjgl.vulkan.VkInstance
import org.lwjgl.vulkan.VkInstanceCreateInfo
import org.lwjgl.vulkan.VkPhysicalDevice
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2
import org.lwjgl.vulkan.VkPhysicalDeviceProperties
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan11Features
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan13Features
import org.lwjgl.vulkan.VkQueue
import org.lwjgl.vulkan.VkQueueFamilyProperties
import java.nio.ByteBuffer
import java.util.concurrent.locks.ReentrantLock

/** A queue family and how many of its queues are used. */
internal data class QueueFamily(val index: Int, val count: Int)

/**
 * The process's one Vulkan instance and device.
 *
 * The window, the scene and every player render on it; each mpv imports it
 * (render_vk.h, MPV_RENDER_PARAM_VULKAN_IMPORT_PARAMS), so it is created with
 * what mpv requires, from [requiredFeatures].
 */
internal class GpuDevice private constructor(
    val instance: VkInstance,
    val instanceExtensions: List<String>,
    val physicalDevice: VkPhysicalDevice,
    val device: VkDevice,
    val deviceExtensions: List<String>,
    val apiVersion: Int,
    val deviceName: String,
    /** Graphics queue family; mpv renders on its queue 0. */
    val graphics: QueueFamily,
    /** mpv's asynchronous compute and transfer families, when the GPU has dedicated ones. */
    val compute: QueueFamily?,
    val transfer: QueueFamily?,
    /** The queue the host submits on: its own where the family has two. */
    val hostQueue: VkQueue,
    val hostQueueIndex: Int,
    /** The VkPhysicalDeviceFeatures2 chain the device was created with. */
    val enabledFeatures: Long,
    private val featureMemory: List<Long>,
) : AutoCloseable {

    /** Every family mpv may touch an image from; its targets are shared with all of them. */
    val mpvFamilies: List<Int> = listOfNotNull(graphics.index, compute?.index, transfer?.index).distinct()

    fun hasExtension(name: String) = name in deviceExtensions

    private val locks: Map<Int, Array<ReentrantLock>> =
        listOfNotNull(graphics, compute, transfer).distinctBy { it.index }
            .associate { family -> family.index to Array(family.count) { ReentrantLock() } }

    /**
     * Queue synchronization for everyone on the device, mpv included through
     * its lock callbacks: one lock per queue, held around queue operations only.
     */
    fun lockQueue(family: Int, index: Int) = locks.getValue(family)[index].lock()
    fun unlockQueue(family: Int, index: Int) = locks.getValue(family)[index].unlock()

    inline fun <T> onHostQueue(block: () -> T): T {
        lockQueue(graphics.index, hostQueueIndex)
        try {
            return block()
        } finally {
            unlockQueue(graphics.index, hostQueueIndex)
        }
    }

    override fun close() {
        onHostQueue { vkQueueWaitIdle(hostQueue) }
        vkDestroyDevice(device, null)
        featureMemory.forEach(MemoryUtil::nmemFree)
        vkDestroyInstance(instance, null)
    }

    companion object {
        private val log = Logger.withTag("WaylandGpu")

        /** Instance extensions used when present; the window's own come from GLFW. */
        private val OPTIONAL_INSTANCE_EXTENSIONS = listOf(
            // mpv's swapchain handling with a provided instance, and the
            // pass-through colour space of the HDR video surface.
            "VK_KHR_get_surface_capabilities2",
            "VK_KHR_surface_maintenance1",
            "VK_EXT_surface_maintenance1",
            "VK_EXT_swapchain_colorspace",
        )

        /** Device extensions used when present. */
        private val OPTIONAL_DEVICE_EXTENSIONS = listOf(
            // Zero-copy hardware decoding: CUDA and VAAPI frames are imported.
            "VK_KHR_external_memory_fd",
            "VK_KHR_external_semaphore_fd",
            "VK_EXT_external_memory_dma_buf",
            "VK_EXT_image_drm_format_modifier",
            // WebKit's dmabuf frames are taken over from the foreign queue family.
            "VK_EXT_queue_family_foreign",
        )

        /**
         * Creates the instance. GLFW must already be initialized, since the
         * window's surface extensions come from it.
         */
        fun createInstance(minApiVersion: Int): Pair<VkInstance, List<String>> = stackPush().use { s ->
            val loaderVersion = s.mallocInt(1).also { VK11.vkEnumerateInstanceVersion(it) }.get(0)
            val apiVersion = maxOf(minApiVersion, minOf(loaderVersion, VK13.VK_API_VERSION_1_3))
            val glfwExtensions = glfwGetRequiredInstanceExtensions()
                ?: error("GLFW reports no Vulkan surface support")
            val available = instanceExtensionNames(s)
            val names = (0 until glfwExtensions.capacity()).map { glfwExtensions.getStringUTF8(it) } +
                OPTIONAL_INSTANCE_EXTENSIONS.filter { it in available }
            val app = VkApplicationInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_APPLICATION_INFO)
                .pApplicationName(s.UTF8("Nuvio"))
                .apiVersion(apiVersion)
            val info = VkInstanceCreateInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
                .pApplicationInfo(app)
                .ppEnabledExtensionNames(s.pointers(*names.map { s.UTF8(it) }.toTypedArray()))
            val handle = s.mallocPointer(1)
            vkCheck(vkCreateInstance(info, null, handle), "vkCreateInstance")
            VkInstance(handle.get(0), info) to names.distinct()
        }

        /**
         * Picks a GPU that can present to [surface] and creates the device on it.
         * [requiredFeatures] is libmpv's chain, merged in by structure type.
         */
        /** How many GPUs the Vulkan driver offers; 0 when none is usable (or the driver lost them). */
        fun deviceCount(instance: VkInstance): Int = stackPush().use { s ->
            val count = s.mallocInt(1)
            if (vkEnumeratePhysicalDevices(instance, count, null) != VK_SUCCESS) 0 else count.get(0)
        }

        fun create(
            instance: VkInstance,
            instanceExtensions: List<String>,
            surface: Long,
            requiredFeatures: Long,
            recommendedFeatures: Long,
            preferredDevice: String?,
        ): GpuDevice = stackPush().use { s ->
            val choice = choosePhysicalDevice(s, instance, surface, preferredDevice)
            val physical = choice.device
            val families = queueFamilies(s, physical)

            val computeFamily = families.indexOfFirst {
                it.flags and VK_QUEUE_COMPUTE_BIT != 0 && it.flags and VK_QUEUE_GRAPHICS_BIT == 0
            }.takeIf { it >= 0 }?.let { QueueFamily(it, 1) }
            val transferFamily = families.indexOfFirst {
                it.flags and VK_QUEUE_TRANSFER_BIT != 0 &&
                    it.flags and (VK_QUEUE_GRAPHICS_BIT or VK_QUEUE_COMPUTE_BIT) == 0
            }.takeIf { it >= 0 }?.let { QueueFamily(it, 1) }
            val graphics = QueueFamily(choice.graphicsFamily, minOf(2, families[choice.graphicsFamily].count))

            val queueInfos = VkDeviceQueueCreateInfo.calloc(
                listOfNotNull(graphics, computeFamily, transferFamily).size, s,
            )
            listOfNotNull(graphics, computeFamily, transferFamily).forEachIndexed { i, family ->
                queueInfos.get(i)
                    .sType(VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO)
                    .queueFamilyIndex(family.index)
                    .pQueuePriorities(s.floats(*FloatArray(family.count) { 1f }))
            }

            val available = deviceExtensionNames(s, physical)
            val extensions = listOf("VK_KHR_swapchain") +
                OPTIONAL_DEVICE_EXTENSIONS.filter { it in available }
            val features = FeatureChain(physical, choice.apiVersion)
            features.enable(VkPhysicalDeviceVulkan12Features.TIMELINESEMAPHORE) // render-done signals
            features.merge(recommendedFeatures, required = false)
            val missing = features.merge(requiredFeatures, required = true)
            if (missing.isNotEmpty()) {
                log.e { "GPU lacks features libmpv requires: $missing; video playback will fail" }
            }

            val info = VkDeviceCreateInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO)
                .pNext(features.head)
                .pQueueCreateInfos(queueInfos)
                .ppEnabledExtensionNames(s.pointers(*extensions.map { s.UTF8(it) }.toTypedArray()))
            val handle = s.mallocPointer(1)
            vkCheck(vkCreateDevice(physical, info, null, handle), "vkCreateDevice")
            val device = VkDevice(handle.get(0), physical, info, choice.apiVersion)

            val hostIndex = if (graphics.count > 1) 1 else 0
            val queue = s.mallocPointer(1).also { vkGetDeviceQueue(device, graphics.index, hostIndex, it) }
            log.i {
                "device ${choice.name} (Vulkan ${VK_API_VERSION_MAJOR(choice.apiVersion)}." +
                    "${VK_API_VERSION_MINOR(choice.apiVersion)}), graphics family ${graphics.index} x${graphics.count}, " +
                    "compute ${computeFamily?.index}, transfer ${transferFamily?.index}, extensions $extensions"
            }
            GpuDevice(
                instance = instance,
                instanceExtensions = instanceExtensions,
                physicalDevice = physical,
                device = device,
                deviceExtensions = extensions,
                apiVersion = choice.apiVersion,
                deviceName = choice.name,
                graphics = graphics,
                compute = computeFamily,
                transfer = transferFamily,
                hostQueue = VkQueue(queue.get(0), device),
                hostQueueIndex = hostIndex,
                enabledFeatures = features.head,
                featureMemory = features.memory,
            )
        }

        private class Candidate(
            val device: VkPhysicalDevice,
            val name: String,
            val type: Int,
            val apiVersion: Int,
            val graphicsFamily: Int,
        )

        private fun choosePhysicalDevice(
            s: MemoryStack,
            instance: VkInstance,
            surface: Long,
            preferred: String?,
        ): Candidate {
            val count = s.mallocInt(1)
            vkCheck(vkEnumeratePhysicalDevices(instance, count, null), "vkEnumeratePhysicalDevices")
            val handles = s.mallocPointer(count.get(0))
            vkCheck(vkEnumeratePhysicalDevices(instance, count, handles), "vkEnumeratePhysicalDevices")
            val candidates = (0 until count.get(0)).mapNotNull { i ->
                val device = VkPhysicalDevice(handles.get(i), instance)
                val props = VkPhysicalDeviceProperties.malloc(s).also { vkGetPhysicalDeviceProperties(device, it) }
                if (props.apiVersion() < VK12.VK_API_VERSION_1_2) return@mapNotNull null
                val supported = s.mallocInt(1)
                val family = queueFamilies(s, device).withIndex().firstOrNull { (index, family) ->
                    family.flags and (VK_QUEUE_GRAPHICS_BIT or VK_QUEUE_COMPUTE_BIT) ==
                        (VK_QUEUE_GRAPHICS_BIT or VK_QUEUE_COMPUTE_BIT) &&
                        KHRSurface.vkGetPhysicalDeviceSurfaceSupportKHR(device, index, surface, supported) == VK_SUCCESS &&
                        supported.get(0) == VK_TRUE
                }?.index ?: return@mapNotNull null
                Candidate(
                    device,
                    props.deviceNameString(),
                    props.deviceType(),
                    minOf(props.apiVersion(), instance.capabilities.apiVersion),
                    family,
                )
            }
            check(candidates.isNotEmpty()) { "no Vulkan 1.2 GPU can present to the window" }
            preferred?.takeIf(String::isNotBlank)?.let { wanted ->
                candidates.firstOrNull { it.name.contains(wanted, ignoreCase = true) }?.let { return it }
                log.w { "no GPU matches \"$wanted\"; choosing automatically" }
            }
            val rank = listOf(
                VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU,
                VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU,
                VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU,
                VK_PHYSICAL_DEVICE_TYPE_CPU,
            )
            return candidates.minBy { rank.indexOf(it.type).let { r -> if (r < 0) rank.size else r } }
        }

        private class Family(val flags: Int, val count: Int)

        private fun queueFamilies(s: MemoryStack, device: VkPhysicalDevice): List<Family> {
            val count = s.mallocInt(1)
            vkGetPhysicalDeviceQueueFamilyProperties(device, count, null)
            val props = VkQueueFamilyProperties.malloc(count.get(0), s)
            vkGetPhysicalDeviceQueueFamilyProperties(device, count, props)
            return (0 until count.get(0)).map { Family(props.get(it).queueFlags(), props.get(it).queueCount()) }
        }

        private fun instanceExtensionNames(s: MemoryStack): Set<String> {
            val count = s.mallocInt(1)
            vkEnumerateInstanceExtensionProperties(null as ByteBuffer?, count, null)
            val props = VkExtensionProperties.malloc(count.get(0), s)
            vkEnumerateInstanceExtensionProperties(null as ByteBuffer?, count, props)
            return (0 until count.get(0)).map { props.get(it).extensionNameString() }.toSet()
        }

        private fun deviceExtensionNames(s: MemoryStack, device: VkPhysicalDevice): Set<String> {
            val count = s.mallocInt(1)
            vkEnumerateDeviceExtensionProperties(device, null as ByteBuffer?, count, null)
            val props = VkExtensionProperties.malloc(count.get(0), s)
            vkEnumerateDeviceExtensionProperties(device, null as ByteBuffer?, count, props)
            return (0 until count.get(0)).map { props.get(it).extensionNameString() }.toSet()
        }
    }
}

/**
 * The feature chain the device is created with: FEATURES_2 and the core
 * 1.1/1.2/1.3 structures, starting from nothing enabled. Other code adds what
 * it needs by field offset, and libmpv's chain is merged in by structure type.
 */
private class FeatureChain(physical: VkPhysicalDevice, apiVersion: Int) {
    private class Struct(val sType: Int, val size: Int)

    private val structs = buildList {
        add(Struct(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, VkPhysicalDeviceFeatures2.SIZEOF))
        add(Struct(VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_FEATURES, VkPhysicalDeviceVulkan11Features.SIZEOF))
        add(Struct(VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES, VkPhysicalDeviceVulkan12Features.SIZEOF))
        if (apiVersion >= VK13.VK_API_VERSION_1_3) {
            add(Struct(VK13.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES, VkPhysicalDeviceVulkan13Features.SIZEOF))
        }
    }

    /** Enabled features, then what the GPU supports, as two parallel chains. */
    private val enabled = allocate()
    private val supported = allocate().also {
        VK11.nvkGetPhysicalDeviceFeatures2(physical, it.first())
    }

    val head: Long get() = enabled.first()
    val memory: List<Long> get() = enabled + supported

    private fun allocate(): List<Long> {
        val addresses = structs.map { MemoryUtil.nmemCalloc(1, it.size.toLong()) }
        addresses.forEachIndexed { i, address ->
            MemoryUtil.memPutInt(address, structs[i].sType)
            MemoryUtil.memPutAddress(address + POINTER_OFFSET, addresses.getOrElse(i + 1) { 0L })
        }
        return addresses
    }

    /** Enables a VkPhysicalDeviceVulkan12Features field, given its offset. */
    fun enable(vulkan12Offset: Int) {
        val i = structs.indexOfFirst { it.sType == VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES }
        MemoryUtil.memPutInt(enabled[i] + vulkan12Offset, VK_TRUE)
    }

    /**
     * ORs every VkBool32 of [chain] into the matching structure. Returns what
     * the GPU lacks, which is then left disabled; for an optional chain
     * (not [required]) that and structures this host does not know are fine.
     */
    fun merge(chain: Long, required: Boolean): List<String> {
        val missing = mutableListOf<String>()
        var node = chain
        while (node != 0L) {
            val sType = MemoryUtil.memGetInt(node)
            val i = structs.indexOfFirst { it.sType == sType }
            if (i < 0) {
                if (required) missing += "structure $sType"
            } else {
                var offset = FIRST_FIELD_OFFSET
                while (offset + 4 <= structs[i].size) {
                    if (MemoryUtil.memGetInt(node + offset) == VK_TRUE) {
                        if (MemoryUtil.memGetInt(supported[i] + offset) == VK_TRUE) {
                            MemoryUtil.memPutInt(enabled[i] + offset, VK_TRUE)
                        } else if (required) {
                            missing += "structure $sType field at $offset"
                        }
                    }
                    offset += 4
                }
            }
            node = MemoryUtil.memGetAddress(node + POINTER_OFFSET)
        }
        return missing
    }

    companion object {
        private val POINTER_OFFSET = VkPhysicalDeviceFeatures2.PNEXT.toLong()

        // Every one of these structures is sType, pNext, then VkBool32 fields;
        // FEATURES_2 nests VkPhysicalDeviceFeatures, which is all VkBool32 too.
        private val FIRST_FIELD_OFFSET = VkPhysicalDeviceFeatures2.FEATURES.toLong().also {
            check(VkPhysicalDeviceFeatures.SIZEOF % 4 == 0)
        }
    }
}

internal fun vkCheck(result: Int, what: String) {
    check(result == VK_SUCCESS) { "$what failed: VkResult $result" }
}
