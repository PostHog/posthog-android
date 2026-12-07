package com.posthog.jvm

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** Writes and cleanups that stay inside the build directory. */
internal object BuildFiles {
    /**
     * Fails when a folder between [build] and [path] is a link. Through a link, such as
     * `build/generated/posthog` that points elsewhere, a cleanup would delete, and a write would
     * change, files outside the build directory.
     */
    fun refuseLinksBelow(
        build: Path,
        path: Path,
    ) {
        if (!path.startsWith(build)) {
            return
        }
        var current = path
        while (current != build) {
            if (isLink(current)) {
                throw IOException("$current is a link, so files could end up outside $build.")
            }
            current = current.parent
        }
    }

    // On Windows, OpenJDK reports a directory junction as a directory that is also "other", not as
    // a link, so a walk would enter it. Here a junction counts as a link.
    private fun isLink(path: Path): Boolean {
        val attributes =
            try {
                Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (e: NoSuchFileException) {
                return false
            }
        return attributes.isSymbolicLink || attributes.isOther
    }

    /**
     * Deletes [path] and everything under it. The walk deletes a link or a Windows junction itself
     * and does not enter it. File.deleteRecursively would also delete the files of a folder that a
     * link points at.
     */
    fun delete(path: Path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return
        }
        Files.walkFileTree(
            path,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attributes: BasicFileAttributes,
                ): FileVisitResult {
                    if (attributes.isOther) {
                        // A junction. Deleting it removes only the junction, not its target.
                        Files.delete(dir)
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(
                    file: Path,
                    attributes: BasicFileAttributes,
                ): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(
                    dir: Path,
                    exc: IOException?,
                ): FileVisitResult {
                    if (exc != null) {
                        throw exc
                    }
                    Files.delete(dir)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }
}
