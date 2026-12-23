package app.focal.engine.webview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InterruptedIOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DefaultVideoPosterTest {
    private val pipeRead = StackTraceElement("java.io.PipedInputStream", "read", null, 331)
    private val webViewRead =
        StackTraceElement("org.chromium.components.embedder_support.util.InputStreamUtil", "read", null, 1)

    @Test
    fun onlyWebViewReadersOfAPipeCountAsStalled() {
        assertTrue(isWaitingInPosterPipe(arrayOf(pipeRead, webViewRead)))
        assertFalse("a pipe that WebView does not read", isWaitingInPosterPipe(arrayOf(pipeRead)))
        assertFalse("WebView reads some other stream", isWaitingInPosterPipe(arrayOf(webViewRead)))
        assertFalse(isWaitingInPosterPipe(emptyArray()))
    }

    /** Same shape as the WebView deadlock: readers fill the pool while the writers wait behind them. */
    @Test
    fun guardFreesAWorkerPoolThatIsFullOfPosterReaders() {
        val poolSize = 3
        val videos = 10
        val workers = mutableListOf<Thread>()
        val pool = Executors.newFixedThreadPool(poolSize) { task ->
            Thread(task).also { synchronized(workers) { workers += it } }
        }
        val main = Executors.newSingleThreadScheduledExecutor()
        val finishedReaders = AtomicInteger()
        val interruptedReaders = AtomicInteger()
        val laterPageLoaded = CountDownLatch(1)
        try {
            val pipes = List(videos) { PipedInputStream().let { it to PipedOutputStream(it) } }
            pipes.forEach { (input, _) ->
                pool.execute {
                    try {
                        input.read()
                    } catch (_: InterruptedIOException) {
                        interruptedReaders.incrementAndGet()
                    }
                    finishedReaders.incrementAndGet()
                }
            }
            pipes.forEach { (_, output) -> pool.execute { runCatching { output.use { it.write(1) } } } }
            pool.execute(laterPageLoaded::countDown)

            assertFalse("the pool must be stuck first", laterPageLoaded.await(400, TimeUnit.MILLISECONDS))

            val guard = PosterStallGuard(
                schedule = { delayMs, action -> main.schedule(action, delayMs, TimeUnit.MILLISECONDS) },
                findStalledReaders = {
                    synchronized(workers) { workers.toList() }.filter { worker ->
                        worker.stackTrace.any { it.className == "java.io.PipedInputStream" && it.methodName == "read" }
                    }
                },
            )
            main.execute(guard::onPosterRequested)

            assertTrue("the pool must run again", laterPageLoaded.await(10, TimeUnit.SECONDS))
            // The last reader can still be waking up while another thread runs the later page
            pool.shutdown()
            assertTrue("every reader must finish", pool.awaitTermination(10, TimeUnit.SECONDS))
            assertEquals(videos, finishedReaders.get())
            assertTrue(interruptedReaders.get() >= poolSize)
        } finally {
            pool.shutdownNow()
            main.shutdownNow()
        }
    }

    @Test
    fun guardStopsCheckingWhenNothingIsStalled() {
        val scheduled = ArrayDeque<Pair<Long, () -> Unit>>()
        var checks = 0
        val guard = PosterStallGuard(
            schedule = { delayMs, action -> scheduled += delayMs to action },
            findStalledReaders = { checks += 1; emptyList() },
        )

        repeat(20) { guard.onPosterRequested() }
        assertEquals("a burst shares one check", 1, scheduled.size)

        while (scheduled.isNotEmpty()) scheduled.removeFirst().second()
        assertEquals("one check, and one more for late arrivals", 2, checks)
    }
}
