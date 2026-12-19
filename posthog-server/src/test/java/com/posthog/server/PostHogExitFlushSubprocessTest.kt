package com.posthog.server

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Forked-JVM tests via [ExitFixture]: a shutdown hook only runs when a real process ends. */
internal class PostHogExitFlushSubprocessTest {
    private val threeEvents = listOf("event_0", "event_1", "event_2")

    private fun run(
        scenario: String,
        response: () -> MockResponse = { MockResponse().setResponseCode(200) },
        terminateAfterMs: Long? = null,
    ) = runFixture(ExitFixture::class.java, scenario, response, terminateAfterMs)

    private fun noResponse() = MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)

    private fun FixtureRun.exitDelayMs(): Long =
        exitedAtMs - stdout.lines().first { it.startsWith(ExitFixture.MAIN_ENDED) }.removePrefix(ExitFixture.MAIN_ENDED).toLong()

    @Test
    fun `a natural exit without close delivers the queued events and exits 0`() {
        val run = run("natural")

        assertEquals(threeEvents, run.eventNames())
        assertEquals(0, run.exitCode, "stderr was: ${run.stderr}")
    }

    @Test
    fun `an endpoint that never answers delays the exit by the limit only`() {
        val run = run("natural", ::noResponse)

        assertTrue(run.exitDelayMs() in 4_500..8_000, "Exit took ${run.exitDelayMs()} ms")
        assertEquals(0, run.exitCode, "stderr was: ${run.stderr}")
    }

    @Test
    fun `several clients on an endpoint that never answers share the time`() {
        val run = run("many", ::noResponse)

        assertEquals(5, run.batches.size)
        assertTrue(run.exitDelayMs() in 4_500..8_000, "Exit took ${run.exitDelayMs()} ms")
    }

    @Test
    fun `a failing endpoint gets one request and does not delay the exit`() {
        val run = run("natural", { MockResponse().setResponseCode(500) })

        assertEquals(1, run.batches.size)
        assertTrue(run.exitDelayMs() < 4_000, "Exit took ${run.exitDelayMs()} ms")
        assertEquals(0, run.exitCode, "stderr was: ${run.stderr}")
    }

    @Test
    fun `System exit keeps its status and delivers the queued events`() {
        val run = run("exit-4")

        assertEquals(threeEvents, run.eventNames())
        assertEquals(4, run.exitCode, "stderr was: ${run.stderr}")
    }

    @Test
    fun `SIGTERM keeps its status and delivers the queued events`() {
        val run = run("sigterm", terminateAfterMs = 3_000)

        assertEquals(threeEvents, run.eventNames())
        assertEquals(143, run.exitCode, "stderr was: ${run.stderr}")
    }

    @Test
    fun `an exit during close still delivers the events close had not sent yet`() {
        val run = run("exit-during-close", { MockResponse().setResponseCode(200).setHeadersDelay(700, TimeUnit.MILLISECONDS) })

        assertEquals(threeEvents, run.eventNames())
        assertEquals(0, run.exitCode, "stderr was: ${run.stderr}")
    }

    @Test
    fun `an interrupt during close still delivers the events close had not sent yet`() {
        val run = run("interrupted-close", { MockResponse().setResponseCode(200).setHeadersDelay(700, TimeUnit.MILLISECONDS) })

        assertEquals(threeEvents, run.eventNames())
        assertEquals(0, run.exitCode, "stderr was: ${run.stderr}")
    }

    @Test
    fun `an interrupt during close on an already interrupted thread still delivers the events close had not sent yet`() {
        val run = run("reinterrupted-close", { MockResponse().setResponseCode(200).setHeadersDelay(700, TimeUnit.MILLISECONDS) })

        assertEquals(threeEvents, run.eventNames())
        assertEquals(0, run.exitCode, "stderr was: ${run.stderr}")
    }

    @Test
    fun `a crash without capture keeps its status and output and delivers the queued events`() {
        val run = run("crash")

        assertEquals(threeEvents, run.eventNames())
        assertEquals(1, run.exitCode)
        assertTrue(run.stderr.contains("fixture main crash"), "stderr was: ${run.stderr}")
    }

    @Test
    fun `an opted out client sends nothing at exit`() {
        val run = run("opt-out")

        assertEquals(emptyList(), run.eventNames())
        assertEquals(0, run.exitCode, "stderr was: ${run.stderr}")
    }

    @Test
    fun `close from a shutdown hook of the app sends each event once`() {
        val run = run("app-hook-closes")

        assertEquals(threeEvents, run.eventNames())
        assertEquals(0, run.exitCode, "stderr was: ${run.stderr}")
        assertEquals("", run.stderr)
    }

    @Test
    fun `setup from a shutdown hook of the app still works`() {
        val run = run("app-hook-sets-up")

        assertEquals(threeEvents, run.eventNames())
        assertEquals(0, run.exitCode, "stderr was: ${run.stderr}")
        assertEquals("", run.stderr)
    }
}
