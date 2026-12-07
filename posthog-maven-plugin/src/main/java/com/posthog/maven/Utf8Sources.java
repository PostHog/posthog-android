package com.posthog.maven;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Copies source roots with UTF-8 text. hog reads every source file as UTF-8 and shows a
 * replacement character for each byte that is not valid UTF-8, so the non-ASCII characters of a
 * project whose Java sources use another encoding would not show.
 */
final class Utf8Sources {
    // The folders hog skips when it walks a source root, so the copies hold only what hog would
    // read from the original tree. A copy keeps no build files, so hog can't apply these rules to
    // it.
    private static final List<String> BUILD_OUTPUT_FOLDERS = Arrays.asList("build", "target", "out");
    private static final List<String> MODULE_MARKERS =
            Arrays.asList(
                    "src",
                    "pom.xml",
                    "build.gradle",
                    "build.gradle.kts",
                    "settings.gradle",
                    "settings.gradle.kts",
                    "build.sbt",
                    "build.xml");
    // hog leaves out a Java source that is larger than 1 MiB as UTF-8. No common source encoding
    // uses more than four bytes for a character, so a file larger than four times that is too large
    // as UTF-8 too. Such a file is copied unchanged instead of read into memory, and hog then
    // leaves it out and reports it.
    private static final long MAX_DECODED_FILE_BYTES = 4L * 1024 * 1024;

    private Utf8Sources() {}

    static boolean isUtf8(Charset encoding) {
        return encoding.equals(StandardCharsets.UTF_8) || encoding.equals(StandardCharsets.US_ASCII);
    }

    /**
     * Copies each root into {@code <outputDirectory>/<index of the root>}, with the same relative
     * paths, and returns the copies. Java files are decoded from {@code encoding} and written as
     * UTF-8, unless they are valid UTF-8 already, as the sources of another module can be. Kotlin
     * files are copied unchanged, because the Kotlin compiler reads only UTF-8. Characters and
     * line breaks stay the same, so every line keeps its number.
     */
    static List<File> copy(
            List<File> roots, Charset encoding, File outputDirectory, File buildDirectory)
            throws IOException {
        // Normalized, because a root such as ${project.basedir}/. would otherwise never equal the
        // build directory inside it, and the walk would copy these copies into themselves.
        Path output = outputDirectory.toPath().toAbsolutePath().normalize();
        Path build = buildDirectory.toPath().toAbsolutePath().normalize();
        refuseLinksBelow(build, output);
        deleteRecursively(output);
        List<File> copies = new ArrayList<>();
        for (int index = 0; index < roots.size(); index++) {
            Path root = roots.get(index).toPath().toAbsolutePath().normalize();
            Path copyRoot = output.resolve(String.valueOf(index));
            Files.createDirectories(copyRoot);
            Files.walkFileTree(
                    root,
                    new SimpleFileVisitor<Path>() {
                        @Override
                        public FileVisitResult preVisitDirectory(
                                Path dir, BasicFileAttributes attributes) {
                            if (dir.equals(root)) {
                                return FileVisitResult.CONTINUE;
                            }
                            // A root such as the project directory holds the build directory, and
                            // with it these copies.
                            boolean buildOutput = dir.equals(build) && !root.startsWith(build);
                            return buildOutput || dir.equals(output) || skippedByHog(dir)
                                    ? FileVisitResult.SKIP_SUBTREE
                                    : FileVisitResult.CONTINUE;
                        }

                        // The walk enters no directory link, and gives a file link the
                        // attributes of the link itself. hog leaves links out, and a copy would
                        // turn a link to a file outside the root into a regular file.
                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
                                throws IOException {
                            String name = file.getFileName().toString();
                            boolean java = name.endsWith(".java");
                            if (!attributes.isRegularFile() || (!java && !name.endsWith(".kt"))) {
                                return FileVisitResult.CONTINUE;
                            }

                            Path target = copyRoot.resolve(root.relativize(file).toString());
                            Files.createDirectories(target.getParent());
                            if (java && attributes.size() <= MAX_DECODED_FILE_BYTES) {
                                Files.write(target, decode(Files.readAllBytes(file), encoding));
                            } else {
                                Files.copy(file, target);
                            }
                            return FileVisitResult.CONTINUE;
                        }
                    });
            copies.add(copyRoot.toFile());
        }
        return copies;
    }

    /**
     * Fails when a folder between the build directory and the copies is a link. Through a link,
     * such as {@code target/posthog} that points elsewhere, the cleanup would delete, and the copy
     * would write, a folder outside the build directory.
     */
    private static void refuseLinksBelow(Path build, Path output) throws IOException {
        if (!output.startsWith(build)) {
            return;
        }
        for (Path path = output; !path.equals(build); path = path.getParent()) {
            if (isLink(path)) {
                throw new IOException(
                        path + " is a link, so the copies could end up outside " + build + ".");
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

    /** Deletes the copies that {@link #copy} wrote into {@code outputDirectory}. */
    static void delete(File outputDirectory, File buildDirectory) throws IOException {
        Path output = outputDirectory.toPath().toAbsolutePath().normalize();
        refuseLinksBelow(buildDirectory.toPath().toAbsolutePath().normalize(), output);
        deleteRecursively(output);
    }

    private static boolean skippedByHog(Path dir) {
        String name = dir.getFileName().toString();
        Path parent = dir.getParent();
        if (name.startsWith(".") || name.equals("node_modules")) {
            return true;
        }
        if (BUILD_OUTPUT_FOLDERS.contains(name)) {
            for (String marker : MODULE_MARKERS) {
                if (Files.exists(parent.resolve(marker))) {
                    return true;
                }
            }
            return false;
        }
        return parent.getFileName() != null
                && parent.getFileName().toString().equals("src")
                && (name.equals("test") || name.equals("testFixtures") || name.endsWith("Test"));
    }

    // Text in a single-byte encoding such as windows-1252 is almost never valid UTF-8 when it holds
    // a non-ASCII character, so a file that is valid UTF-8 is kept as it is. new String replaces a
    // byte the encoding cannot map with U+FFFD, as javac would report it, instead of dropping the
    // file.
    private static byte[] decode(byte[] bytes, Charset encoding) {
        try {
            StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes));
            return bytes;
        } catch (CharacterCodingException e) {
            return new String(bytes, encoding).getBytes(StandardCharsets.UTF_8);
        }
    }

    /**
     * Deletes {@code path} and everything under it. The walk deletes a link or a Windows junction
     * itself and does not enter it.
     */
    private static void deleteRecursively(Path path) throws IOException {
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
