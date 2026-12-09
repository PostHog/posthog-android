package com.posthog.jvm

import com.posthog.android.HOG_EXIT_NEEDS_PERSON
import com.posthog.android.HOG_INSTALL_COMMANDS
import com.posthog.android.PostHogCli
import com.posthog.android.PostHogCliExecTask
import com.posthog.android.ResolvedPostHogCli
import com.posthog.android.cmdEnvironment
import com.posthog.android.isPostHogCliInstalled
import com.posthog.android.postHogCliCommandLine
import org.apache.tools.ant.taskdefs.condition.Os
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.io.IOException
import java.nio.charset.Charset
import java.nio.file.FileSystem
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Uploads the application's sources with `hog error-tracking process --kind jvm`, which writes the
 * id they were uploaded under, and the id of the build's release, into `posthog-meta.properties` in
 * [outputDirectory]. The plugin adds that directory to the outputs of the `main` source set, so
 * every archive of the application carries the ids of the sources it was built from and of its
 * release. The PostHog server SDK reads the file at startup, sends the first id on every exception
 * frame, and sends the release id with every exception.
 *
 * For a build that ProGuard obfuscates, [proguardMapping] names the mapping. The task then runs
 * after ProGuard, uploads the mapping with the sources, and writes the file into [proguardJar].
 */
@DisableCachingByDefault(because = "Uploads should not be cached")
public abstract class PostHogUploadJvmSourcesTask : PostHogCliExecTask() {
    /**
     * The directories to upload. Only Java and Kotlin files in them are uploaded.
     *
     * Internal, so that Gradle does not hash every source file a second time: hog
     * hashes them anyway, and the task runs on every build. The plugin adds a dependency on the
     * tasks that generate any of these directories.
     */
    @get:Internal
    public abstract val sourceDirectories: ConfigurableFileCollection

    /**
     * The directories of [sourceDirectories] that the build script adds with
     * `additionalSourceDirs`. The task warns about each one that does not exist.
     */
    @get:Internal
    public abstract val additionalSourceDirectories: ConfigurableFileCollection

    @get:OutputDirectory
    public abstract val outputDirectory: DirectoryProperty

    @get:Input
    @get:Optional
    public abstract val releaseName: Property<String>

    @get:Input
    @get:Optional
    public abstract val releaseVersion: Property<String>

    /**
     * The encoding of the Java sources, as `compileJava` reads them, or blank when `compileJava`
     * reads them in the default encoding of the JVM. When it is not UTF-8, the task uploads UTF-8
     * copies, because hog reads every file as UTF-8 and shows a replacement character for each byte
     * that is not valid UTF-8.
     */
    @get:Input
    @get:Optional
    public abstract val sourceEncoding: Property<String>

    /** Skipped when a source directory holds it, as the project directory does. */
    @get:Internal
    public abstract val buildDirectory: DirectoryProperty

    @get:Input
    public abstract val requireUpload: Property<Boolean>

    @get:Input
    public abstract val skip: Property<Boolean>

    /** Whether the build runs in CI. Without [requireUpload], only a CI build uploads. */
    @get:Input
    public abstract val ci: Property<Boolean>

    @get:Input
    public abstract val offline: Property<Boolean>

    /**
     * Whether the project applies `java-library` without a plugin that packages an application.
     * The SDK reads the first `posthog-meta.properties` on the classpath, so a library's file can
     * replace the application's.
     */
    @get:Input
    public abstract val javaLibrary: Property<Boolean>

    @get:Input
    public abstract val packagesApplication: Property<Boolean>

    /**
     * The mapping ProGuard wrote, for a build that obfuscates its jar. hog uploads it with the
     * sources. Internal, as [proguardJar] is, so that a missing file reaches the task, which skips
     * the upload unless it is required.
     */
    @get:Internal
    public abstract val proguardMapping: RegularFileProperty

    /** The jar ProGuard wrote, which gets `posthog-meta.properties` when [proguardMapping] is set. */
    @get:Internal
    public abstract val proguardJar: RegularFileProperty

