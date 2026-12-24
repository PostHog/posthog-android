package com.posthog.android.errortracking

import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Process
import android.os.UserManager
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi
import com.posthog.PostHog
import com.posthog.PostHogEventName
import com.posthog.PostHogIntegration
import com.posthog.PostHogInterface
import com.posthog.android.PostHogAndroidConfig
import com.posthog.android.internal.errortracking.MemoryPressureMonitor
import com.posthog.android.internal.errortracking.NativeCrashClockOffsetStore
import com.posthog.android.internal.errortracking.NativeCrashEventCoercer
import com.posthog.android.internal.errortracking.NativeCrashOptOutIntervalStore
import com.posthog.android.internal.errortracking.NativeCrashWatermarkStore
import com.posthog.android.internal.errortracking.ProcessStateSummary
import com.posthog.android.internal.errortracking.RunIdentity
import com.posthog.android.internal.errortracking.RunIdentityStore
import com.posthog.android.internal.errortracking.TombstoneParser
import com.posthog.android.internal.getActivityManager
import com.posthog.internal.PostHogSessionManager
import com.posthog.internal.PostHogThreadFactory
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Date
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.withLock

/**
 * Captures native (NDK) crashes and low memory kills from previous runs of the app.
 *
 * A native signal (e.g. SIGSEGV) kills the process before any JVM handler
 * runs, so nothing can be captured in-process. Instead, on startup this
 * integration reads the crash records the OS kept via
 * [android.app.ActivityManager.getHistoricalProcessExitReasons], parses the
 * attached tombstone, and captures an `$exception` event with raw native stack
 * frames and the `$debug_images` needed for server-side symbolication against
 * uploaded `.so` debug symbols.
 *
 * Native crashes require Android 12 (API 31), where native crash records carry
 * a tombstone; enable with `errorTrackingConfig.captureNativeCrashes`. Low memory
 * kills require Android 11 (API 30) and a device that reports them; enable with
 * `errorTrackingConfig.captureLowMemoryKills`. Both also need exception autocapture enabled in the
 * project's error tracking settings. The integration is registered even
 * when capture is off, so opt-out intervals are recorded and records from those
 * intervals are never sent once capture is enabled.
 */
public class PostHogNativeCrashIntegration : PostHogIntegration {
    private val context: Context
    private val config: PostHogAndroidConfig
    private val executorFactory: () -> ExecutorService
    private val wallClockMs: () -> Long
    private val lowMemoryKillReportSupported: () -> Boolean

    // Read once, like the other setup options, so scanner ownership can't change under a running scan.
    private val captureLowMemoryKills: Boolean
    private val processStateSummaryWriter: (ByteArray) -> Unit

    // Not shut down by uninstall(), so a consent write queued just before it still lands.
    private val consentExecutor: Lazy<ExecutorService>

    // Summary and memory writes can block on Binder calls and preference commits, so they get their
    // own thread: an opt-out queued behind them could otherwise be lost if the process dies.
    private val summaryExecutor: Lazy<ExecutorService>
    private val optOutIntervalStore by lazy { NativeCrashOptOutIntervalStore(context, config.projectToken) }
    private val runIdentityStore by lazy { RunIdentityStore(context, config.projectToken) }
    private var executor: ExecutorService? = null
    private var postHog: PostHogInterface? = null
    private var timeChangedReceiver: BroadcastReceiver? = null
    private var memoryPressureMonitor: MemoryPressureMonitor? = null

    // Identifies this instance as the summary's owner without a static reference to it.
    private val processSummaryOwnerToken = Any()

    // Set when uninstall timed out while a write held processSummaryLock; that write gives up ownership.
    @Volatile
    private var summaryOwnershipAbandoned = false

    // Bumped when this instance stops owning the summary, so a write started before that does nothing.
    private val summaryGeneration = java.util.concurrent.atomic.AtomicInteger()

    // One per scanner installation, cancelled by uninstall before it interrupts that scanner. Checked with
    // the interrupt flag, which a blocking preference commit can clear. Per installation, so a scanner
    // that outlived uninstall stays cancelled after a reinstall starts a new one.
    @Volatile
    private var scanCancellation = AtomicBoolean(false)

    // Bumped when only the native scanner is released, so a native scan that outlived it stops even if
    // native capture is turned on again before it resumes.
    private val nativeScanGeneration = java.util.concurrent.atomic.AtomicInteger()

    // The token of the installation the scan running on this thread belongs to.
    private val currentScanCancellation = ThreadLocal<AtomicBoolean>()

    private fun isScanCancelled(): Boolean = currentScanCancellation.get()?.get() == true || Thread.currentThread().isInterrupted

    // Only touched on the summary executor's single thread.
    private var lastRunIdentity: RunIdentity? = null

    // The process-wide scanner guards this instance owns, so only the owner can
    // release them on uninstall. One per reason, so an instance capturing only
    // one reason does not stop another instance from capturing the other.
    @Volatile
    private var ownsNativeScanner = false

    @Volatile
    private var ownsLowMemoryScanner = false

    // Whether a scan of this ownership has sent low memory kills, rather than held them for an unknown setting.
    @Volatile
    private var lowMemoryKillsReported = false

    private val installedByThisInstance: Boolean
        get() = ownsNativeScanner || ownsLowMemoryScanner

    public constructor(context: Context, config: PostHogAndroidConfig) : this(
        context,
        config,
        { Executors.newSingleThreadExecutor(PostHogThreadFactory("PostHogNativeCrashThread")) },
        consentExecutorFactory = { idleExitingExecutor("PostHogNativeCrashConsentThread") },
        summaryExecutorFactory = { idleExitingExecutor("PostHogExitSummaryThread") },
    )

