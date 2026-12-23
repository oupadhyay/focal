package app.focal.engine.webview

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper

/**
 * Default poster for `<video>` elements without a `poster` attribute, plus a guard for a WebView
 * deadlock.
 *
 * WebView asks the app for this image and sends the PNG through a pipe. The code that reads the pipe
 * and the code that writes it both run on WebView's one shared worker pool. If a page has more such
 * videos than the pool has threads, every thread waits for data and none is left to write it. After
 * that no page in the app can load until the process restarts. [provide] therefore starts a short
 * check that interrupts readers which are still waiting, so the queued writers can run. An
 * interrupted reader only costs one (invisible) poster.
 *
 * The image is transparent because WebView's own default is a large gray play icon that covers the
 * video. It is 300 x 150 because the poster sets the layout size of a video that has none, and
 * 300 x 150 is the size a video without a poster gets.
 */
object DefaultVideoPoster {
    private val poster: Bitmap by lazy(LazyThreadSafetyMode.PUBLICATION) {
        Bitmap.createBitmap(WIDTH_PX, HEIGHT_PX, Bitmap.Config.ARGB_8888)
    }

    private val stallGuard by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val handler = Handler(Looper.getMainLooper())
        PosterStallGuard(
            schedule = { delayMs, action -> handler.postDelayed(action, delayMs) },
            findStalledReaders = ::findStalledPosterReaders,
        )
    }

    /** Return this from `WebChromeClient.getDefaultVideoPoster`. WebView calls it on the main thread. */
    fun provide(): Bitmap {
        stallGuard.onPosterRequested()
        return poster
    }

    private const val WIDTH_PX = 300
    private const val HEIGHT_PX = 150
}

/** Runs one check at a time while posters are requested. All calls must be on one thread. */
internal class PosterStallGuard(
    private val schedule: (delayMs: Long, action: () -> Unit) -> Unit,
    private val findStalledReaders: () -> List<Thread>,
) {
    private var isCheckScheduled = false
    private var hasNewRequests = false

    fun onPosterRequested() {
        hasNewRequests = true
        scheduleCheck(FIRST_CHECK_MS)
    }

    private fun scheduleCheck(delayMs: Long) {
        if (isCheckScheduled) return
        isCheckScheduled = true
        schedule(delayMs, ::check)
    }

    private fun check() {
        isCheckScheduled = false
        val stalled = findStalledReaders()
        stalled.forEach(Thread::interrupt)
        val hadNewRequests = hasNewRequests
        hasNewRequests = false
        when {
            // More readers can be queued ahead of the writers, so look again soon
            stalled.isNotEmpty() -> scheduleCheck(NEXT_CHECK_MS)
            // Requests that arrived just before this check may not have reached the pool yet
            hadNewRequests -> scheduleCheck(FIRST_CHECK_MS)
        }
    }

    internal companion object {
        const val FIRST_CHECK_MS = 300L
        const val NEXT_CHECK_MS = 60L
    }
}

/** WebView worker threads that wait for data from the default poster pipe. */
internal fun findStalledPosterReaders(): List<Thread> {
    var root = Thread.currentThread().threadGroup ?: return emptyList()
    while (true) root = root.parent ?: break
    val threads = arrayOfNulls<Thread>(root.activeCount() + THREAD_COUNT_MARGIN)
    val count = root.enumerate(threads, true)
    return threads.take(count).filterNotNull().filter { thread ->
        WEBVIEW_WORKER_NAME_PREFIXES.any(thread.name::startsWith) && isWaitingInPosterPipe(thread.stackTrace)
    }
}

internal fun isWaitingInPosterPipe(stack: Array<StackTraceElement>): Boolean =
    stack.any { it.className == "java.io.PipedInputStream" && it.methodName == "read" } &&
        stack.any { it.className.startsWith("org.chromium.") } &&
        stack.none { it.className.startsWith("app.focal.") }

// Linux keeps 15 characters of "ThreadPoolForegroundWorker", or "TaskSchedulerForegroundWorker" in
// WebView 74, which comes with Android 10
private val WEBVIEW_WORKER_NAME_PREFIXES = listOf("ThreadPoolForeg", "TaskSchedulerFo")
private const val THREAD_COUNT_MARGIN = 16
