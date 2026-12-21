// Portions of this file are derived from getsentry/sentry-android-gradle-plugin
// Copyright (c) 2020 Sentry
// Licensed under the MIT License: https://github.com/getsentry/sentry-android-gradle-plugin/blob/main/LICENSE

package com.posthog.android

import com.posthog.android.PostHogGenerateMapIdTask.Companion.POSTHOG_PROGUARD_MAPPING_MAP_ID_PROPERTY
import org.apache.tools.ant.taskdefs.condition.Os
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.logging.Logger
import org.gradle.api.tasks.TaskProvider
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.Properties

internal fun ByteArray.toHex(): String {
    val result = CharArray(size * 2) { ' ' }
    var i = 0
    forEach {
        val n = it.toInt()
        result[i++] = Character.forDigit(n shr 4 and 0xF, 16)
        result[i++] = Character.forDigit(n and 0xF, 16)
    }
    return String(result)
}

/**
 * Returns the MD5 of the whole file. R8's `pg_map_hash` header can't stand in for it: AGP appends
 * the desugared library's mapping without updating that header.
 */
internal fun File.contentHash(): String {
    val md = MessageDigest.getInstance("MD5")
    forEachBlock { buffer, bytesRead -> md.update(buffer, 0, bytesRead) }
    return md.digest().toHex()
}

internal fun String.capitalizeUS() =
    if (isEmpty()) {
        ""
    } else {
        substring(0, 1).uppercase(Locale.US) + substring(1)
    }

internal fun loadProperties(file: File): Properties {
    check(file.exists()) { "${file.name} properties file is missing" }

    return Properties().also { properties -> file.inputStream().use { properties.load(it) } }
}

internal fun loadPropertiesMaybe(file: File): Properties? {
    if (!file.exists()) {
        return null
    }

    return loadProperties(file)
}

internal fun readMapIdFromFile(file: File): String {
    val props = loadProperties(file)
    val uuid = props.getProperty(POSTHOG_PROGUARD_MAPPING_MAP_ID_PROPERTY)
    check(uuid != null) { "$POSTHOG_PROGUARD_MAPPING_MAP_ID_PROPERTY property is missing" }
    return uuid
}

internal fun withLogging(
    logger: Logger,
    varName: String,
    initializer: () -> TaskProvider<Task>?,
) = initializer().also { logger.info("$varName is ${it?.name}") }

internal fun DirectoryProperty.getAndDelete(): File {
    val file = get().asFile
    if (file.isDirectory) {
        file.deleteRecursively()
    } else {
        file.delete()
    }
    return file
}

internal const val POSTHOG_RELEASE_MODE_PROPERTY = "posthog.releaseMode"

/**
 * The property no longer does anything: the mapping always binds to the release the build creates.
 * The POSTHOG_RELEASE_MODE environment variable stays silent here on purpose, because it still
 * steers the sourcemap and hermes uploads of other PostHog tools, so a warning about it would not
 * be actionable.
 */
internal fun warnIfDeprecatedReleaseModeSet(project: Project) {
    val value = project.findProperty(POSTHOG_RELEASE_MODE_PROPERTY)?.toString()?.trim()
    if (value.isNullOrEmpty()) {
        return
    }
    project.logger.warn(
        "[PostHog] $POSTHOG_RELEASE_MODE_PROPERTY is deprecated and ignored. The proguard " +
            "mapping uploads bound to the release this build creates. Remove the property.",
    )
}

internal const val POSTHOG_DOTENV_FILE_PROPERTY = "posthog.dotenvFile"

/**
 * Value of the posthog.dotenvFile gradle property as an absolute path, or null
 * when unset/blank. Relative values resolve against the root project so a
 * single gradle.properties entry works from any module. The path reaches hog
 * as HOG_DOTENV_FILE, or posthog-cli (>= 0.8.4) as POSTHOG_CLI_DOTENV_FILE.
 * Process env still wins inside either CLI, and a missing file is a warning
 * there, not a failure.
 */
