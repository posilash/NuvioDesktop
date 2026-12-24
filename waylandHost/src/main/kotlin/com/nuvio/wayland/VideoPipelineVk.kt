package com.nuvio.wayland

import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.ValueLayout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.locks.LockSupport
import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.VK
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkFenceCreateInfo
import org.lwjgl.vulkan.VkFormatProperties
import org.lwjgl.vulkan.VkImageCreateInfo
import org.lwjgl.vulkan.VkInstance
import org.lwjgl.vulkan.VkMemoryAllocateInfo
import org.lwjgl.vulkan.VkMemoryDedicatedAllocateInfo
import org.lwjgl.vulkan.VkMemoryRequirements
import org.lwjgl.vulkan.VkPhysicalDevice
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties
import org.lwjgl.vulkan.VkPhysicalDeviceProperties
import org.lwjgl.vulkan.VkQueue
import org.lwjgl.vulkan.VkSemaphoreCreateInfo
import org.lwjgl.vulkan.VkSubmitInfo

/**
 * mpv's video thread: an mpv "vulkan" render context on the presenter's own
 * VkDevice, rendering each frame into a VkImage the presenter then draws or
 * presents directly.
 *
 * mpv_render_context_render blocks until the frame's presentation time, so it
 * owns its thread. Decoded nvdec frames, these render targets and the
 * swapchain all live on one device, so nothing is exported or copied.
 *
 * Semaphore hygiene, because binary semaphores are unforgiving: mpv signals a
 * buffer's semaphore every render, and each signal must be matched by exactly
 * one wait. A consumer that takes a fresh frame owns that wait. A published
 * frame that gets *replaced* before any consumer took it still carries a
 * pending signal, so the render thread drains it with an empty queue
 * submission before reusing the buffer -- otherwise the second signal is a
 * validation error and, on some drivers, a hang.
 *
 * The protocol is two-directional. The render-done semaphore orders the
 * consumer's reads after mpv's writes; a second per-buffer semaphore ([Buffer
 * .glDoneSemaphore], "consumer done") orders mpv's *next* write after those
 * reads. Without it there is a write-after-read hazard on wrap-around: when a
 * buffer rotates back to the render thread, mpv's queue starts overwriting the
 * image while the consumer's earlier sampling may still be executing --
 * periodic corruption that shows as flicker. The consumer signals it on its
 * own submit when a fresh frame replaces the buffer it was displaying, then
 * calls [notifyGlDone]; the render thread submits an empty batch waiting that
 * semaphore before handing the image back to mpv. mpv_vulkan_fbo.wait_semaphore
 * is NOT used for this: the fork rewraps the VkImage every frame (buffers
 * alternate), and libplacebo's release-with-semaphore path early-returns on a
 * freshly wrapped ("unheld") image, silently dropping the wait.
 *
 * The handoff has a race the [retiring] slot closes: the instant
 * acquireDisplayFrame() switches [displayed], the old buffer would be free
 * for the render thread to pick -- but the consumer can only signal *after*
 * that call returns. So the replaced buffer parks in [retiring], excluded
 * from the rotation, until notifyGlDone() marks its signal pending.
 */
class VideoPipelineVk(private val mpv: Mpv, private val shared: SharedDevice) {

    /**
     * The presenter's device. It must already carry the feature chain and
     * extensions mpv needs, which is why the presenter creates it with them.
     */
    class SharedDevice(
        val instance: VkInstance,
        val physicalDevice: VkPhysicalDevice,
        val device: VkDevice,
        val queue: VkQueue,
        val queueFamily: Int,
        val featuresChain: Long,
        val extensions: List<String>,
        /**
         * Guards the queue. Once mpv, Skia and the presenter share one device
         * they share its queue, and vkQueueSubmit demands external
         * synchronisation -- render_vk.h says so outright: the queues "must not
         * be submitted to from another thread while mpv_render_context_render()
         * runs, unless lock_queue and unlock_queue are provided".
         */
        val queueLock: java.util.concurrent.locks.ReentrantLock?,
    )

