package com.posthog.jvm

import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class Utf8SourcesTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `copies Java files as UTF-8 and Kotlin files unchanged`() {
        val java =
            sourceFile("app/src/main/java/com/acme/App.java", "package com.acme;\n// café\nclass App {}\n".toByteArray(Charsets.ISO_8859_1))
        val utf8Java = "package com.acme;\n// naïve\nclass Utf8 {}\n".toByteArray(Charsets.UTF_8)
        sourceFile("app/src/main/java/com/acme/Utf8.java", utf8Java)
        val kotlin = "package com.acme\n// café\nclass Util\n".toByteArray(Charsets.UTF_8)
        sourceFile("app/src/main/kotlin/com/acme/Util.kt", kotlin)

        val (javaCopy, kotlinRoot) =
            copy(java.parentFile.parentFile.parentFile, temporaryFolder.root.resolve("app/src/main/kotlin"))

        assertEquals("package com.acme;\n// café\nclass App {}\n", javaCopy.resolve("com/acme/App.java").readText(Charsets.UTF_8))
        assertContentEquals(utf8Java, javaCopy.resolve("com/acme/Utf8.java").readBytes())
        // hog reads a root without Java files as it is.
        assertEquals(temporaryFolder.root.resolve("app/src/main/kotlin"), kotlinRoot)
        assertContentEquals(kotlin, kotlinRoot.resolve("com/acme/Util.kt").readBytes())
    }

    @Test
    fun `leaves out the folders hog skips`() {
        sourceFile("app/build.gradle.kts", "".toByteArray())
        val kept = listOf("src/main/java/com/acme/App.java", "src/main/java/com/acme/build/Kept.java")
        val skipped =
            listOf(
                "build/generated/com/acme/Generated.java",
                "src/test/java/com/acme/AppTest.java",
                "src/testFixtures/java/com/acme/Fixture.java",
                "src/jvmTest/java/com/acme/JvmTest.java",
                ".git/Hidden.java",
                "node_modules/pkg/Package.java",
            )
        (kept + skipped).forEach { sourceFile("app/$it", "class A {}\n".toByteArray()) }

        val copy = copy(temporaryFolder.root.resolve("app")).single()

        kept.forEach { assertTrue(copy.resolve(it).isFile, it) }
        skipped.forEach { assertFalse(copy.resolve(it).exists(), it) }
    }

    @Test
    fun `leaves out the build directory of a root written with a dot`() {
        sourceFile("app/src/main/java/com/acme/App.java", "class App {}\n".toByteArray())
        // A name hog does not skip, as a build that sets layout.buildDirectory can choose.
        sourceFile("app/gen/generated/com/acme/Generated.java", "class Generated {}\n".toByteArray())
        val build = temporaryFolder.root.resolve("app/gen")

        val copy =
            Utf8Sources.copy(listOf(File(temporaryFolder.root, "app/.")), Charsets.ISO_8859_1, build.resolve("tmp/utf8-sources"), build)
                .single()

        assertTrue(copy.resolve("src/main/java/com/acme/App.java").isFile)
        assertFalse(copy.resolve("gen").exists())
    }

    @Test
    fun `leaves out links as hog does`() {
        val outside = sourceFile("Outside.java", "package secret;\nclass Outside {}\n".toByteArray())
        val root = sourceFile("app/src/main/java/com/acme/App.java", "class App {}\n".toByteArray()).parentFile.parentFile.parentFile
        link(root.resolve("com/acme/Linked.java"), outside)
        link(root.resolve("com/acme/Linked.kt"), outside)
        link(root.resolve("com/acme/Broken.java"), temporaryFolder.root.resolve("missing.java"))
        link(root.resolve("com/acme/loop"), root)

        val copy = copy(root).single()

        assertEquals(
            listOf("com/acme/App.java"),
            copy.walkTopDown().filter {
                it.isFile
            }.map { it.relativeTo(copy).invariantSeparatorsPath }.toList(),
        )
    }

    @Test
    fun `keeps a Java file too large for hog unchanged`() {
        val large = ByteArray(4 * 1024 * 1024 + 1) { ' '.code.toByte() }.apply { this[0] = 0xE9.toByte() }
        val root = sourceFile("app/src/main/java/Large.java", large).parentFile
        sourceFile("app/src/main/java/Small.java", byteArrayOf(0xE9.toByte(), '\n'.code.toByte()))

        val copy = copy(root).single()

        assertContentEquals(large, copy.resolve("Large.java").readBytes())
        assertEquals("\u00e9\n", copy.resolve("Small.java").readText())
    }

    @Test
    fun `cleans up the copies without entering a link`() {
        val outside = sourceFile("outside/keep.txt", "keep\n".toByteArray()).parentFile
        val root = sourceFile("app/src/main/java/App.java", "class App {}\n".toByteArray()).parentFile
        val staged = temporaryFolder.root.resolve("out/utf8-sources").apply { mkdirs() }
        link(staged.resolve("planted"), outside)

        copy(root)

        assertTrue(outside.resolve("keep.txt").isFile)
        assertFalse(staged.resolve("planted").exists())
    }

    @Test
    fun `refuses copies behind a link below the build directory`() {
        val elsewhere = sourceFile("elsewhere/utf8-sources/keep.txt", "keep\n".toByteArray()).parentFile.parentFile
        val root = sourceFile("app/src/main/java/App.java", "class App {}\n".toByteArray()).parentFile
        val build = temporaryFolder.root.resolve("build").apply { mkdirs() }
        link(build.resolve("tmp"), elsewhere)

        assertFailsWith<IOException> {
            Utf8Sources.copy(listOf(root), Charsets.ISO_8859_1, build.resolve("tmp/utf8-sources"), build)
        }

        assertTrue(elsewhere.resolve("utf8-sources/keep.txt").isFile)
        assertFalse(elsewhere.resolve("utf8-sources/0").exists())
    }

    private fun copy(vararg roots: File): List<File> =
        Utf8Sources.copy(
            roots.toList(),
            Charsets.ISO_8859_1,
            temporaryFolder.root.resolve("out/utf8-sources"),
            temporaryFolder.root.resolve("out"),
        )

    private fun sourceFile(
        path: String,
        content: ByteArray,
    ): File =
        temporaryFolder.root.resolve(path).apply {
            parentFile.mkdirs()
            writeBytes(content)
        }

    // Windows creates links only with developer mode or as an administrator.
    private fun link(
        link: File,
        target: File,
    ) {
        try {
            Files.createSymbolicLink(link.toPath(), target.toPath())
        } catch (e: IOException) {
            assumeNoException(e)
        } catch (e: UnsupportedOperationException) {
            assumeNoException(e)
        }
    }
}
