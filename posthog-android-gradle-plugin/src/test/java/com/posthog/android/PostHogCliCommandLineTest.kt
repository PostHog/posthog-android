package com.posthog.android

import org.junit.Test
import kotlin.test.assertEquals

internal class PostHogCliCommandLineTest {
    private val args = listOf("error-tracking", "upload", "mapping.txt", "--kind", "proguard")

    @Test
    fun `runs the CLI directly outside Windows`() {
        assertEquals(
            listOf("/usr/local/bin/hog") + args,
            postHogCliCommandLine("/usr/local/bin/hog", args, isWindows = false),
        )
    }

    @Test
    fun `runs a bare CLI name through cmd on Windows`() {
        // cmd resolves hog to hog.exe or the npm hog.cmd shim
        assertEquals(
            listOf("cmd", "/c", "hog") + args,
            postHogCliCommandLine("hog", args, isWindows = true),
        )
    }

    @Test
    fun `runs an exe directly on Windows`() {
        val exe = "C:\\Program Files\\PostHog\\hog.EXE"
        assertEquals(
            listOf(exe) + args,
            postHogCliCommandLine(exe, args, isWindows = true),
        )
    }
}
