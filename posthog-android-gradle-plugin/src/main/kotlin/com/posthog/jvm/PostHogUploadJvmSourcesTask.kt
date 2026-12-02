package com.posthog.jvm

import com.posthog.android.CMD_UNSAFE_HINT
import com.posthog.android.HOG_EXIT_NEEDS_PERSON
import com.posthog.android.HOG_INSTALL_COMMANDS
import com.posthog.android.HOG_LOGIN_HINT
import com.posthog.android.PostHogCli
import com.posthog.android.PostHogCliExecTask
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
import java.nio.charset.Charset

/**
 * Uploads the application's sources with `hog error-tracking process --kind jvm`, which writes the
 * id they were uploaded under, and the id of the build's release, into `posthog-meta.properties` in
 * [outputDirectory]. The plugin adds that directory to the outputs of the `main` source set, so
 * every archive of the application carries the ids of the sources it was built from and of its
 * release. The PostHog server SDK reads the file at startup, sends the first id on every exception
 * frame, and sends the release id with every exception.
 *
 * Only hog has this upload. When the build would run posthog-cli, the task skips the upload.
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
     * The encoding of the Java sources, as `compileJava` reads them. When it is not UTF-8, the task
     * uploads UTF-8 copies, because hog reads every file as UTF-8 and skips one it cannot decode.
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

        val resolved = resolveCli(warnWhenMissing = false)
        if (resolved.cli != PostHogCli.HOG) {
            skipOrFail(
                "[PostHog] Only hog uploads JVM sources, and this build would run posthog-cli " +
                    "(${resolved.executable}). Install hog ($HOG_INSTALL_COMMANDS), or point " +
                    "posthog.cliExecutable at hog.",
            )
            return
        }
        if (!isPostHogCliInstalled(resolved.executable, taskEnvironment())) {
            skipOrFail("[PostHog] hog was not found. Install it ($HOG_INSTALL_COMMANDS), or set posthog.cliExecutable.")
            return
        }

        uploadRoots = sourceRootsToUpload()
        cmdProblemWithArguments(resolved)?.let {
            skipOrFail("[PostHog] $it $CMD_UNSAFE_HINT")
            return
        }

        isIgnoreExitValue = true
        try {
            runCli(resolved)
        } catch (e: Exception) {
            skipOrFail("[PostHog] Could not run hog (${resolved.executable}): ${e.message}")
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

    /** Why hog's [exitValue] means the upload did not happen, or null when it did. */
    private fun exitProblem(exitValue: Int): String? =
        when (exitValue) {
            0 -> null
            HOG_EXIT_USAGE ->
                "[PostHog] hog exited with code $HOG_EXIT_USAGE, because it did not accept the command. " +
                    "A hog from before JVM source uploads has no such command, so update it (hog upgrade)."
            HOG_EXIT_NEEDS_PERSON ->
                "[PostHog] hog exited with code $HOG_EXIT_NEEDS_PERSON: it found no PostHog credentials, or " +
                    "needs a person to log in again. $HOG_LOGIN_HINT"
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

        private const val HOG_EXIT_USAGE = 2

        private const val SKIPPED_WARNING =
            "Exceptions from this build show no source code. Set posthog.requireUpload to fail " +
                "the build instead."
    }
}
