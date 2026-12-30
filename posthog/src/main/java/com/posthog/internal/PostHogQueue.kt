package com.posthog.internal

import com.posthog.PostHogConfig
import com.posthog.PostHogEvent
import com.posthog.PostHogInternal
import com.posthog.PostHogVisibleForTesting
import com.posthog.internal.replay.notifyLeftMemory
import java.io.File
import java.io.IOException
import java.util.Date
import java.util.Timer
import java.util.TimerTask
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.schedule
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong

/**
 * Generic file-backed queue. One implementation, multiple instances —
 * events, replay snapshots, and future endpoints (logs) each get their
 * own instance with their own [EndpointSpec] and dispatch executor.
 */
@PostHogInternal
public class PostHogQueue<Record>(
    private val config: PostHogConfig,
    private val spec: EndpointSpec<Record>,
    private val executor: ExecutorService,
) : PostHogQueueInterface<Record> {
    private val deque: ArrayDeque<File> = ArrayDeque()
    private val dequeLock = Any()

    // The files of the last request that failed or came back with records to retry. The next flush
    // resends exactly these, so the request keeps its id and counts the attempt. Guarded by dequeLock.
    private var retryFiles: List<File> = emptyList()

    // Total size of the files in the deque, kept only for byte-limited endpoints. Guarded by dequeLock.
    private val trackBytes = spec.maxBatchBytes != null || spec.maxQueueBytes != null
    private var queuedBytes = 0L

    // The size each file was counted with, so a file deleted from the cache dir is still subtracted in full.
    private val fileBytes = HashMap<File, Long>()

    // Records added by addMeasured and not yet taken by the executor to be written to disk, oldest
    // first, with their sizes. Guarded by pendingLock.
    private val pendingLock = Any()
    private val pending: ArrayDeque<Pair<Record, Long>> = ArrayDeque()
    private var pendingBytes = 0L

    // Executor tasks queued to write pending records, never more than pending holds. Guarded by pendingLock.
    private var pendingTasks = 0
    private val timerLock = Any()

    @PostHogVisibleForTesting
    internal var pausedUntil: Date? = null
        private set
    private var retryCount = 0

    // The Retry-After of the last 2xx that kept some records for retry; read by executeWithRetry.
    private var partialRetryAfterSeconds: Int? = null
    private val batchLimits =
        BatchLimits(cap = spec.initialCap(config).coerceAtLeast(1), flushAt = spec.initialFlushAt(config).coerceAtLeast(1))
    private val initialRetryDelaySeconds = 1
    private val maxRetryDelaySeconds = 30

    // Largest fraction a retry wait moves either way, so devices refused together don't all come back
    // at the same moment.
    private val retryJitter = 0.25

    /**
     * Source of the backoff jitter: a uniform value in `[0, 1)`. Tests replace it for fixed delays.
     */
    @Volatile
    internal var jitterUnit: () -> Double = { ThreadLocalRandom.current().nextDouble() }

    @Volatile
    private var timer: Timer? = null

    @Volatile
    private var timerTask: TimerTask? = null

    private var isFlushing = AtomicBoolean(false)

    @Volatile
    private var cachedRecordsLoaded = false

    private var dirCreated = false

    private val delay: Long get() = (spec.flushIntervalSeconds(config) * 1000).toLong()

    override val size: Int
        get() = synchronized(dequeLock) { deque.size }

    override val backedUpSize: Int?
        get() = size.takeIf { it > 0 && it >= batchLimits.flushAt }

    public val queueDirectory: File?
        get() = spec.storagePrefix?.let { File(it, config.projectToken) }

    private fun addRecordSync(record: Record): Boolean {
        spec.storagePrefix?.let {
            val dir = File(it, config.projectToken)

            if (!dirCreated) {
                dir.mkdirs()
                dirCreated = true
            }

            val file = File(dir, "${UUID.randomUUID()}.event")
            synchronized(dequeLock) {
                deque.add(file)
            }

            try {
                val os = config.encryption?.encrypt(file.outputStream()) ?: file.outputStream()
                os.use { theOutputStream ->
                    spec.encode(record, theOutputStream)
                }
                if (trackBytes) {
                    val size = file.length()
                    synchronized(dequeLock) {
                        countBytes(file, size)
                    }
                }
                return true
            } catch (e: Throwable) {
                config.logger.log("${spec.describe(record)}: ${file.name} failed to parse: $e.")

                // if for some reason the file failed to serialize, lets delete it
                synchronized(dequeLock) {
                    deque.remove(file)
                }
                file.deleteSafely(config)
            }

            return false
        }

        // if there's no storagePrefix, we assume it failed
        return true
    }

    /** Removes [files] from the deque and subtracts the size they were counted with. */
    private fun removeFromDeque(files: Collection<File>) {
        synchronized(dequeLock) {
            deque.removeAll(files)
            files.forEach { uncountBytes(it) }
        }
    }

    // Must hold dequeLock.
    private fun countBytes(
        file: File,
        size: Long,
    ) {
        if (!trackBytes) return
        fileBytes[file] = size
        queuedBytes += size
    }

    // Must hold dequeLock.
    private fun uncountBytes(file: File) {
        queuedBytes -= fileBytes.remove(file) ?: 0L
    }

    // Must hold dequeLock.
    private fun resetBytes() {
        fileBytes.clear()
        queuedBytes = 0
    }

    private fun removeRecordSync() {
        if (deque.size > spec.maxQueueSize(config).coerceAtLeast(1)) {
            try {
                val first: File
                synchronized(dequeLock) {
                    first = deque.removeFirst()
                    uncountBytes(first)
                }
                first.deleteSafely(config)
                config.logger.log("Queue is full, the oldest ${spec.recordsLabel} ${first.name} is dropped.")
            } catch (ignored: NoSuchElementException) {
            }
        }
        val maxQueueBytes = spec.maxQueueBytes ?: return
        val evicted = mutableListOf<File>()
        synchronized(dequeLock) {
            // The newest record is always kept, even when it's over the limit on its own.
            while (queuedBytes > maxQueueBytes && deque.size > 1) {
                val first = deque.removeFirst()
                uncountBytes(first)
                evicted.add(first)
            }
        }
        if (evicted.isNotEmpty()) {
            evicted.forEach { it.deleteSafely(config) }
            config.logger.log("Queue is over $maxQueueBytes bytes, the oldest ${evicted.size} ${spec.recordsLabel} are dropped.")
        }
    }

    /**
     * Ensures cached records from disk are loaded into the deque exactly once.
     * Must be called on the executor thread (single-threaded executor, no lock needed).
     */
    private fun ensureCachedRecordsLoaded() {
        if (!cachedRecordsLoaded) {
            try {
                loadCachedRecords()
            } catch (e: Throwable) {
                config.logger.log("Failed to load cached ${spec.recordsLabel}: $e.")
            } finally {
                cachedRecordsLoaded = true
            }
        }
    }

    private fun flushRecordSync(
        record: Record,
        isFatal: Boolean = false,
    ) {
        val added =
            try {
                ensureCachedRecordsLoaded()
                addRecordSync(record)
            } finally {
                notifyLeftMemory(record)
            }
        if (added) {
            removeRecordSync()
            // this is best effort since we dont know if theres
            // enough time to flush records to the wire
            flushIfOverThreshold(isFatal)
        }
    }

    override fun add(record: Record) {
        if (spec.isFatalRecord(record)) {
            executor.submitSyncSafely {
                flushRecordSync(record, true)
            }
        } else {
            try {
                executor.execute {
                    flushRecordSync(record)
                }
            } catch (_: Throwable) {
                // RejectedExecutionException once the queue is shut down
                notifyLeftMemory(record)
            }
        }
    }

    private fun notifyLeftMemory(record: Record) {
        (record as? PostHogEvent)?.notifyLeftMemory()
    }

    /**
     * Adds [record], [bytes] long. While a slow send holds the executor, records wait in memory before
     * they're written; once more than [EndpointSpec.maxQueueSize] records or [EndpointSpec.maxQueueBytes]
     * wait, the oldest waiting ones are dropped, as the disk queue drops its oldest. The newest record
     * is always kept. Returns false only when the executor no longer accepts work.
     */
    internal fun addMeasured(
        record: Record,
        bytes: Long,
    ): Boolean {
        val maxQueueBytes = spec.maxQueueBytes
        if (maxQueueBytes == null) {
            add(record)
            return true
        }
        val maxRecords = spec.maxQueueSize(config).coerceAtLeast(1)
        val entry = record to bytes
        var dropped = 0
        val accepted =
            synchronized(pendingLock) {
                pending.addLast(entry)
                pendingBytes += bytes
                while (pending.size > 1 && (pending.size > maxRecords || pendingBytes > maxQueueBytes)) {
                    pendingBytes -= pending.removeFirst().second
                    dropped++
                }
                // A dropped record's task writes a newer one instead, so tasks never outnumber records.
                if (pendingTasks >= pending.size) return@synchronized true
                pendingTasks++
                // Submitted under the lock so tasks queue in the order their records were added, and a
                // flush queued after this call returns runs after this record is written.
                try {
                    // Each task writes the oldest waiting record.
                    executor.execute {
                        val next =
                            synchronized(pendingLock) {
                                pendingTasks--
                                pending.removeFirstOrNull()?.also { pendingBytes -= it.second }
                            }
                        if (next != null) {
                            flushRecordSync(next.first)
                        }
                    }
                    true
                } catch (e: Throwable) {
                    // RejectedExecutionException once the queue is shut down
                    pendingTasks--
                    if (pending.remove(entry)) {
                        pendingBytes -= bytes
                    }
                    false
                }
            }
        if (dropped > 0) {
            config.logger.log("Too many ${spec.recordsLabel} are waiting to be written, the oldest $dropped are dropped.")
        }
        return accepted
    }

    private fun flushIfOverThreshold(isFatal: Boolean) {
        if (isAboveThreshold(batchLimits.flushAt)) {
            flushBatch(isFatal)
        }
    }

    private fun isAboveThreshold(flushAt: Int): Boolean {
        return deque.size >= flushAt || isAboveByteThreshold()
    }

    private fun canFlushBatch(): Boolean {
        if (pausedUntil?.after(config.dateProvider.currentDate()) == true) {
            config.logger.log("Queue is paused until $pausedUntil")
            return false
        }

        return true
    }

    /** A full request's worth of queued bytes flushes like [BatchLimits.flushAt] does. */
    private fun isAboveByteThreshold(): Boolean {
        val maxBatchBytes = spec.maxBatchBytes ?: return false
        return synchronized(dequeLock) { queuedBytes } >= maxBatchBytes
    }

    /**
     * The next FIFO window: at most [BatchLimits.cap] files and, for a byte-limited endpoint, about
     * [EndpointSpec.maxBatchBytes]. The check runs before each file is added, so a file that doesn't
     * fit starts the next window and a file over the limit goes alone. The files of a request to
     * retry go again on their own first.
     */
    private fun takeFiles(): List<File> {
        synchronized(dequeLock) {
            val retry = retryFiles
            retryFiles = emptyList()
            // A file dropped since (queue full, clear) changes the request, so it starts over.
            if (retry.isNotEmpty() && deque.containsAll(retry)) {
                return retry
            }
            val maxBatchBytes = spec.maxBatchBytes ?: return deque.take(batchLimits.cap)
            val files = mutableListOf<File>()
            var bytes = 0L
            for (file in deque) {
                if (files.size >= batchLimits.cap) break
                val size = file.length()
                if (files.isNotEmpty() && bytes + size > maxBatchBytes) break
                files.add(file)
                bytes += size
            }
            return files
        }
    }

    private fun flushBatch(isFatal: Boolean) {
        if (!isFatal && !canFlushBatch()) {
            config.logger.log("Cannot flush the Queue.")
            return
        }

        if (isFlushing.getAndSet(true)) {
            config.logger.log("Queue is flushing.")
            return
        }

        if (isFatal) {
            // The process may exit after this send, so it takes a FIFO window that can include the
            // fatal record instead of resending only the request waiting to be retried.
            keepForRetry(emptyList())
        }

        executeBatch()
    }

    /**
     * Runs [block], which reports whether the server kept some records for retry, and applies the
     * retry state: a failure or a partial retry counts as one more consecutive failure and pauses
     * the queue with backoff; a full success resets both.
     */
    private fun executeWithRetry(block: () -> Boolean) {
        var retry = false
        var retryAfterSeconds: Int? = null
        try {
            retry = block()
            if (retry) {
                retryCount = (retryCount + 1).coerceAtMost(maxRetryDelaySeconds)
                retryAfterSeconds = partialRetryAfterSeconds
            } else {
                retryCount = 0
                pausedUntil = null
            }
        } catch (e: Throwable) {
            config.logger.log("Flushing failed: $e.")

            retryCount = (retryCount + 1).coerceAtMost(maxRetryDelaySeconds)
            retry = true

            if (e is PostHogApiError) {
                retryAfterSeconds = e.retryAfterSeconds
            }
        } finally {
            partialRetryAfterSeconds = null
            calculateDelay(retry, retryAfterSeconds)

            isFlushing.set(false)
        }
    }

    private fun executeBatch() {
        if (!isConnected()) {
            isFlushing.set(false)
            return
        }

        executeWithRetry {
            batchRecords()
        }
    }

    private fun deleteFileSafely(
        file: File,
        throwable: Throwable? = null,
    ) {
        removeFromDeque(listOf(file))
        file.deleteSafely(config)
        config.logger.log("File: ${file.name} failed to parse: $throwable.")
    }

    /**
     * Sends one FIFO window of the queue. Returns true when a group was partially retried, so the
     * caller stops this flush and the kept records wait for the backoff.
     */
    @Throws(PostHogApiError::class, IOException::class)
    private fun batchRecords(): Boolean {
        val files = takeFiles()

        val records = mutableListOf<Pair<File, Record>>()
        for (file in files) {
            try {
                val inputStream = config.encryption?.decrypt(file.inputStream()) ?: file.inputStream()
                inputStream.use {
                    val record = spec.decode(it)
                    if (record == null) {
                        deleteFileSafely(file)
                    } else {
                        fitToSizeLimit(file, record)?.let { fitted -> records.add(file to fitted) }
                    }
                }
            } catch (e: Throwable) {
                deleteFileSafely(file, e)
            }
        }

        // Send boundary-separated groups from this flush's original FIFO window.
        var start = 0
        while (start < records.size) {
            var end = start + 1
            while (end < records.size && spec.canBatchTogether?.invoke(records[start].second, records[end].second) != false) {
                end++
            }
            if (sendRecords(records.subList(start, end))) {
                return true
            }
            start = end
        }
        return false
    }

    /**
     * The record to send in place of [record] read from [file]: [record] when it fits the endpoint's
     * size limit, else a smaller copy that replaces it on disk. Null when it can't be made to fit, and
     * then its file is deleted.
     */
    private fun fitToSizeLimit(
        file: File,
        record: Record,
    ): Record? {
        val fit = spec.fitToSizeLimit ?: return record
        val limit = spec.sizeLimitBytes?.invoke()
        if (limit != null && file.length() <= limit) return record
        val fitted = fit(record)
        if (fitted == null) {
            removeFromDeque(listOf(file))
            file.deleteSafely(config)
            config.logger.log("Dropping ${spec.describe(record)}: it is over the size limit.")
            return null
        }
        if (fitted !== record) {
            // On a failed rewrite the file keeps the original, which the next read fits again.
            rewriteFile(file, fitted)
        }
        return fitted
    }

    /**
     * Replaces [file] with [record], through a temporary file so a crash keeps the old one, and keeps
     * its modified time so the queue order holds. Returns false, leaving [file] as it was, when that fails.
     */
    private fun rewriteFile(
        file: File,
        record: Record,
    ): Boolean {
        val temp = File(file.parentFile, "${file.name}$REWRITE_SUFFIX")
        try {
            val modified = file.lastModified()
            val os = config.encryption?.encrypt(temp.outputStream()) ?: temp.outputStream()
            os.use { spec.encode(record, it) }
            if (!replaceFile(temp, file)) {
                throw IOException("could not replace the file")
            }
            file.setLastModified(modified)
            if (trackBytes) {
                synchronized(dequeLock) {
                    uncountBytes(file)
                    countBytes(file, file.length())
                }
            }
            return true
        } catch (e: Throwable) {
            config.logger.log("${spec.describe(record)}: ${file.name} failed to be rewritten: $e.")
            temp.deleteSafely(config)
            return false
        }
    }

    /**
     * [entry] without the content that made it too large, written over its file when that works, or
     * null when it has none to remove, so the refusal stands.
     */
    private fun stripContentForResend(entry: Pair<File, Record>): Pair<File, Record>? {
        val stripped = spec.stripContent?.invoke(entry.second) ?: return null
        // Sent stripped even when the rewrite fails; the file then keeps the original, stripped again if refused again.
        rewriteFile(entry.first, stripped)
        config.logger.log("${spec.describe(entry.second)} is too large, sending it again without its content.")
        return entry.first to stripped
    }

    /**
     * Sends [batch], then once more any record capture refused for its size, stripped of its content.
     * A record is stripped once, so this ends after at most two sends of it. Returns true when the
     * server asked to retry some records, as [sendRecordsOnce] does.
     */
    @Throws(PostHogApiError::class, IOException::class)
    private fun sendRecords(batch: List<Pair<File, Record>>): Boolean {
        var current = batch
        while (true) {
            val outcome = sendRecordsOnce(current)
            if (outcome.resend.isEmpty()) return outcome.retried
            current = outcome.resend
        }
    }

    /**
     * Sends [batch] and removes the delivered records. Returns true in [SendOutcome.retried] when the
     * server asked to retry some of them: those files stay queued and the rest are deleted. The records
     * capture refused for their size stay queued too, stripped: with the retried ones when there are
     * any, so they go again in the same request, otherwise in [SendOutcome.resend], for the caller to
     * send at once.
     */
    @Throws(PostHogApiError::class, IOException::class)
    private fun sendRecordsOnce(batch: List<Pair<File, Record>>): SendOutcome<Record> {
        val files = batch.map { it.first }
        val records = batch.map { it.second }
        var deleteFiles = true
        var retained = emptyList<File>()
        var kept = emptyList<File>()
        var resend = emptyList<Pair<File, Record>>()
        try {
            if (records.isNotEmpty()) {
                config.logger.log("Flushing ${records.size} ${spec.recordsLabel}.")

                val result = spec.send(records)

                val recordId = spec.recordId
                if (recordId != null) {
                    if (result.retryIds.isNotEmpty()) {
                        // One copy per id: capture drops an id's later copies in a batch for good.
                        retained =
                            batch
                                .filter { (_, record) -> recordId(record)?.let { it in result.retryIds } == true }
                                .distinctBy { (_, record) -> recordId(record) }
                                .map { it.first }
                    }
                    if (result.sizeRefusedIds.isNotEmpty()) {
                        resend =
                            batch
                                .filter { (_, record) -> recordId(record)?.let { it in result.sizeRefusedIds } == true }
                                .distinctBy { (_, record) -> recordId(record) }
                                .mapNotNull(::stripContentForResend)
                    }
                }
                if (retained.isNotEmpty()) {
                    partialRetryAfterSeconds = result.retryAfterSeconds
                    kept = retained + resend.map { it.first }
                    // The retried and stripped files go again as one request, so it keeps its identity.
                    keepForRetry(kept)
                    resend = emptyList()
                }
                if (retained.isEmpty()) {
                    config.logger.log("Flushed ${records.size} ${spec.recordsLabel} successfully.")
                } else {
                    config.logger.log(
                        "Flushed ${records.size - kept.size} of ${records.size} ${spec.recordsLabel}, " +
                            "keeping ${kept.size} for retry.",
                    )
                }
            }
        } catch (e: PostHogApiError) {
            val stripped = if (e.statusCode == 413 && records.size == 1) stripContentForResend(batch.single()) else null
            if (stripped != null) {
                // The one record was refused for its size, so it goes again stripped, as a refusal in the results does.
                deleteFiles = false
                resend = listOf(stripped)
            } else {
                deleteFiles =
                    deleteFilesIfAPIError(
                        e,
                        batchLimits,
                        records.size,
                        config.logger,
                        spec.isRetriableStatusCode,
                        spec.recordsLabel,
                    )

                // only re-throw if retriable (files kept), so executeWithRetry
                // can track retryCount and apply backoff
                if (!deleteFiles) {
                    // A 413 halves the batch instead, so the next request carries fewer records.
                    if (spec.isRetriableStatusCode(e.statusCode)) {
                        keepForRetry(files)
                    }
                    throw e
                }
            }
        } catch (e: IOException) {
            deleteFiles = false
            keepForRetry(files)
            config.logger.log("Flushing failed because of a network error, let's try again soon.")
            throw e
        } finally {
            if (deleteFiles) {
                val delivered = files - (kept + resend.map { it.first }).toSet()
                removeFromDeque(delivered)

                delivered.forEach {
                    it.deleteSafely(config)
                }
            }
        }
        return SendOutcome(retained.isNotEmpty(), resend)
    }

    private fun keepForRetry(files: List<File>) {
        synchronized(dequeLock) {
            retryFiles = files
        }
    }

    override fun flush() {
        if (isFlushing.getAndSet(true)) {
            config.logger.log("Queue is flushing.")
            return
        }

        executor.executeSafely {
            // load any cached records from disk before checking the threshold
            ensureCachedRecordsLoaded()

            if (!isConnected()) {
                isFlushing.set(false)
                return@executeSafely
            }

            // respect Retry-After / backoff pause
            if (!canFlushBatch()) {
                isFlushing.set(false)
                return@executeSafely
            }

            // only flushes if the queue is above the threshold (not empty in this case)
            if (!isAboveThreshold(1)) {
                isFlushing.set(false)
                return@executeSafely
            }

            executeWithRetry {
                var retryPending = false
                while (deque.isNotEmpty() && !retryPending) {
                    retryPending = batchRecords()
                }
                retryPending
            }
        }
    }

    private fun isConnected(): Boolean {
        if (config.networkStatus?.isConnected() == false) {
            config.logger.log("Network isn't connected.")
            return false
        }
        return true
    }

    private fun dropAllRecords() {
        val tempFiles: List<File>
        synchronized(dequeLock) {
            tempFiles = deque.toList()
            deque.clear()
            resetBytes()
        }
        tempFiles.forEach {
            it.deleteSafely(config)
        }
    }

    /**
     * Pauses the queue after the [retryCount]-th consecutive failure. The delay doubles from
     * [initialRetryDelaySeconds] to [maxRetryDelaySeconds], scaled by a jitter factor in
     * `[1 - retryJitter, 1 + retryJitter)` and capped again, in milliseconds. A server `Retry-After`,
     * capped at [maxRetryDelaySeconds], is a floor applied after jitter, so jitter never retries
     * earlier than the server asked.
     */
    private fun calculateDelay(
        retry: Boolean,
        retryAfterSeconds: Int? = null,
    ) {
        if (retry) {
            val maxDelay = maxRetryDelaySeconds.toDouble()
            val computed = min(initialRetryDelaySeconds * 2.0.pow((retryCount - 1).toDouble()), maxDelay)
            val unit = jitterUnit()
            val factor = if (unit >= 0.0 && unit < 1.0) 1 - retryJitter + 2 * retryJitter * unit else 1.0
            val jitteredMillis = (min(computed * factor, maxDelay) * 1000).roundToLong()
            val retryAfterFloorMillis = (retryAfterSeconds ?: 0).coerceIn(0, maxRetryDelaySeconds) * 1000L
            val delayMillis = max(jitteredMillis, retryAfterFloorMillis)
            // Whole seconds through the date provider, the rest in milliseconds, so the short early
            // waits keep their jitter instead of rounding to the same second on every device.
            val wholeSeconds = config.dateProvider.addSecondsToCurrentDate((delayMillis / 1000).toInt())
            pausedUntil = Date(wholeSeconds.time + delayMillis % 1000)
        }
    }

    override fun start() {
        synchronized(timerLock) {
            stopTimer()
            val timer = Timer(true)
            val timerTask =
                timer.schedule(delay, delay) {
                    // early check to avoid more checks when its already flushing
                    if (isFlushing.get()) {
                        config.logger.log("Queue is flushing.")
                        return@schedule
                    }
                    // if the timer passes, send pending records, no need to wait for the flushAt threshold
                    flush()
                }
            this.timerTask = timerTask
            this.timer = timer
        }

        config.networkStatus?.register {
            config.logger.log("Network is available, flushing queued ${spec.recordsLabel}.")
            flush()
        }
    }

    /**
     * Loads cached record files from disk into the deque so they are sent in order
     * with any new records added after SDK start.
     */
    private fun loadCachedRecords() {
        val files = loadQueueFilesFromDisk()
        if (files.isEmpty()) return

        synchronized(dequeLock) {
            // prepend cached files before any records already in the deque
            // so that older records are sent first
            val existingFiles = deque.toList()
            deque.clear()
            deque.addAll(files)
            deque.addAll(existingFiles)
            files.forEach { countBytes(it, it.length()) }
        }
        config.logger.log("Loaded ${files.size} cached ${spec.recordsLabel} from disk.")
    }

    private fun loadQueueFilesFromDisk(): List<File> {
        val dir = queueDirectory ?: return emptyList()

        if (!dir.existsSafely(config)) {
            return emptyList()
        }

        // A rewrite cut off by a crash leaves its temporary file next to the intact original, or, where
        // a rename can't replace a file, the original moved aside as a backup.
        (dir.listFiles() ?: emptyArray()).filter { it.name.endsWith(BACKUP_SUFFIX) }.forEach { backup ->
            val original = File(backup.parentFile, backup.name.removeSuffix(BACKUP_SUFFIX))
            if (original.existsSafely(config) || !backup.renameTo(original)) backup.deleteSafely(config)
        }
        val listed = dir.listFiles() ?: emptyArray()
        listed.filter { it.name.endsWith(REWRITE_SUFFIX) }.forEach { it.deleteSafely(config) }
        val files = listed.filterNot { it.name.endsWith(REWRITE_SUFFIX) || it.name.endsWith(BACKUP_SUFFIX) }.toMutableList()
        if (files.isEmpty()) {
            return emptyList()
        }

        // sort by last modified date ascending so records are sent in order
        files.sortBy { file -> file.lastModified() }

        val maxQueueSize = spec.maxQueueSize(config).coerceAtLeast(1)
        var overflow = (files.size - maxQueueSize).coerceAtLeast(0)
        val maxQueueBytes = spec.maxQueueBytes
        if (maxQueueBytes != null) {
            // Oldest first, keeping at least the newest file, as when a record is added.
            var bytes = files.drop(overflow).sumOf { it.length() }
            while (bytes > maxQueueBytes && overflow < files.size - 1) {
                bytes -= files[overflow].length()
                overflow++
            }
        }
        if (overflow > 0) {
            files.take(overflow).forEach { it.deleteSafely(config) }
            config.logger.log("Dropped $overflow oldest cached ${spec.recordsLabel} to enforce queue capacity.")
        }
        return files.drop(overflow)
    }

    private fun reloadFromDiskSync() {
        val files = loadQueueFilesFromDisk()
        synchronized(dequeLock) {
            deque.clear()
            deque.addAll(files)
            resetBytes()
            files.forEach { countBytes(it, it.length()) }
        }
        cachedRecordsLoaded = true
    }

    /**
     * Rebuilds the in-memory deque from disk, sorted by file last-modified time.
     */
    @PostHogInternal
    public fun reloadFromDisk() {
        executor.submitSyncSafely {
            reloadFromDiskSync()
        }
    }

    private fun stopTimer() {
        timerTask?.cancel()
        timer?.cancel()
    }

    override fun stop() {
        synchronized(timerLock) {
            stopTimer()
        }

        config.networkStatus?.unregister()
    }

    override fun clear() {
        executor.executeSafely {
            dropAllRecords()
        }
    }

    internal val dequeList: List<File>
        @PostHogVisibleForTesting
        get() {
            val tempFiles: List<File>
            synchronized(dequeLock) {
                tempFiles = deque.toList()
            }
            return tempFiles
        }

    internal val currentBatchCapForTesting: Int
        @PostHogVisibleForTesting
        get() = batchLimits.cap

    internal val currentFlushAtForTesting: Int
        @PostHogVisibleForTesting
        get() = batchLimits.flushAt

    internal val currentRetryCountForTesting: Int
        @PostHogVisibleForTesting
        get() = retryCount

    internal val queuedBytesForTesting: Long
        @PostHogVisibleForTesting
        get() = synchronized(dequeLock) { queuedBytes }

    internal val pendingTasksForTesting: Int
        @PostHogVisibleForTesting
        get() = synchronized(pendingLock) { pendingTasks }
}

