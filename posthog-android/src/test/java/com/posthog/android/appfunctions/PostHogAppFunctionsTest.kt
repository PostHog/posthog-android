package com.posthog.android.appfunctions

import android.app.appfunctions.AppFunctionException
import android.app.appfunctions.ExecuteAppFunctionRequest
import android.app.appfunctions.ExecuteAppFunctionResponse
import android.os.OutcomeReceiver
import com.posthog.PostHog
import com.posthog.PostHogConfig
import com.posthog.PostHogInterface
import com.posthog.android.createPostHogFake
import com.posthog.internal.PostHogDateProvider
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import java.util.concurrent.CancellationException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame

// Same simple name as the androidx class, which the SDK matches by name.
private class AppFunctionInvalidArgumentException : RuntimeException()

internal class PostHogAppFunctionsTest {
    private val fake = createPostHogFake()

    @AfterTest
    fun tearDown() {
        PostHog.resetSharedInstance()
    }

    @Test
    fun `captureAppFunction captures success and returns the block result`() {
        val result = PostHogAppFunctions.captureAppFunction("createNote") { "note-1" }

        assertEquals("note-1", result)
        assertEquals("\$app_action_invoked", fake.event)
        val props = fake.properties!!
        assertEquals("createNote", props["\$app_action_name"])
        assertEquals("success", props["\$app_action_outcome"])
        assertEquals(false, props["\$app_action_is_error"])
        assertEquals("app_function", props["\$app_action_surface"])
        assertNull(props["\$app_action_parameters"])
        assertNull(props["\$app_action_error_type"])
        assertEquals(1, fake.flushes)
    }

    @Test
    fun `captureAppFunction rethrows the same exception and records its type`() {
        val error = IllegalStateException("boom")

        val thrown = assertFailsWith<IllegalStateException> { PostHogAppFunctions.captureAppFunction("deleteNote") { throw error } }

        assertSame(error, thrown)
        assertEquals(true, fake.properties!!["\$app_action_is_error"])
        assertEquals("IllegalStateException", fake.properties!!["\$app_action_error_type"])
    }

    @Test
    fun `captureAppFunction captures when the block returns early`() {
        assertEquals("empty", createNote(""))
        assertEquals("\$app_action_invoked", fake.event)
        assertEquals(false, fake.properties!!["\$app_action_is_error"])
        assertEquals(1, fake.flushes)
    }

    @Test
    fun `captureAppFunction labels androidx exceptions and cancellation like the platform path`() {
        assertFailsWith<AppFunctionInvalidArgumentException> {
            PostHogAppFunctions.captureAppFunction("deleteNote") { throw AppFunctionInvalidArgumentException() }
        }
        assertEquals("invalid_argument", fake.properties!!["\$app_action_error_type"])

        assertFailsWith<CancellationException> {
            PostHogAppFunctions.captureAppFunction("deleteNote") { throw CancellationException() }
        }
        assertEquals("cancelled", fake.properties!!["\$app_action_outcome"])
        assertEquals(false, fake.properties!!["\$app_action_is_error"])
        assertNull(fake.properties!!["\$app_action_error_type"])
    }

    @Test
    fun `captureAppFunction records an anonymous exception by its class name`() {
        assertFailsWith<RuntimeException> { PostHogAppFunctions.captureAppFunction("deleteNote") { throw object : RuntimeException() {} } }

        assertEquals(true, (fake.properties!!["\$app_action_error_type"] as String).startsWith("com.posthog.android.appfunctions."))
    }

    @Test
    fun `captureAppFunction records parameters only when passed`() {
        PostHogAppFunctions.captureAppFunction("createNote", parameters = mapOf("title" to "groceries")) { }

        assertEquals(mapOf("title" to "groceries"), fake.properties!!["\$app_action_parameters"])
    }