    init {
        description = "Uploads the application's sources to PostHog, so exceptions show source code"
        requireUpload.convention(false)
        skip.convention(false)
        ci.convention(false)
        offline.convention(false)
        javaLibrary.convention(false)
        packagesApplication.convention(false)
        // A failed upload only warns unless the upload is required, which exec() decides.
        isIgnoreExitValue = true
        // The file holds the release id, and the default release version is the git commit,
        // which is no input of this task. Without credentials the task uploads nothing, and a
        // later build with credentials must still upload. The bundle id comes from the sources
        // alone, and hog uploads nothing PostHog already has, so a run of unchanged code is cheap.
        outputs.upToDateWhen { false }
    }

    private var uploadRoots: List<File> = emptyList()

    // Whether this run wrote UTF-8 copies, so that the cleanup never deletes copies it did not
    // write.
    private var madeUtf8Copies = false

    override fun exec() {
        val output = outputDirectory.get().asFile
        val metaProperties = File(output, POSTHOG_META_PROPERTIES_FILE)
        // The plugin packages this whole directory with the classes, so it holds only what this
        // task writes. A posthog-meta.properties left by an earlier build would point this build's
        // exceptions at that build's sources. hog removes it too, but the skips below never start
        // hog.
        try {
            val path = output.toPath().toAbsolutePath().normalize()
            BuildFiles.refuseLinksBelow(buildDirectory.get().asFile.toPath().toAbsolutePath().normalize(), path)
            BuildFiles.delete(path)
            Files.createDirectories(path)
        } catch (e: IOException) {
            error("[PostHog] Could not clear $output: ${e.message}")
        }
        val mapping = proguardMapping.orNull?.asFile
        val obfuscatedJar = proguardJar.orNull?.asFile
        if (mapping != null && obfuscatedJar != null && obfuscatedJar.isFile) {
            // ProGuard copies the file from its input jar, which can hold one from a build before
            // the plugin knew about ProGuard.
            openJar(obfuscatedJar).use { Files.deleteIfExists(it.getPath(POSTHOG_META_PROPERTIES_FILE)) }
        }

        if (skip.get()) {
            logger.lifecycle("[PostHog] Skipping the source upload (posthog.skip is set)")
            return
        }
        val sourceRoots = sourceDirectories.files.filter { it.isDirectory }
        if (sourceRoots.isEmpty()) {
            logger.info("[PostHog] Skipping the source upload: none of the source directories exist")
            return
        }
        if (offline.get()) {
            if (requireUpload.get()) {
                error("[PostHog] Gradle runs offline, so the required source upload can't run. Run the build without --offline.")
            }
            logger.lifecycle("[PostHog] Skipping the source upload: Gradle runs offline")
            return
        }
        if (!requireUpload.get()) {
            reasonToSkipOptionalUpload()?.let {
                logger.lifecycle("[PostHog] Skipping the source upload: $it. Set posthog.requireUpload to upload anyway.")
                return
            }
        }
        // A directory that does not exist is usually a typo, which leaves its sources out of the
        // upload. It only warns, because the source set of another module can name a directory it
        // does not have, such as src/main/java in a module with only Kotlin sources.
        additionalSourceDirectories.files.filterNot { it.isDirectory }.forEach {
            logger.warn("[PostHog] $it in additionalSourceDirs does not exist, so no sources from it are uploaded.")
        }

        if (mapping != null && !mapping.isFile) {
            skipOrFail("[PostHog] The ProGuard mapping $mapping does not exist. Set proguardMapping to the file printmapping names.")
            return
        }
        if (obfuscatedJar != null && !obfuscatedJar.isFile) {
            skipOrFail("[PostHog] The jar $obfuscatedJar does not exist. Set proguardJar to the jar ProGuard writes.")
            return
        }

        val configured = postHogExecutable.orNull
        val found = resolveCli(warnWhenMissing = false)
        // Only a search tells posthog-cli apart. A configured path runs as hog unless its
        // --version says otherwise.
        if (found.cli == PostHogCli.POSTHOG_CLI && (configured == null || configured == found.cli.executableName)) {
            skipOrFail(POSTHOG_CLI_PROBLEM)
            return
        }
        val hog = found.copy(cli = PostHogCli.HOG)
        if (!isPostHogCliInstalled(hog.executable, taskEnvironment())) {
            skipOrFail("[PostHog] hog was not found. Install it ($HOG_INSTALL_COMMANDS), or set posthog.hogExecutable.")
            return
        }

        val versionProblem =
            try {
                val (versionExitCode, versionOutput) = hogVersion(hog)
                hogVersionProblem(versionExitCode, versionOutput, withMapping = mapping != null)
            } catch (e: IOException) {
                "[PostHog] Could not run hog (${hog.executable}): ${e.message}"
            } catch (e: GradleException) {
                // postHogCliCommandLine refuses a value that cmd would change.
                e.message
            }
        versionProblem?.let {
            skipOrFail(it)
            return
        }
        windowsQuoteProblem(listOf(releaseName.orNull, releaseVersion.orNull), Os.isFamily(Os.FAMILY_WINDOWS))?.let {
            skipOrFail(it)
            return
        }
        try {
            try {
                uploadRoots = utf8Roots(sourceRoots)
            } catch (e: IOException) {
                skipOrFail("[PostHog] Could not copy the sources as UTF-8: ${e.message}")
                return
            }
            try {
                runCli(hog)
            } catch (e: Exception) {
                skipOrFail("[PostHog] Could not run hog (${hog.executable}): ${e.message?.removePrefix("[PostHog] ")}")
                return
            }
        } finally {
            deleteUtf8Copies()
        }
        exitProblem(executionResult.get().exitValue)?.let {
            skipOrFail(it)
            return
        }

        if (!metaProperties.isFile) {
            skipOrFail("[PostHog] hog exited successfully but did not write $metaProperties.")
            return
        }
        if (obfuscatedJar != null) {
            try {
                openJar(obfuscatedJar).use {
                    Files.copy(metaProperties.toPath(), it.getPath(POSTHOG_META_PROPERTIES_FILE), StandardCopyOption.REPLACE_EXISTING)
                }
            } catch (e: Exception) {
                skipOrFail("[PostHog] Could not write $POSTHOG_META_PROPERTIES_FILE into $obfuscatedJar: ${e.message}")
                return
            }
            logger.lifecycle("[PostHog] Wrote $POSTHOG_META_PROPERTIES_FILE into $obfuscatedJar")
        }
    }