internal fun resolvePostHogDotenvFile(project: Project): String? {
    val value = project.findProperty(POSTHOG_DOTENV_FILE_PROPERTY)?.toString()?.trim()
    if (value.isNullOrEmpty()) {
        return null
    }
    val file = File(value)
    return if (file.isAbsolute) file.path else File(project.rootDir, value).path
}

/**
 * The command lines the upload tasks can run, with the environment variables each reads. hog
 * replaces posthog-cli and uploads the same bytes, content hashes and releases.
 */
internal enum class PostHogCli(
    val executableName: String,
    val hostVariable: String,
    val projectIdVariable: String,
    val apiKeyVariable: String,
    val dotenvFileVariable: String,
) {
    HOG(
        executableName = "hog",
        hostVariable = "HOG_HOST",
        projectIdVariable = "HOG_PROJECT_ID",
        apiKeyVariable = "HOG_PERSONAL_API_KEY",
        dotenvFileVariable = "HOG_DOTENV_FILE",
    ),
    POSTHOG_CLI(
        executableName = "posthog-cli",
        hostVariable = "POSTHOG_CLI_HOST",
        projectIdVariable = "POSTHOG_CLI_PROJECT_ID",
        apiKeyVariable = "POSTHOG_CLI_API_KEY",
        dotenvFileVariable = "POSTHOG_CLI_DOTENV_FILE",
    ),
}

internal data class ResolvedPostHogCli(
    val cli: PostHogCli,
    val executable: String,
)

/**
 * Picks the CLI the upload tasks run and locates it for builds whose environment
 * lacks the shell PATH: IDE-launched Gradle daemons don't source shell profiles,
 * so a CLI installed via nvm/npm is invisible to a plain PATH lookup.
 *
 * With nothing configured, hog wins wherever it is installed, and posthog-cli is
 * the fallback so builds that only have posthog-cli keep uploading. A bare `hog`
 * or `posthog-cli` searches for that CLI only. Any other value is used verbatim,
 * and runs with hog's command line only when its file is named hog, because a
 * path configured before hog existed points at posthog-cli.
 *
 * For each CLI, PATH and global installs keep precedence over project-local npm
 * launchers. [workingDirectory] is the Android Gradle root. Its parent is checked
 * as well because React Native projects normally keep node_modules beside android/.
 *
 * When nothing is found, the result names the CLI it looked for, and
 * [isPostHogCliInstalled] tells whether a result can run.
 */
internal fun resolvePostHogCli(
    configured: String?,
    logger: Logger,
    environment: Map<String, String> = System.getenv(),
    home: File = File(System.getProperty("user.home")),
    workingDirectory: File? = null,
    isWindows: Boolean = Os.isFamily(Os.FAMILY_WINDOWS),
    installLocations: Map<PostHogCli, List<File>>? = null,
    nodeInstallLocations: List<File>? = null,
    warnWhenMissing: Boolean = true,
): ResolvedPostHogCli {
    val requested = PostHogCli.entries.firstOrNull { it.executableName == configured }
    if (configured != null && requested == null) {
        return ResolvedPostHogCli(postHogCliForExecutable(configured), configured)
    }

    val searched = requested?.let { listOf(it) } ?: PostHogCli.entries
    for (cli in searched) {
        val found =
            findPostHogCli(
                cli = cli,
                logger = logger,
                environment = environment,
                home = home,
                workingDirectory = workingDirectory,
                isWindows = isWindows,
                installLocations = installLocations?.let { it[cli].orEmpty() },
                nodeInstallLocations = nodeInstallLocations,
            )
        if (found != null) {
            return ResolvedPostHogCli(cli, found)
        }
    }

    val fallback = requested ?: PostHogCli.HOG
    if (warnWhenMissing) {
        logger.warn(
            "[PostHog] ${fallback.executableName} not found in the project, on PATH, or in known install " +
                "locations. Install hog ($HOG_INSTALL_COMMANDS), or set postHogExecutable on the task.",
        )
    }
    return ResolvedPostHogCli(fallback, fallback.executableName)
}