private const val REWRITE_SUFFIX = ".tmp"
private const val BACKUP_SUFFIX = ".bak"

/**
 * Moves [source] over [target]. Where a rename can't replace an existing file, as on Windows,
 * [target] is moved aside first and put back if [source] can't take its place. Returns false, with
 * [target] as it was, when that fails.
 */
internal fun replaceFile(
    source: File,
    target: File,
): Boolean {
    if (source.renameTo(target)) return true
    if (!target.exists()) return false
    val backup = File(target.parentFile, "${target.name}$BACKUP_SUFFIX")
    if (!target.renameTo(backup)) return false
    if (source.renameTo(target)) {
        backup.delete()
        return true
    }
    backup.renameTo(target)
    return false
}

private class SendOutcome<Record>(
    val retried: Boolean,
    val resend: List<Pair<File, Record>> = emptyList(),
)

internal class BatchLimits(
    var cap: Int,
    // Halved on the queue executor and read on capture threads by backedUpSize.
    @Volatile var flushAt: Int,
) {
    fun halve(actualBatchSize: Int) {
        cap =
            minOf(cap, actualBatchSize)
                .div(2)
                .coerceAtLeast(1)

        // keep flushAt <= cap so we don't pile up records larger than a single batch
        flushAt =
            (flushAt / 2)
                .coerceAtMost(cap)
                .coerceAtLeast(1)
    }
}

