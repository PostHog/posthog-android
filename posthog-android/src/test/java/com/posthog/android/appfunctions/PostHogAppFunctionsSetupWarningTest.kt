package com.posthog.android.appfunctions

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.posthog.PostHogConfig
import com.posthog.PostHogInterface
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.shadows.ShadowLog
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

@RunWith(AndroidJUnit4::class)
internal class PostHogAppFunctionsSetupWarningTest {
    @BeforeTest
    fun setup() {
        ShadowLog.clear()
    }

    @Test
    fun `captureAppFunction warns only when PostHog is not set up`() {
        mock<PostHogInterface>().captureAppFunction("beforeSetup") { }
        val config = PostHogConfig("key")
        mock<PostHogInterface> { on { getConfig<PostHogConfig>() } doReturn config }.captureAppFunction("afterSetup") { }

        val warnings = ShadowLog.getLogsForTag("PostHog").map { it.msg.substringBefore(" ran before") }
        assertEquals(listOf("beforeSetup"), warnings)
    }
}
