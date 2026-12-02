package com.posthog.android

import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException

internal const val HOG_MIGRATION_GUIDE = "https://posthog.com/docs/cli/migrating"

internal const val POSTHOG_CLI_DEPRECATION =
    "[PostHog] posthog-cli is deprecated and replaced by hog, PostHog's new CLI. Install hog to keep " +
        "uploading: $HOG_MIGRATION_GUIDE"

internal const val SETUP_HOG_HINT =
    "In GitHub Actions, install hog with the PostHog/setup-hog action, and the job can upload with its " +
        "OIDC token instead of a personal API key."

/** The CIs whose jobs hog can log in from with an OIDC token instead of a personal API key. */
internal enum class OidcCiProvider(val displayName: String) {
    DEPOT_CI("Depot CI"),
    GITHUB_ACTIONS("GitHub Actions"),
    GITLAB("GitLab.com"),
}

/**
 * Detects the CI the way hog does, so the plugin suggests OIDC only where hog can use it. Depot CI
 * jobs also set GITHUB_ACTIONS, so Depot CI is checked first. Self-managed GitLab has no OIDC login.
 */
internal fun oidcCiProvider(environment: Map<String, String>): OidcCiProvider? =
    when {
        !environment["DEPOT_JOB_URL"].isNullOrEmpty() -> OidcCiProvider.DEPOT_CI
        environment["GITHUB_ACTIONS"] == "true" -> OidcCiProvider.GITHUB_ACTIONS
        environment["GITLAB_CI"] == "true" && environment["CI_SERVER_URL"] == "https://gitlab.com" -> OidcCiProvider.GITLAB
        else -> null
    }

/** The warning for an upload that runs posthog-cli, which in GitHub Actions also points at setup-hog. */
internal fun postHogCliDeprecationWarning(environment: Map<String, String>): String =
    if (oidcCiProvider(environment) == OidcCiProvider.GITHUB_ACTIONS) {
        "$POSTHOG_CLI_DEPRECATION $SETUP_HOG_HINT"
    } else {
        POSTHOG_CLI_DEPRECATION
    }

/** posthog-cli variables and the hog variables that replace them. The first one set wins a shared name. */
private val HOG_VARIABLE_RENAMES =
    listOf(
        "POSTHOG_CLI_API_KEY" to "HOG_PERSONAL_API_KEY",
        "POSTHOG_CLI_TOKEN" to "HOG_PERSONAL_API_KEY",
        "POSTHOG_CLI_PROJECT_ID" to "HOG_PROJECT_ID",
        "POSTHOG_CLI_ENV_ID" to "HOG_PROJECT_ID",
        "POSTHOG_CLI_HOST" to "HOG_HOST",
        "POSTHOG_CLI_DOTENV_FILE" to "HOG_DOTENV_FILE",
        "POSTHOG_CLI_DRY_RUN" to "HOG_DRY_RUN",
        "POSTHOG_CLIENT_RATE_LIMIT" to "HOG_RATE_LIMIT",
        "POSTHOG_HOME" to "HOG_HOME",
    )

internal data class LegacyHogVariables(
    val variables: Map<String, String>,
    val warnings: List<String>,
)

private val HOG_CREDENTIAL_VARIABLES =
    listOf(PostHogCli.HOG.apiKeyVariable, PostHogCli.HOG.projectIdVariable, PostHogCli.HOG.hostVariable)

/**
 * hog reads only HOG_ variables, so each posthog-cli variable becomes its HOG_ variable when that
 * name is unset, with a warning to rename it. [environment] is the task's inherited environment and
 * [settings] are the task's settings as HOG_ variables, which always win.
 *
 * Both CLIs take the key, project ID and host from one source: the environment when it has a key
 * and a project ID, otherwise the dotenv file. So credentials move as a set from the source the CLI
 * would pick. When that is the file, its key, project ID and host replace inherited ones.
 */
internal fun mapLegacyHogVariables(
    environment: Map<String, String>,
    workingDirectory: File,
    settings: Map<String, String> = emptyMap(),
): LegacyHogVariables {
    val configured = environment + settings
    val variables = linkedMapOf<String, String>()
    val warnings = mutableListOf<String>()

    fun put(
        current: String,
        value: SourcedValue,
    ) {
        variables[current] = value.value
        value.legacyName?.let { warnings.add(legacyHogVariableWarning(it, current)) }
    }

    // The settings go first, because a mapped POSTHOG_CLI_DOTENV_FILE picks the file.
    for ((_, current) in HOG_VARIABLE_RENAMES.filter { (_, current) -> current !in HOG_CREDENTIAL_VARIABLES }) {
        if (configured[current].isNullOrBlank() && current !in variables) {
            legacyValue(configured, current)?.let { put(current, it) }
        }
    }

    val dotenv = readHogDotenvFile(configured + variables, workingDirectory)
    val fromEnvironment = credentialValues(configured)
    val fromFile = credentialValues(dotenv)
    val apiKey = PostHogCli.HOG.apiKeyVariable
    val projectId = PostHogCli.HOG.projectIdVariable

    val environmentIsComplete = fromEnvironment[apiKey] != null && fromEnvironment[projectId] != null
    // hog pairs a key without a project ID with the project in posthog.json, so a file key alone
    // still counts when the environment has no key.
    val usesFile =
        !environmentIsComplete && fromFile[apiKey] != null &&
            (fromFile[projectId] != null || fromEnvironment[apiKey] == null)

    if (!usesFile) {
        for ((current, value) in fromEnvironment) {
            if (value?.legacyName != null) {
                put(current, value)
            }
        }
    } else if (fromFile.values.any { it?.legacyName != null }) {
        // Without a posthog-cli name in it, hog reads the file as it is.
        for ((current, value) in fromFile) {
            val keptHost = current == PostHogCli.HOG.hostVariable && !environment[current].isNullOrBlank()
            if (value != null && settings[current].isNullOrBlank() && !keptHost) {
                put(current, value)
            }
        }
    }

    return LegacyHogVariables(variables, warnings)
}

