package com.posthog

import com.posthog.internal.PostHogContext
import com.posthog.internal.PostHogSerializer
import com.posthog.internal.parseISO8601Date
import com.posthog.internal.replay.PostHogReplayNetworkCaptureProcessor
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.GzipSource
import okio.buffer
import java.lang.RuntimeException
import java.util.Date
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public const val PROJECT_TOKEN: String = "_6SG-F7I1vCuZ-HdJL3VZQqjBlaSb1_20hDPwqMNnGI"

public fun ExecutorService.shutdownAndAwaitTermination() {
    shutdown() // Disable new tasks from being submitted
    try {
        // Wait a while for existing tasks to terminate
        if (!awaitTermination(60, TimeUnit.SECONDS)) {
            shutdownNow() // Cancel currently executing tasks
            // Wait a while for tasks to respond to being cancelled
            if (!awaitTermination(
                    60,
                    TimeUnit.SECONDS,
                )
            ) {
                throw RuntimeException("Pool did not terminate")
            }
        }
    } catch (ie: InterruptedException) {
        // (Re-)Cancel if current thread also interrupted
        shutdownNow()
        // Preserve interrupt status
        Thread.currentThread().interrupt()
    }
}

public fun ExecutorService.awaitExecution() {
    // instead of using shutdownAndAwaitTermination which shutdown the executor
    // we schedule a task to be run and await for it to be completed
    submit {}.get()
}

/** A body byte release takes two tasks, the second queued by the first, so one barrier is not enough. */
internal fun ExecutorService.awaitReplayWrites() {
    repeat(2) { awaitExecution() }
}

/** Runs [block] while a task holds this single-threaded replay executor. */
internal fun ExecutorService.whileReplayQueueBlocked(
    awaitWrites: Boolean = true,
    block: () -> Unit,
) {
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
    execute {
        started.countDown()
        release.await()
    }
    try {
        assertTrue(started.await(5, TimeUnit.SECONDS))
        block()
    } finally {
        release.countDown()
    }
    if (awaitWrites) awaitReplayWrites()
}

internal fun assertRetained(
    processor: PostHogReplayNetworkCaptureProcessor,
    records: Int,
    bytes: Long,
) {
    assertEquals(records, processor.pendingRecordCount)
    assertEquals(bytes, processor.pendingBodyBytes)
}

public val date: Date = parseISO8601Date("2023-09-20T11:58:49.000Z")!!
public const val EVENT: String = "event"
public const val DISTINCT_ID: String = "distinctId"
public const val ANON_ID: String = "anonId"
public val groups: Map<String, String> = mapOf("group1" to "theValue")
public val userProps: Map<String, Any> = mapOf("user1" to "theValue")
public val userPropsOnce: Map<String, Any> = mapOf("logged" to true)
public val groupProps: Map<String, Any> = mapOf("premium" to true)
public val props: Map<String, Any> = mapOf<String, Any>("prop" to "value")
public val uuid: UUID = UUID.fromString("8c04e5c1-8f6e-4002-96fd-1804799b6ffe")

public fun generateEvent(
    eventName: String? = null,
    givenUuuid: UUID? = null,
): PostHogEvent {
    return PostHogEvent(
        eventName ?: EVENT,
        distinctId = DISTINCT_ID,
        properties = props.toMutableMap(),
        timestamp = date,
        uuid = givenUuuid ?: uuid,
    )
}

public fun mockHttp(
    total: Int = 1,
    response: MockResponse =
        MockResponse()
            .setBody(""),
): MockWebServer {
    val mock = MockWebServer()
    mock.start()
    for (i in 1..total) {
        mock.enqueue(response)
    }
    return mock
}

public fun Buffer.unGzip(): String {
    return GzipSource(this).use { source ->
        source.buffer().use { bufferedSource -> bufferedSource.readUtf8() }
    }
}

/** The events of a capture v1 request [body], as sent on the wire. */
@Suppress("UNCHECKED_CAST")
public fun captureV1Events(body: String): List<Map<String, Any?>> {
    val parsed = PostHogSerializer(PostHogConfig(PROJECT_TOKEN)).deserialize<Map<String, Any?>>(body.reader())
    return parsed["batch"] as List<Map<String, Any?>>
}

public class TestPostHogContext : PostHogContext {
    override fun getStaticContext(): Map<String, Any> =
        mapOf(
            "\$app_version" to "1.0.0",
            "\$app_build" to "100",
            "\$app_namespace" to "my-namespace",
            "\$os_name" to "Android",
            "\$os_version" to "13",
            "\$device_type" to "Mobile",
        )

    override fun getDynamicContext(): Map<String, Any> = emptyMap()

    override fun getSdkInfo(): Map<String, Any> =
        mapOf(
            "\$lib" to "posthog-android",
            "\$lib_version" to "1.2.3",
        )
}
