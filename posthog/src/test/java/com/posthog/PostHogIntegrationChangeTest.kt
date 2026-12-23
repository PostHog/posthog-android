package com.posthog

import com.posthog.internal.PostHogMemoryPreferences
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class PostHogIntegrationChangeTest {
    private var changes = 0
    private var uninstalls = 0
    private var changeCallback: () -> Unit = {}
    private val integration =
        object : PostHogIntegration {
            override fun onChange() {
                changes++
                changeCallback()
            }

            override fun uninstall() {
                uninstalls++
            }
        }

    @Suppress("DEPRECATION")
    private val client =
        PostHog.with(
            PostHogConfig(PROJECT_TOKEN, "http://127.0.0.1:1").apply {
                cachePreferences = PostHogMemoryPreferences()
                preloadFeatureFlags = false
                addBeforeSend { null }
                addIntegration(integration)
            },
        )

    @AfterTest
    fun cleanup() {
        client.close()
    }

    @Test
    fun `identity consent screen and session changes notify integrations`() {
        val actions: List<() -> Unit> =
            listOf(
                { client.identify("user") },
                { client.reset() },
                { client.screen("Next") },
                { client.optOut() },
                { client.endSession() },
                { client.startSession() },
            )
        for (action in actions) {
            val before = changes
            action()
            assertTrue(changes > before)
        }
    }

    @Test
    fun `turning person processing on notifies integrations`() {
        val actions: List<Pair<String, (PostHogInterface) -> Unit>> =
            listOf(
                "group" to { it.group("company", "acme") },
                "alias" to { it.alias("other") },
                "setPersonProperties" to { it.setPersonProperties(mapOf("plan" to "pro")) },
                "capture with user properties" to { it.capture("event", userProperties = mapOf("plan" to "pro")) },
            )
        for ((name, action) in actions) {
            var seen: Boolean? = null
            lateinit var anonymous: PostHogInterface
            val observer =
                object : PostHogIntegration {
                    override fun onChange() {
                        seen = anonymous.hasPersonProcessingForInternalUse()
                    }
                }

            @Suppress("DEPRECATION")
            anonymous =
                PostHog.with(
                    PostHogConfig("person-processing", "http://127.0.0.1:1").apply {
                        cachePreferences = PostHogMemoryPreferences()
                        preloadFeatureFlags = false
                        personProfiles = PersonProfiles.IDENTIFIED_ONLY
                        addBeforeSend { null }
                        addIntegration(observer)
                    },
                )
            try {
                anonymous.screen("Home")
                assertEquals(false, seen, name)

                action(anonymous)

                assertEquals(true, seen, name)
            } finally {
                anonymous.close()
            }
        }
    }

    @Test
    fun `integrations see the new identity once identify and reset notify them`() {
        val seen = mutableListOf<String>()
        changeCallback = { seen.add(client.distinctId()) }

        client.identify("user")
        assertEquals("user", seen.last())

        client.reset()
        assertTrue(seen.last() != "user")
    }

    @Test
    fun `session changes still notify the first client after a second client is set up`() {
        val secondChanges = java.util.concurrent.atomic.AtomicInteger()

        @Suppress("DEPRECATION")
        val second =
            PostHog.with(
                PostHogConfig("second", "http://127.0.0.1:1").apply {
                    cachePreferences = PostHogMemoryPreferences()
                    preloadFeatureFlags = false
                    addBeforeSend { null }
                    addIntegration(
                        object : PostHogIntegration {
                            override fun onChange() {
                                secondChanges.incrementAndGet()
                            }
                        },
                    )
                },
            )
        try {
            val before = changes
            val secondBefore = secondChanges.get()

            // a rotation through the session manager, not through either client
            com.posthog.internal.PostHogSessionManager.endSession()
            com.posthog.internal.PostHogSessionManager.startSession()

            assertTrue(changes > before)
            assertTrue(secondChanges.get() > secondBefore)
        } finally {
            second.close()
        }
    }

    @Test
    fun `closing one client keeps session changes flowing to the other`() {
        @Suppress("DEPRECATION")
        val second =
            PostHog.with(
                PostHogConfig("second", "http://127.0.0.1:1").apply {
                    cachePreferences = PostHogMemoryPreferences()
                    preloadFeatureFlags = false
                    addBeforeSend { null }
                },
            )
        second.close()
        val before = changes

        com.posthog.internal.PostHogSessionManager.endSession()
        com.posthog.internal.PostHogSessionManager.startSession()

        assertTrue(changes > before)
    }

    @Test
    fun `repeated opt out does not notify without a consent change`() {
        client.optOut()
        val before = changes
        client.optOut()
        assertEquals(before, changes)
        assertTrue(client.isOptOut())
    }

    @Test
    fun `nested callback failures do not prevent consent changes`() {
        val before = changes
        var nested = false
        changeCallback = {
            if (!nested) {
                nested = true
                client.screen("Nested")
            }
            throw IllegalStateException("test")
        }
        client.optOut()
        assertTrue(client.isOptOut())
        assertEquals(before + 2, changes)
        client.optIn()
        assertFalse(client.isOptOut())
    }

    @Test
    fun `close notifies once and independently uninstalls despite callback failures`() {
        val before = changes
        changeCallback = { throw IllegalStateException("test") }
        client.close()
        assertEquals(before + 1, changes)
        assertEquals(1, uninstalls)
    }
}