    /**
     * The colour space this pipeline renders for, set from the source by the
     * host. Volatile because the video thread reads it while the host writes.
     */
    @Volatile
    var targetColorSpace: TargetColorSpace = TargetColorSpace.SDR
        set(value) {
            field = value
            // Buffers reallocate on the next acquire.
            val f = chooseRenderFormat(value)
            if (f != renderFormat) {
                println("vk-pipeline: render format $renderFormat -> $f for this target")
                renderFormat = f
            }
        }

    /** Runs [block] holding the shared queue lock, if there is one. */
    private inline fun <T> withQueue(block: () -> T): T {
        val l = shared.queueLock ?: return block()
        l.lock()
        try { return block() } finally { l.unlock() }
    }

    companion object {
        /** The SDR render format. */
        val FORMAT = VK_FORMAT_R8G8B8A8_UNORM

        /**
         * COLOR_ATTACHMENT is what mpv requires, STORAGE is what keeps it off
         * its slow fallback paths, SAMPLED is what the presenter draws from.
         * The same value is passed in every mpv_vulkan_fbo, which must state
         * the usage the image was *created* with.
         *
         * TRANSFER_DST is load-bearing for performance: whenever the target
         * aspect ratio differs from the video's, libplacebo has to clear the
         * letterbox bars, and without TRANSFER_DST it cannot use
         * vkCmdClearColorImage and falls into a fallback that costs ~20ms of
         * CPU-blocking time per frame *regardless of target size* (measured:
         * 1272x687 target for a 16:9 clip renders in ~21ms without the bit
         * and ~1ms with it; exact-16:9 targets never hit the path at all).
         * TRANSFER_SRC matches the fork's own test client and keeps
         * screenshot-style blits off slow paths too.
         */
        val USAGE = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT or
            VK_IMAGE_USAGE_STORAGE_BIT or
            VK_IMAGE_USAGE_SAMPLED_BIT or
            VK_IMAGE_USAGE_TRANSFER_SRC_BIT or
            VK_IMAGE_USAGE_TRANSFER_DST_BIT
    }

    class Buffer {
        var image = VK_NULL_HANDLE
        var memory = VK_NULL_HANDLE
        /** Render-done semaphore mpv signals; the consumer's submit waits it. */
        var semaphore = VK_NULL_HANDLE
        /** Consumer-done semaphore: the consumer signals it when it stops
         * displaying this buffer; the render thread waits it before mpv writes
         * into the image again. */
        var glDoneSemaphore = VK_NULL_HANDLE
        /** True between the consumer's signal (set on the consumer thread,
         * after its submit) and the render thread's matching wait.
         * A fresh buffer never sampled stays false and needs no wait. */
        @Volatile var glDoneOwed = false
        /** Layout mpv left the image in after the last render. */
        var outLayout = VK_IMAGE_LAYOUT_UNDEFINED
        var width = 0
        var height = 0
        /** The VkFormat it was created with; the target's depth can change it. */
        var format = 0
        /** Identity for consumer-side wrap caches; bumped on reallocation. */
        var generation = 0
        /** True while the buffer carries an unwaited semaphore signal. */
        internal var signalPending = false
    }

    // -- Vulkan state, created and destroyed on the video thread. ------------

    private lateinit var instance: VkInstance
    private lateinit var physicalDevice: VkPhysicalDevice
    private lateinit var device: VkDevice
    private lateinit var queue: VkQueue
    private var queueFamily = -1
    private var drainFence = VK_NULL_HANDLE

    @Volatile var deviceName: String = ""
        private set

    // -- Buffer handoff. -----------------------------------------------------

