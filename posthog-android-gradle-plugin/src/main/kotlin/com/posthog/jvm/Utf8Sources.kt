package com.posthog.jvm

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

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
        // Normalized, because a root such as the project directory with /. at the end would
        // otherwise never equal the build directory inside it.
        val output = outputDirectory.toPath().toAbsolutePath().normalize()
        val build = buildDirectory.toPath().toAbsolutePath().normalize()
        BuildFiles.refuseLinksBelow(build, output)
        BuildFiles.delete(output)
        return roots.mapIndexed { index, directory ->
            val root = directory.toPath().toAbsolutePath().normalize()
            val files = sourceFiles(root, output, build)
            if (files.none { it.isJava() }) {
                return@mapIndexed directory
            }

            val copyRoot = output.resolve(index.toString())
            files.forEach { file ->
                val target = copyRoot.resolve(root.relativize(file).toString())
                Files.createDirectories(target.parent)
                if (file.isJava() && Files.size(file) <= MAX_DECODED_FILE_BYTES) {
                    Files.write(target, decode(Files.readAllBytes(file), encoding).toByteArray(Charsets.UTF_8))
                } else {
                    Files.copy(file, target)
                }
            }
            copyRoot.toFile()
        }
    }

    /**
     * The Java and Kotlin files under [root] that hog would read. The walk enters no directory
     * link, and gives a file link the attributes of the link itself, so links are left out, as hog
     * leaves them out. A copy would otherwise turn a link to a file outside the root into a regular
     * file, which hog uploads.
     */
    private fun sourceFiles(
        root: Path,
        output: Path,
        build: Path,
    ): List<Path> {
        val files = mutableListOf<Path>()
        Files.walkFileTree(
            root,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attributes: BasicFileAttributes,
                ): FileVisitResult {
                    // A root such as the project directory holds the build directory, and with it
                    // these copies.
                    val skipped = dir == output || (dir == build && !root.startsWith(build)) || isSkippedByHog(dir)
                    return if (dir != root && skipped) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
                }

                override fun visitFile(
                    file: Path,
                    attributes: BasicFileAttributes,
                ): FileVisitResult {
                    if (attributes.isRegularFile && (file.isJava() || file.fileName.toString().endsWith(".kt"))) {
                        files.add(file)
                    }
                    return FileVisitResult.CONTINUE
                }
            },
        )
        return files
    }

    private fun Path.isJava(): Boolean = fileName.toString().endsWith(".java")

    // The folders hog skips when it walks a source directory: hidden folders, node_modules, build
    // output next to a build file or src folder, and test source sets under src.
    private fun isSkippedByHog(dir: Path): Boolean {
        val name = dir.fileName.toString()
        if (name.startsWith(".") || name == "node_modules") {
            return true
        }
        if (name in BUILD_OUTPUT_FOLDERS) {
            return MODULE_MARKERS.any { Files.exists(dir.resolveSibling(it)) }
        }
        return dir.parent?.fileName?.toString() == "src" && (name == "test" || name == "testFixtures" || name.endsWith("Test"))
    }

    // hog leaves out a Java source that is larger than 1 MiB as UTF-8. No common source encoding
    // uses more than four bytes for a character, so a file larger than four times that is too large
    // as UTF-8 too. Such a file is copied unchanged instead of read into memory, and hog then
    // leaves it out and reports it.
    private const val MAX_DECODED_FILE_BYTES = 4L * 1024 * 1024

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
