package com.posthog.jvm

import com.posthog.android.HOG_EXIT_NEEDS_PERSON
import com.posthog.android.HOG_INSTALL_COMMANDS
import com.posthog.android.PostHogCli
import com.posthog.android.PostHogCliExecTask
import com.posthog.android.ResolvedPostHogCli
import com.posthog.android.isPostHogCliInstalled
import com.posthog.android.postHogCliCommandLine
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.nio.charset.Charset

/**
 * Uploads the application's sources with `hog error-tracking process --kind jvm`, which writes the
 * id they were uploaded under, and the id of the build's release, into `posthog-meta.properties` in
 * [outputDirectory]. The plugin adds that directory to the outputs of the `main` source set, so
 * every archive of the application carries the ids of the sources it was built from and of its
 * release. The PostHog server SDK reads the file at startup, sends the first id on every exception
 * frame, and sends the release id with every exception.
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

    override fun exec() {
        val metaProperties = outputDirectory.file(POSTHOG_META_PROPERTIES_FILE).get().asFile
        // A file left by an earlier build would point this build's exceptions at that build's
        // sources. hog removes it too, but the skips below never start hog.
        if (metaProperties.exists() && !metaProperties.delete()) {
            error("[PostHog] Could not delete the stale $metaProperties")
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
        if (!requireUpload.get()) {
            reasonToSkipOptionalUpload()?.let {
                logger.lifecycle("[PostHog] Skipping the source upload: $it. Set posthog.requireUpload to upload anyway.")
                return
            }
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

        try {
            val (versionExitCode, versionOutput) = hogVersion(hog)
            hogVersionProblem(versionExitCode, versionOutput)?.let {
                skipOrFail(it)
                return
            }
            uploadRoots = utf8Roots(sourceRoots)
            runCli(hog)
        } catch (e: Exception) {
            skipOrFail("[PostHog] Could not run hog (${hog.executable}): ${e.message?.removePrefix("[PostHog] ")}")
            return
        }
        exitProblem(executionResult.get().exitValue)?.let {
            skipOrFail(it)
            return
        }

        if (!metaProperties.isFile) {
            skipOrFail("[PostHog] hog exited successfully but did not write $metaProperties.")
        }
    }

    override fun getHogArguments(args: MutableList<String>) {
        args.addAll(listOf("error-tracking", "process"))
        uploadRoots.forEach { args.add(it.absolutePath) }
        args.addAll(listOf("--kind", "jvm", "--meta-out", outputDirectory.get().asFile.absolutePath))
        releaseName.orNull?.takeIf { it.isNotBlank() }?.let {
            args.add("--release-name")
            args.add(it)
        }
        releaseVersion.orNull?.takeIf { it.isNotBlank() }?.let {
            args.add("--release-version")
            args.add(it)
        }
    }

    override fun getArguments(args: MutableList<String>): Unit = error("[PostHog] Only hog uploads JVM sources")

    /**
     * The exit code of `hog --version` in the environment the upload runs in, and the lines it
     * printed to stdout and stderr.
     */
    private fun hogVersion(hog: ResolvedPostHogCli): Pair<Int, List<String>> {
        val taskEnvironment = taskEnvironment()
        val probeEnvironment = taskEnvironment + listOfNotNull(cliPath(hog, taskEnvironment))
        val process =
            ProcessBuilder(postHogCliCommandLine(hog.executable, listOf("--version")))
                .directory(workingDir)
                .redirectErrorStream(true)
                .apply {
                    environment().clear()
                    environment().putAll(probeEnvironment)
                }.start()
        val output = process.inputStream.bufferedReader().use { it.readLines() }
        return process.waitFor() to output.map { it.trim() }.filter { it.isNotEmpty() }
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
            offline.get() -> "Gradle runs offline"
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
        return Utf8Sources.copy(roots, encoding, File(temporaryDir, "utf8-sources"), buildDirectory.get().asFile)
    }

    internal companion object {
        const val POSTHOG_META_PROPERTIES_FILE: String = "posthog-meta.properties"

        private const val HOG_EXIT_USAGE = 2

        // The first hog release with `hog error-tracking bundle`.
        internal const val MIN_HOG_VERSION: String = "1.1.0"

        private val POSTHOG_CLI_PROBLEM =
            "[PostHog] posthog-cli can't upload JVM sources. Install hog: $HOG_INSTALL_COMMANDS."

        private val SEMVER = Regex("""^v?(\d+)\.(\d+)\.(\d+)""")

        /**
         * Why the hog whose `--version` exited with [exitCode] and printed [output] cannot upload JVM
         * sources, or null when it can. The output holds stderr too, where a launcher such as Node
         * can warn before hog prints its version.
         */
        internal fun hogVersionProblem(
            exitCode: Int,
            output: List<String>,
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
            return hogVersionProblem(version ?: output.firstOrNull().orEmpty())
        }

        /**
         * Why the hog that printed [version] for `--version` cannot upload JVM sources, or null when
         * it can. A prerelease suffix is ignored, and a version that doesn't parse counts as too old.
         */
        internal fun hogVersionProblem(version: String): String? {
            if (version.startsWith(PostHogCli.POSTHOG_CLI.executableName)) {
                return POSTHOG_CLI_PROBLEM
            }
            val found = SEMVER.find(version)?.destructured?.toList()?.map { it.toInt() }
            val minimum = SEMVER.find(MIN_HOG_VERSION)!!.destructured.toList().map { it.toInt() }
            val newEnough =
                found != null &&
                    found.zip(minimum).firstOrNull { (a, b) -> a != b }.let { it == null || it.first > it.second }
            if (newEnough) {
                return null
            }
            return "[PostHog] hog ${version.ifEmpty { "(no version)" }} is too old to upload JVM sources. " +
                "Run `hog upgrade` to get $MIN_HOG_VERSION or newer."
        }

        private const val CREDENTIALS_HINT =
            "Set HOG_PERSONAL_API_KEY and HOG_PROJECT_ID, log the CI job in with `hog ci setup`, or run `hog auth login`."

        private const val SKIPPED_WARNING =
            "Exceptions from this build show no source code. Set posthog.requireUpload to fail " +
                "the build instead."
    }
}
