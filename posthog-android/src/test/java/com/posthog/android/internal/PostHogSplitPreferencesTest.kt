package com.posthog.android.internal

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.posthog.android.PostHogAndroidConfig
import com.posthog.internal.PostHogPreferences
import com.posthog.internal.PostHogPreferences.Companion.ANONYMOUS_ID
import com.posthog.internal.PostHogPreferences.Companion.FEATURE_FLAGS_PAYLOAD
import com.posthog.internal.PostHogPreferences.Companion.FLAGS
import org.junit.runner.RunWith
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
internal class PostHogSplitPreferencesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val config = PostHogAndroidConfig("split-preferences-test")
    private val mainFileName = "posthog-android-${config.projectToken}"
    private val flagFileName = "posthog-android-${config.projectToken}-flags"
    private val flagDetails = mapOf("checkout" to mapOf("key" to "checkout", "enabled" to true))

    private fun mainStore() = PostHogSharedPreferences(context, config)

    private fun getSut() =
        PostHogSplitPreferences(
            main = mainStore(),
            flagCache = PostHogSharedPreferences(context, config, fileName = flagFileName),
        )

    private fun rawFile(name: String): SharedPreferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    @Test
    fun `flag details and payloads are stored outside the main preferences file`() {
        val sut = getSut()

        sut.setValue(ANONYMOUS_ID, "anon")
        sut.setValue(FLAGS, flagDetails)
        sut.setValue(FEATURE_FLAGS_PAYLOAD, mapOf("checkout" to "payload"))

        assertEquals(setOf(ANONYMOUS_ID), rawFile(mainFileName).all.keys - "stringifiedKeys")
        assertTrue(rawFile(flagFileName).contains(FLAGS))
        assertTrue(rawFile(flagFileName).contains(FEATURE_FLAGS_PAYLOAD))
        assertEquals(flagDetails, getSut().getValue(FLAGS))
        assertEquals("anon", getSut().getValue(ANONYMOUS_ID))
    }

    @Test
    fun `moves flag details written by earlier versions out of the main file on first read`() {
        mainStore().setValue(FLAGS, flagDetails)

        assertEquals(flagDetails, getSut().getValue(FLAGS))

        assertFalse(rawFile(mainFileName).contains(FLAGS))
        assertEquals(flagDetails, getSut().getValue(FLAGS))
    }

    @Test
    fun `a new write replaces a legacy value still in the main file`() {
        mainStore().setValue(FLAGS, flagDetails)
        val fresh = mapOf("checkout" to mapOf("key" to "checkout", "enabled" to false))

        getSut().setValue(FLAGS, fresh)

        assertFalse(rawFile(mainFileName).contains(FLAGS))
        assertEquals(fresh, getSut().getValue(FLAGS))
    }

    @Test
    fun `a value an earlier version wrote to the main file wins over the flag file`() {
        getSut().setValue(FEATURE_FLAGS_PAYLOAD, mapOf("checkout" to "old"))
        mainStore().setValue(FEATURE_FLAGS_PAYLOAD, mapOf("checkout" to "new"))

        assertEquals(mapOf("checkout" to "new"), getSut().getValue(FEATURE_FLAGS_PAYLOAD))
        assertFalse(rawFile(mainFileName).contains(FEATURE_FLAGS_PAYLOAD))
        assertEquals(mapOf("checkout" to "new"), getSut().getValue(FEATURE_FLAGS_PAYLOAD))
    }

    @Test
    fun `clear empties the flag file and keeps the excepted keys`() {
        val sut = getSut()
        sut.setValue(ANONYMOUS_ID, "anon")
        sut.setValue(FLAGS, flagDetails)
        sut.setValue(FEATURE_FLAGS_PAYLOAD, mapOf("checkout" to "payload"))

        sut.clear(listOf(ANONYMOUS_ID))

        assertFalse(rawFile(flagFileName).contains(FLAGS))
        assertFalse(rawFile(flagFileName).contains(FEATURE_FLAGS_PAYLOAD))
        assertEquals("anon", getSut().getValue(ANONYMOUS_ID))
    }

    @Test
    fun `remove deletes flag details and payloads from the flag file`() {
        val sut = getSut()
        sut.setValue(FLAGS, flagDetails)
        sut.setValue(FEATURE_FLAGS_PAYLOAD, mapOf("checkout" to "payload"))

        sut.remove(FLAGS)
        sut.remove(FEATURE_FLAGS_PAYLOAD)

        assertFalse(rawFile(flagFileName).contains(FLAGS))
        assertFalse(rawFile(flagFileName).contains(FEATURE_FLAGS_PAYLOAD))
        assertEquals(null, getSut().getValue(FLAGS))
    }

    @Test
    fun `migrating a legacy value does not read it back from the flag file`() {
        var flagCacheReads = 0
        val realFlagCache = PostHogSharedPreferences(context, config, fileName = flagFileName)
        val countingFlagCache =
            object : PostHogPreferences by realFlagCache {
                override fun getValue(
                    key: String,
                    defaultValue: Any?,
                ): Any? {
                    flagCacheReads++
                    return realFlagCache.getValue(key, defaultValue)
                }
            }
        mainStore().setValue(FLAGS, flagDetails)

        val sut = PostHogSplitPreferences(main = mainStore(), flagCache = countingFlagCache)

        assertEquals(flagDetails, sut.getValue(FLAGS))
        assertEquals(0, flagCacheReads)
        assertFalse(rawFile(mainFileName).contains(FLAGS))
    }

    @Test
    fun `a reset while the device is locked clears the flag file once storage unlocks`() {
        getSut().apply {
            setValue(ANONYMOUS_ID, "user-a")
            setValue(FLAGS, flagDetails)
            setValue(FEATURE_FLAGS_PAYLOAD, mapOf("checkout" to "user-a-payload"))
        }
        var locked = true
        val directBootContext =
            object : ContextWrapper(context) {
                override fun getSharedPreferences(
                    name: String?,
                    mode: Int,
                ): SharedPreferences {
                    if (locked) throw IllegalStateException("Direct Boot locked")
                    return super.getSharedPreferences(name, mode)
                }
            }
        val afterReboot =
            PostHogSplitPreferences(
                main = PostHogSharedPreferences(directBootContext, config),
                flagCache = PostHogSharedPreferences(directBootContext, config, fileName = flagFileName),
            )

        afterReboot.clear(emptyList())
        locked = false
        afterReboot.setValue(ANONYMOUS_ID, "user-b")

        val nextLaunch = getSut()
        assertEquals("user-b", nextLaunch.getValue(ANONYMOUS_ID))
        assertEquals(null, nextLaunch.getValue(FLAGS))
        assertEquals(null, nextLaunch.getValue(FEATURE_FLAGS_PAYLOAD))
    }
}
