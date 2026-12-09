package com.posthog.jvm

import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property

/**
 * Build configuration for the `com.posthog.jvm` plugin, applied as:
 *
 * ```kotlin
 * posthog {
 *     requireUpload.set(true)
 * }
 * ```
 *
 * Each value except [additionalSourceDirs] and the ProGuard values also reads a Gradle property,
 * for example `-Pposthog.requireUpload=true`, when the build script does not set it.
 */
public abstract class PostHogJvmPluginExtension {
    /**
     * Skips the source upload. The build then ships no `posthog-meta.properties`, so its
     * exceptions show no source code. Gradle property: `posthog.skip`. Off by default.
     *
     * Use this instead of excluding the upload task (`-x`): the task also deletes the file an
     * earlier build left behind, so the app never reports the id of other code.
     */
    public abstract val skip: Property<Boolean>

    /**
     * Makes the upload required. By default only a CI build uploads, and not offline or in a
     * `java-library` project, so local builds do not upload work in progress or need the network.
     * When hog or PostHog credentials are missing, or the upload fails, the plugin warns
     * and the build goes on without an id. With this set, every build uploads, also outside CI,
     * and each of those problems fails the build. Set it in the build that deploys the
     * application, for example in a Dockerfile, so that it never ships a build whose exceptions
     * show no source code. Gradle property: `posthog.requireUpload`. Off by default.
     */
    public abstract val requireUpload: Property<Boolean>

    /**
     * The release the build belongs to. Exceptions from the build report it. Defaults to the
     * project name. Gradle property: `posthog.releaseName`.
     */
    public abstract val releaseName: Property<String>

    /**
     * The version of that release. When unset, hog uses the current git commit, from the
     * repository or from the CI environment, so every deployed commit is its own release. A build
     * with no git commit and no version has no release, so its exceptions report none.
     * Gradle property: `posthog.releaseVersion`.
     */
    public abstract val releaseVersion: Property<String>

    /**
     * Path to hog, PostHog's command line, which runs the upload. When unset, the plugin looks on
     * PATH, in the common install locations and, outside Windows, in the root project's
     * node_modules.
     * Gradle property: `posthog.hogExecutable`.
     */
    public abstract val hogExecutable: Property<String>

    /**
     * More source directories to upload with the `main` source set, for example those of the
     * other modules of a multi-module build. The SDK sends one id per application, so code from
     * another module shows source code only when its sources are part of this upload. The upload
     * task warns about a directory that does not exist. Only the build script sets it.
     */
    public abstract val additionalSourceDirs: ConfigurableFileCollection

    /**
     * The name of the task that runs ProGuard or R8 on the application jar, for a build that
     * obfuscates it. Set it with [proguardMapping] and [proguardJar]. The upload then runs after
     * that task, uploads the mapping with the sources, so PostHog deobfuscates each frame before it
     * shows its code, and writes `posthog-meta.properties` into [proguardJar] instead of the
     * outputs of the `main` source set. Only the build script sets it.
     */
    public abstract val proguardTask: Property<String>

    /** The mapping [proguardTask] writes, as its `printmapping` option names it. */
    public abstract val proguardMapping: RegularFileProperty

    /** The obfuscated jar [proguardTask] writes, as its `outjars` option names it. */
    public abstract val proguardJar: RegularFileProperty
}
