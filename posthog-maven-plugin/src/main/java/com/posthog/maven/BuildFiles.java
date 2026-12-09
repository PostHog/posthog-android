package com.posthog.maven;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;

/** Writes and cleanups that stay inside the build directory. The Gradle plugin has the same rules. */
final class BuildFiles {
    private BuildFiles() {}

    /**
     * Fails when a folder between {@code build} and {@code path} is a link. Through a link, such as
     * {@code target/posthog} that points elsewhere, a cleanup would delete, and a write would
     * change, files outside the build directory.
     */
    static void refuseLinksBelow(Path build, Path path) throws IOException {
        if (!path.startsWith(build)) {
            return;
        }
        for (Path current = path; !current.equals(build); current = current.getParent()) {
            if (isLink(current)) {
                throw new IOException(
                        current + " is a link, so files could end up outside " + build + ".");
            }
        }
    }

    // On Windows, OpenJDK reports a directory junction as a directory that is also "other", not as
    // a link, so a walk would enter it. Here a junction counts as a link.
    private static boolean isLink(Path path) throws IOException {
        BasicFileAttributes attributes;
        try {
            attributes =
                    Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            return false;
        }
        return attributes.isSymbolicLink() || attributes.isOther();
    }

    /**
     * Deletes {@code path} and everything under it. The walk deletes a link or a Windows junction
     * itself and does not enter it.
     */
    static void delete(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Files.walkFileTree(
                path,
                new SimpleFileVisitor<Path>() {
                    @Override
                    public FileVisitResult preVisitDirectory(
                            Path dir, BasicFileAttributes attributes) throws IOException {
                        if (attributes.isOther()) {
                            // A junction. Deleting it removes only the junction, not its target.
                            Files.delete(dir);
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
                            throws IOException {
                        Files.delete(file);
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult postVisitDirectory(Path dir, IOException exc)
                            throws IOException {
                        if (exc != null) {
                            throw exc;
                        }
                        Files.delete(dir);
                        return FileVisitResult.CONTINUE;
                    }
                });
    }
}