    private val lock = Object()
    // Diagnostic lever: -Dnuvio.wayland.vkBuffers=1 removes rotation (and
    // therefore every wrap-around hazard) to bisect corruption sources.
    //
    // Five, not three. The consumer holds two at all times -- one displayed,
    // one retiring until its glDone signal lands -- so three left exactly one
    // for rendering, and mpv does not deliver at a steady 24fps: it publishes
    // in bursts (measured: 25 back-to-back publishes per 5s). A burst of two
    // had nowhere to go, so mpv blocked ~117ms waiting for a buffer, fell
    // further behind, and burst harder to catch up. Frames it could not place
    // were dropped -- 71 of them in ten seconds of a 1080p stream. Headroom
    // absorbs the burst instead; at 2560x1440 each buffer is ~14MB.
    private val buffers = Array(
        System.getProperty("nuvio.wayland.vkBuffers")?.toIntOrNull()?.coerceIn(1, 8) ?: 5,
    ) { Buffer() }
    private var front: Buffer? = null      // latest published, not yet taken
    private var displayed: Buffer? = null  // held by the consumer
    private var rendering: Buffer? = null  // owned by the video thread
    // Replaced-as-displayed, awaiting the consumer's glDone signal; excluded
    // from the render rotation until notifyGlDone() flips glDoneOwed.
    private var retiring: Buffer? = null

    @Volatile private var targetWidth = 0
    @Volatile private var targetHeight = 0

    @Volatile private var running = true
    @Volatile private var updatePending = false
    private var thread: Thread? = null
    private val ready = CountDownLatch(1)
    @Volatile private var initError: Throwable? = null

    // Telemetry, read by report().
    @Volatile private var renders = 0L
    @Volatile private var renderNanos = 0L
    @Volatile private var renderFails = 0L
    /** glDone waits submitted; should track renders/s once playback is
     * steady, and reads 0 if the consumer ever stops signalling back --
     * i.e. it is the write-after-read protection's liveness check. */
    @Volatile private var glDoneWaits = 0L
    @Volatile private var lastGeneration = 0
    @Volatile var totalRenders = 0L
        private set

    /** Called (from the video thread) after each publish. */
    @Volatile var onFrame: (() -> Unit)? = null

    fun setTargetSize(width: Int, height: Int) {
        if (width == targetWidth && height == targetHeight) return
        targetWidth = width
        targetHeight = height
        updatePending = true
        thread?.let { LockSupport.unpark(it) }
    }

    fun start() {
        thread = Thread({ run() }, "nuvio-video-vk").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        thread?.let { LockSupport.unpark(it) }
        thread?.join(3000)
    }

    /** Blocks until the mpv render context exists; loadfile before it fails. */
    fun awaitReady() {
        ready.await()
        initError?.let { throw IllegalStateException("vulkan pipeline failed to start", it) }
    }

    /** Per-second telemetry line. */
    fun report(elapsedSeconds: Double): String {
        val r = renders; renders = 0
        val ns = renderNanos; renderNanos = 0
        val f = renderFails; renderFails = 0
        val gd = glDoneWaits; glDoneWaits = 0
        val avgMs = if (r > 0) ns / 1e6 / r else 0.0
        return "vk-pipeline: renders/s=%.0f renderAvg=%.1fms fails=%d glDone/s=%.0f target=%dx%d gen=%d"
            .format(r / elapsedSeconds, avgMs, f, gd / elapsedSeconds, targetWidth, targetHeight, lastGeneration)
    }

    // -- Video thread. -------------------------------------------------------

    private fun run() {
        try {
            initVulkan()
            // Created here so all mpv render calls -- and every queue
            // submission they imply -- stay on this thread.
            mpv.createRenderContextVulkan(
                instance = instance.address(),
                physDevice = physicalDevice.address(),
                device = device.address(),
                // From LWJGL's own loader (libvulkan.so.1): the loader that
                // created the instance, which is the one mpv must resolve
                // through.
                getInstanceProcAddr = VK.getFunctionProvider()
                    .getFunctionAddress("vkGetInstanceProcAddr"),
                features = shared.featuresChain,
                extensions = shared.extensions,
                queueFamily = queueFamily,
                queueLock = shared.queueLock,
            )
            val self = Thread.currentThread()
            mpv.setUpdateCallback {
                updatePending = true
                LockSupport.unpark(self)
            }
        } catch (t: Throwable) {
            initError = t
            running = false
            // If the render context was created before the failure (e.g. the
            // update-callback hookup threw), it must be freed before the
            // buffers it may still reference. No-op when it never came up.
            mpv.freeRenderContext()
            destroyVulkan()
            return
        } finally {
            ready.countDown()
        }

        try {
            loop()
        } finally {
            // Teardown order matters: mpv's context submits to the queue, so
            // it must be gone before the buffers it renders into.
            mpv.freeRenderContext()
            destroyVulkan()
        }
    }

