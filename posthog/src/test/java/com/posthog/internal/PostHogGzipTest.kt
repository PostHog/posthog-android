package com.posthog.internal

import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

internal class PostHogGzipTest {
    @Test
    fun `gzip produces a stream that decodes to the input`() {
        val input = "{\"event\":\"€ test\"}".repeat(1000).toByteArray(Charsets.UTF_8)

        val output = gzip(input)

        assertTrue(output.size < input.size)
        assertContentEquals(input, GZIPInputStream(output.inputStream()).readBytes())
    }
}
