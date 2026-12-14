package com.posthog.android.surveys

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.posthog.PostHog
import com.posthog.PostHogBeforeSend
import com.posthog.PostHogConfig
import com.posthog.PostHogEvent
import com.posthog.PostHogInterface
import com.posthog.internal.PostHogMemoryPreferences
import com.posthog.surveys.PostHogSurveysDelegate
import com.posthog.surveys.Survey
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import java.io.File
import java.io.StringReader
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
internal class PostHogSurveysFlagCalledDedupTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val flagKey = "linked-flag"
    private val flagsResponse =
        """
        {
            "flags": {
                "$flagKey": {
                    "key": "$flagKey", "enabled": true, "variant": null,
                    "reason": {"code": "condition_match", "condition_index": 0, "description": "Matched"},
                    "metadata": {"id": 1, "version": 1, "payload": null}
                }
            },
            "requestId": "request-id"
        }
        """.trimIndent()

    @Test
    fun `survey eligibility read sends no feature flag called and leaves the app read to send one`() {
        val directory = File(context.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
        val http =
            MockWebServer().apply {
                dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            MockResponse().setBody(if (request.path.orEmpty().contains("/flags")) flagsResponse else "{}")
                    }
            }
        val events = CopyOnWriteArrayList<PostHogEvent>()
        val markers = CopyOnWriteArrayList<CountDownLatch>()

        fun awaitCapture(sut: PostHogInterface) {
            val latch = CountDownLatch(1)
            markers.add(latch)
            sut.capture("marker")
            assertTrue(latch.await(5, TimeUnit.SECONDS))
        }
        val config =
            PostHogConfig("flag-called-dedup-test", http.url("/").toString()).apply {
                cachePreferences = PostHogMemoryPreferences()
                storagePrefix = File(directory, "events").absolutePath
                replayStoragePrefix = File(directory, "replay").absolutePath
                preloadFeatureFlags = false
                sendFeatureFlagEvent = true
                surveys = true
                surveysConfig.surveysDelegate = mock<PostHogSurveysDelegate>()
                addBeforeSend(
                    PostHogBeforeSend { event ->
                        events.add(event)
                        if (event.event == "marker") markers.removeAt(0).countDown()
                        event
                    },
                )
            }
        val survey =
            config.serializer.deserialize<Survey>(
                StringReader(
                    """
                    {
                        "id": "survey", "name": "Survey", "type": "popover", "questions": [],
                        "start_date": "2024-07-23T09:18:18.376Z",
                        "linked_flag_key": "$flagKey"
                    }
                    """.trimIndent(),
                ),
            )
        val integration = PostHogSurveysIntegration(context, config)
        config.addIntegration(integration)
        val sut = PostHog.with(config)
        try {
            val loaded = CountDownLatch(1)
            sut.reloadFeatureFlags { loaded.countDown() }
            assertTrue(loaded.await(5, TimeUnit.SECONDS))

            integration.onSurveysLoaded(listOf(survey))
            assertEquals(listOf("survey"), integration.getActiveMatchingSurveys().map { it.id })
            awaitCapture(sut)
            assertEquals(emptyList(), flagCalledEvents(events))

            assertTrue(sut.isFeatureEnabled(flagKey))
            awaitCapture(sut)
            val sent = flagCalledEvents(events)
            assertEquals(1, sent.size)
            assertEquals(flagKey, sent.single().properties?.get("\$feature_flag"))
        } finally {
            sut.close()
            http.shutdown()
            directory.deleteRecursively()
        }
    }

    private fun flagCalledEvents(events: List<PostHogEvent>) = events.filter { it.event == "\$feature_flag_called" }
}
