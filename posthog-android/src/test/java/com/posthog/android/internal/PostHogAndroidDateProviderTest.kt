package com.posthog.android.internal

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34]) // PostHogAndroidDateProvider requires API >= TIRAMISU.
internal class PostHogAndroidDateProviderTest {
    private class CountingClock(private val now: Long) : Clock() {
        val millisCalls = AtomicInteger(0)

        override fun millis(): Long {
            millisCalls.incrementAndGet()
            return now
        }

        override fun instant(): Instant = Instant.ofEpochMilli(now)

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this
    }

    @Test
    fun `main thread never samples the network clock and uses the sample once it lands`() {
        val clock = CountingClock(1_000_000L)
        var elapsed = 100L
        val pending = mutableListOf<Runnable>()
        val sut =
            PostHogAndroidDateProvider(
                networkClock = clock,
                elapsedRealtimeMs = { elapsed },
                refreshIntervalMs = 60_000L,
                isMainThread = { true },
                refreshExecutor = { pending.add(it) },
            )

        val beforeSample = sut.currentTimeMillis()
        sut.currentTimeMillis()

        assertEquals(0, clock.millisCalls.get())
        assertEquals(1, pending.size)
        assertTrue(abs(beforeSample - System.currentTimeMillis()) < 5_000L)

        pending.single().run()
        elapsed = 5_100L

        assertEquals(1_005_000L, sut.currentTimeMillis())
        assertEquals(1, clock.millisCalls.get())

        elapsed = 60_100L

        assertEquals(1_060_000L, sut.currentTimeMillis())
        assertEquals(2, pending.size)
        assertEquals(1, clock.millisCalls.get())
    }

    @Test
    fun `background thread samples the network clock while the first main thread sample is queued`() {
        val clock = CountingClock(1_000_000L)
        var mainThread = true
        val pending = mutableListOf<Runnable>()
        val sut =
            PostHogAndroidDateProvider(
                networkClock = clock,
                elapsedRealtimeMs = { 100L },
                isMainThread = { mainThread },
                refreshExecutor = { pending.add(it) },
            )

        sut.currentTimeMillis()
        mainThread = false

        assertEquals(1_000_000L, sut.currentTimeMillis())
        assertEquals(1, clock.millisCalls.get())
    }

    @Test
    fun `background caller taking a slow queued first sample returns post-sample time`() {
        var elapsed = 100L
        var mainThread = true
        val pending = mutableListOf<Runnable>()
        val clock =
            object : Clock() {
                override fun millis(): Long {
                    elapsed += 5_000L
                    return 1_000_000L + elapsed
                }

                override fun instant(): Instant = Instant.ofEpochMilli(millis())

                override fun getZone(): ZoneId = ZoneOffset.UTC

                override fun withZone(zone: ZoneId?): Clock = this
            }
        val sut =
            PostHogAndroidDateProvider(
                networkClock = clock,
                elapsedRealtimeMs = { elapsed },
                refreshIntervalMs = 60_000L,
                isMainThread = { mainThread },
                refreshExecutor = { pending.add(it) },
            )

        sut.currentTimeMillis()
        mainThread = false
        val now = sut.currentTimeMillis()

        // the sample advanced elapsed by 5s; the result reflects the moment it returned
        assertEquals(1_005_100L, now)
        assertEquals(1_000_000L + elapsed, now)
    }

    @Test
    fun `failing clock is throttled for background callers while the first main thread sample is queued`() {
        val clock = ThrowingClock()
        var mainThread = true
        val pending = mutableListOf<Runnable>()
        val sut =
            PostHogAndroidDateProvider(
                networkClock = clock,
                elapsedRealtimeMs = { 100L },
                isMainThread = { mainThread },
                refreshExecutor = { pending.add(it) },
            )

        sut.currentTimeMillis()
        mainThread = false
        repeat(50) { sut.currentTimeMillis() }
        pending.forEach { it.run() }

        assertEquals(1, clock.millisCalls.get())
    }