    override fun getHogArguments(args: MutableList<String>) {
        args.addAll(listOf("error-tracking", "process"))
        uploadRoots.forEach { args.add(it.absolutePath) }
        args.addAll(listOf("--kind", "jvm"))
        proguardMapping.orNull?.let { args.addAll(listOf("--mapping", it.asFile.absolutePath)) }
        args.addAll(listOf("--meta-out", outputDirectory.get().asFile.absolutePath))
        // One token each, so hog never reads a value such as --host=... as an option of its own.
        releaseName.orNull?.takeIf { it.isNotBlank() }?.let { args.add("--release-name=$it") }
        releaseVersion.orNull?.takeIf { it.isNotBlank() }?.let { args.add("--release-version=$it") }
    }

    override fun getArguments(args: MutableList<String>): Unit = error("[PostHog] Only hog uploads JVM sources")

    /**
     * The exit code of `hog --version` in the environment the upload runs in, and the lines it
     * printed to stdout and stderr.
     */
    private fun hogVersion(hog: ResolvedPostHogCli): Pair<Int, List<String>> {
        val taskEnvironment = taskEnvironment()
        return runHogVersion(
            postHogCliCommandLine(hog.executable, listOf("--version")),
            workingDir,
            taskEnvironment + listOfNotNull(cliPath(hog, taskEnvironment)) + cmdEnvironment(hog.executable),
        )
    }

    /** Why hog's [exitValue] means the upload did not happen, or null when it did. */
    private fun exitProblem(exitValue: Int): String? =
        when (exitValue) {
            0 -> null
            // The version check already passed, so the command exists. A value hog reads from the
            // environment, such as HOG_RELEASE_MODE, can still be invalid.
            HOG_EXIT_USAGE ->
                "[PostHog] hog exited with code $HOG_EXIT_USAGE, because it did not accept the command " +
                    "or a setting. Its output above says which."
            HOG_EXIT_NEEDS_PERSON ->
                "[PostHog] hog exited with code $HOG_EXIT_NEEDS_PERSON: it found no PostHog credentials, or " +
                    "needs a person to log in again. $CREDENTIALS_HINT"
            else -> "[PostHog] hog exited with code $exitValue."
        }

