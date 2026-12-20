package io.github.jazzybeen.androiddynamicisland.core

import io.github.jazzybeen.androiddynamicisland.vpn.embedded.TunnelAttempt
import io.github.jazzybeen.androiddynamicisland.vpn.embedded.firstResultWithin
import org.junit.Assert.*
import org.junit.Test
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors

class TunnelStartupTest {
    @Test fun immediateBindFailureRecoversWithoutRestartingTheTunnel() {
        var calls = 0
        val latency = TunnelAttempt().probeWhenReady {
            if (++calls == 1) throw SocketException("Network not ready")
            42
        }
        assertEquals(42, latency)
        assertEquals(2, calls)
    }

    @Test fun aTimeoutNeverRestartsTheProbe() {
        var calls = 0
        assertThrows(SocketTimeoutException::class.java) {
            TunnelAttempt().probeWhenReady { calls++; throw SocketTimeoutException() }
        }
        assertEquals(1, calls)
    }

    @Test fun noRetryAfterTheCross() {
        var calls = 0
        val attempt = TunnelAttempt()
        assertThrows(CancellationException::class.java) {
            attempt.probeWhenReady { calls++; attempt.cancel(); throw SocketException() }
        }
        assertEquals(1, calls)
    }

    @Test fun noProbeStartsAfterCancellation() {
        val attempt = TunnelAttempt()
        attempt.cancel()
        val result = firstResultWithin<Int>(listOf({ fail("Probe started"); 1 }), 500) { attempt.cancelled }
        assertNull(result)
    }

    @Test fun successRacingStopIsIgnored() {
        val attempt = TunnelAttempt()
        val result = firstResultWithin(listOf({ attempt.cancel(); 42 }), 500) { attempt.cancelled }
        assertNull(result)
    }

    @Test fun failureOfOneEndpointDoesNotMaskTheOther() {
        val value = firstResultWithin(listOf({ throw UnknownHostException() }, { 42 }), 1000) { false }
        assertEquals(42, value)
    }

    @Test(timeout = 3000) fun stopDuringProbeCancelsPendingWork() {
        val attempt = TunnelAttempt()
        val entered = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Int?> {
                firstResultWithin(listOf({
                    entered.countDown()
                    try { CountDownLatch(1).await() } finally { stopped.countDown() }
                    42
                }), 20_000) { attempt.cancelled }
            }
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            attempt.cancel()
            assertNull(result.get(500, TimeUnit.MILLISECONDS))
            assertTrue(stopped.await(1, TimeUnit.SECONDS))
        } finally { executor.shutdownNow() }
    }

    @Test fun lateConnectionIsClosedWithoutSending() {
        val attempt = TunnelAttempt()
        val connection = object : HttpURLConnection(URL("https://example.invalid")) {
            var closes = 0
            override fun disconnect() { closes++ }
            override fun usingProxy() = false
            override fun connect() { fail("Unexpected network access") }
        }
        attempt.cancel()
        assertThrows(CancellationException::class.java) {
            attempt.useConnection(connection) { connection.connect() }
        }
        attempt.closeProbesAsync()
        assertEquals(1, connection.closes)
    }

    @Test(timeout = 3000) fun closingProbesReleasesBlockedHttpRequestOnce() {
        val attempt = TunnelAttempt()
        val entered = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val connection = object : HttpURLConnection(URL("https://example.invalid")) {
            var closes = 0
            override fun disconnect() { closes++; disconnected.countDown() }
            override fun usingProxy() = false
            override fun connect() { entered.countDown(); disconnected.await() }
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val task = executor.submit { attempt.useConnection(connection) { connection.connect() } }
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            attempt.cancel()
            attempt.closeProbesAsync()
            task.get(1, TimeUnit.SECONDS)
            assertEquals(1, connection.closes)
        } finally { executor.shutdownNow() }
    }

    @Test(timeout = 5_000)
    fun aSlowEndpointDoesNotDelayASuccessfulOne() {
        val slowStarted = CountDownLatch(1)
        val slowInterrupted = CountDownLatch(1)
        val result = firstResultWithin(listOf(
            {
                slowStarted.countDown()
                try {
                    CountDownLatch(1).await()
                } catch (_: InterruptedException) {
                    slowInterrupted.countDown()
                }
                null
            },
            {
                check(slowStarted.await(2, TimeUnit.SECONDS))
                42
            }
        ), timeoutMs = 3_000) { false }

        assertEquals(42, result)
        assertTrue(slowInterrupted.await(1, TimeUnit.SECONDS))
    }

    @Test(timeout = 3_000)
    fun aStalledCheckIsBoundedByTheSharedDeadline() {
        val stall = CountDownLatch(1)
        val result = firstResultWithin(listOf(
            { null },
            {
                stall.await()
                42
            }
        ), timeoutMs = 150) { false }
        assertNull(result)
    }
}