internal const val HOG_INSTALL_COMMANDS: String =
    "npm install --save-dev hog, brew install posthog/tap/hog, or " +
        "curl -fsSL https://releases.posthog.com/hog/install.sh | sh"

/**
 * Whether [executable], as [resolvePostHogCli] returned it, can run. A path must point at a file.
 * A bare name must be on PATH, as cmd finds it on Windows, where the resolver keeps the bare name
 * of posthog-cli's npm `.cmd` launcher.
 */
internal fun isPostHogCliInstalled(
    executable: String,
    environment: Map<String, String>,
    isWindows: Boolean = Os.isFamily(Os.FAMILY_WINDOWS),
): Boolean {
    if (executable.contains('/') || executable.contains('\\')) {
        return File(executable).isRunnableFile(isWindows)
    }
    val hasExtension = WINDOWS_LAUNCHER_EXTENSIONS.any { executable.endsWith(it, ignoreCase = true) }
    if (isWindows && !hasExtension) {
        return findOnWindowsPath(executable, environment) != null
    }
    return pathValue(environment)
        ?.split(File.pathSeparator)
        ?.any { it.isNotEmpty() && File(it, executable).isRunnableFile(isWindows) }
        ?: false
}

private val WINDOWS_LAUNCHER_EXTENSIONS = listOf(".exe", ".cmd", ".bat")

internal fun postHogCliForExecutable(executable: String): PostHogCli {
    val fileName = executable.substringAfterLast('/').substringAfterLast('\\').lowercase(Locale.ROOT)
    val stem = WINDOWS_LAUNCHER_EXTENSIONS.firstOrNull { fileName.endsWith(it) }?.let { fileName.removeSuffix(it) } ?: fileName
    return if (stem == PostHogCli.HOG.executableName) PostHogCli.HOG else PostHogCli.POSTHOG_CLI
}

private fun findPostHogCli(
    cli: PostHogCli,
    logger: Logger,
    environment: Map<String, String>,
    home: File,
    workingDirectory: File?,
    isWindows: Boolean,
    installLocations: List<File>?,
    nodeInstallLocations: List<File>?,
): String? {
    val launcherName = cli.executableName
    if (isWindows) {
        return findOnWindowsPath(launcherName, environment)?.let { windowsLauncher(cli, it) }
            ?: (installLocations ?: windowsInstallLocations(cli, home))
                .firstOrNull { it.isRunnableFile(isWindows = true) }
                ?.absolutePath
    }

    // Resolve a PATH hit to an absolute path instead of keeping the bare name:
    // a bare name is resolved against the daemon process's own environment,
    // which can differ from the build environment (IDE-launched daemons).
    val onPathDir =
        environment["PATH"]
            ?.split(File.pathSeparator)
            ?.firstOrNull { File(it, launcherName).isRunnableFile(isWindows = false) }
    if (onPathDir != null) {
        return File(onPathDir, launcherName).absolutePath
    }

    val installed =
        (installLocations ?: unixInstallLocations(cli, home))
            .firstOrNull { it.isRunnableFile(isWindows = false) }
    if (installed != null) {
        logger.info("$launcherName not on PATH, using ${installed.absolutePath}")
        return installed.absolutePath
    }

    val localLauncher =
        listOfNotNull(workingDirectory, workingDirectory?.parentFile)
            .distinct()
            .map { File(it, "node_modules/.bin/$launcherName") }
            .firstOrNull { it.isRunnableFile(isWindows = false) }
    val nodeExecutable = resolveNodeExecutable(environment, home, isWindows = false, nodeInstallLocations)
    if (localLauncher != null && nodeExecutable != null) {
        logger.info("using project-local $launcherName at ${localLauncher.absolutePath}")
        return localLauncher.absolutePath
    }
    return null
}

