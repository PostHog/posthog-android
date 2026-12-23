package com.posthog.android.errortracking

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import android.os.Process
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.posthog.PostHogInterface
import com.posthog.android.PROJECT_TOKEN
import com.posthog.android.PostHogAndroidConfig
import com.posthog.android.internal.errortracking.NativeCrashClockOffsetStore
import com.posthog.android.internal.errortracking.NativeCrashOptOutIntervalStore
import com.posthog.android.internal.errortracking.NativeCrashWatermarkStore
import com.posthog.android.internal.errortracking.TestProtoWriter
import com.posthog.internal.PostHogDateProvider
import com.posthog.internal.PostHogRemoteConfig
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doNothing
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager
import org.robolectric.shadows.ShadowApplication
import java.io.ByteArrayInputStream
import java.util.Date
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
internal class PostHogNativeCrashIntegrationTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val postHog = mock<PostHogInterface>()
    private lateinit var config: PostHogAndroidConfig
    private val installed = mutableListOf<PostHogNativeCrashIntegration>()

    // Counts submissions without running them, to observe scanner scheduling
    private class RecordingExecutorService : DirectExecutorService() {
        var submitted = 0

        override fun execute(command: Runnable) {
            submitted++
        }
    }

    // Holds submitted work until the test runs it; shutdownNow drops it like a real executor
    private class HeldExecutorService : DirectExecutorService() {
        val held = mutableListOf<Runnable>()

        override fun execute(command: Runnable) {
            held.add(command)
        }

        override fun shutdownNow(): MutableList<Runnable> {
            held.clear()
            return super.shutdownNow()
        }

        fun runHeld() {
            val pending = held.toList()
            held.clear()
            pending.forEach { it.run() }
        }
    }

    private class FixedDateProvider(var nowMs: Long) : PostHogDateProvider {
        override fun currentDate(): Date = Date(nowMs)

        override fun addSecondsToCurrentDate(seconds: Int): Date = Date(nowMs + seconds * 1000L)

        override fun currentTimeMillis(): Long = nowMs

        override fun nanoTime(): Long = System.nanoTime()
    }

    private var wallClockMs = 1_000_000L
    private val dateProvider = FixedDateProvider(wallClockMs)

    @Before
    fun setUp() {
        config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                dateProvider = this@PostHogNativeCrashIntegrationTest.dateProvider
                errorTrackingConfig.captureNativeCrashes = true
                remoteConfigHolder =
                    mock<PostHogRemoteConfig> {
                        on { isNativeCrashCaptureEnabled() } doReturn true
                    }
            }
    }

    @After
    fun tearDown() {
        // release the process-wide scanner guard between tests
        installed.forEach { it.uninstall() }
        installed.clear()
        // static process name survives across tests
        ShadowApplication.setProcessName(context.packageName)
    }

    private fun install(
        executor: DirectExecutorService = DirectExecutorService(),
        consentExecutor: DirectExecutorService = DirectExecutorService(),
        wallClock: () -> Long = { wallClockMs },
    ): PostHogNativeCrashIntegration {
        val integration = PostHogNativeCrashIntegration(context, config, { executor }, wallClock, { consentExecutor })
        installed.add(integration)
        integration.install(postHog)
        return integration
    }

    private fun addExitRecord(
        reason: Int,
        timestamp: Long,
        pid: Int = 1,
        trace: ByteArray? = null,
    ) {
        val exitInfo =
            ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                .setReason(reason)
                .setTimestamp(timestamp)
                .setPid(pid)
                .apply { trace?.let { setTraceInputStream(ByteArrayInputStream(it)) } }
                .build()
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(activityManager).addApplicationExitInfo(exitInfo)
    }

    private fun tombstoneBytes(): ByteArray =
        TestProtoWriter()
            .varint(6, 1) // tid
            .message(16) {
                varint(1, 1)
                message(2) {
                    varint(1, 1)
                    message(4) {
                        varint(1, 0x10) // rel_pc
                        varint(2, 0x2010) // pc
                        string(4, "crash_here")
                        string(6, "/data/app/libengine.so")
                    }
                }
            }
            .toByteArray()

    private fun watermark(): Long = NativeCrashWatermarkStore(context).get()

    @Test
    fun `captures native crashes and ignores other exit reasons`() {
        addExitRecord(ApplicationExitInfo.REASON_ANR, timestamp = 100, trace = tombstoneBytes())
        addExitRecord(ApplicationExitInfo.REASON_CRASH_NATIVE, timestamp = 200, trace = tombstoneBytes())

        install()

        verify(postHog, times(1)).capture(
            eq("\$exception"),
            anyOrNull(),
            any(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            eq(Date(200)),
            anyOrNull(),
        )
        assertEquals(200, watermark())
    }

    @Test
    fun `native crash events do not carry the current run's exception steps`() {
        addExitRecord(ApplicationExitInfo.REASON_CRASH_NATIVE, timestamp = 200, trace = tombstoneBytes())

        install()

        val properties = org.mockito.kotlin.argumentCaptor<Map<String, Any>>()
        verify(
            postHog,
        ).capture(eq("\$exception"), anyOrNull(), properties.capture(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertEquals(emptyList<Any>(), properties.firstValue["\$exception_steps"])
    }

    @Test
    fun `a native crash without a saved identity is still sent`() {
        addExitRecord(ApplicationExitInfo.REASON_CRASH_NATIVE, timestamp = 200, trace = tombstoneBytes())

        install()

        verify(postHog).capture(eq("\$exception"), eq(null), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `stamps crashes on the date provider clock and acknowledges the raw exit timestamp`() {
        dateProvider.nowMs = wallClockMs - 200_000
        addExitRecord(ApplicationExitInfo.REASON_CRASH_NATIVE, timestamp = 900_000, trace = tombstoneBytes())

        install()

        verify(postHog).capture(
            eq("\$exception"),
            anyOrNull(),
            any(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            eq(Date(700_000)),
            anyOrNull(),
        )
        assertEquals(900_000, watermark())
    }

    @Test
    fun `stamps crashes with the offset recorded by the run they crashed in`() {
        NativeCrashClockOffsetStore(context).record(pid = 7, offsetMs = -50_000)
        dateProvider.nowMs = wallClockMs - 200_000
        addExitRecord(ApplicationExitInfo.REASON_CRASH_NATIVE, timestamp = 900_000, pid = 7, trace = tombstoneBytes())

        install()

        verify(postHog).capture(
            eq("\$exception"),
            anyOrNull(),
            any(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            eq(Date(850_000)),
            anyOrNull(),
        )
    }

    @Test
    fun `picks the crashed run by pid even after the wall clock moved back`() {
        // run 7 started with a fast wall clock at 800_000; run 8 started after
        // the clock was corrected back to 400_000, then crashed at 900_000
        NativeCrashClockOffsetStore(context).record(pid = 7, offsetMs = -500_000)
        NativeCrashClockOffsetStore(context).record(pid = 8, offsetMs = 0)
        addExitRecord(ApplicationExitInfo.REASON_CRASH_NATIVE, timestamp = 900_000, pid = 8, trace = tombstoneBytes())

        install()

        verify(postHog).capture(
            eq("\$exception"),
            anyOrNull(),
            any(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            eq(Date(900_000)),
            anyOrNull(),
        )
    }

    @Test
    fun `records the current run's clock offset`() {
        dateProvider.nowMs = wallClockMs - 200_000

        install()

        assertEquals(-200_000, NativeCrashClockOffsetStore(context).offsetFor(Process.myPid()))
    }

    @Test
    fun `re-records the current run's clock offset when the wall clock changes`() {
        dateProvider.nowMs = wallClockMs - 200_000
        install()

        // the wall clock is corrected to match the provider while the app runs
        wallClockMs = dateProvider.nowMs
        context.sendBroadcast(Intent(Intent.ACTION_TIME_CHANGED))
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(0, NativeCrashClockOffsetStore(context).offsetFor(Process.myPid()))
    }

    @Test
    fun `stops re-recording the clock offset after uninstall`() {
        dateProvider.nowMs = wallClockMs - 200_000
        install().uninstall()

        wallClockMs = dateProvider.nowMs
        context.sendBroadcast(Intent(Intent.ACTION_TIME_CHANGED))
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(-200_000, NativeCrashClockOffsetStore(context).offsetFor(Process.myPid()))
    }

    @Test
    fun `already acknowledged records are not reprocessed`() {
        NativeCrashWatermarkStore(context).advance(200)
        addExitRecord(ApplicationExitInfo.REASON_CRASH_NATIVE, timestamp = 200, trace = tombstoneBytes())

        install()

        verify(postHog, never()).capture(
            any(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
        )
        assertEquals(200, watermark())
    }

    @Test
    fun `records without a tombstone advance the watermark without capturing`() {
        addExitRecord(ApplicationExitInfo.REASON_CRASH_NATIVE, timestamp = 300)

        install()

        verify(postHog, never()).capture(
            any(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
        )
        assertEquals(300, watermark())
    }

    @Test
    fun `a failed capture keeps tied records unacknowledged for the next scan`() {
        addExitRecord(ApplicationExitInfo.REASON_CRASH_NATIVE, timestamp = 400, pid = 1, trace = tombstoneBytes())
        addExitRecord(ApplicationExitInfo.REASON_CRASH_NATIVE, timestamp = 400, pid = 2, trace = tombstoneBytes())
        doNothing()
            .doThrow(RuntimeException("queue rejected"))
            .whenever(postHog)
            .capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())

        install()

        // both records were attempted, and since the second capture of the
        // tied group failed, the group stays unacknowledged so the next scan
        // retries it instead of losing the failed record forever
        verify(postHog, times(2)).capture(
            any(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
        )
        assertEquals(0, watermark())
    }

    @Test
    fun `only one scanner owns the process-wide guard`() {
        val owner = RecordingExecutorService()
        val second = RecordingExecutorService()
        val third = RecordingExecutorService()
        val fourth = RecordingExecutorService()

        val ownerIntegration = install(owner)
        assertEquals(1, owner.submitted)

        val secondIntegration = install(second)
        assertEquals(0, second.submitted)

        // a non-owner uninstall must not release the guard
        secondIntegration.uninstall()
        install(third)
        assertEquals(0, third.submitted)

        // the owner releasing it lets a new scanner start
        ownerIntegration.uninstall()
        install(fourth)
        assertEquals(1, fourth.submitted)
    }

    @Test
    fun `a transient read failure aborts the scan without acknowledging`() {
        addExitRecord(ApplicationExitInfo.REASON_CRASH_NATIVE, timestamp = 500, trace = tombstoneBytes())
        val exitInfo =
            ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                .setReason(ApplicationExitInfo.REASON_CRASH_NATIVE)
                .setTimestamp(600)
                .setPid(2)
                .setTraceInputStream(
                    object : java.io.InputStream() {
                        override fun read(): Int = throw java.io.IOException("transient")
                    },
                )
                .build()
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(activityManager).addApplicationExitInfo(exitInfo)

        install()

        // the readable record was captured and acknowledged; the unreadable
        // one aborted the scan so the next launch retries it
        verify(postHog, times(1)).capture(
            any(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
        )
        assertEquals(500, watermark())
    }

    @Test
    fun `an oversized tombstone is acknowledged and skipped`() {
        // streams 16MB + 1 byte without materializing it, so the test pins the
        // cap without a matching allocation of its own
        var reachedEof = false
        val oversized =
            object : java.io.InputStream() {
                private var remaining = 16L * 1024 * 1024 + 1

                override fun read(): Int {
                    if (remaining-- > 0) return 0
                    reachedEof = true
                    return -1
                }

                override fun read(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ): Int {
                    if (remaining <= 0) {
                        reachedEof = true
                        return -1
                    }
                    val count = minOf(len.toLong(), remaining).toInt()
                    remaining -= count
                    return count
                }
            }
        val exitInfo =
            ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                .setReason(ApplicationExitInfo.REASON_CRASH_NATIVE)
                .setTimestamp(650)
                .setPid(1)
                .setTraceInputStream(oversized)
                .build()
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(activityManager).addApplicationExitInfo(exitInfo)

        install()

        verify(postHog, never()).capture(
            any(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
        )
        // oversized is deterministic, so the record must not wedge the scanner
        // by holding the watermark below it forever
        assertEquals(650, watermark())
        assertEquals(false, reachedEof, "oversized input must be rejected before reading to EOF")
    }

    @Test
    fun `a tombstone that does not parse is acknowledged and skipped`() {
        addExitRecord(
            ApplicationExitInfo.REASON_CRASH_NATIVE,
            timestamp = 700,
            trace = byteArrayOf(0x7f, 0x7f, 0x7f, 0x7f, 0x7f, 0x7f, 0x7f, 0x7f, 0x7f, 0x7f),
        )

        install()

        verify(postHog, never()).capture(
            any(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
        )
        // a deterministic parse failure must not hold the watermark below the
        // record forever, or every newer crash behind it would be blocked
        assertEquals(700, watermark())
    }

    @Test
    fun `a remote disable releases the scanner for a later re-enable`() {
        val first = RecordingExecutorService()
        val second = RecordingExecutorService()
        install(first)
        assertEquals(1, first.submitted)

        whenever(config.remoteConfigHolder!!.isNativeCrashCaptureEnabled()).doReturn(false)
        installed.first().onRemoteConfig(loaded = true)

        whenever(config.remoteConfigHolder!!.isNativeCrashCaptureEnabled()).doReturn(true)
        install(second)
        assertEquals(1, second.submitted)
    }

    @Test
    fun `scans in a renamed default application process`() {
        // android:process on <application> renames the default process away
        // from the package name; the scanner must still run there
        context.applicationInfo.processName = "${context.packageName}:app"
        ShadowApplication.setProcessName("${context.packageName}:app")
        addExitRecord(ApplicationExitInfo.REASON_CRASH_NATIVE, timestamp = 800, trace = tombstoneBytes())

        install()

        verify(postHog, times(1)).capture(
            any(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
        )
        assertEquals(800, watermark())
    }

    @Test
    fun `does not scan outside the default application process`() {
        ShadowApplication.setProcessName("${context.packageName}:worker")
        val executor = RecordingExecutorService()

        install(executor)

        assertEquals(0, executor.submitted)
    }

    @Test
    fun `does not record consent outside the default application process`() {
        ShadowApplication.setProcessName("${context.packageName}:worker")
        val integration = PostHogNativeCrashIntegration(context, config, { DirectExecutorService() }, { wallClockMs })

        integration.recordOptedOutStart()

        assertEquals(emptyList(), NativeCrashOptOutIntervalStore(context, PROJECT_TOKEN).intervals(wallClockMs))
    }

    @Test
    fun `an opted-out start opens the interval`() {
        val integration = PostHogNativeCrashIntegration(context, config, { DirectExecutorService() }, { wallClockMs })

        integration.recordOptedOutStart()

        assertEquals(listOf(wallClockMs..wallClockMs), NativeCrashOptOutIntervalStore(context, PROJECT_TOKEN).intervals(wallClockMs))
    }

    @Test
    fun `uninstall while opted out opens the interval when capture is off`() {
        config.errorTrackingConfig.captureNativeCrashes = false
        val integration = install()
        config.optOut = true

        integration.uninstall()

        assertEquals(listOf(wallClockMs..wallClockMs), NativeCrashOptOutIntervalStore(context, PROJECT_TOKEN).intervals(wallClockMs))
    }

    @Test
    fun `uninstall while opted out opens the interval when install never ran`() {
        val integration = PostHogNativeCrashIntegration(context, config, { DirectExecutorService() }, { wallClockMs })
        config.optOut = true

        integration.uninstall()

        assertEquals(listOf(wallClockMs..wallClockMs), NativeCrashOptOutIntervalStore(context, PROJECT_TOKEN).intervals(wallClockMs))
    }

    @Test
    fun `uninstall while opted in does not open an interval`() {
        install().uninstall()

        assertEquals(emptyList(), NativeCrashOptOutIntervalStore(context, PROJECT_TOKEN).intervals(wallClockMs))
    }

    @Test
    fun `the opt-out is stamped before uninstall waits for the scanner`() {
        val stampedAt = wallClockMs
        val scanner =
            object : DirectExecutorService() {
                override fun awaitTermination(
                    timeout: Long,
                    unit: TimeUnit,
                ): Boolean {
                    wallClockMs += 1_000
                    return true
                }
            }
        val integration = install(scanner)
        config.optOut = true

        integration.uninstall()

        assertEquals(listOf(stampedAt..wallClockMs), NativeCrashOptOutIntervalStore(context, PROJECT_TOKEN).intervals(wallClockMs))
    }

    @Test
    fun `prunes acknowledged opt-out intervals when low memory capture was never enabled`() {
        NativeCrashOptOutIntervalStore(context, PROJECT_TOKEN).apply {
            open(100)
            close(150)
        }
        addExitRecord(ApplicationExitInfo.REASON_CRASH_NATIVE, timestamp = 200, trace = tombstoneBytes())
        install()
        addExitRecord(ApplicationExitInfo.REASON_CRASH_NATIVE, timestamp = 300, trace = tombstoneBytes())

        // the second scan prunes below the native watermark the first scan left at 200
        installed.forEach { it.uninstall() }
        installed.clear()
        install()

        assertEquals(emptyList(), NativeCrashOptOutIntervalStore(context, PROJECT_TOKEN).intervals(wallClockMs))
    }

    @Test
    fun `does not scan when the remote toggle is off`() {
        whenever(config.remoteConfigHolder!!.isNativeCrashCaptureEnabled()).doReturn(false)
        val executor = RecordingExecutorService()

        install(executor)

        assertEquals(0, executor.submitted)
    }

    @Test
    fun `records consent off the caller thread`() {
        val consentExecutor = RecordingExecutorService()
        val integration = PostHogNativeCrashIntegration(context, config, { DirectExecutorService() }, { wallClockMs }, { consentExecutor })

        integration.recordOptedOutStart()

        // the opt-out, and forgetting the saved runs (captureLowMemoryKills is off), which shares this executor here
        assertEquals(2, consentExecutor.submitted)
        assertEquals(emptyList(), NativeCrashOptOutIntervalStore(context, PROJECT_TOKEN).intervals(wallClockMs))
    }

    @Test
    fun `a failing system service probe does not escape the opted-out start`() {
        val throwing =
            object : ContextWrapper(context) {
                override fun getSystemService(name: String): Any? =
                    if (name == Context.USER_SERVICE) throw IllegalStateException("binder died") else super.getSystemService(name)
            }
        val integration = PostHogNativeCrashIntegration(throwing, config, { DirectExecutorService() }, { wallClockMs })

        integration.recordOptedOutStart()

        assertEquals(emptyList(), NativeCrashOptOutIntervalStore(context, PROJECT_TOKEN).intervals(wallClockMs))
    }

    @Test
    fun `a rejected opt-in write skips the scan and keeps the watermark`() {
        NativeCrashOptOutIntervalStore(context, PROJECT_TOKEN).open(500)
        addExitRecord(ApplicationExitInfo.REASON_CRASH_NATIVE, timestamp = 1_500, trace = tombstoneBytes())
        val rejecting =
            object : DirectExecutorService() {
                override fun execute(command: Runnable) = throw RejectedExecutionException("test")
            }

        install(consentExecutor = rejecting)

        verify(postHog, never()).capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertEquals(0L, watermark())
    }

    @Test
    fun `install closes the opt-out interval before the scan reads it`() {
        NativeCrashOptOutIntervalStore(context, PROJECT_TOKEN).open(500)
        addExitRecord(ApplicationExitInfo.REASON_CRASH_NATIVE, timestamp = 1_500, trace = tombstoneBytes())
        // the opt-in is stamped at 1_000, and the scan reads intervals later, at 2_000
        val clock = ArrayDeque(listOf(1_000L))
        val scanner = HeldExecutorService()
        val consentExecutor = HeldExecutorService()

        install(scanner, consentExecutor) { clock.removeFirstOrNull() ?: 2_000L }
        val scan = Thread { scanner.runHeld() }.apply { start() }
        while (scan.state != Thread.State.TIMED_WAITING && scan.isAlive) {
            Thread.yield()
        }
        consentExecutor.runHeld()
        scan.join(5_000)

        // read before the close, the open interval would extend to 2_000 and drop the consented crash
        verify(postHog, times(1)).capture(
            eq("\$exception"),
            anyOrNull(),
            any(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
        )
    }

    @Test
    fun `uninstall does not cancel a pending consent write`() {
        val consentExecutor = HeldExecutorService()
        val integration = install(RecordingExecutorService(), consentExecutor)
        consentExecutor.runHeld()

        config.optOut = true
        integration.uninstall()
        consentExecutor.runHeld()

        assertEquals(listOf(wallClockMs..wallClockMs), NativeCrashOptOutIntervalStore(context, PROJECT_TOKEN).intervals(wallClockMs))
    }

    @Test
    fun `closes the opt-out interval without scanning when native crash capture is off`() {
        config.errorTrackingConfig.captureNativeCrashes = false
        NativeCrashOptOutIntervalStore(context, PROJECT_TOKEN).open(500)
        val executor = RecordingExecutorService()

        install(executor)

        assertEquals(0, executor.submitted)
        assertEquals(listOf(500L..wallClockMs), NativeCrashOptOutIntervalStore(context, PROJECT_TOKEN).intervals(wallClockMs + 1_000))
    }

    private fun secondaryConfig(captureNativeCrashes: Boolean) =
        PostHogAndroidConfig("B").apply {
            dateProvider = this@PostHogNativeCrashIntegrationTest.dateProvider
            errorTrackingConfig.captureNativeCrashes = captureNativeCrashes
            remoteConfigHolder =
                mock<PostHogRemoteConfig> {
                    on { isNativeCrashCaptureEnabled() } doReturn true
                }
        }

    @Test
    fun `another client's install does not close an opted-out client's interval`() {
        PostHogNativeCrashIntegration(context, config, { DirectExecutorService() }, { wallClockMs }).recordOptedOutStart()
        val secondary =
            PostHogNativeCrashIntegration(
                context,
                secondaryConfig(captureNativeCrashes = false),
                { DirectExecutorService() },
                { wallClockMs },
                { DirectExecutorService() },
            )

        secondary.install(postHog)

        assertEquals(
            listOf(wallClockMs..wallClockMs),
            NativeCrashOptOutIntervalStore(context, PROJECT_TOKEN).intervals(wallClockMs),
        )
    }

    @Test
    fun `skips a crash recorded in another client's opt-out interval`() {
        NativeCrashOptOutIntervalStore(context, PROJECT_TOKEN).open(500)
        addExitRecord(ApplicationExitInfo.REASON_CRASH_NATIVE, timestamp = 800, trace = tombstoneBytes())
        val secondary =
            PostHogNativeCrashIntegration(
                context,
                secondaryConfig(captureNativeCrashes = true),
                { DirectExecutorService() },
                { wallClockMs },
                { DirectExecutorService() },
            )
        installed.add(secondary)

        secondary.install(postHog)

        verify(postHog, never()).capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
    }
}
