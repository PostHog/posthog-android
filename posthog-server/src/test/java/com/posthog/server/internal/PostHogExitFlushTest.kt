package com.posthog.server.internal

import com.posthog.PostHogConfig
import com.posthog.PostHogEvent
import com.posthog.PostHogIntegration
import com.posthog.internal.PostHogQueueInterface
import com.posthog.server.PostHog
import com.posthog.server.TestLogger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class PostHogExitFlushTest {
    private val logger = TestLogger()
    private val config = PostHogConfig("some_api_key").also { it.logger = logger }

    private class FakeQueue(private val onFlush: () -> Unit) : PostHogQueueInterface<PostHogEvent> {
        override val size: Int = 0

        override fun add(record: PostHogEvent) = Unit

        override fun flush() = onFlush()

        override fun start() = Unit

        override fun stop() = Unit

        override fun clear() = Unit
    }

    private fun runHook(onFlush: () -> Unit) {
        val hook = assertNotNull(addExitFlushHook(FakeQueue(onFlush), config))
        removeExitFlushHook(hook)
        hook.start()
        hook.join()
    }

    private fun PostHog.exitFlushHook(): Thread? =
        PostHog::class.java.getDeclaredField("exitFlushHook").apply { isAccessible = true }.get(this) as Thread?

    private fun serverConfig(apiKey: String) = com.posthog.server.PostHogConfig.builder(apiKey).host("http://localhost:1").build()

    @Test
    fun `a flush that throws is logged and does not escape the hook`() {
        runHook { throw IllegalStateException("flush failed") }

        assertTrue(logger.containsLog("flush failed"), "Logs were: ${logger.logs}")
    }

    @Test
    fun `an opted out client does not flush`() {
        var flushes = 0
        config.optOut = true

        runHook { flushes++ }

        assertEquals(0, flushes)
    }

    @Test
    fun `close removes the hook`() {
        val postHog = PostHog().apply { setup(serverConfig("exit_flush_key")) }
        val hook = assertNotNull(postHog.exitFlushHook())

        postHog.close()

        assertFalse(Runtime.getRuntime().removeShutdownHook(hook))
        assertNull(postHog.exitFlushHook())
    }

    @Test
    fun `close on an already interrupted thread still removes the hook`() {
        val postHog = PostHog().apply { setup(serverConfig("exit_flush_key")) }
        val hook = assertNotNull(postHog.exitFlushHook())

        var keptInterrupt = false
        Thread.currentThread().interrupt()
        try {
            postHog.close()
        } finally {
            keptInterrupt = Thread.interrupted()
        }

        assertTrue(keptInterrupt, "Expected close to keep the interrupt flag")
        assertFalse(Runtime.getRuntime().removeShutdownHook(hook))
        assertNull(postHog.exitFlushHook())
    }

    @Test
    fun `an interrupt after the shutdown flush finished still removes the hook`() {
        val interruptAfterFlush =
            object : PostHogIntegration {
                override fun uninstall() = Thread.currentThread().interrupt()
            }
        val postHog =
            PostHog().apply {
                setup(serverConfig("exit_flush_key").apply { addIntegration(interruptAfterFlush) })
            }
        val hook = assertNotNull(postHog.exitFlushHook())

        try {
            postHog.close()
        } finally {
            Thread.interrupted()
        }

        assertFalse(Runtime.getRuntime().removeShutdownHook(hook))
        assertNull(postHog.exitFlushHook())
    }

    @Test
    fun `a second setup keeps the one hook and a setup after close adds a new one`() {
        val postHog = PostHog().apply { setup(serverConfig("exit_flush_key")) }
        val first = postHog.exitFlushHook()

        postHog.setup(serverConfig("exit_flush_key"))
        assertEquals(first, postHog.exitFlushHook())

        postHog.close()
        postHog.setup(serverConfig("exit_flush_key"))
        val second = assertNotNull(postHog.exitFlushHook())
        assertTrue(second !== first)
        postHog.close()
    }

    @Test
    fun `a client that setup rejected gets no hook`() {
        listOf("  ", "phx_personal_key").forEach { apiKey ->
            val postHog = PostHog().apply { setup(serverConfig(apiKey)) }
            assertNull(postHog.exitFlushHook())
            postHog.close()
        }
    }
}
