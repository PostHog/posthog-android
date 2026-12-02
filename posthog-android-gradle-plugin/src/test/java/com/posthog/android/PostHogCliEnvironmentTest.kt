package com.posthog.android

import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class PostHogCliEnvironmentTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val host = "https://eu.posthog.com"
    private val projectId = "12345"
    private val apiKey = "phx_test_key"
    private val dotenvFile = "/project/.env"

    @Test
    fun `hog gets HOG_ variables`() {
        val environment = postHogCliEnvironment(PostHogCli.HOG, host, projectId, apiKey, dotenvFile)

        assertEquals(
            mapOf(
                "HOG_HOST" to host,
                "HOG_PROJECT_ID" to projectId,
                "HOG_PERSONAL_API_KEY" to apiKey,
                "HOG_DOTENV_FILE" to dotenvFile,
            ),
            environment,
        )
    }

    @Test
    fun `hog gets no API key variable without a configured key`() {
        val unset = postHogCliEnvironment(PostHogCli.HOG, host, projectId, apiKey = null, dotenvFile = null)
        val blank = postHogCliEnvironment(PostHogCli.HOG, host, projectId, apiKey = " ", dotenvFile = null)

        val expected = mapOf("HOG_HOST" to host, "HOG_PROJECT_ID" to projectId)
        assertEquals(expected, unset)
        assertEquals(expected, blank)
    }

    @Test
    fun `posthog-cli keeps its variables`() {
        val environment = postHogCliEnvironment(PostHogCli.POSTHOG_CLI, host, projectId, apiKey, dotenvFile)

        assertEquals(
            mapOf(
                "POSTHOG_CLI_HOST" to host,
                "POSTHOG_CLI_PROJECT_ID" to projectId,
                "POSTHOG_CLI_API_KEY" to apiKey,
                "POSTHOG_CLI_DOTENV_FILE" to dotenvFile,
            ),
            environment,
        )
    }

    @Test
    fun `maps a posthog-cli variable to its hog name with a warning`() {
        val environment = mapOf("POSTHOG_CLI_HOST" to host, "POSTHOG_CLI_API_KEY" to apiKey)

        val legacy = mapLegacyHogVariables(environment, temporaryFolder.root)

        assertEquals(mapOf("HOG_PERSONAL_API_KEY" to apiKey, "HOG_HOST" to host), legacy.variables)
        assertEquals(
            listOf(
                "[PostHog] POSTHOG_CLI_API_KEY is a posthog-cli variable. hog reads it as HOG_PERSONAL_API_KEY for you, " +
                    "but a future major release will stop reading it. Rename it to HOG_PERSONAL_API_KEY. " +
                    "Migration guide: https://posthog.com/docs/cli/migrating",
                "[PostHog] POSTHOG_CLI_HOST is a posthog-cli variable. hog reads it as HOG_HOST for you, " +
                    "but a future major release will stop reading it. Rename it to HOG_HOST. " +
                    "Migration guide: https://posthog.com/docs/cli/migrating",
            ),
            legacy.warnings,
        )
    }

    @Test
    fun `does not map a posthog-cli variable whose hog name is set`() {
        val file = temporaryFolder.newFile(".env")
        file.writeText("POSTHOG_CLI_PROJECT_ID=999\nHOG_PROJECT_ID=$projectId\n")
        val explicitSettings = postHogCliEnvironment(PostHogCli.HOG, host, projectId = null, apiKey, file.path)
        val environment =
            mapOf(
                "POSTHOG_CLI_HOST" to "https://us.posthog.com",
                "POSTHOG_CLI_API_KEY" to "phx_stale_key",
                "POSTHOG_CLI_DRY_RUN" to "true",
                "HOG_DRY_RUN" to "false",
            ) + explicitSettings

        val legacy = mapLegacyHogVariables(environment, temporaryFolder.root)

        assertEquals(LegacyHogVariables(emptyMap(), emptyList()), legacy)
    }

    @Test
    fun `moves the dotenv file's credentials to hog as one set`() {
        val euHost = "https://eu.posthog.com"
        val file = temporaryFolder.newFile(".env")
        file.writeText("POSTHOG_CLI_API_KEY=\"$apiKey\"\nPOSTHOG_CLI_PROJECT_ID=$projectId\nHOG_HOST=$euHost\n")

        val legacy = mapLegacyHogVariables(mapOf("POSTHOG_CLI_DOTENV_FILE" to file.name), temporaryFolder.root)

        assertEquals(
            mapOf(
                "HOG_DOTENV_FILE" to file.name,
                "HOG_PERSONAL_API_KEY" to apiKey,
                "HOG_PROJECT_ID" to projectId,
                "HOG_HOST" to euHost,
            ),
            legacy.variables,
        )
        assertEquals(
            listOf("POSTHOG_CLI_DOTENV_FILE", "POSTHOG_CLI_API_KEY", "POSTHOG_CLI_PROJECT_ID"),
            legacy.warnings.map { it.removePrefix("[PostHog] ").substringBefore(" ") },
        )
        assertFalse(legacy.warnings.any { it.contains(apiKey) }, "got: ${legacy.warnings}")
    }

    @Test
    fun `a complete posthog-cli set in the environment beats the dotenv file, as in posthog-cli`() {
        val file = temporaryFolder.newFile(".env")
        file.writeText("HOG_PERSONAL_API_KEY=$apiKey\nHOG_PROJECT_ID=$projectId\n")
        val environment =
            mapOf(
                "POSTHOG_CLI_API_KEY" to "phx_env_key",
                "POSTHOG_CLI_PROJECT_ID" to "999",
                "POSTHOG_CLI_HOST" to "https://us.posthog.com",
                "HOG_DOTENV_FILE" to file.path,
            )

        val legacy = mapLegacyHogVariables(environment, temporaryFolder.root)

        assertEquals(
            mapOf(
                "HOG_PERSONAL_API_KEY" to "phx_env_key",
                "HOG_PROJECT_ID" to "999",
                "HOG_HOST" to "https://us.posthog.com",
            ),
            legacy.variables,
        )
    }

    @Test
    fun `an environment key without a project leaves hog the dotenv file's complete set`() {
        val file = temporaryFolder.newFile(".env")
        file.writeText("POSTHOG_CLI_API_KEY=phx_file_key\nPOSTHOG_CLI_PROJECT_ID=$projectId\n")
        val environment = mapOf("POSTHOG_CLI_API_KEY" to "phx_env_key", "HOG_DOTENV_FILE" to file.path)

        val legacy = mapLegacyHogVariables(environment, temporaryFolder.root)

        assertEquals(mapOf("HOG_PERSONAL_API_KEY" to "phx_file_key", "HOG_PROJECT_ID" to projectId), legacy.variables)
    }

    @Test
    fun `an inherited project ID does not pair with the dotenv file's key`() {
        val file = temporaryFolder.newFile(".env")
        file.writeText("POSTHOG_CLI_API_KEY=$apiKey\nPOSTHOG_CLI_PROJECT_ID=$projectId\n")
        val inheritedProjects = listOf("POSTHOG_CLI_PROJECT_ID", "HOG_PROJECT_ID")

        for (name in inheritedProjects) {
            val environment = mapOf(name to "999", "HOG_DOTENV_FILE" to file.path)

            val legacy = mapLegacyHogVariables(environment, temporaryFolder.root)

            assertEquals(apiKey, legacy.variables["HOG_PERSONAL_API_KEY"], "for $name")
            assertEquals(projectId, legacy.variables["HOG_PROJECT_ID"], "for $name")
        }
    }

    @Test
    fun `task settings and an inherited HOG_HOST stay when hog takes the dotenv file's set`() {
        val file = temporaryFolder.newFile(".env")
        file.writeText("POSTHOG_CLI_API_KEY=$apiKey\nPOSTHOG_CLI_PROJECT_ID=$projectId\nPOSTHOG_CLI_HOST=$host\n")
        val settings = postHogCliEnvironment(PostHogCli.HOG, "https://us.posthog.com", "999", apiKey = null, file.path)
        val inheritedHost = mapOf("HOG_HOST" to "https://us.posthog.com", "HOG_DOTENV_FILE" to file.path)

        val withSettings = mapLegacyHogVariables(emptyMap(), temporaryFolder.root, settings)
        val withInheritedHost = mapLegacyHogVariables(inheritedHost, temporaryFolder.root)

        assertEquals(mapOf("HOG_PERSONAL_API_KEY" to apiKey), withSettings.variables)
        assertEquals(mapOf("HOG_PERSONAL_API_KEY" to apiKey, "HOG_PROJECT_ID" to projectId), withInheritedHost.variables)
    }

    @Test
    fun `an exported HOG_ key that hog cannot read does not hide the environment's credentials`() {
        val file = temporaryFolder.newFile(".env")
        file.writeText("export HOG_PERSONAL_API_KEY=phx_file_key\nexport HOG_PROJECT_ID=1\n")
        val environment =
            mapOf("POSTHOG_CLI_API_KEY" to apiKey, "POSTHOG_CLI_PROJECT_ID" to projectId, "HOG_DOTENV_FILE" to file.path)

        val legacy = mapLegacyHogVariables(environment, temporaryFolder.root)

        assertEquals(mapOf("HOG_PERSONAL_API_KEY" to apiKey, "HOG_PROJECT_ID" to projectId), legacy.variables)
    }

    @Test
    fun `exported posthog-cli names in the dotenv file stay unread, as in both CLIs`() {
        val file = temporaryFolder.newFile(".env")
        file.writeText("export POSTHOG_CLI_API_KEY=$apiKey\nexport POSTHOG_CLI_PROJECT_ID=$projectId\n")

        val legacy = mapLegacyHogVariables(mapOf("HOG_DOTENV_FILE" to file.path), temporaryFolder.root)

        assertEquals(LegacyHogVariables(emptyMap(), emptyList()), legacy)
    }

    @Test
    fun `a dotenv file hog cannot parse leaves its credentials to hog`() {
        val file = temporaryFolder.newFile(".env")
        file.writeText("POSTHOG_CLI_API_KEY=$apiKey\nPOSTHOG_CLI_PROJECT_ID=$projectId\nnot a variable\n")

        val legacy = mapLegacyHogVariables(mapOf("HOG_DOTENV_FILE" to file.path), temporaryFolder.root)

        assertEquals(LegacyHogVariables(emptyMap(), emptyList()), legacy)
    }

    @Test
    fun `leaves the dotenv file alone when hog would not take a key from it`() {
        val withoutKey = temporaryFolder.newFile("no-key.env")
        withoutKey.writeText("POSTHOG_CLI_HOST=$host\nPOSTHOG_CLI_PROJECT_ID=$projectId\nPOSTHOG_CLI_DRY_RUN=true\n")
        val withKey = temporaryFolder.newFile("key.env")
        withKey.writeText("POSTHOG_CLI_API_KEY=$apiKey\nPOSTHOG_CLI_PROJECT_ID=999\nPOSTHOG_CLI_HOST=$host\n")
        val environments =
            listOf(
                mapOf("HOG_DOTENV_FILE" to withoutKey.path),
                mapOf("HOG_DOTENV_FILE" to withKey.path, "HOG_PERSONAL_API_KEY" to apiKey, "HOG_PROJECT_ID" to projectId),
            )

        for (environment in environments) {
            val legacy = mapLegacyHogVariables(environment, temporaryFolder.root)

            assertEquals(LegacyHogVariables(emptyMap(), emptyList()), legacy, "for $environment")
        }
    }

    @Test
    fun `an unreadable dotenv file leaves the environment's credentials to hog`() {
        val file = temporaryFolder.newFile(".env")
        file.writeText("HOG_PERSONAL_API_KEY=$apiKey\n")
        file.setReadable(false)
        assumeFalse("the file stays readable, as it does for root", file.canRead())
        val environment =
            mapOf(
                "POSTHOG_CLI_API_KEY" to apiKey,
                "POSTHOG_CLI_PROJECT_ID" to projectId,
                "HOG_DOTENV_FILE" to file.path,
                "GITHUB_ACTIONS" to "true",
            )

        val legacy = mapLegacyHogVariables(environment, temporaryFolder.root)
        val hint = hogOidcHint(environment + legacy.variables, temporaryFolder.root)

        assertEquals(mapOf("HOG_PERSONAL_API_KEY" to apiKey, "HOG_PROJECT_ID" to projectId), legacy.variables)
        assertTrue(hint.orEmpty().startsWith("[PostHog] This build runs in GitHub Actions"), "got: $hint")
    }

    @Test
    fun `a keyless hog run gets the app host for a Cloud ingestion host`() {
        val keyless = emptyMap<String, String>()
        val withKey = mapOf("HOG_PERSONAL_API_KEY" to apiKey)
        val cases =
            listOf(
                Triple("https://us.i.posthog.com", keyless, "https://us.posthog.com"),
                Triple("https://eu.i.posthog.com", keyless, "https://eu.posthog.com"),
                Triple("https://eu.posthog.com", keyless, "https://eu.posthog.com"),
                Triple("https://posthog.example.com", keyless, "https://posthog.example.com"),
                Triple("eu.i.posthog.com", keyless, "eu.i.posthog.com"),
                Triple("https://eu.i.posthog.com", withKey, "https://eu.i.posthog.com"),
            )

        for ((configured, environment, expected) in cases) {
            val hogHost = hogHost(configured, environment, temporaryFolder.root)

            assertEquals(expected, hogHost, "for $configured with $environment")
        }
    }

    @Test
    fun `suggests OIDC in each CI hog can log in from when a key reaches hog`() {
        val dotenvWithKey = temporaryFolder.newFile(".env").apply { writeText("HOG_PERSONAL_API_KEY=$apiKey\n") }
        val withKey = mapOf("HOG_PERSONAL_API_KEY" to apiKey)
        val cases =
            listOf(
                withKey + mapOf("DEPOT_JOB_URL" to "https://depot.dev/orgs/x/jobs/y", "GITHUB_ACTIONS" to "true") to "Depot CI",
                withKey + mapOf("GITHUB_ACTIONS" to "true") to "GitHub Actions",
                mapOf("HOG_DOTENV_FILE" to dotenvWithKey.path, "GITHUB_ACTIONS" to "true") to "GitHub Actions",
                withKey + mapOf("GITLAB_CI" to "true", "CI_SERVER_URL" to "https://gitlab.com") to "GitLab.com",
            )

        for ((environment, provider) in cases) {
            val hint = hogOidcHint(environment, temporaryFolder.root)

            assertEquals(
                "[PostHog] This build runs in $provider, which can upload with the job's OIDC token instead of a " +
                    "personal API key. Run `hog ci setup --scope error_tracking:write` once in the repository, " +
                    "then remove the key. Migration guide: https://posthog.com/docs/cli/migrating",
                hint,
                "for $environment",
            )
        }
    }

    @Test
    fun `no OIDC hint without a key or outside the CIs hog can log in from`() {
        val withKey = mapOf("HOG_PERSONAL_API_KEY" to apiKey)
        val environments =
            listOf(
                mapOf("GITHUB_ACTIONS" to "true"),
                mapOf("GITHUB_ACTIONS" to "true", "HOG_PERSONAL_API_KEY" to " "),
                withKey,
                withKey + mapOf("GITHUB_ACTIONS" to "1"),
                withKey + mapOf("DEPOT_JOB_URL" to ""),
                withKey + mapOf("GITLAB_CI" to "true", "CI_SERVER_URL" to "https://gitlab.example.com"),
                withKey + mapOf("CI_SERVER_URL" to "https://gitlab.com"),
            )

        for (environment in environments) {
            assertNull(hogOidcHint(environment, temporaryFolder.root), "for $environment")
        }
    }

    @Test
    fun `the posthog-cli deprecation names setup-hog only in GitHub Actions`() {
        val deprecation =
            "[PostHog] posthog-cli is deprecated and replaced by hog, PostHog's new CLI. Install hog to keep " +
                "uploading: https://posthog.com/docs/cli/migrating"
        val setupHog =
            "In GitHub Actions, install hog with the PostHog/setup-hog action, and the job can upload with its " +
                "OIDC token instead of a personal API key."

        val inGitHubActions = postHogCliDeprecationWarning(mapOf("GITHUB_ACTIONS" to "true"))
        val elsewhere =
            listOf(
                emptyMap(),
                mapOf("DEPOT_JOB_URL" to "https://depot.dev/orgs/x/jobs/y", "GITHUB_ACTIONS" to "true"),
                mapOf("GITLAB_CI" to "true", "CI_SERVER_URL" to "https://gitlab.com"),
            ).map { postHogCliDeprecationWarning(it) }

        assertEquals("$deprecation $setupHog", inGitHubActions)
        assertEquals(listOf(deprecation, deprecation, deprecation), elsewhere)
    }
}
