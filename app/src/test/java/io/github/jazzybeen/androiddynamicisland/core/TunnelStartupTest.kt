package io.github.jazzybeen.androiddynamicisland.core

import io.github.jazzybeen.androiddynamicisland.vpn.embedded.connectSavedProfile
import io.github.jazzybeen.androiddynamicisland.vpn.embedded.firstSuccessfulProbe
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TunnelStartupTest {
    @Test
    fun yesterdayProfileConnectsWithTheProviderUnavailable() {
        val cached = JSONObject().put("fetchedAt", System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))
        val (latency, replacement) = connectSavedProfile(cached, connect = { profile ->
            assertSame(cached, profile)
            42
        }, recover = { throw SocketTimeoutException("Provider unavailable") })

        assertEquals(42, latency)
        assertNull(replacement)
    }

    @Test
    fun refreshesAndRetriesOnlyAfterTheSavedProfileFails() {
        val cached = JSONObject()
        val fresh = JSONObject()
        val events = mutableListOf<String>()
        val (latency, replacement) = connectSavedProfile(cached, connect = { profile ->
            if (profile === cached) {
                events.add("cached")
                error("Cached tunnel failed validation")
            }
            assertSame(fresh, profile)
            events.add("fresh")
            42
        }, recover = {
            events.add("refresh")
            fresh
        })

        assertEquals(listOf("cached", "refresh", "fresh"), events)
        assertEquals(42, latency)
        assertSame(fresh, replacement)
    }

    @Test(timeout = 5_000)
    fun aSlowEndpointDoesNotDelayASuccessfulOne() {
        val slowStarted = CountDownLatch(1)
        val slowInterrupted = CountDownLatch(1)
        val result = firstSuccessfulProbe(listOf(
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
        val result = firstSuccessfulProbe(listOf(
            { null },
            {
                stall.await()
                42
            }
        ), timeoutMs = 150) { false }
        assertNull(result)
    }
}
