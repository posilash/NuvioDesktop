package com.nuvio.wayland

import com.nuvio.wayland.wpe.WpeChrome
import org.lwjgl.glfw.GLFWVulkan.glfwCreateWindowSurface
import org.lwjgl.glfw.GLFWVulkan.glfwGetRequiredInstanceExtensions
import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.system.MemoryUtil.NULL
import org.lwjgl.vulkan.KHRExternalMemoryFd
import org.lwjgl.vulkan.KHRExternalSemaphoreFd
import org.lwjgl.vulkan.KHRSurface
import org.lwjgl.vulkan.KHRSwapchain
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VkApplicationInfo
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo
import org.lwjgl.vulkan.VkCommandBufferBeginInfo
import org.lwjgl.vulkan.VkCommandPoolCreateInfo
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkDeviceCreateInfo
import org.lwjgl.vulkan.EXTExternalMemoryDmaBuf
import org.lwjgl.vulkan.EXTImageDrmFormatModifier
import org.lwjgl.vulkan.EXTQueueFamilyForeign
import org.lwjgl.vulkan.EXTSwapchainColorspace
import org.lwjgl.vulkan.VkDeviceQueueCreateInfo
import org.lwjgl.vulkan.VkExtensionProperties
import org.lwjgl.vulkan.VkExternalMemoryImageCreateInfo
import org.lwjgl.vulkan.VkFenceCreateInfo
import org.lwjgl.vulkan.VkImageBlit
import org.lwjgl.vulkan.VkImageCreateInfo
import org.lwjgl.vulkan.VkImageMemoryBarrier
import org.lwjgl.vulkan.VkInstance
import org.lwjgl.vulkan.VkInstanceCreateInfo
import org.lwjgl.vulkan.VkMemoryAllocateInfo
import org.lwjgl.vulkan.VkMemoryDedicatedAllocateInfo
import org.lwjgl.vulkan.VkMemoryRequirements
import org.lwjgl.vulkan.VkPhysicalDevice
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties
import org.lwjgl.vulkan.VkPhysicalDeviceProperties
import org.lwjgl.vulkan.VkPresentInfoKHR
import org.lwjgl.vulkan.VkQueue
import org.lwjgl.vulkan.VkQueueFamilyProperties
import org.lwjgl.vulkan.VkSemaphoreCreateInfo
import org.lwjgl.vulkan.VkSubmitInfo
import org.lwjgl.vulkan.VkSurfaceCapabilitiesKHR
import org.lwjgl.vulkan.VkSurfaceFormatKHR
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR
import java.nio.ByteBuffer

/**
 * Owns the Vulkan device and the swapchains of the window and its subsurfaces.
 *
 * One device carries everything: mpv renders on it ([sharedDevice]), the
 * scene's Skia context renders on it ([makeUiContext]), the window shows a
 * copy of the scene, and the video and the web chrome each get a swapchain on
 * a subsurface of their own ([attachVideoSurface], [attachChromeSurface]).
 * Nothing crosses to another API, and nothing here draws.
 */
class VkPresenter(private val window: Long) {

    companion object {
        // The external-memory pair is mpv's: its zero-copy nvdec interop
        // refuses to load unless the device has both enabled.
        private val DEVICE_EXTENSIONS = listOf(
            KHRSwapchain.VK_KHR_SWAPCHAIN_EXTENSION_NAME,
            KHRExternalMemoryFd.VK_KHR_EXTERNAL_MEMORY_FD_EXTENSION_NAME,
            KHRExternalSemaphoreFd.VK_KHR_EXTERNAL_SEMAPHORE_FD_EXTENSION_NAME,
        )

        /**
         * Wanted, not required: importing the web chrome's dmabuf needs all
         * three, and a device without them cannot show the chrome. Nothing
         * here may assume a particular GPU.
         */
        private val DMABUF_EXTENSIONS = listOf(
            EXTExternalMemoryDmaBuf.VK_EXT_EXTERNAL_MEMORY_DMA_BUF_EXTENSION_NAME,
            EXTImageDrmFormatModifier.VK_EXT_IMAGE_DRM_FORMAT_MODIFIER_EXTENSION_NAME,
            EXTQueueFamilyForeign.VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME,
        )
    }

    // mpv, through libplacebo, will not create a render context on a device
    // without these. The device is shared with it and with Skia, so it has to
    // satisfy the strictest of the three; heap-allocated because mpv holds the
    // pointer for the life of its render context.
    private var f13: org.lwjgl.vulkan.VkPhysicalDeviceVulkan13Features? = null
    private var f12: org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features? = null
    private var f11: org.lwjgl.vulkan.VkPhysicalDeviceVulkan11Features? = null
    private var features2: org.lwjgl.vulkan.VkPhysicalDeviceFeatures2? = null

    /** The device, for mpv to render on instead of creating its own. */
    fun sharedDevice() = VideoPipelineVk.SharedDevice(
        instance = instance,
        physicalDevice = physicalDevice,
        device = device,
        queue = mpvQueue,
        queueFamily = queueFamily,
        featuresChain = features2!!.address(),
        extensions = enabledExtensions,
        // Only when they share one: with a queue each there is nothing to
        // serialise, and the lock would only put them back in each other's way.
        queueLock = if (separateQueues) null else queueLock,
    )

    /** Serialises every submission to [queue]; see SharedDevice.queueLock. */
    val queueLock = java.util.concurrent.locks.ReentrantLock()

    /** Runs [block] holding [queueLock]. Every submission here goes through it. */
    /**
     * Guards submission to [queue]. ALWAYS locks.
     *
     * Splitting the queues took mpv off this one; it did not make us the only
     * user of it. The host submits and presents here, and the scene thread
     * submits its recordings here too. Skipping the lock when the queues were
     * separate conflated "mpv is elsewhere" with "nobody else is here", and
     * vkQueuePresentKHR raced a scene submit into a segfault.
     *
     * mpv keeps its own lock, or none: SharedDevice.queueLock is null when it
     * has queue 0 to itself, and its own submits all come from one thread.
     */
    private inline fun <T> withQueue(block: () -> T): T {
        queueLock.lock()
        try { return block() } finally { queueLock.unlock() }
    }

    /** Handles for whoever else renders on this device -- mpv and Skia. */
    val featuresChain: Long get() = features2?.address() ?: 0L
    val deviceExtensions: List<String> get() = enabledExtensions

    /** The format the scene must render into to be copyable to the target. */
    val targetFormat: Int get() = swapFormat

    /** Whether [importDmabuf] can be used at all on this device. */
    var dmabufImportSupported = false
        private set
    private var enabledExtensions: List<String> = DEVICE_EXTENSIONS

    private lateinit var instance: VkInstance

    private lateinit var physicalDevice: VkPhysicalDevice
    private lateinit var device: VkDevice
    private lateinit var queue: VkQueue
    /** mpv's queue: index 0, which is the only one it can be given. */
    private lateinit var mpvQueue: VkQueue
    private var queueFamily = 0
    private var queueCount = 1
    private var presentMode = KHRSurface.VK_PRESENT_MODE_FIFO_KHR

    /** The colour space in force. */
    var swapColorSpace = KHRSurface.VK_COLOR_SPACE_SRGB_NONLINEAR_KHR
        private set


    /** Bits per colour channel, to prefer depth when a colour space needs it. */
    private fun formatDepth(format: Int): Int = when (format) {
        VK_FORMAT_R16G16B16A16_SFLOAT -> 16
        // A2B10G10R10 / A2R10G10B10 packed.
        64, 58 -> 10
        else -> 8
    }
    private var separateQueues = false
    private var deviceName = "?"

    /** PCI ids of the presenting GPU, so the chrome can render on the same one. */
    var pciVendorId = 0
        private set
    var pciDeviceId = 0
        private set

    private var surface = VK_NULL_HANDLE
    private var swapchain = VK_NULL_HANDLE
    private var swapImages = LongArray(0)
    private var swapFormat = 0
    private var swapWidth = 0
    private var swapHeight = 0
    /** Exactly what the swapchain images were created with, so the wrap can
     *  describe them truthfully instead of guessing. */
    private var swapUsage = 0

    private var cmdPool = VK_NULL_HANDLE
    private var cmdBuf: VkCommandBuffer? = null
    private var submitFence = VK_NULL_HANDLE
    /** Signalled behind the scene's submit, so the scene thread waits outside the queue lock. */
    private var uiFence = VK_NULL_HANDLE
    private var imageAvailable = VK_NULL_HANDLE
    // One per swapchain image, not one shared. The fence only says the command
    // buffer finished; it says nothing about vkQueuePresentKHR having consumed
    // the semaphore, so a shared one gets re-signalled while still signalled --
    // VUID-vkQueueSubmit-pSignalSemaphores-00067, and undefined behaviour after.
    private var renderFinished = LongArray(0)

    // The frame's size: the swapchain's extent.
    private var targetWidth = 0
    private var targetHeight = 0
    private var everSubmitted = false