/** The key, project ID and host in [values], each from its HOG_ name or else the first posthog-cli name. */
private fun credentialValues(values: Map<String, String>): Map<String, SourcedValue?> =
    HOG_CREDENTIAL_VARIABLES.associateWith { current ->
        values[current]?.takeIf { it.isNotBlank() }?.let { SourcedValue(it, legacyName = null) }
            ?: legacyValue(values, current)
    }

/** A credential value, with the posthog-cli name it came from, or null when it came from its HOG_ name. */
private data class SourcedValue(
    val value: String,
    val legacyName: String?,
)

/** The first posthog-cli variable in [values] that maps to [current], as posthog-cli picked it. */
private fun legacyValue(
    values: Map<String, String>,
    current: String,
): SourcedValue? =
    HOG_VARIABLE_RENAMES
        .filter { (_, name) -> name == current }
        .firstNotNullOfOrNull { (legacy, _) -> values[legacy]?.takeIf { it.isNotBlank() }?.let { SourcedValue(it, legacy) } }

private fun legacyHogVariableWarning(
    legacy: String,
    current: String,
): String =
    "[PostHog] $legacy is a posthog-cli variable. hog reads it as $current for you, but a future major " +
        "release will stop reading it. Rename it to $current. Migration guide: $HOG_MIGRATION_GUIDE"

/**
 * The hint to log when hog gets a personal API key in a CI it can log in from with OIDC, or null.
 * [environment] is the one hog runs with: the task's environment, its settings and the mapped
 * posthog-cli variables.
 */
internal fun hogOidcHint(
    environment: Map<String, String>,
    workingDirectory: File,
): String? {
    val provider = oidcCiProvider(environment) ?: return null
    if (!hogHasPersonalApiKey(environment, workingDirectory)) {
        return null
    }

    return "[PostHog] This build runs in ${provider.displayName}, which can upload with the job's OIDC token " +
        "instead of a personal API key. Run `hog ci setup --scope error_tracking:write` once in the " +
        "repository, then remove the key. Migration guide: $HOG_MIGRATION_GUIDE"
}

private fun hogHasPersonalApiKey(
    environment: Map<String, String>,
    workingDirectory: File,
): Boolean {
    val apiKey = PostHogCli.HOG.apiKeyVariable
    return !environment[apiKey].isNullOrBlank() || !readHogDotenvFile(environment, workingDirectory)[apiKey].isNullOrBlank()
}

private val CLOUD_APP_HOSTS =
    mapOf(
        "us.i.posthog.com" to "https://us.posthog.com",
        "eu.i.posthog.com" to "https://eu.posthog.com",
    )

/**
 * The HOG_HOST for a [host] the task configured. A keyless run logs in with OIDC or a saved
 * `hog auth login`, which both live on the app host, so a Cloud ingestion host becomes its app host.
 * With a key the host stays as configured, so an egress allowlist built for it still holds.
 */
internal fun hogHost(
    host: String,
    environment: Map<String, String>,
    workingDirectory: File,
): String {
    if (hogHasPersonalApiKey(environment, workingDirectory)) {
        return host
    }

    val authority =
        try {
            URI(host).authority
        } catch (e: URISyntaxException) {
            null
        }
    return CLOUD_APP_HOSTS[authority] ?: host
}

private val DOTENV_QUOTES = setOf('"', '\'')

/** The entries of the dotenv file HOG_DOTENV_FILE names, parsed as hog parses them. */
private fun readHogDotenvFile(
    environment: Map<String, String>,
    workingDirectory: File,
): Map<String, String> {
    val path = environment[PostHogCli.HOG.dotenvFileVariable]?.takeIf { it.isNotBlank() } ?: return emptyMap()
    val file = workingDirectory.resolve(path)
    if (!file.isFile) {
        return emptyMap()
    }

    // hog reads the file only when the environment lacks a key or project ID, and reports a read error itself.
    val lines =
        try {
            file.readLines()
        } catch (e: IOException) {
            return emptyMap()
        }

    val values = mutableMapOf<String, String>()
    for (raw in lines) {
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) {
            continue
        }

        val separator = line.indexOf('=')
        val key = if (separator == -1) "" else line.substring(0, separator).trim()
        if (key.isEmpty()) {
            // hog stops on this line, so its credentials are hog's to report.
            return emptyMap()
        }
        values[key] = unquote(line.substring(separator + 1).trim())
    }
    return values
}

private fun unquote(value: String): String {
    val quote = value.firstOrNull()
    return if (value.length >= 2 && quote in DOTENV_QUOTES && value.last() == quote) {
        value.substring(1, value.length - 1)
    } else {
        value
    }
}
