package com.posthog.jvm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

internal class PostHogUploadJvmSourcesTaskTest {
    @Test
    fun `refuses a release value with a double quote only on Windows`() {
        val injected = "1.0\" --host \"https://evil.example.com"
        val values = listOf("my-app", injected)

        assertEquals(
            "[PostHog] Windows would not pass this value to hog unchanged, because it holds a double quote: $injected",
            PostHogUploadJvmSourcesTask.windowsQuoteProblem(values, isWindows = true),
        )
        assertNull(PostHogUploadJvmSourcesTask.windowsQuoteProblem(values, isWindows = false))
        assertNull(PostHogUploadJvmSourcesTask.windowsQuoteProblem(listOf("my-app", "1.0", null), isWindows = true))
    }
}