private const val WINDOWS_DEFAULT_PATHEXT = ".COM;.EXE;.BAT;.CMD"

/** Finds [launcherName] the way cmd does, trying each PATHEXT extension in each PATH folder. */
private fun findOnWindowsPath(
    launcherName: String,
    environment: Map<String, String>,
): File? {
    val extensions =
        (variableValue(environment, "PATHEXT") ?: WINDOWS_DEFAULT_PATHEXT)
            .split(";")
            .filter { it.isNotBlank() }
            .map { it.lowercase(Locale.ROOT) }
    for (directory in pathValue(environment)?.split(File.pathSeparator).orEmpty()) {
        for (extension in extensions) {
            val launcher = File(directory, launcherName + extension)
            if (launcher.isRunnableFile(isWindows = true)) {
                return launcher
            }
        }
    }
    return null
}

/**
 * What runs the [launcher] that [findOnWindowsPath] found. A native .exe runs directly, so its
 * arguments never pass through cmd. hog's npm shim gives way to the hog.exe of the npm platform
 * package that it starts, or else runs by its full path: cmd looks for a bare name in the working
 * directory before PATH, so a hog.cmd in the checkout would run instead. posthog-cli's shim keeps
 * its bare name.
 */
private fun windowsLauncher(
    cli: PostHogCli,
    launcher: File,
): String =
    when {
        launcher.name.endsWith(".exe", ignoreCase = true) -> launcher.absolutePath
        cli == PostHogCli.HOG -> (npmInstalledHogExe(launcher) ?: launcher).absolutePath
        else -> cli.executableName
    }

private val NPM_HOG_PLATFORM_PACKAGES = listOf("@posthog/hog-windows-x64", "@posthog/hog-windows-arm64")

/**
 * The hog.exe of the npm platform package that the hog.cmd [shim] starts, which has
 * hog-worker.exe next to it. A global install puts the shim in the npm prefix, next to
 * node_modules. A project install puts it in node_modules/.bin. The platform package sits next to
 * the hog package, or inside it.
 *
 * Only those two layouts are searched, so the binary always belongs to the installation of the
 * shim. For a shim in another folder, such as C:\tools\bin, the parent folder C:\tools is not part
 * of an npm installation, and a hog.exe there is not the one the shim starts.
 */
internal fun npmInstalledHogExe(shim: File): File? {
    val shimDirectory = shim.absoluteFile.parentFile
    val projectNodeModules =
        shimDirectory.parentFile?.takeIf {
            shimDirectory.name.equals(".bin", ignoreCase = true) && it.name.equals("node_modules", ignoreCase = true)
        }
    val nodeModules = listOfNotNull(File(shimDirectory, "node_modules"), projectNodeModules)
    return nodeModules
        .flatMap { modules ->
            NPM_HOG_PLATFORM_PACKAGES.flatMap { platformPackage ->
                val binary = "$platformPackage/bin/hog.exe"
                listOf(File(modules, binary), File(modules, "hog/node_modules/$binary"))
            }
        }.firstOrNull { it.isFile }
}

private fun windowsInstallLocations(
    cli: PostHogCli,
    home: File,
): List<File> =
    when (cli) {
        // install.ps1 puts hog.exe here and adds the folder to the user PATH, which a daemon
        // started before the install doesn't see.
        PostHogCli.HOG -> listOf(File(home, ".local/bin/hog.exe"))
        PostHogCli.POSTHOG_CLI -> emptyList()
    }