    private fun loop() {
        while (running) {
            if (!updatePending) {
                LockSupport.parkNanos(250_000_000L)
                continue
            }
            updatePending = false

            val w = targetWidth
            val h = targetHeight
            if (w <= 0 || h <= 0) continue
            if (!mpv.hasNewFrame() && !needsRealloc(w, h)) continue

            // Starvation, measured: a render that cannot start because every
            // buffer is still with the consumer is the one thing that shows up
            // as a late frame with nothing slow anywhere.
            val buf = acquireBuffer(w, h)
            if (buf == null) {
                if (starvedSinceNs == 0L) starvedSinceNs = System.nanoTime()
                continue
            }
            if (starvedSinceNs != 0L) {
                waitedForBufferNs += System.nanoTime() - starvedSinceNs
                waitedForBufferCount++
                starvedSinceNs = 0L
            }

            // Known-noisy: the fork caches exactly one wrapped target
            // (libmpv_vk_pl.c p->target) and rewraps whenever the VkImage
            // changes, so alternating buffers logs libplacebo's "Attempting
            // to release an unheld image?" once per frame -- the release that
            // hands a *freshly wrapped* image over has no prior hold to pair
            // with. Harmless here: layout is UNDEFINED and nothing needs
            // preserving, so the unpaired release changes no behaviour.
            val target = targetColorSpace
            val t = System.nanoTime()
            val (ret, outLayout) = mpv.renderVulkan(
                Mpv.VulkanFrame(
                    image = buf.image,
                    format = renderFormat,
                    w = w,
                    h = h,
                    usage = USAGE,
                    // Contents never need preserving: mpv repaints the full
                    // target, and UNDEFINED lets the driver skip a transition.
                    layout = VK_IMAGE_LAYOUT_UNDEFINED,
                    outLayout = 0, // mpv picks and reports back
                    signalSemaphore = buf.semaphore,
                    // What this target is, so mpv renders for it instead of
                    // assuming sRGB and tone-mapping HDR away. Zero when the
                    // file is SDR or the surface cannot carry its colour space,
                    // which is exactly the old behaviour.
                    primaries = target.primaries,
                    transfer = target.transfer,
                    minLuma = target.minLuma,
                    maxLuma = target.maxLuma,
                ),
            )
            renders++
            totalRenders++
            renderNanos += System.nanoTime() - t
            // Whether mpv submitted the signal on failure is unspecified, so
            // the pending flag is set either way; the drain's bounded wait is
            // what makes the pessimistic assumption safe.
            buf.signalPending = true
            if (ret < 0) {
                renderFails++
                synchronized(lock) { rendering = null }
                continue
            }
            buf.outLayout = outLayout

            synchronized(lock) {
                // A replaced-but-never-taken front keeps its pending signal;
                // acquireBuffer() drains it before the buffer renders again.
                if (front != null) untakenFronts++
                front = buf
                rendering = null
            }
            lastGeneration = buf.generation
            notePublish(System.nanoTime())
            onFrame?.invoke()
        }
    }

