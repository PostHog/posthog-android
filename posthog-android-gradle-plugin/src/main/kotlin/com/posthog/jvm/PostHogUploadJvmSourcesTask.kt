package com.posthog.jvm

import com.posthog.android.CMD_UNSAFE_HINT
import com.posthog.android.PostHogCliExecTask
import com.posthog.android.PostHogCliOutput
import com.posthog.android.cmdProblem
import com.posthog.android.isPostHogCliInstalled
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.io.IOException
import java.nio.charset.Charset

/**
 * Uploads the application's sources with `posthog-cli jvm upload`, and writes the id they were
 * uploaded under, and the id of the build's release, into `posthog-meta.properties` in
 * [outputDirectory]. The plugin adds that directory to the outputs of the `main` source set, so
 * every archive of the application carries the ids of the sources it was built from and of its
 * release. The PostHog
 * server SDK reads the file at startup, sends the first id on every exception frame, and sends the
 * release id with every exception.
 */
@DisableCachingByDefault(because = "Uploads should not be cached")
public abstract class PostHogUploadJvmSourcesTask : PostHogCliExecTask() {
    /**
     * The directories to upload. Only Java and Kotlin files in them are uploaded.
     *
     * Internal, so that Gradle does not hash every source file a second time: posthog-cli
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
     * The encoding of the Java sources, as `compileJava` reads them. When it is not UTF-8, the task
     * uploads UTF-8 copies, because posthog-cli reads every file as UTF-8 and skips one it cannot
     * decode.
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
        // The file holds the release id, and the default release version is the git commit,
        // which is no input of this task. Without credentials the task uploads nothing, and a
        // later build with credentials must still upload. posthog-cli checks with the server and
        // sends no source files when they are already there, so a run of unchanged code is cheap.
        outputs.upToDateWhen { false }
    }

    private var uploadRoots: List<File> = emptyList()

    override fun exec() {
        val metaProperties = outputDirectory.file(POSTHOG_META_PROPERTIES_FILE).get().asFile
        // A file left by an earlier build would point this build's exceptions at that build's
        // sources, so it goes first, and a skipped or failed run leaves no id behind.
        if (metaProperties.exists() && !metaProperties.delete()) {
            error("[PostHog] Could not delete the stale $metaProperties")
        }

        if (skip.get()) {
            logger.lifecycle("[PostHog] Skipping the source upload (posthog.skip is set)")
            return
        }
        if (existingSourceDirectories().isEmpty()) {
            logger.info("[PostHog] Skipping the source upload: none of the source directories exist")
            return
        }
        if (!requireUpload.get()) {
            reasonToSkipOptionalUpload()?.let {
                logger.lifecycle("[PostHog] Skipping the source upload: $it. Set posthog.requireUpload to upload anyway.")
                return
            }
        }

        val executable = resolvePostHogCli(warnWhenMissing = false)
        if (!isPostHogCliInstalled(executable, taskEnvironment())) {
            skipOrFail("[PostHog] posthog-cli was not found$INSTALL_HINT")
            return
        }
        // The help probe runs through cmd too, so an unsafe path must stop before it.
        val helpArguments = listOf("jvm", "upload", "--help")
        cmdProblem(executable, helpArguments)?.let {
            skipOrFail("[PostHog] $it $CMD_UNSAFE_HINT")
            return
        }
        // A posthog-cli from before `jvm upload` exits with an error on the unknown subcommand,
        // which would fail the build even when the upload is optional.
        val help =
            try {
                queryPostHogCli(executable, helpArguments)
            } catch (e: IOException) {
                skipOrFail("[PostHog] Could not run posthog-cli ($executable): ${e.message}$INSTALL_HINT")
                return
            }
        jvmUploadProblem(executable, help)?.let {
            skipOrFail(it)
            return
        }

        uploadRoots = sourceRootsToUpload()
        cmdProblemWithArguments(executable)?.let {
            skipOrFail("[PostHog] $it $CMD_UNSAFE_HINT")
            return
        }

        isIgnoreExitValue = true
        try {
            runPostHogCli(executable)
        } catch (e: Exception) {
            skipOrFail("[PostHog] Could not run posthog-cli ($executable): ${e.message}")
            return
        }
        val exitValue = executionResult.get().exitValue
        if (exitValue != 0) {
            // posthog-cli writes the file only after a successful upload, but an id from a failed
            // run must never ship.
            metaProperties.delete()
            skipOrFail("[PostHog] posthog-cli exited with code $exitValue.")
            return
        }

        if (!metaProperties.isFile) {
            if (requireUpload.get()) {
                error("[PostHog] posthog-cli exited successfully but did not write $metaProperties")
            }
            // posthog-cli skips the upload when it finds no credentials, and logs why.
            logger.warn("[PostHog] The source upload was skipped. $SKIPPED_WARNING")
        }
    }

    override fun getArguments(args: MutableList<String>) {
        args.add("jvm")
        args.add("upload")
        uploadRoots.forEach {
            args.add("--source")
            args.add(it.absolutePath)
        }
        args.add("--meta-out")
        args.add(outputDirectory.get().asFile.absolutePath)
        if (!requireUpload.get()) {
            args.add("--skip-without-credentials")
        }
        releaseName.orNull?.takeIf { it.isNotBlank() }?.let {
            args.add("--release-name")
            args.add(it)
        }
        releaseVersion.orNull?.takeIf { it.isNotBlank() }?.let {
            args.add("--release-version")
            args.add(it)
        }
    }

    /** Why [help], the output of `jvm upload --help`, shows that the CLI cannot run the upload. */
    private fun jvmUploadProblem(
        executable: String,
        help: PostHogCliOutput,
    ): String? {
        logger.debug("[PostHog] posthog-cli jvm upload --help exited with ${help.exitCode}:\n${help.output}")
        if (help.exitCode == 0 && help.output.contains("--skip-without-credentials")) {
            return null
        }
        // How clap rejects a subcommand or an option it does not know.
        if (help.exitCode == 0 || "unrecognized subcommand" in help.output || "unexpected argument" in help.output) {
            return "[PostHog] posthog-cli ($executable) is too old: it has no jvm upload command$UPDATE_HINT"
        }
        val firstLine = help.output.trim().lineSequence().firstOrNull().orEmpty()
        return "[PostHog] Could not run posthog-cli ($executable): it exited with code ${help.exitCode}" +
            (if (firstLine.isEmpty()) "" else ": $firstLine") + INSTALL_HINT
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

    private fun existingSourceDirectories() = sourceDirectories.files.filter { it.isDirectory }

    private fun sourceRootsToUpload(): List<File> {
        val roots = existingSourceDirectories()
        val encoding = sourceEncoding.orNull?.takeIf { it.isNotBlank() }?.let { Charset.forName(it.trim()) }
        if (encoding == null || Utf8Sources.isUtf8(encoding)) {
            return roots
        }
        logger.info("[PostHog] Uploading UTF-8 copies of the $encoding Java sources")
        return Utf8Sources.copy(roots, encoding, File(temporaryDir, "utf8-sources"), buildDirectory.get().asFile)
    }

    internal companion object {
        const val POSTHOG_META_PROPERTIES_FILE: String = "posthog-meta.properties"

        private const val INSTALL_HINT =
            ". Install it (npm install -g @posthog/cli) or set posthog.cliExecutable."

        private const val UPDATE_HINT =
            ". Update it (npm install -g @posthog/cli@latest or brew upgrade posthog-cli) or set " +
                "posthog.cliExecutable."

        private const val SKIPPED_WARNING =
            "Exceptions from this build show no source code. Set posthog.requireUpload to fail " +
                "the build instead."
    }
}