internal fun initialBatchLimits(config: PostHogConfig) =
    BatchLimits(
        cap = config.maxBatchSize.coerceAtLeast(1),
        flushAt = config.flushAt.coerceAtLeast(1),
    )

internal fun deleteFilesIfAPIError(
    e: PostHogApiError,
    batchLimits: BatchLimits,
    actualBatchSize: Int,
    logger: PostHogLogger,
    isRetriableStatusCode: (Int) -> Boolean = ::isCaptureV1RetriableStatusCode,
    recordsLabel: String = "records",
): Boolean {
    // workaround due to png images exceed our max. limit in kafka
    if (e.statusCode == 413 && actualBatchSize > 1 && batchLimits.cap > 1) {
        // try to reduce multi-event batches and flushAt until the cap is 1.
        // A single event that receives 413 is not retryable because splitting cannot help.
        batchLimits.halve(actualBatchSize)

        logger.log("Flushing failed with ${e.statusCode}, let's try again with a smaller batch.")

        return false
    }
    // Transient server errors, and whatever else the endpoint's policy retries
    if (isRetriableStatusCode(e.statusCode)) {
        logger.log("Flushing failed with ${e.statusCode}, let's try again soon.")

        return false
    }
    logger.log("Flushing failed with ${e.statusCode}, dropping $actualBatchSize $recordsLabel.")
    return true
}
