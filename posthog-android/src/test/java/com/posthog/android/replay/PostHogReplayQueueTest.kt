package com.posthog.android.replay

import com.posthog.PostHog
import com.posthog.PostHogConfig
import com.posthog.PostHogEvent
import com.posthog.PostHogIntegration
import com.posthog.android.PROJECT_TOKEN
import com.posthog.android.PostHogAndroidConfig
import com.posthog.internal.EndpointSpec
import com.posthog.internal.PostHogApi
import com.posthog.internal.PostHogApiEndpoint
import com.posthog.internal.PostHogLogger
import com.posthog.internal.PostHogMemoryPreferences
import com.posthog.internal.PostHogQueue
import com.posthog.internal.PostHogQueueInterface
import com.posthog.internal.PostHogSessionManager
import com.posthog.internal.replay.PostHogSessionReplayHandler
import com.posthog.internal.replay.PostHogWrapperNetworkStartState
import com.posthog.internal.replay.notifyLeftMemory
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class PostHogReplayQueueTest {
    @get:Rule
    val tmpDir = TemporaryFolder()

    private val executors = mutableListOf<ExecutorService>()

    @AfterTest
    fun tearDown() {
        executors.forEach {
            if (it is PausedExecutorService) {
                it.shutdownNow()
            } else {
                it.shutdown()
                assertTrue(it.awaitTermination(2, TimeUnit.SECONDS))
            }
        }
        executors.clear()
    }

    private class FakeQueue : PostHogQueueInterface<PostHogEvent> {
        val events = mutableListOf<PostHogEvent>()
        var flushCallCount = 0
        var startCallCount = 0
        var stopCallCount = 0

        override val size: Int
            get() = events.size

        override fun add(record: PostHogEvent) {
            events.add(record)
        }

        override fun flush() {
            flushCallCount++
        }

        override fun start() {
            startCallCount++
        }

        override fun stop() {
            stopCallCount++
        }

        override fun clear() {
            events.clear()
        }
    }

    private class MockReplayBufferDelegate : PostHogReplayBufferDelegate {
        override var isBuffering: Boolean = false
        override var isActive: Boolean = true
        var didBufferSnapshotCallCount: Int = 0
        var lastReplayQueue: PostHogReplayQueue? = null

        override fun onReplayBufferSnapshot(replayQueue: PostHogReplayQueue) {
            didBufferSnapshotCallCount++
            lastReplayQueue = replayQueue
        }
    }

    private class PausedExecutorService : AbstractExecutorService() {
        private val tasks = LinkedBlockingQueue<Runnable>()

        @Volatile
        private var shutdown = false

        val queuedTaskCount: Int
            get() = tasks.size

        override fun execute(command: Runnable) {
            if (!shutdown) {
                tasks.add(command)
            }
        }

        fun runNext() {
            val task = tasks.poll(2, TimeUnit.SECONDS) ?: error("Timed out waiting for executor task")
            task.run()
        }

        override fun shutdown() {
            shutdown = true
        }

        override fun shutdownNow(): MutableList<Runnable> {
            shutdown = true
            val pendingTasks = mutableListOf<Runnable>()
            tasks.drainTo(pendingTasks)
            return pendingTasks
        }

        override fun isShutdown(): Boolean = shutdown

        override fun isTerminated(): Boolean = shutdown && tasks.isEmpty()

        override fun awaitTermination(
            timeout: Long,
            unit: TimeUnit,
        ): Boolean = isTerminated
    }

    private data class RealReplayQueueFixture(
        val queue: PostHogReplayQueue,
        val config: PostHogConfig,
        val targetDir: File,
    )

    private fun createFakeQueue(): FakeQueue {
        return FakeQueue()
    }

    private fun createReplayExecutor(): ExecutorService {
        val executor =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "PostHogReplayQueueTest").apply { isDaemon = true }
            }
        executors.add(executor)
        return executor
    }

    private fun createPausedExecutor(): PausedExecutorService {
        val executor = PausedExecutorService()
        executors.add(executor)
        return executor
    }

    private fun awaitReplayExecutors() {
        executors
            .filterNot { it is PausedExecutorService }
            .forEach { it.submit {}.get(2, TimeUnit.SECONDS) }
    }

    @Test
    fun `a queue from a later setup starts at a different buffer epoch`() {
        val first = createReplayQueue(FakeQueue())
        val second = createReplayQueue(FakeQueue())

        assertTrue(second.bufferEpoch != first.bufferEpoch)
    }

    private fun createReplayQueue(
        fakeInnerQueue: FakeQueue,
        storagePrefix: String = tmpDir.newFolder().absolutePath,
        executor: ExecutorService = createReplayExecutor(),
    ): PostHogReplayQueue {
        val config = PostHogConfig(PROJECT_TOKEN, "http://localhost:9001")
        return PostHogReplayQueue(config, fakeInnerQueue, storagePrefix, executor)
    }

    private fun createRealReplayQueue(): RealReplayQueueFixture {
        val config = PostHogConfig(PROJECT_TOKEN, "http://localhost:9001")
        val storagePrefix = tmpDir.newFolder().absolutePath
        val executor = createReplayExecutor()
        val innerQueue =
            PostHogQueue(
                config,
                EndpointSpec.snapshot(config, PostHogApi(config), storagePrefix),
                executor,
            )
        val queue = PostHogReplayQueue(config, innerQueue, storagePrefix, executor)
        return RealReplayQueueFixture(queue, config, File(storagePrefix, PROJECT_TOKEN))
    }

    private fun eventNamesInDirectory(
        config: PostHogConfig,
        dir: File,
    ): List<String> {
        return (dir.listFiles() ?: emptyArray())
            .sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
            .mapNotNull { file ->
                file.inputStream().use { input ->
                    config.serializer.deserialize<PostHogEvent?>(input.reader().buffered())?.event
                }
            }
    }

    private fun createTestEvent(name: String = "test_event"): PostHogEvent {
        return PostHogEvent(
            event = name,
            distinctId = "test-user",
            properties = mutableMapOf("test" to "value"),
            uuid = UUID.randomUUID(),
        )
    }

    @Test
    fun `queue provider defers buffer cleanup even with replay disabled`() {
        val config = PostHogAndroidConfig(PROJECT_TOKEN)
        val storagePrefix = File(tmpDir.root, "replay").absolutePath
        val bufferDir = File("$storagePrefix-buffer", PROJECT_TOKEN)
        bufferDir.mkdirs()
        val leftover = File(bufferDir, "leftover.event").apply { writeText("old data") }
        val executor = createPausedExecutor()
        assertFalse(config.sessionReplay)

        val queue =
            config.queueProvider(config, PostHogApi(config), PostHogApiEndpoint.SNAPSHOT, storagePrefix, executor)
                as PostHogReplayQueue

        assertTrue(leftover.exists())
        assertEquals(0, queue.bufferDepth)
        assertNull(queue.bufferDurationMs)
        assertEquals(1, executor.queuedTaskCount)

        executor.runNext()

        assertFalse(leftover.exists())
        assertTrue(bufferDir.isDirectory)
        assertTrue(bufferDir.listFiles()!!.isEmpty())
    }

    @Test
    fun `construction does not create buffer directory`() {
        val storagePrefix = File(tmpDir.root, "replay").absolutePath
        val bufferDir = File("$storagePrefix-buffer", PROJECT_TOKEN)
        val executor = createPausedExecutor()
        val queue = createReplayQueue(createFakeQueue(), storagePrefix, executor)

        assertEquals(0, queue.bufferDepth)
        assertNull(queue.bufferDurationMs)
        assertFalse(bufferDir.exists())
        assertEquals(1, executor.queuedTaskCount)

        executor.runNext()

        assertTrue(bufferDir.isDirectory)
    }

    @Test
    fun `initial cleanup precedes buffered writes and subsequent clears`() {
        val config = PostHogConfig(PROJECT_TOKEN)
        val storagePrefix = File(tmpDir.root, "replay").absolutePath
        val bufferDir = File("$storagePrefix-buffer", PROJECT_TOKEN)
        bufferDir.mkdirs()
        val leftover = File(bufferDir, "leftover.event").apply { writeText("old data") }
        val executor = createPausedExecutor()
        val queue = createReplayQueue(createFakeQueue(), storagePrefix, executor)
        queue.bufferDelegate = MockReplayBufferDelegate().apply { isBuffering = true }

        queue.add(createTestEvent("before_clear"))
        queue.clearBuffer()
        queue.add(createTestEvent("after_clear"))

        assertTrue(leftover.exists())
        assertEquals(4, executor.queuedTaskCount)
        executor.runNext()
        assertFalse(leftover.exists())
        assertEquals(0, queue.bufferDepth)

        executor.runNext()
        assertEquals(listOf("before_clear"), eventNamesInDirectory(config, bufferDir))
        assertEquals(1, queue.bufferDepth)

        executor.runNext()
        assertTrue(bufferDir.listFiles()!!.isEmpty())
        assertEquals(0, queue.bufferDepth)

        executor.runNext()
        assertEquals(listOf("after_clear"), eventNamesInDirectory(config, bufferDir))
        assertEquals(1, queue.bufferDepth)
    }

    @Test
    fun `add routes to buffer when delegate isBuffering is true`() {
        val fakeInnerQueue = createFakeQueue()
        val queue = createReplayQueue(fakeInnerQueue)
        val delegate = MockReplayBufferDelegate().apply { isBuffering = true }
        queue.bufferDelegate = delegate

        queue.add(createTestEvent("snapshot_1"))
        queue.add(createTestEvent("snapshot_2"))
        awaitReplayExecutors()

        assertEquals(2, queue.bufferDepth)
        assertEquals(0, fakeInnerQueue.events.size)
        assertEquals(2, delegate.didBufferSnapshotCallCount)
    }

    @Test
    fun `buffered add schedules disk write on replay executor`() {
        val fakeInnerQueue = createFakeQueue()
        val executor = createPausedExecutor()
        val queue = createReplayQueue(fakeInnerQueue, executor = executor)
        executor.runNext()
        val delegate = MockReplayBufferDelegate().apply { isBuffering = true }
        queue.bufferDelegate = delegate

        queue.add(createTestEvent("snapshot_1"))

        assertEquals(1, executor.queuedTaskCount)
        assertEquals(0, queue.bufferDepth)
        assertEquals(0, fakeInnerQueue.events.size)
        assertEquals(0, delegate.didBufferSnapshotCallCount)

        executor.runNext()

        assertEquals(1, queue.bufferDepth)
        assertEquals(0, fakeInnerQueue.events.size)
        assertEquals(1, delegate.didBufferSnapshotCallCount)
    }

    @Test
    fun `buffering state is rechecked on replay executor`() {
        val fakeInnerQueue = createFakeQueue()
        val executor = createPausedExecutor()
        val queue = createReplayQueue(fakeInnerQueue, executor = executor)
        executor.runNext()
        val delegate = MockReplayBufferDelegate().apply { isBuffering = true }
        queue.bufferDelegate = delegate

        queue.add(createTestEvent("snapshot_1"))
        delegate.isBuffering = false

        executor.runNext()

        assertEquals(0, queue.bufferDepth)
        assertEquals(1, fakeInnerQueue.events.size)
        assertEquals(0, delegate.didBufferSnapshotCallCount)
    }

    @Test
    fun `add routes to inner queue when delegate isBuffering is false`() {
        val fakeInnerQueue = createFakeQueue()
        val queue = createReplayQueue(fakeInnerQueue)
        val delegate = MockReplayBufferDelegate().apply { isBuffering = false }
        queue.bufferDelegate = delegate

        queue.add(createTestEvent("snapshot_1"))
        queue.add(createTestEvent("snapshot_2"))

        assertEquals(0, queue.bufferDepth)
        assertEquals(2, fakeInnerQueue.events.size)
        assertEquals(0, delegate.didBufferSnapshotCallCount)
    }

    @Test
    fun `add drops snapshot when not buffering and delegate is inactive`() {
        val fakeInnerQueue = createFakeQueue()
        val queue = createReplayQueue(fakeInnerQueue)
        val delegate =
            MockReplayBufferDelegate().apply {
                isBuffering = false
                isActive = false
            }
        queue.bufferDelegate = delegate

        queue.add(createTestEvent("after_stop"))

        assertEquals(0, fakeInnerQueue.events.size)
        assertEquals(0, queue.bufferDepth)
    }

    @Test
    fun `add drops snapshot routed out of buffer when delegate becomes inactive`() {
        val fakeInnerQueue = createFakeQueue()
        val executor = createPausedExecutor()
        val queue = createReplayQueue(fakeInnerQueue, executor = executor)
        executor.runNext()
        val delegate =
            MockReplayBufferDelegate().apply {
                isBuffering = true
                isActive = true
            }
        queue.bufferDelegate = delegate

        queue.add(createTestEvent("in_flight"))
        // Recording stopped and buffering resolved (fresh-false) before the executor task ran.
        delegate.isBuffering = false
        delegate.isActive = false

        executor.runNext()

        assertEquals(0, fakeInnerQueue.events.size)
        assertEquals(0, queue.bufferDepth)
    }

    @Test
    fun `flush is suppressed when buffering`() {
        val fakeInnerQueue = createFakeQueue()
        val queue = createReplayQueue(fakeInnerQueue)
        val delegate = MockReplayBufferDelegate().apply { isBuffering = true }
        queue.bufferDelegate = delegate

        queue.add(createTestEvent("snapshot_1"))
        queue.flush()
        awaitReplayExecutors()

        assertEquals(1, queue.bufferDepth)
        assertEquals(0, fakeInnerQueue.flushCallCount)
    }

    @Test
    fun `flush delegates to inner queue when not buffering`() {
        val fakeInnerQueue = createFakeQueue()
        val queue = createReplayQueue(fakeInnerQueue)
        val delegate = MockReplayBufferDelegate().apply { isBuffering = false }
        queue.bufferDelegate = delegate

        queue.flush()

        assertEquals(1, fakeInnerQueue.flushCallCount)
    }

    @Test
    fun `migrateBufferToQueue noops when inner queue is not PostHogQueue`() {
        val fakeInnerQueue = createFakeQueue()
        val queue = createReplayQueue(fakeInnerQueue)
        val delegate = MockReplayBufferDelegate().apply { isBuffering = true }
        queue.bufferDelegate = delegate

        queue.add(createTestEvent("snapshot_1"))
        queue.add(createTestEvent("snapshot_2"))
        queue.add(createTestEvent("snapshot_3"))
        awaitReplayExecutors()

        queue.migrateBufferToQueue()

        assertEquals(3, queue.bufferDepth)
        assertEquals(0, fakeInnerQueue.events.size)
    }

    @Test
    fun `migrateBufferToQueue handles empty buffer gracefully`() {
        val fakeInnerQueue = createFakeQueue()
        val queue = createReplayQueue(fakeInnerQueue)

        queue.migrateBufferToQueue()

        assertEquals(0, queue.bufferDepth)
        assertEquals(0, fakeInnerQueue.events.size)
    }

    @Test
    fun `migrateBufferToQueue moves buffered events into real replay queue`() {
        val fixture = createRealReplayQueue()
        val queue = fixture.queue
        val delegate = MockReplayBufferDelegate().apply { isBuffering = true }
        queue.bufferDelegate = delegate

        queue.add(createTestEvent("snapshot_1"))
        Thread.sleep(10)
        queue.add(createTestEvent("snapshot_2"))
        Thread.sleep(10)
        queue.add(createTestEvent("snapshot_3"))
        awaitReplayExecutors()

        queue.migrateBufferToQueue()

        assertEquals(0, queue.bufferDepth)
        assertEquals(3, queue.depth)
        assertEquals(
            listOf("snapshot_1", "snapshot_2", "snapshot_3"),
            eventNamesInDirectory(fixture.config, fixture.targetDir),
        )
    }

    @Test
    fun `delegate can trigger successful migration into real replay queue`() {
        val fixture = createRealReplayQueue()
        val queue = fixture.queue
        val migrated = CountDownLatch(1)
        val migrationExecutor = createReplayExecutor()
        val delegate =
            object : PostHogReplayBufferDelegate {
                override var isBuffering: Boolean = true
                override val isActive: Boolean = true
                private var callCount = 0

                override fun onReplayBufferSnapshot(replayQueue: PostHogReplayQueue) {
                    callCount++
                    if (callCount >= 3) {
                        isBuffering = false
                        migrationExecutor.execute {
                            replayQueue.migrateBufferToQueue()
                            migrated.countDown()
                        }
                    }
                }
            }
        queue.bufferDelegate = delegate

        queue.add(createTestEvent("snapshot_1"))
        Thread.sleep(10)
        queue.add(createTestEvent("snapshot_2"))
        Thread.sleep(10)
        queue.add(createTestEvent("snapshot_3"))

        assertTrue(migrated.await(2, TimeUnit.SECONDS))
        awaitReplayExecutors()

        assertEquals(0, queue.bufferDepth)
        assertEquals(3, queue.depth)
        assertEquals(
            listOf("snapshot_1", "snapshot_2", "snapshot_3"),
            eventNamesInDirectory(fixture.config, fixture.targetDir),
        )
        assertEquals(false, delegate.isBuffering)
    }

    @Test
    fun `clearBuffer discards all buffered events`() {
        val fakeInnerQueue = createFakeQueue()
        val queue = createReplayQueue(fakeInnerQueue)
        val delegate = MockReplayBufferDelegate().apply { isBuffering = true }
        queue.bufferDelegate = delegate

        queue.add(createTestEvent("snapshot_1"))
        queue.add(createTestEvent("snapshot_2"))
        awaitReplayExecutors()

        assertEquals(2, queue.bufferDepth)

        queue.clearBuffer()
        awaitReplayExecutors()

        assertEquals(0, queue.bufferDepth)
    }

    @Test
    fun `migrateBufferToQueue is a no-op while a buffer clear is pending and works after it ran`() {
        val fixture = createRealReplayQueue()
        val queue = fixture.queue
        queue.bufferDelegate = MockReplayBufferDelegate().apply { isBuffering = true }
        queue.add(createTestEvent("snapshot_1"))
        queue.add(createTestEvent("snapshot_2"))
        awaitReplayExecutors()
        val executor = executors.single()
        val release = CountDownLatch(1)
        val busy = CountDownLatch(1)
        executor.execute {
            busy.countDown()
            release.await(2, TimeUnit.SECONDS)
        }
        assertTrue(busy.await(2, TimeUnit.SECONDS))

        try {
            queue.clearBuffer()
            assertTrue(queue.isBufferClearPending)

            queue.migrateBufferToQueue()

            assertEquals(2, queue.bufferDepth)
            assertEquals(0, queue.depth)
        } finally {
            release.countDown()
        }
        awaitReplayExecutors()
        assertFalse(queue.isBufferClearPending)
        assertEquals(0, queue.bufferDepth)

        queue.add(createTestEvent("snapshot_3"))
        awaitReplayExecutors()
        queue.migrateBufferToQueue()

        assertEquals(0, queue.bufferDepth)
        assertEquals(listOf("snapshot_3"), eventNamesInDirectory(fixture.config, fixture.targetDir))
    }

    @Test
    fun `migrateBufferToQueue aborts when a buffer clear is scheduled after its entry check`() {
        val config = PostHogConfig(PROJECT_TOKEN, "http://localhost:9001")
        val storagePrefix = tmpDir.newFolder().absolutePath
        val executor = createReplayExecutor()
        val innerQueue =
            PostHogQueue(
                config,
                EndpointSpec.snapshot(config, PostHogApi(config), storagePrefix),
                executor,
            )
        lateinit var queue: PostHogReplayQueue
        queue = PostHogReplayQueue(config, innerQueue, storagePrefix, executor) { queue.clearBuffer() }
        queue.bufferDelegate = MockReplayBufferDelegate().apply { isBuffering = true }
        queue.add(createTestEvent("snapshot_1"))
        queue.add(createTestEvent("snapshot_2"))
        awaitReplayExecutors()
        val release = CountDownLatch(1)
        val busy = CountDownLatch(1)
        executor.execute {
            busy.countDown()
            release.await(2, TimeUnit.SECONDS)
        }
        assertTrue(busy.await(2, TimeUnit.SECONDS))

        try {
            assertFalse(queue.isBufferClearPending)

            queue.migrateBufferToQueue()

            assertEquals(emptyList(), eventNamesInDirectory(config, File(storagePrefix, PROJECT_TOKEN)))
            assertEquals(2, queue.bufferDepth)
        } finally {
            release.countDown()
        }
        awaitReplayExecutors()
        assertEquals(0, queue.bufferDepth)
        assertTrue(eventNamesInDirectory(config, File(storagePrefix, PROJECT_TOKEN)).isEmpty())
    }

    @Test
    fun `pending buffer clear count returns to zero when the clear task throws`() {
        val config =
            PostHogConfig(PROJECT_TOKEN, "http://localhost:9001").apply {
                logger =
                    object : PostHogLogger {
                        override fun log(message: String) {
                            if (message == "Replay buffer cleared") throw IllegalStateException("boom")
                        }

                        override fun isEnabled(): Boolean = true
                    }
            }
        val executor = createPausedExecutor()
        val queue = PostHogReplayQueue(config, createFakeQueue(), tmpDir.newFolder().absolutePath, executor)
        executor.runNext()

        queue.clearBuffer()
        assertTrue(queue.isBufferClearPending)

        assertFailsWith<IllegalStateException> { executor.runNext() }
        assertFalse(queue.isBufferClearPending)
    }

    @Test
    fun `pending buffer clear count returns to zero when the clear cannot be scheduled`() {
        val executor = createReplayExecutor()
        val queue = createReplayQueue(createFakeQueue(), executor = executor)
        awaitReplayExecutors()
        executor.shutdown()

        queue.clearBuffer()

        assertFalse(queue.isBufferClearPending)
    }

    @Test
    fun `clearBuffer does not affect inner queue events`() {
        val fakeInnerQueue = createFakeQueue()
        val queue = createReplayQueue(fakeInnerQueue)
        val delegate = MockReplayBufferDelegate().apply { isBuffering = false }
        queue.bufferDelegate = delegate
        queue.add(createTestEvent("direct_1"))

        delegate.isBuffering = true
        queue.add(createTestEvent("buffered_1"))
        awaitReplayExecutors()
        assertEquals(1, queue.bufferDepth)
        assertEquals(1, fakeInnerQueue.events.size)

        queue.clearBuffer()
        awaitReplayExecutors()

        assertEquals(0, queue.bufferDepth)
        assertEquals(1, fakeInnerQueue.events.size)
        assertEquals("direct_1", fakeInnerQueue.events.first().event)
    }

    @Test
    fun `recheckBuffer notifies the delegate about snapshots already buffered`() {
        val queue = createReplayQueue(createFakeQueue())
        val delegate = MockReplayBufferDelegate().apply { isBuffering = true }
        queue.bufferDelegate = delegate
        queue.add(createTestEvent("snapshot_1"))
        queue.add(createTestEvent("snapshot_2"))
        awaitReplayExecutors()
        assertEquals(2, delegate.didBufferSnapshotCallCount)

        // No further write reaches the buffer once the delegate stops buffering.
        delegate.isBuffering = false
        queue.recheckBuffer()
        awaitReplayExecutors()

        assertEquals(3, delegate.didBufferSnapshotCallCount)
        assertEquals(queue, delegate.lastReplayQueue)
        assertEquals(2, queue.bufferDepth)
    }

    @Test
    fun `recheckBuffer does not notify the delegate when nothing is buffered`() {
        val queue = createReplayQueue(createFakeQueue())
        val delegate = MockReplayBufferDelegate()
        queue.bufferDelegate = delegate

        queue.recheckBuffer()
        awaitReplayExecutors()

        assertEquals(0, delegate.didBufferSnapshotCallCount)
    }

    @Test
    fun `recheckBuffer runs after a pending clearBuffer`() {
        val executor = createPausedExecutor()
        val queue = createReplayQueue(createFakeQueue(), executor = executor)
        val delegate = MockReplayBufferDelegate().apply { isBuffering = true }
        queue.bufferDelegate = delegate
        queue.add(createTestEvent("previous_session"))
        executor.runNext()
        executor.runNext()
        assertEquals(1, queue.bufferDepth)
        assertEquals(1, delegate.didBufferSnapshotCallCount)

        // A session rotation clears the buffer; a recheck requested after it must not see that window.
        queue.clearBuffer()
        queue.recheckBuffer()
        assertEquals(1, queue.bufferDepth)
        executor.runNext()
        executor.runNext()

        assertEquals(0, queue.bufferDepth)
        assertEquals(1, delegate.didBufferSnapshotCallCount)
    }

    @Test
    fun `clear removes both buffer and inner queue events`() {
        val fakeInnerQueue = createFakeQueue()
        val queue = createReplayQueue(fakeInnerQueue)

        val delegate = MockReplayBufferDelegate().apply { isBuffering = false }
        queue.bufferDelegate = delegate
        queue.add(createTestEvent("direct_1"))
        assertEquals(1, fakeInnerQueue.events.size)

        delegate.isBuffering = true
        queue.add(createTestEvent("buffered_1"))
        awaitReplayExecutors()
        assertEquals(1, queue.bufferDepth)

        queue.clear()
        awaitReplayExecutors()

        assertEquals(0, queue.bufferDepth)
        assertEquals(0, fakeInnerQueue.events.size)
    }

    @Test
    fun `start and stop delegate to inner queue`() {
        val fakeInnerQueue = createFakeQueue()
        val queue = createReplayQueue(fakeInnerQueue)

        queue.start()
        queue.stop()

        assertEquals(1, fakeInnerQueue.startCallCount)
        assertEquals(1, fakeInnerQueue.stopCallCount)
    }

    @Test
    fun `events go directly to inner queue after buffering disabled even if migration noops`() {
        val fakeInnerQueue = createFakeQueue()
        val queue = createReplayQueue(fakeInnerQueue)
        val delegate = MockReplayBufferDelegate().apply { isBuffering = true }
        queue.bufferDelegate = delegate

        queue.add(createTestEvent("buffered_1"))
        queue.add(createTestEvent("buffered_2"))
        awaitReplayExecutors()
        assertEquals(2, queue.bufferDepth)

        queue.migrateBufferToQueue()
        delegate.isBuffering = false

        queue.add(createTestEvent("direct_1"))

        assertEquals(2, queue.bufferDepth)
        assertEquals(1, fakeInnerQueue.events.size)
        assertEquals("direct_1", fakeInnerQueue.events.first().event)
    }

    @Test
    fun `delegate can disable buffering before later adds`() {
        val innerQueue = createFakeQueue()
        val queue = createReplayQueue(innerQueue)

        val delegate =
            object : PostHogReplayBufferDelegate {
                override var isBuffering: Boolean = true
                override val isActive: Boolean = true

                override fun onReplayBufferSnapshot(replayQueue: PostHogReplayQueue) {
                    if (isBuffering && replayQueue.bufferDepth >= 2) {
                        isBuffering = false
                    }
                }
            }
        queue.bufferDelegate = delegate

        queue.add(createTestEvent("buffered_1"))
        queue.add(createTestEvent("buffered_2"))
        queue.add(createTestEvent("direct_after_disable"))
        awaitReplayExecutors()

        assertEquals(2, queue.bufferDepth)
        assertEquals(1, innerQueue.events.size)
        assertEquals("direct_after_disable", innerQueue.events.first().event)
    }

    private class MaskingDelegate(override var isBuffering: Boolean) : PostHogReplayBufferDelegate {
        override val isActive: Boolean = true
        var captureGeneration: Int? = null
        var generation: Int = 0

        override fun onReplayBufferSnapshot(replayQueue: PostHogReplayQueue) {}

        override fun currentCaptureMaskingGeneration(): Int? = captureGeneration

        override fun isMaskingGenerationStale(generation: Int): Boolean = generation != this.generation

        override fun currentMaskingGeneration(): Int = generation
    }

    @Test
    fun `migrate leaves a buffer captured under an older masking generation for the clear`() {
        val fx = createRealReplayQueue()
        awaitReplayExecutors()
        val delegate = MaskingDelegate(isBuffering = true)
        fx.queue.bufferDelegate = delegate

        delegate.captureGeneration = 0
        fx.queue.add(createTestEvent("old"))
        awaitReplayExecutors()
        delegate.generation = 1
        delegate.captureGeneration = 1
        fx.queue.add(createTestEvent("current"))
        awaitReplayExecutors()

        assertFalse(fx.queue.migrateBufferToQueue())
        awaitReplayExecutors()
        assertEquals(2, fx.queue.bufferDepth)
        assertTrue(eventNamesInDirectory(fx.config, fx.targetDir).isEmpty())

        fx.queue.clearBuffer()
        fx.queue.add(createTestEvent("after_clear"))
        awaitReplayExecutors()

        assertTrue(fx.queue.migrateBufferToQueue())
        awaitReplayExecutors()
        assertEquals(listOf("after_clear"), eventNamesInDirectory(fx.config, fx.targetDir))
    }

    @Test
    fun `buffered add discards a frame whose masking generation went stale before its task ran`() {
        val executor = createPausedExecutor()
        val queue = createReplayQueue(createFakeQueue(), executor = executor)
        executor.runNext()
        val delegate = MaskingDelegate(isBuffering = true)
        queue.bufferDelegate = delegate

        delegate.captureGeneration = 0
        queue.add(createTestEvent("stale"))
        delegate.captureGeneration = null
        delegate.generation = 1
        executor.runNext()

        delegate.captureGeneration = 1
        queue.add(createTestEvent("current"))
        delegate.captureGeneration = null
        queue.add(createTestEvent("unstamped"))
        executor.runNext()
        executor.runNext()

        assertEquals(2, queue.bufferDepth)
    }

    @Test
    fun `direct add discards a frame with a stale masking generation`() {
        val innerQueue = createFakeQueue()
        val queue = createReplayQueue(innerQueue)
        val delegate = MaskingDelegate(isBuffering = false)
        queue.bufferDelegate = delegate
        delegate.generation = 1

        delegate.captureGeneration = 0
        queue.add(createTestEvent("stale"))
        delegate.captureGeneration = 1
        queue.add(createTestEvent("current"))
        delegate.captureGeneration = null
        queue.add(createTestEvent("unstamped"))
        awaitReplayExecutors()

        assertEquals(listOf("current", "unstamped"), innerQueue.events.map { it.event })
    }

    private class DirectReplayHandler : PostHogIntegration, PostHogSessionReplayHandler {
        override fun start(resumeCurrent: Boolean) {}

        override fun stop() {}

        override fun isActive(): Boolean = true

        override fun debugProperties(): Map<String, Any> = emptyMap()

        override fun onEvent(
            event: String,
            properties: Map<String, Any>?,
        ) {}

        override fun onSessionIdChanged() {}
    }

    /**
     * Captures network bodies through a real client whose snapshots go to [queue]. The client's own
     * replay executor stays blocked, so only [queue] and its inner queue can free the body bytes.
     */
    private class BodyCapture(
        val queue: PostHogReplayQueue,
        private val config: PostHogConfig,
        private val postHog: PostHog,
    ) {
        val pendingBytes: Long
            get() = config.replayNetworkCaptureProcessor.pendingBodyBytes

        fun capture(bytes: Int) {
            val start = postHog.getReplayNetworkMirrorState()
            assertTrue(
                postHog.captureWrapperNetworkReplayRecord(
                    requestItem = mapOf("name" to "https://api.example.com", "responseBody" to "x".repeat(bytes)),
                    eventTimestamp = 1L,
                    startState = PostHogWrapperNetworkStartState.ACTIVE,
                    replayActivationGenerationAtStart = start.replayActivationGeneration,
                    stopGenerationAtStart = start.stopGeneration,
                    networkLifecycleGenerationAtStart = start.networkLifecycleGeneration,
                ),
            )
        }
    }

    private fun withBodyCapture(
        innerQueue: FakeQueue,
        executor: ExecutorService,
        test: BodyCapture.() -> Unit,
    ) {
        lateinit var queue: PostHogReplayQueue
        val unblock = CountDownLatch(1)
        val config =
            PostHogConfig(
                PROJECT_TOKEN,
                "http://127.0.0.1:1",
                queueProvider = { config, _, endpoint, _, replayExecutor ->
                    if (endpoint == PostHogApiEndpoint.SNAPSHOT) {
                        replayExecutor.execute { unblock.await() }
                        queue = PostHogReplayQueue(config, innerQueue, tmpDir.newFolder().absolutePath, executor)
                        queue
                    } else {
                        FakeQueue()
                    }
                },
            ).apply {
                preloadFeatureFlags = false
                sessionReplay = true
                cachePreferences =
                    PostHogMemoryPreferences().apply {
                        setValue("capturePerformance", mapOf("network_timing" to true))
                        setValue("sessionReplay", mapOf("networkPayloadCapture" to mapOf("recordBody" to true)))
                    }
                addIntegration(DirectReplayHandler())
            }
        val postHog = PostHog.with(config) as PostHog
        try {
            postHog.startSession()
            BodyCapture(queue, config, postHog).test()
        } finally {
            unblock.countDown()
            postHog.close()
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `a buffered snapshot frees its body bytes only after its write ran`() {
        val executor = createPausedExecutor()
        withBodyCapture(createFakeQueue(), executor) {
            executor.runNext()
            queue.bufferDelegate = MockReplayBufferDelegate().apply { isBuffering = true }

            capture(bytes = 10)
            assertEquals(10L, pendingBytes)

            executor.runNext()
            assertEquals(1, queue.bufferDepth)
            assertEquals(0L, pendingBytes)
        }
    }

    @Test
    fun `a snapshot passed on to the inner queue keeps its body bytes until that queue reports it`() {
        val innerQueue = createFakeQueue()
        val executor = createPausedExecutor()
        withBodyCapture(innerQueue, executor) {
            executor.runNext()
            val delegate = MockReplayBufferDelegate()
            queue.bufferDelegate = delegate

            capture(bytes = 1)
            delegate.isBuffering = true
            capture(bytes = 10)
            delegate.isBuffering = false
            executor.runNext()

            assertEquals(2, innerQueue.events.size)
            assertEquals(11L, pendingBytes)
            innerQueue.events.first().notifyLeftMemory()
            assertEquals(10L, pendingBytes)
            innerQueue.events.last().notifyLeftMemory()
            assertEquals(0L, pendingBytes)
        }
    }

    @Test
    fun `a dropped snapshot frees its body bytes`() {
        val innerQueue = createFakeQueue()
        val executor = createPausedExecutor()
        withBodyCapture(innerQueue, executor) {
            executor.runNext()
            val delegate = MockReplayBufferDelegate().apply { isActive = false }
            queue.bufferDelegate = delegate
            capture(bytes = 10)
            assertEquals(0L, pendingBytes)

            delegate.isBuffering = true
            capture(bytes = 10)
            delegate.isBuffering = false
            assertEquals(10L, pendingBytes)
            executor.runNext()
            assertEquals(0L, pendingBytes)

            val masking = MaskingDelegate(isBuffering = true).apply { captureGeneration = 0 }
            queue.bufferDelegate = masking
            capture(bytes = 10)
            masking.generation = 1
            assertEquals(10L, pendingBytes)
            executor.runNext()
            assertEquals(0L, pendingBytes)

            assertEquals(0, queue.bufferDepth)
            assertTrue(innerQueue.events.isEmpty())
        }
    }

    @Test
    fun `a stopped recording's snapshot frees its body bytes once it is dropped and not when it is persisted`() {
        val innerQueue = createFakeQueue()
        val executor = createPausedExecutor()
        withBodyCapture(innerQueue, executor) {
            executor.runNext()
            val delegate =
                object : PostHogReplayBufferDelegate {
                    override var isBuffering = true
                    override val isActive = true
                    override var finalizingStopEpoch: Long? = queue.bufferEpoch

                    override fun onReplayBufferSnapshot(replayQueue: PostHogReplayQueue) {}
                }
            queue.bufferDelegate = delegate

            capture(bytes = 1)
            delegate.isBuffering = false
            executor.runNext()
            assertEquals(1, innerQueue.events.size)
            assertEquals(1L, pendingBytes)

            delegate.isBuffering = true
            capture(bytes = 10)
            queue.advanceBufferEpoch()
            assertEquals(11L, pendingBytes)
            executor.runNext()
            assertEquals(1L, pendingBytes)

            capture(bytes = 10)
            assertEquals(1L, pendingBytes)
            assertEquals(1, innerQueue.events.size)
        }
    }

    @Test
    fun `a snapshot frees its body bytes when the executor refuses it or the delegate throws`() {
        val executor = createPausedExecutor()
        var refuse = false
        val refusingExecutor =
            object : ExecutorService by executor {
                override fun execute(command: Runnable) {
                    if (refuse) throw RejectedExecutionException("refused")
                    executor.execute(command)
                }
            }
        withBodyCapture(createFakeQueue(), refusingExecutor) {
            executor.runNext()
            var throwing = false
            queue.bufferDelegate =
                object : PostHogReplayBufferDelegate {
                    override val isBuffering: Boolean
                        get() = if (throwing) throw IllegalStateException("delegate failed") else true
                    override val isActive = true

                    override fun onReplayBufferSnapshot(replayQueue: PostHogReplayQueue) {}
                }

            capture(bytes = 10)
            assertEquals(10L, pendingBytes)
            throwing = true
            assertFailsWith<IllegalStateException> { executor.runNext() }
            assertEquals(0L, pendingBytes)

            assertFailsWith<IllegalStateException> { queue.add(createTestEvent()) }
            capture(bytes = 10)
            assertEquals(0L, pendingBytes)

            throwing = false
            refuse = true
            capture(bytes = 10)
            assertEquals(0L, pendingBytes)
        }
    }

    @Test
    fun `willBufferSnapshot runs on the add caller before the snapshot reaches the buffer and only while buffering`() {
        val executor = createPausedExecutor()
        val innerQueue = createFakeQueue()
        val queue = createReplayQueue(innerQueue, executor = executor)
        executor.runNext()
        val bufferDepthsAtNotice = mutableListOf<Int>()
        val delegate =
            object : PostHogReplayBufferDelegate {
                override var isBuffering: Boolean = true
                override val isActive: Boolean = true

                override fun onReplayBufferSnapshot(replayQueue: PostHogReplayQueue) {}

                override fun willBufferSnapshot() {
                    bufferDepthsAtNotice.add(queue.bufferDepth)
                }
            }
        queue.bufferDelegate = delegate

        queue.add(createTestEvent("buffered"))
        assertEquals(listOf(0), bufferDepthsAtNotice)
        executor.runNext()
        assertEquals(1, queue.bufferDepth)

        delegate.isBuffering = false
        queue.add(createTestEvent("direct"))

        assertEquals(listOf(0), bufferDepthsAtNotice)
        assertEquals(listOf("direct"), innerQueue.events.map { it.event })
    }
}
