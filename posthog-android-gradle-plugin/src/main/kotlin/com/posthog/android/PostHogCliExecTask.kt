// Portions of this file are derived from getsentry/sentry-android-gradle-plugin
// Copyright (c) 2020 Sentry
// Licensed under the MIT License: https://github.com/getsentry/sentry-android-gradle-plugin/blob/main/LICENSE

package com.posthog.android

import org.apache.tools.ant.taskdefs.condition.Os
import org.gradle.api.GradleException
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Exec
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Optional
import org.gradle.work.DisableCachingByDefault
import java.io.File

/**
 * Runs hog, PostHog's command line, or posthog-cli when hog isn't installed.
 * Both upload the same symbol sets to the same releases.
 */
@DisableCachingByDefault(because = "abstract task, should not be used directly")
public abstract class PostHogCliExecTask : Exec() {
    /**
     * The CLI to run. Unset, the task looks for `hog` and then `posthog-cli` on PATH, in the usual
     * install locations, and in the project's node_modules. `hog` or `posthog-cli` looks for that
     * CLI only. Any other value is a path, run with hog's arguments when the file is named `hog`
     * (`hog.exe`, `hog.cmd`) and with posthog-cli's otherwise.
     */
    @get:Input
    @get:Optional
    public abstract val postHogExecutable: Property<String>

    @get:Input
    @get:Optional
    public abstract val postHogHost: Property<String>

    @get:Input
    @get:Optional
    public abstract val postHogProjectId: Property<String>

    /**
     * A personal API key. Optional with hog, which otherwise uses the CI's OIDC login
     * (`hog ci setup`) or the machine's `hog auth login`.
     */
    @get:Input
    @get:Optional
    public abstract val postHogApiKey: Property<String>

    @get:Input
    @get:Optional
    public abstract val postHogDotenvFile: Property<String>

    // Named per class loader: projects that apply the plugin separately load their own copy of the
    // service class, and a registration made from another copy can't be cast to this one.
    private val buildWarnings: Provider<PostHogBuildWarnings> =
        project.gradle.sharedServices.registerIfAbsent(
            "postHogBuildWarnings${System.identityHashCode(PostHogBuildWarnings::class.java)}",
            PostHogBuildWarnings::class.java,
        ) {}

    init {
        usesService(buildWarnings)
    }

    override fun exec() {
        val configured = postHogExecutable.orNull
        // Probe against the task's environment (defaults to the process env but
        // respects a PATH configured on the task) so discovery and execution agree.
        val taskEnvironment = environment.mapValues { it.value.toString() }
        val resolved =
            resolvePostHogCli(
                configured = configured,
                logger = logger,
                environment = taskEnvironment,
                // Upload task registrations set workingDir(project.rootDir), which is android/
                // in a standard React Native project. The resolver also checks its parent.
                workingDirectory = workingDir,
            )
        if (resolved.executable != configured && File(resolved.executable).isAbsolute) {
            // npm installs both CLIs as node shims; prepend the discovered
            // bin dir so the shim's `env node` resolves alongside it.
            val executables = listOfNotNull(resolved.executable, resolveNodeExecutable(taskEnvironment))
            val (pathKey, pathValue) = prependExecutableDirectoriesToPath(executables, taskEnvironment)
            environment(pathKey, pathValue)
        }

        val args = mutableListOf<String>()
        when (resolved.cli) {
            PostHogCli.HOG -> {
                getHogArguments(args)
                // hog prints JSON when stdout is a pipe, as it is under Gradle, or when an agent
                // runs the build. Text keeps the build log the same wherever the build runs.
                args.addAll(listOf("-o", "text"))
            }
            PostHogCli.POSTHOG_CLI -> {
                buildWarnings.get().warnOnce(logger, postHogCliDeprecationWarning(taskEnvironment))
                getArguments(args)
            }
        }
        val commandLine =
            postHogCliCommandLine(resolved.executable, args).also {
                logger.info("cli command line: $it")
            }
        executable = commandLine.first()
        args(commandLine.drop(1))

        val cliEnvironment =
            postHogCliEnvironment(
                cli = resolved.cli,
                host = postHogHost.orNull,
                projectId = postHogProjectId.orNull,
                apiKey = postHogApiKey.orNull,
                dotenvFile = postHogDotenvFile.orNull,
            )
        cliEnvironment.forEach { (name, value) -> environment(name, value) }

        if (resolved.cli == PostHogCli.HOG) {
            val legacy = mapLegacyHogVariables(taskEnvironment, workingDir, cliEnvironment)
            legacy.variables.forEach { (name, value) -> environment(name, value) }
            legacy.warnings.forEach { buildWarnings.get().warnOnce(logger, it) }

            val hogEnvironment = taskEnvironment + cliEnvironment + legacy.variables
            val hostVariable = PostHogCli.HOG.hostVariable
            (legacy.variables[hostVariable] ?: cliEnvironment[hostVariable])?.let {
                environment(hostVariable, hogHost(it, hogEnvironment, workingDir))
            }

            hogOidcHint(hogEnvironment, workingDir)?.let { buildWarnings.get().warnOnce(logger, it) }

            execHog()
            return
        }

        super.exec()
    }

    /** Runs hog, and points a run that has no login at the command that keeps posthog-cli's login. */
    private fun execHog() {
        val ignoreExitValue = isIgnoreExitValue
        isIgnoreExitValue = true
        try {
            super.exec()
        } finally {
            isIgnoreExitValue = ignoreExitValue
        }

        val result = executionResult.get()
        if (ignoreExitValue) {
            return
        }
        if (result.exitValue == HOG_EXIT_NEEDS_PERSON) {
            throw GradleException("[PostHog] hog finished with exit value $HOG_EXIT_NEEDS_PERSON. $HOG_LOGIN_HINT")
        }
        result.assertNormalExitValue()
    }

    /** Arguments for posthog-cli. */
    protected abstract fun getArguments(args: MutableList<String>)

    /** Arguments for hog. */
    protected abstract fun getHogArguments(args: MutableList<String>)
}

/** hog's exit code when a person has to act first, such as logging in. */
private const val HOG_EXIT_NEEDS_PERSON = 3

internal const val HOG_LOGIN_HINT =
    "To log in, run `hog auth migrate` when posthog-cli is logged in on this machine, or `hog auth login`."

internal fun postHogCliCommandLine(
    executable: String,
    args: List<String>,
    isWindows: Boolean = Os.isFamily(Os.FAMILY_WINDOWS),
): List<String> {
    // On Windows a bare name may be an npm .cmd shim, which only cmd can find and run.
    // An .exe runs directly, which also keeps cmd from mangling a quoted path with spaces.
    if (isWindows && !executable.endsWith(".exe", ignoreCase = true)) {
        return listOf("cmd", "/c", executable) + args
    }
    return listOf(executable) + args
}
