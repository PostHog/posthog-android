package com.posthog.jvm

import com.posthog.android.resolvePostHogDotenvFile
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.gradle.api.provider.ProviderFactory
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.compile.JavaCompile
import java.io.File

/**
 * `com.posthog.jvm`: uploads the sources of a server JVM application, so PostHog error tracking
 * shows source code on the frames of the exceptions the PostHog server SDK captures. Apply it in
 * the module that builds the application, not in the libraries it uses.
 *
 * It must not touch Android Gradle plugin classes: the plugin jar only compiles against them, and
 * a server build has none on its classpath.
 */
internal abstract class PostHogJvmGradlePlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val providers = project.providers
        val extension = project.extensions.create("posthog", PostHogJvmPluginExtension::class.java)
        extension.skip.convention(booleanGradleProperty(providers, "posthog.skip"))
        extension.requireUpload.convention(booleanGradleProperty(providers, "posthog.requireUpload"))
        extension.releaseName.convention(providers.gradleProperty("posthog.releaseName").orElse(project.name))
        extension.releaseVersion.convention(providers.gradleProperty("posthog.releaseVersion"))
        extension.hogExecutable.convention(providers.gradleProperty("posthog.hogExecutable"))

        project.pluginManager.withPlugin("com.android.application") {
            project.logger.warn(
                "[PostHog] 'com.posthog.jvm' is for server JVM applications. " +
                    "Apply 'com.posthog.android' in an Android app instead.",
            )
        }

        project.pluginManager.withPlugin("java") {
            val main =
                project.extensions.getByType(SourceSetContainer::class.java)
                    .getByName(SourceSet.MAIN_SOURCE_SET_NAME)
            val projectDir = project.projectDir
            val compileJava = project.tasks.named(main.compileJavaTaskName, JavaCompile::class.java)
            val upload =
                project.tasks.register(UPLOAD_TASK_NAME, PostHogUploadJvmSourcesTask::class.java) {
                    // As the Android upload tasks do, so that a hog in the root project's
                    // node_modules is found from every module.
                    workingDir(project.rootDir)
                    // allJava also holds the Kotlin, Groovy and Scala directories of the source
                    // set. Resources stay out: they hold this task's own output. compileJava
                    // writes the sources that annotation processors generate, such as MapStruct
                    // mappers, into a directory of its own, so the upload runs after it.
                    sourceDirectories.from(
                        main.allJava.sourceDirectories,
                        compileJava.flatMap { it.options.generatedSourceOutputDirectory },
                        extension.additionalSourceDirs,
                    )
                    additionalSourceDirectories.from(extension.additionalSourceDirs)
                    // The property is internal, so Gradle does not infer the tasks that generate
                    // any of the directories.
                    dependsOn(sourceDirectories, compileJava)
                    sourceEncoding.set(compileJava.map { it.options.encoding.orEmpty() })
                    buildDirectory.set(project.layout.buildDirectory)
                    outputDirectory.set(project.layout.buildDirectory.dir("generated/posthog/main"))
                    releaseName.set(extension.releaseName)
                    releaseVersion.set(extension.releaseVersion)
                    requireUpload.set(extension.requireUpload)
                    skip.set(extension.skip)
                    ci.set(isCiBuild(providers))
                    offline.set(project.gradle.startParameter.isOffline)
                    // A blank value, such as -Pposthog.hogExecutable="$HOG" with the variable unset,
                    // means no value.
                    postHogExecutable.set(
                        extension.hogExecutable
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .map { resolveAgainst(projectDir, it) },
                    )
                    resolvePostHogDotenvFile(project)?.let { postHogDotenvFile.set(it) }
                }
            project.afterEvaluate {
                if (extension.proguardTask.isPresent || extension.proguardMapping.isPresent || extension.proguardJar.isPresent) {
                    runAfterProguard(project, extension, upload)
                } else {
                    // An extra output of the main source set, not a resource directory: the upload
                    // runs after compileJava, and a build whose compileJava reads processResources,
                    // as Spring Boot's configuration processor setup does, would otherwise have a
                    // task cycle. jar, bootJar, shadowJar, war, the application distribution, test
                    // and run all take the main output.
                    main.output.dir(mapOf("builtBy" to upload), upload.flatMap { it.outputDirectory })
                }
            }
            // Only CI builds write the file, and it holds a release id that changes with every
            // commit. Tasks that take the runtime classpath, such as test, would otherwise miss the
            // build cache between those builds and local ones.
            project.normalization.runtimeClasspath.ignore(PostHogUploadJvmSourcesTask.POSTHOG_META_PROPERTIES_FILE)

            project.pluginManager.withPlugin("com.google.cloud.tools.jib") {
                project.afterEvaluate { warnWhenJibLeavesOutTheMetaFile(project) }
            }
            project.pluginManager.withPlugin("java-library") {
                upload.configure { javaLibrary.set(true) }
            }
            for (id in APPLICATION_PLUGIN_IDS) {
                project.pluginManager.withPlugin(id) {
                    upload.configure { packagesApplication.set(true) }
                }
            }
        }

        project.afterEvaluate {
            if (!project.pluginManager.hasPlugin("java")) {
                project.logger.warn(
                    "[PostHog] 'com.posthog.jvm' uploads nothing in ${project.path}, because the " +
                        "project applies no Java or Kotlin JVM plugin.",
                )
            }
        }
    }

    /**
     * ProGuard reads the jar that the main output went into and writes a new one, with a mapping
     * whose content goes into the bundle id. So the upload runs after ProGuard and writes the file
     * into the new jar, and the main output stays without it: through it the jar would depend on
     * the upload, and the upload on the jar.
     */
    private fun runAfterProguard(
        project: Project,
        extension: PostHogJvmPluginExtension,
        upload: TaskProvider<PostHogUploadJvmSourcesTask>,
    ) {
        if (!extension.proguardTask.isPresent || !extension.proguardMapping.isPresent || !extension.proguardJar.isPresent) {
            throw GradleException(
                "[PostHog] Set proguardTask, proguardMapping and proguardJar together in the posthog block of " +
                    "${project.path}: the task that runs ProGuard, the mapping it writes and the jar it writes.",
            )
        }
        val taskName = extension.proguardTask.get()
        val proguard =
            try {
                project.tasks.named(taskName)
            } catch (e: org.gradle.api.UnknownTaskException) {
                throw GradleException("[PostHog] proguardTask names $taskName, and ${project.path} has no such task.", e)
            }
        upload.configure {
            dependsOn(proguard)
            proguardMapping.set(extension.proguardMapping)
            proguardJar.set(extension.proguardJar)
        }
        proguard.configure { finalizedBy(upload) }
    }

    // Most CI services set CI. The others are recognized by a variable of their own.
    private fun isCiBuild(providers: ProviderFactory): Provider<Boolean> {
        val ci =
            providers.environmentVariable("CI")
                .map { it.isNotBlank() && !it.trim().equals("false", ignoreCase = true) && it.trim() != "0" }
                .orElse(false)
        return CI_SERVICE_VARIABLES.fold(ci) { isCi, name ->
            isCi.zip(providers.environmentVariable(name).map { it.isNotBlank() }.orElse(false)) { a, b -> a || b }
        }
    }

    // Jib's default exploded mode copies only the classes and resources directories of the main
    // source set. Its packaged mode copies the jar, which holds every output.
    private fun warnWhenJibLeavesOutTheMetaFile(project: Project) {
        val jib = project.extensions.findByName("jib") ?: return
        val mode =
            runCatching { jib.javaClass.getMethod("getContainerizingMode").invoke(jib) as? String }
                .getOrNull()
        if (mode != "packaged") {
            project.logger.warn(
                "[PostHog] Jib's exploded mode leaves posthog-meta.properties out of the image in " +
                    "${project.path}, so its exceptions show no source code. Set " +
                    "jib { containerizingMode = \"packaged\" }.",
            )
        }
    }

    private fun booleanGradleProperty(
        providers: ProviderFactory,
        name: String,
    ): Provider<Boolean> = providers.gradleProperty(name).map { it.trim().toBoolean() }.orElse(false)

    // A path is relative to the project, and a bare name is looked up on PATH.
    private fun resolveAgainst(
        projectDir: File,
        executable: String,
    ): String {
        if (!executable.contains('/') && !executable.contains('\\')) {
            return executable
        }
        val file = File(executable)
        return if (file.isAbsolute) file.path else File(projectDir, executable).normalize().path
    }

    internal companion object {
        const val UPLOAD_TASK_NAME: String = "uploadPostHogJvmSources"

        private val CI_SERVICE_VARIABLES = listOf("JENKINS_URL", "TF_BUILD", "TEAMCITY_VERSION", "CODEBUILD_BUILD_ID")

        // Plugins that package a deployable application, so a java-library project with one of
        // them is an application.
        private val APPLICATION_PLUGIN_IDS =
            listOf(
                "application",
                "war",
                "org.springframework.boot",
                "com.gradleup.shadow",
                "com.github.johnrengelman.shadow",
                "io.ktor.plugin",
                "io.quarkus",
                "io.micronaut.application",
                "com.google.cloud.tools.jib",
            )
    }
}
