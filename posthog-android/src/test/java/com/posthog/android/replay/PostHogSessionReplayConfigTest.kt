package com.posthog.android.replay

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.posthog.PostHog
import com.posthog.PostHogCapturedNetworkRequest
import com.posthog.PostHogMaskCapturedNetworkRequest
import com.posthog.android.PostHogAndroid
import com.posthog.android.PostHogAndroidConfig
import com.posthog.android.mockContextAppStart
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import org.junit.runners.Parameterized.Parameters
import org.mockito.kotlin.mock
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class PostHogSessionReplayConfigTest {
    @Test
    fun `captureTouches defaults to true and can be disabled before setup`() {
        val config = PostHogSessionReplayConfig()
        assertEquals(true, config.captureTouches)
        config.captureTouches = false
        assertEquals(false, config.captureTouches)
    }

    @Test
    fun `captureNetworkHeaders defaults to false and can be toggled`() {
        val config = PostHogSessionReplayConfig()
        assertFalse(config.captureNetworkHeaders)

        config.captureNetworkHeaders = true
        assertTrue(config.captureNetworkHeaders)

        config.captureNetworkHeaders = false
        assertFalse(config.captureNetworkHeaders)
    }

    @Test
    fun `captureNetworkBodies defaults to false and can be toggled`() {
        val config = PostHogSessionReplayConfig()
        assertFalse(config.captureNetworkBodies)

        config.captureNetworkBodies = true
        assertTrue(config.captureNetworkBodies)

        config.captureNetworkBodies = false
        assertFalse(config.captureNetworkBodies)
    }

    @Test
    fun `maskCapturedNetworkRequest defaults to null and can transform or drop requests and reset`() {
        val config = PostHogSessionReplayConfig()
        assertNull(config.maskCapturedNetworkRequest)

        val original = mock<PostHogCapturedNetworkRequest>()
        val masked = mock<PostHogCapturedNetworkRequest>()
        val dropped = mock<PostHogCapturedNetworkRequest>()
        config.maskCapturedNetworkRequest =
            PostHogMaskCapturedNetworkRequest { request ->
                if (request === original) masked else null
            }

        assertSame(masked, config.maskCapturedNetworkRequest?.mask(original))
        assertNull(config.maskCapturedNetworkRequest?.mask(dropped))

        config.maskCapturedNetworkRequest = null
        assertNull(config.maskCapturedNetworkRequest)
    }

    @Test
    fun `JvmOverloads constructors keep network capture defaults unchanged`() {
        val configs =
            listOf(
                PostHogSessionReplayConfig(),
                PostHogSessionReplayConfig(true, true, true, 1000L, 0.5),
                PostHogSessionReplayConfig(false, false, false, 500L, 0.25),
            )

        configs.forEach { config ->
            assertFalse(config.captureNetworkHeaders)
            assertFalse(config.captureNetworkBodies)
            assertNull(config.maskCapturedNetworkRequest)
        }
    }

    @RunWith(AndroidJUnit4::class)
    class AndroidProviderWiringTest {
        @get:Rule
        val tmpDir = TemporaryFolder()

        @BeforeTest
        fun `set up`() {
            PostHog.close()
            PostHogAndroid.resetAndroidConfig()
        }

        @AfterTest
        fun `set down`() {
            PostHog.close()
            PostHogAndroid.resetAndroidConfig()
            tmpDir.root.deleteRecursively()
        }

        @Test
        fun `setup wires session replay network capture providers onto PostHogConfig`() {
            val context = mock<Context>()
            mockContextAppStart(context, tmpDir)
            val config = PostHogAndroidConfig(" \n\t ")

            assertNull(config.captureNetworkHeadersProvider)
            assertNull(config.captureNetworkBodiesProvider)
            assertNull(config.maskCapturedNetworkRequestProvider)

            PostHogAndroid.setup(context, config)

            assertEquals(false, config.captureNetworkHeadersProvider?.invoke())
            assertEquals(false, config.captureNetworkBodiesProvider?.invoke())
            assertNull(config.maskCapturedNetworkRequestProvider?.invoke())

            val callback = PostHogMaskCapturedNetworkRequest { it }
            config.sessionReplayConfig.captureNetworkHeaders = true
            config.sessionReplayConfig.captureNetworkBodies = true
            config.sessionReplayConfig.maskCapturedNetworkRequest = callback

            assertEquals(true, config.captureNetworkHeadersProvider?.invoke())
            assertEquals(true, config.captureNetworkBodiesProvider?.invoke())
            assertSame(callback, config.maskCapturedNetworkRequestProvider?.invoke())
        }
    }

    @RunWith(Parameterized::class)
    class ScreenshotScaleTest(private val input: Float, private val expected: Float?) {
        companion object {
            @JvmStatic
            @Parameters(name = "scale={0}, effective={1}")
            fun scales(): List<Array<Float?>> =
                listOf(
                    arrayOf(-Float.MAX_VALUE, 0.1f),
                    arrayOf(-1f, 0.1f),
                    arrayOf(0f, 0.1f),
                    arrayOf(Float.MIN_VALUE, 0.1f),
                    arrayOf(0.05f, 0.1f),
                    arrayOf(0.1f, 0.1f),
                    arrayOf(0.333f, 0.333f),
                    arrayOf(0.5f, 0.5f),
                    arrayOf(1f, 1f),
                    arrayOf(2f, 1f),
                    arrayOf(Float.MAX_VALUE, 1f),
                    arrayOf(Float.NaN, null),
                    arrayOf(Float.NEGATIVE_INFINITY, null),
                    arrayOf(Float.POSITIVE_INFINITY, null),
                )
        }

        @Test
        fun `scale getter returns the normalized assignment`() {
            val config = PostHogSessionReplayConfig()
            config.screenshotScale = 0.5f
            config.screenshotScale = input

            assertEquals(expected, config.screenshotScale)
            assertEquals(30, config.screenshotCompressionQuality)
            assertEquals(PostHogScreenshotColorMode.ARGB_8888, config.screenshotColorMode)
        }
    }

    class ScreenshotScaleDefaultTest {
        @Test
        fun `scale defaults to null`() {
            assertNull(PostHogSessionReplayConfig().screenshotScale)
        }

        @Test
        fun `scale accepts null after an explicit value`() {
            val config = PostHogSessionReplayConfig()
            config.screenshotScale = 0.5f
            config.screenshotScale = null

            assertNull(config.screenshotScale)
        }
    }

    @RunWith(Parameterized::class)
    class ScreenshotCompressionQualityTest(private val input: Int, private val expected: Int) {
        companion object {
            @JvmStatic
            @Parameters(name = "compressionQuality={0}, effective={1}")
            fun qualities(): List<Array<Int>> =
                listOf(
                    arrayOf(Int.MIN_VALUE, 0),
                    arrayOf(-1, 0),
                    arrayOf(0, 0),
                    arrayOf(30, 30),
                    arrayOf(100, 100),
                    arrayOf(101, 100),
                    arrayOf(Int.MAX_VALUE, 100),
                )
        }

        @Test
        fun `compression quality getter returns the clamped assignment`() {
            val config = PostHogSessionReplayConfig()
            config.screenshotCompressionQuality = input

            assertEquals(expected, config.screenshotCompressionQuality)
            assertNull(config.screenshotScale)
            assertEquals(PostHogScreenshotColorMode.ARGB_8888, config.screenshotColorMode)
        }
    }
}