    private fun reasonToSkipOptionalUpload(): String? =
        when {
            !ci.get() -> "this is not a CI build"
            javaLibrary.get() && !packagesApplication.get() ->
                "the project applies java-library, so it is a library. Upload its sources from " +
                    "the application module with additionalSourceDirs"
            else -> null
        }

    private fun skipOrFail(message: String) {
        if (requireUpload.get()) {
            error(message)
        }
        logger.warn("$message $SKIPPED_WARNING")
    }

    private fun utf8Roots(roots: List<File>): List<File> {
        // Without an encoding, javac reads the sources in the JVM's default encoding, which is
        // windows-1252 on Windows before Java 18. The copies keep a file that is valid UTF-8, so
        // sources that are UTF-8 despite that default reach hog unchanged.
        val encoding =
            sourceEncoding.orNull?.takeIf { it.isNotBlank() }?.let { Charset.forName(it.trim()) }
                ?: Charset.defaultCharset()
        if (Utf8Sources.isUtf8(encoding)) {
            return roots
        }
        logger.info("[PostHog] Uploading UTF-8 copies of the $encoding Java sources")
        // Set before the copy, so that copies a failed copy left behind are deleted too.
        madeUtf8Copies = true
        return Utf8Sources.copy(roots, encoding, utf8CopiesDirectory(), buildDirectory.get().asFile)
    }

    private fun utf8CopiesDirectory(): File = File(temporaryDir, "utf8-sources")

    // The copies hold the project's sources. A CI job that archives the build directory would
    // otherwise publish them next to the binaries.
    private fun deleteUtf8Copies() {
        if (!madeUtf8Copies) {
            return
        }
        try {
            val path = utf8CopiesDirectory().toPath().toAbsolutePath().normalize()
            BuildFiles.refuseLinksBelow(buildDirectory.get().asFile.toPath().toAbsolutePath().normalize(), path)
            BuildFiles.delete(path)
        } catch (e: IOException) {
            logger.warn("[PostHog] Could not delete the UTF-8 copies of the sources: ${e.message}")
        }
    }

