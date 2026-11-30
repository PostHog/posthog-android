package com.posthog.android

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals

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
    fun `warns about posthog-cli variables that hog does not read`() {
        val environment =
            mapOf(
                "POSTHOG_CLI_API_KEY" to apiKey,
                "POSTHOG_CLI_HOST" to host,
                "HOG_HOST" to host,
            )

        val warnings = hogVariableRenameWarnings(environment, dotenvFile = null)

        assertEquals(listOf("[PostHog] POSTHOG_CLI_API_KEY is set, but hog reads HOG_PERSONAL_API_KEY. Rename it."), warnings)
    }

    @Test
    fun `warns about posthog-cli names in the dotenv file`() {
        val file = temporaryFolder.newFile(".env")
        file.writeText("export POSTHOG_CLI_API_KEY=$apiKey\nPOSTHOG_CLI_HOST=$host\nHOG_HOST=$host\n")

        val warnings = hogVariableRenameWarnings(emptyMap(), file)

        assertEquals(
            listOf("[PostHog] ${file.path} sets POSTHOG_CLI_API_KEY, but hog reads HOG_PERSONAL_API_KEY. Rename it in the file."),
            warnings,
        )
    }
}
