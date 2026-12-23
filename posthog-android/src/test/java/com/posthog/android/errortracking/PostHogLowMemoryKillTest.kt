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
import com.posthog.android.internal.errortracking.RunIdentity
import com.posthog.android.internal.errortracking.RunIdentityStore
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
        const val DEFAULT_RUN = "fixture-run"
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
                // native crash capture off, exception autocapture on in the project
                remoteConfigHolder = mock<PostHogRemoteConfig> { on { autocaptureExceptionsSetting() } doReturn true }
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

    private fun identities() = RunIdentityStore(context, PROJECT_TOKEN)

    private fun currentRunId(): String = PostHogNativeCrashIntegration.currentRunId

    // A low memory kill is only reported for a run that saved its identity, so fixtures save one.
    private fun defaultSummary(reason: Int): ProcessStateSummary? {
        if (reason != ApplicationExitInfo.REASON_LOW_MEMORY) return null
        identities().record(DEFAULT_RUN, RunIdentity(DEFAULT_USER, DEFAULT_SESSION))
        return ProcessStateSummary(projectHash, DEFAULT_RUN)
    }

    // The OS keeps the last summary the process wrote; an empty one is the same as none.
    private fun lastWrittenSummary(): ProcessStateSummary? =
        summaries.lastOrNull()?.takeIf {
            it.isNotEmpty()
        }?.let { ProcessStateSummary.decode(it) }

    @Test
    fun `a perceptible kill after the session ended is sent as the run's user without a session`() {
        // a run whose session ended after 30 minutes in the background, still playing music
        identities().record("music-run", RunIdentity("music-user", null))
        addExitRecord(
            ApplicationExitInfo.REASON_LOW_MEMORY,
            timestamp = 300,
            importance = RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE,
            summary = ProcessStateSummary(projectHash, runId = "music-run"),
        )

        install()

        val properties = argumentCaptor<Map<String, Any>>()
        verify(
            postHog,
        ).capture(
            eq("\$exception"),
            eq("music-user"),
            properties.capture(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
        )
        assertNull(properties.firstValue["\$session_id"])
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
        assertEquals("The app was terminated by the system because the device was low on memory", exception["value"])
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
        identities().record("dead-run", RunIdentity("dead-user", "dead-session"))
        addExitRecord(
            ApplicationExitInfo.REASON_LOW_MEMORY,
            timestamp = 300,
            summary = ProcessStateSummary(projectHash, runId = "dead-run"),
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
    fun `records the run in the process state summary and its user and session privately`() {
        PostHogSessionManager.startSession()
        val sessionId = PostHogSessionManager.peekSessionId().toString()

        val integration = install()
        integration.onChange()

        assertEquals(projectHash, ProcessStateSummary.decode(summaries.last())?.projectHash)
        assertEquals(RunIdentity("current-user", sessionId, personProcessing = false), identities().identityFor(currentRunId()))
        assertEquals(false, String(summaries.last()).contains("current-user"))
        assertEquals(false, String(summaries.last()).contains(sessionId))
    }

    @Test
    fun `writes the process state summary once per run`() {
        PostHogSessionManager.startSession()
        val integration = install()

        PostHogSessionManager.endSession()
        integration.onChange()
        PostHogSessionManager.startSession()
        integration.onChange()

        assertEquals(1, summaries.size)
    }

    @Test
    fun `keeps the run's user but not its session once the session ends`() {
        PostHogSessionManager.startSession()
        val integration = install()
        integration.onChange()

        PostHogSessionManager.endSession()
        integration.onChange()

        assertEquals(RunIdentity("current-user", null, personProcessing = false), identities().identityFor(currentRunId()))
        assertEquals(true, summaries.last().isNotEmpty())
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
    fun `adds the dead run's last memory warning to the kill`() {
        val identities = identities()
        identities.record("dead-run", RunIdentity("dead-user", "dead-session"))
        identities.recordMemory("dead-run", mapOf("\$memory_pressure" to "critical", "\$memory_pressure_events" to 3))
        identities.recordMemory("other-run", mapOf("\$memory_pressure" to "warning"))
        addExitRecord(
            ApplicationExitInfo.REASON_LOW_MEMORY,
            timestamp = 300,
            summary = ProcessStateSummary(projectHash, runId = "dead-run"),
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
    fun `records memory warnings for the current run`() {
        PostHogSessionManager.startSession()
        install()

        @Suppress("DEPRECATION")
        context.applicationContext.let {
            (it as android.app.Application).onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        }

        val memory = identities().memoryFor(currentRunId())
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
    fun `samples memory off the main thread`() {
        PostHogSessionManager.startSession()
        val sampler = HeldExecutorService()
        val integration =
            PostHogNativeCrashIntegration(
                context,
                config,
                { DirectExecutorService() },
                { wallClockMs },
                { DirectExecutorService() },
                { true },
                { },
                { sampler },
            )
        installed.add(integration)
        integration.install(postHog)
        sampler.runHeld()

        // the callback only queues work; nothing is sampled or stored until the executor runs it
        (context.applicationContext as android.app.Application).onLowMemory()
        assertNull(identities().memoryFor(currentRunId()))

        sampler.runHeld()
        assertEquals("critical", identities().memoryFor(currentRunId())?.get("\$memory_pressure"))
    }

    @Test
    fun `the memory callback leaves the expensive sampling to the caller's thread`() {
        val readOn = mutableListOf<Thread>()
        // reading memory goes through the activity manager, so record which thread asks for it
        val recordingContext =
            object : android.content.ContextWrapper(context) {
                override fun getSystemService(name: String): Any? {
                    if (name == Context.ACTIVITY_SERVICE) readOn.add(Thread.currentThread())
                    return super.getSystemService(name)
                }
            }
        val sampler = HeldExecutorService()
        val monitor =
            com.posthog.android.internal.errortracking.MemoryPressureMonitor(
                recordingContext,
                onChange = { sample -> sampler.execute { sample() } },
                now = { java.util.Date() },
            )

        monitor.onLowMemory()

        // the callback ran on this thread and read nothing; the sample is taken where the caller runs it
        assertEquals(emptyList(), readOn)
        sampler.runHeld()
        assertEquals(1, readOn.size)
    }

    @Test
    fun `routine backgrounding is not recorded as memory pressure`() {
        PostHogSessionManager.startSession()
        install()

        @Suppress("DEPRECATION")
        context.applicationContext.let {
            (it as android.app.Application).onTrimMemory(
                android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
            )
        }

        assertNull(identities().memoryFor(currentRunId()))
    }

    @Test
    fun `stops recording memory warnings after uninstall`() {
        PostHogSessionManager.startSession()
        install().uninstall()
        val runId = currentRunId()

        (context.applicationContext as android.app.Application).onLowMemory()

        assertNull(identities().memoryFor(runId))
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

        // the write that read the old session and the new user is skipped; only consistent pairs are saved
        val saved = identities().identityFor(currentRunId())
        assertEquals(false, saved?.sessionId == oldSession && saved.distinctId == "new-user")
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
        val stalling = java.util.concurrent.atomic.AtomicBoolean(false)
        // the identity commit of a running write blocks while it holds the summary lock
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
                                        writerStarted.countDown()
                                        releaseWriter.await(10, TimeUnit.SECONDS)
                                    }
                                    return editor.commit()
                                }
                            }
                        }
                    }
                }
            }
        try {
            val integration =
                PostHogNativeCrashIntegration(
                    stallingContext,
                    config,
                    { DirectExecutorService() },
                    { wallClockMs },
                    { consentExecutor },
                    { true },
                    { },
                )
            installed.add(integration)
            integration.install(postHog)
            consentExecutor.submit {}.get(10, TimeUnit.SECONDS)

            stalling.set(true)
            PostHogSessionManager.endSession()
            PostHogSessionManager.startSession()
            integration.onChange()
            assertEquals(true, writerStarted.await(10, TimeUnit.SECONDS))

            val started = System.nanoTime()
            val uninstall = Thread { integration.uninstall() }.apply { start() }
            uninstall.join(9_000)
            assertEquals(false, uninstall.isAlive)
            // well under the 5 second input dispatch ANR timeout
            assert(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2_000)
        } finally {
            stalling.set(false)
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
                        releaseRead.await(10, TimeUnit.SECONDS)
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
            consentExecutor.submit {}.get(10, TimeUnit.SECONDS)

            stall = true
            PostHogSessionManager.endSession()
            PostHogSessionManager.startSession()
            old.onChange()
            assertEquals(true, readStarted.await(10, TimeUnit.SECONDS))
            old.uninstall()

            // a replacement client takes over and writes its own summary
            val replacement = install()
            replacement.onChange()
            val replacementSummary = summaries.last()

            stall = false
            releaseRead.countDown()
            consentExecutor.submit {}.get(10, TimeUnit.SECONDS)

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
            // the summary still names this run, which must resolve to no one now
            assertNull(identities().identityFor(currentRunId()))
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
            summary = ProcessStateSummary(projectHash, runId = "unknown-run"),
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
                            if (key?.startsWith("runMemory:") == true) Thread.currentThread().interrupt()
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
        assertEquals("current-user", identities().identityFor(currentRunId())?.distinctId)

        failPublish = true
        PostHogSessionManager.endSession()
        PostHogSessionManager.startSession()
        integration.onChange()

        // the summary is written once per run, so a reset does not publish again
        assertEquals("current-user", identities().identityFor(currentRunId())?.distinctId)
    }

    @Test
    fun `a failed summary clear leaves the ended session resolving to no user`() {
        PostHogSessionManager.startSession()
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
        val runId = currentRunId()
        assertEquals("current-user", identities().identityFor(runId)?.distinctId)

        integration.uninstall()

        // the clear failed, so the run is forgotten and its summary resolves to no one
        assertNull(identities().identityFor(runId))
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
    fun `a kill of the current user's own run is marked too`() {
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
        assertEquals(true, properties.firstValue[com.posthog.PostHog.PREVIOUS_RUN_EVENT_KEY])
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
        install()

        (context.applicationContext as android.app.Application).onLowMemory()

        val at = identities().memoryFor(currentRunId())?.get("\$memory_pressure_at") as String
        assertEquals(java.util.Date(5_000), com.posthog.internal.parseISO8601Date(at))
    }

    @Test
    fun `drops a kill whose summary belongs to another project`() {
        identities().record("dead-run", RunIdentity("dead-user", "dead-session"))
        addExitRecord(
            ApplicationExitInfo.REASON_LOW_MEMORY,
            timestamp = 300,
            summary = ProcessStateSummary(ProcessStateSummary.projectHash("other"), runId = "dead-run"),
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
    fun `a loaded remote config with exception autocapture on keeps low memory capture`() {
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
    fun `does not capture low memory kills while exception autocapture is off in the project`() {
        whenever(config.remoteConfigHolder!!.autocaptureExceptionsSetting()).doReturn(false)
        PostHogSessionManager.startSession()
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 300)

        val integration = install()
        integration.onChange()
        (context.applicationContext as android.app.Application).onLowMemory()

        verify(postHog, never()).capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertEquals(0, lowMemoryWatermark())
        assertEquals(true, summaries.isEmpty())
        assertNull(identities().identityFor(currentRunId()))
        assertNull(identities().memoryFor(currentRunId()))
    }

    @Test
    fun `a remote config turning exception autocapture on starts recording the run`() {
        whenever(config.remoteConfigHolder!!.autocaptureExceptionsSetting()).doReturn(false)
        PostHogSessionManager.startSession()
        val integration = install()
        assertEquals(true, summaries.isEmpty())

        whenever(config.remoteConfigHolder!!.autocaptureExceptionsSetting()).doReturn(true)
        integration.onRemoteConfig(true)
        integration.onChange()

        assertEquals(true, summaries.last().isNotEmpty())
        assertEquals("current-user", identities().identityFor(currentRunId())?.distinctId)
    }

    @Test
    fun `a remote config turning exception autocapture off stops low memory capture`() {
        PostHogSessionManager.startSession()
        val integration = install()
        integration.onChange()
        assertEquals(true, summaries.last().isNotEmpty())

        whenever(config.remoteConfigHolder!!.autocaptureExceptionsSetting()).doReturn(false)
        integration.onRemoteConfig(true)
        (context.applicationContext as android.app.Application).onLowMemory()

        assertEquals(0, summaries.last().size)
        assertNull(identities().identityFor(currentRunId()))
        assertNull(identities().memoryFor(currentRunId()))
    }

    @Test
    fun `records the run but sends no kill while the project setting is unknown`() {
        whenever(config.remoteConfigHolder!!.autocaptureExceptionsSetting()).doReturn(null)
        PostHogSessionManager.startSession()
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 300)

        val integration = install()
        integration.onChange()

        verify(postHog, never()).capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertEquals(0, lowMemoryWatermark())
        assertEquals(true, summaries.last().isNotEmpty())
        assertEquals("current-user", identities().identityFor(currentRunId())?.distinctId)
    }

    @Test
    fun `sends the kills it held once a config turns the project setting on`() {
        whenever(config.remoteConfigHolder!!.autocaptureExceptionsSetting()).doReturn(null)
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 300)
        val integration = install()

        whenever(config.remoteConfigHolder!!.autocaptureExceptionsSetting()).doReturn(true)
        integration.onRemoteConfig(true)

        verify(postHog).capture(eq("\$exception"), anyOrNull(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertEquals(300, lowMemoryWatermark())
    }

    @Test
    fun `a kill from before the project setting turned off is never sent`() {
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 300)
        whenever(config.remoteConfigHolder!!.autocaptureExceptionsSetting()).doReturn(false)
        install()

        uninstallAll()
        whenever(config.remoteConfigHolder!!.autocaptureExceptionsSetting()).doReturn(true)
        install()

        verify(postHog, never()).capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertNull(identities().identityFor(DEFAULT_RUN))
    }

    @Test
    fun `a config turning the project setting off forgets the saved runs`() {
        whenever(config.remoteConfigHolder!!.autocaptureExceptionsSetting()).doReturn(null)
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 300)
        val integration = install()

        whenever(config.remoteConfigHolder!!.autocaptureExceptionsSetting()).doReturn(false)
        integration.onRemoteConfig(true)

        assertNull(identities().identityFor(DEFAULT_RUN))
        assertNull(identities().identityFor(currentRunId()))
    }

    @Test
    fun `forgets the saved runs when captureLowMemoryKills is off`() {
        identities().record("old-run", RunIdentity("old-user", "old-session"))
        identities().recordMemory("old-run", mapOf("\$memory_pressure" to "critical"))
        config.errorTrackingConfig.captureLowMemoryKills = false

        install()

        assertNull(identities().identityFor("old-run"))
        assertNull(identities().memoryFor("old-run"))
    }

    @Test
    fun `forgets the saved runs on an opted-out launch when captureLowMemoryKills is off`() {
        identities().record("old-run", RunIdentity("old-user", "old-session"))
        config.errorTrackingConfig.captureLowMemoryKills = false
        val integration =
            PostHogNativeCrashIntegration(context, config, { DirectExecutorService() }, { wallClockMs }, { DirectExecutorService() })
        installed.add(integration)

        integration.recordOptedOutStart()

        assertNull(identities().identityFor("old-run"))
    }

    @Test
    fun `an opted-out launch keeps the saved runs while captureLowMemoryKills is on`() {
        identities().record("old-run", RunIdentity("old-user", "old-session"))
        val integration =
            PostHogNativeCrashIntegration(context, config, { DirectExecutorService() }, { wallClockMs }, { DirectExecutorService() })
        installed.add(integration)

        integration.recordOptedOutStart()

        assertEquals("old-user", identities().identityFor("old-run")?.distinctId)
    }

    @Test
    fun `low memory capture does not need autoCapture`() {
        config.errorTrackingConfig.autoCapture = false
        addExitRecord(ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 300)

        install()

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
    fun `the native kill switch keeps the low memory run state and warning count`() {
        config.errorTrackingConfig.captureNativeCrashes = true
        whenever(config.remoteConfigHolder!!.isNativeCrashCaptureEnabled()).doReturn(true)
        PostHogSessionManager.startSession()
        val integration = install()
        (context.applicationContext as android.app.Application).onLowMemory()
        assertEquals(1, identities().memoryFor(currentRunId())?.get("\$memory_pressure_events"))

        whenever(config.remoteConfigHolder!!.isNativeCrashCaptureEnabled()).doReturn(false)
        integration.onRemoteConfig(true)

        // the warning survives, and the next one continues the count
        assertEquals(1, identities().memoryFor(currentRunId())?.get("\$memory_pressure_events"))
        (context.applicationContext as android.app.Application).onLowMemory()
        assertEquals(2, identities().memoryFor(currentRunId())?.get("\$memory_pressure_events"))
    }

    @Test
    fun `a native scan that outlives a native-only release stops even if native capture comes back`() {
        config.errorTrackingConfig.captureNativeCrashes = true
        whenever(config.remoteConfigHolder!!.isNativeCrashCaptureEnabled()).doReturn(true)
        addNativeCrash(timestamp = 400)
        addNativeCrash(timestamp = 500)
        lateinit var integration: PostHogNativeCrashIntegration
        var flipped = false
        // the first crash is captured, then the kill switch fires and native capture comes back mid-scan
        whenever(postHog.capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())).then {
            if (!flipped) {
                flipped = true
                whenever(config.remoteConfigHolder!!.isNativeCrashCaptureEnabled()).doReturn(false)
                integration.onRemoteConfig(true)
                whenever(config.remoteConfigHolder!!.isNativeCrashCaptureEnabled()).doReturn(true)
            }
            Unit
        }
        val scanner = HeldExecutorService()
        integration =
            PostHogNativeCrashIntegration(context, config, { scanner }, { wallClockMs }, { DirectExecutorService() }, { true }, { })
        installed.add(integration)
        integration.install(postHog)
        val firstScan = scanner.held.toList()
        scanner.held.clear()

        firstScan.forEach { it.run() }

        // only the crash before the release; the second one is left for the next native owner
        verify(postHog, times(1)).capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertEquals(400, NativeCrashWatermarkStore(context).get())
    }

    @Test(timeout = 30_000)
    fun `a native scan that read its watermark before a handover does not report the crash again`() {
        config.errorTrackingConfig.captureNativeCrashes = true
        whenever(config.remoteConfigHolder!!.isNativeCrashCaptureEnabled()).doReturn(true)
        addNativeCrash(timestamp = 400)
        lateinit var integration: PostHogNativeCrashIntegration
        var handedOver = false
        val otherConfig =
            PostHogAndroidConfig("other").apply {
                errorTrackingConfig.captureNativeCrashes = true
                remoteConfigHolder = mock<PostHogRemoteConfig> { on { isNativeCrashCaptureEnabled() } doReturn true }
            }

        // After this client's scan read the native watermark, native capture moves to another client, which
        // reports the crash, then comes back here before the stalled scan resumes.
        fun handOver() {
            whenever(config.remoteConfigHolder!!.isNativeCrashCaptureEnabled()).doReturn(false)
            integration.onRemoteConfig(true)
            val other = PostHogNativeCrashIntegration(context, otherConfig, { DirectExecutorService() }, { wallClockMs })
            other.install(postHog)
            other.uninstall()
            whenever(config.remoteConfigHolder!!.isNativeCrashCaptureEnabled()).doReturn(true)
            integration.onRemoteConfig(true)
        }
        val stallingContext =
            object : android.content.ContextWrapper(context) {
                override fun getApplicationContext(): Context = this

                override fun getSharedPreferences(
                    name: String?,
                    mode: Int,
                ): android.content.SharedPreferences {
                    val real = super.getSharedPreferences(name, mode)
                    if (name != "posthog-native-crash") return real
                    return object : android.content.SharedPreferences by real {
                        // the low memory watermark is read right after the native one
                        override fun contains(key: String?): Boolean {
                            val onScanner = Thread.currentThread().name == "native-scan"
                            if (key == NativeCrashWatermarkStore.LOW_MEMORY_KILL_KEY && !handedOver && onScanner) {
                                handedOver = true
                                handOver()
                            }
                            return real.contains(key)
                        }
                    }
                }
            }
        val scanner = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "native-scan") }
        try {
            integration =
                PostHogNativeCrashIntegration(
                    stallingContext,
                    config,
                    { scanner },
                    { wallClockMs },
                    { DirectExecutorService() },
                    { true },
                    { },
                )
            installed.add(integration)
            integration.install(postHog)
            // the stalled scan, then the one queued when native capture came back
            scanner.submit {}.get(10, TimeUnit.SECONDS)
            scanner.submit {}.get(10, TimeUnit.SECONDS)

            assertEquals(true, handedOver)
            verify(
                postHog,
                times(1),
            ).capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        } finally {
            scanner.shutdownNow()
        }
    }

    @Test(timeout = 30_000)
    fun `an uninstall that times out while the executor is busy still forgets the run's identity`() {
        PostHogSessionManager.startSession()
        val summaryExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val release = java.util.concurrent.CountDownLatch(1)
        try {
            val integration =
                PostHogNativeCrashIntegration(
                    context,
                    config,
                    { DirectExecutorService() },
                    { wallClockMs },
                    { DirectExecutorService() },
                    { true },
                    { },
                    { summaryExecutor },
                )
            installed.add(integration)
            integration.install(postHog)
            summaryExecutor.submit {}.get(10, TimeUnit.SECONDS)
            assertEquals("current-user", identities().identityFor(currentRunId())?.distinctId)

            // the executor is busy outside the summary lock, as when sampling memory
            summaryExecutor.submit { release.await(10, TimeUnit.SECONDS) }
            integration.uninstall()
            release.countDown()
            summaryExecutor.submit {}.get(10, TimeUnit.SECONDS)

            assertNull(identities().identityFor(currentRunId()))
        } finally {
            release.countDown()
            summaryExecutor.shutdownNow()
        }
    }

    @Test(timeout = 30_000)
    fun `an identity update still queued at uninstall does not stop the uninstall clear`() {
        PostHogSessionManager.startSession()
        val summaryExecutor =
            java.util.concurrent.ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue())
        val gate = java.util.concurrent.CountDownLatch(1)
        val written = java.util.Collections.synchronizedList(mutableListOf<ByteArray>())
        try {
            val integration =
                PostHogNativeCrashIntegration(
                    context,
                    config,
                    { DirectExecutorService() },
                    { wallClockMs },
                    { DirectExecutorService() },
                    { true },
                    { written.add(it) },
                    { summaryExecutor },
                )
            installed.add(integration)
            integration.install(postHog)
            summaryExecutor.submit {}.get(10, TimeUnit.SECONDS)
            assertEquals(true, written.last().isNotEmpty())

            // an update is queued, then uninstall queues its clear behind it; both run within uninstall's wait
            summaryExecutor.submit { gate.await(10, TimeUnit.SECONDS) }
            PostHogSessionManager.endSession()
            integration.onChange()
            val uninstall = Thread { integration.uninstall() }.apply { start() }
            while (summaryExecutor.queue.size < 2) {
                Thread.sleep(5)
            }
            gate.countDown()
            uninstall.join(5_000)

            assertEquals(0, written.last().size)
        } finally {
            gate.countDown()
            summaryExecutor.shutdownNow()
        }
    }

    @Test
    fun `a memory sample that arrives after uninstall is not saved`() {
        PostHogSessionManager.startSession()
        val summaryExecutor = HeldExecutorService()
        val integration =
            PostHogNativeCrashIntegration(
                context,
                config,
                { DirectExecutorService() },
                { wallClockMs },
                { DirectExecutorService() },
                { true },
                { },
                { summaryExecutor },
            )
        installed.add(integration)
        integration.install(postHog)
        summaryExecutor.runHeld()

        // the callback queued its sample just before uninstall forgot the run
        (context.applicationContext as android.app.Application).onLowMemory()
        val lateSample = summaryExecutor.held.toList()
        summaryExecutor.held.clear()
        val uninstall = Thread { integration.uninstall() }.apply { start() }
        uninstall.join(2_000)
        summaryExecutor.runHeld()
        lateSample.forEach { it.run() }

        assertNull(identities().memoryFor(currentRunId()))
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
            consentExecutor.submit {}.get(10, TimeUnit.SECONDS)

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
    fun `saves the run's person processing and sends it with the kill`() {
        whenever(postHog.hasPersonProcessingForInternalUse()).doReturn(true)
        PostHogSessionManager.startSession()
        install().onChange()
        assertEquals(true, identities().identityFor(currentRunId())?.personProcessing)

        identities().record("dead-run", RunIdentity("dead-user", null, personProcessing = true))
        addExitRecord(
            ApplicationExitInfo.REASON_LOW_MEMORY,
            timestamp = 300,
            summary = ProcessStateSummary(projectHash, runId = "dead-run"),
        )
        uninstallAll()
        install()

        val properties = argumentCaptor<Map<String, Any>>()
        verify(
            postHog,
        ).capture(eq("\$exception"), eq("dead-user"), properties.capture(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertEquals(true, properties.firstValue[com.posthog.PostHog.PREVIOUS_RUN_PERSON_PROCESSING_KEY])
    }

    @Test
    fun `queues no summary work on changes while low memory capture is off`() {
        config.errorTrackingConfig.captureLowMemoryKills = false
        val summaryExecutor = HeldExecutorService()
        val integration =
            PostHogNativeCrashIntegration(
                context,
                config,
                { DirectExecutorService() },
                { wallClockMs },
                { DirectExecutorService() },
                { true },
                { },
                { summaryExecutor },
            )
        installed.add(integration)
        integration.install(postHog)
        // forgetting the saved runs, once
        assertEquals(1, summaryExecutor.held.size)

        repeat(3) { integration.onChange() }

        assertEquals(1, summaryExecutor.held.size)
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
