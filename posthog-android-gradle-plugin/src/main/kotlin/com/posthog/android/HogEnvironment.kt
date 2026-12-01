package com.posthog.android

import java.io.File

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

/**
 * hog reads only HOG_ variables. Each posthog-cli variable in [environment], or in the dotenv file
 * hog reads, becomes its HOG_ variable when neither place sets that name, with a warning to rename
 * it. [environment] already carries the task's settings as HOG_ variables, so they always win.
 */
internal fun mapLegacyHogVariables(
    environment: Map<String, String>,
    workingDirectory: File,
): LegacyHogVariables {
    val variables = linkedMapOf<String, String>()
    val warnings = mutableListOf<String>()

    fun map(
        values: Map<String, String>,
        renames: List<Pair<String, String>>,
        isSet: (String) -> Boolean,
    ) {
        for ((legacy, current) in renames) {
            val value = values[legacy]
            if (value.isNullOrBlank() || isSet(current) || current in variables) {
                continue
            }
            variables[current] = value
            warnings.add(legacyHogVariableWarning(legacy, current))
        }
    }

    map(environment, HOG_VARIABLE_RENAMES) { !environment[it].isNullOrBlank() }

    // A mapped POSTHOG_CLI_DOTENV_FILE picks the file. posthog-cli never followed a dotenv file to
    // another one, so the file's own POSTHOG_CLI_DOTENV_FILE stays unmapped.
    val dotenv = readHogDotenvFile(environment + variables, workingDirectory)
    val dotenvRenames = HOG_VARIABLE_RENAMES.filter { (_, current) -> current != PostHogCli.HOG.dotenvFileVariable }
    map(dotenv, dotenvRenames) { !environment[it].isNullOrBlank() || !dotenv[it].isNullOrBlank() }

    return LegacyHogVariables(variables, warnings)
}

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

    val apiKeyVariable = PostHogCli.HOG.apiKeyVariable
    val hasApiKey =
        !environment[apiKeyVariable].isNullOrBlank() ||
            !readHogDotenvFile(environment, workingDirectory)[apiKeyVariable].isNullOrBlank()
    if (!hasApiKey) {
        return null
    }

    return "[PostHog] This build runs in ${provider.displayName}, which can upload with the job's OIDC token " +
        "instead of a personal API key. Run `hog ci setup --scope error_tracking:write` once in the " +
        "repository, then remove the key. Migration guide: $HOG_MIGRATION_GUIDE"
}

private val DOTENV_ENTRY = Regex("""^\s*(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=(.*)$""")

private val DOTENV_QUOTES = setOf('"', '\'')

/** The entries of the dotenv file HOG_DOTENV_FILE names, unquoted as hog reads them. */
private fun readHogDotenvFile(
    environment: Map<String, String>,
    workingDirectory: File,
): Map<String, String> {
    val path = environment[PostHogCli.HOG.dotenvFileVariable]?.takeIf { it.isNotBlank() } ?: return emptyMap()
    val file = workingDirectory.resolve(path)
    if (!file.isFile) {
        return emptyMap()
    }

    return file.readLines()
        .mapNotNull { DOTENV_ENTRY.find(it) }
        .associate { match -> match.groupValues[1] to unquote(match.groupValues[2].trim()) }
}

private fun unquote(value: String): String {
    val quote = value.firstOrNull()
    return if (value.length >= 2 && quote in DOTENV_QUOTES && value.last() == quote) {
        value.substring(1, value.length - 1)
    } else {
        value
    }
}
