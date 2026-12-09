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
        runCli(resolveCli())
    }

    // Probe against the task's environment (defaults to the process env but
    // respects a PATH configured on the task) so discovery and execution agree.
    internal fun taskEnvironment(): Map<String, String> = environment.mapValues { it.value.toString() }

    /** Finds the CLI to run. [isPostHogCliInstalled] tells whether the result can run. */
    internal fun resolveCli(warnWhenMissing: Boolean = true): ResolvedPostHogCli =
        resolvePostHogCli(
            configured = postHogExecutable.orNull,
            logger = logger,
            environment = taskEnvironment(),
            // Upload task registrations set workingDir(project.rootDir), which is android/
            // in a standard React Native project. The resolver also checks its parent.
            workingDirectory = workingDir,
            warnWhenMissing = warnWhenMissing,
        )

    /** The PATH entry that [resolved] needs on top of the task's environment, or null. */
    internal fun cliPath(
        resolved: ResolvedPostHogCli,
        taskEnvironment: Map<String, String>,
    ): Pair<String, String>? {
        if (resolved.executable == postHogExecutable.orNull || !File(resolved.executable).isAbsolute) {
            return null
        }
        // npm installs both CLIs as node shims; prepend the discovered
        // bin dir so the shim's `env node` resolves alongside it.
        val executables = listOfNotNull(resolved.executable, resolveNodeExecutable(taskEnvironment))
        return prependExecutableDirectoriesToPath(executables, taskEnvironment)
    }

    /** Runs [resolved] with this task's arguments and credentials. */
    internal fun runCli(resolved: ResolvedPostHogCli) {
        val taskEnvironment = taskEnvironment()
        cliPath(resolved, taskEnvironment)?.let { (pathKey, pathValue) -> environment(pathKey, pathValue) }

        if (resolved.cli == PostHogCli.POSTHOG_CLI) {
            buildWarnings.get().warnOnce(logger, postHogCliDeprecationWarning(taskEnvironment))
        }
        val commandLine =
            postHogCliCommandLine(resolved.executable, cliArguments(resolved.cli)).also {
                logger.info("cli command line: $it")
            }
        executable = commandLine.first()
        args(commandLine.drop(1))
        cmdEnvironment(resolved.executable).forEach { (name, value) -> environment(name, value) }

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

    private fun cliArguments(cli: PostHogCli): List<String> {
        val args = mutableListOf<String>()
        when (cli) {
            PostHogCli.HOG -> {
                getHogArguments(args)
                // hog prints JSON when stdout is a pipe, as it is under Gradle, or when an agent
                // runs the build. Text keeps the build log the same wherever the build runs.
                args.addAll(listOf("-o", "text"))
            }
            PostHogCli.POSTHOG_CLI -> getArguments(args)
        }
        return args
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
internal const val HOG_EXIT_NEEDS_PERSON: Int = 3

internal const val HOG_LOGIN_HINT =
    "To log in, run `hog auth migrate` when posthog-cli is logged in on this machine, or `hog auth login`."

internal fun postHogCliCommandLine(
    executable: String,
    args: List<String>,
    isWindows: Boolean = Os.isFamily(Os.FAMILY_WINDOWS),
    systemRoot: String? = System.getenv("SystemRoot"),
): List<String> {
    // On Windows a bare name may be an npm .cmd shim, which only cmd can find and run.
    // An .exe runs directly, which also keeps cmd from mangling a quoted path with spaces.
    if (runsThroughCmd(executable, isWindows)) {
        cmdProblem(executable, args, isWindows)?.let { throw GradleException("[PostHog] $it $CMD_UNSAFE_HINT") }
        // Windows looks for a bare cmd in the working directory of the build before System32, so
        // a cmd.exe in the checkout would run instead.
        val cmd = "${(systemRoot ?: "C:\\Windows").trimEnd('\\')}\\System32\\cmd.exe"
        // /d skips the AutoRun commands in the registry. /v:off keeps !NAME! in the values as it
        // is, also where the registry turns delayed expansion on.
        return listOf(cmd, "/d", "/v:off", "/c", executable) + args
    }
    return listOf(executable) + args
}

/**
 * The variables that [executable] gets when it runs through cmd. cmd looks for a bare name in its
 * working directory before PATH, and the tasks start the CLI in the project. An npm shim starts a
 * bare node when no node.exe is next to it, and posthog-cli runs by its bare name, so a node.exe or
 * a posthog-cli.cmd in the checkout would run with the upload credentials. With
 * NoDefaultCurrentDirectoryInExePath set, cmd looks for a bare name on PATH only.
 */
internal fun cmdEnvironment(
    executable: String,
    isWindows: Boolean = Os.isFamily(Os.FAMILY_WINDOWS),
): Map<String, String> = if (runsThroughCmd(executable, isWindows)) mapOf("NoDefaultCurrentDirectoryInExePath" to "1") else emptyMap()

internal const val CMD_UNSAFE_HINT: String =
    "Install hog with irm https://releases.posthog.com/hog/install.ps1 | iex, so that hog.exe runs " +
        "directly, or set the CLI path to hog.exe."
