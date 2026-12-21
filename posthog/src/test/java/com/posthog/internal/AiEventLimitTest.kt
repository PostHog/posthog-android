package com.posthog.internal

import com.posthog.PROJECT_TOKEN
import com.posthog.PostHogConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

internal class AiEventLimitTest {
    private val headroom = 64L * 1024
    private val preferences = PostHogMemoryPreferences()

    private fun config(token: String = PROJECT_TOKEN) = PostHogConfig(token).apply { cachePreferences = preferences }

    @Test
    fun `parses only decimal integers from 1 million to 48 million`() {
        assertEquals(12_000_000L, parseAiMaxEventBytes("12000000"))
        assertEquals(48_000_000L, parseAiMaxEventBytes("48000000"))
        assertEquals(1_000_000L, parseAiMaxEventBytes(1_000_000.0))
        listOf("", "12MB", "-1", "0", "48000001", "1e7", " 5", "1.5", "999999").forEach {
            assertEquals(null, parseAiMaxEventBytes(it), it)
        }
        assertEquals(null, parseAiMaxEventBytes(1.5))
        assertEquals(null, parseAiMaxEventBytes(null))
    }

    @Test
    fun `a learned cap is kept for the token and a relaunch starts from it`() {
        val config = config()
        AiEventLimit(config).observe("5000000")

        assertEquals(5_000_000L + headroom, AiEventLimit(config).maxEventBytes)
    }

    @Test
    fun `a cap learned for one token does not apply to another token`() {
        AiEventLimit(config("token_a")).observe("5000000")

        assertEquals(12_000_000L + headroom, AiEventLimit(config("token_b")).maxEventBytes)
        assertNotEquals(12_000_000L + headroom, AiEventLimit(config("token_a")).maxEventBytes)
    }

    @Test
    fun `tokens sharing the preferences each keep their own learned cap`() {
        AiEventLimit(config("token_a")).observe("5000000")
        AiEventLimit(config("token_b")).observe("13000000")

        assertEquals(5_000_000L + headroom, AiEventLimit(config("token_a")).maxEventBytes)
        assertEquals(13_000_000L + headroom, AiEventLimit(config("token_b")).maxEventBytes)
    }

    @Test
    fun `a stored cap is read once the preferences become available`() {
        AiEventLimit(config()).observe("13000000")
        var available = false
        val locked =
            object : PostHogPreferences by preferences {
                override fun isAvailable(): Boolean = available
            }
        val limit = AiEventLimit(PostHogConfig(PROJECT_TOKEN).apply { cachePreferences = locked })

        assertEquals(12_000_000L + headroom, limit.maxEventBytes)
        available = true
        assertEquals(13_000_000L + headroom, limit.maxEventBytes)
    }

    @Test
    fun `a cap observed while the preferences are unavailable keeps other tokens' caps and is stored once they are available`() {
        AiEventLimit(config("token_a")).observe("5000000")
        var available = false
        val locked =
            object : PostHogPreferences by preferences {
                override fun isAvailable(): Boolean = available

                override fun getValue(
                    key: String,
                    defaultValue: Any?,
                ): Any? = if (available) preferences.getValue(key, defaultValue) else defaultValue
            }
        val limit = AiEventLimit(PostHogConfig("token_b").apply { cachePreferences = locked })

        limit.observe("13000000")
        assertEquals(13_000_000L + headroom, limit.maxEventBytes)
        assertEquals(5_000_000L + headroom, AiEventLimit(config("token_a")).maxEventBytes)
        assertEquals(12_000_000L + headroom, AiEventLimit(config("token_b")).maxEventBytes)

        available = true
        limit.observe("13000000")
        assertEquals(5_000_000L + headroom, AiEventLimit(config("token_a")).maxEventBytes)
        assertEquals(13_000_000L + headroom, AiEventLimit(config("token_b")).maxEventBytes)
    }

    @Test
    fun `a malformed value leaves the learned cap unchanged`() {
        val limit = AiEventLimit(config())
        limit.observe("13000000")

        listOf("", "12MB", "-1", "0", "48000001", "1e7", "999999", null).forEach { limit.observe(it) }

        assertEquals(13_000_000L + headroom, limit.maxEventBytes)
    }

    @Test
    fun `a persisted cap below the floor is ignored`() {
        val config = config()
        config.cachePreferences!!.setValue(PostHogPreferences.AI_EVENT_CAP, setOf("$PROJECT_TOKEN:999999"))

        assertEquals(12_000_000L + headroom, AiEventLimit(config).maxEventBytes)
    }
}