private fun unixInstallLocations(
    cli: PostHogCli,
    home: File,
): List<File> {
    val name = cli.executableName
    return buildList {
        when (cli) {
            PostHogCli.HOG -> add(File(home, ".local/bin/$name"))
            PostHogCli.POSTHOG_CLI -> add(File(home, ".posthog/$name"))
        }
        addAll(nodeVersionExecutables(File(home, ".nvm/versions/node"), name))
        File("/opt/homebrew/Cellar/nvm").listFilesSafe().forEach { cellar ->
            addAll(nodeVersionExecutables(File(cellar, "versions/node"), name))
        }
        add(File("/usr/local/bin/$name"))
        add(File("/opt/homebrew/bin/$name"))
        if (cli == PostHogCli.POSTHOG_CLI) {
            add(File(home, ".cargo/bin/$name"))
            add(File(home, ".local/bin/$name"))
        }
    }
}

/**
 * The variables the upload task sets for [cli] from its properties. hog gets no
 * HOG_PERSONAL_API_KEY without a configured key, because that variable wins over
 * the CI's OIDC login and the saved `hog auth login`.
 */
internal fun postHogCliEnvironment(
    cli: PostHogCli,
    host: String?,
    projectId: String?,
    apiKey: String?,
    dotenvFile: String?,
): Map<String, String> {
    fun configured(value: String?): String? = if (cli == PostHogCli.HOG) value?.takeIf { it.isNotBlank() } else value
    return buildMap {
        configured(host)?.let { put(cli.hostVariable, it) }
        configured(projectId)?.let { put(cli.projectIdVariable, it) }
        configured(apiKey)?.let { put(cli.apiKeyVariable, it) }
        configured(dotenvFile)?.let { put(cli.dotenvFileVariable, it) }
    }
}

internal fun runsThroughCmd(
    executable: String,
    isWindows: Boolean = Os.isFamily(Os.FAMILY_WINDOWS),
): Boolean = isWindows && !executable.endsWith(".exe", ignoreCase = true)

// ProcessBuilder quotes a value that is empty or holds a space or a tab, and cmd reads these
// operators literally inside quotes. Outside quotes it runs them.
private const val CMD_OPERATORS = "&|<>^"

// cmd expands %NAME% inside quotes too. It leaves !NAME! alone, because postHogCliCommandLine
// starts cmd with /v:off, which keeps delayed expansion off also where the registry turns it on.
private val CMD_VARIABLE = Regex("%[^%]+%")

// When ProcessBuilder quotes the path, `cmd /c` keeps those quotes only when no other value is
// quoted and the path holds none of these characters.
private const val CMD_UNQUOTES_PATH_WITH = "&<>()@^|"

/**
 * Whether every JDK quotes [value]. Only such a value keeps an operator literal, so this is the
 * narrow rule.
 */
private fun isQuotedForCmd(value: String): Boolean = value.isEmpty() || value.any { it == ' ' || it == '\t' }

/**
 * Whether a JDK can quote [value]. Current JDKs also quote a value with any other space or
 * whitespace character, such as a no-break space, and older JDK 8 builds don't. A path that cmd
 * could cut short counts as quoted when any JDK quotes it, so this is the broad rule.
 */
private fun mayBeQuotedForCmd(value: String): Boolean =
    value.isEmpty() || value.any { Character.isSpaceChar(it) || Character.isWhitespace(it) }

/**
 * Whether cmd would change [value]. A quote in the value ends the quoting, and a line break ends
 * the command.
 */
private fun isUnsafeForCmd(value: String): Boolean =
    value.any { it == '"' || it == '\r' || it == '\n' } ||
        (!isQuotedForCmd(value) && value.any { it in CMD_OPERATORS }) ||
        CMD_VARIABLE.containsMatchIn(value)

/**
 * Why cmd would not run [executable] with [args] as given, or null when it would or when they do
 * not run through cmd.
 */
