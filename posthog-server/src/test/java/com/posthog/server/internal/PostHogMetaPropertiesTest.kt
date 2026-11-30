package com.posthog.server.internal

import com.posthog.internal.PostHogLogger
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class PostHogMetaPropertiesTest {
    private val tempDirs = mutableListOf<File>()
    private val logger = RecordingLogger()

    @AfterTest
    fun cleanup() {
        tempDirs.forEach { it.deleteRecursively() }
    }

    @Test
    fun `reads both ids from the first class loader that has the file`() {
        val loader =
            loaderWith(
                "io.posthog.proguard.mapid=3f9a1c2e-0000-5000-8000-000000000001\n" +
                    "io.posthog.release.id=0199a1c2-0000-7000-8000-000000000002\n",
            )

        assertEquals(
            PostHogBuildMeta(
                mapId = "3f9a1c2e-0000-5000-8000-000000000001",
                releaseId = "0199a1c2-0000-7000-8000-000000000002",
            ),
            loadBuildMetaFromClasspath(logger, listOf(loader)),
        )
        assertTrue(logger.messages.any { it.contains("3f9a1c2e-0000-5000-8000-000000000001") })
        assertTrue(logger.messages.any { it.contains("0199a1c2-0000-7000-8000-000000000002") })
    }

    @Test
    fun `falls back to the next class loader when the first has no file`() {
        val empty = loaderWith(null)
        val withFile = loaderWith("io.posthog.proguard.mapid=fallback-id\n")

        assertEquals(PostHogBuildMeta(mapId = "fallback-id", releaseId = null), loadBuildMetaFromClasspath(logger, listOf(empty, withFile)))
    }

    @Test
    fun `skips blank values and keeps looking`() {
        val blank = loaderWith("io.posthog.proguard.mapid=   \nio.posthog.release.id=\n")
        val withFile = loaderWith("io.posthog.proguard.mapid=  trimmed-id  \nio.posthog.release.id= trimmed-release \n")

        assertEquals(
            PostHogBuildMeta(mapId = "trimmed-id", releaseId = "trimmed-release"),
            loadBuildMetaFromClasspath(logger, listOf(blank, withFile)),
        )
    }

    @Test
    fun `returns null when no loader has either key`() {
        val otherKey = loaderWith("some.other.key=value\n")

        assertNull(loadBuildMetaFromClasspath(logger, listOf(null, otherKey, loaderWith(null))))
        assertTrue(logger.messages.any { it.contains("carry no map_id and no \$release_id") })
    }

    @Test
    fun `uses the first file and logs a later file with other ids`() {
        val app = dirWith("io.posthog.proguard.mapid=app-id\nio.posthog.release.id=app-release\n")
        val library = dirWith("io.posthog.proguard.mapid=library-id\n")
        val loader = URLClassLoader(arrayOf(app.toURI().toURL(), library.toURI().toURL()), null)

        assertEquals(
            PostHogBuildMeta(mapId = "app-id", releaseId = "app-release"),
            loadBuildMetaFromClasspath(logger, listOf(loader)),
        )
        assertTrue(logger.messages.any { it.contains("ignoring other ids in ${library.toURI().toURL()}") })
    }

    @Test
    fun `a file that a child loader shares with its parent is no conflict`() {
        val parent = loaderWith("io.posthog.proguard.mapid=app-id\n")
        val child = URLClassLoader(arrayOf(), parent)

        assertEquals(PostHogBuildMeta(mapId = "app-id", releaseId = null), loadBuildMetaFromClasspath(logger, listOf(child, parent)))
        assertFalse(logger.messages.any { it.contains("ignoring other ids") })
    }

    private fun loaderWith(content: String?): ClassLoader {
        // No parent, so the loader cannot see a posthog-meta.properties on the test classpath.
        return URLClassLoader(arrayOf(dirWith(content).toURI().toURL()), null)
    }

    private fun dirWith(content: String?): File {
        val dir = Files.createTempDirectory("posthog-meta").toFile().also { tempDirs.add(it) }
        if (content != null) {
            File(dir, POSTHOG_META_PROPERTIES_FILE).writeText(content)
        }
        return dir
    }

    private class RecordingLogger : PostHogLogger {
        val messages = mutableListOf<String>()

        override fun log(message: String) {
            messages.add(message)
        }

        override fun isEnabled(): Boolean = true
    }
}