    @Test
    fun `captureAppFunction captures with the given instance`() {
        val other = mock<PostHogInterface>()

        PostHogAppFunctions.captureAppFunction("createNote", postHog = other) { }

        verify(
            other,
        ).capture(eq("\$app_action_invoked"), anyOrNull(), any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertNull(fake.event)
    }

    @Test
    fun `captureAppFunction times the call with the configured date provider`() {
        val dateProvider = mock<PostHogDateProvider> { on { nanoTime() } doReturn 1_000_000_000L doReturn 1_250_000_000L }
        val config = PostHogConfig("key").apply { this.dateProvider = dateProvider }
        val other = mock<PostHogInterface> { on { getConfig<PostHogConfig>() } doReturn config }

        PostHogAppFunctions.captureAppFunction("createNote", postHog = other) { }

        val props = argumentCaptor<Map<String, Any>>()
        verify(other).capture(any(), anyOrNull(), props.capture(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
        assertEquals(250L, props.firstValue["\$app_action_duration_ms"])
    }

    @Test
    fun `captureAppFunction with a request forwards the result and records the caller and parameters`() {
        val callback = mock<OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException>>()
        val response = mock<ExecuteAppFunctionResponse>()

        PostHogAppFunctions
            .captureAppFunction(request("platformEcho"), "com.google.android.apps.bard", callback, parameters = mapOf("message" to "hi"))
            .onResult(response)

        verify(callback).onResult(response)
        val props = fake.properties!!
        assertEquals("platformEcho", props["\$app_action_name"])
        assertEquals("com.google.android.apps.bard", props["\$app_action_caller_package"])
        assertEquals(mapOf("message" to "hi"), props["\$app_action_parameters"])
        assertEquals(false, props["\$app_action_is_error"])
    }

    @Test
    fun `captureAppFunction with a request forwards the error and records its code`() {
        val callback = mock<OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException>>()
        val error = mock<AppFunctionException> { on { errorCode } doReturn AppFunctionException.ERROR_INVALID_ARGUMENT }

        PostHogAppFunctions.captureAppFunction(request("platformEcho"), "", callback).onError(error)

        verify(callback).onError(error)
        assertEquals("error", fake.properties!!["\$app_action_outcome"])
        assertEquals(true, fake.properties!!["\$app_action_is_error"])
        assertEquals("invalid_argument", fake.properties!!["\$app_action_error_type"])
        assertFalse(fake.properties!!.containsKey("\$app_action_caller_package"))
    }

    @Test
    fun `captureAppFunction with a request records a cancel once and forwards every outcome`() {
        val callback = mock<OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException>>()
        val cancelled = mock<AppFunctionException> { on { errorCode } doReturn AppFunctionException.ERROR_CANCELLED }
        val response = mock<ExecuteAppFunctionResponse>()

        val captured = PostHogAppFunctions.captureAppFunction(request("platformEcho"), "", callback)
        captured.onError(cancelled)
        captured.onResult(response)

        verify(callback).onError(cancelled)
        verify(callback).onResult(response)
        assertEquals(1, fake.captures)
        assertEquals("cancelled", fake.properties!!["\$app_action_outcome"])
        assertEquals(false, fake.properties!!["\$app_action_is_error"])
    }

    @Test
    fun `captureAppFunction with a request still forwards the outcome when capture throws`() {
        val callback = mock<OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException>>()
        val response = mock<ExecuteAppFunctionResponse>()
        val failing =
            mock<PostHogInterface> {
                on { capture(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull()) } doThrow
                    IllegalStateException()
            }

        PostHogAppFunctions.captureAppFunction(request("platformEcho"), "com.android.shell", callback, postHog = failing).onResult(response)

        verify(callback).onResult(response)
    }

    private fun createNote(title: String): String {
        return PostHogAppFunctions.captureAppFunction("createNote") {
            if (title.isBlank()) return "empty"
            "note"
        }
    }

    private fun request(id: String): ExecuteAppFunctionRequest = mock { on { functionIdentifier } doReturn id }
}
