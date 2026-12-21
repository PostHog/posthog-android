package com.posthog.android.errortracking

import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo
import android.app.ApplicationExitInfo
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.posthog.PostHogInterface
import com.posthog.android.PROJECT_TOKEN
import com.posthog.android.PostHogAndroidConfig
import com.posthog.android.internal.errortracking.NativeCrashClockOffsetStore
import com.posthog.android.internal.errortracking.NativeCrashOptOutIntervalStore
import com.posthog.android.internal.errortracking.NativeCrashWatermarkStore
import com.posthog.android.internal.errortracking.ProcessStateSummary
import com.posthog.android.internal.errortracking.SessionIdentityStore
import com.posthog.internal.PostHogRemoteConfig
import com.posthog.internal.PostHogSessionManager
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
internal class PostHogLowMemoryKillTest {
    private companion object {
        const val DEFAULT_SESSION = "fixture-session"
        const val DEFAULT_USER = "fixture-user"
    }

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val postHog = mock<PostHogInterface> { on { distinctId() } doReturn "current-user" }
    private lateinit var config: PostHogAndroidConfig
    private val installed = mutableListOf<PostHogNativeCrashIntegration>()
    private var wallClockMs = 1_000_000L
    private val summaries = mutableListOf<ByteArray>()

    // Holds submitted work until the test runs it
    private class HeldExecutorService : DirectExecutorService() {
        val held = mutableListOf<Runnable>()

        override fun execute(command: Runnable) {
            held.add(command)
        }

        fun runHeld() {
            while (held.isNotEmpty()) {
                val pending = held.toList()
                held.clear()
                pending.forEach { it.run() }
            }
        }
    }

    @Before
    fun setUp() {
        config =
            PostHogAndroidConfig(PROJECT_TOKEN).apply {
                errorTrackingConfig.captureLowMemoryKills = true
                // exception autocapture off remotely: low memory capture is local-only
                remoteConfigHolder = mock<PostHogRemoteConfig>()
            }
        // as if a previous launch already scanned, so fixtures recorded before "now" are eligible
        lowMemoryWatermarkStore().advance(0)
    }

    @After
    fun tearDown() {
        uninstallAll()
        PostHogSessionManager.endSession()
    }

    private fun uninstallAll() {
        installed.forEach { it.uninstall() }
        installed.clear()
    }

    private fun install(lowMemoryKillReportSupported: Boolean = true): PostHogNativeCrashIntegration {
        val integration =
            PostHogNativeCrashIntegration(
                context,
                config,
                { DirectExecutorService() },
                { wallClockMs },
                { DirectExecutorService() },
                { lowMemoryKillReportSupported },
                { summaries.add(it) },
            )
        installed.add(integration)
        integration.install(postHog)
        return integration
    }

    private fun addExitRecord(
        reason: Int,
        timestamp: Long,
        importance: Int = RunningAppProcessInfo.IMPORTANCE_FOREGROUND,
        summary: ProcessStateSummary? = defaultSummary(reason),
    ) {
        val exitInfo =
            ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                .setReason(reason)
                .setTimestamp(timestamp)
                .setPid(1)
                .setImportance(importance)
                .setPss(2048)
                .setRss(4096)
                .apply { summary?.let { setProcessStateSummary(it.encode()) } }
                .build()
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(activityManager).addApplicationExitInfo(exitInfo)
    }

    private fun addNativeCrash(timestamp: Long) {
        val exitInfo =
            ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                .setReason(ApplicationExitInfo.REASON_CRASH_NATIVE)
                .setTimestamp(timestamp)
                .setPid(1)
                .setTraceInputStream(java.io.ByteArrayInputStream(nativeTombstone()))
                .build()
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(activityManager).addApplicationExitInfo(exitInfo)
    }

    private fun nativeTombstone(): ByteArray =
        com.posthog.android.internal.errortracking.TestProtoWriter()
            .varint(6, 1)
            .message(16) {
                varint(1, 1)
                message(2) {
                    varint(1, 1)
                    message(4) {
                        varint(1, 0x10)
                        varint(2, 0x2010)
                        string(4, "crash_here")
                        string(6, "/data/app/libengine.so")
                    }
                }
            }
            .toByteArray()

    private fun lowMemoryWatermarkStore() = NativeCrashWatermarkStore(context, NativeCrashWatermarkStore.LOW_MEMORY_KILL_KEY)

    private fun lowMemoryWatermark(): Long = lowMemoryWatermarkStore().get()

    private val projectHash = ProcessStateSummary.projectHash(PROJECT_TOKEN)

    // A low memory kill is only reported for a run that saved its identity, so fixtures save one.
    private fun defaultSummary(reason: Int): ProcessStateSummary? {
        if (reason != ApplicationExitInfo.REASON_LOW_MEMORY) return null
        SessionIdentityStore(context, PROJECT_TOKEN).record(DEFAULT_SESSION, DEFAULT_USER)
        return ProcessStateSummary(projectHash, DEFAULT_SESSION)
    }

    @Test
    fun `captures a foreground low memory kill as a fatal exception`() {
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 300)

        install()

        val properties = argumentCaptor<Map<String, Any>>()
        verify(
            postHog,
        ).capture(eq("\$exception"), anyOrNull(), properties.capture(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        val captured = properties.firstValue
        assertEquals("fatal", captured["\$exception_level"])
        assertEquals("android.low_memory_kill", captured["\$exception_source"])
        assertEquals(RunningAppProcessInfo.IMPORTANCE_FOREGROUND, captured["\$app_exit_importance"])
        assertEquals(2048L * 1024, captured["\$app_exit_pss_bytes"])
        assertEquals(4096L * 1024, captured["\$app_exit_rss_bytes"])
        @Suppress("UNCHECKED_CAST")
        val exception = (captured["\$exception_list"] as List<Map<String, Any>>).single()
        assertEquals("OutOfMemory", exception["type"])
        assertEquals("The app was likely terminated by the system for exceeding its memory limit", exception["value"])
        assertEquals(
            mapOf("type" to "memory_exception", "handled" to false, "synthetic" to true, "exception_id" to 0),
            exception["mechanism"],
        )
        assertEquals(300, lowMemoryWatermark())
    }

    @Test
    fun `acknowledges background low memory kills without capturing them`() {
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 300, importance = RunningAppProcessInfo.IMPORTANCE_CACHED)

        install()

        verify(postHog, never()).capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertEquals(300, lowMemoryWatermark())
    }

    @Test
    fun `does not scan when the device cannot report low memory kills`() {
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 300)

        install(lowMemoryKillReportSupported = false)

