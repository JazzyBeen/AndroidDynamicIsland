package io.github.jazzybeen.androiddynamicisland.vpn.embedded

import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Tries the cached connection before any provider I/O and returns a replacement only after it works. */
internal fun connectSavedProfile(
    saved: JSONObject,
    connect: (JSONObject) -> Int,
    recover: (Exception) -> JSONObject?
): Pair<Int, JSONObject?> {
    val replacement = try {
        return connect(saved) to null
    } catch (failure: Exception) {
        recover(failure) ?: throw failure
    }
    return connect(replacement) to replacement
}

/** Returns the first successful probe within a shared time budget. */
internal fun firstSuccessfulProbe(
    probes: List<() -> Int?>,
    timeoutMs: Long,
    stopping: () -> Boolean
): Int? {
    val executor = Executors.newFixedThreadPool(probes.size)
    val results = ExecutorCompletionService<Int?>(executor)
    val started = System.nanoTime()
    val budget = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    val pending = probes.map { probe -> results.submit(Callable { probe() }) }
    try {
        var remaining = pending.size
        while (remaining > 0 && !stopping()) {
            val timeLeft = budget - (System.nanoTime() - started)
            if (timeLeft <= 0) break
            val completed = results.poll(minOf(timeLeft, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS)
                ?: continue
            remaining--
            completed.get()?.let { return it }
        }
        return null
    } finally {
        pending.forEach { it.cancel(true) }
        executor.shutdownNow()
    }
}