    // Publish cadence, measured HERE rather than at the far end of the host
    // loop. The host's own histogram cannot tell "mpv handed us a frame late"
    // apart from "we were slow to present it", and those have opposite fixes.
    private val publishBuckets = IntArray(12)
    private var lastPublishNs = 0L
    private var publishReportNs = 0L
    private var waitedForBufferNs = 0L
    private var waitedForBufferCount = 0L
    private var starvedSinceNs = 0L
    // A drain is a CPU-blocking fence wait, and it happens when a published
    // frame was never taken. Counting it separates "the consumer is not
    // collecting" from every other reason a render could be late.
    private var drains = 0L
    private var drainNanos = 0L
    private var untakenFronts = 0L

    private val publishLog = System.getProperty("nuvio.wayland.videoLog")?.toBoolean() ?: false

    private fun notePublish(now: Long) {
        if (!publishLog) return
        if (lastPublishNs != 0L) {
            val ms = (now - lastPublishNs) / 1e6
            publishBuckets[(ms / 6.06).toInt().coerceIn(0, publishBuckets.size - 1)]++
        }
        lastPublishNs = now
        if (now - publishReportNs > 5_000_000_000L) {
            if (publishReportNs != 0L) {
                val body = publishBuckets.withIndex().filter { it.value > 0 }
                    .joinToString(" ") { "${it.index}v=${it.value}" }
                println(
                    "[wayland-video] publish(vsyncs): $body " +
                        "bufferWaits=$waitedForBufferCount " +
                        "drains=$drains drainMs=%.0f untaken=$untakenFronts ".format(
                            drainNanos / 1e6,
                        ) +
                        "avgWait=%.1fms".format(
                            if (waitedForBufferCount > 0) {
                                waitedForBufferNs / 1e6 / waitedForBufferCount
                            } else {
                                0.0
                            },
                        ),
                )
                publishBuckets.fill(0)
                waitedForBufferNs = 0
                waitedForBufferCount = 0
                drains = 0; drainNanos = 0; untakenFronts = 0
            }
            publishReportNs = now
        }
    }

    private fun needsRealloc(w: Int, h: Int): Boolean {
        // Size only -- format is handled in acquireBuffer. Testing it here
        // kept this true until every buffer cycled, rendering every pass.
        val f = synchronized(lock) { front ?: displayed }
        return f == null || f.width != w || f.height != h
    }

    /**
     * The format mpv renders into. 8-bit bands visibly under PQ, so an HDR
     * target gets 10-bit -- checked against the device, since STORAGE on a
     * packed 10-bit format is optional in Vulkan.
     */
    @Volatile
    var renderFormat = FORMAT
        private set

    private fun chooseRenderFormat(target: TargetColorSpace): Int {
        if (!target.isHdr) return FORMAT
        for (f in intArrayOf(VK_FORMAT_A2B10G10R10_UNORM_PACK32, VK_FORMAT_R16G16B16A16_SFLOAT)) {
            if (supportsRenderFormat(f)) return f
        }
        return FORMAT
    }

    private fun supportsRenderFormat(format: Int): Boolean {
        if (!::physicalDevice.isInitialized) return false
        stackPush().use { s ->
            val props = VkFormatProperties.calloc(s)
            vkGetPhysicalDeviceFormatProperties(physicalDevice, format, props)
            // TRANSFER_SRC/DST as format features are Vulkan 1.1.
            val need = VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT or
                VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT or
                VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT or
                VK11.VK_FORMAT_FEATURE_TRANSFER_SRC_BIT or
                VK11.VK_FORMAT_FEATURE_TRANSFER_DST_BIT
            return props.optimalTilingFeatures() and need == need
        }
    }