    private val videoLog = System.getProperty("nuvio.wayland.videoLog")?.toBoolean() == true

    /** Raw handles, for a Skia Vulkan context sharing this device. */
    val instanceHandle: Long get() = instance.address()
    val physicalDeviceHandle: Long get() = physicalDevice.address()
    val deviceHandle: Long get() = device.address()
    val queueHandle: Long get() = queue.address()
    val graphicsQueueIndex: Int get() = queueFamily

    /** Size of the frame. The surface decides it, not GLFW: a window with no
     *  client API has no framebuffer for GLFW to report. */
    val width: Int get() = targetWidth
    val height: Int get() = targetHeight

    /** Bumped whenever the swapchain is rebuilt, so the host re-lays out. */
    var generation = 0
        private set

    private fun check(r: Int, what: String) {
        check(r == VK_SUCCESS || r == KHRSwapchain.VK_SUBOPTIMAL_KHR) { "$what failed: $r" }
    }

    fun init(width: Int, height: Int) {
        createInstanceAndDevice()
        createSurface()
        createCommandsAndSync()
        createSwapchain(width, height)
        // Match the swapchain, not the request: the surface's extent is the
        // only size that presents without scaling.
        targetWidth = swapWidth
        targetHeight = swapHeight
        val modeName = when (presentMode) {
            KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR -> "IMMEDIATE"
            KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR -> "MAILBOX"
            else -> "FIFO"
        }
        println(
            "vk-present: $deviceName swapchain=${swapWidth}x$swapHeight " +
                "images=${swapImages.size} mode=$modeName",
        )
    }

