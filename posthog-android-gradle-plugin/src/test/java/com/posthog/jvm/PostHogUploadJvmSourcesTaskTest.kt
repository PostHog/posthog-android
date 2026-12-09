package com.posthog.jvm

import org.apache.tools.ant.taskdefs.condition.Os
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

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

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `a hog --version that does not finish fails after the timeout`() {
        val hog = fakeHog("echo 'hog 1.2.0'\nexec sleep 60")

        val started = System.nanoTime()
        val e =
            assertFailsWith<IOException> {
                PostHogUploadJvmSourcesTask.runHogVersion(listOf(hog.path, "--version"), temp.root, environment(), timeoutMillis = 2_000)
            }

        assertEquals("`hog --version` did not finish in 2 seconds", e.message)
        assertTrue(System.nanoTime() - started < 20_000_000_000L, "waited for the fake hog to finish")
    }

    @Test
    fun `a hog --version that reads its input gets none`() {
        val hog = fakeHog("read line\necho 'hog 1.2.0'")

        assertEquals(
            0 to listOf("hog 1.2.0"),
            PostHogUploadJvmSourcesTask.runHogVersion(listOf(hog.path, "--version"), temp.root, environment(), timeoutMillis = 10_000),
        )
    }

    @Test
    fun `opens the jar at a path with an exclamation mark, not the archive before it`() {
        val libs = temp.newFolder("libs")
        val outer = jar(libs.resolve("lib.jar"))
        val inner = jar(libs.resolve("lib.jar!").apply { mkdirs() }.resolve("app.jar"))

        PostHogUploadJvmSourcesTask.openJar(inner).use { Files.write(it.getPath("added.txt"), byteArrayOf(1)) }

        assertEquals(listOf("a.class", "added.txt"), entries(inner))
        assertEquals(listOf("a.class"), entries(outer))
    }

    private fun jar(file: File): File {
        ZipOutputStream(file.outputStream()).use {
            it.putNextEntry(ZipEntry("a.class"))
            it.write(byteArrayOf(0))
        }
        return file
    }

    private fun entries(jar: File): List<String> = ZipFile(jar).use { zip -> zip.entries().toList().map { it.name }.sorted() }

    private fun fakeHog(script: String): File {
        assumeFalse("The fake hog is a shell script", Os.isFamily(Os.FAMILY_WINDOWS))
        return temp.newFile("hog").apply {
            writeText("#!/bin/sh\n$script\n")
            setExecutable(true)
        }
    }

    private fun environment(): Map<String, String> = mapOf("PATH" to System.getenv("PATH").orEmpty())
}