        verify(postHog, never()).capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertEquals(0, lowMemoryWatermark())
    }

    @Test
    fun `drops low memory kills recorded while opted out`() {
        NativeCrashOptOutIntervalStore(context, PROJECT_TOKEN).apply {
            open(200)
            close(400)
        }
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 300)

        install()

        verify(postHog, never()).capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertEquals(300, lowMemoryWatermark())
    }

    @Test
    fun `keeps native crashes unacknowledged while only low memory kills are captured`() {
        addExitRecord(ApplicationExitInfo.REASON_CRASH_NATIVE, timestamp = 200)
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 300)

        install()

        assertEquals(0, NativeCrashWatermarkStore(context).get())
        assertEquals(300, lowMemoryWatermark())
    }

    @Test
    fun `attributes the kill to the session and user of the process that died`() {
        SessionIdentityStore(context, PROJECT_TOKEN).record("dead-session", "dead-user")
        addExitRecord(
            ApplicationExitInfo.REASON_LOW_MEMORY,
            timestamp = 300,
            summary = ProcessStateSummary(projectHash, sessionId = "dead-session"),
        )

        install()

        val properties = argumentCaptor<Map<String, Any>>()
        verify(postHog).capture(
            eq("\$exception"),
            eq("dead-user"),
            properties.capture(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
        )
        assertEquals("dead-session", properties.firstValue["\$session_id"])
    }

    @Test
    fun `records the current session and user in the process state summary`() {
        PostHogSessionManager.startSession()
        val sessionId = PostHogSessionManager.peekSessionId()

        val integration = install()
        integration.onChange()

        val summary = ProcessStateSummary.decode(summaries.last())
        assertEquals(ProcessStateSummary(projectHash, sessionId.toString()), summary)
        assertEquals("current-user", SessionIdentityStore(context, PROJECT_TOKEN).distinctIdFor(sessionId.toString()))
        assertEquals(false, String(summaries.last()).contains("current-user"))
    }

    @Test
    fun `clears the process state summary when the session ends`() {
        PostHogSessionManager.startSession()
        val integration = install()
        integration.onChange()

        PostHogSessionManager.endSession()
        integration.onChange()

        assertEquals(0, summaries.last().size)
    }

    @Test
    fun `clears the process state summary on uninstall`() {
        PostHogSessionManager.startSession()
        val integration = install()
        integration.onChange()

        integration.uninstall()

        assertEquals(2, summaries.size)
        assertEquals(0, summaries.last().size)
    }

    @Test
    fun `does not record a process state summary for native crash capture alone`() {
        config.errorTrackingConfig.captureLowMemoryKills = false
        config.errorTrackingConfig.captureNativeCrashes = true
        whenever(config.remoteConfigHolder!!.isNativeCrashCaptureEnabled()).doReturn(true)
        PostHogSessionManager.startSession()

        install().onChange()

        assertEquals(emptyList(), summaries)
    }

    @Test
    fun `a low memory scanner does not stop another client from scanning native crashes`() {
        val nativeOnlyConfig =
            PostHogAndroidConfig("other").apply {
                errorTrackingConfig.captureNativeCrashes = true
                remoteConfigHolder = mock<PostHogRemoteConfig> { on { isNativeCrashCaptureEnabled() } doReturn true }
            }
        install()
        val nativeOnly = PostHogNativeCrashIntegration(context, nativeOnlyConfig, { DirectExecutorService() }, { wallClockMs })
        installed.add(nativeOnly)
        addExitRecord(ApplicationExitInfo.REASON_CRASH_NATIVE, timestamp = 400)

        nativeOnly.install(postHog)

        // the record has no tombstone, so it is acknowledged without an event
        assertEquals(400, NativeCrashWatermarkStore(context).get())
    }

    @Test
    fun `a client that does not scan low memory kills does not write the process state summary`() {
        PostHogSessionManager.startSession()
        install().onChange()
        val otherSummaries = mutableListOf<ByteArray>()
        val other =
            PostHogNativeCrashIntegration(
                context,
                config,
                { DirectExecutorService() },
                { wallClockMs },
                { DirectExecutorService() },
                { true },
                { otherSummaries.add(it) },
            )
        installed.add(other)

        other.install(postHog)
        other.onChange()

        assertEquals(emptyList(), otherSummaries)
    }

    @Test
    fun `a summary write queued before uninstall does not publish after it`() {
        PostHogSessionManager.startSession()
        val consentExecutor = HeldExecutorService()
        val integration =
            PostHogNativeCrashIntegration(
                context,
                config,
                { DirectExecutorService() },
                { wallClockMs },
                { consentExecutor },
                { true },
                { summaries.add(it) },
            )
        installed.add(integration)
        integration.install(postHog)

        integration.uninstall()
        consentExecutor.runHeld()

        assertEquals(emptyList(), summaries.filter { it.isNotEmpty() })
    }

    @Test
    fun `a previous owner's late clear does not erase the new owner's summary`() {
        PostHogSessionManager.startSession()
        val oldExecutor = HeldExecutorService()
        val oldSummaries = mutableListOf<ByteArray>()
        val old =
            PostHogNativeCrashIntegration(context, config, {
                DirectExecutorService()
            }, { wallClockMs }, { oldExecutor }, { true }, { oldSummaries.add(it) })
        old.install(postHog)
        oldExecutor.runHeld()

        // the old owner's clear is still queued when the replacement writes its summary
        old.uninstall()
        val replacement = install()
        oldExecutor.runHeld()

        assertEquals(1, oldSummaries.size)
        assertEquals(1, summaries.size)
        assertEquals(true, summaries.last().isNotEmpty())
        replacement.onChange()
        assertEquals(1, summaries.size)
    }

    @Test
    fun `skips low memory kills from before the first scan even after the clock moved back`() {
        context.getSharedPreferences("posthog-native-crash", Context.MODE_PRIVATE).edit().clear().commit()
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = wallClockMs + 5_000)

        install()

        verify(postHog, never()).capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertEquals(wallClockMs + 5_000, lowMemoryWatermark())
    }

    @Test
    fun `adds the dead session's last memory warning to the kill`() {
        val identities = SessionIdentityStore(context, PROJECT_TOKEN)
        identities.record("dead-session", "dead-user")
        identities.recordMemory("dead-session", mapOf("\$memory_pressure" to "critical", "\$memory_pressure_events" to 3))
        identities.recordMemory("other-session", mapOf("\$memory_pressure" to "warning"))
        addExitRecord(
            ApplicationExitInfo.REASON_LOW_MEMORY,
            timestamp = 300,
            summary = ProcessStateSummary(projectHash, sessionId = "dead-session"),
        )

        install()

        val properties = argumentCaptor<Map<String, Any>>()
        verify(
            postHog,
        ).capture(eq("\$exception"), eq("dead-user"), properties.capture(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertEquals("critical", properties.firstValue["\$memory_pressure"])
        assertEquals(3, properties.firstValue["\$memory_pressure_events"])
    }

    @Test
    fun `records memory warnings for the current session`() {
        PostHogSessionManager.startSession()
        val sessionId = PostHogSessionManager.peekSessionId().toString()
        install()

        @Suppress("DEPRECATION")
        context.applicationContext.let {
            (it as android.app.Application).onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        }

        val memory = SessionIdentityStore(context, PROJECT_TOKEN).memoryFor(sessionId)
        assertEquals("critical", memory?.get("\$memory_pressure"))
        assertEquals(1, memory?.get("\$memory_pressure_events"))
        assertEquals(true, (memory?.get("\$memory_pressure_at") as? String)?.isNotEmpty())
    }

    @Test
    fun `a failing memory callback does not escape to the app`() {
        val monitor =
            com.posthog.android.internal.errortracking.MemoryPressureMonitor(
                context,
                onChange = { throw OutOfMemoryError("callback") },
                now = { throw IllegalStateException("clock") },
            )

        monitor.onLowMemory()
        val throwingCallback =
            com.posthog.android.internal.errortracking.MemoryPressureMonitor(
                context,
                onChange = { throw OutOfMemoryError("callback") },
                now = { java.util.Date() },
            )
        throwingCallback.onLowMemory()
    }

    @Test
    fun `routine backgrounding is not recorded as memory pressure`() {
        PostHogSessionManager.startSession()
        val sessionId = PostHogSessionManager.peekSessionId().toString()
        install()

        @Suppress("DEPRECATION")
        context.applicationContext.let {
            (it as android.app.Application).onTrimMemory(
                android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
            )
        }

        assertNull(SessionIdentityStore(context, PROJECT_TOKEN).memoryFor(sessionId))
    }

    @Test
    fun `stops recording memory warnings after uninstall`() {
        PostHogSessionManager.startSession()
        val sessionId = PostHogSessionManager.peekSessionId().toString()
        install().uninstall()

        (context.applicationContext as android.app.Application).onLowMemory()

        assertNull(SessionIdentityStore(context, PROJECT_TOKEN).memoryFor(sessionId))
    }

    @Test
    fun `does not pair a session with a user from after a reset`() {
        PostHogSessionManager.startSession()
        val oldSession = PostHogSessionManager.peekSessionId().toString()
        var reads = 0
        val identityChanging =
            mock<PostHogInterface> {
                on { distinctId() } doAnswer {
                    // a reset lands between reading the session and the user
                    if (reads++ == 0) {
                        PostHogSessionManager.endSession()
                        PostHogSessionManager.startSession()
                    }
                    "new-user"
                }
            }
        val integration =
            PostHogNativeCrashIntegration(context, config, {
                DirectExecutorService()
            }, { wallClockMs }, { DirectExecutorService() }, { true }, { summaries.add(it) })
        installed.add(integration)

        integration.install(identityChanging)

        assertNull(SessionIdentityStore(context, PROJECT_TOKEN).distinctIdFor(oldSession))
    }

    @Test
    fun `a clear that outlives uninstall does not run`() {
        PostHogSessionManager.startSession()
        val held = mutableListOf<Runnable>()
        // runs the first write, then holds later tasks and reports them as never finishing in time
        val consentExecutor =
            object : DirectExecutorService() {
                var hold = false

                override fun <T> submit(task: java.util.concurrent.Callable<T>): java.util.concurrent.Future<T> =
                    throw UnsupportedOperationException()

                override fun submit(task: Runnable): java.util.concurrent.Future<*> {
                    if (!hold) {
                        task.run()
                        return java.util.concurrent.CompletableFuture.completedFuture(null)
                    }
                    held.add(task)
                    return object : java.util.concurrent.CompletableFuture<Any?>() {
                        override fun get(
                            timeout: Long,
                            unit: TimeUnit,
                        ): Any? = throw java.util.concurrent.TimeoutException()
                    }
                }
            }
        val integration =
            PostHogNativeCrashIntegration(context, config, {
                DirectExecutorService()
            }, { wallClockMs }, { consentExecutor }, { true }, { summaries.add(it) })
        installed.add(integration)
        integration.install(postHog)

        consentExecutor.hold = true
        integration.uninstall()
        summaries.add("host".toByteArray())
        held.forEach { it.run() }

        assertEquals("host", String(summaries.last()))
    }

    @Test
    fun `uninstall does not wait forever for a summary write that is stuck`() {
        PostHogSessionManager.startSession()
        val consentExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val writerStarted = java.util.concurrent.CountDownLatch(1)
        val releaseWriter = java.util.concurrent.CountDownLatch(1)
        var block = false
        try {
            val integration =
                PostHogNativeCrashIntegration(
                    context,
                    config,
                    { DirectExecutorService() },
                    { wallClockMs },
                    { consentExecutor },
                    { true },
                    {
                        if (block) {
                            writerStarted.countDown()
                            releaseWriter.await()
                        }
                    },
                )
            installed.add(integration)
            integration.install(postHog)
            consentExecutor.submit {}.get()

            // the next write blocks inside the summary writer while holding the lock
            block = true
            PostHogSessionManager.endSession()
            PostHogSessionManager.startSession()
            integration.onChange()
            writerStarted.await()

            val started = System.nanoTime()
            val uninstall = Thread { integration.uninstall() }.apply { start() }
            uninstall.join(9_000)
            assertEquals(false, uninstall.isAlive)
            // well under the 5 second input dispatch ANR timeout
            assert(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2_000)
        } finally {
            releaseWriter.countDown()
            consentExecutor.shutdownNow()
        }
    }

    @Test
    fun `an identity write stalled across uninstall does not overwrite the next owner`() {
        PostHogSessionManager.startSession()
        val consentExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val readStarted = java.util.concurrent.CountDownLatch(1)
        val releaseRead = java.util.concurrent.CountDownLatch(1)
        var stall = false
        val stallingPostHog =
            mock<PostHogInterface> {
                on { distinctId() } doAnswer {
                    if (stall) {
                        readStarted.countDown()
                        releaseRead.await()
                    }
                    "old-user"
                }
            }
        val written = java.util.Collections.synchronizedList(mutableListOf<ByteArray>())
        try {
            val old =
                PostHogNativeCrashIntegration(context, config, {
                    DirectExecutorService()
                }, { wallClockMs }, { consentExecutor }, { true }, { written.add(it) })
            installed.add(old)
            old.install(stallingPostHog)
            consentExecutor.submit {}.get()

            stall = true
            PostHogSessionManager.endSession()
            PostHogSessionManager.startSession()
            old.onChange()
            readStarted.await()
            old.uninstall()

            // a replacement client takes over and writes its own summary
            val replacement = install()
            replacement.onChange()
            val replacementSummary = summaries.last()

            stall = false
            releaseRead.countDown()
            consentExecutor.submit {}.get()

            // the stalled write gave up: its only output stays the first install's summary
            assertEquals(1, written.count { it.isNotEmpty() })
            assertEquals(true, replacementSummary.isNotEmpty())
        } finally {
            releaseRead.countDown()
            consentExecutor.shutdownNow()
        }
    }

    @Test
    fun `the native kill switch during the identity lookup stops the capture`() {
        config.errorTrackingConfig.captureNativeCrashes = true
        whenever(config.remoteConfigHolder!!.isNativeCrashCaptureEnabled()).doReturn(true)
        // the kill switch lands while the scan reads the crash's session from the exit record
        val exitInfo =
            org.mockito.kotlin.spy(
                ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                    .setReason(ApplicationExitInfo.REASON_CRASH_NATIVE)
                    .setTimestamp(400)
                    .setPid(1)
                    .setTraceInputStream(java.io.ByteArrayInputStream(nativeTombstone()))
                    .build(),
            )
        org.mockito.kotlin.doAnswer {
            whenever(config.remoteConfigHolder!!.isNativeCrashCaptureEnabled()).doReturn(false)
            null
        }.whenever(exitInfo).processStateSummary
        shadowOf(context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).addApplicationExitInfo(exitInfo)

        install()

        verify(postHog, never()).capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertEquals(0, NativeCrashWatermarkStore(context).get())
    }

    @Test(timeout = 30_000)
    fun `a summary commit stalled across uninstall does not publish afterwards`() {
        PostHogSessionManager.startSession()
        val consentExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val commitStarted = java.util.concurrent.CountDownLatch(1)
        val releaseCommit = java.util.concurrent.CountDownLatch(1)
        val stalling = java.util.concurrent.atomic.AtomicBoolean(false)
        // blocks the identity mapping's commit, which runs while the summary lock is held
        val stallingContext =
            object : android.content.ContextWrapper(context) {
                override fun getApplicationContext(): Context = this

                override fun getSharedPreferences(
                    name: String?,
                    mode: Int,
                ): android.content.SharedPreferences {
                    val real = super.getSharedPreferences(name, mode)
                    if (name != "posthog-exit-identity") return real
                    return object : android.content.SharedPreferences by real {
                        override fun edit(): android.content.SharedPreferences.Editor {
                            val editor = real.edit()
                            return object : android.content.SharedPreferences.Editor by editor {
                                // the real editor returns itself, which would skip the commit override
                                override fun putString(
                                    key: String?,
                                    value: String?,
                                ): android.content.SharedPreferences.Editor = apply { editor.putString(key, value) }

                                override fun commit(): Boolean {
                                    if (stalling.get()) {
                                        commitStarted.countDown()
                                        releaseCommit.await(10, TimeUnit.SECONDS)
                                    }
                                    return editor.commit()
                                }
                            }
                        }
                    }
                }
            }
        val written = java.util.Collections.synchronizedList(mutableListOf<ByteArray>())
        try {
            val integration =
                PostHogNativeCrashIntegration(
                    stallingContext,
                    config,
                    { DirectExecutorService() },
                    { wallClockMs },
                    { consentExecutor },
                    { true },
                    { written.add(it) },
                )
            installed.add(integration)
            integration.install(postHog)
            consentExecutor.submit {}.get(10, TimeUnit.SECONDS)

            stalling.set(true)
            PostHogSessionManager.endSession()
            PostHogSessionManager.startSession()
            integration.onChange()
            assertEquals(true, commitStarted.await(10, TimeUnit.SECONDS))
            integration.uninstall()
            written.add("host".toByteArray())

            stalling.set(false)
            releaseCommit.countDown()
            consentExecutor.submit {}.get(10, TimeUnit.SECONDS)

            assertEquals("host", String(written.last()))
        } finally {
            releaseCommit.countDown()
            consentExecutor.shutdownNow()
        }
    }

    @Test(timeout = 30_000)
    fun `a summary commit that stalls across uninstall and then fails does not clear the host summary`() {
        PostHogSessionManager.startSession()
        val consentExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val commitStarted = java.util.concurrent.CountDownLatch(1)
        val releaseCommit = java.util.concurrent.CountDownLatch(1)
        val stalling = java.util.concurrent.atomic.AtomicBoolean(false)
        val failAfterStall = java.util.concurrent.atomic.AtomicBoolean(false)
        // blocks the identity mapping's commit, which runs while the summary lock is held
        val stallingContext =
            object : android.content.ContextWrapper(context) {
                override fun getApplicationContext(): Context = this

                override fun getSharedPreferences(
                    name: String?,
                    mode: Int,
                ): android.content.SharedPreferences {
                    val real = super.getSharedPreferences(name, mode)
                    if (name != "posthog-exit-identity") return real
                    return object : android.content.SharedPreferences by real {
                        override fun edit(): android.content.SharedPreferences.Editor {
                            val editor = real.edit()
                            return object : android.content.SharedPreferences.Editor by editor {
                                // the real editor returns itself, which would skip the commit override
                                override fun putString(
                                    key: String?,
                                    value: String?,
                                ): android.content.SharedPreferences.Editor = apply { editor.putString(key, value) }

                                override fun commit(): Boolean {
                                    if (stalling.get()) {
                                        commitStarted.countDown()
                                        releaseCommit.await(10, TimeUnit.SECONDS)
                                        if (failAfterStall.get()) return false
                                    }
                                    return editor.commit()
                                }
                            }
                        }
                    }
                }
            }
        val written = java.util.Collections.synchronizedList(mutableListOf<ByteArray>())
        try {
            val integration =
                PostHogNativeCrashIntegration(
                    stallingContext,
                    config,
                    { DirectExecutorService() },
                    { wallClockMs },
                    { consentExecutor },
                    { true },
                    { written.add(it) },
                )
            installed.add(integration)
            integration.install(postHog)
            consentExecutor.submit {}.get(10, TimeUnit.SECONDS)

            stalling.set(true)
            failAfterStall.set(true)
            PostHogSessionManager.endSession()
            PostHogSessionManager.startSession()
            integration.onChange()
            assertEquals(true, commitStarted.await(10, TimeUnit.SECONDS))
            integration.uninstall()
            written.add("host".toByteArray())

            stalling.set(false)
            releaseCommit.countDown()
            consentExecutor.submit {}.get(10, TimeUnit.SECONDS)

            assertEquals("host", String(written.last()))
        } finally {
            releaseCommit.countDown()
            consentExecutor.shutdownNow()
        }
    }

    @Test(timeout = 30_000)
    fun `an opt-out is recorded while a summary write is stalled`() {
        PostHogSessionManager.startSession()
        val summaryExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val writerStarted = java.util.concurrent.CountDownLatch(1)
        val releaseWriter = java.util.concurrent.CountDownLatch(1)
        try {
            val integration =
                PostHogNativeCrashIntegration(
                    context,
                    config,
                    { DirectExecutorService() },
                    { wallClockMs },
                    { DirectExecutorService() },
                    { true },
                    {
                        writerStarted.countDown()
                        releaseWriter.await(10, TimeUnit.SECONDS)
                    },
                    { summaryExecutor },
                )
            installed.add(integration)
            integration.install(postHog)
            assertEquals(true, writerStarted.await(10, TimeUnit.SECONDS))

            config.optOut = true
            integration.uninstall()

            assertEquals(1, NativeCrashOptOutIntervalStore(context, PROJECT_TOKEN).intervals(wallClockMs).size)
        } finally {
            releaseWriter.countDown()
            summaryExecutor.shutdownNow()
            config.optOut = false
        }
    }

    @Test
    fun `a reason acquired during a running scan is not scanned with that scan's watermarks`() {
        config.errorTrackingConfig.captureNativeCrashes = true
        addNativeCrash(timestamp = 400)
        val scanner = HeldExecutorService()
        var flipDuringScan = false
        lateinit var integration: PostHogNativeCrashIntegration
        integration =
            PostHogNativeCrashIntegration(context, config, { scanner }, { wallClockMs }, { DirectExecutorService() }, {
                if (flipDuringScan) {
                    flipDuringScan = false
                    // after this scan read the native watermark, another owner reports the crash and
                    // remote config hands native capture to this client
                    NativeCrashWatermarkStore(context).advance(400)
                    whenever(config.remoteConfigHolder!!.isNativeCrashCaptureEnabled()).doReturn(true)
                    integration.onRemoteConfig(true)
                }
                true
            }, { })
        installed.add(integration)
        integration.install(postHog)

        flipDuringScan = true
        scanner.runHeld()

        verify(postHog, never()).capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `uninstall clears the summary even if the session changes meanwhile`() {
        PostHogSessionManager.startSession()
        var reads = 0
        val sessionChanging =
            mock<PostHogInterface> {
                on { distinctId() } doAnswer {
                    // after install, every identity read races with a session change
                    if (reads++ > 0) {
                        PostHogSessionManager.endSession()
                        PostHogSessionManager.startSession()
                    }
                    "user"
                }
            }
        val integration =
            PostHogNativeCrashIntegration(context, config, {
                DirectExecutorService()
            }, { wallClockMs }, { DirectExecutorService() }, { true }, { summaries.add(it) })
        installed.add(integration)
        integration.install(sessionChanging)

        integration.uninstall()

        assertEquals(0, summaries.last().size)
    }

    @Test
    fun `drops a kill whose session has no saved user and acknowledges it`() {
        addExitRecord(
            ApplicationExitInfo.REASON_LOW_MEMORY,
            timestamp = 300,
            summary = ProcessStateSummary(projectHash, sessionId = "unknown-session"),
        )

        install()

        verify(postHog, never()).capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertEquals(300, lowMemoryWatermark())
    }

    @Test
    fun `drops a kill whose run saved no summary`() {
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 300, summary = null)

        install()

        verify(postHog, never()).capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertEquals(300, lowMemoryWatermark())
    }

    @Test
    fun `uninstall during the memory lookup neither captures nor acknowledges the kill`() {
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 300)
        // the lookup reads the memory preferences; an uninstall interrupts the scanner meanwhile
        val interruptingContext =
            object : android.content.ContextWrapper(context) {
                override fun getApplicationContext(): Context = this

                override fun getSharedPreferences(
                    name: String?,
                    mode: Int,
                ): android.content.SharedPreferences {
                    val real = super.getSharedPreferences(name, mode)
                    if (name != "posthog-exit-identity") return real
                    return object : android.content.SharedPreferences by real {
                        override fun getString(
                            key: String?,
                            defValue: String?,
                        ): String? {
                            if (key?.startsWith("sessionMemory:") == true) Thread.currentThread().interrupt()
                            return real.getString(key, defValue)
                        }
                    }
                }
            }
        val integration =
            PostHogNativeCrashIntegration(interruptingContext, config, {
                DirectExecutorService()
            }, { wallClockMs }, { DirectExecutorService() }, { true }, { })
        installed.add(integration)
        try {
            integration.install(postHog)
        } finally {
            Thread.interrupted()
        }

        verify(postHog, never()).capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertEquals(0, lowMemoryWatermark())
    }

    @Test
    fun `a failed identity save clears the previous session's summary`() {
        PostHogSessionManager.startSession()
        val failNextCommit = java.util.concurrent.atomic.AtomicBoolean(false)
        val failingContext =
            object : android.content.ContextWrapper(context) {
                override fun getApplicationContext(): Context = this

                override fun getSharedPreferences(
                    name: String?,
                    mode: Int,
                ): android.content.SharedPreferences {
                    val real = super.getSharedPreferences(name, mode)
                    if (name != "posthog-exit-identity") return real
                    return object : android.content.SharedPreferences by real {
                        override fun edit(): android.content.SharedPreferences.Editor {
                            val editor = real.edit()
                            return object : android.content.SharedPreferences.Editor by editor {
                                override fun putString(
                                    key: String?,
                                    value: String?,
                                ): android.content.SharedPreferences.Editor = apply { editor.putString(key, value) }

                                override fun commit(): Boolean = if (failNextCommit.getAndSet(false)) false else editor.commit()
                            }
                        }
                    }
                }
            }
        val integration =
            PostHogNativeCrashIntegration(
                failingContext,
                config,
                { DirectExecutorService() },
                { wallClockMs },
                { DirectExecutorService() },
                { true },
                { summaries.add(it) },
            )
        installed.add(integration)
        integration.install(postHog)
        assertEquals(true, summaries.last().isNotEmpty())

        // a reset starts session B, and saving B's identity fails
        failNextCommit.set(true)
        PostHogSessionManager.endSession()
        PostHogSessionManager.startSession()
        integration.onChange()

        assertEquals(0, summaries.last().size)
    }

    @Test
    fun `a failed summary publish after a reset leaves the previous session resolving to no user`() {
        PostHogSessionManager.startSession()
        val sessionA = PostHogSessionManager.peekSessionId().toString()
        var failPublish = false
        val integration =
            PostHogNativeCrashIntegration(
                context,
                config,
                { DirectExecutorService() },
                { wallClockMs },
                { DirectExecutorService() },
                { true },
                { summary ->
                    if (failPublish && summary.isNotEmpty()) throw IllegalStateException("throttled")
                    summaries.add(summary)
                },
            )
        installed.add(integration)
        integration.install(postHog)
        assertEquals("current-user", SessionIdentityStore(context, PROJECT_TOKEN).distinctIdFor(sessionA))

        failPublish = true
        PostHogSessionManager.endSession()
        PostHogSessionManager.startSession()
        integration.onChange()

        // session A's summary may still be on record, but it no longer resolves to user A
        assertNull(SessionIdentityStore(context, PROJECT_TOKEN).distinctIdFor(sessionA))
        assertEquals(0, summaries.last().size)
    }

    @Test
    fun `a failed summary clear leaves the ended session resolving to no user`() {
        PostHogSessionManager.startSession()
        val sessionA = PostHogSessionManager.peekSessionId().toString()
        val integration =
            PostHogNativeCrashIntegration(
                context,
                config,
                { DirectExecutorService() },
                { wallClockMs },
                { DirectExecutorService() },
                { true },
                { summary -> if (summary.isEmpty()) throw IllegalStateException("throttled") },
            )
        installed.add(integration)
        integration.install(postHog)
        assertEquals("current-user", SessionIdentityStore(context, PROJECT_TOKEN).distinctIdFor(sessionA))

        PostHogSessionManager.endSession()
        integration.onChange()

        assertNull(SessionIdentityStore(context, PROJECT_TOKEN).distinctIdFor(sessionA))
    }

    @Test
    fun `uninstall during the clock offset lookup neither captures nor acknowledges the kill`() {
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 300)
        // the clock offsets live in the native crash preferences; an uninstall interrupts the scanner meanwhile
        val interruptingContext =
            object : android.content.ContextWrapper(context) {
                override fun getApplicationContext(): Context = this

                override fun getSharedPreferences(
                    name: String?,
                    mode: Int,
                ): android.content.SharedPreferences {
                    val real = super.getSharedPreferences(name, mode)
                    if (name != "posthog-native-crash") return real
                    return object : android.content.SharedPreferences by real {
                        override fun getString(
                            key: String?,
                            defValue: String?,
                        ): String? {
                            if (key == "clockOffsets") Thread.currentThread().interrupt()
                            return real.getString(key, defValue)
                        }
                    }
                }
            }
        val integration =
            PostHogNativeCrashIntegration(
                interruptingContext,
                config,
                { DirectExecutorService() },
                { wallClockMs },
                { DirectExecutorService() },
                { true },
                { },
            )
        installed.add(integration)
        try {
            integration.install(postHog)
        } finally {
            Thread.interrupted()
        }

        verify(postHog, never()).capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertEquals(0, lowMemoryWatermark())
    }

    @Test
    fun `a cancelled scan stops even when a commit swallowed the interrupt`() {
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 300)
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 400)
        lateinit var integration: PostHogNativeCrashIntegration
        // the first capture uninstalls the client, and the following watermark commit swallows the interrupt
        whenever(postHog.capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())).then {
            integration.uninstall()
            Thread.interrupted()
            Unit
        }
        integration =
            PostHogNativeCrashIntegration(
                context,
                config,
                { DirectExecutorService() },
                { wallClockMs },
                { DirectExecutorService() },
                { true },
                { },
            )
        installed.add(integration)

        integration.install(postHog)

        verify(postHog, times(1)).capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertEquals(300, lowMemoryWatermark())
    }

    @Test(timeout = 30_000)
    fun `a failed clear whose recovery outlives uninstall does not touch the host summary`() {
        PostHogSessionManager.startSession()
        val consentExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val forgetStarted = java.util.concurrent.CountDownLatch(1)
        val releaseForget = java.util.concurrent.CountDownLatch(1)
        val stalling = java.util.concurrent.atomic.AtomicBoolean(false)
        // the recovery forgets the session with a commit, which stalls past the uninstall wait
        val stallingContext =
            object : android.content.ContextWrapper(context) {
                override fun getApplicationContext(): Context = this

                override fun getSharedPreferences(
                    name: String?,
                    mode: Int,
                ): android.content.SharedPreferences {
                    val real = super.getSharedPreferences(name, mode)
                    if (name != "posthog-exit-identity") return real
                    return object : android.content.SharedPreferences by real {
                        override fun edit(): android.content.SharedPreferences.Editor {
                            val editor = real.edit()
                            return object : android.content.SharedPreferences.Editor by editor {
                                override fun putString(
                                    key: String?,
                                    value: String?,
                                ): android.content.SharedPreferences.Editor = apply { editor.putString(key, value) }

                                override fun commit(): Boolean {
                                    if (stalling.get()) {
                                        forgetStarted.countDown()
                                        releaseForget.await(10, TimeUnit.SECONDS)
                                    }
                                    return editor.commit()
                                }
                            }
                        }
                    }
                }
            }
        val written = java.util.Collections.synchronizedList(mutableListOf<ByteArray>())
        try {
            val integration =
                PostHogNativeCrashIntegration(
                    stallingContext,
                    config,
                    { DirectExecutorService() },
                    { wallClockMs },
                    { consentExecutor },
                    { true },
                    { summary ->
                        // the uninstall clear fails, which starts the recovery
                        if (summary.isEmpty() && stalling.get()) throw IllegalStateException("throttled")
                        written.add(summary)
                    },
                )
            installed.add(integration)
            integration.install(postHog)
            consentExecutor.submit {}.get(10, TimeUnit.SECONDS)

            stalling.set(true)
            val uninstall = Thread { integration.uninstall() }.apply { start() }
            assertEquals(true, forgetStarted.await(10, TimeUnit.SECONDS))
            uninstall.join(5_000)
            written.add("host".toByteArray())

            stalling.set(false)
            releaseForget.countDown()
            consentExecutor.submit {}.get(10, TimeUnit.SECONDS)

            assertEquals("host", String(written.last()))
        } finally {
            releaseForget.countDown()
            consentExecutor.shutdownNow()
        }
    }

    @Test
    fun `a scan that outlives uninstall stays cancelled after a reinstall`() {
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 300)
        val oldScanner = HeldExecutorService()
        val executors = ArrayDeque<java.util.concurrent.ExecutorService>(listOf(oldScanner))
        val integration =
            PostHogNativeCrashIntegration(
                context,
                config,
                { executors.removeFirstOrNull() ?: DirectExecutorService() },
                { wallClockMs },
                { DirectExecutorService() },
                { true },
                { },
            )
        installed.add(integration)
        // the old scan is still queued when uninstall gives up waiting and a reinstall starts a new scan
        integration.install(postHog)
        val oldScan = oldScanner.held.toList()
        integration.uninstall()
        integration.install(postHog)
        // a record the new scan has not seen; only the old scan could pick it up
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 400)

        // the old scan resumes, as if its interrupt had been swallowed
        oldScan.forEach { it.run() }

        verify(postHog, times(1)).capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertEquals(300, lowMemoryWatermark())
    }

    @Test
    fun `a kill of another user's run is marked so the current user's context is not attached`() {
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 300)

        install()

        val properties = argumentCaptor<Map<String, Any>>()
        verify(
            postHog,
        ).capture(
            eq("\$exception"),
            eq(DEFAULT_USER),
            properties.capture(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
        )
        assertEquals(true, properties.firstValue[com.posthog.PostHog.PREVIOUS_RUN_EVENT_KEY])
    }

    @Test
    fun `a kill of the current user's own run keeps the current context`() {
        whenever(postHog.distinctId()).doReturn(DEFAULT_USER)
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 300)

        install()

        val properties = argumentCaptor<Map<String, Any>>()
        verify(
            postHog,
        ).capture(
            eq("\$exception"),
            eq(DEFAULT_USER),
            properties.capture(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
        )
        assertNull(properties.firstValue[com.posthog.PostHog.PREVIOUS_RUN_EVENT_KEY])
    }

    @Test
    fun `exit record events do not carry the current run's exception steps`() {
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 300)

        install()

        val properties = argumentCaptor<Map<String, Any>>()
        verify(
            postHog,
        ).capture(eq("\$exception"), anyOrNull(), properties.capture(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertEquals(emptyList<Any>(), properties.firstValue["\$exception_steps"])
    }

    @Test
    fun `skips low memory kills from before the first scan`() {
        context.getSharedPreferences("posthog-native-crash", Context.MODE_PRIVATE).edit().clear().commit()
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 300)

        install()

        verify(postHog, never()).capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertEquals(300, lowMemoryWatermark())
    }

    @Test
    fun `a clock that was ahead at the first scan does not hide later kills`() {
        context.getSharedPreferences("posthog-native-crash", Context.MODE_PRIVATE).edit().clear().commit()
        // first launch with an empty history while the wall clock is far ahead
        wallClockMs = 9_000_000
        install()
        uninstallAll()

        // the clock is corrected, then the app is killed in the foreground
        wallClockMs = 1_000_000
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 1_000_500)
        install()

        verify(postHog).capture(eq("\$exception"), anyOrNull(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `memory warnings are stamped on the SDK clock`() {
        config.dateProvider =
            object : com.posthog.internal.PostHogDateProvider {
                override fun currentDate() = java.util.Date(5_000)

                override fun addSecondsToCurrentDate(seconds: Int) = java.util.Date(5_000 + seconds * 1000L)

                override fun currentTimeMillis() = 5_000L

                override fun nanoTime() = System.nanoTime()
            }
        PostHogSessionManager.startSession()
        val sessionId = PostHogSessionManager.peekSessionId().toString()
        install()

        (context.applicationContext as android.app.Application).onLowMemory()

        val at = SessionIdentityStore(context, PROJECT_TOKEN).memoryFor(sessionId)?.get("\$memory_pressure_at") as String
        assertEquals(java.util.Date(5_000), com.posthog.internal.parseISO8601Date(at))
    }

    @Test
    fun `drops a kill whose summary belongs to another project`() {
        SessionIdentityStore(context, PROJECT_TOKEN).record("dead-session", "dead-user")
        addExitRecord(
            ApplicationExitInfo.REASON_LOW_MEMORY,
            timestamp = 300,
            summary = ProcessStateSummary(ProcessStateSummary.projectHash("other"), sessionId = "dead-session"),
        )

        install()

        verify(postHog, never()).capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `an unreadable native crash does not block low memory kills`() {
        config.errorTrackingConfig.captureNativeCrashes = true
        whenever(config.remoteConfigHolder!!.isNativeCrashCaptureEnabled()).doReturn(true)
        val unreadable =
            ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                .setReason(ApplicationExitInfo.REASON_CRASH_NATIVE)
                .setTimestamp(200)
                .setTraceInputStream(
                    object : java.io.InputStream() {
                        override fun read(): Int = throw java.io.IOException("unreadable")
                    },
                )
                .build()
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(activityManager).addApplicationExitInfo(unreadable)
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 300)

        install()

        assertEquals(0, NativeCrashWatermarkStore(context).get())
        assertEquals(300, lowMemoryWatermark())
    }

    @Test
    fun `a loaded remote config does not stop low memory capture`() {
        PostHogSessionManager.startSession()
        val integration = install()

        integration.onRemoteConfig(true)
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 300)
        integration.onChange()

        assertEquals(true, summaries.isNotEmpty() && summaries.last().isNotEmpty())
        uninstallAll()
        install()
        verify(postHog).capture(eq("\$exception"), anyOrNull(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `low memory capture ignores autoCapture and a remote config with exceptions off`() {
        config.errorTrackingConfig.autoCapture = false
        whenever(config.remoteConfigHolder!!.isAutocaptureExceptionsEnabled()).doReturn(false)
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 300)

        val integration = install()
        integration.onRemoteConfig(true)

        verify(postHog).capture(eq("\$exception"), anyOrNull(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `remote config enabling native crashes later also scans them`() {
        config.errorTrackingConfig.captureNativeCrashes = true
        val integration = install()
        addExitRecord(ApplicationExitInfo.REASON_CRASH_NATIVE, timestamp = 400)

        whenever(config.remoteConfigHolder!!.isNativeCrashCaptureEnabled()).doReturn(true)
        integration.onRemoteConfig(true)

        // the record has no tombstone, so it is acknowledged without an event
        assertEquals(400, NativeCrashWatermarkStore(context).get())
    }

    @Test
    fun `turning captureLowMemoryKills off after setup does not change a running client`() {
        PostHogSessionManager.startSession()
        val integration = install()

        config.errorTrackingConfig.captureLowMemoryKills = false
        integration.onChange()

        assertEquals(1, summaries.size)
        assertEquals(true, summaries.last().isNotEmpty())
    }

    @Test
    fun `the native kill switch stops a native scan that is already running`() {
        config.errorTrackingConfig.captureNativeCrashes = true
        whenever(config.remoteConfigHolder!!.isNativeCrashCaptureEnabled()).doReturn(true)
        addNativeCrash(timestamp = 400)
        addNativeCrash(timestamp = 500)
        whenever(postHog.capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())).then {
            whenever(config.remoteConfigHolder!!.isNativeCrashCaptureEnabled()).doReturn(false)
            Unit
        }

        install()

        verify(postHog).capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertEquals(400, NativeCrashWatermarkStore(context).get())
    }

    @Test
    fun `the native kill switch hands the native scanner to another client and keeps low memory capture`() {
        config.errorTrackingConfig.captureNativeCrashes = true
        whenever(config.remoteConfigHolder!!.isNativeCrashCaptureEnabled()).doReturn(true)
        PostHogSessionManager.startSession()
        val integration = install()

        whenever(config.remoteConfigHolder!!.isNativeCrashCaptureEnabled()).doReturn(false)
        integration.onRemoteConfig(true)

        val nativeOnlyConfig =
            PostHogAndroidConfig("other").apply {
                errorTrackingConfig.captureNativeCrashes = true
                remoteConfigHolder = mock<PostHogRemoteConfig> { on { isNativeCrashCaptureEnabled() } doReturn true }
            }
        val nativeOnly = PostHogNativeCrashIntegration(context, nativeOnlyConfig, { DirectExecutorService() }, { wallClockMs })
        installed.add(nativeOnly)
        addExitRecord(ApplicationExitInfo.REASON_CRASH_NATIVE, timestamp = 400)
        nativeOnly.install(postHog)
        assertEquals(400, NativeCrashWatermarkStore(context).get())

        // still the low memory scanner: the summary is written again after the kill switch
        integration.onChange()
        assertEquals(true, summaries.last().isNotEmpty())
        uninstallAll()
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 600)
        install()
        verify(postHog).capture(eq("\$exception"), anyOrNull(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `the native kill switch shuts down a client left without any scanner`() {
        // another client already owns the low memory scanner, so this one only owns the native one
        install()
        config.errorTrackingConfig.captureNativeCrashes = true
        whenever(config.remoteConfigHolder!!.isNativeCrashCaptureEnabled()).doReturn(true)
        val executor = DirectExecutorService()
        val nativeOwner =
            PostHogNativeCrashIntegration(context, config, { executor }, { wallClockMs }, { DirectExecutorService() }, { true }, { })
        installed.add(nativeOwner)
        nativeOwner.install(postHog)

        whenever(config.remoteConfigHolder!!.isNativeCrashCaptureEnabled()).doReturn(false)
        nativeOwner.onRemoteConfig(true)

        assertEquals(true, executor.isShutdown)
    }

    @Test
    fun `a low memory scan keeps a crashed run's clock offset for a later native scan`() {
        val pid = android.os.Process.myPid()
        NativeCrashClockOffsetStore(context).record(pid, -50_000)
        val exitInfo =
            ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                .setReason(ApplicationExitInfo.REASON_CRASH_NATIVE)
                .setTimestamp(400)
                .setPid(pid)
                .build()
        shadowOf(context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).addApplicationExitInfo(exitInfo)

        install()

        assertEquals(-50_000, NativeCrashClockOffsetStore(context).offsetFor(pid))
    }

    @Test
    fun `a native scan keeps the clock offset of an unread low memory kill from this pid`() {
        val pid = android.os.Process.myPid()
        NativeCrashClockOffsetStore(context).record(pid, -50_000)
        val exitInfo =
            ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                .setReason(ApplicationExitInfo.REASON_LOW_MEMORY)
                .setTimestamp(300)
                .setPid(pid)
                .build()
        shadowOf(context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).addApplicationExitInfo(exitInfo)
        val nativeOnlyConfig =
            PostHogAndroidConfig("other").apply {
                errorTrackingConfig.captureNativeCrashes = true
                remoteConfigHolder = mock<PostHogRemoteConfig> { on { isNativeCrashCaptureEnabled() } doReturn true }
            }
        val nativeOnly = PostHogNativeCrashIntegration(context, nativeOnlyConfig, { DirectExecutorService() }, { wallClockMs })
        installed.add(nativeOnly)

        nativeOnly.install(postHog)

        assertEquals(-50_000, NativeCrashClockOffsetStore(context).offsetFor(pid))
    }

    @Test
    fun `uninstall finishes clearing the process state summary before it returns`() {
        PostHogSessionManager.startSession()
        val consentExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val integration =
                PostHogNativeCrashIntegration(
                    context,
                    config,
                    { DirectExecutorService() },
                    { wallClockMs },
                    { consentExecutor },
                    { true },
                    { summary -> synchronized(summaries) { summaries.add(summary) } },
                )
            installed.add(integration)
            integration.install(postHog)
            consentExecutor.submit { Thread.sleep(200) }

            integration.uninstall()
            // the host app writes its own summary right after uninstall
            synchronized(summaries) { summaries.add("host".toByteArray()) }
            consentExecutor.submit {}.get()

            assertEquals("host", String(synchronized(summaries) { summaries.last() }))
        } finally {
            consentExecutor.shutdownNow()
        }
    }

    @Test
    fun `a low memory only client records its clock offset`() {
        config.dateProvider =
            object : com.posthog.internal.PostHogDateProvider {
                override fun currentDate() = java.util.Date(wallClockMs - 30_000)

                override fun addSecondsToCurrentDate(seconds: Int) = java.util.Date(wallClockMs - 30_000 + seconds * 1000L)

                override fun currentTimeMillis() = wallClockMs - 30_000

                override fun nanoTime() = System.nanoTime()
            }

        install()

        assertEquals(-30_000, NativeCrashClockOffsetStore(context).offsetFor(android.os.Process.myPid()))
    }

    @Test
    fun `does not record a process state summary when exit record capture is off`() {
        config.errorTrackingConfig.captureLowMemoryKills = false

        install().onChange()

        assertEquals(emptyList(), summaries)
    }

    @Test
    fun `an unknown summary format is ignored`() {
        assertNull(ProcessStateSummary.decode("not a summary".toByteArray()))
        assertNull(ProcessStateSummary.decode(null))
    }
}