    internal constructor(
        context: Context,
        config: PostHogAndroidConfig,
        executorFactory: () -> ExecutorService,
        wallClockMs: () -> Long = System::currentTimeMillis,
        consentExecutorFactory: () -> ExecutorService = executorFactory,
        lowMemoryKillReportSupported: () -> Boolean = ::isLowMemoryKillReportSupported,
        processStateSummaryWriter: ((ByteArray) -> Unit)? = null,
        summaryExecutorFactory: () -> ExecutorService = consentExecutorFactory,
    ) {
        this.context = context
        this.config = config
        this.executorFactory = executorFactory
        this.wallClockMs = wallClockMs
        this.lowMemoryKillReportSupported = lowMemoryKillReportSupported
        this.captureLowMemoryKills = config.errorTrackingConfig.captureLowMemoryKills
        this.processStateSummaryWriter = processStateSummaryWriter ?: { summary ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                getActivityManager(context)?.setProcessStateSummary(summary)
            }
        }
        this.consentExecutor = lazy(consentExecutorFactory)
        this.summaryExecutor = lazy(summaryExecutorFactory)
    }

    internal companion object {
        // One scanner per reason per process: concurrent scanners would race the
        // watermark and capture the same records twice.
        private val nativeScannerInstalled = AtomicBoolean(false)
        private val lowMemoryScannerInstalled = AtomicBoolean(false)

        // Process-wide: set while an unread exit record from a run with this process's pid exists,
        // so that run's clock offset stays until a scan reads it.
        @Volatile
        private var pendingExitRecordForCurrentPid = false

        // Identifies this process in its exit record, so a later launch finds this run's identity.
        internal val currentRunId: String = UUID.randomUUID().toString()

        // Serializes summary writes from every instance, each on its own executor, with the
        // instance that last wrote one, so an old owner never clears a newer owner's summary.
        private val processSummaryLock = java.util.concurrent.locks.ReentrantLock()
        private var processSummaryOwner: Any? = null

        // Far above any tombstone the OS actually writes (KBs to low MBs), but
        // low enough that a single record cannot exhaust the heap.
        private const val MAX_TOMBSTONE_BYTES = 16 * 1024 * 1024

        private const val CONSENT_WRITE_TIMEOUT_SECONDS = 5L
        private const val SUMMARY_CLEAR_TIMEOUT_MS = 500L
        private const val EXCEPTION_STEPS_KEY = "\$exception_steps"

        private const val LOW_MEMORY_EXCEPTION_TYPE = "OutOfMemory"

        // Not the iOS text: Android kills on device-wide pressure, not a per-app limit, and the OS confirms the kill.
        private const val LOW_MEMORY_EXCEPTION_VALUE = "The app was terminated by the system because the device was low on memory"
        private const val LOW_MEMORY_EXCEPTION_SOURCE = "android.low_memory_kill"

        // the thread exits when idle, since nothing ever shuts this executor down
        private fun idleExitingExecutor(name: String): ExecutorService =
            ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, LinkedBlockingQueue(), PostHogThreadFactory(name))
                .apply { allowCoreThreadTimeOut(true) }

        // Without device support, low memory kills are recorded as REASON_SIGNALED and can't be told apart.
        private fun isLowMemoryKillReportSupported(): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && ActivityManager.isLowMemoryKillReportSupported()
    }

    // Returns null for a stream larger than [MAX_TOMBSTONE_BYTES]: oversized is
    // a deterministic property of the record, so it must take the
    // acknowledge-and-skip path rather than the abort-and-retry path.
    private fun readTombstone(stream: InputStream): ByteArray? {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read == -1) {
                return output.toByteArray()
            }
            total += read
            if (total > MAX_TOMBSTONE_BYTES) {
                config.logger.log("Skipping a tombstone larger than $MAX_TOMBSTONE_BYTES bytes.")
                return null
            }
            output.write(buffer, 0, read)
        }
    }

    override fun install(postHog: PostHogInterface) {
        this.postHog = postHog

        // install only runs while opted in, so any open opt-out interval has ended. Close it before
        // the early returns so consent history stays intact.
        val optInRecorded = recordConsent("opt-in") { close(it) }
        forgetRunIdentitiesIfUnused()

        if (!canRecordConsent()) {
            return
        }
        // Each reason has its own local setting, so one can already be running when remote config
        // later enables the other; each guard is acquired on its own.
        val wasInstalled = installedByThisInstance
        val acquiredNative = !ownsNativeScanner && isNativeCrashCaptureEnabled() && nativeScannerInstalled.compareAndSet(false, true)
        val acquiredLowMemory =
            !ownsLowMemoryScanner && isLowMemoryKillCaptureEnabled() && lowMemoryScannerInstalled.compareAndSet(false, true)
        if (acquiredNative) {
            ownsNativeScanner = true
        }
        if (acquiredLowMemory) {
            ownsLowMemoryScanner = true
            startMemoryPressureMonitor()
        }
        if (!acquiredNative && !acquiredLowMemory) {
            return
        }
        recordProcessStateSummary()

        if (wasInstalled) {
            // a single-thread executor, so this scan runs after the one already queued
            try {
                val cancellation = scanCancellation
                executor?.submit {
                    if (awaitConsentRecorded(optInRecorded)) {
                        scanSafely(postHog, cancellation)
                    }
                }
            } catch (e: Throwable) {
                config.logger.log("Exit record scan could not be scheduled: $e.")
            }
            return
        }

        try {
            // A fresh executor per acquisition, so a scan cancelled by
            // uninstall or a remote disable can be scheduled again later.
            val cancellation = AtomicBoolean(false)
            scanCancellation = cancellation
            val executor = executorFactory()
            this.executor = executor
            executor.submit {
                if (awaitConsentRecorded(optInRecorded)) {
                    scanSafely(postHog, cancellation)
                } else {
                    config.logger.log("Exit record scan skipped until the opt-in is recorded.")
                }
            }
            registerTimeChangedReceiver(executor)
        } catch (e: Throwable) {
            config.logger.log("Exit record scan could not be scheduled: $e.")
            releaseScanners()
        }
    }

    override fun uninstall() {
        // Stamps whenever config.optOut is set: optOut() sets it before uninstalling, and close() on an
        // already opted-out client re-stamps idempotently. Runs before the early return and the scanner wait.
        if (config.optOut) {
            recordOptedOutStart()
        }
        if (!installedByThisInstance) {
            return
        }
        timeChangedReceiver?.let {
            try {
                context.unregisterReceiver(it)
            } catch (e: Throwable) {
                config.logger.log("Unregistering the time change receiver failed: $e.")
            }
        }
        timeChangedReceiver = null
        // Stop the scanner before releasing the process-wide guard, so a new
        // install cannot start a second scanner while this one is still running.
        // Flagged before the interrupt: a preference commit can swallow the interrupt.
        scanCancellation.set(true)
        executor?.shutdownNow()
        try {
            executor?.awaitTermination(1, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        releaseScanners()
    }

    // Native capture alone was turned off, so low memory capture, its memory monitor and the run's saved
    // state keep going. The running scan checks native capture before each record, and the
    // previous scan finishes before the guard is released, so the next owner doesn't race it.
    private fun releaseNativeScannerOnly() {
        try {
            executor?.submit {}?.get(1, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Throwable) {
            config.logger.log("Waiting for the native crash scan failed: $e.")
        }
        nativeScanGeneration.incrementAndGet()
        ownsNativeScanner = false
        nativeScannerInstalled.set(false)
    }

    private fun releaseScanners() {
        val ownedLowMemory = ownsLowMemoryScanner
        if (ownsNativeScanner) {
            ownsNativeScanner = false
            nativeScannerInstalled.set(false)
        }
        if (ownedLowMemory) {
            ownsLowMemoryScanner = false
            lowMemoryKillsReported = false
            stopMemoryPressureMonitor()
            // Writes queued or running before this point must not publish an identity after it.
            summaryGeneration.incrementAndGet()
            // Waited for briefly before the guard is released, so another owner's first write lands after
            // the clear, and the host app can take the summary back once uninstall returns.
            awaitSummaryWrite(recordProcessStateSummary())
            lowMemoryScannerInstalled.set(false)
        }
    }

    private fun startMemoryPressureMonitor() {
        try {
            val monitor =
                // the SDK clock, the same time base the kill's timestamp is shifted onto
                MemoryPressureMonitor(context, now = { config.dateProvider.currentDate() }, onChange = { sample ->
                    // Bound to this installation: uninstall bumps the generation, and a callback already being
                    // dispatched must not save a sample after uninstall forgot the run.
                    val generation = summaryGeneration.get()
                    try {
                        // off the main thread, where memory callbacks arrive; a single thread keeps the order
                        summaryExecutor.value.submit {
                            try {
                                if (generation != summaryGeneration.get()) {
                                    return@submit
                                }
                                val memory = sample()
                                processSummaryLock.withLock {
                                    if (generation == summaryGeneration.get()) {
                                        runIdentityStore.recordMemory(currentRunId, memory)
                                    }
                                }
                            } catch (e: Throwable) {
                                config.logger.log("Recording the memory pressure failed: $e.")
                            }
                        }
                    } catch (e: Throwable) {
                        config.logger.log("Recording the memory pressure failed: $e.")
                    }
                })
            monitor.start()
            memoryPressureMonitor = monitor
        } catch (e: Throwable) {
            config.logger.log("Starting the memory pressure monitor failed: $e.")
        }
    }

    private fun stopMemoryPressureMonitor() {
        try {
            memoryPressureMonitor?.stop()
        } catch (e: Throwable) {
            config.logger.log("Stopping the memory pressure monitor failed: $e.")
        }
        memoryPressureMonitor = null
    }

    private fun awaitSummaryWrite(write: Future<*>?) {
        val completed =
            try {
                // short: uninstall can run on the main thread
                write?.get(SUMMARY_CLEAR_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                true
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            } catch (e: Throwable) {
                config.logger.log("Clearing the process state summary failed: $e.")
                false
            }
        if (!completed) {
            // A late clear could erase a summary the host app writes after uninstall. Giving up ownership
            // makes it a no-op. The summary may still name this run, so its saved identity is forgotten
            // once the executor gets to it, which only touches this SDK's own storage.
            write?.cancel(false)
            forgetRunIdentityLater()
            // Never blocks: a write that is still running holds the lock, and uninstall can be on the main
            // thread. That write gives up ownership when it finishes; the second try covers it finishing
            // between the two steps.
            summaryOwnershipAbandoned = true
            if (processSummaryLock.tryLock()) {
                try {
                    releaseAbandonedSummaryOwnership()
                } finally {
                    processSummaryLock.unlock()
                }
            }
        }
    }

    // Queued behind whatever stalled the summary executor. Skipped if another instance of this process has
    // since taken over the summary: the run id is process-wide, so the identity would be that owner's.
    private fun forgetRunIdentityLater() {
        try {
            summaryExecutor.value.submit {
                processSummaryLock.withLock {
                    if (processSummaryOwner == null || processSummaryOwner === processSummaryOwnerToken) {
                        lastRunIdentity = null
                        runCatching { runIdentityStore.forget(currentRunId) }
                    }
                }
            }
        } catch (e: Throwable) {
            config.logger.log("Forgetting the run identity failed: $e.")
        }
    }

    // Integrations are not installed on an opted-out launch, so setup reports it here instead.
    internal fun recordOptedOutStart() {
        recordConsent("opt-out") { open(it) }
        forgetRunIdentitiesIfUnused()
    }

    // The exit history spans every process, but the scanner guard and native crash preferences are
    // process-local. The default process acts for all of them; compare the manifest-resolved name,
    // since android:process on <application> renames it.
    @RequiresApi(Build.VERSION_CODES.P)
    private fun isMainProcess(): Boolean {
        val mainProcessName = context.applicationInfo.processName ?: context.packageName
        return Application.getProcessName() == mainProcessName
    }

    // consent state only matters where a scan can happen
    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.R)
    private fun canRecordConsent(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && isMainProcess() && isUserUnlocked()

    // Stamped on the caller thread so the bound is the consent change itself; I/O runs on the consent
    // executor. Runs from setup()/with() on the host thread, so the system-service probes are caught too.
    // The task rethrows so the Future fails and awaitConsentRecorded sees the unrecorded change.
    private fun recordConsent(
        change: String,
        write: NativeCrashOptOutIntervalStore.(nowMs: Long) -> Unit,
    ): Future<*>? {
        val fail = { e: Throwable -> config.logger.log("Recording the $change failed: $e.") }
        return runCatching {
            if (!canRecordConsent()) {
                return@runCatching null
            }
            val nowMs = wallClockMs()
            consentExecutor.value.submit {
                try {
                    optOutIntervalStore.write(nowMs)
                } catch (e: Throwable) {
                    fail(e)
                    throw e
                }
            }
        }.getOrElse {
            fail(it)
            null
        }
    }

    // The scan must see the interval the opt-in closed, or it would drop consented crashes
    // recorded after it. An unconfirmed close skips this scan; the watermark stays put, so the
    // next launch retries.
    private fun awaitConsentRecorded(recorded: Future<*>?): Boolean {
        if (recorded == null) {
            return false
        }
        return try {
            recorded.get(CONSENT_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            true
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (e: Throwable) {
            config.logger.log("Waiting for the opt-in to be recorded failed: $e.")
            false
        }
    }

    // While the device is locked (Direct Boot) the native crash preferences
    // are unreadable.
    @RequiresApi(Build.VERSION_CODES.N)
    private fun isUserUnlocked(): Boolean {
        val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager
        return userManager?.isUserUnlocked != false
    }

    override fun onRemoteConfig(loaded: Boolean) {
        // Only react to a live config; a failed attempt applies no fresh values.
        if (!loaded) {
            return
        }
        if (ownsNativeScanner && !isNativeCrashCaptureEnabled()) {
            if (ownsLowMemoryScanner) {
                releaseNativeScannerOnly()
            } else {
                // Stops the in-flight scan before the native guard is released.
                uninstall()
            }
        }
        val heldLowMemoryKills = ownsLowMemoryScanner && !lowMemoryKillsReported && isLowMemoryKillReportingEnabled()
        if (isNativeCrashCaptureEnabled() || isLowMemoryKillCaptureEnabled()) {
            postHog?.let { install(it) }
        } else {
            // A live kill switch also aborts an in-flight scan; a later
            // re-enable schedules a fresh scanner.
            uninstall()
        }
        forgetRunIdentitiesIfUnused()
        // The kills the first scan held while the project's setting was unknown.
        if (heldLowMemoryKills) {
            scheduleScan()
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun scheduleScan() {
        val postHog = postHog ?: return
        try {
            val cancellation = scanCancellation
            // a single-thread executor, so this runs after any scan already queued
            executor?.submit { scanSafely(postHog, cancellation) }
        } catch (e: Throwable) {
            config.logger.log("Exit record scan could not be scheduled: $e.")
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun scanSafely(
        postHog: PostHogInterface,
        cancellation: AtomicBoolean,
    ) {
        currentScanCancellation.set(cancellation)
        try {
            if (!isScanCancelled()) {
                scan(postHog)
            }
        } catch (e: Throwable) {
            config.logger.log("Exit record scan failed: $e.")
        } finally {
            currentScanCancellation.remove()
        }
    }

    // The wall clock can change while the app runs (the user sets it, or automatic
    // time corrects it), so the run's recorded offset is refreshed each time it does.
    private fun registerTimeChangedReceiver(executor: ExecutorService) {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context,
                    intent: Intent,
                ) {
                    try {
                        // off the main thread: the date provider may do a Binder IPC
                        executor.submit { recordCurrentClockOffset() }
                    } catch (e: Throwable) {
                        config.logger.log("Recording the clock offset failed: $e.")
                    }
                }
            }
        val filter = IntentFilter(Intent.ACTION_TIME_CHANGED)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
            timeChangedReceiver = receiver
        } catch (e: Throwable) {
            config.logger.log("Registering the time change receiver failed: $e.")
        }
    }

    // Exit records carry wall-clock time, but the batch's sent_at comes from config.dateProvider,
    // which is network-corrected on API 33+. Ingestion shifts each event by timestamp - sent_at,
    // so each crash is moved onto the provider's clock with the offset of the run it crashed in.
    private fun currentClockOffsetMs(): Long = config.dateProvider.currentTimeMillis() - wallClockMs()

    private fun recordCurrentClockOffset() {
        if (pendingExitRecordForCurrentPid) {
            return
        }
        try {
            NativeCrashClockOffsetStore(context).record(Process.myPid(), currentClockOffsetMs())
        } catch (e: Throwable) {
            config.logger.log("Recording the clock offset failed: $e.")
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun scan(postHog: PostHogInterface) {
        val currentClockOffsetMs = currentClockOffsetMs()
        try {
            scanExitRecords(postHog, NativeCrashClockOffsetStore(context), currentClockOffsetMs)
        } finally {
            // after the scan: a pid reused from a crashed run must not overwrite that run's offset first
            try {
                updatePendingExitRecordForCurrentPid()
            } catch (e: Throwable) {
                config.logger.log("Reading the exit history failed: $e.")
            }
            recordCurrentClockOffset()
        }
    }

    // Exit records not acknowledged yet from a run with this pid, whose clock offset a later scan needs.
    @RequiresApi(Build.VERSION_CODES.R)
    private fun updatePendingExitRecordForCurrentPid() {
        val activityManager = getActivityManager(context) ?: return
        val nativeWatermark = NativeCrashWatermarkStore(context).get()
        // an uninitialized low memory watermark skips every existing record, so none are pending
        val lowMemoryWatermark = NativeCrashWatermarkStore(context, NativeCrashWatermarkStore.LOW_MEMORY_KILL_KEY).getOrNull()
        val pid = Process.myPid()
        pendingExitRecordForCurrentPid =
            activityManager.getHistoricalProcessExitReasons(context.packageName, 0, 0).any {
                it.pid == pid &&
                    when (it.reason) {
                        ApplicationExitInfo.REASON_CRASH_NATIVE -> it.timestamp > nativeWatermark
                        ApplicationExitInfo.REASON_LOW_MEMORY -> lowMemoryWatermark != null && it.timestamp > lowMemoryWatermark
                        else -> false
                    }
            }
    }

    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.S)
    private fun isNativeCrashCaptureEnabled(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            config.errorTrackingConfig.captureNativeCrashes &&
            config.remoteConfigHolder?.isNativeCrashCaptureEnabled() == true

    private fun lowMemoryKillProjectSetting(): Boolean? = config.remoteConfigHolder?.autocaptureExceptionsSetting()

    // Whether this run is recorded (summary, identity, memory). Also while the project's setting is still
    // unknown, like on a first launch before any config, so a kill of this run can be sent once it's on.
    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.R)
    private fun isLowMemoryKillCaptureEnabled(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            captureLowMemoryKills &&
            lowMemoryKillProjectSetting() != false &&
            lowMemoryKillReportSupported()

    // Whether recorded kills are sent: only once the project's setting is known to be on.
    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.R)
    private fun isLowMemoryKillReportingEnabled(): Boolean = isLowMemoryKillCaptureEnabled() && lowMemoryKillProjectSetting() == true

    // Saved runs hold distinct ids. With the option off, or the project's setting known to be off, nothing will
    // report their exits, so they go. Exits of runs forgotten here then resolve to no user and are dropped.
    private fun forgetRunIdentitiesIfUnused() {
        if (captureLowMemoryKills && lowMemoryKillProjectSetting() != false) {
            return
        }
        try {
            if (!canRecordConsent()) {
                return
            }
            // after any summary write queued before it, so a write already in flight can't save a run again
            summaryExecutor.value.submit {
                try {
                    processSummaryLock.withLock { runIdentityStore.clear() }
                } catch (e: Throwable) {
                    config.logger.log("Forgetting the saved runs failed: $e.")
                }
            }
        } catch (e: Throwable) {
            config.logger.log("Forgetting the saved runs failed: $e.")
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun scanExitRecords(
        postHog: PostHogInterface,
        clockOffsets: NativeCrashClockOffsetStore,
        currentClockOffsetMs: Long,
    ) {
        // Read before the watermarks: a reason acquired after this point gets its own queued scan,
        // which reads the watermark the previous owner left.
        val nativeGeneration = nativeScanGeneration.get()
        val scanNative = ownsNativeScanner
        val scanLowMemory = ownsLowMemoryScanner
        val activityManager = getActivityManager(context) ?: return
        val nativeWatermarkStore = NativeCrashWatermarkStore(context)
        val lowMemoryWatermarkStore = NativeCrashWatermarkStore(context, NativeCrashWatermarkStore.LOW_MEMORY_KILL_KEY)

        // maxNum 0 returns every retained record. A positive cap is applied
        // before the reason filter, so enough newer non-crash exits would
        // starve an older record of a captured reason out of every scan.
        val exitInfos = activityManager.getHistoricalProcessExitReasons(context.packageName, 0, 0)

        // Each reason keeps its own watermark, so a reason enabled later still sees records that an
        // already-enabled reason acknowledged.
        val nativeWatermark = nativeWatermarkStore.get()
        // Opt-out history for low memory kills only starts with this SDK version, and earlier versions
        // pruned intervals below the native watermark, so records from before the first scan are skipped.
        val lowMemoryWatermark =
            if (scanLowMemory && isLowMemoryKillCaptureEnabled()) {
                // Starts at the newest retained low memory record, not the wall clock: a clock that is ahead
                // now and corrected later would otherwise hide every later kill. With none retained it starts
                // at 0, since nothing older exists to skip.
                lowMemoryWatermarkStore.getOrInitialize(
                    exitInfos.filter { it.reason == ApplicationExitInfo.REASON_LOW_MEMORY }.maxOfOrNull { it.timestamp } ?: 0L,
                )
            } else {
                lowMemoryWatermarkStore.getOrNull()
            }

        // Intervals are pruned only below every watermark, including a disabled reason's, so a
        // reason enabled later cannot send a record from an opt-out interval pruned in the meantime.
        // A never-initialized low memory watermark is left out: its first scan skips everything older.
        optOutIntervalStore.prune(minOf(nativeWatermark, lowMemoryWatermark ?: nativeWatermark))

        if (scanNative && ownsNativeScanner && nativeGeneration == nativeScanGeneration.get() && isNativeCrashCaptureEnabled()) {
            val crashes =
                exitInfos
                    .filter { it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE && it.timestamp > nativeWatermark }
                    // oldest first, so events arrive in crash order
                    .sortedBy { it.timestamp }
            scanNativeCrashes(postHog, crashes, nativeWatermarkStore, clockOffsets, currentClockOffsetMs) {
                nativeGeneration == nativeScanGeneration.get() && isNativeCrashCaptureEnabled()
            }
        }

        // uninstall interrupts the scanner
        if (isScanCancelled()) {
            return
        }

        if (scanLowMemory && ownsLowMemoryScanner && isLowMemoryKillReportingEnabled()) {
            lowMemoryKillsReported = true
            val kills =
                exitInfos
                    .filter { it.reason == ApplicationExitInfo.REASON_LOW_MEMORY && it.timestamp > (lowMemoryWatermark ?: Long.MAX_VALUE) }
                    .sortedBy { it.timestamp }
            scanLowMemoryKills(postHog, kills, lowMemoryWatermarkStore, clockOffsets, currentClockOffsetMs)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun scanNativeCrashes(
        postHog: PostHogInterface,
        crashes: List<ApplicationExitInfo>,
        watermarkStore: NativeCrashWatermarkStore,
        clockOffsets: NativeCrashClockOffsetStore,
        currentClockOffsetMs: Long,
        stillOwned: () -> Boolean,
    ) {
        if (crashes.isEmpty()) {
            return
        }

        val optOutIntervals = optOutIntervalStore.intervals(wallClockMs())

        val parser = TombstoneParser()
        val applicationInfo = context.applicationInfo
        val coercer =
            NativeCrashEventCoercer(
                inAppPathPrefixes =
                    listOfNotNull(
                        applicationInfo.nativeLibraryDir,
                        applicationInfo.sourceDir,
                        applicationInfo.dataDir,
                    ) + (applicationInfo.splitSourceDirs?.toList() ?: emptyList()),
            )
        var captured = 0
        var droppedOptedOut = 0

        for ((index, exitInfo) in crashes.withIndex()) {
            // uninstall interrupts the scanner and the kill switch can turn capture off mid-scan;
            // stop before capturing or acknowledging more records
            if (isScanCancelled() || !stillOwned()) {
                return
            }

            // A crash recorded without consent is acknowledged and skipped, so
            // it is never sent once the user opts back in.
            val properties =
                if (optOutIntervals.any { exitInfo.timestamp in it }) {
                    config.logger.log("Skipping a native crash recorded while opted out.")
                    droppedOptedOut++
                    null
                } else {
                    // Reading the trace can fail transiently (I/O), so abort without
                    // acknowledging and retry on the next launch. A tombstone that
                    // read fully but does not parse, or that exceeds the size cap, is
                    // deterministic: acknowledge and skip it, because retrying forever
                    // would hold the watermark below it and block every newer crash
                    // behind it.
                    val tombstoneBytes =
                        try {
                            exitInfo.traceInputStream?.use { stream -> readTombstone(stream) }
                        } catch (e: Throwable) {
                            config.logger.log("Reading a tombstone failed, retrying on the next launch: $e.")
                            return
                        }

                    try {
                        tombstoneBytes?.let { coercer.toPostHogProperties(parser.parse(it)) }
                    } catch (e: Throwable) {
                        config.logger.log("Skipping a tombstone that could not be parsed: $e.")
                        null
                    }
                }

            if (properties != null) {
                // the identity lookup can block, so the gate is checked again right before capture
                if (!captureExitRecord(
                        postHog,
                        exitInfo,
                        properties,
                        clockOffsets,
                        currentClockOffsetMs,
                    ) { stillOwned() }
                ) {
                    return
                }
                captured++
            }

            acknowledge(crashes, index, watermarkStore)
        }

        config.logger.log(
            "Captured $captured native crash record(s) from previous runs" +
                " ($droppedOptedOut record(s) dropped as recorded while opted out," +
                " ${crashes.size - captured - droppedOptedOut} record(s) skipped without a readable tombstone).",
        )
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun scanLowMemoryKills(
        postHog: PostHogInterface,
        kills: List<ApplicationExitInfo>,
        watermarkStore: NativeCrashWatermarkStore,
        clockOffsets: NativeCrashClockOffsetStore,
        currentClockOffsetMs: Long,
    ) {
        if (kills.isEmpty()) {
            return
        }

        val optOutIntervals = optOutIntervalStore.intervals(wallClockMs())
        var captured = 0
        var droppedOptedOut = 0

        for ((index, exitInfo) in kills.withIndex()) {
            if (isScanCancelled()) {
                return
            }

            when {
                optOutIntervals.any { exitInfo.timestamp in it } -> {
                    config.logger.log("Skipping a low memory kill recorded while opted out.")
                    droppedOptedOut++
                }
                // Killing a cached or background process is how Android reclaims memory, not an app failure.
                exitInfo.importance > RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE -> Unit
                else -> {
                    if (!captureExitRecord(
                            postHog,
                            exitInfo,
                            lowMemoryKillProperties(exitInfo),
                            clockOffsets,
                            currentClockOffsetMs,
                        ) { isLowMemoryKillReportingEnabled() }
                    ) {
                        return
                    }
                    captured++
                }
            }

            acknowledge(kills, index, watermarkStore)
        }

        config.logger.log(
            "Captured $captured low memory kill record(s) from previous runs" +
                " ($droppedOptedOut record(s) dropped as recorded while opted out," +
                " ${kills.size - captured - droppedOptedOut} record(s) skipped from the background or without a saved identity).",
        )
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun lowMemoryKillProperties(exitInfo: ApplicationExitInfo): MutableMap<String, Any> {
        val exception =
            mapOf(
                "type" to LOW_MEMORY_EXCEPTION_TYPE,
                "value" to LOW_MEMORY_EXCEPTION_VALUE,
                "mechanism" to
                    mapOf(
                        "type" to "memory_exception",
                        "handled" to false,
                        // the SDK builds this exception from an exit record; there is no exception object or stack
                        "synthetic" to true,
                        "exception_id" to 0,
                    ),
            )
        val properties =
            mutableMapOf<String, Any>(
                "\$exception_list" to listOf(exception),
                "\$exception_level" to "fatal",
                "\$exception_source" to LOW_MEMORY_EXCEPTION_SOURCE,
                "\$app_exit_importance" to exitInfo.importance,
            )
        // 0 means the OS did not sample it; the OS reports kB, sent in bytes like the other memory properties
        if (exitInfo.pss > 0) {
            properties["\$app_exit_pss_bytes"] = exitInfo.pss * 1024
        }
        if (exitInfo.rss > 0) {
            properties["\$app_exit_rss_bytes"] = exitInfo.rss * 1024
        }
        exitInfo.description?.takeIf { it.isNotBlank() }?.let { properties["\$app_exit_description"] = it }
        return properties
    }

    // Returns false without capturing when the scan was cancelled or [stillEnabled] turned false. A low
    // memory kill whose run left no identity is skipped and returns true, so it is acknowledged, not retried.
    @RequiresApi(Build.VERSION_CODES.R)
    private fun captureExitRecord(
        postHog: PostHogInterface,
        exitInfo: ApplicationExitInfo,
        properties: MutableMap<String, Any>,
        clockOffsets: NativeCrashClockOffsetStore,
        currentClockOffsetMs: Long,
        stillEnabled: () -> Boolean,
    ): Boolean {
        // The dead run's identity, so the event joins its user and, if one was active, session and replay
        // instead of the current ones. The session is only restored together with its user.
        val runId =
            ProcessStateSummary.decode(exitInfo.processStateSummary)
                ?.takeIf { it.projectHash == ProcessStateSummary.projectHash(config.projectToken) }
                ?.runId
        val identity = runId?.let { runIdentityStore.identityFor(it) }
        val distinctId = identity?.distinctId
        val isLowMemoryKill = exitInfo.reason == ApplicationExitInfo.REASON_LOW_MEMORY
        val memory = if (isLowMemoryKill && identity != null) runIdentityStore.memoryFor(runId) else null
        val timestamp = Date(exitInfo.timestamp + (clockOffsets.offsetFor(exitInfo.pid) ?: currentClockOffsetMs))
        // After every lookup that can block, before anything is captured or acknowledged: uninstall or the
        // kill switch may have landed meanwhile.
        if (isScanCancelled() || !stillEnabled()) {
            return false
        }
        if (distinctId == null && isLowMemoryKill) {
            // Like the iOS SDK: a run that saved no identity gives no sign it was this project's or that
            // the user consented, and sending it as the current user would attribute it to the wrong person.
            // Native crashes keep the current identity: their capture does not depend on the saved session,
            // which is only written while captureLowMemoryKills is on.
            config.logger.log("Skipping a low memory kill whose run saved no identity.")
            return true
        }
        if (identity != null) {
            identity.sessionId?.let { properties["\$session_id"] = it }
            memory?.let { properties.putAll(it) }
            // The dead run's event gets none of the current run's registered properties, groups, flags or screen.
            properties[PostHog.PREVIOUS_RUN_EVENT_KEY] = true
            identity.personProcessing?.let { properties[PostHog.PREVIOUS_RUN_PERSON_PROCESSING_KEY] = it }
        }
        // The current run's exception steps describe this run, not the one that died, and the dead run's
        // steps are not saved yet. Present but empty, so capture() does not attach the live buffer.
        properties[EXCEPTION_STEPS_KEY] = emptyList<Any>()
        postHog.capture(
            PostHogEventName.EXCEPTION.event,
            distinctId = distinctId,
            properties = properties,
            timestamp = timestamp,
        )
        return true
    }

    // Advance only after capture returned, and only past the last record of
    // each distinct timestamp: at-least-once. Losing a crash to an
    // unacknowledged queue is worse than a rare duplicate from dying between
    // the capture and this synchronous write, and sibling processes can die in
    // the same millisecond, so advancing on the first record of a tie would
    // orphan the rest if the scan dies mid-group.
    @RequiresApi(Build.VERSION_CODES.R)
    private fun acknowledge(
        records: List<ApplicationExitInfo>,
        index: Int,
        watermarkStore: NativeCrashWatermarkStore,
    ) {
        val timestamp = records[index].timestamp
        if (index == records.lastIndex || records[index + 1].timestamp != timestamp) {
            watermarkStore.advance(timestamp)
        }
    }

    override fun onChange() {
        recordProcessStateSummary()
    }

    private fun isProcessSummaryEnabled(): Boolean = ownsLowMemoryScanner && isLowMemoryKillCaptureEnabled()

    // Stores this run's id in its exit record, once per ownership, and the run's current user and session
    // in private storage on every change, read back by a later launch's scan. Only the default process
    // records them, as SharedPreferences are not safe to write from several processes.
    private fun recordProcessStateSummary(): Future<*>? {
        // Read once at setup, so with it off there is never a summary to write or clear.
        if (!captureLowMemoryKills || !canRecordConsent()) {
            return null
        }
        // Android keeps a single summary per process, shared with the host app, so it is only claimed
        // by the instance scanning low memory kills, while that capture is on. Releasing it clears what
        // the SDK wrote.
        val postHog = postHog ?: return null
        return try {
            val generation = summaryGeneration.get()
            // off the caller thread: setProcessStateSummary is a Binder IPC
            summaryExecutor.value.submit {
                try {
                    // re-checked here, so a write queued before a disable cannot publish after it
                    val enabled = isProcessSummaryEnabled()
                    val sessionId = if (enabled) PostHogSessionManager.peekSessionId()?.toString() else null
                    val distinctId = if (enabled) postHog.distinctId().takeIf { it.isNotBlank() } else null
                    val personProcessing = if (enabled) postHog.hasPersonProcessingForInternalUse() else null
                    // A reset between the two reads could pair one user's session with another user. The
                    // reset queues its own write, which stores the consistent pair. A clear needs no identity.
                    if (enabled && PostHogSessionManager.peekSessionId()?.toString() != sessionId) {
                        return@submit
                    }
                    processSummaryLock.withLock {
                        try {
                            // A write queued before uninstall stopped owning the summary is obsolete: the clear
                            // queued by uninstall comes after it and does the cleanup.
                            val isStale = { generation != summaryGeneration.get() || (enabled && summaryOwnershipAbandoned) }
                            // A clear or recovery write after uninstall gave up waiting must not touch the summary,
                            // which the host may have written since.
                            val isAbandoned = { summaryOwnershipAbandoned || generation != summaryGeneration.get() }
                            if (!isStale()) {
                                val identity = distinctId?.let { RunIdentity(it, sessionId, personProcessing) }
                                writeProcessSummaryLocked(enabled && isProcessSummaryEnabled(), identity, isStale, isAbandoned)
                            }
                        } finally {
                            releaseAbandonedSummaryOwnership()
                        }
                    }
                } catch (e: Throwable) {
                    config.logger.log("Recording the process state summary failed: $e.")
                }
            }
        } catch (e: Throwable) {
            config.logger.log("Recording the process state summary failed: $e.")
            null
        }
    }

    // Caller holds processSummaryLock.
    private fun releaseAbandonedSummaryOwnership() {
        if (summaryOwnershipAbandoned) {
            summaryOwnershipAbandoned = false
            if (processSummaryOwner === processSummaryOwnerToken) {
                processSummaryOwner = null
            }
        }
    }

    // The summary may still name this run, whose saved identity would then claim a later exit. Caller
    // holds processSummaryLock.
    private fun abandonPublishedIdentity(isAbandoned: () -> Boolean) {
        lastRunIdentity = null
        if (processSummaryOwner !== processSummaryOwnerToken) {
            return
        }
        processSummaryOwner = null
        // Forgetting the run works even if the summary cannot be cleared: it then resolves to no user.
        runCatching { runIdentityStore.forget(currentRunId) }
        // not after uninstall gave the summary back to the host
        if (!isAbandoned()) {
            runCatching { processStateSummaryWriter(ByteArray(0)) }
        }
    }

    // Caller holds processSummaryLock.
    private fun writeProcessSummaryLocked(
        enabled: Boolean,
        identity: RunIdentity?,
        isStale: () -> Boolean,
        isAbandoned: () -> Boolean,
    ) {
        val owner = processSummaryOwner === processSummaryOwnerToken
        if (!enabled) {
            // Released: clear what this instance wrote, if anything. Another instance may own it now.
            lastRunIdentity = null
            if (!owner) {
                return
            }
            try {
                runIdentityStore.forget(currentRunId)
                // the commit above can block past an uninstall that has since given the summary back to the host
                if (!isAbandoned()) {
                    processStateSummaryWriter(ByteArray(0))
                }
                processSummaryOwner = null
            } catch (e: Throwable) {
                abandonPublishedIdentity(isAbandoned)
                throw e
            }
            return
        }
        if (identity == lastRunIdentity && owner) {
            return
        }
        try {
            // The run's identity first, so the summary on record always resolves. Without a user, the run
            // is forgotten so its exit is dropped; the summary can stay, it then resolves to no one.
            if (identity == null) {
                runIdentityStore.forget(currentRunId)
            } else {
                runIdentityStore.record(currentRunId, identity)
            }
            // The commit above can block past an uninstall that has since let the host take the summary back.
            // The summary may still name this run, so the identity just saved is forgotten again; the host's
            // summary is left alone.
            if (isStale()) {
                lastRunIdentity = null
                runCatching { runIdentityStore.forget(currentRunId) }
                return
            }
            if (!owner) {
                // the run id never changes, so the summary is only written when this instance takes it over
                processStateSummaryWriter(ProcessStateSummary(ProcessStateSummary.projectHash(config.projectToken), currentRunId).encode())
                processSummaryOwner = processSummaryOwnerToken
            }
        } catch (e: Throwable) {
            abandonPublishedIdentity(isAbandoned)
            throw e
        }
        lastRunIdentity = identity
    }
}