    @Test
    fun `queued main thread sample is skipped after a background caller takes it`() {
        val clock = CountingClock(1_000_000L)
        var mainThread = true
        val pending = mutableListOf<Runnable>()
        val sut =
            PostHogAndroidDateProvider(
                networkClock = clock,
                elapsedRealtimeMs = { 100L },
                isMainThread = { mainThread },
                refreshExecutor = { pending.add(it) },
            )

        sut.currentTimeMillis()
        mainThread = false
        assertEquals(1_000_000L, sut.currentTimeMillis())
        pending.forEach { it.run() }

        assertEquals(1, clock.millisCalls.get())
    }

    @Test
    fun `background callers refresh an existing anchor in the background`() {
        val clock = CountingClock(1_000_000L)
        var elapsed = 100L
        val pending = mutableListOf<Runnable>()
        val sut =
            PostHogAndroidDateProvider(
                networkClock = clock,
                elapsedRealtimeMs = { elapsed },
                isMainThread = { false },
                refreshExecutor = { pending.add(it) },
            )

        sut.currentTimeMillis()
        elapsed = 60_100L

        assertEquals(1_060_000L, sut.currentTimeMillis())
        assertEquals(1, clock.millisCalls.get())
        assertEquals(1, pending.size)
    }

    @Test
    fun `main thread sample runs on the network time thread by default`() {
        val sampled = CountDownLatch(1)
        var threadName: String? = null
        val clock =
            object : Clock() {
                override fun millis(): Long {
                    threadName = Thread.currentThread().name
                    sampled.countDown()
                    return 1_000_000L
                }

                override fun instant(): Instant = Instant.ofEpochMilli(millis())

                override fun getZone(): ZoneId = ZoneOffset.UTC

                override fun withZone(zone: ZoneId?): Clock = this
            }
        val sut = PostHogAndroidDateProvider(networkClock = clock, elapsedRealtimeMs = { 100L }, isMainThread = { true })

        sut.currentTimeMillis()

        assertTrue(sampled.await(5, TimeUnit.SECONDS))
        assertTrue(threadName!!.startsWith("PostHogNetworkTimeThread"))
    }

    @Test
    fun `adds seconds to the current date`() {
        val clock = CountingClock(1_000_000L)
        val sut = PostHogAndroidDateProvider(networkClock = clock, isMainThread = { false }, elapsedRealtimeMs = { 100L })

        assertEquals(1_005_000L, sut.addSecondsToCurrentDate(5).time)
    }

    @Test
    fun `adds seconds without overflowing integer milliseconds`() {
        val clock = CountingClock(1_000_000L)
        val sut = PostHogAndroidDateProvider(networkClock = clock, isMainThread = { false }, elapsedRealtimeMs = { 100L })

        assertEquals(1_000_000L + Int.MAX_VALUE * 1_000L, sut.addSecondsToCurrentDate(Int.MAX_VALUE).time)
    }

    @Test
    fun `does not query the network clock on every call`() {
        val clock = CountingClock(1_000_000L)
        val sut =
            PostHogAndroidDateProvider(
                networkClock = clock,
                isMainThread = { false },
                elapsedRealtimeMs = { 100L },
                refreshIntervalMs = 60_000L,
            )

        repeat(50) { sut.currentTimeMillis() }

        assertEquals(1, clock.millisCalls.get())
    }

    @Test
    fun `derives time from the elapsed delta between refreshes`() {
        val clock = CountingClock(1_000_000L)
        var elapsed = 100L
        val sut =
            PostHogAndroidDateProvider(
                networkClock = clock,
                isMainThread = { false },
                elapsedRealtimeMs = { elapsed },
                refreshIntervalMs = 60_000L,
            )

        assertEquals(1_000_000L, sut.currentTimeMillis())
        elapsed = 5_100L
        assertEquals(1_005_000L, sut.currentTimeMillis())
        assertEquals(1, clock.millisCalls.get())
    }

