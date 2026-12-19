package com.posthog.server

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.io.File
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertTrue

internal class FixtureRun(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val batches: List<BatchRequest>,
    val exitedAtMs: Long,
) {
    fun eventNames(): List<String> = batches.flatMap { it.batch }.map { it.get("event").asString }
}

private fun drainAsync(stream: InputStream): Pair<AtomicReference<String>, Thread> {
    val content = AtomicReference("")
    val reader =
        Thread { content.set(stream.bufferedReader().readText()) }.apply {
            isDaemon = true
            start()
        }
    return content to reader
}

/** Runs the `main` of [fixture] in a new JVM against a local server that answers each batch with [response]. */
internal fun runFixture(
    fixture: Class<*>,
    scenario: String,
    response: () -> MockResponse = { MockResponse().setResponseCode(200) },
    terminateAfterMs: Long? = null,
): FixtureRun {
    val batches = CopyOnWriteArrayList<BatchRequest>()
    val server = MockWebServer()
    server.dispatcher =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path?.contains("/batch") != true) {
                    return MockResponse().setResponseCode(200)
                }
                batches.add(request.parseBatch())
                return response()
            }
        }
    server.start()

    try {
        val javaBin = File(File(System.getProperty("java.home"), "bin"), "java").absolutePath
        val process =
            ProcessBuilder(
                javaBin,
                "-cp",
                System.getProperty("java.class.path"),
                fixture.name,
                server.url("/").toString(),
                scenario,
            ).start()

        // Drain both streams on their own threads so a fixture that fails to exit hits the timed
        // wait below instead of hanging this thread in readText().
        val stdout = drainAsync(process.inputStream)
        val stderr = drainAsync(process.errorStream)
        if (terminateAfterMs != null) {
            Thread.sleep(terminateAfterMs)
            process.destroy()
        }
        val exited = process.waitFor(60, TimeUnit.SECONDS)
        val exitedAtMs = System.currentTimeMillis()
        if (!exited) {
            process.destroyForcibly()
            process.waitFor(10, TimeUnit.SECONDS)
        }
        stdout.second.join(5_000)
        stderr.second.join(5_000)
        assertTrue(exited, "Fixture JVM did not exit in time; stderr was: ${stderr.first.get()}")

        return FixtureRun(process.exitValue(), stdout.first.get(), stderr.first.get(), batches.toList(), exitedAtMs)
    } finally {
        server.shutdown()
    }
}