internal fun cmdProblem(
    executable: String,
    args: List<String>,
    isWindows: Boolean = Os.isFamily(Os.FAMILY_WINDOWS),
): String? {
    if (!runsThroughCmd(executable, isWindows)) {
        return null
    }
    (listOf(executable) + args).firstOrNull(::isUnsafeForCmd)?.let {
        return "$executable runs through cmd here, and cmd would not pass on \"$it\" unchanged."
    }
    if (mayBeQuotedForCmd(executable) && args.any(::mayBeQuotedForCmd)) {
        return "$executable runs through cmd here, and cmd cannot start it from a path with a space " +
            "with an argument that has a space."
    }
    if (mayBeQuotedForCmd(executable) && executable.any { it in CMD_UNQUOTES_PATH_WITH }) {
        return "$executable runs through cmd here, and cmd removes the quotes from a path with a " +
            "space and one of $CMD_UNQUOTES_PATH_WITH."
    }
    return null
}

internal fun resolveNodeExecutable(
    environment: Map<String, String> = System.getenv(),
    home: File = File(System.getProperty("user.home")),
    isWindows: Boolean = Os.isFamily(Os.FAMILY_WINDOWS),
    knownInstallLocations: List<File>? = null,
): String? {
    val executableName = if (isWindows) "node.exe" else "node"
    val onPath =
        pathValue(environment)
            ?.split(File.pathSeparator)
            ?.map { File(it, executableName) }
            ?.firstOrNull { it.isRunnableFile(isWindows) }
    if (onPath != null) {
        return onPath.absolutePath
    }
    if (isWindows) {
        return null
    }

    val candidates =
        knownInstallLocations ?: buildList {
            addAll(nodeVersionExecutables(File(home, ".nvm/versions/node"), executableName))
            File("/opt/homebrew/Cellar/nvm").listFilesSafe().forEach { cellar ->
                addAll(nodeVersionExecutables(File(cellar, "versions/node"), executableName))
            }
            add(File("/usr/local/bin/node"))
            add(File("/opt/homebrew/bin/node"))
            add(File(home, ".local/bin/node"))
        }
    return candidates.firstOrNull { it.isRunnableFile(isWindows = false) }?.absolutePath
}

internal fun prependExecutableDirectoriesToPath(
    executables: List<String>,
    environment: Map<String, String>,
): Pair<String, String> {
    val pathKey = environment.keys.firstOrNull { it.equals("PATH", ignoreCase = true) } ?: "PATH"
    val path = environment[pathKey].orEmpty()
    val binDirectories = executables.mapNotNull { File(it).parent }.distinct()
    val entries = if (path.isEmpty()) binDirectories else binDirectories + path
    return pathKey to entries.joinToString(File.pathSeparator)
}

private fun pathValue(environment: Map<String, String>): String? = variableValue(environment, "PATH")

// Windows variable names are case-insensitive, and Java keeps whichever case the system used.
private fun variableValue(
    environment: Map<String, String>,
    name: String,
): String? = environment.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

private fun File.isRunnableFile(isWindows: Boolean): Boolean = isFile && (isWindows || canExecute())

private fun File.listFilesSafe(): List<File> = listFiles()?.toList() ?: emptyList()

/** `<root>/vX.Y.Z/bin/<executableName>` candidates, newest node version first. */
private fun nodeVersionExecutables(
    root: File,
    executableName: String,
): List<File> =
    root.listFilesSafe()
        .sortedWith(NODE_VERSION_DIR_ORDER.reversed())
        .map { File(it, "bin/$executableName") }

private val NODE_VERSION_DIR_ORDER =
    Comparator<File> { a, b ->
        val x = versionKey(a.name)
        val y = versionKey(b.name)
        for (i in 0 until maxOf(x.size, y.size)) {
            val cmp = x.getOrElse(i) { 0L }.compareTo(y.getOrElse(i) { 0L })
            if (cmp != 0) return@Comparator cmp
        }
        0
    }

private fun versionKey(name: String): List<Long> = Regex("\\d+").findAll(name).mapNotNull { it.value.toLongOrNull() }.toList()
