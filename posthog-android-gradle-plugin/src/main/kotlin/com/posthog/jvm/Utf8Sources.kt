package com.posthog.jvm

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Copies source directories with UTF-8 text. hog reads every source file as UTF-8 and shows a
 * replacement character for each byte that is not valid UTF-8, so the non-ASCII characters of a
 * project whose Java sources use another encoding would not show.
 */
internal object Utf8Sources {
    fun isUtf8(encoding: Charset): Boolean = encoding == Charsets.UTF_8 || encoding == Charsets.US_ASCII

    /**
     * Copies each root that holds Java files into `<outputDirectory>/<index of the root>` with the
     * same relative paths, and returns the copies, and the other roots as they are. Java files are
     * decoded from [encoding] and written as UTF-8, unless they are valid UTF-8 already, as the
     * sources of another module can be. Kotlin files are copied unchanged, because the Kotlin
     * compiler reads only UTF-8. Characters and line breaks stay the same, so every line keeps its
     * number. The copies leave out the folders hog skips, because hog can't tell them in a copy,
     * which holds no build files.
     */
    fun copy(
        roots: List<File>,
        encoding: Charset,
        outputDirectory: File,
        buildDirectory: File,
    ): List<File> {
        outputDirectory.deleteRecursively()
        val output = outputDirectory.absoluteFile
        val build = buildDirectory.absoluteFile
        return roots.mapIndexed { index, directory ->
            val root = directory.absoluteFile
            val files =
                root.walkTopDown()
                    .onEnter { dir ->
                        // A root such as the project directory holds the build directory, and with it
                        // these copies.
                        dir == root || !(dir == output || (dir == build && !root.startsWith(build)) || isSkippedByHog(dir))
                    }.filter { it.isFile && (it.extension == "java" || it.extension == "kt") }
                    .toList()
            if (files.none { it.extension == "java" }) {
                return@mapIndexed directory
            }

            val copyRoot = File(output, index.toString()).apply { mkdirs() }
            files.forEach { file ->
                val target = File(copyRoot, file.relativeTo(root).path)
                target.parentFile.mkdirs()
                if (file.extension == "java") {
                    target.writeBytes(decode(file.readBytes(), encoding).toByteArray(Charsets.UTF_8))
                } else {
                    file.copyTo(target)
                }
            }
            copyRoot
        }
    }

    // The folders hog skips when it walks a source directory: hidden folders, node_modules, build
    // output next to a build file or src folder, and test source sets under src.
    private fun isSkippedByHog(dir: File): Boolean {
        val name = dir.name
        if (name.startsWith(".") || name == "node_modules") {
            return true
        }
        if (name in BUILD_OUTPUT_FOLDERS) {
            return MODULE_MARKERS.any { File(dir.parentFile, it).exists() }
        }
        return dir.parentFile?.name == "src" && (name == "test" || name == "testFixtures" || name.endsWith("Test"))
    }

    private val BUILD_OUTPUT_FOLDERS = setOf("build", "target", "out")
    private val MODULE_MARKERS =
        listOf("src", "pom.xml", "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts", "build.sbt", "build.xml")

    // Text in a single-byte encoding such as windows-1252 is almost never valid UTF-8 when it holds
    // a non-ASCII character, so a file that is valid UTF-8 is kept as it is. A byte the encoding
    // cannot map becomes U+FFFD, as javac reports it, instead of dropping the file.
    private fun decode(
        bytes: ByteArray,
        encoding: Charset,
    ): String {
        try {
            return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            return encoding.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        }
    }
}
