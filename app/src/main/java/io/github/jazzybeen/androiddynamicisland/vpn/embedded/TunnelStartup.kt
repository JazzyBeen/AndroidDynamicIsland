package io.github.jazzybeen.androiddynamicisland.vpn.embedded

import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.UnknownHostException
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** One attempt owns the probes. Cancellation is sticky, even if a DNS lookup finishes late. */
internal class TunnelAttempt {
    @Volatile var cancelled = false
        private set
    @Volatile private var probesClosed = false
    private val connections = ConcurrentHashMap.newKeySet<HttpURLConnection>()

    fun cancel() { cancelled = true }
    fun ensureActive() { if (cancelled) throw CancellationException() }

    // On some devices Android publishes the VPN a few frames before it can bind sockets.
    // Only an immediate bind/DNS failure gets a second try on the same network and deadline.
    fun <T> probeWhenReady(probe: () -> T): T {
        ensureActive()
        val start = System.nanoTime()
        return try {
            probe()
        } catch (error: IOException) {
            if ((error !is SocketException && error !is UnknownHostException) ||
                System.nanoTime() - start > TimeUnit.MILLISECONDS.toNanos(350)) throw error
            ensureActive()
            Thread.sleep(160)
            ensureActive()
            probe()
        }
    }

    fun <T> useConnection(connection: HttpURLConnection, block: () -> T): T {
        connections.add(connection)
        return try {
            ensureActive()
            if (probesClosed || Thread.currentThread().isInterrupted) throw CancellationException()
            block()
        } finally {
            if (connections.remove(connection)) runCatching { connection.disconnect() }
        }
    }

    fun closeProbesAsync() {
        probesClosed = true
        if (connections.isEmpty()) return
        kotlin.concurrent.thread(name = "VPN probe cleanup", isDaemon = true) {
            for (connection in connections) {
                if (connections.remove(connection)) runCatching { connection.disconnect() }
            }
        }
    }
}

/** Parallel probes share one deadline. No retries of the native engine, profile reads or API calls. */
internal fun <T : Any> firstResultWithin(
    tasks: List<() -> T?>,
    timeoutMs: Long,
    stopping: () -> Boolean
): T? {
    if (stopping() || tasks.isEmpty() || timeoutMs <= 0) return null
    val executor = Executors.newFixedThreadPool(tasks.size)
    val results = ExecutorCompletionService<T?>(executor)
    val started = System.nanoTime()
    val budget = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    val pending = tasks.map { task -> results.submit(Callable { if (stopping()) null else task() }) }
    try {
        var remaining = pending.size
        while (remaining > 0 && !stopping()) {
            val timeLeft = budget - (System.nanoTime() - started)
            if (timeLeft <= 0) break
            val completed = results.poll(minOf(timeLeft, TimeUnit.MILLISECONDS.toNanos(25)), TimeUnit.NANOSECONDS)
                ?: continue
            remaining--
            val result = try { completed.get() } catch (_: ExecutionException) { null }
            if (result != null && !stopping()) return result
        }
        return null
    } finally {
        pending.forEach { it.cancel(true) }
        executor.shutdownNow()
    }
}
