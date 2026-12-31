package com.posthog

import com.posthog.internal.PostHogBatchEvent
import com.posthog.internal.PostHogMemoryPreferences
import com.posthog.internal.PostHogPreferences.Companion.ANONYMOUS_ID
import com.posthog.internal.PostHogPreferences.Companion.DISTINCT_ID
import com.posthog.internal.PostHogPreferences.Companion.IS_IDENTIFIED
import com.posthog.internal.PostHogSerializer
import com.posthog.internal.PostHogThreadFactory
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class PostHogBootstrapTest {
    @get:Rule
    val tmpDir = TemporaryFolder()

    private val queueExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestQueue"))
    private val replayQueueExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestReplayQueue"))
    private val remoteConfigExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestRemoteConfig"))
    private val cachedEventsExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestCachedEvents"))
    private val serializer = PostHogSerializer(PostHogConfig(PROJECT_TOKEN))
    private lateinit var config: PostHogConfig

    private fun getSut(
        host: String = PostHogConfig.DEFAULT_HOST,
        bootstrap: PostHogBootstrapConfig? = null,
        cachePreferences: PostHogMemoryPreferences = PostHogMemoryPreferences(),
        preloadFeatureFlags: Boolean = false,
        // setup always requests /config; skip it when the test doesn't preload flags
        reloadFeatureFlags: Boolean = preloadFeatureFlags,
        sendFeatureFlagEvent: Boolean = true,
        flushAt: Int = 1,
        storagePrefix: String = tmpDir.newFolder().absolutePath,
        logger: TestLogger? = null,
        optOut: Boolean = false,
        featureFlagsListenerExecutor: Executor? = null,
    ): PostHogInterface {
        config =
            PostHogConfig(PROJECT_TOKEN, host).apply {
                this.flushAt = flushAt
                this.storagePrefix = File(storagePrefix, "events").absolutePath
                this.replayStoragePrefix = File(storagePrefix, "snapshots").absolutePath
                this.preloadFeatureFlags = preloadFeatureFlags
                this.sendFeatureFlagEvent = sendFeatureFlagEvent
                this.cachePreferences = cachePreferences
                this.bootstrap = bootstrap
                this.optOut = optOut
                this.featureFlagsListenerExecutor = featureFlagsListenerExecutor
                if (logger != null) {
                    this.logger = logger
                }
            }
        return PostHog.withInternal(
            config,
            queueExecutor,
            replayQueueExecutor,
            remoteConfigExecutor,
            cachedEventsExecutor,
            reloadFeatureFlags,
        )
    }

    @AfterTest
    fun `set down`() {
        tmpDir.root.deleteRecursively()
    }

    @Test
    fun `bootstrapped anonymous identity seeds a fresh install`() {
        val prefs = PostHogMemoryPreferences()
        val sut = getSut(bootstrap = PostHogBootstrapConfig(distinctId = "anon-abc"), cachePreferences = prefs)

        assertEquals("anon-abc", sut.getAnonymousId())
        assertEquals("anon-abc", sut.distinctId())
        assertNotEquals(true, prefs.getValue(IS_IDENTIFIED))

        sut.close()
    }

    @Test
    fun `bootstrapped identified identity marks the user identified`() {
        val prefs = PostHogMemoryPreferences()
        val sut =
            getSut(
                bootstrap = PostHogBootstrapConfig(distinctId = "user-123", isIdentifiedId = true),
                cachePreferences = prefs,
            )

        assertEquals("user-123", sut.distinctId())
        assertEquals(true, prefs.getValue(IS_IDENTIFIED))
        // an identified bootstrap must NOT reuse the user id as the anonymous / device id: those
        // survive reset() and would otherwise leak the prior user's id onto later users.
        assertNotEquals("user-123", sut.getAnonymousId())
        assertNotEquals("user-123", sut.getDeviceId())

        sut.close()
    }

    @Test
    fun `bootstrapped identity does not overwrite a persisted anonymous id`() {
        val prefs = PostHogMemoryPreferences()
        prefs.setValue(ANONYMOUS_ID, "existing-anon")
        val sut = getSut(bootstrap = PostHogBootstrapConfig(distinctId = "user-123"), cachePreferences = prefs)

        assertEquals("existing-anon", sut.getAnonymousId())
        assertEquals("existing-anon", sut.distinctId())

        sut.close()
    }

    @Test
    fun `identified bootstrap preserves a different identified user and warns`() {
        val prefs = PostHogMemoryPreferences()
        prefs.setValue(DISTINCT_ID, "user-existing")
        prefs.setValue(IS_IDENTIFIED, true)
        val logger = TestLogger()
        val sut =
            getSut(
                bootstrap = PostHogBootstrapConfig(distinctId = "user-123", isIdentifiedId = true),
                cachePreferences = prefs,
                logger = logger,
            )

        assertEquals("user-existing", sut.distinctId())
        assertTrue(logger.messages.any { it.contains("existing identity is preserved") })

        sut.close()
    }

    @Test
    fun `identified bootstrap for the same already-identified user does not warn`() {
        val prefs = PostHogMemoryPreferences()
        prefs.setValue(DISTINCT_ID, "user-123")
        prefs.setValue(IS_IDENTIFIED, true)
        val logger = TestLogger()
        val sut =
            getSut(
                bootstrap = PostHogBootstrapConfig(distinctId = "user-123", isIdentifiedId = true),
                cachePreferences = prefs,
                logger = logger,
            )

        // same id as the persisted identity: reconciliation is a no-op, no spurious warning
        assertEquals("user-123", sut.distinctId())
        assertFalse(logger.messages.any { it.contains("existing identity is preserved") })

        sut.close()
    }

    @Test
    fun `identified bootstrap merges an existing anonymous user`() {
        val http = mockHttp()
        val prefs = PostHogMemoryPreferences()
        prefs.setValue(ANONYMOUS_ID, "anon-abc")
        val sut =
            getSut(
                host = http.url("/").toString(),
                bootstrap = PostHogBootstrapConfig(distinctId = "user-123", isIdentifiedId = true),
                cachePreferences = prefs,
                reloadFeatureFlags = false,
            )

        assertEquals("user-123", sut.distinctId())
        assertEquals("anon-abc", sut.getAnonymousId())

        queueExecutor.shutdownAndAwaitTermination()
        val identify = firstEvent(http, "\$identify")
        assertEquals("user-123", identify.distinctId)
        assertEquals("anon-abc", identify.properties?.get("\$anon_distinct_id"))

        sut.close()
        http.shutdown()
    }

    @Test
    fun `opted-out identified bootstrap still merges locally, matching posthog-js`() {
        val http = mockHttp()
        val prefs = PostHogMemoryPreferences()
        prefs.setValue(ANONYMOUS_ID, "anon-abc")
        val sut =
            getSut(
                host = http.url("/").toString(),
                bootstrap = PostHogBootstrapConfig(distinctId = "user-123", isIdentifiedId = true),
                cachePreferences = prefs,
                reloadFeatureFlags = false,
                optOut = true,
            )

        // Opt-out suppresses event sending, not local identity: the merge still updates identity
        // (matching posthog-js); only the $identify event is dropped by the opt-out capture guard.
        assertEquals("user-123", sut.distinctId())
        assertEquals("anon-abc", sut.getAnonymousId())
        assertEquals(true, prefs.getValue(IS_IDENTIFIED))

        sut.close()
        http.shutdown()
    }

    @Test
    fun `identified bootstrap upgrades a matching anonymous id to identified`() {
        val prefs = PostHogMemoryPreferences()
        prefs.setValue(ANONYMOUS_ID, "user-123")
        val sut =
            getSut(
                bootstrap = PostHogBootstrapConfig(distinctId = "user-123", isIdentifiedId = true),
                cachePreferences = prefs,
                reloadFeatureFlags = false,
            )

        // matching id + identified bootstrap: mark identified, keep the id, no redundant $identify
        assertEquals("user-123", sut.distinctId())
        assertEquals(true, prefs.getValue(IS_IDENTIFIED))

        sut.close()
    }

    @Test
    fun `identify upgrades a non-identified bootstrap whose id matches the identify id`() {
        val http = mockHttp()
        val prefs = PostHogMemoryPreferences()
        // Non-identified bootstrap seeds the id as the anonymous id, so distinct id already
        // equals the id we later identify with while the user is still anonymous.
        val sut =
            getSut(
                host = http.url("/").toString(),
                bootstrap = PostHogBootstrapConfig(distinctId = "user-123"),
                cachePreferences = prefs,
                reloadFeatureFlags = false,
            )

        sut.identify("user-123")

        queueExecutor.shutdownAndAwaitTermination()

        // No $identify (nothing to merge); a single person-processed $set marks the transition.
        val event = firstEvent(http, "\$set")
        assertEquals("user-123", event.distinctId)
        assertNull(event.options?.get("process_person_profile"))
        assertEquals(true, prefs.getValue(IS_IDENTIFIED))

        sut.close()
        http.shutdown()
    }

    @Test
    fun `a repeated matching-id identify does not emit a second set event`() {
        val http = mockHttp()
        val prefs = PostHogMemoryPreferences()
        val sut =
            getSut(
                host = http.url("/").toString(),
                bootstrap = PostHogBootstrapConfig(distinctId = "user-123"),
                cachePreferences = prefs,
                reloadFeatureFlags = false,
                flushAt = 2,
            )

        sut.identify("user-123") // transition: one $set
        sut.identify("user-123") // already identified: no event
        sut.capture("event") // flushes the batch (flushAt = 2)

        queueExecutor.shutdownAndAwaitTermination()

        val batch = serializer.deserialize<PostHogBatchEvent>(http.takeRequest().body.unGzip().reader())!!
        assertEquals(2, batch.batch.size)
        assertEquals("\$set", batch.batch[0].event)
        assertEquals("event", batch.batch[1].event)

        sut.close()
        http.shutdown()
    }

    @Test
    fun `blank bootstrap distinct id is a no-op`() {
        val sut = getSut(bootstrap = PostHogBootstrapConfig(distinctId = "   "))

        // a normal generated anonymous id is used, not the blank bootstrap value
        assertTrue(sut.getAnonymousId().isNotBlank())
        assertNotEquals("   ", sut.getAnonymousId())

        sut.close()
    }

    @Test
    fun `no bootstrap leaves identity untouched`() {
        val sut = getSut(bootstrap = null)

        // a generated anonymous id, and distinct id falls back to it
        val anonymousId = sut.getAnonymousId()
        assertTrue(anonymousId.isNotBlank())
        assertEquals(anonymousId, sut.distinctId())

        sut.close()
    }

    @Test
    fun `flag call before a flags response reports bootstrap use`() {
        val http = mockHttp()
        val sut =
            getSut(
                host = http.url("/").toString(),
                bootstrap =
                    PostHogBootstrapConfig(
                        featureFlags = mapOf("beta-ui" to true),
                        featureFlagPayloads = mapOf("beta-ui" to mapOf("color" to "blue")),
                    ),
            )

        // served straight from bootstrap, before any /flags response
        val value = sut.getFeatureFlag("beta-ui", sendFeatureFlagEvent = true)
        assertEquals(true, value)

        queueExecutor.shutdownAndAwaitTermination()

        val event = firstFeatureFlagCalled(http)
        assertEquals(true, event.properties?.get("\$feature_flag_response"))
        assertEquals(true, event.properties?.get("\$feature_flag_bootstrapped_response"))
        assertEquals(false, event.properties?.containsKey("\$feature_flag_bootstrapped_payload"))
        assertEquals(true, event.properties?.get("\$used_bootstrap_value"))
        assertEquals(mapOf("color" to "blue"), sut.getFeatureFlagResult("beta-ui", sendFeatureFlagEvent = false)?.payload)

        sut.close()
        http.shutdown()
    }

    @Test
    fun `flag call after a flags response reports bootstrap not used`() {
        // fixture returns featureFlags {"4535-funnel-bar-viz": true}; bootstrap the same key as a variant
        val flags = File("src/test/resources/json/flags-v1/basic-flags-no-errors.json").readText()
        val http = mockHttp(response = MockResponse().setBody(flags))
        http.enqueue(MockResponse().setBody(""))
        val sut =
            getSut(
                host = http.url("/").toString(),
                bootstrap = PostHogBootstrapConfig(featureFlags = mapOf("4535-funnel-bar-viz" to "variant-old")),
            )

        sut.reloadFeatureFlags()
        remoteConfigExecutor.shutdownAndAwaitTermination()
        assertEquals("/flags/", http.takeRequest(5, TimeUnit.SECONDS)?.requestUrl?.encodedPath)

        val value = sut.getFeatureFlag("4535-funnel-bar-viz", sendFeatureFlagEvent = true)
        assertEquals(true, value) // loaded value wins over the bootstrapped one

        queueExecutor.shutdownAndAwaitTermination()

        val event = firstFeatureFlagCalled(http)
        assertEquals(true, event.properties?.get("\$feature_flag_response"))
        // the bootstrapped value is still reported for context
        assertEquals("variant-old", event.properties?.get("\$feature_flag_bootstrapped_response"))
        // but a real /flags response has arrived, so bootstrap was not used
        assertEquals(false, event.properties?.get("\$used_bootstrap_value"))

        sut.close()
        http.shutdown()
    }

    private fun heldFlagsServer(release: CountDownLatch): MockWebServer {
        val http = MockWebServer()
        http.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    release.await(10, TimeUnit.SECONDS)
                    if (request.path!!.contains("/flags")) {
                        return MockResponse().setBody("""{"featureFlags":{"beta-ui":"test"}}""")
                    }
                    return MockResponse().setBody("""{"hasFeatureFlags":true}""")
                }
            }
        http.start()
        return http
    }

    @Test
    fun `onFeatureFlags replays bootstrapped flags to a late listener while setup's load is in flight`() {
        val release = CountDownLatch(1)
        val http = heldFlagsServer(release)
        val listenerExecutor = Executors.newSingleThreadExecutor()
        val sut =
            getSut(
                host = http.url("/").toString(),
                preloadFeatureFlags = true,
                bootstrap = PostHogBootstrapConfig(featureFlags = mapOf("beta-ui" to true)),
                featureFlagsListenerExecutor = listenerExecutor,
            )
        http.takeRequest(5, TimeUnit.SECONDS)!!

        val updates = LinkedBlockingQueue<PostHogFeatureFlagsLoaded>()
        sut.onFeatureFlags { updates.add(it) }

        val replayed = updates.poll(2, TimeUnit.SECONDS)
        assertEquals(mapOf<String, Any>("beta-ui" to true), replayed?.variants)
        assertFalse(replayed!!.errorsLoading)

        release.countDown()
        val loaded = updates.poll(5, TimeUnit.SECONDS)
        assertEquals(mapOf<String, Any>("beta-ui" to "test"), loaded?.variants)
        assertFalse(loaded!!.errorsLoading)
        assertNull(updates.poll(1, TimeUnit.SECONDS))

        sut.close()
        listenerExecutor.shutdownAndAwaitTermination()
        http.shutdown()
    }

    @Test
    fun `onFeatureFlags delivers a load that lands before a late listener's replay runs once`() {
        val release = CountDownLatch(1)
        val http = heldFlagsServer(release)
        val queued = LinkedBlockingQueue<Runnable>()
        val sut =
            getSut(
                host = http.url("/").toString(),
                preloadFeatureFlags = true,
                bootstrap = PostHogBootstrapConfig(featureFlags = mapOf("beta-ui" to true)),
                featureFlagsListenerExecutor = Executor { queued.add(it) },
            )
        http.takeRequest(5, TimeUnit.SECONDS)!!

        val updates = mutableListOf<PostHogFeatureFlagsLoaded>()
        sut.onFeatureFlags { updates.add(it) }
        release.countDown()
        http.takeRequest(5, TimeUnit.SECONDS)!!
        remoteConfigExecutor.submit {}.get(5, TimeUnit.SECONDS)
        generateSequence { queued.poll() }.forEach { it.run() }

        assertEquals(listOf<Map<String, Any>>(mapOf("beta-ui" to "test")), updates.map { it.variants })

        sut.close()
        http.shutdown()
    }

    @Test
    fun `onFeatureFlags delivers bootstrapped flags before a reload an integration starts`() {
        val release = CountDownLatch(1)
        val http = heldFlagsServer(release)
        val defaultProvider = PostHogConfig(PROJECT_TOKEN).remoteConfigProvider
        lateinit var setupExecutor: ExecutorService
        val config =
            PostHogConfig(
                PROJECT_TOKEN,
                http.url("/").toString(),
                remoteConfigProvider = { config, api, executor, properties, loaded, called ->
                    setupExecutor = executor
                    defaultProvider(config, api, executor, properties, loaded, called)
                },
            ).apply {
                storagePrefix = tmpDir.newFolder().absolutePath
                cachePreferences = PostHogMemoryPreferences()
                bootstrap = PostHogBootstrapConfig(featureFlags = mapOf("beta-ui" to true))
                addIntegration(
                    object : PostHogIntegration {
                        override fun install(postHog: PostHogInterface) {
                            postHog.reloadFeatureFlags()
                        }
                    },
                )
            }
        val updates = LinkedBlockingQueue<PostHogFeatureFlagsLoaded>()
        val subscription = PostHog.onFeatureFlags { updates.add(it) }

        try {
            PostHog.setup(config)
            try {
                // The bootstrap listener runs on the same thread, before the held integration request.
                assertEquals("/flags/", http.takeRequest(5, TimeUnit.SECONDS)?.requestUrl?.encodedPath)
                val bootstrap = updates.poll()
                assertEquals(mapOf<String, Any>("beta-ui" to true), bootstrap?.variants)
                assertFalse(bootstrap!!.errorsLoading)
            } finally {
                release.countDown()
                // Drain both the integration reload and setup's config load before closing the server.
                setupExecutor.submit {}.get(5, TimeUnit.SECONDS)
            }

            assertTrue(updates.isNotEmpty())
            updates.forEach { update ->
                assertFalse(update.errorsLoading)
                assertEquals(mapOf<String, Any>("beta-ui" to "test"), update.variants)
            }
        } finally {
            subscription.unsubscribe()
            PostHog.close()
            http.shutdown()
        }
    }

    @Test
    fun `closing from an integration drops the bootstrap delivery and setup's load for listeners`() {
        val http = mockHttp(total = 5, response = MockResponse().setBody("""{"hasFeatureFlags":false}"""))
        val config =
            PostHogConfig(PROJECT_TOKEN, http.url("/").toString()).apply {
                storagePrefix = tmpDir.newFolder().absolutePath
                cachePreferences = PostHogMemoryPreferences()
                bootstrap = PostHogBootstrapConfig(featureFlags = mapOf("beta-ui" to true))
                addIntegration(
                    object : PostHogIntegration {
                        override fun install(postHog: PostHogInterface) {
                            PostHog.close()
                        }
                    },
                )
            }

        try {
            PostHog.setup(config)
            http.takeRequest(5, TimeUnit.SECONDS)

            val updates = LinkedBlockingQueue<PostHogFeatureFlagsLoaded>()
            val subscription = PostHog.onFeatureFlags { updates.add(it) }
            assertNull(updates.poll(500, TimeUnit.MILLISECONDS))
            subscription.unsubscribe()
        } finally {
            PostHog.close()
            http.shutdown()
        }
    }

    @Test
    fun `minimal flag called event strips bootstrap fields even though this SDK sets them`() {
        // fixture returns minimalFlagCalledEvents: true and IAmInactive with has_experiment: false;
        // bootstrap the same key so $feature_flag_bootstrapped_response / $used_bootstrap_value are
        // set on the event (PostHog.kt) before minimization runs
        val flags = File("src/test/resources/json/basic-flags-minimal-flag-called-events.json").readText()
        val http = mockHttp(response = MockResponse().setBody(flags))
        http.enqueue(MockResponse().setBody(""))
        val sut =
            getSut(
                host = http.url("/").toString(),
                bootstrap = PostHogBootstrapConfig(featureFlags = mapOf("IAmInactive" to false)),
            )

        sut.reloadFeatureFlags()
        remoteConfigExecutor.shutdownAndAwaitTermination()
        http.takeRequest() // drop the /flags request

        val value = sut.getFeatureFlag("IAmInactive", sendFeatureFlagEvent = true)
        assertEquals(false, value)

        queueExecutor.shutdownAndAwaitTermination()

        val event = firstFeatureFlagCalled(http)
        // gate is on and has_experiment is false, so the minimal allowlist applies
        assertEquals(false, event.properties?.get("\$feature_flag_has_experiment"))
        // the bootstrap fields are set upstream but are not in the allowlist, so they are stripped
        assertFalse(event.properties!!.containsKey("\$feature_flag_bootstrapped_response"))
        assertFalse(event.properties!!.containsKey("\$used_bootstrap_value"))

        sut.close()
        http.shutdown()
    }

    @Test
    fun `linked flag exposure after a flags response reports bootstrap not used`() {
        val prefs = PostHogMemoryPreferences()
        prefs.setValue(
            com.posthog.internal.PostHogPreferences.SESSION_REPLAY,
            mapOf("endpoint" to "/b/", "linkedFlag" to "4535-funnel-bar-viz"),
        )
        val flags = File("src/test/resources/json/basic-flags-v2-no-errors.json").readText()
        val http = mockHttp(response = MockResponse().setBody(flags))
        http.enqueue(MockResponse().setBody(""))
        val sut =
            getSut(
                host = http.url("/").toString(),
                bootstrap = PostHogBootstrapConfig(featureFlags = mapOf("4535-funnel-bar-viz" to "variant-old")),
                cachePreferences = prefs,
            )

        sut.reloadFeatureFlags()
        remoteConfigExecutor.shutdownAndAwaitTermination()
        http.takeRequest()

        val value = sut.getFeatureFlag("4535-funnel-bar-viz", sendFeatureFlagEvent = true)
        assertEquals(true, value)

        queueExecutor.shutdownAndAwaitTermination()

        val event = firstFeatureFlagCalled(http)
        assertEquals("4535-funnel-bar-viz", event.properties?.get("\$feature_flag"))
        assertEquals(true, event.properties?.get("\$feature_flag_response"))
        assertEquals(4535, (event.properties?.get("\$feature_flag_id") as Number?)?.toInt())
        assertEquals("variant-old", event.properties?.get("\$feature_flag_bootstrapped_response"))
        assertEquals(false, event.properties?.get("\$used_bootstrap_value"))

        sut.close()
        http.shutdown()
    }

    private fun firstEvent(
        http: okhttp3.mockwebserver.MockWebServer,
        event: String,
    ): PostHogEvent {
        val batch = serializer.deserialize<PostHogBatchEvent>(http.takeRequest().body.unGzip().reader())!!
        return batch.batch.first { it.event == event }
    }

    private fun firstFeatureFlagCalled(http: okhttp3.mockwebserver.MockWebServer): PostHogEvent = firstEvent(http, "\$feature_flag_called")
}