    /** Pick the buffer that is neither published nor being displayed. */
    private fun acquireBuffer(w: Int, h: Int): Buffer? {
        val buf = synchronized(lock) {
            buffers.firstOrNull {
                it !== front && it !== displayed &&
                    // A retiring buffer is untouchable until the consumer's
                    // glDone signal is in flight (see acquireDisplayFrame).
                    (it !== retiring || it.glDoneOwed)
            }?.also {
                if (it === retiring) retiring = null
                rendering = it
            }
        } ?: return null
        if (buf.signalPending) {
            // Dropped frame: its signal was never consumed. Unsignal on the
            // GPU before mpv signals again (and before any destroy).
            drainSemaphore(buf.semaphore)
            buf.signalPending = false
        }
        // Format belongs here as much as size: a buffer left at the old one
        // has mpv rendering into a format it was not told about.
        if (buf.image == VK_NULL_HANDLE || buf.width != w || buf.height != h ||
            buf.format != renderFormat
        ) {
            releaseBuffer(buf)
            allocateBuffer(buf, w, h)
        }
        if (buf.glDoneOwed) {
            // The consumer finished with this image and signaled glDone (its
            // flush happened before the flag was set, so the signal is on its
            // way to the GPU). Queue a wait so mpv's upcoming write is
            // ordered after the consumer's reads -- the WAR hazard fix.
            waitGlDone(buf.glDoneSemaphore)
            buf.glDoneOwed = false
            glDoneWaits++
        }
        return buf
    }

    class DisplayFrame(val buffer: Buffer, val fresh: Boolean, val retired: Buffer?)

    /**
     * Latest published frame, for the consumer.
     *
     * When [DisplayFrame.fresh] is true the consumer inherits the semaphore
     * wait: its submit must wait the buffer's semaphore before sampling -- the
     * pipeline stops tracking that signal the moment the frame is handed over.
     * A generation change means the image is new and must be rewrapped.
     *
     * When [DisplayFrame.retired] is non-null the consumer owes that buffer a
     * signal: its submit must signal the buffer's [Buffer.glDoneSemaphore],
     * and only then may it call [notifyGlDone]. Until
     * then the buffer sits in [retiring], excluded from the render rotation,
     * so mpv cannot overwrite it under the consumer's still-executing reads.
     */
    fun acquireDisplayFrame(): DisplayFrame? {
        var fresh = false
        var retired: Buffer? = null
        val buf = synchronized(lock) {
            val f = front
            if (f != null) {
                front = null
                val prev = displayed
                if (prev != null && prev !== f) {
                    retiring = prev
                    retired = prev
                }
                displayed = f
                f.signalPending = false // the consumer owns the wait now
                fresh = true
            }
            displayed
        } ?: return null
        return DisplayFrame(buf, fresh, retired)
    }

    /**
     * Consumer callback: the signal for [b] has been submitted. Only now may the render thread wait it -- enqueueing a GPU
     * wait for a signal that never reaches the queue would hang the device.
     * The unpark retries any render skipped while [b] was excluded.
     */
    fun notifyGlDone(b: Buffer) {
        b.glDoneOwed = true
        updatePending = true
        thread?.let { LockSupport.unpark(it) }
    }

    // -- Vulkan plumbing. ----------------------------------------------------

    private fun vkCheck(r: Int, what: String) {
        check(r == VK_SUCCESS) { "$what -> VkResult $r" }
    }