    internal companion object {
        const val POSTHOG_META_PROPERTIES_FILE: String = "posthog-meta.properties"

        private const val HOG_EXIT_USAGE = 2

        // The first hog release with `hog error-tracking bundle`.
        internal const val MIN_HOG_VERSION: String = "1.1.0"

        // The first hog release whose `hog error-tracking process` takes --mapping.
        internal const val MIN_HOG_VERSION_FOR_MAPPING: String = "1.2.0"

        // The zip file system writes the jar again when it closes, and only when an entry changed.
        // A jar: URI would end the archive path at the first "!/", so a path such as
        // lib.jar!/app.jar would open lib.jar. The Path overload opens the file itself.
        internal fun openJar(jar: File): FileSystem = FileSystems.newFileSystem(jar.toPath(), null as ClassLoader?)

        private val POSTHOG_CLI_PROBLEM =
            "[PostHog] posthog-cli can't upload JVM sources. Install hog: $HOG_INSTALL_COMMANDS."

        private val SEMVER = Regex("""^v?(\d+)\.(\d+)\.(\d+)""")

        // How long `hog --version` may run. hog answers at once, so only a hung launcher reaches it.
        private const val HOG_VERSION_TIMEOUT_MILLIS = 30_000L

        // How long to wait for the rest of the output after hog exits. A process that hog started
        // can keep the output open after hog itself exits.
        private const val HOG_VERSION_OUTPUT_WAIT_MILLIS = 5_000L

        /**
         * Runs the `hog --version` [command] and returns its exit code and the lines it printed to
         * stdout and stderr. When the command runs longer than [timeoutMillis], it is destroyed and
         * this throws an [IOException], so a hung launcher can't hold the build until the CI job's
         * time limit.
         */
        internal fun runHogVersion(
            command: List<String>,
            workingDir: File,
            env: Map<String, String>,
            timeoutMillis: Long = HOG_VERSION_TIMEOUT_MILLIS,
        ): Pair<Int, List<String>> {
            val process =
                ProcessBuilder(command)
                    .directory(workingDir)
                    .redirectErrorStream(true)
                    .apply {
                        environment().clear()
                        environment().putAll(env)
                    }.start()
            // hog reads no input for --version. A closed stdin ends a launcher that waits for input.
            process.outputStream.close()
            // A blocking read on this thread would wait for as long as the launcher prints nothing.
            val output = Collections.synchronizedList(mutableListOf<String>())
            val reader =
                thread(isDaemon = true, name = "posthog-hog-version") {
                    try {
                        process.inputStream.bufferedReader().forEachLine { output.add(it) }
                    } catch (_: IOException) {
                        // The process was destroyed. The lines read so far stay in the output.
                    }
                }
            try {
                if (!process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                    throw IOException("`hog --version` did not finish in ${timeoutMillis / 1000} seconds")
                }
                reader.join(HOG_VERSION_OUTPUT_WAIT_MILLIS)
            } catch (e: InterruptedException) {
                // A cancelled build can interrupt the task while it waits for hog.
                process.destroy()
                Thread.currentThread().interrupt()
                throw e
            }
            val lines = synchronized(output) { output.toList() }
            return process.exitValue() to lines.map { it.trim() }.filter { it.isNotEmpty() }
        }

        /**
         * Why Windows would not pass one of the release [values] to hog unchanged, or null. Java
         * joins the arguments into one command line and does not escape a double quote inside an
         * argument, so hog would read such a value as more arguments, such as an extra `--host`.
         * A Windows path can't hold a double quote, so only these values can.
         */
        internal fun windowsQuoteProblem(
            values: List<String?>,
            isWindows: Boolean,
        ): String? {
            val quoted = values.firstOrNull { it != null && '"' in it } ?: return null
            return if (isWindows) {
                "[PostHog] Windows would not pass this value to hog unchanged, because it holds a double quote: $quoted"
            } else {
                null
            }
        }

        /**
         * Why the hog whose `--version` exited with [exitCode] and printed [output] cannot upload JVM
         * sources, with a ProGuard mapping when [withMapping] is set, or null when it can. The output
         * holds stderr too, where a launcher such as Node can warn before hog prints its version.
         */
        internal fun hogVersionProblem(
            exitCode: Int,
            output: List<String>,
            withMapping: Boolean = false,
        ): String? {
            val version =
                output.firstOrNull { it.startsWith(PostHogCli.POSTHOG_CLI.executableName) || SEMVER.containsMatchIn(it) }
            if (version != null && version.startsWith(PostHogCli.POSTHOG_CLI.executableName)) {
                return POSTHOG_CLI_PROBLEM
            }
            if (exitCode != 0) {
                return "[PostHog] Could not run hog: `hog --version` exited with code $exitCode" +
                    (output.firstOrNull()?.let { ": $it" } ?: "") + "."
            }
            return hogVersionProblem(version ?: output.firstOrNull().orEmpty(), withMapping)
        }

        /**
         * Why the hog that printed [version] for `--version` cannot upload JVM sources, with a
         * ProGuard mapping when [withMapping] is set, or null when it can. A prerelease suffix is
         * ignored, and a version that doesn't parse counts as too old.
         */
        internal fun hogVersionProblem(
            version: String,
            withMapping: Boolean = false,
        ): String? {
            if (version.startsWith(PostHogCli.POSTHOG_CLI.executableName)) {
                return POSTHOG_CLI_PROBLEM
            }
            val required = if (withMapping) MIN_HOG_VERSION_FOR_MAPPING else MIN_HOG_VERSION
            val found = SEMVER.find(version)?.destructured?.toList()?.map { it.toInt() }
            val minimum = SEMVER.find(required)!!.destructured.toList().map { it.toInt() }
            val newEnough =
                found != null &&
                    found.zip(minimum).firstOrNull { (a, b) -> a != b }.let { it == null || it.first > it.second }
            if (newEnough) {
                return null
            }
            return "[PostHog] hog ${version.ifEmpty { "(no version)" }} is too old to upload JVM sources" +
                (if (withMapping) " with a ProGuard mapping" else "") +
                ". Run `hog upgrade` to get $required or newer."
        }

        private const val CREDENTIALS_HINT =
            "Set HOG_PERSONAL_API_KEY and HOG_PROJECT_ID, log the CI job in with `hog ci setup`, or run `hog auth login`."

        private const val SKIPPED_WARNING =
            "Exceptions from this build show no source code. Set posthog.requireUpload to fail " +
                "the build instead."
    }
}
