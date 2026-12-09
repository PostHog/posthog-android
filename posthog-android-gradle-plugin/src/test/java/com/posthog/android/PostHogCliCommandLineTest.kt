package com.posthog.android

import org.gradle.api.GradleException
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
    fun `runs a bare CLI name through the system cmd on Windows`() {
        // cmd resolves hog to hog.exe or the npm hog.cmd shim
        assertEquals(
            listOf("D:\\Windows\\System32\\cmd.exe", "/d", "/v:off", "/c", "hog") + args,
            postHogCliCommandLine("hog", args, isWindows = true, systemRoot = "D:\\Windows"),
        )
        assertEquals(
            listOf("C:\\Windows\\System32\\cmd.exe", "/d", "/v:off", "/c", "hog") + args,
            postHogCliCommandLine("hog", args, isWindows = true, systemRoot = null),
        )
        assertEquals(mapOf("NoDefaultCurrentDirectoryInExePath" to "1"), cmdEnvironment("hog", isWindows = true))
        assertEquals(emptyMap(), cmdEnvironment("C:\\hog.exe", isWindows = true))
        assertEquals(emptyMap(), cmdEnvironment("/usr/local/bin/hog", isWindows = false))
    }

    @Test
    fun `runs an exe directly on Windows`() {
        val exe = "C:\\Program Files\\PostHog\\hog.EXE"
        assertEquals(
            listOf(exe) + args,
            postHogCliCommandLine(exe, args, isWindows = true),
        )
    }

    @Test
    fun `refuses an argument that cmd would run or expand`() {
        for (unsafe in listOf("v1&whoami", "C:\\work\\R&D\\src", "a|b", "a>b", "%PATH%", "C:\\a b\\%PATH%", "say \"hi\"", "a^b", "a\nb")) {
            val error =
                assertFailsWith<GradleException> {
                    postHogCliCommandLine("hog", listOf("--release-version", unsafe), isWindows = true)
                }
            assertTrue(error.message!!.contains("\"$unsafe\""), error.message)
            assertTrue(error.message!!.contains("hog.exe"), error.message)
        }
        assertNull(cmdProblem("hog", listOf("C:\\My Projects\\app (1)\\src", "1.2.3+build.4", "1.0(5)"), isWindows = true))
        // ProcessBuilder quotes a value with a space, and cmd passes operators inside quotes on as
        // they are. It expands !NAME! only with delayed expansion, which /v:off keeps off.
        assertNull(
            cmdProblem("hog", listOf("C:\\Users\\Jane\\OneDrive - Smith & Co\\app", "v1!", "100%"), isWindows = true),
        )
        // An exe runs without cmd, so the same value reaches it unchanged.
        assertEquals(
            listOf("C:\\hog.exe", "--release-version", "v1&whoami"),
            postHogCliCommandLine("C:\\hog.exe", listOf("--release-version", "v1&whoami"), isWindows = true),
        )
    }

    @Test
    fun `refuses a cmd executable path that cmd would run or expand`() {
        val unsafeExecutable = "C:\\work\\R&D\\hog.cmd"
        val error =
            assertFailsWith<GradleException> {
                postHogCliCommandLine(unsafeExecutable, args, isWindows = true)
            }
        assertTrue(error.message!!.contains(unsafeExecutable), error.message)
        assertTrue(error.message!!.contains("hog.exe"), error.message)
    }

    @Test
    fun `refuses a cmd executable path with a space next to an argument with a space`() {
        val spaced = "C:\\Users\\Jane Doe\\npm\\hog.cmd"
        val spacedArgs = listOf("error-tracking", "process", "C:\\Users\\Jane Doe\\src")

        assertFailsWith<GradleException> {
            postHogCliCommandLine(spaced, spacedArgs, isWindows = true)
        }
        assertEquals(
            listOf("C:\\Windows\\System32\\cmd.exe", "/d", "/v:off", "/c", spaced) + args,
            postHogCliCommandLine(spaced, args, isWindows = true, systemRoot = "C:\\Windows"),
        )
        assertNull(cmdProblem(spaced, spacedArgs, isWindows = false))

        // ProcessBuilder quotes a value with a no-break space as it quotes one with a space.
        assertFailsWith<GradleException> {
            postHogCliCommandLine(spaced, listOf("--release-name=demo\u00a0app"), isWindows = true)
        }
        assertFailsWith<GradleException> {
            postHogCliCommandLine("C:\\Users\\Jane\u00a0Doe\\npm\\hog.cmd", spacedArgs, isWindows = true)
        }
        // Older JDK 8 builds leave such a value unquoted, so an operator in it is still refused.
        assertFailsWith<GradleException> {
            postHogCliCommandLine("hog", listOf("--release-name=demo\u00a0&whoami"), isWindows = true)
        }
    }

    @Test
    fun `refuses a cmd executable path with a space and a character that makes cmd drop its quotes`() {
        assertFailsWith<GradleException> {
            postHogCliCommandLine("C:\\Users\\Jane (Work)\\npm\\hog.cmd", args, isWindows = true)
        }
        assertNull(cmdProblem("C:\\Users\\Jane(Work)\\npm\\hog.cmd", args, isWindows = true))
        assertFailsWith<GradleException> {
            postHogCliCommandLine("C:\\tools\u00a0(x86)\\hog.cmd", args, isWindows = true)
        }
    }
}
