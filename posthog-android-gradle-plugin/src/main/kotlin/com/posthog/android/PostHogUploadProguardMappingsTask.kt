// Portions of this file are derived from getsentry/sentry-android-gradle-plugin
// Copyright (c) 2020 Sentry
// Licensed under the MIT License: https://github.com/getsentry/sentry-android-gradle-plugin/blob/main/LICENSE

package com.posthog.android

import org.gradle.api.Project
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskProvider
import org.gradle.work.DisableCachingByDefault
import java.io.File

@DisableCachingByDefault(because = "Uploads should not be cached")
public abstract class PostHogUploadProguardMappingsTask : PostHogCliExecTask() {
    init {
        description = "Uploads the proguard mappings file to PostHog"

        // Allows gradle to consider this task up-to-date if the inputs haven't changed
        // As this task does not have any outputs, it will always be considered to be out-of-date
        // otherwise
        // More info here
        // https://docs.gradle.org/current/userguide/more_about_tasks.html#sec:task_outcomes
        // and
        // https://docs.gradle.org/current/userguide/incremental_build.html#sec:custom_up_to_date_logic
        outputs.upToDateWhen { true }

        // Off unless a build opts in. The CLI then fails a content mismatch,
        // which is its default.
        skipOnConflict.convention(false)
        force.convention(false)
    }

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    public abstract val mapIdFile: RegularFileProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract var mappingsFiles: Provider<FileCollection>

    @get:Input
    @get:Optional
    public abstract val releaseName: Property<String>

    @get:Input
    @get:Optional
    public abstract val releaseVersion: Property<String>

    @get:Input
    @get:Optional
    public abstract val build: Property<Int>

    @Deprecated("The value is ignored. The mapping always binds to the release the build creates.")
    @get:Input
    @get:Optional
    public abstract val releaseMode: Property<String>

    /**
     * Passes `--skip-on-conflict` to the upload when set. An existing symbol
     * set with the same map id but different content is left unchanged and the
     * upload succeeds. Off by default, which fails that upload.
     *
     * Mutually exclusive with [force]. Requires hog, or posthog-cli >= 0.7.12.
     */
    @get:Input
    public abstract val skipOnConflict: Property<Boolean>

    /**
     * Passes `--force` to the upload when set, so an existing symbol set whose
     * content has changed is overwritten. Off by default, which fails that upload.
     *
     * Mutually exclusive with [skipOnConflict]. Requires hog, or posthog-cli >= 0.7.12.
     */
    @get:Input
    public abstract val force: Property<Boolean>

    override fun exec() {
        if (!mappingsFiles.isPresent || mappingsFiles.get().isEmpty) {
            error("[PostHog] Mapping files are missing!")
        }

        // Warns at execution time on purpose: a configuration-time warning goes silent on a reused
        // configuration cache entry, and the plugin wires the posthog.releaseMode gradle property
        // into this input so it lands here on every executed upload.
        @Suppress("DEPRECATION")
        val deprecatedReleaseMode = releaseMode
        if (deprecatedReleaseMode.isPresent) {
            logger.warn(
                "[PostHog] releaseMode is deprecated and ignored. The mapping uploads bound to " +
                    "the release this build creates. Remove posthog.releaseMode, or the " +
                    "releaseMode assignment on this task.",
            )
        }

        // POSTHOG_RELEASE_MODE=event used to select event mode here too, so a build that still
        // carries it gets told that the mapping binds again. The variable keeps steering the
        // PostHog sourcemap and hermes uploads, so the message does not ask to remove it.
        val inheritedReleaseMode = System.getenv("POSTHOG_RELEASE_MODE")?.trim()
        if (!inheritedReleaseMode.isNullOrEmpty() && inheritedReleaseMode != "symbol-set") {
            logger.warn(
                "[PostHog] POSTHOG_RELEASE_MODE no longer affects the proguard mapping upload. " +
                    "The mapping uploads bound to the release this build creates.",
            )
        }

        // The mapping always binds to the release this build creates. posthog-cli 0.13.0 up to
        // the release that carries PostHog/posthog#92401 reads POSTHOG_RELEASE_MODE on `proguard
        // upload`, and an Exec task inherits the daemon environment, so a value set for another
        // tool would leave the mapping release-independent on those versions. Pin it. Older and
        // newer CLIs ignore the variable, and hog reads only HOG_RELEASE_MODE, which applies to
        // JavaScript alone, so the pin can go once that range has aged out.
        environment("POSTHOG_RELEASE_MODE", "symbol-set")
        super.exec()
    }