    private class ThrowingClock : Clock() {
        val millisCalls = AtomicInteger(0)

        override fun millis(): Long {
            millisCalls.incrementAndGet()
            throw java.time.DateTimeException("network time unavailable")
        }

        override fun instant(): Instant = throw java.time.DateTimeException("network time unavailable")

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this
    }

    @Test
    fun `does not retry the network clock on every call when sampling fails`() {
        val clock = ThrowingClock()
        val sut =
            PostHogAndroidDateProvider(
                networkClock = clock,
                isMainThread = { false },
                elapsedRealtimeMs = { 100L },
                refreshIntervalMs = 60_000L,
            )

        repeat(50) { sut.currentTimeMillis() }

        assertEquals(1, clock.millisCalls.get())
    }

    @Test
    fun `refreshes the anchor after the interval elapses`() {
        val clock = CountingClock(1_000_000L)
        var elapsed = 100L
        val sut =
            PostHogAndroidDateProvider(
                networkClock = clock,
                isMainThread = { false },
                elapsedRealtimeMs = { elapsed },
                refreshIntervalMs = 60_000L,
                refreshExecutor = { it.run() },
            )

        sut.currentTimeMillis()
        elapsed = 100L + 60_000L
        sut.currentTimeMillis()

        assertEquals(2, clock.millisCalls.get())
    }

    @Test
    fun `does not bake a slow sample's own latency into the anchor`() {
        var elapsed = 100L
        // network time is defined as base + elapsedRealtime; millis() blocks for 5s before returning
        val clock =
            object : Clock() {
                override fun millis(): Long {
                    elapsed += 5_000L
                    return 1_000_000L + elapsed
                }

                override fun instant(): Instant = Instant.ofEpochMilli(millis())

                override fun getZone(): ZoneId = ZoneOffset.UTC

                override fun withZone(zone: ZoneId?): Clock = this
            }
        val sut =
            PostHogAndroidDateProvider(
                networkClock = clock,
                isMainThread = { false },
                elapsedRealtimeMs = { elapsed },
                refreshIntervalMs = 60_000L,
            )

        sut.currentTimeMillis()
        elapsed += 1_000L

        assertEquals(1_000_000L + elapsed, sut.currentTimeMillis())
    }

    @Test
    fun `retries a failed network sample after the interval elapses`() {
        val clock = ThrowingClock()
        var elapsed = 100L
        val sut =
            PostHogAndroidDateProvider(
                networkClock = clock,
                isMainThread = { false },
                elapsedRealtimeMs = { elapsed },
                refreshIntervalMs = 60_000L,
            )

        sut.currentTimeMillis()
        elapsed += 60_000L
        sut.currentTimeMillis()

        assertEquals(2, clock.millisCalls.get())
    }

    private class SucceedOnceClock(private val now: Long) : Clock() {
        val millisCalls = AtomicInteger(0)

        override fun millis(): Long {
            if (millisCalls.incrementAndGet() > 1) {
                throw java.time.DateTimeException("network time unavailable")
            }
            return now
        }

        override fun instant(): Instant = Instant.ofEpochMilli(now)

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this
    }

    @Test
    fun `a failed refresh extends the existing anchor instead of falling back to system time`() {
        val clock = SucceedOnceClock(1_000_000L)
        var elapsed = 100L
        val sut =
            PostHogAndroidDateProvider(
                networkClock = clock,
                isMainThread = { false },
                elapsedRealtimeMs = { elapsed },
                refreshIntervalMs = 60_000L,
                refreshExecutor = { it.run() },
            )

        assertEquals(1_000_000L, sut.currentTimeMillis())
        elapsed += 65_000L

        assertEquals(1_065_000L, sut.currentTimeMillis())
        assertEquals(2, clock.millisCalls.get())
    }
}