    private fun createInstanceAndDevice() {
        stackPush().use { s ->
            val app = VkApplicationInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_APPLICATION_INFO)
                .pApplicationName(s.ASCII("nuvio-wayland"))
                // 1.3: the device enables 1.2/1.3 features (timeline
                // semaphores, synchronization2) that libplacebo calls into.
                // Declaring 1.1 left those entry points null under layers.
                .apiVersion(org.lwjgl.vulkan.VK13.VK_API_VERSION_1_3)
            // Whatever GLFW says this window system needs: VK_KHR_surface plus
            // the Wayland platform extension.
            val required = glfwGetRequiredInstanceExtensions()
                ?: error("glfwGetRequiredInstanceExtensions returned null")
            // The video surface's pass-through colour space comes from
            // VK_EXT_swapchain_colorspace.
            val colorspace = EXTSwapchainColorspace.VK_EXT_SWAPCHAIN_COLOR_SPACE_EXTENSION_NAME
            val ic = s.mallocInt(1)
            vkEnumerateInstanceExtensionProperties(null as CharSequence?, ic, null)
            val available = VkExtensionProperties.malloc(ic.get(0), s)
            vkEnumerateInstanceExtensionProperties(null as CharSequence?, ic, available)
            val names = (0 until required.remaining()).map { required.getStringASCII(required.position() + it) } +
                listOf(colorspace).filter { want -> available.any { it.extensionNameString() == want } }
            val extensions = s.mallocPointer(names.size)
            names.forEach { extensions.put(s.ASCII(it)) }
            extensions.flip()
            val ici = VkInstanceCreateInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
                .pApplicationInfo(app)
                .ppEnabledExtensionNames(extensions)
            val pp = s.mallocPointer(1)
            check(vkCreateInstance(ici, null, pp), "vkCreateInstance")
            instance = VkInstance(pp.get(0), ici)

            val count = s.mallocInt(1)
            check(vkEnumeratePhysicalDevices(instance, count, null), "vkEnumeratePhysicalDevices")
            check(count.get(0) > 0) { "no Vulkan devices" }
            val devs = s.mallocPointer(count.get(0))
            check(vkEnumeratePhysicalDevices(instance, count, devs), "vkEnumeratePhysicalDevices")
            physicalDevice = VkPhysicalDevice(devs.get(0), instance)

            val props = VkPhysicalDeviceProperties.calloc(s)
            vkGetPhysicalDeviceProperties(physicalDevice, props)
            deviceName = props.deviceNameString()
            pciVendorId = props.vendorID()
            pciDeviceId = props.deviceID()

            val qc = s.mallocInt(1)
            vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, qc, null)
            val qprops = VkQueueFamilyProperties.calloc(qc.get(0), s)
            vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, qc, qprops)
            // Graphics AND compute: mpv wants all three kinds from one family,
            // and this device is shared with it.
            queueFamily = (0 until qc.get(0)).firstOrNull {
                val f = qprops.get(it).queueFlags()
                f and VK_QUEUE_GRAPHICS_BIT != 0 && f and VK_QUEUE_COMPUTE_BIT != 0
            } ?: error("no graphics+compute queue family")
            // Two queues if the family has them: one for mpv, one for Skia and
            // the present. Sharing a single queue means every submission takes
            // the lock, and Skia's is a synchronous submit at frame rate --
            // measured mpv down to 11 renders/s against a 24fps stream, waiting
            // for a queue it could not get. Cross-queue ordering is already
            // handled: the video handoff rides on semaphores either way.
            queueCount = minOf(2, qprops.get(queueFamily).queueCount())
            separateQueues = queueCount > 1

            val extCount = s.mallocInt(1)
            check(
                vkEnumerateDeviceExtensionProperties(physicalDevice, null as ByteBuffer?, extCount, null),
                "vkEnumerateDeviceExtensionProperties",
            )
            val eprops = VkExtensionProperties.calloc(extCount.get(0))
            try {
                check(
                    vkEnumerateDeviceExtensionProperties(physicalDevice, null as ByteBuffer?, extCount, eprops),
                    "vkEnumerateDeviceExtensionProperties",
                )
                val available = (0 until extCount.get(0)).map { eprops.get(it).extensionNameString() }.toSet()
                for (e in DEVICE_EXTENSIONS) check(e in available) { "$deviceName lacks $e" }
                val dmabuf = DMABUF_EXTENSIONS.filter { it in available }
                dmabufImportSupported = dmabuf.size == DMABUF_EXTENSIONS.size
                enabledExtensions = DEVICE_EXTENSIONS + if (dmabufImportSupported) dmabuf else emptyList()
                if (!dmabufImportSupported) {
                    println(
                        "vk-dmabuf: $deviceName lacks " +
                            DMABUF_EXTENSIONS.filterNot { it in available }.joinToString() +
                            " -- the player controls cannot be shown",
                    )
                }
            } finally {
                eprops.free()
            }

            f13 = org.lwjgl.vulkan.VkPhysicalDeviceVulkan13Features.calloc()
                .sType(org.lwjgl.vulkan.VK13.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES)
                .synchronization2(true)
                .dynamicRendering(true)
                .maintenance4(true)
            f12 = org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features.calloc()
                .sType(org.lwjgl.vulkan.VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES)
                .pNext(f13!!.address())
                .hostQueryReset(true)
                .timelineSemaphore(true)
                .bufferDeviceAddress(true)
                .descriptorIndexing(true)
                .uniformBufferStandardLayout(true)
                .shaderSubgroupExtendedTypes(true)
                .vulkanMemoryModel(true)
                .vulkanMemoryModelDeviceScope(true)
            f11 = org.lwjgl.vulkan.VkPhysicalDeviceVulkan11Features.calloc()
                .sType(org.lwjgl.vulkan.VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_FEATURES)
                .pNext(f12!!.address())
                .samplerYcbcrConversion(true)
                .storageBuffer16BitAccess(true)
            features2 = org.lwjgl.vulkan.VkPhysicalDeviceFeatures2.calloc()
                .sType(org.lwjgl.vulkan.VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2)
                .pNext(f11!!.address())
            features2!!.features()
                .shaderImageGatherExtended(true)
                .shaderStorageImageReadWithoutFormat(true)
                .shaderStorageImageWriteWithoutFormat(true)

            val qci = VkDeviceQueueCreateInfo.calloc(1, s)
            qci.get(0)
                .sType(VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO)
                .queueFamilyIndex(queueFamily)
                .pQueuePriorities(
                    if (separateQueues) s.floats(1.0f, 1.0f) else s.floats(1.0f),
                )
            val extNames = s.mallocPointer(enabledExtensions.size)
            for (e in enabledExtensions) extNames.put(s.ASCII(e))
            extNames.flip()
            val dci = VkDeviceCreateInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO)
                .pNext(features2!!.address())
                .pQueueCreateInfos(qci)
                .ppEnabledExtensionNames(extNames)
            val pd = s.mallocPointer(1)
            check(vkCreateDevice(physicalDevice, dci, null, pd), "vkCreateDevice")
            device = VkDevice(pd.get(0), physicalDevice, dci)
            // Index 1 is ours when there is one; mpv keeps index 0, because
            // mpv_vulkan_queue counts from queue 0 and cannot be offset.
            vkGetDeviceQueue(device, queueFamily, if (separateQueues) 1 else 0, pd)
            queue = VkQueue(pd.get(0), device)
            vkGetDeviceQueue(device, queueFamily, 0, pd)
            mpvQueue = if (separateQueues) VkQueue(pd.get(0), device) else queue
            println(
                "vk-queue: family=$queueFamily " +
                    if (separateQueues) "skia=1 mpv=0 (no lock)" else "shared=0 (locked)",
            )
        }
    }

    private fun createSurface() {
        stackPush().use { s ->
            val p = s.mallocLong(1)
            check(glfwCreateWindowSurface(instance, window, null, p), "glfwCreateWindowSurface")
            surface = p.get(0)
            val supported = s.mallocInt(1)
            KHRSurface.vkGetPhysicalDeviceSurfaceSupportKHR(physicalDevice, queueFamily, surface, supported)
            check(supported.get(0) == VK_TRUE) { "queue family cannot present to this surface" }
        }
    }

    private fun createCommandsAndSync() {
        stackPush().use { s ->
            val cpi = VkCommandPoolCreateInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                .queueFamilyIndex(queueFamily)
            val pl = s.mallocLong(1)
            check(vkCreateCommandPool(device, cpi, null, pl), "vkCreateCommandPool")
            cmdPool = pl.get(0)

            val cbi = VkCommandBufferAllocateInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                .commandPool(cmdPool)
                .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                .commandBufferCount(1)
            val pb = s.mallocPointer(1)
            check(vkAllocateCommandBuffers(device, cbi, pb), "vkAllocateCommandBuffers")
            cmdBuf = VkCommandBuffer(pb.get(0), device)
            val sci = VkSemaphoreCreateInfo.calloc(s).sType(VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO)
            check(vkCreateSemaphore(device, sci, null, pl), "vkCreateSemaphore(imageAvailable)")
            imageAvailable = pl.get(0)

            val fci = VkFenceCreateInfo.calloc(s).sType(VK_STRUCTURE_TYPE_FENCE_CREATE_INFO)
            check(vkCreateFence(device, fci, null, pl), "vkCreateFence")
            submitFence = pl.get(0)
            check(vkCreateFence(device, fci, null, pl), "vkCreateFence(ui)")
            uiFence = pl.get(0)
        }
    }

    /**
     * @param oldSwapchain the swapchain being replaced, so the driver can hand
     *   presentation over without a blank frame. VK_NULL_HANDLE on first build.
     */
    private fun createSwapchain(width: Int, height: Int, oldSwapchain: Long = VK_NULL_HANDLE) {
        stackPush().use { s ->
            val caps = VkSurfaceCapabilitiesKHR.calloc(s)
            check(
                KHRSurface.vkGetPhysicalDeviceSurfaceCapabilitiesKHR(physicalDevice, surface, caps),
                "vkGetPhysicalDeviceSurfaceCapabilitiesKHR",
            )
            val fc = s.mallocInt(1)
            KHRSurface.vkGetPhysicalDeviceSurfaceFormatsKHR(physicalDevice, surface, fc, null)
            val formats = VkSurfaceFormatKHR.calloc(fc.get(0), s)
            KHRSurface.vkGetPhysicalDeviceSurfaceFormatsKHR(physicalDevice, surface, fc, formats)
            // What the surface actually offers, in its own order of preference,
            // with -Pnuvio.wayland.vkFormat=<VkFormat> to ask for a specific
            // one. Nothing is hardcoded here: a 10-bit or float format with an
            // HDR colour space is chosen the same way when we want one.
            val wanted = System.getProperty("nuvio.wayland.vkFormat")?.toIntOrNull()
            var chosen = formats.get(0)
            if (wanted != null) {
                for (i in 0 until fc.get(0)) {
                    if (formats.get(i).format() == wanted) {
                        chosen = formats.get(i)
                        break
                    }
                }
            }

            // The video is on its own surface, so the window is the UI alone:
            // sRGB, and an 8-bit alpha so the hole over the video stays
            // transparent. A 2-bit alpha would band every fade over it.
            if (wanted == null) {
                for (i in 0 until fc.get(0)) {
                    val f = formats.get(i)
                    if (f.colorSpace() == KHRSurface.VK_COLOR_SPACE_SRGB_NONLINEAR_KHR &&
                        (f.format() == VK_FORMAT_B8G8R8A8_UNORM || f.format() == VK_FORMAT_R8G8B8A8_UNORM)
                    ) {
                        chosen = f
                        break
                    }
                }
            }
            swapColorSpace = chosen.colorSpace()

            if (videoLog) {
                val offered = (0 until fc.get(0)).joinToString(" ") {
                    "${formats.get(it).format()}/${formats.get(it).colorSpace()}"
                }
                println("vk-format: offered=[$offered] chosen=${chosen.format()}/${chosen.colorSpace()}")
            }
            swapFormat = chosen.format()

            swapWidth = if (caps.currentExtent().width() != -1) caps.currentExtent().width() else width
            swapHeight = if (caps.currentExtent().height() != -1) caps.currentExtent().height() else height
            // The frame arrives as a copy of the scene, never a draw.
            swapUsage = caps.supportedUsageFlags() and VK_IMAGE_USAGE_TRANSFER_DST_BIT
            check(swapUsage != 0) {
                "surface cannot be copied into: usage=${caps.supportedUsageFlags()}"
            }
            // Present mode has to agree with who is pacing. The host paces
            // commits onto the vblank grid itself -- that is what took it from
            // 82.5 to 165fps -- and FIFO paces them too, by blocking in
            // acquire. Two pacers beat against each other: the cadence
            // histogram spreads from a clean 6v/7v into 0v/1v bursts with 11v
            // gaps, which is the judder. FIFO is only the last resort.
            val modeCount = s.mallocInt(1)
            KHRSurface.vkGetPhysicalDeviceSurfacePresentModesKHR(
                physicalDevice, surface, modeCount, null,
            )
            val modes = s.mallocInt(modeCount.get(0))
            KHRSurface.vkGetPhysicalDeviceSurfacePresentModesKHR(
                physicalDevice, surface, modeCount, modes,
            )
            val availableModes = (0 until modes.capacity()).map { modes.get(it) }.toSet()
            val wantedModes = listOf(
                KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR,
                KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR,
                KHRSurface.VK_PRESENT_MODE_FIFO_KHR,
            )
            presentMode = wantedModes.first { it in availableModes }
            // FIFO is the only mode guaranteed to exist, so it is the only one
            // that may be asked for with two images; the others need a third to
            // keep acquire from blocking on the one being scanned out.
            val wantImages = if (presentMode == KHRSurface.VK_PRESENT_MODE_FIFO_KHR) 2 else 3
            val minImages = maxOf(caps.minImageCount(), wantImages).let {
                if (caps.maxImageCount() > 0) minOf(it, caps.maxImageCount()) else it
            }

            val sci = VkSwapchainCreateInfoKHR.calloc(s)
                .sType(KHRSwapchain.VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR)
                .surface(surface)
                .minImageCount(minImages)
                .imageFormat(swapFormat)
                .imageColorSpace(swapColorSpace)
                .imageArrayLayers(1)
                .imageUsage(swapUsage)
                .imageSharingMode(VK_SHARING_MODE_EXCLUSIVE)
                .preTransform(caps.currentTransform())
                .compositeAlpha(windowCompositeAlpha(caps))
                .presentMode(presentMode)
                .clipped(true)
                .oldSwapchain(oldSwapchain)
            sci.imageExtent().width(swapWidth).height(swapHeight)

            run {
                val ww = IntArray(1); val wh = IntArray(1)
                org.lwjgl.glfw.GLFW.glfwGetWindowSize(window, ww, wh)
                val fw = IntArray(1); val fh = IntArray(1)
                org.lwjgl.glfw.GLFW.glfwGetFramebufferSize(window, fw, fh)
                val sx = FloatArray(1); val sy = FloatArray(1)
                org.lwjgl.glfw.GLFW.glfwGetWindowContentScale(window, sx, sy)
                println(
                    "vk-size: caps=${caps.currentExtent().width()}x${caps.currentExtent().height()} " +
                        "min=${caps.minImageExtent().width()}x${caps.minImageExtent().height()} " +
                        "max=${caps.maxImageExtent().width()}x${caps.maxImageExtent().height()} " +
                        "win=${ww[0]}x${wh[0]} fb=${fw[0]}x${fh[0]} contentScale=${sx[0]} " +
                        "-> swap=${swapWidth}x$swapHeight",
                )
            }
            val pl = s.mallocLong(1)
            check(KHRSwapchain.vkCreateSwapchainKHR(device, sci, null, pl), "vkCreateSwapchainKHR")
            swapchain = pl.get(0)

            val ic = s.mallocInt(1)
            KHRSwapchain.vkGetSwapchainImagesKHR(device, swapchain, ic, null)
            val imgs = s.mallocLong(ic.get(0))
            KHRSwapchain.vkGetSwapchainImagesKHR(device, swapchain, ic, imgs)
            swapImages = LongArray(ic.get(0)) { imgs.get(it) }

            val sci2 = VkSemaphoreCreateInfo.calloc(s).sType(VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO)
            val ps = s.mallocLong(1)
            renderFinished = LongArray(swapImages.size) {
                check(vkCreateSemaphore(device, sci2, null, ps), "vkCreateSemaphore(renderFinished)")
                ps.get(0)
            }
        }
    }

    /**
     * Premultiplied: the video sits on a subsurface below the window, and the
     * UI's hole has to let it through.
     */
    private fun windowCompositeAlpha(caps: VkSurfaceCapabilitiesKHR): Int {
        val premul = KHRSurface.VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR
        if (caps.supportedCompositeAlpha() and premul != 0) return premul
        System.err.println("vk-video-surface: window cannot be translucent; the video cannot be shown")
        return KHRSurface.VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR
    }

    private fun findMemoryType(typeBits: Int, wanted: Int): Int {
        stackPush().use { s ->
            val mp = VkPhysicalDeviceMemoryProperties.calloc(s)
            vkGetPhysicalDeviceMemoryProperties(physicalDevice, mp)
            for (i in 0 until mp.memoryTypeCount()) {
                if (typeBits and (1 shl i) == 0) continue
                if (mp.memoryTypes(i).propertyFlags() and wanted == wanted) return i
            }
        }
        error("no memory type for $typeBits/$wanted")
    }

    // The scene's buffers. UiPipeline renders into them with its own Skia
    // context and publishes the newest; the window gets a copy of it.
    //
    // Drawing the scene straight into the present target meant paying for it on
    // every present -- measured at 9-29ms of Compose per frame, which dropped
    // the host loop from 165fps to 29-67 and left mpv's frames uncollected
    // (untaken=60-87 per 5s). The scene has to be rasterized on its own cadence,
    // which is the whole reason UiPipeline exists.

    /** One scene buffer: a VkImage Skia renders into and the window copies from. */
    class UiBuffer(
        val image: Long,
        val memory: Long,
        val target: org.jetbrains.skia.BackendRenderTarget,
        val surface: org.jetbrains.skia.Surface,
        val width: Int,
        val height: Int,
        /**
         * The VkFormat it was created with. vkCmdCopyImage to the target is a
         * raw bit copy, so a buffer left at fp16 (64bpp) while the target is
         * A2B10G10R10 (32bpp) comes out as per-pixel noise.
         */
        val format: Int,
        val generation: Int,
    ) {
        /** Bumped by the scene thread on every render into this buffer. */
        @Volatile var version: Long = 0L
    }

    private var uiBufferGeneration = 0

    /** A Skia context of the scene thread's own on this device and queue. */
    fun makeUiContext(): org.jetbrains.skia.DirectContext =
        org.jetbrains.skia.DirectContext.makeVulkan(
            instance.address(), physicalDevice.address(), device.address(), queue.address(), queueFamily,
            org.lwjgl.vulkan.VK.getFunctionProvider().getFunctionAddress("vkGetInstanceProcAddr"),
            org.lwjgl.vulkan.VK.getFunctionProvider().getFunctionAddress("vkGetDeviceProcAddr"),
            VK11.VK_API_VERSION_1_1,
        )

    /** Closing a context waits on the queue, so it takes the queue lock. */
    fun closeUiContext(ctx: org.jetbrains.skia.DirectContext) = withQueue { ctx.close() }

    /**
     * Hand the scene's recorded work to the GPU and wait for it, outside the
     * queue lock: a fence submitted behind it signals once everything before
     * it on the queue is done, without holding up mpv or the present.
     */
    fun submitUi(ctx: org.jetbrains.skia.DirectContext, surface: org.jetbrains.skia.Surface) {
        ctx.flush(surface)
        withQueue {
            ctx.submit(false)
            vkResetFences(device, uiFence)
            vkQueueSubmit(queue, null as VkSubmitInfo.Buffer?, uiFence)
        }
        vkWaitForFences(device, uiFence, true, Long.MAX_VALUE)
    }

    // Skia wraps nothing without both transfer bits (GrVkGpu check_image_info).
    private val uiUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT or VK_IMAGE_USAGE_TRANSFER_SRC_BIT or
        VK_IMAGE_USAGE_TRANSFER_DST_BIT

    private fun skiaColorFormat(format: Int): org.jetbrains.skia.SurfaceColorFormat? = when (format) {
        VK_FORMAT_B8G8R8A8_UNORM -> org.jetbrains.skia.SurfaceColorFormat.BGRA_8888
        VK_FORMAT_R8G8B8A8_UNORM -> org.jetbrains.skia.SurfaceColorFormat.RGBA_8888
        VK_FORMAT_A2B10G10R10_UNORM_PACK32 -> org.jetbrains.skia.SurfaceColorFormat.RGBA_1010102
        VK_FORMAT_R16G16B16A16_SFLOAT -> org.jetbrains.skia.SurfaceColorFormat.RGBA_F16
        else -> null
    }

    /** Allocate a scene buffer for [ctx]. Caller owns it until destroyUiBuffer. */
    fun createUiBuffer(ctx: org.jetbrains.skia.DirectContext, w: Int, h: Int): UiBuffer? {
        val colorFormat = skiaColorFormat(swapFormat) ?: run {
            System.err.println("vk-ui: no Skia colour type for VkFormat $swapFormat")
            return null
        }
        var image = VK_NULL_HANDLE
        var memory = VK_NULL_HANDLE
        stackPush().use { s ->
            val ici = VkImageCreateInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                .imageType(VK_IMAGE_TYPE_2D)
                .format(swapFormat)
                .mipLevels(1)
                .arrayLayers(1)
                .samples(VK_SAMPLE_COUNT_1_BIT)
                .tiling(VK_IMAGE_TILING_OPTIMAL)
                .usage(uiUsage)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
                .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
            ici.extent().width(w).height(h).depth(1)
            val pl = s.mallocLong(1)
            if (vkCreateImage(device, ici, null, pl) != VK_SUCCESS) return null
            image = pl.get(0)
            val mr = VkMemoryRequirements.calloc(s)
            vkGetImageMemoryRequirements(device, image, mr)
            val ai = VkMemoryAllocateInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                .allocationSize(mr.size())
                .memoryTypeIndex(findMemoryType(mr.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT))
            if (vkAllocateMemory(device, ai, null, pl) != VK_SUCCESS) {
                vkDestroyImage(device, image, null); return null
            }
            memory = pl.get(0)
            vkBindImageMemory(device, image, memory, 0)
        }
        // Skia owns the layout from here: it takes the image from UNDEFINED
        // and leaves it in COLOR_ATTACHMENT_OPTIMAL after drawing, which is
        // what presentWindow expects and restores.
        val target = org.jetbrains.skia.BackendRenderTarget.makeVulkan(
            w, h, image, VK_IMAGE_TILING_OPTIMAL, VK_IMAGE_LAYOUT_UNDEFINED, swapFormat, uiUsage, 1, 1,
        )
        val surface = org.jetbrains.skia.Surface.makeFromBackendRenderTarget(
            ctx, target, org.jetbrains.skia.SurfaceOrigin.TOP_LEFT, colorFormat, null,
        )
        if (surface == null) {
            target.close()
            vkFreeMemory(device, memory, null)
            vkDestroyImage(device, image, null)
            return null
        }
        return UiBuffer(image, memory, target, surface, w, h, swapFormat, ++uiBufferGeneration)
    }

    fun destroyUiBuffer(b: UiBuffer) {
        // Our queue only: a device-wide wait would reach into mpv's as well,
        // and needs every queue externally synchronised to be legal.
        withQueue { vkQueueWaitIdle(queue) }
        b.surface.close()
        b.target.close()
        vkFreeMemory(device, b.memory, null)
        vkDestroyImage(device, b.image, null)
    }

    /**
     * One of WebKit's buffers, imported once and reused for every frame it
     * carries. Importing per frame meant a fresh vkAllocateMemory mapping and
     * a free each frame -- up to ~90/s with the chrome animating -- and the
     * driver began failing to map ("can't update VA space for mapping"), which
     * took the app down. Owns its Vulkan objects; [retireChromeBuffer] frees
     * them.
     */
    class ChromeBuffer(
        val vkImage: Long,
        val memory: Long,
        val format: Int,
        val width: Int,
        val height: Int,
    )

    /**
     * Import a WPE dmabuf as a VkImage the chrome's surface is blitted from.
     *
     * The buffer arrives as a dmabuf, which is what EGL_MESA_image_dma_buf_export
     * produces and VK_EXT_external_memory_dma_buf consumes. Nothing is read
     * back or uploaded; the page's own buffer is the blit's source.
     *
     * The fd is consumed on success -- importing transfers ownership -- and
     * closed by the caller on failure.
     */
    /**
     * The DRM modifiers a dmabuf of [fourcc] can be imported with and blitted
     * from, in the driver's order. WebKit is offered only these: left to
     * itself it picked NVIDIA's compressed layout, which Vulkan does not
     * list, and importing that is undefined.
     */
    fun importableModifiers(fourcc: Int): List<Long> {
        val format = drmFourccToVk(fourcc)
        if (!dmabufImportSupported || format == 0) return emptyList()
        return stackPush().use { s ->
            val list = org.lwjgl.vulkan.VkDrmFormatModifierPropertiesListEXT.calloc(s)
                .sType(EXTImageDrmFormatModifier.VK_STRUCTURE_TYPE_DRM_FORMAT_MODIFIER_PROPERTIES_LIST_EXT)
            val fp = org.lwjgl.vulkan.VkFormatProperties2.calloc(s)
                .sType(VK11.VK_STRUCTURE_TYPE_FORMAT_PROPERTIES_2)
                .pNext(list.address())
            VK11.vkGetPhysicalDeviceFormatProperties2(physicalDevice, format, fp)
            val n = list.drmFormatModifierCount()
            if (n == 0) return@use emptyList()
            // Read-only in LWJGL, so the array is handed over by address.
            val raw = s.calloc(8, org.lwjgl.vulkan.VkDrmFormatModifierPropertiesEXT.SIZEOF * n)
            org.lwjgl.system.MemoryUtil.memPutAddress(
                list.address() + org.lwjgl.vulkan.VkDrmFormatModifierPropertiesListEXT.PDRMFORMATMODIFIERPROPERTIES,
                org.lwjgl.system.MemoryUtil.memAddress(raw),
            )
            VK11.vkGetPhysicalDeviceFormatProperties2(physicalDevice, format, fp)
            val props = org.lwjgl.vulkan.VkDrmFormatModifierPropertiesEXT.create(org.lwjgl.system.MemoryUtil.memAddress(raw), n)
            val needed = VK11.VK_FORMAT_FEATURE_TRANSFER_SRC_BIT or VK_FORMAT_FEATURE_BLIT_SRC_BIT or
                VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT
            (0 until n).map { props.get(it) }
                .filter { it.drmFormatModifierPlaneCount() == 1 && it.drmFormatModifierTilingFeatures() and needed == needed }
                .map { it.drmFormatModifier() }
                .filter { importable(format, it, s) }
        }
    }

    private fun importable(format: Int, modifier: Long, s: org.lwjgl.system.MemoryStack): Boolean {
        val mi = org.lwjgl.vulkan.VkPhysicalDeviceImageDrmFormatModifierInfoEXT.calloc(s)
            .sType(EXTImageDrmFormatModifier.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_DRM_FORMAT_MODIFIER_INFO_EXT)
            .drmFormatModifier(modifier)
            .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
        val ei = org.lwjgl.vulkan.VkPhysicalDeviceExternalImageFormatInfo.calloc(s)
            .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_IMAGE_FORMAT_INFO)
            .pNext(mi.address())
            .handleType(EXTExternalMemoryDmaBuf.VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT)
        val fi = org.lwjgl.vulkan.VkPhysicalDeviceImageFormatInfo2.calloc(s)
            .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_FORMAT_INFO_2)
            .pNext(ei.address())
            .format(format)
            .type(VK_IMAGE_TYPE_2D)
            .tiling(EXTImageDrmFormatModifier.VK_IMAGE_TILING_DRM_FORMAT_MODIFIER_EXT)
            .usage(VK_IMAGE_USAGE_TRANSFER_SRC_BIT)
        val ep = org.lwjgl.vulkan.VkExternalImageFormatProperties.calloc(s)
            .sType(VK11.VK_STRUCTURE_TYPE_EXTERNAL_IMAGE_FORMAT_PROPERTIES)
        val ip = org.lwjgl.vulkan.VkImageFormatProperties2.calloc(s)
            .sType(VK11.VK_STRUCTURE_TYPE_IMAGE_FORMAT_PROPERTIES_2)
            .pNext(ep.address())
        return VK11.vkGetPhysicalDeviceImageFormatProperties2(physicalDevice, fi, ip) == VK_SUCCESS &&
            ep.externalMemoryProperties().externalMemoryFeatures() and
            VK11.VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT != 0
    }

    fun importChromeBuffer(d: WpeChrome.Dmabuf): ChromeBuffer? {
        if (!dmabufImportSupported) return null
        val format = drmFourccToVk(d.fourcc)
        if (format == 0) {
            if (!chromeImportFailed) {
                chromeImportFailed = true
                System.err.println(
                    "vk-dmabuf: unhandled fourcc 0x${d.fourcc.toString(16)} from the chrome",
                )
            }
            return null
        }
        stackPush().use { s ->
            // The modifier describes the tiling, so it must be given
            // explicitly along with the plane's real offset and pitch.
            val planeLayout = org.lwjgl.vulkan.VkSubresourceLayout.calloc(1, s)
            planeLayout.get(0)
                .offset(d.offset.toLong())
                .size(0L)
                .rowPitch(d.stride.toLong())
                .arrayPitch(0L)
                .depthPitch(0L)
            val modInfo = org.lwjgl.vulkan.VkImageDrmFormatModifierExplicitCreateInfoEXT.calloc(s)
                .sType(EXTImageDrmFormatModifier.VK_STRUCTURE_TYPE_IMAGE_DRM_FORMAT_MODIFIER_EXPLICIT_CREATE_INFO_EXT)
                .drmFormatModifier(d.modifier)
                .pPlaneLayouts(planeLayout)
            val extInfo = org.lwjgl.vulkan.VkExternalMemoryImageCreateInfo.calloc(s)
                .sType(VK11.VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO)
                .pNext(modInfo.address())
                .handleTypes(EXTExternalMemoryDmaBuf.VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT)
            val ici = VkImageCreateInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                .pNext(extInfo.address())
                .imageType(VK_IMAGE_TYPE_2D)
                .format(format)
                .mipLevels(1)
                .arrayLayers(1)
                .samples(VK_SAMPLE_COUNT_1_BIT)
                .tiling(EXTImageDrmFormatModifier.VK_IMAGE_TILING_DRM_FORMAT_MODIFIER_EXT)
                .usage(VK_IMAGE_USAGE_TRANSFER_SRC_BIT)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
                .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
            ici.extent().width(d.width).height(d.height).depth(1)
            val pImage = s.mallocLong(1)
            if (vkCreateImage(device, ici, null, pImage) != VK_SUCCESS) {
                if (!chromeImportFailed) {
                    chromeImportFailed = true
                    System.err.println(
                        "vk-dmabuf: vkCreateImage rejected modifier 0x${d.modifier.toString(16)}",
                    )
                }
                return null
            }
            val vkImage = pImage.get(0)

            // Which memory types the fd is actually importable into. Guessing
            // with DEVICE_LOCAL instead is how a dmabuf import turns into a
            // driver error a frame later.
            val fdProps = org.lwjgl.vulkan.VkMemoryFdPropertiesKHR.calloc(s)
                .sType(KHRExternalMemoryFd.VK_STRUCTURE_TYPE_MEMORY_FD_PROPERTIES_KHR)
            if (KHRExternalMemoryFd.vkGetMemoryFdPropertiesKHR(
                    device,
                    EXTExternalMemoryDmaBuf.VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT,
                    d.fd, fdProps,
                ) != VK_SUCCESS
            ) {
                vkDestroyImage(device, vkImage, null)
                return null
            }
            val mr = VkMemoryRequirements.calloc(s)
            vkGetImageMemoryRequirements(device, vkImage, mr)
            val typeBits = mr.memoryTypeBits() and fdProps.memoryTypeBits()
            if (typeBits == 0) {
                vkDestroyImage(device, vkImage, null)
                return null
            }
            val dedicated = VkMemoryDedicatedAllocateInfo.calloc(s)
                .sType(VK11.VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO)
                .image(vkImage)
            val importInfo = org.lwjgl.vulkan.VkImportMemoryFdInfoKHR.calloc(s)
                .sType(KHRExternalMemoryFd.VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR)
                .pNext(dedicated.address())
                .handleType(EXTExternalMemoryDmaBuf.VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT)
                .fd(d.fd)
            val mai = VkMemoryAllocateInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                .pNext(importInfo.address())
                .allocationSize(mr.size())
                .memoryTypeIndex(Integer.numberOfTrailingZeros(typeBits))
            val pMem = s.mallocLong(1)
            if (vkAllocateMemory(device, mai, null, pMem) != VK_SUCCESS) {
                vkDestroyImage(device, vkImage, null)
                return null
            }
            val memory = pMem.get(0)
            if (vkBindImageMemory(device, vkImage, memory, 0) != VK_SUCCESS) {
                vkFreeMemory(device, memory, null)
                vkDestroyImage(device, vkImage, null)
                return null
            }

            if (lastChromeSize != (d.width shl 16 or d.height)) {
                lastChromeSize = d.width shl 16 or d.height
                println(
                    "vk-dmabuf: chrome ${d.width}x${d.height} window ${swapWidth}x$swapHeight " +
                        "fourcc=0x${d.fourcc.toString(16)}",
                )
            }
            return ChromeBuffer(vkImage, memory, format, d.width, d.height)
        }
    }

    private var frameCounter = 0L
    private val retiredChromeBuffers = ArrayDeque<Pair<Long, ChromeBuffer>>()

    /** Free [b] once no frame still in flight can be sampling it. */
    fun retireChromeBuffer(b: ChromeBuffer) {
        retiredChromeBuffers.addLast(frameCounter to b)
    }

    private fun drainRetiredChrome() {
        while (retiredChromeBuffers.isNotEmpty() && frameCounter - retiredChromeBuffers.first().first > 3) {
            val b = retiredChromeBuffers.removeFirst().second
            vkFreeMemory(device, b.memory, null)
            vkDestroyImage(device, b.vkImage, null)
        }
    }

    private var chromeImportFailed = false
    private var lastChromeSize = -1

    /** DRM fourcc -> VkFormat, for the formats WPE actually hands out. */
    private fun drmFourccToVk(fourcc: Int): Int = when (fourcc) {
        // 'AR24' / 'XR24': BGRA in Vulkan's component order.
        0x34325241, 0x34325258 -> VK_FORMAT_B8G8R8A8_UNORM
        // 'AB24' / 'XB24'.
        0x34324241, 0x34324258 -> VK_FORMAT_R8G8B8A8_UNORM
        else -> 0
    }

    // ---- The subsurfaces' swapchains ---------------------------------------

    /** A swapchain's colour space, and whether it needs 10 bits. */
    data class VideoFormat(val colorSpace: Int, val deep: Boolean)

    private val srgb8 = VideoFormat(KHRSurface.VK_COLOR_SPACE_SRGB_NONLINEAR_KHR, false)

    /**
     * Pass-through when the host describes the surface itself, sRGB otherwise.
     * Only the video's surface ever changes; the window stays sRGB.
     */
    @Volatile var videoFormat = srgb8

    /**
     * A swapchain on one of the window's subsurfaces, filled by a blit and
     * sized to what it shows. FIFO: only its own content paces it.
     */
    private inner class SurfaceChain(private val tag: String, wlDisplay: Long, wlSurface: Long, private val alpha: Int) {
        private var vkSurface = VK_NULL_HANDLE
        private var swapchain = VK_NULL_HANDLE
        private var images = LongArray(0)
        private var renderFinished = LongArray(0)
        private var imageAvailable = VK_NULL_HANDLE
        private var fence = VK_NULL_HANDLE
        private var cmd: VkCommandBuffer? = null
        private var submitted = false
        private var width = 0
        private var height = 0
        private var built: VideoFormat? = null
        val offeredColorSpaces: Set<Int>

        init {
            stackPush().use { s ->
                val ci = org.lwjgl.vulkan.VkWaylandSurfaceCreateInfoKHR.calloc(s)
                    .sType(org.lwjgl.vulkan.KHRWaylandSurface.VK_STRUCTURE_TYPE_WAYLAND_SURFACE_CREATE_INFO_KHR)
                    .display(wlDisplay)
                    .surface(wlSurface)
                val pl = s.mallocLong(1)
                check(
                    org.lwjgl.vulkan.KHRWaylandSurface.vkCreateWaylandSurfaceKHR(instance, ci, null, pl),
                    "vkCreateWaylandSurfaceKHR($tag)",
                )
                vkSurface = pl.get(0)
                val supported = s.mallocInt(1)
                KHRSurface.vkGetPhysicalDeviceSurfaceSupportKHR(physicalDevice, queueFamily, vkSurface, supported)
                check(supported.get(0) == VK_TRUE) { "queue family cannot present to the $tag surface" }

                val fc = s.mallocInt(1)
                KHRSurface.vkGetPhysicalDeviceSurfaceFormatsKHR(physicalDevice, vkSurface, fc, null)
                val formats = VkSurfaceFormatKHR.calloc(fc.get(0), s)
                KHRSurface.vkGetPhysicalDeviceSurfaceFormatsKHR(physicalDevice, vkSurface, fc, formats)
                offeredColorSpaces = (0 until fc.get(0)).map { formats.get(it).colorSpace() }.toSet()

                val cbi = VkCommandBufferAllocateInfo.calloc(s)
                    .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                    .commandPool(cmdPool)
                    .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                    .commandBufferCount(1)
                val pb = s.mallocPointer(1)
                check(vkAllocateCommandBuffers(device, cbi, pb), "vkAllocateCommandBuffers($tag)")
                cmd = VkCommandBuffer(pb.get(0), device)
                val sci = VkSemaphoreCreateInfo.calloc(s).sType(VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO)
                check(vkCreateSemaphore(device, sci, null, pl), "vkCreateSemaphore($tag acquire)")
                imageAvailable = pl.get(0)
                val fci = VkFenceCreateInfo.calloc(s).sType(VK_STRUCTURE_TYPE_FENCE_CREATE_INFO)
                check(vkCreateFence(device, fci, null, pl), "vkCreateFence($tag)")
                fence = pl.get(0)
                println("vk-$tag-surface: attached, offers ${offeredColorSpaces.sorted()}")
            }
        }

        private fun build(w0: Int, h0: Int, want: VideoFormat) {
            stackPush().use { s ->
                val fc = s.mallocInt(1)
                KHRSurface.vkGetPhysicalDeviceSurfaceFormatsKHR(physicalDevice, vkSurface, fc, null)
                val formats = VkSurfaceFormatKHR.calloc(fc.get(0), s)
                KHRSurface.vkGetPhysicalDeviceSurfaceFormatsKHR(physicalDevice, vkSurface, fc, formats)
                var chosen: VkSurfaceFormatKHR? = null
                for (i in 0 until fc.get(0)) {
                    val f = formats.get(i)
                    if (f.colorSpace() != want.colorSpace) continue
                    // UNORM, never _SRGB: the frame is already encoded, and an
                    // _SRGB format would encode it a second time in the blit.
                    val depth = formatDepth(f.format())
                    if (want.deep) {
                        if (depth != 10) continue
                    } else if (f.format() != VK_FORMAT_B8G8R8A8_UNORM && f.format() != VK_FORMAT_R8G8B8A8_UNORM) {
                        continue
                    }
                    chosen = f
                    break
                }
                val format = chosen ?: formats.get(0)

                val caps = VkSurfaceCapabilitiesKHR.calloc(s)
                check(
                    KHRSurface.vkGetPhysicalDeviceSurfaceCapabilitiesKHR(physicalDevice, vkSurface, caps),
                    "vkGetPhysicalDeviceSurfaceCapabilitiesKHR($tag)",
                )
                val w = if (caps.currentExtent().width() != -1) caps.currentExtent().width() else w0
                val h = if (caps.currentExtent().height() != -1) caps.currentExtent().height() else h0
                val count = maxOf(caps.minImageCount(), 3).let {
                    if (caps.maxImageCount() > 0) minOf(it, caps.maxImageCount()) else it
                }
                val compositeAlpha = if (caps.supportedCompositeAlpha() and alpha != 0) {
                    alpha
                } else {
                    System.err.println("vk-$tag-surface: composite alpha $alpha unsupported")
                    KHRSurface.VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR
                }
                val old = swapchain
                val ci = VkSwapchainCreateInfoKHR.calloc(s)
                    .sType(KHRSwapchain.VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR)
                    .surface(vkSurface)
                    .minImageCount(count)
                    .imageFormat(format.format())
                    .imageColorSpace(format.colorSpace())
                    .imageArrayLayers(1)
                    .imageUsage(VK_IMAGE_USAGE_TRANSFER_DST_BIT)
                    .imageSharingMode(VK_SHARING_MODE_EXCLUSIVE)
                    .preTransform(caps.currentTransform())
                    .compositeAlpha(compositeAlpha)
                    .presentMode(KHRSurface.VK_PRESENT_MODE_FIFO_KHR)
                    .clipped(true)
                    .oldSwapchain(old)
                ci.imageExtent().width(w).height(h)
                val pl = s.mallocLong(1)
                check(KHRSwapchain.vkCreateSwapchainKHR(device, ci, null, pl), "vkCreateSwapchainKHR($tag)")
                renderFinished.forEach { vkDestroySemaphore(device, it, null) }
                if (old != VK_NULL_HANDLE) KHRSwapchain.vkDestroySwapchainKHR(device, old, null)
                swapchain = pl.get(0)

                val ic = s.mallocInt(1)
                KHRSwapchain.vkGetSwapchainImagesKHR(device, swapchain, ic, null)
                val imgs = s.mallocLong(ic.get(0))
                KHRSwapchain.vkGetSwapchainImagesKHR(device, swapchain, ic, imgs)
                images = LongArray(ic.get(0)) { imgs.get(it) }
                val sci = VkSemaphoreCreateInfo.calloc(s).sType(VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO)
                renderFinished = LongArray(images.size) {
                    check(vkCreateSemaphore(device, sci, null, pl), "vkCreateSemaphore($tag done)")
                    pl.get(0)
                }
                width = w
                height = h
                built = want
                println(
                    "vk-$tag-surface: swapchain ${w}x$h format=${format.format()} " +
                        "colorSpace=${format.colorSpace()} images=${images.size}",
                )
            }
        }

        /**
         * Blit [image] (in [srcLayout]) onto the surface and present it, or
         * clear it to transparent when there is no image and [clear] is set.
         * With neither, only the semaphores are settled. [waitSemaphore] and
         * [signalSemaphore] are consumed whatever happens. [acquireSource]
         * marks an image another driver owns, borrowed for the blit only.
         */
        fun present(
            image: Long,
            srcW: Int,
            srcH: Int,
            want: VideoFormat,
            srcLayout: Int,
            acquireSource: Boolean = false,
            clear: Boolean = false,
            waitSemaphore: Long = VK_NULL_HANDLE,
            signalSemaphore: Long = VK_NULL_HANDLE,
        ) {
            val cb = cmd ?: return
            withQueue { stackPush().use { s ->
                if (submitted) vkWaitForFences(device, fence, true, Long.MAX_VALUE)
                val pi = s.mallocInt(1)
                val draws = image != VK_NULL_HANDLE && srcW > 0 && srcH > 0
                var haveImage = false
                if (draws || (clear && swapchain != VK_NULL_HANDLE)) {
                    if (draws && (swapchain == VK_NULL_HANDLE || srcW != width || srcH != height || want != built)) {
                        build(srcW, srcH, want)
                    }
                    var acquired = KHRSwapchain.vkAcquireNextImageKHR(
                        device, swapchain, Long.MAX_VALUE, imageAvailable, VK_NULL_HANDLE, pi,
                    )
                    if (acquired == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR) {
                        build(width, height, built ?: want)
                        acquired = KHRSwapchain.vkAcquireNextImageKHR(
                            device, swapchain, Long.MAX_VALUE, imageAvailable, VK_NULL_HANDLE, pi,
                        )
                    }
                    haveImage = acquired == VK_SUCCESS || acquired == KHRSwapchain.VK_SUBOPTIMAL_KHR
                }
                vkResetFences(device, fence)
                val idx = pi.get(0)

                vkResetCommandBuffer(cb, 0)
                val bi = VkCommandBufferBeginInfo.calloc(s)
                    .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)
                check(vkBeginCommandBuffer(cb, bi), "vkBeginCommandBuffer($tag)")
                if (haveImage) {
                    val target = images[idx]
                    barrier(cb, s, target, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                        VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0,
                        VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT)
                    if (draws) {
                        if (acquireSource) {
                            // Another driver wrote it: take it over from the
                            // foreign queue family, contents kept.
                            barrier(cb, s, image, VK_IMAGE_LAYOUT_GENERAL, srcLayout,
                                VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0,
                                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT,
                                EXTQueueFamilyForeign.VK_QUEUE_FAMILY_FOREIGN_EXT, queueFamily)
                        }
                        val blit = VkImageBlit.calloc(1, s)
                        blit.get(0).apply {
                            srcSubresource { it.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1) }
                            dstSubresource { it.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1) }
                            srcOffsets(0).set(0, 0, 0)
                            srcOffsets(1).set(srcW, srcH, 1)
                            dstOffsets(0).set(0, 0, 0)
                            dstOffsets(1).set(width, height, 1)
                        }
                        vkCmdBlitImage(
                            cb, image, srcLayout,
                            target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, blit, VK_FILTER_LINEAR,
                        )
                        if (acquireSource) {
                            barrier(cb, s, image, srcLayout, VK_IMAGE_LAYOUT_GENERAL,
                                VK_PIPELINE_STAGE_TRANSFER_BIT, 0,
                                VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0,
                                queueFamily, EXTQueueFamilyForeign.VK_QUEUE_FAMILY_FOREIGN_EXT)
                        }
                    } else {
                        val c = org.lwjgl.vulkan.VkClearColorValue.calloc(s)
                            .float32(0, 0f).float32(1, 0f).float32(2, 0f).float32(3, 0f)
                        vkCmdClearColorImage(cb, target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, c, colorRange(s))
                    }
                    barrier(cb, s, target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                        VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                        VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0)
                }
                check(vkEndCommandBuffer(cb), "vkEndCommandBuffer($tag)")

                val waits = listOfNotNull(
                    imageAvailable.takeIf { haveImage },
                    waitSemaphore.takeIf { it != VK_NULL_HANDLE },
                )
                val signals = listOfNotNull(
                    renderFinished.getOrNull(idx)?.takeIf { haveImage },
                    signalSemaphore.takeIf { it != VK_NULL_HANDLE },
                )
                val si = VkSubmitInfo.calloc(s)
                    .sType(VK_STRUCTURE_TYPE_SUBMIT_INFO)
                    .waitSemaphoreCount(waits.size)
                    .pWaitSemaphores(if (waits.isEmpty()) null else s.longs(*waits.toLongArray()))
                    .pWaitDstStageMask(
                        if (waits.isEmpty()) null else s.ints(*IntArray(waits.size) { VK_PIPELINE_STAGE_TRANSFER_BIT }),
                    )
                    .pCommandBuffers(s.pointers(cb))
                    .pSignalSemaphores(if (signals.isEmpty()) null else s.longs(*signals.toLongArray()))
                check(vkQueueSubmit(queue, si, fence), "vkQueueSubmit($tag)")
                submitted = true

                if (haveImage) {
                    val present = VkPresentInfoKHR.calloc(s)
                        .sType(KHRSwapchain.VK_STRUCTURE_TYPE_PRESENT_INFO_KHR)
                        .pWaitSemaphores(s.longs(renderFinished[idx]))
                        .swapchainCount(1)
                        .pSwapchains(s.longs(swapchain))
                        .pImageIndices(s.ints(idx))
                    val r = KHRSwapchain.vkQueuePresentKHR(queue, present)
                    if (r == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR) width = -1
                }
            } }
        }

        fun destroy() {
            if (submitted) vkWaitForFences(device, fence, true, Long.MAX_VALUE)
            renderFinished.forEach { vkDestroySemaphore(device, it, null) }
            renderFinished = LongArray(0)
            if (swapchain != VK_NULL_HANDLE) KHRSwapchain.vkDestroySwapchainKHR(device, swapchain, null)
            swapchain = VK_NULL_HANDLE
            if (imageAvailable != VK_NULL_HANDLE) vkDestroySemaphore(device, imageAvailable, null)
            if (fence != VK_NULL_HANDLE) vkDestroyFence(device, fence, null)
            if (vkSurface != VK_NULL_HANDLE) KHRSurface.vkDestroySurfaceKHR(instance, vkSurface, null)
            vkSurface = VK_NULL_HANDLE
        }
    }

    private fun colorRange(s: org.lwjgl.system.MemoryStack) =
        org.lwjgl.vulkan.VkImageSubresourceRange.calloc(s)
            .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1)

    private fun barrier(
        cb: VkCommandBuffer,
        s: org.lwjgl.system.MemoryStack,
        image: Long,
        oldLayout: Int,
        newLayout: Int,
        srcStage: Int,
        srcAccess: Int,
        dstStage: Int,
        dstAccess: Int,
        srcFamily: Int = VK_QUEUE_FAMILY_IGNORED,
        dstFamily: Int = VK_QUEUE_FAMILY_IGNORED,
    ) {
        val b = VkImageMemoryBarrier.calloc(1, s)
        b.get(0).sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
            .oldLayout(oldLayout)
            .newLayout(newLayout)
            .srcQueueFamilyIndex(srcFamily)
            .dstQueueFamilyIndex(dstFamily)
            .image(image).srcAccessMask(srcAccess).dstAccessMask(dstAccess)
            .subresourceRange(colorRange(s))
        vkCmdPipelineBarrier(cb, srcStage, dstStage, 0, null, null, b)
    }

    private var videoChain: SurfaceChain? = null
    private var chromeChain: SurfaceChain? = null

    /** Colour spaces the video surface can be presented in. */
    val videoOfferedColorSpaces: Set<Int> get() = videoChain?.offeredColorSpaces ?: emptySet()

    /** A Vulkan surface on the video's wl_surface, presented from [presentVideo]. */
    fun attachVideoSurface(wlDisplay: Long, wlSurface: Long) {
        videoChain = SurfaceChain("video", wlDisplay, wlSurface, KHRSurface.VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR)
    }

    /** A Vulkan surface on the chrome's wl_surface; WebKit's output is premultiplied. */
    fun attachChromeSurface(wlDisplay: Long, wlSurface: Long) {
        chromeChain = SurfaceChain("chrome", wlDisplay, wlSurface, KHRSurface.VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR)
    }

    /**
     * Copy mpv's frame onto the video surface and present it.
     *
     * [waitSemaphore] is mpv's render-done for a fresh frame and must be waited
     * exactly once, [signalSemaphore] releases the buffer it replaces back to
     * mpv. Both are consumed even when nothing can be presented, or mpv starves.
     */
    fun presentVideo(image: Long, width: Int, height: Int, waitSemaphore: Long, signalSemaphore: Long) {
        val chain = videoChain
        if (chain == null) {
            settleSemaphores(waitSemaphore, signalSemaphore)
            return
        }
        chain.present(
            image, width, height, videoFormat, VK_IMAGE_LAYOUT_GENERAL,
            waitSemaphore = waitSemaphore, signalSemaphore = signalSemaphore,
        )
    }

    /** Show [b] on the chrome's surface, or nothing when it is null. */
    fun presentChrome(b: ChromeBuffer?) {
        val chain = chromeChain ?: return
        if (b == null) {
            chain.present(VK_NULL_HANDLE, 0, 0, srgb8, VK_IMAGE_LAYOUT_UNDEFINED, clear = true)
        } else {
            chain.present(
                b.vkImage, b.width, b.height, srgb8, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, acquireSource = true,
            )
        }
    }

    /** Wait and signal mpv's semaphores with nothing to show. */
    private fun settleSemaphores(wait: Long, signal: Long) {
        if (wait == VK_NULL_HANDLE && signal == VK_NULL_HANDLE) return
        withQueue { stackPush().use { s ->
            val si = VkSubmitInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_SUBMIT_INFO)
                .waitSemaphoreCount(if (wait != VK_NULL_HANDLE) 1 else 0)
                .pWaitSemaphores(if (wait != VK_NULL_HANDLE) s.longs(wait) else null)
                .pWaitDstStageMask(if (wait != VK_NULL_HANDLE) s.ints(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT) else null)
                .pSignalSemaphores(if (signal != VK_NULL_HANDLE) s.longs(signal) else null)
            check(vkQueueSubmit(queue, si, VK_NULL_HANDLE), "vkQueueSubmit(settle)")
        } }
    }

    /**
     * Present the window: a copy of the newest scene buffer, or black before
     * there is one.
     *
     * The buffer is in COLOR_ATTACHMENT_OPTIMAL, where Skia leaves a render
     * target, and goes back there after the copy so Skia's own record of its
     * layout stays true. Its render was waited on before it was published, and
     * the trailing barrier orders the copy before the scene's next render into
     * it.
     */
    fun presentWindow(ui: UiBuffer?) {
        frameCounter++
        drainRetiredChrome()
        val (ww, wh) = windowSize()
        if (ww > 0 && wh > 0 && (ww != swapWidth || wh != swapHeight)) {
            rebuild()
            return
        }
        withQueue { stackPush().use { s ->
            if (everSubmitted) vkWaitForFences(device, submitFence, true, Long.MAX_VALUE)
            val pi = s.mallocInt(1)
            val acquired = KHRSwapchain.vkAcquireNextImageKHR(
                device, swapchain, Long.MAX_VALUE, imageAvailable, VK_NULL_HANDLE, pi,
            )
            if (acquired == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR ||
                acquired == KHRSwapchain.VK_SUBOPTIMAL_KHR
            ) {
                rebuild()
                return
            }
            check(acquired, "vkAcquireNextImageKHR")
            vkResetFences(device, submitFence)
            val idx = pi.get(0)
            val image = swapImages[idx]

            val cb = cmdBuf ?: return
            vkResetCommandBuffer(cb, 0)
            val bi = VkCommandBufferBeginInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)
            check(vkBeginCommandBuffer(cb, bi), "vkBeginCommandBuffer")
            barrier(cb, s, image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT)
            val usable = ui != null && ui.format == swapFormat
            if (!usable || ui.width != swapWidth || ui.height != swapHeight) {
                // Black before the first scene, and around a stale one while
                // the scene catches up with a resize.
                val c = org.lwjgl.vulkan.VkClearColorValue.calloc(s)
                    .float32(0, 0f).float32(1, 0f).float32(2, 0f).float32(3, 1f)
                vkCmdClearColorImage(cb, image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, c, colorRange(s))
                barrier(cb, s, image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT)
            }
            if (usable) {
                barrier(cb, s, ui.image, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT)
                val region = org.lwjgl.vulkan.VkImageCopy.calloc(1, s)
                region.get(0).srcSubresource()
                    .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1)
                region.get(0).dstSubresource()
                    .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1)
                region.get(0).extent().set(minOf(ui.width, swapWidth), minOf(ui.height, swapHeight), 1)
                vkCmdCopyImage(
                    cb, ui.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region,
                )
                barrier(cb, s, ui.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, 0,
                    VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                    VK_ACCESS_COLOR_ATTACHMENT_READ_BIT or VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT)
            }
            barrier(cb, s, image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0)
            check(vkEndCommandBuffer(cb), "vkEndCommandBuffer")

            val si = VkSubmitInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_SUBMIT_INFO)
                .waitSemaphoreCount(1)
                .pWaitSemaphores(s.longs(imageAvailable))
                .pWaitDstStageMask(s.ints(VK_PIPELINE_STAGE_TRANSFER_BIT))
                .pCommandBuffers(s.pointers(cb))
                .pSignalSemaphores(s.longs(renderFinished[idx]))
            check(vkQueueSubmit(queue, si, submitFence), "vkQueueSubmit")
            everSubmitted = true

            val present = VkPresentInfoKHR.calloc(s)
                .sType(KHRSwapchain.VK_STRUCTURE_TYPE_PRESENT_INFO_KHR)
                .pWaitSemaphores(s.longs(renderFinished[idx]))
                .swapchainCount(1)
                .pSwapchains(s.longs(swapchain))
                .pImageIndices(s.ints(idx))
            val r = KHRSwapchain.vkQueuePresentKHR(queue, present)
            if (r == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR || r == KHRSwapchain.VK_SUBOPTIMAL_KHR) {
                rebuild()
            } else {
                check(r, "vkQueuePresentKHR")
            }
        } }
    }

    /**
     * The surface's size. This is the only notice of a resize we get: with a
     * client-chosen extent (caps reports -1) the buffer we present *is* the
     * surface size, so the swapchain never goes out of date on its own -- going
     * fullscreen just stretched the old one across the screen.
     */
    private fun windowSize(): Pair<Int, Int> {
        val w = IntArray(1)
        val h = IntArray(1)
        // Framebuffer, not window: on a fractionally scaled output these differ
        // (1272x1380 against 1018x1104 at 1.25), and the buffer has to carry the
        // physical pixels or the compositor upscales a soft one. GLFW has already
        // set the viewport that maps it back to the logical size.
        org.lwjgl.glfw.GLFW.glfwGetFramebufferSize(window, w, h)
        return w[0] to h[0]
    }

    /**
     * Rebuild against the surface's current size. Called when the swapchain
     * reports itself out of date, which is the only reliable notice of a resize
     * here: the window has no framebuffer for GLFW to measure.
     */
    fun rebuild() {
        val (ww, wh) = windowSize()
        if (ww <= 0 || wh <= 0) return
        vkDeviceWaitIdle(device)
        for (sem in renderFinished) vkDestroySemaphore(device, sem, null)
        renderFinished = LongArray(0)
        // Hand the old one over rather than destroying it first: starting
        // presentation from nothing leaves a frame with no content, which the
        // compositor shows as a flash.
        val retiring = swapchain
        swapchain = VK_NULL_HANDLE
        createSwapchain(ww, wh, retiring)
        if (retiring != VK_NULL_HANDLE) {
            KHRSwapchain.vkDestroySwapchainKHR(device, retiring, null)
        }
        // The scene is laid out at the size actually being presented.
        targetWidth = swapWidth
        targetHeight = swapHeight
        everSubmitted = false
        generation++
    }

    fun destroy() {
        vkDeviceWaitIdle(device)
        runCatching { videoChain?.destroy() }
        runCatching { chromeChain?.destroy() }
        retiredChromeBuffers.clear()
        vkDeviceWaitIdle(device)
        if (swapchain != VK_NULL_HANDLE) KHRSwapchain.vkDestroySwapchainKHR(device, swapchain, null)
        if (submitFence != VK_NULL_HANDLE) vkDestroyFence(device, submitFence, null)
        if (uiFence != VK_NULL_HANDLE) vkDestroyFence(device, uiFence, null)
        if (imageAvailable != VK_NULL_HANDLE) vkDestroySemaphore(device, imageAvailable, null)
        for (sem in renderFinished) vkDestroySemaphore(device, sem, null)
        if (cmdPool != VK_NULL_HANDLE) vkDestroyCommandPool(device, cmdPool, null)
        vkDestroyDevice(device, null)
        if (surface != VK_NULL_HANDLE) KHRSurface.vkDestroySurfaceKHR(instance, surface, null)
        vkDestroyInstance(instance, null)
    }
}