    override fun getArguments(args: MutableList<String>) {
        args.addAll(listOf("exp", "proguard", "upload", "--path", mappingFile().toString(), "--map-id", mapId()))
        addReleaseAndConflictArguments(args)
    }

    override fun getHogArguments(args: MutableList<String>) {
        // --kind reads the file as a mapping, as posthog-cli's proguard command did, instead of detecting its type.
        args.addAll(
            listOf("error-tracking", "upload", mappingFile().toString(), "--kind", "proguard", "--map-id", mapId()),
        )
        addReleaseAndConflictArguments(args)
    }

    private fun mapId(): String = readMapIdFromFile(mapIdFile.get().asFile)

    private fun mappingFile(): File {
        val firstExistingFile = mappingsFiles.get().files.firstOrNull { it.exists() }
        if (firstExistingFile != null) {
            return firstExistingFile
        }
        logger.warn(
            "None of the provided mappingFiles was found on disk. " +
                "Upload is most likely going to be skipped",
        )
        return mappingsFiles.get().files.first()
    }

    private fun addReleaseAndConflictArguments(args: MutableList<String>) {
        releaseName.orNull?.takeIf { it.isNotEmpty() }?.let {
            args.add("--release-name")
            args.add(it)
        }
        releaseVersion.orNull?.takeIf { it.isNotEmpty() }?.let {
            args.add("--release-version")
            args.add(it)
        }
        build.orNull?.takeIf { it > 0 }?.let {
            args.add("--build")
            args.add(it.toString())
        }
        // Both CLIs reject the two flags together. Fail here so the build error
        // names the task properties instead of a usage error from the CLI.
        if (skipOnConflict.get() && force.get()) {
            error(
                "[PostHog] skipOnConflict and force cannot both be set. " +
                    "The CLI accepts only one of --skip-on-conflict and --force.",
            )
        }
        if (skipOnConflict.get()) {
            args.add("--skip-on-conflict")
        }
        if (force.get()) {
            args.add("--force")
        }
    }

    internal companion object {
        fun register(
            project: Project,
            generateMapIdTask: Provider<PostHogGenerateMapIdTask>,
            mappingFiles: Provider<FileCollection>,
            skipOnConflict: Provider<Boolean>,
            force: Provider<Boolean>,
            taskSuffix: String = "",
            releaseName: Provider<String>? = null,
            releaseVersion: Provider<String>? = null,
            build: Provider<Int>? = null,
        ): TaskProvider<PostHogUploadProguardMappingsTask> {
            val uploadPostHogProguardMappingsTask =
                project.tasks.register(
                    "uploadPostHogProguardMappings$taskSuffix",
                    PostHogUploadProguardMappingsTask::class.java,
                ) {
                    dependsOn(generateMapIdTask)
                    workingDir(project.rootDir)
                    this.mapIdFile.set(generateMapIdTask.flatMap { it.outputFile })
                    this.mappingsFiles = mappingFiles
                    this.skipOnConflict.convention(skipOnConflict)
                    this.force.convention(force)
                    releaseName?.let { this.releaseName.set(it) }
                    releaseVersion?.let { this.releaseVersion.set(it) }
                    build?.let { this.build.set(it) }
                    // Feeds the deprecated property into the execution-time warning above.
                    // gradleProperty is the configuration-cache-safe read.
                    @Suppress("DEPRECATION")
                    this.releaseMode.set(project.providers.gradleProperty(POSTHOG_RELEASE_MODE_PROPERTY))
                    resolvePostHogDotenvFile(project)?.let { this.postHogDotenvFile.set(it) }
                }
            return uploadPostHogProguardMappingsTask
        }
    }
}