    private fun initVulkan() {
        instance = shared.instance
        physicalDevice = shared.physicalDevice
        device = shared.device
        queue = shared.queue
        queueFamily = shared.queueFamily
        stackPush().use { s ->
            val props = VkPhysicalDeviceProperties.calloc(s)
            vkGetPhysicalDeviceProperties(physicalDevice, props)
            deviceName = props.deviceNameString()
            val fci = VkFenceCreateInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_FENCE_CREATE_INFO)
            val pf = s.mallocLong(1)
            vkCheck(vkCreateFence(device, fci, null, pf), "vkCreateFence")
            drainFence = pf.get(0)
        }
        println("[wayland-video] vk: sharing the presenter's device ($deviceName)")
    }

    private fun findMemoryType(typeBits: Int, wanted: Int): Int {
        stackPush().use { s ->
            val mp = VkPhysicalDeviceMemoryProperties.calloc(s)
            vkGetPhysicalDeviceMemoryProperties(physicalDevice, mp)
            for (i in 0 until mp.memoryTypeCount()) {
                if (typeBits and (1 shl i) != 0 &&
                    mp.memoryTypes(i).propertyFlags() and wanted == wanted
                ) return i
            }
        }
        throw IllegalStateException("no suitable memory type (bits=$typeBits wanted=$wanted)")
    }

    private fun allocateBuffer(b: Buffer, w: Int, h: Int) {
        stackPush().use { s ->
            val ici = VkImageCreateInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                .imageType(VK_IMAGE_TYPE_2D)
                .format(renderFormat)
                .mipLevels(1)
                .arrayLayers(1)
                .samples(VK_SAMPLE_COUNT_1_BIT)
                .tiling(VK_IMAGE_TILING_OPTIMAL)
                .usage(USAGE)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
                .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
            ici.extent().width(w).height(h).depth(1)
            val pl = s.mallocLong(1)
            vkCheck(vkCreateImage(device, ici, null, pl), "vkCreateImage")
            b.image = pl.get(0)

            val mr = VkMemoryRequirements.calloc(s)
            vkGetImageMemoryRequirements(device, b.image, mr)
            val dedicated = VkMemoryDedicatedAllocateInfo.calloc(s)
                .sType(VK11.VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO)
                .image(b.image)
            val ai = VkMemoryAllocateInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                .pNext(dedicated.address())
                .allocationSize(mr.size())
                .memoryTypeIndex(findMemoryType(mr.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT))
            vkCheck(vkAllocateMemory(device, ai, null, pl), "vkAllocateMemory")
            b.memory = pl.get(0)
            vkCheck(vkBindImageMemory(device, b.image, b.memory, 0), "vkBindImageMemory")

            val sci = VkSemaphoreCreateInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO)
            vkCheck(vkCreateSemaphore(device, sci, null, pl), "vkCreateSemaphore")
            b.semaphore = pl.get(0)
            vkCheck(vkCreateSemaphore(device, sci, null, pl), "vkCreateSemaphore(glDone)")
            b.glDoneSemaphore = pl.get(0)

            b.width = w
            b.height = h
            b.format = renderFormat
            b.outLayout = VK_IMAGE_LAYOUT_UNDEFINED
            b.glDoneOwed = false
            b.generation = ++generationCounter
        }
    }

    private var generationCounter = 0

    private fun releaseBuffer(b: Buffer) {
        if (b.glDoneOwed) {
            // The consumer signaled but no render waited it yet. Drain:
            // unsignals the semaphore and proves the signal retired, so the
            // destroy below cannot yank the payload out from under it.
            //
            // Non-fatal, unlike the dropped-frame drain: this also runs on the
            // teardown path, where a signal that can never arrive must not
            // throw out of destroyVulkan; the vkDeviceWaitIdle/vkQueueWaitIdle
            // around this is what actually gates the destroys.
            try {
                drainSemaphore(b.glDoneSemaphore)
            } catch (t: Throwable) {
                println("[wayland-video] vk-pipeline: glDone drain failed: ${t.message}")
            }
            b.glDoneOwed = false
        }
        // The buffer's last render may still be executing on the GPU: when a
        // consumer took the frame it inherited the semaphore wait, so nothing
        // here proves mpv's submission targeting this image has retired.
        // Destroying a VkImage or freeing VkDeviceMemory under in-flight work
        // is undefined behaviour that surfaces later as driver-side memory
        // corruption (the hs_err SIGSEGVs in libnvidia-eglcore). mpv submits
        // on this same queue, so one idle-wait covers its renders too. Rare
        // path: reallocation (resize) and teardown only.
        if (b.image != VK_NULL_HANDLE || b.memory != VK_NULL_HANDLE) {
            vkQueueWaitIdle(queue)
        }
        if (b.semaphore != VK_NULL_HANDLE) {
            vkDestroySemaphore(device, b.semaphore, null); b.semaphore = VK_NULL_HANDLE
        }
        if (b.glDoneSemaphore != VK_NULL_HANDLE) {
            vkDestroySemaphore(device, b.glDoneSemaphore, null); b.glDoneSemaphore = VK_NULL_HANDLE
        }
        if (b.image != VK_NULL_HANDLE) {
            vkDestroyImage(device, b.image, null); b.image = VK_NULL_HANDLE
        }
        if (b.memory != VK_NULL_HANDLE) {
            vkFreeMemory(device, b.memory, null); b.memory = VK_NULL_HANDLE
        }
        b.width = 0
        b.height = 0
        b.signalPending = false
    }

    /**
     * Unsignal a binary semaphore whose frame was dropped: an empty submission
     * that waits on it, fenced so this thread knows when it retired. Runs on
     * the render thread, so it cannot race mpv's own submissions.
     */
    private fun drainSemaphore(sem: Long) {
        val t0 = System.nanoTime()
        drains++
        stackPush().use { s ->
            val si = VkSubmitInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_SUBMIT_INFO)
                .waitSemaphoreCount(1)
                .pWaitSemaphores(s.longs(sem))
                .pWaitDstStageMask(s.ints(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT))
            withQueue { vkCheck(vkQueueSubmit(queue, si, drainFence), "vkQueueSubmit(drain)") }
            // Bounded: if the signal never comes (a failed render that never
            // submitted), an infinite wait would wedge the whole pipeline.
            val r = vkWaitForFences(device, drainFence, true, 1_000_000_000L)
            check(r == VK_SUCCESS) { "semaphore drain did not retire (VkResult $r)" }
            vkResetFences(device, drainFence)
            drainNanos += System.nanoTime() - t0
        }
    }

    /**
     * Order mpv's next write into a buffer after the consumer's finished
     * reads: an empty submission that waits the buffer's consumer-done
     * semaphore.
     * No fence and no CPU wait -- a semaphore wait's second synchronization
     * scope covers everything later in submission order on this queue, and
     * mpv submits to this same queue (single-queue device, imported by the
     * render context), so every subsequent render is ordered after it.
     * Runs on the render thread, so it cannot race mpv's own submissions.
     */
    private fun waitGlDone(sem: Long) {
        stackPush().use { s ->
            val si = VkSubmitInfo.calloc(s)
                .sType(VK_STRUCTURE_TYPE_SUBMIT_INFO)
                .waitSemaphoreCount(1)
                .pWaitSemaphores(s.longs(sem))
                .pWaitDstStageMask(s.ints(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT))
            withQueue {
                vkCheck(vkQueueSubmit(queue, si, VK_NULL_HANDLE), "vkQueueSubmit(glDone wait)")
            }
        }
    }

    /** The buffers only: the device and instance are the presenter's. */
    private fun destroyVulkan() {
        if (::device.isInitialized) {
            vkDeviceWaitIdle(device)
            for (b in buffers) releaseBuffer(b)
            if (drainFence != VK_NULL_HANDLE) {
                vkDestroyFence(device, drainFence, null); drainFence = VK_NULL_HANDLE
            }
        }
    }

    /** libc, for ChromeLayer's dmabuf fds (only libc can close them) and _exit. */
    internal object Posix {
        private val closeHandle = Linker.nativeLinker().downcallHandle(
            Linker.nativeLinker().defaultLookup().find("close").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT),
        )

        fun close(fd: Int) {
            closeHandle.invokeExact(fd) as Int
        }

        private val exitHandle = Linker.nativeLinker().downcallHandle(
            Linker.nativeLinker().defaultLookup().find("_exit").orElseThrow(),
            FunctionDescriptor.ofVoid(ValueLayout.JAVA_INT),
        )

        /**
         * End the process now, without atexit handlers or static destructors.
         *
         * Runtime.halt() still goes through exit(), and the NVIDIA driver's own
         * cleanup runs there -- faulting inside libnvidia-eglcore once the
         * contexts it registered are gone, which is the crash dump on close.
         * Nothing of ours is left to run: the teardown has finished and mpv,
         * the only component with state worth flushing, stopped first.
         */
        fun exitNow(code: Int): Nothing {
            exitHandle.invokeExact(code)
            error("_exit returned")
        }
    }
}
