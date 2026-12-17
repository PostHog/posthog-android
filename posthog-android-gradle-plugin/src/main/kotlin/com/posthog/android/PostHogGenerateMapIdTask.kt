// Portions of this file are derived from getsentry/sentry-android-gradle-plugin
// Copyright (c) 2020 Sentry
// Licensed under the MIT License: https://github.com/getsentry/sentry-android-gradle-plugin/blob/main/LICENSE

package com.posthog.android

import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.Directory
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.TaskProvider
import org.gradle.work.DisableCachingByDefault
import java.util.UUID

@DisableCachingByDefault
public abstract class PostHogGenerateMapIdTask : PropertiesFileOutputTask() {
    init {
        description =
            "Generates a unique build ID to be used when uploading the PostHog mapping file"
    }

    @get:Internal
    override val outputFile: Provider<RegularFile>
        get() = output.file(POSTHOG_MAP_ID_OUTPUT)

    @get:Internal
    public abstract val proguardMappingFiles: ConfigurableFileCollection

    @TaskAction
    protected fun generateProperties() {
        val outputDir = output.get().asFile
        outputDir.mkdirs()

        val mappingFiles = proguardMappingFiles.files
        if (mappingFiles.isEmpty()) {
            error("[PostHog] No R8/ProGuard mapping file was found, $UNUSABLE_MAPPING")
        }
        mappingFiles.firstOrNull { !it.isFile || it.length() == 0L }?.let { mappingFile ->
            val problem = if (mappingFile.isFile) "is empty" else "is missing"
            error("[PostHog] The R8/ProGuard mapping file ${mappingFile.absolutePath} $problem, $UNUSABLE_MAPPING")
        }

        val proguardMappingFileHash = mappingFiles.joinToString { it.contentHash() }
        val uuid = UUID.nameUUIDFromBytes(proguardMappingFileHash.toByteArray())
        outputFile.get().asFile.writer().use { writer ->
            writer.appendLine("$POSTHOG_PROGUARD_MAPPING_MAP_ID_PROPERTY=$uuid")
        }

        logger.info("PostHogGenerateMapIdTask - outputFile: $outputFile, uuid: $uuid")
    }

    internal companion object {
        private const val UNUSABLE_MAPPING =
            "so no map id can be generated and crashes from this build could not be deobfuscated."
        const val POSTHOG_MAP_ID_OUTPUT = "posthog-proguard-map-id.properties"
        const val POSTHOG_PROGUARD_MAPPING_MAP_ID_PROPERTY = "io.posthog.proguard.mapid"

        fun register(
            project: Project,
            output: Provider<Directory>? = null,
            proguardMappingFile: Provider<FileCollection>?,
            taskSuffix: String = "",
        ): TaskProvider<PostHogGenerateMapIdTask> {
            val generateMapIdTask =
                project.tasks.register(
                    "postHogGenerateMapIdTask$taskSuffix",
                    PostHogGenerateMapIdTask::class.java,
                ) {
                    output?.let {
                        this.output.set(it)
                    }
                    proguardMappingFile?.let {
                        this.proguardMappingFiles.from(proguardMappingFile)
                        // proguardMappingFiles is @Internal, so Gradle infers no dependency on the mapping's producer.
                        dependsOn(this.proguardMappingFiles)
                    }
                    this.outputs.upToDateWhen { false }
                }

            return generateMapIdTask
        }
    }
}
