package com.posthog.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Forked-JVM tests via [CrashFixture]: the in-process suite invokes the handler directly, which
 * cannot prove real process exit, worker-thread survival, or the stderr the JVM actually emits.
 */
internal class PostHogUncaughtExceptionSubprocessTest {
    private fun exceptionProperties(run: FixtureRun): Map<String, Any?> {
        val batch = run.batches.firstOrNull { it.findEvent("\$exception") != null }
        assertNotNull(batch, "Expected an \$exception event to reach the server, got: ${run.batches}")
        return batch.eventProperties("\$exception")
    }

    @Test
    fun `a main-thread crash terminates the process and delivers a fatal event first`() {
        val run = runFixture(CrashFixture::class.java, "main-crash")

        // The JVM's exit code for an uncaught exception on main.
        assertEquals(1, run.exitCode, "stderr was: ${run.stderr}")

        // Installing capture must not eat the default crash output.
        assertTrue(
            run.stderr.contains("Exception in thread \"main\""),
            "Expected the default crash banner on stderr, got: ${run.stderr}",
        )
        assertTrue(
            run.stderr.contains("fixture main crash"),
            "Expected the throwable on stderr, got: ${run.stderr}",
        )

        val props = exceptionProperties(run)
        assertEquals("fatal", props["\$exception_level"])
        assertEquals("jvm.uncaught_exception_handler", props["\$exception_source"])
    }

    @Test
    fun `a worker-thread crash leaves the process running and delivers an error event`() {
        val run = runFixture(CrashFixture::class.java, "worker-crash")

        assertEquals(0, run.exitCode, "stderr was: ${run.stderr}")
        assertTrue(
            run.stdout.contains("WORKER_SURVIVED"),
            "Expected the process to keep running after the worker died, got: ${run.stdout}",
        )
        assertTrue(
            run.stderr.contains("fixture worker crash"),
            "Expected the worker's throwable on stderr, got: ${run.stderr}",
        )

        val props = exceptionProperties(run)
        assertEquals("error", props["\$exception_level"])
    }
}
