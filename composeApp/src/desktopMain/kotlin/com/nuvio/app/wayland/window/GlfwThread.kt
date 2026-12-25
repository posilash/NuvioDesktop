package com.nuvio.app.wayland.window

import org.lwjgl.glfw.GLFW.glfwPostEmptyEvent
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The thread GLFW was initialized on, which every GLFW call must come from.
 * Other threads hand it work here; it runs between event waits.
 */
internal object GlfwThread {
    private val tasks = ConcurrentLinkedQueue<Runnable>()
    @Volatile private var thread: Thread? = null

    fun bind() {
        thread = Thread.currentThread()
    }

    val isCurrent: Boolean get() = Thread.currentThread() === thread

    /** Runs [block] on the GLFW thread and waits for its result. */
    fun <T> call(block: () -> T): T {
        if (isCurrent) return block()
        val future = CompletableFuture<T>()
        tasks += Runnable { runCatching(block).fold(future::complete, future::completeExceptionally) }
        glfwPostEmptyEvent()
        return future.join()
    }

    /** Runs [block] on the GLFW thread without waiting. */
    fun post(block: () -> Unit) {
        tasks += Runnable(block)
        glfwPostEmptyEvent()
    }

    /** Called by the GLFW thread after each event wait. */
    fun drain() {
        while (true) tasks.poll()?.run() ?: return
    }
}
