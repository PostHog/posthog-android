package com.posthog

import com.posthog.errortracking.PostHogErrorTrackingAutoCaptureIntegration
import com.posthog.internal.PostHogApiEndpoint
import com.posthog.internal.PostHogBatchEvent
import com.posthog.internal.PostHogContext
import com.posthog.internal.PostHogDateProvider
import com.posthog.internal.PostHogDeviceDateProvider
import com.posthog.internal.PostHogMemoryPreferences
import com.posthog.internal.PostHogNetworkStatus
import com.posthog.internal.PostHogPreferences
import com.posthog.internal.PostHogPreferences.Companion.ANONYMOUS_ID
import com.posthog.internal.PostHogPreferences.Companion.CAPTURE_PERFORMANCE
import com.posthog.internal.PostHogPreferences.Companion.DEVICE_ID
import com.posthog.internal.PostHogPreferences.Companion.DISTINCT_ID
import com.posthog.internal.PostHogPreferences.Companion.ERROR_TRACKING
import com.posthog.internal.PostHogPreferences.Companion.FEATURE_FLAGS
import com.posthog.internal.PostHogPreferences.Companion.GROUPS
import com.posthog.internal.PostHogPreferences.Companion.GROUP_PROPERTIES_FOR_FLAGS
import com.posthog.internal.PostHogPreferences.Companion.IS_IDENTIFIED
import com.posthog.internal.PostHogPreferences.Companion.OPT_OUT
import com.posthog.internal.PostHogPreferences.Companion.PERSON_PROCESSING
import com.posthog.internal.PostHogPreferences.Companion.PERSON_PROPERTIES_FOR_FLAGS
import com.posthog.internal.PostHogPreferences.Companion.PUSH_OPENED_MESSAGE_IDS
import com.posthog.internal.PostHogPreferences.Companion.PUSH_SUBSCRIPTION_REJECTED
import com.posthog.internal.PostHogPreferences.Companion.SESSION_REPLAY
import com.posthog.internal.PostHogPreferences.Companion.SURVEYS
import com.posthog.internal.PostHogPrintLogger
import com.posthog.internal.PostHogPushSubscriptionReceiver
import com.posthog.internal.PostHogQueueInterface
import com.posthog.internal.PostHogSendCachedEventsIntegration
import com.posthog.internal.PostHogSerializer
import com.posthog.internal.PostHogSessionManager
import com.posthog.internal.PostHogThreadFactory
import com.posthog.internal.errortracking.PostHogThrowable
import com.posthog.internal.errortracking.UncaughtExceptionHandlerAdapter
import com.posthog.internal.replay.PostHogReplayCrashIntegration
import com.posthog.internal.replay.PostHogSessionReplayHandler
import com.posthog.internal.surveys.PostHogSurveysHandler
import com.posthog.surveys.Survey
import com.posthog.vendor.uuid.TimeBasedEpochGenerator
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.collections.get
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private const val SDK_EVENT = "\$sdk_event"

internal class PostHogTest {
    @get:Rule
    val tmpDir = TemporaryFolder()

    @get:Rule
    val httpServers = TestHttpServers()

    private fun mockHttp(
        total: Int = 1,
        response: MockResponse = MockResponse().setBody(""),
    ) = httpServers.mockHttp(total, response)

    private val clients = mutableListOf<PostHogInterface>()
    private val queueExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestQueue"))
    private val replayQueueExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestReplayQueue"))
    private val remoteConfigExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestRemoteConfig"))
    private val cachedEventsExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestCachedEvents"))
    private val serializer = PostHogSerializer(PostHogConfig(PROJECT_TOKEN))
    private lateinit var config: PostHogConfig

    private val file = File("src/test/resources/json/flags-v1/basic-flags-no-errors.json")
    private val responseFlagsApi = file.readText()

    @Suppress("DEPRECATION")
    private fun getThreadId(thread: Thread): Long = thread.id

    @Suppress("DEPRECATION")
    fun getSut(
        host: String,
        flushAt: Int = 1,
        storagePrefix: String = tmpDir.newFolder().absolutePath,
        optOut: Boolean = false,
        persistOptOut: Boolean = true,
        preloadFeatureFlags: Boolean = true,
        // setup always requests /config; skip it when the test doesn't preload flags
        reloadFeatureFlags: Boolean = preloadFeatureFlags,
        sendFeatureFlagEvent: Boolean = true,
        reuseAnonymousId: Boolean = false,
        integration: PostHogIntegration? = null,
        surveys: Boolean = false,
        cachePreferences: PostHogPreferences? = PostHogMemoryPreferences(),
        beforeSend: PostHogBeforeSend? = null,
        evaluationContexts: List<String>? = null,
        context: PostHogContext? = null,
        personProfiles: PersonProfiles = PersonProfiles.IDENTIFIED_ONLY,
        exceptionStepsEnabled: Boolean = true,
        exceptionStepsMaxBytes: Int = 32768,
        sessionReplay: Boolean = false,
        errorTrackingAutoCapture: Boolean = false,
        disableGeoIp: Boolean = false,
        queueProvider: ((PostHogApiEndpoint) -> PostHogQueueInterface<PostHogEvent>)? = null,
    ): PostHogInterface {
        config =
            (
                if (queueProvider != null) {
                    PostHogConfig(PROJECT_TOKEN, host, queueProvider = { _, _, endpoint, _, _ -> queueProvider(endpoint) })
                } else {
                    PostHogConfig(PROJECT_TOKEN, host)
                }
            ).apply {
                // for testing
                this.flushAt = flushAt
                this.storagePrefix = File(storagePrefix, "events").absolutePath
                this.replayStoragePrefix = File(storagePrefix, "snapshots").absolutePath
                this.optOut = optOut
                this.persistOptOut = persistOptOut
                this.preloadFeatureFlags = preloadFeatureFlags
                if (integration != null) {
                    addIntegration(integration)
                }
                this.sendFeatureFlagEvent = sendFeatureFlagEvent
                this.reuseAnonymousId = reuseAnonymousId
                this.cachePreferences = cachePreferences
                this.evaluationContexts = evaluationContexts
                this.surveys = surveys
                if (beforeSend != null) {
                    addBeforeSend(beforeSend)
                }
                this.errorTrackingConfig.inAppIncludes.add("com.posthog")
                this.errorTrackingConfig.exceptionSteps.enabled = exceptionStepsEnabled
                this.errorTrackingConfig.exceptionSteps.maxBytes = exceptionStepsMaxBytes
                this.context = context
                this.personProfiles = personProfiles
                this.sessionReplay = sessionReplay
                this.errorTrackingConfig.autoCapture = errorTrackingAutoCapture
                this.disableGeoIp = disableGeoIp
            }
        return PostHog.withInternal(
            config,
            queueExecutor,
            replayQueueExecutor,
            remoteConfigExecutor,
            cachedEventsExecutor,
            reloadFeatureFlags,
        ).also { clients.add(it) }
    }

    @AfterTest
    fun `set down`() {
        clients.forEach { it.close() }
        listOf(queueExecutor, replayQueueExecutor, remoteConfigExecutor, cachedEventsExecutor).forEach {
            it.shutdownAndAwaitTermination()
        }
        pushOpenHttp?.shutdown()
        tmpDir.root.deleteRecursively()
    }

    @Test
    fun `GeoIP is enabled by default and caller markers are preserved`() {
        val http = mockHttp()
        val sut = getSut(http.url("/").toString(), flushAt = 20, preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.capture(EVENT)
        sut.capture(EVENT, properties = mapOf("\$geoip_disable" to true))
        sut.flush()
        queueExecutor.shutdownAndAwaitTermination()

        val batch = serializer.deserialize<PostHogBatchEvent>(http.takeRequest().body.unGzip().reader())
        assertEquals(2, batch.batch.size)
        assertFalse(batch.batch[0].properties!!.containsKey("\$geoip_disable"))
        assertEquals(true, batch.batch[1].properties!!["\$geoip_disable"])
    }

    @Test
    fun `disableGeoIp marks all analytics events without changing person or group properties`() {
        val http = mockHttp()
        val sut =
            getSut(
                http.url("/").toString(),
                flushAt = 20,
                preloadFeatureFlags = false,
                reloadFeatureFlags = false,
                disableGeoIp = true,
            )

        sut.capture(EVENT, properties = mapOf("\$geoip_disable" to false))
        sut.identify("identified-user", userProperties = userProps, userPropertiesSetOnce = userPropsOnce)
        sut.alias("alias-user")
        sut.group("organization", "acme", groupProperties = mapOf("plan" to "paid"))
        sut.screen("Home")
        sut.flush()
        queueExecutor.shutdownAndAwaitTermination()

        val batch = serializer.deserialize<PostHogBatchEvent>(http.takeRequest().body.unGzip().reader())
        assertEquals(setOf(EVENT, "\$identify", "\$create_alias", "\$groupidentify", "\$screen"), batch.batch.map { it.event }.toSet())
        batch.batch.forEach { event ->
            assertEquals(true, event.properties!!["\$geoip_disable"], event.event)
            listOf("\$set", "\$set_once", "\$group_set").forEach { key ->
                val nested = event.properties!![key] as? Map<*, *>
                assertFalse(nested?.containsKey("\$geoip_disable") == true)
            }
        }
        val identify = batch.batch.single { it.event == "\$identify" }
        assertEquals(userProps, identify.properties!!["\$set"])
        assertEquals(userPropsOnce, identify.properties!!["\$set_once"])
        val group = batch.batch.single { it.event == "\$groupidentify" }
        assertEquals(mapOf("plan" to "paid"), group.properties!!["\$group_set"])
    }

    @Test
    fun `beforeSend can inspect and override the GeoIP marker`() {
        val http = mockHttp()
        var observedMarker: Any? = null
        val sut =
            getSut(
                http.url("/").toString(),
                preloadFeatureFlags = false,
                reloadFeatureFlags = false,
                disableGeoIp = true,
                beforeSend = { event ->
                    observedMarker = event.properties?.get("\$geoip_disable")
                    event.properties?.put("\$geoip_disable", false)
                    event
                },
            )

        sut.capture(EVENT)
        queueExecutor.shutdownAndAwaitTermination()

        val batch = serializer.deserialize<PostHogBatchEvent>(http.takeRequest().body.unGzip().reader())
        assertEquals(true, observedMarker)
        assertEquals(false, batch.batch.single().properties!!["\$geoip_disable"])
    }

    @Test
    fun `disableGeoIp does not add a marker to replay snapshots`() {
        val http = mockHttp()
        val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, disableGeoIp = true)

        sut.capture("\$snapshot", properties = props)
        replayQueueExecutor.shutdownAndAwaitTermination()

        val events = serializer.deserialize<List<PostHogEvent>>(http.takeRequest().body.unGzip().reader())
        assertEquals("\$snapshot", events.single().event)
        assertFalse(events.single().properties!!.containsKey("\$geoip_disable"))
    }

    @Test
    fun `flags requests respect disableGeoIp`() {
        for (disabled in listOf(false, true)) {
            val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
            val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, disableGeoIp = disabled)
            val loaded = CountDownLatch(1)

            sut.reloadFeatureFlags { loaded.countDown() }
            assertTrue(loaded.await(10, TimeUnit.SECONDS))

            val request = http.takeRequest()
            assertEquals("/flags/?v=2", request.path)
            val body = serializer.deserialize<Map<String, Any>>(request.body.unGzip().reader())
            assertEquals(disabled, body["geoip_disable"])
            sut.close()
        }
    }

    @Test
    fun `minimal feature flag called events retain the GeoIP marker`() {
        val response = File("src/test/resources/json/basic-flags-minimal-flag-called-events.json").readText()
        val http = mockHttp(response = MockResponse().setBody(response))
        http.enqueue(MockResponse())
        val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, disableGeoIp = true)

        sut.reloadFeatureFlags()
        remoteConfigExecutor.shutdownAndAwaitTermination()
        http.takeRequest()

        assertFalse(sut.getFeatureFlag("IAmInactive") as Boolean)
        queueExecutor.shutdownAndAwaitTermination()

        val batch = serializer.deserialize<PostHogBatchEvent>(http.takeRequest().body.unGzip().reader())
        val event = batch.batch.single()
        assertEquals("\$feature_flag_called", event.event)
        assertEquals(true, event.properties!!["\$geoip_disable"])
        assertFalse(event.properties!!.containsKey("\$active_feature_flags"))
    }

    @Test
    fun `optOut is disabled by default`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString())

        assertFalse(sut.isOptOut())

        sut.close()
    }

    @Test
    fun `optOut is enabled if given`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), optOut = true)

        assertTrue(sut.isOptOut())

        sut.close()
    }

    private fun storedOptOut(value: Boolean) = PostHogMemoryPreferences().apply { setValue(OPT_OUT, value) }

    @Test
    fun `a stored optIn outranks an opted-out config`() {
        val sut = getSut(mockHttp().url("/").toString(), optOut = true, cachePreferences = storedOptOut(false))

        assertFalse(sut.isOptOut())

        sut.close()
    }

    @Test
    fun `optOut is stored`() {
        val preferences = PostHogMemoryPreferences()
        val sut = getSut(mockHttp().url("/").toString(), cachePreferences = preferences)

        sut.optOut()

        assertEquals(true, preferences.getValue(OPT_OUT))

        sut.close()
    }

    @Test
    fun `the config outranks a stored optIn when persistOptOut is false`() {
        val sut =
            getSut(
                mockHttp().url("/").toString(),
                optOut = true,
                persistOptOut = false,
                cachePreferences = storedOptOut(false),
            )

        assertTrue(sut.isOptOut())

        sut.close()
    }

    @Test
    fun `the config outranks a stored optOut when persistOptOut is false`() {
        val sut =
            getSut(
                mockHttp().url("/").toString(),
                persistOptOut = false,
                cachePreferences = storedOptOut(true),
            )

        assertFalse(sut.isOptOut())

        sut.close()
    }

    @Test
    fun `optOut is not stored when persistOptOut is false`() {
        val preferences = PostHogMemoryPreferences()
        val sut = getSut(mockHttp().url("/").toString(), persistOptOut = false, cachePreferences = preferences)

        sut.optOut()

        assertTrue(sut.isOptOut())
        assertNull(preferences.getValue(OPT_OUT))

        sut.close()
    }

    @Test
    fun `optIn is not stored when persistOptOut is false`() {
        val preferences = PostHogMemoryPreferences()
        val sut =
            getSut(
                mockHttp().url("/").toString(),
                optOut = true,
                persistOptOut = false,
                cachePreferences = preferences,
            )

        sut.optIn()

        assertFalse(sut.isOptOut())
        assertNull(preferences.getValue(OPT_OUT))

        sut.close()
    }

    @Test
    fun `setup no-ops for empty trimmed api key`() {
        val config = PostHogConfig(" \n\t ", "https://api.posthog.com")
        val logger = TestLogger()
        config.logger = logger
        val sut =
            PostHog.withInternal(
                config,
                queueExecutor,
                replayQueueExecutor,
                remoteConfigExecutor,
                cachedEventsExecutor,
                reloadFeatureFlags = true,
            )

        assertTrue(sut.isOptOut())
        assertTrue(logger.warnings.any { it.contains("PostHog SDK is disabled because the project token is required") })

        sut.close()
    }

    @Test
    fun `setup no-ops for a personal API key`() {
        val config = PostHogConfig("phx_personal", "https://api.posthog.com")
        val logger = TestLogger()
        config.logger = logger
        val sut =
            PostHog.withInternal(
                config,
                queueExecutor,
                replayQueueExecutor,
                remoteConfigExecutor,
                cachedEventsExecutor,
                reloadFeatureFlags = true,
            )

        assertTrue(sut.isOptOut())
        assertTrue(logger.warnings.any { it.contains("PostHog SDK is disabled because the project token is a personal API key") })

        sut.close()
    }

    @Test
    fun `setup adds integration by default`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString())

        assertTrue(config.integrations.first() is PostHogSendCachedEventsIntegration)

        sut.close()
    }

    @Test
    fun `install integrations`() {
        val http = mockHttp()
        val url = http.url("/")

        val integration = FakePostHogIntegration()

        val sut = getSut(url.toString(), integration = integration)

        assertTrue(integration.installed)

        sut.close()
    }

    @Test
    fun `uninstall integrations`() {
        val http = mockHttp()
        val url = http.url("/")

        val integration = FakePostHogIntegration()

        val sut = getSut(url.toString(), integration = integration)

        sut.close()

        assertFalse(integration.installed)
    }

    @Test
    fun `successful remote config routes integrations to onRemoteConfig`() {
        val integration = FakePostHogIntegration()
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        val url = http.url("/")

        val sut = getSut(url.toString(), integration = integration)

        remoteConfigExecutor.shutdownAndAwaitTermination()

        assertEquals(1, integration.remoteConfigCount)
        assertEquals(0, integration.remoteConfigFailedCount)

        sut.close()
    }

    private fun heldFlagsResponse(release: CountDownLatch): MockWebServer {
        val http = httpServers.create()
        http.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    release.await()
                    return MockResponse().setBody(responseFlagsApi)
                }
            }
        http.start()
        return http
    }

    @Test
    fun `remote config reply that arrives after close does not reach integrations`() {
        val integration = FakePostHogIntegration()
        val release = CountDownLatch(1)
        val http = heldFlagsResponse(release)

        val sut = getSut(http.url("/").toString(), integration = integration)
        // the loader is now blocked on the held response
        http.takeRequest()

        sut.close()
        release.countDown()
        remoteConfigExecutor.shutdownAndAwaitTermination()

        assertEquals(0, integration.remoteConfigCount)
        assertEquals(0, integration.remoteConfigFailedCount)
    }

    @Test
    fun `remote config reply from a closed setup does not reach integrations after re-setup`() {
        val integrationA = FakePostHogIntegration()
        val integrationB = FakePostHogIntegration()
        val release = CountDownLatch(1)
        val http = heldFlagsResponse(release)

        val sut = getSut(http.url("/").toString(), integration = integrationA)
        // the loader of the first setup is now blocked on the held response
        http.takeRequest()

        sut.close()
        val configB =
            PostHogConfig(PROJECT_TOKEN, http.url("/").toString()).apply {
                storagePrefix = tmpDir.newFolder().absolutePath
                preloadFeatureFlags = false
                cachePreferences = PostHogMemoryPreferences()
                addIntegration(integrationB)
            }
        sut.setup(configB)

        release.countDown()
        remoteConfigExecutor.shutdownAndAwaitTermination()

        assertEquals(0, integrationA.remoteConfigCount)
        assertEquals(0, integrationA.remoteConfigFailedCount)
        // the second setup's own reply, and nothing from the first
        assertEquals(1, integrationB.remoteConfigCount)
        assertEquals(0, integrationB.remoteConfigFailedCount)

        sut.close()
    }

    @Test
    fun `remote config reply from a closed setup does not reach integrations when the config is reused`() {
        val integration = FakePostHogIntegration()
        val release = CountDownLatch(1)
        val http = heldFlagsResponse(release)

        val sut = getSut(http.url("/").toString(), integration = integration)
        http.takeRequest()

        sut.close()
        sut.setup(config)

        release.countDown()
        remoteConfigExecutor.shutdownAndAwaitTermination()

        // only the second setup's own reply
        assertEquals(1, integration.remoteConfigCount)
        assertEquals(0, integration.remoteConfigFailedCount)

        sut.close()
    }

    @Test
    fun `remote config reply that arrives while open reaches integrations`() {
        val integration = FakePostHogIntegration()
        val release = CountDownLatch(1)
        val http = heldFlagsResponse(release)

        val sut = getSut(http.url("/").toString(), integration = integration)
        http.takeRequest()

        release.countDown()
        remoteConfigExecutor.shutdownAndAwaitTermination()

        assertEquals(1, integration.remoteConfigCount)
        assertEquals(0, integration.remoteConfigFailedCount)

        sut.close()
    }

    @Test
    fun `failed remote config routes integrations to onRemoteConfig loaded false`() {
        val integration = FakePostHogIntegration()
        // Empty body -> the flags response deserializes to null -> terminal-failure branch, so the
        // gate stays unfetched and the dispatch must route to onRemoteConfig(loaded=false).
        val http = mockHttp(response = MockResponse().setBody(""))
        val url = http.url("/")

        val sut = getSut(url.toString(), integration = integration)

        remoteConfigExecutor.shutdownAndAwaitTermination()

        assertEquals(1, integration.remoteConfigFailedCount)
        assertEquals(0, integration.remoteConfigCount)

        sut.close()
    }

    @Test
    fun `setup sets in memory cached preferences if not given`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, cachePreferences = null)

        assertTrue(config.cachePreferences is PostHogMemoryPreferences)

        sut.close()
    }

    @Test
    fun `reload feature flags and call the callback`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        var reloaded = false

        sut.reloadFeatureFlags {
            reloaded = true
        }

        remoteConfigExecutor.shutdownAndAwaitTermination()

        assertTrue(reloaded)

        sut.close()
    }

    @Test
    fun `preload remote config if enabled`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = true)

        remoteConfigExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        assertEquals(1, http.requestCount)
        assertEquals("/array/${PROJECT_TOKEN}/config", request.path)

        sut.close()
    }

    @Test
    fun `preload remote config and flags if enabled`() {
        val file = File("src/test/resources/json/basic-remote-config.json")
        val responseText = file.readText()

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseText),
            )
        http.enqueue(
            MockResponse()
                .setBody(responseFlagsApi),
        )
        val url = http.url("/")

        val sut = getSut(url.toString())

        remoteConfigExecutor.shutdownAndAwaitTermination()

        val remoteConfigRequest = http.takeRequest()

        assertEquals(2, http.requestCount)
        assertEquals("/array/${PROJECT_TOKEN}/config", remoteConfigRequest.path)

        val flagsApiRequest = http.takeRequest()
        assertEquals("/flags/?v=2", flagsApiRequest.path)

        sut.close()
    }

    @Test
    fun `preload remote config but no flags`() {
        val file = File("src/test/resources/json/basic-remote-config-no-flags.json")
        val responseText = file.readText()

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseText),
            )
        http.enqueue(
            MockResponse()
                .setBody(responseFlagsApi),
        )
        val url = http.url("/")

        val sut = getSut(url.toString())

        remoteConfigExecutor.shutdownAndAwaitTermination()

        val remoteConfigRequest = http.takeRequest()

        assertEquals(1, http.requestCount)
        assertEquals("/array/${PROJECT_TOKEN}/config", remoteConfigRequest.path)

        sut.close()
    }

    @Test
    fun `isFeatureEnabled returns value after reloaded`() {
        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.reloadFeatureFlags()

        remoteConfigExecutor.shutdownAndAwaitTermination()

        assertTrue(sut.isFeatureEnabled("4535-funnel-bar-viz"))

        sut.close()
    }

    @Test
    fun `getFeatureFlag returns the value after reloaded`() {
        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.reloadFeatureFlags()

        remoteConfigExecutor.shutdownAndAwaitTermination()

        assertTrue(sut.getFeatureFlag("4535-funnel-bar-viz") as Boolean)

        sut.close()
    }

    @Test
    fun `getFeatureFlag captures feature flag event if enabled`() {
        val file = File("src/test/resources/json/basic-flags-with-non-active-flags.json")
        val responseFlagsApi = file.readText()

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        http.enqueue(
            MockResponse()
                .setBody(""),
        )
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.reloadFeatureFlags()

        remoteConfigExecutor.shutdownAndAwaitTermination()

        // remove from the http queue
        http.takeRequest()

        assertTrue(sut.getFeatureFlag("4535-funnel-bar-viz") as Boolean)
        assertFalse(sut.getFeatureFlag("IAmInactive") as Boolean)
        assertEquals("SplashV2", sut.getFeatureFlag("splashScreenName") as String)

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals("\$feature_flag_called", theEvent.event)
        assertNotNull(theEvent.distinctId)
        assertNotNull(theEvent.timestamp)
        assertNotNull(theEvent.uuid)

        assertEquals(true, theEvent.properties!!["\$feature/4535-funnel-bar-viz"])
        assertEquals(false, theEvent.properties!!["\$feature/IAmInactive"])
        assertEquals("SplashV2", theEvent.properties!!["\$feature/splashScreenName"])
        assertEquals("171d83c3-4ac2-4bff-961d-efe3a0c3539c", theEvent.properties!!["\$feature_flag_request_id"])
        assertEquals(4535, theEvent.properties!!["\$feature_flag_id"])
        assertEquals(2, theEvent.properties!!["\$feature_flag_version"])
        assertEquals("Matched condition set 3", theEvent.properties!!["\$feature_flag_reason"])
        assertEquals(true, theEvent.properties!!["\$feature_flag_has_experiment"])

        @Suppress("UNCHECKED_CAST")
        val theFlags = theEvent.properties!!["\$active_feature_flags"] as List<String>
        assertTrue(theFlags.contains("4535-funnel-bar-viz"))
        assertTrue(theFlags.contains("splashScreenName"))
        assertFalse(theFlags.contains("IAmInactive"))

        assertEquals("4535-funnel-bar-viz", theEvent.properties!!["\$feature_flag"])
        assertEquals(true, theEvent.properties!!["\$feature_flag_response"])

        sut.close()
    }

    @Test
    fun `captured events leave a flag with an empty variant out of active_feature_flags`() {
        val flags =
            File("src/test/resources/json/basic-flags-with-non-active-flags.json").readText()
                .replace("\"variant\": \"SplashV2\"", "\"variant\": \"\"")
        val http = mockHttp(response = MockResponse().setBody(flags))
        http.enqueue(MockResponse().setBody(""))
        val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false)

        sut.reloadFeatureFlags()
        remoteConfigExecutor.shutdownAndAwaitTermination()
        http.takeRequest()

        sut.capture(EVENT, DISTINCT_ID)
        queueExecutor.shutdownAndAwaitTermination()

        val batch = serializer.deserialize<PostHogBatchEvent>(http.takeRequest().body.unGzip().reader())
        val properties = batch.batch.first().properties!!
        assertEquals("", properties["\$feature/splashScreenName"])
        assertEquals(listOf("4535-funnel-bar-viz"), properties["\$active_feature_flags"])

        sut.close()
    }

    @Test
    fun `feature flag called event reports has_experiment from flag metadata`() {
        val file = File("src/test/resources/json/basic-flags-with-non-active-flags.json")
        val responseFlagsApi = file.readText()

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        http.enqueue(
            MockResponse()
                .setBody(""),
        )
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, flushAt = 3)

        sut.reloadFeatureFlags()

        remoteConfigExecutor.shutdownAndAwaitTermination()

        // remove from the http queue
        http.takeRequest()

        // has_experiment: true in the flag metadata
        sut.getFeatureFlag("4535-funnel-bar-viz")
        // has_experiment: false in the flag metadata
        sut.getFeatureFlag("IAmInactive")
        // has_experiment absent from the flag metadata
        sut.getFeatureFlag("splashScreenName")

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val eventsByFlag = batch.batch.associateBy { it.properties!!["\$feature_flag"] }
        assertEquals(true, eventsByFlag["4535-funnel-bar-viz"]!!.properties!!["\$feature_flag_has_experiment"])
        assertEquals(false, eventsByFlag["IAmInactive"]!!.properties!!["\$feature_flag_has_experiment"])
        // the property is omitted when the server did not report has_experiment
        assertFalse(eventsByFlag["splashScreenName"]!!.properties!!.containsKey("\$feature_flag_has_experiment"))

        sut.close()
    }

    @Test
    fun `feature flag called event is minimal when gated and the flag has no experiment`() {
        val file = File("src/test/resources/json/basic-flags-minimal-flag-called-events.json")
        val responseFlagsApi = file.readText()

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        http.enqueue(
            MockResponse()
                .setBody(""),
        )
        val url = http.url("/")

        val myPrefs = PostHogMemoryPreferences()
        myPrefs.setValue(GROUPS, groups)
        val sut =
            getSut(
                url.toString(),
                preloadFeatureFlags = false,
                cachePreferences = myPrefs,
                context = TestPostHogContext(),
            )

        // a registered super property must be stripped from the minimal event
        sut.register("myCustomProp", "value")

        sut.reloadFeatureFlags()

        remoteConfigExecutor.shutdownAndAwaitTermination()

        // remove from the http queue
        http.takeRequest()

        // has_experiment: false in the flag metadata
        assertFalse(sut.getFeatureFlag("IAmInactive") as Boolean)

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals("\$feature_flag_called", theEvent.event)
        assertNotNull(theEvent.distinctId)
        assertNotNull(theEvent.timestamp)
        assertNotNull(theEvent.uuid)

        // strict allowlist: everything else (super props, context envelope, $feature/<key>
        // enumeration, $active_feature_flags, $is_identified, ...) is stripped
        val expectedKeys =
            setOf(
                "\$feature_flag",
                "\$feature_flag_response",
                "\$feature_flag_has_experiment",
                "\$feature_flag_id",
                "\$feature_flag_version",
                "\$feature_flag_reason",
                "\$feature_flag_request_id",
                "\$groups",
                "\$lib",
                "\$lib_version",
                "\$os_name",
                "\$os_version",
                "\$device_type",
                "\$app_version",
            )
        assertEquals(expectedKeys, theEvent.properties!!.keys)
        assertFalse(theEvent.properties!!.containsKey("\$recording_status"))
        assertEquals(false, theEvent.options?.get("process_person_profile"))

        assertEquals("IAmInactive", theEvent.properties!!["\$feature_flag"])
        assertEquals(false, theEvent.properties!!["\$feature_flag_response"])
        assertEquals(false, theEvent.properties!!["\$feature_flag_has_experiment"])
        assertEquals(2, theEvent.properties!!["\$feature_flag_id"])
        assertEquals(2, theEvent.properties!!["\$feature_flag_version"])
        assertEquals("No matching condition set", theEvent.properties!!["\$feature_flag_reason"])
        assertEquals("171d83c3-4ac2-4bff-961d-efe3a0c3539c", theEvent.properties!!["\$feature_flag_request_id"])

        sut.close()
    }

    @Test
    fun `minimal feature flag called event keeps registered session attribution properties`() {
        val file = File("src/test/resources/json/basic-flags-minimal-flag-called-events.json")
        val responseFlagsApi = file.readText()

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        http.enqueue(
            MockResponse()
                .setBody(""),
        )
        val url = http.url("/")

        val sut =
            getSut(
                url.toString(),
                preloadFeatureFlags = false,
                context = TestPostHogContext(),
            )

        // posthog-js MINIMAL_FLAG_CALLED_EVENT_CAMPAIGN_PROPERTIES plus $referring_domain
        val attributionKeys =
            listOf(
                "\$referring_domain",
                "utm_source",
                "utm_medium",
                "utm_campaign",
                "utm_content",
                "utm_term",
                "gad_source",
                "mc_cid",
                "gclid",
                "gclsrc",
                "dclid",
                "gbraid",
                "wbraid",
                "fbclid",
                "msclkid",
                "twclid",
                "li_fat_id",
                "igshid",
                "ttclid",
                "rdt_cid",
                "epik",
                "qclid",
                "sccid",
                "oppref",
                "bfcid",
                "irclid",
                "_kx",
            )
        attributionKeys.forEach { sut.register(it, "value-$it") }
        sut.register("\$referrer", "https://example.com/full/path")

        sut.reloadFeatureFlags()

        remoteConfigExecutor.shutdownAndAwaitTermination()

        // remove from the http queue
        http.takeRequest()

        assertFalse(sut.getFeatureFlag("IAmInactive") as Boolean)

        queueExecutor.shutdownAndAwaitTermination()

        val properties = firstBatchEvent(http).properties!!
        attributionKeys.forEach { assertEquals("value-$it", properties[it], "missing $it") }
        assertFalse(properties.containsKey("\$referrer"))

        sut.close()
    }

    @Test
    fun `minimal feature flag called event keeps the ingestion inputs the context attaches`() {
        val file = File("src/test/resources/json/basic-flags-minimal-flag-called-events.json")
        val responseFlagsApi = file.readText()

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        http.enqueue(
            MockResponse()
                .setBody(""),
        )
        val url = http.url("/")

        val context =
            object : PostHogContext {
                override fun getStaticContext(): Map<String, Any> = emptyMap()

                override fun getDynamicContext(): Map<String, Any> =
                    mapOf(
                        "\$raw_user_agent" to "Dalvik/2.1.0 (Linux; U; Android 14)",
                        "\$timezone" to "Europe/London",
                        "\$host" to "app.example.com",
                        "\$cookieless_extra" to "extra",
                        "\$user_agent" to "Dalvik/2.1.0 (Linux; U; Android 14)",
                        "\$locale" to "en-GB",
                    )

                override fun getSdkInfo(): Map<String, Any> = emptyMap()
            }
        val sut =
            getSut(
                url.toString(),
                preloadFeatureFlags = false,
                context = context,
            )

        sut.reloadFeatureFlags()

        remoteConfigExecutor.shutdownAndAwaitTermination()

        // remove from the http queue
        http.takeRequest()

        assertFalse(sut.getFeatureFlag("IAmInactive") as Boolean)

        queueExecutor.shutdownAndAwaitTermination()

        val properties = firstBatchEvent(http).properties!!
        assertEquals("Dalvik/2.1.0 (Linux; U; Android 14)", properties["\$raw_user_agent"])
        assertEquals("Europe/London", properties["\$timezone"])
        assertEquals("app.example.com", properties["\$host"])
        assertEquals("extra", properties["\$cookieless_extra"])
        assertFalse(properties.containsKey("\$user_agent"))
        assertFalse(properties.containsKey("\$locale"))

        sut.close()
    }

    @Test
    fun `minimal feature flag called event keeps the session device properties and current url`() {
        val file = File("src/test/resources/json/basic-flags-minimal-flag-called-events.json")
        val responseFlagsApi = file.readText()

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        http.enqueue(
            MockResponse()
                .setBody(""),
        )
        val url = http.url("/")

        val sessionProperties =
            mapOf<String, Any>(
                "\$browser" to "Chrome",
                "\$browser_version" to "120",
                "\$os" to "Android",
                "\$viewport_width" to 412,
                "\$viewport_height" to 915,
                "\$current_url" to "https://app.example.com/pricing",
            )
        val context =
            object : PostHogContext {
                override fun getStaticContext(): Map<String, Any> = emptyMap()

                override fun getDynamicContext(): Map<String, Any> = sessionProperties

                override fun getSdkInfo(): Map<String, Any> = emptyMap()
            }
        val sut =
            getSut(
                url.toString(),
                preloadFeatureFlags = false,
                context = context,
            )

        sut.reloadFeatureFlags()

        remoteConfigExecutor.shutdownAndAwaitTermination()

        // remove from the http queue
        http.takeRequest()

        assertFalse(sut.getFeatureFlag("IAmInactive") as Boolean)

        queueExecutor.shutdownAndAwaitTermination()

        val properties = firstBatchEvent(http).properties!!
        sessionProperties.forEach { (key, value) -> assertEquals(value, properties[key], "missing $key") }

        sut.close()
    }

    @Test
    fun `minimal feature flag called event keeps the registered legacy option properties`() {
        val file = File("src/test/resources/json/basic-flags-minimal-flag-called-events.json")
        val responseFlagsApi = file.readText()

        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        http.enqueue(MockResponse().setBody(""))
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, context = TestPostHogContext())

        // registered as super properties, so the send can still hoist them into options
        sut.register("\$cookieless_mode", true)
        sut.register("\$ignore_sent_at", true)
        sut.register("\$product_tour_id", "tour")
        sut.register("myCustomProp", "value")

        sut.reloadFeatureFlags()
        remoteConfigExecutor.shutdownAndAwaitTermination()
        http.takeRequest()

        assertFalse(sut.getFeatureFlag("IAmInactive") as Boolean)
        queueExecutor.shutdownAndAwaitTermination()

        val batch = serializer.deserialize<PostHogBatchEvent>(http.takeRequest().body.unGzip().reader())
        val event = batch.batch.first()
        // the send hoists the kept legacy properties into their options
        val options = event.options!!
        assertEquals(true, options["cookieless_mode"])
        assertEquals(true, options["disable_skew_correction"])
        assertEquals("tour", options["product_tour_id"])
        val props = event.properties!!
        assertFalse(props.containsKey("\$cookieless_mode"))
        assertFalse(props.containsKey("myCustomProp"))

        sut.close()
    }

    @Test
    fun `feature flag called event keeps the full shape when gated and the flag has an experiment`() {
        val file = File("src/test/resources/json/basic-flags-minimal-flag-called-events.json")
        val responseFlagsApi = file.readText()

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        http.enqueue(
            MockResponse()
                .setBody(""),
        )
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.reloadFeatureFlags()

        remoteConfigExecutor.shutdownAndAwaitTermination()

        // remove from the http queue
        http.takeRequest()

        // has_experiment: true in the flag metadata, so the full envelope is kept
        assertTrue(sut.getFeatureFlag("4535-funnel-bar-viz") as Boolean)

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals("\$feature_flag_called", theEvent.event)
        assertEquals(true, theEvent.properties!!["\$feature_flag_has_experiment"])
        assertEquals(true, theEvent.properties!!["\$feature/4535-funnel-bar-viz"])
        assertTrue(theEvent.properties!!.containsKey("\$active_feature_flags"))
        assertEquals("disabled", theEvent.properties!!["\$recording_status"])
        assertFalse(theEvent.properties!!.containsKey("\$sdk_debug_session_start"))
        assertFalse(theEvent.properties!!.containsKey("\$sdk_debug_pending_queue_size"))

        sut.close()
    }

    @Test
    fun `feature flag called event keeps the full shape when gated and has_experiment is absent`() {
        val file = File("src/test/resources/json/basic-flags-minimal-flag-called-events.json")
        val responseFlagsApi = file.readText()

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        http.enqueue(
            MockResponse()
                .setBody(""),
        )
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.reloadFeatureFlags()

        remoteConfigExecutor.shutdownAndAwaitTermination()

        // remove from the http queue
        http.takeRequest()

        // has_experiment is absent from the flag metadata, so the full envelope is kept
        assertEquals("SplashV2", sut.getFeatureFlag("splashScreenName") as String)

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals("\$feature_flag_called", theEvent.event)
        assertFalse(theEvent.properties!!.containsKey("\$feature_flag_has_experiment"))
        assertEquals("SplashV2", theEvent.properties!!["\$feature/splashScreenName"])
        assertTrue(theEvent.properties!!.containsKey("\$active_feature_flags"))

        sut.close()
    }

    @Test
    fun `feature flag called event keeps the full shape when the server does not send the gate`() {
        val file = File("src/test/resources/json/basic-flags-with-non-active-flags.json")
        val responseFlagsApi = file.readText()

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        http.enqueue(
            MockResponse()
                .setBody(""),
        )
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.reloadFeatureFlags()

        remoteConfigExecutor.shutdownAndAwaitTermination()

        // remove from the http queue
        http.takeRequest()

        // has_experiment: false, but the response has no minimalFlagCalledEvents field
        assertFalse(sut.getFeatureFlag("IAmInactive") as Boolean)

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals("\$feature_flag_called", theEvent.event)
        assertEquals(false, theEvent.properties!!["\$feature_flag_has_experiment"])
        assertTrue(theEvent.properties!!.containsKey("\$active_feature_flags"))

        sut.close()
    }

    @Test
    fun `minimal flag called gate persists across SDK restarts`() {
        val file = File("src/test/resources/json/basic-flags-minimal-flag-called-events.json")
        val responseFlagsApi = file.readText()

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        http.enqueue(
            MockResponse()
                .setBody(""),
        )
        val url = http.url("/")

        val cachePreferences = PostHogMemoryPreferences()
        val sut = getSut(url.toString(), preloadFeatureFlags = false, cachePreferences = cachePreferences)

        sut.reloadFeatureFlags()

        remoteConfigExecutor.shutdownAndAwaitTermination()

        // remove from the http queue
        http.takeRequest()

        sut.close()

        // re-init with the same preferences, serving flags and the gate from the cache
        val sut2 = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, cachePreferences = cachePreferences)

        assertFalse(sut2.getFeatureFlag("IAmInactive") as Boolean)

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals("\$feature_flag_called", theEvent.event)
        assertEquals(false, theEvent.properties!!["\$feature_flag_has_experiment"])
        assertEquals(2, theEvent.properties!!["\$feature_flag_id"])
        assertFalse(theEvent.properties!!.containsKey("\$active_feature_flags"))
        assertFalse(theEvent.properties!!.containsKey("\$feature/IAmInactive"))
        assertFalse(theEvent.properties!!.containsKey("\$is_identified"))

        sut2.close()
    }

    @Test
    fun `failed flag reads emit missing response and independent errors without defaults or duplicate events`() {
        for (errorBit in listOf("true", "false", null)) {
            val global = errorBit?.let { "\"errorsWhileComputingFlags\":$it," } ?: ""
            val body = """{$global"requestId":"failed-request","flags":{
                "checkout":{"key":"checkout","enabled":false,"failed":true,
                    "metadata":{"id":1,"version":2,"payload":"\"placeholder\""},
                    "reason":{"code":"error","description":"Evaluation failed"}},
                "variant":{"key":"variant","enabled":true,"variant":"placeholder","failed":true,
                    "metadata":{"id":2,"version":1,"payload":"\"placeholder\""}},
                "disabled":{"key":"disabled","enabled":false,"metadata":{"id":3,"version":1}}
            }}"""
            val http = mockHttp(response = MockResponse().setBody(body))
            http.enqueue(MockResponse().setBody("{}"))
            val captured = CopyOnWriteArrayList<String>()
            val cache = PostHogMemoryPreferences()
            val sut =
                getSut(http.url("/").toString(), preloadFeatureFlags = false, flushAt = 20, cachePreferences = cache, beforeSend = {
                    captured.add(it.event)
                    it
                })
            val loaded = CountDownLatch(1)
            sut.reloadFeatureFlags { loaded.countDown() }
            assertTrue(loaded.await(5, TimeUnit.SECONDS))
            assertNotNull(http.takeRequest(5, TimeUnit.SECONDS))

            assertNull(sut.getFeatureFlagResult("checkout", sendFeatureFlagEvent = false))
            assertTrue(captured.isEmpty())
            assertTrue(sut.isFeatureEnabled("checkout", defaultValue = true))
            assertNull(sut.getFeatureFlagResult("checkout"))
            assertNull(sut.getFeatureFlag("checkout"))
            assertNull(sut.getFeatureFlagResult("variant"))
            assertFalse(sut.isFeatureEnabled("disabled", defaultValue = true))
            assertEquals(listOf("disabled"), sut.getAllFeatureFlags()?.map { it.key })
            sut.flush()
            queueExecutor.awaitExecution()
            val request = assertNotNull(http.takeRequest(5, TimeUnit.SECONDS))
            val batch = serializer.deserialize<PostHogBatchEvent>(request.body.unGzip().reader())
            val events = batch.batch.filter { it.event == "\$feature_flag_called" }
            assertEquals(3, events.size)
            val props = events.first { it.properties?.get("\$feature_flag") == "checkout" }.properties.orEmpty()
            assertFalse(props.containsKey("\$feature_flag_response"), "A failed flag has no value to send")
            assertEquals("failed-request", props["\$feature_flag_request_id"])
            assertEquals("Evaluation failed", props["\$feature_flag_reason"])
            assertEquals(1, props["\$feature_flag_id"])
            assertEquals(2, props["\$feature_flag_version"])
            val errors = (props["\$feature_flag_error"] as String).split(",")
            assertTrue("evaluation_failed" in errors)
            assertFalse("flag_missing" in errors)
            assertEquals(errorBit == "true", "errors_while_computing_flags" in errors)
            val healthy = events.first { it.properties?.get("\$feature_flag") == "disabled" }.properties.orEmpty()
            assertEquals(false, healthy["\$feature_flag_response"])
            assertFalse((healthy["\$feature_flag_error"] as? String).orEmpty().contains("evaluation_failed"))
            assertFalse(props.containsKey("\$feature/checkout"))
            sut.close()

            // SharedPreferences restores rich details as JSON maps, not FeatureFlag instances.
            val details = cache.getValue(PostHogPreferences.FLAGS)!!
            cache.setValue(PostHogPreferences.FLAGS, serializer.deserializeString(serializer.serializeObject(details)!!)!!)
            http.enqueue(MockResponse().setBody("{}"))
            val reopened =
                getSut(http.url("/").toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, cachePreferences = cache)
            assertTrue(reopened.isFeatureEnabled("checkout", defaultValue = true))
            queueExecutor.awaitExecution()
            val restoredRequest = assertNotNull(http.takeRequest(5, TimeUnit.SECONDS))
            assertTrue(restoredRequest.path!!.contains("/i/v1/analytics/events"), "Offline reads must not reload flags")
            val restoredBatch = serializer.deserialize<PostHogBatchEvent>(restoredRequest.body.unGzip().reader())
            val restoredProps = restoredBatch.batch.first { it.event == "\$feature_flag_called" }.properties.orEmpty()
            assertFalse(restoredProps.containsKey("\$feature_flag_response"), "A failed flag has no value to send")
            assertEquals(props["\$feature_flag_error"], restoredProps["\$feature_flag_error"])
            assertEquals("Evaluation failed", restoredProps["\$feature_flag_reason"])
            reopened.close()
            http.shutdown()
        }
    }

    @Test
    fun `failed flag without metadata reads as missing after reopening an in-memory cache`() {
        val body = """{"flags":{
            "checkout":{"key":"checkout","enabled":false,"failed":true,"variant":"placeholder"},
            "healthy":{"key":"healthy","enabled":true,"metadata":{"id":1,"version":1,"payload":"\"good\""}}
        }}"""
        val http = mockHttp(response = MockResponse().setBody(body))
        val cache = PostHogMemoryPreferences()
        val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, cachePreferences = cache)
        val loaded = CountDownLatch(1)
        sut.reloadFeatureFlags { loaded.countDown() }
        assertTrue(loaded.await(5, TimeUnit.SECONDS))
        sut.close()

        // The in-memory cache keeps the Gson-built FeatureFlag objects, whose metadata is null here.
        val reopened =
            getSut(http.url("/").toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, cachePreferences = cache)
        try {
            assertNull(reopened.getFeatureFlagResult("checkout", sendFeatureFlagEvent = false))
            assertEquals("good", reopened.getFeatureFlagResult("healthy", sendFeatureFlagEvent = false)?.payload)
        } finally {
            reopened.close()
            http.shutdown()
        }
    }

    @Test
    fun `getAllFeatureFlags is null with no cached flags before the first load`() {
        val sut = getSut(mockHttp().url("/").toString(), preloadFeatureFlags = false)

        assertNull(sut.getAllFeatureFlags())
    }

    @Test
    fun `getAllFeatureFlags is null after reset`() {
        val cache = PostHogMemoryPreferences().apply { setValue(FEATURE_FLAGS, mapOf("cached-flag" to true)) }
        val sut = getSut(mockHttp().url("/").toString(), preloadFeatureFlags = false, cachePreferences = cache)
        assertEquals(listOf("cached-flag"), sut.getAllFeatureFlags()?.map { it.key })

        sut.reset()

        assertNull(sut.getAllFeatureFlags())
    }

    @Test
    fun `getAllFeatureFlags stays null after a single flag read with no cached flags`() {
        val sut = getSut(mockHttp().url("/").toString(), preloadFeatureFlags = false)

        assertNull(sut.getFeatureFlag("missing-flag"))

        assertNull(sut.getAllFeatureFlags())
    }

    @Test
    fun `getAllFeatureFlags is empty when an empty flag map is cached`() {
        val cache = PostHogMemoryPreferences().apply { setValue(FEATURE_FLAGS, mapOf<String, Any>()) }
        val sut = getSut(mockHttp().url("/").toString(), preloadFeatureFlags = false, cachePreferences = cache)

        assertEquals(emptyList<String>(), sut.getAllFeatureFlags()?.map { it.key })
    }

    @Test
    fun `an event captured after the background cache load carries the cached flags before the first flags reply`() {
        val http = mockHttp()
        val cache =
            PostHogMemoryPreferences().apply {
                setValue(FEATURE_FLAGS, mapOf("cached-flag" to true, "cached-variant" to "blue", "off-flag" to false))
            }
        val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, cachePreferences = cache)
        remoteConfigExecutor.awaitExecution()

        sut.capture("event")
        queueExecutor.awaitExecution()

        val request = assertNotNull(http.takeRequest(5, TimeUnit.SECONDS))
        val batch = serializer.deserialize<PostHogBatchEvent>(request.body.unGzip().reader())
        val props = batch.batch.single { it.event == "event" }.properties.orEmpty()
        assertEquals(true, props["\$feature/cached-flag"])
        assertEquals("blue", props["\$feature/cached-variant"])
        assertEquals(false, props["\$feature/off-flag"])
        assertEquals(setOf("cached-flag", "cached-variant"), (props["\$active_feature_flags"] as List<*>).toSet())
    }

    @Test
    fun `scalar reads safely track failed metadata from JSON`() {
        assertFailedMetadataReads(structuredFirst = false, reopen = false)
    }

    @Test
    fun `structured reads safely track failed metadata from JSON`() {
        assertFailedMetadataReads(structuredFirst = true, reopen = false)
    }

    @Test
    fun `scalar reads safely track failed metadata after JSON cache reopen`() {
        assertFailedMetadataReads(structuredFirst = false, reopen = true)
    }

    @Test
    fun `structured reads safely track failed metadata after JSON cache reopen`() {
        assertFailedMetadataReads(structuredFirst = true, reopen = true)
    }

    private fun assertFailedMetadataReads(
        structuredFirst: Boolean,
        reopen: Boolean,
    ) {
        for (errorBit in listOf("true", "false", null)) {
            for (metadata in listOf("\"metadata\":null,", "")) {
                val global = errorBit?.let { "\"errorsWhileComputingFlags\":$it," } ?: ""
                val reason = if (metadata.isNotEmpty()) """, "reason":{"code":"error","description":"Evaluation failed"}""" else ""
                val body = """{$global"requestId":"failed-request","evaluatedAt":123,"flags":{
                    "checkout":{"key":"checkout","enabled":false,"failed":true,$metadata"variant":"placeholder"$reason},
                    "disabled":{"key":"disabled","enabled":false,"metadata":{"id":2,"version":3,"has_experiment":false}},
                    "healthy":{"key":"healthy","enabled":true,"variant":"blue",
                        "metadata":{"id":3,"version":4,"payload":"\"good\""}}
                }}"""
                val http = mockHttp(response = MockResponse().setBody(body))
                val cache = PostHogMemoryPreferences()
                val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, flushAt = 20, cachePreferences = cache)
                try {
                    val loaded = CountDownLatch(1)
                    sut.reloadFeatureFlags { loaded.countDown() }
                    assertTrue(loaded.await(5, TimeUnit.SECONDS))
                    assertTrue(assertNotNull(http.takeRequest(5, TimeUnit.SECONDS)).path!!.contains("/flags"))

                    fun assertReads(client: PostHogInterface) {
                        val requestsBefore = http.requestCount
                        assertNull(client.getFeatureFlagResult("checkout", sendFeatureFlagEvent = false))
                        assertNull(client.getFeatureFlag("checkout", sendFeatureFlagEvent = false))
                        client.flush()
                        queueExecutor.awaitExecution()
                        assertEquals(requestsBefore, http.requestCount, "Suppressed reads must neither track nor fetch")

                        if (structuredFirst) {
                            assertNull(client.getFeatureFlagResult("checkout"))
                        } else {
                            assertNull(client.getFeatureFlag("checkout"))
                        }
                        assertNull(client.getFeatureFlagResult("checkout"))
                        assertNull(client.getFeatureFlag("checkout"))
                        assertFalse(client.isFeatureEnabled("disabled", defaultValue = true))
                        val healthy = assertNotNull(client.getFeatureFlagResult("healthy"))
                        assertEquals("blue", healthy.variant)
                        assertEquals("good", healthy.payload)
                        assertEquals(setOf("disabled", "healthy"), client.getAllFeatureFlags()?.map { it.key }?.toSet())
                        http.enqueue(MockResponse().setBody("{}"))
                        client.flush()
                        queueExecutor.awaitExecution()
                        val request = assertNotNull(http.takeRequest(5, TimeUnit.SECONDS))
                        assertTrue(request.path!!.contains("/i/v1/analytics/events"), "Reads must not reload flags, including after reopen")
                        val events = serializer.deserialize<PostHogBatchEvent>(request.body.unGzip().reader()).batch
                        assertEquals(3, events.size, "Repeated missing-value reads deduplicate independently of caller defaults")
                        val props = events.single { it.properties?.get("\$feature_flag") == "checkout" }.properties.orEmpty()
                        assertFalse(props.containsKey("\$feature_flag_response"), "A failed flag has no value to send")
                        assertEquals("failed-request", props["\$feature_flag_request_id"])
                        assertEquals(123, props["\$feature_flag_evaluated_at"])
                        assertEquals(if (reason.isEmpty()) "" else "Evaluation failed", props["\$feature_flag_reason"])
                        val errors = (props["\$feature_flag_error"] as String).split(",").toSet()
                        assertEquals(
                            if (errorBit == "true") {
                                setOf("evaluation_failed", "errors_while_computing_flags")
                            } else {
                                setOf("evaluation_failed")
                            },
                            errors,
                        )
                        for (field in listOf("id", "version", "has_experiment")) {
                            assertFalse(props.containsKey("\$feature_flag_$field"), "Missing metadata must not invent $field")
                        }
                        val disabled = events.single { it.properties?.get("\$feature_flag") == "disabled" }.properties.orEmpty()
                        assertEquals(false, disabled["\$feature_flag_response"])
                        assertEquals(2, disabled["\$feature_flag_id"])
                        assertEquals(3, disabled["\$feature_flag_version"])
                        assertEquals(false, disabled["\$feature_flag_has_experiment"])
                        assertFalse((disabled["\$feature_flag_error"] as? String).orEmpty().contains("evaluation_failed"))
                        assertEquals(requestsBefore + 1, http.requestCount, "Only the explicit batch flush may make a request")
                    }

                    if (reopen) {
                        sut.close()
                        // SharedPreferences restores JSON maps; Gson omits null metadata on serialization.
                        val details = assertNotNull(cache.getValue(PostHogPreferences.FLAGS))
                        cache.setValue(PostHogPreferences.FLAGS, serializer.deserializeString(serializer.serializeObject(details)!!)!!)
                        val reopened =
                            getSut(
                                http.url("/").toString(),
                                preloadFeatureFlags = false,
                                reloadFeatureFlags = false,
                                flushAt = 20,
                                cachePreferences = cache,
                            )
                        try {
                            assertReads(reopened)
                        } finally {
                            reopened.close()
                        }
                    } else {
                        assertReads(sut)
                    }
                } finally {
                    sut.close()
                    http.shutdown()
                }
            }
        }
    }

    @Test
    fun `isFeatureEnabled captures feature flag event if enabled`() {
        val file = File("src/test/resources/json/basic-flags-with-non-active-flags.json")
        val responseFlagsApi = file.readText()

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        http.enqueue(
            MockResponse()
                .setBody(""),
        )
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.reloadFeatureFlags()

        remoteConfigExecutor.shutdownAndAwaitTermination()

        // remove from the http queue
        http.takeRequest()

        assertTrue(sut.isFeatureEnabled("4535-funnel-bar-viz"))

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals("\$feature_flag_called", theEvent.event)
        assertNotNull(theEvent.distinctId)
        assertNotNull(theEvent.timestamp)
        assertNotNull(theEvent.uuid)

        assertEquals(true, theEvent.properties!!["\$feature/4535-funnel-bar-viz"])

        @Suppress("UNCHECKED_CAST")
        val theFlags = theEvent.properties!!["\$active_feature_flags"] as List<String>
        assertTrue(theFlags.contains("4535-funnel-bar-viz"))

        assertEquals("4535-funnel-bar-viz", theEvent.properties!!["\$feature_flag"])
        assertEquals(true, theEvent.properties!!["\$feature_flag_response"])

        sut.close()
    }

    @Test
    fun `isFeatureEnabled captures feature flag variant response if enabled`() {
        val file = File("src/test/resources/json/basic-flags-with-non-active-flags.json")
        val responseFlagsApi = file.readText()

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        http.enqueue(
            MockResponse()
                .setBody(""),
        )
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.reloadFeatureFlags()

        remoteConfigExecutor.shutdownAndAwaitTermination()

        // remove from the http queue
        http.takeRequest()

        assertTrue(sut.isFeatureEnabled("splashScreenName"))

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals("\$feature_flag_called", theEvent.event)
        assertNotNull(theEvent.distinctId)
        assertNotNull(theEvent.timestamp)
        assertNotNull(theEvent.uuid)

        assertEquals("SplashV2", theEvent.properties!!["\$feature/splashScreenName"])

        @Suppress("UNCHECKED_CAST")
        val theFlags = theEvent.properties!!["\$active_feature_flags"] as List<String>
        assertTrue(theFlags.contains("splashScreenName"))

        assertEquals("splashScreenName", theEvent.properties!!["\$feature_flag"])
        assertEquals("SplashV2", theEvent.properties!!["\$feature_flag_response"])

        sut.close()
    }

    @Test
    fun `getFeatureFlagResult returns the payload after reloaded`() {
        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.reloadFeatureFlags()

        remoteConfigExecutor.shutdownAndAwaitTermination()

        assertTrue(sut.getFeatureFlagResult("4535-funnel-bar-viz", sendFeatureFlagEvent = false)?.payload as Boolean)

        sut.close()
    }

    @Test
    fun `getAllFeatureFlags returns list of feature flags if enabled`() {
        val file = File("src/test/resources/json/basic-flags-with-non-active-flags.json")
        val responseFlagsApi = file.readText()
        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.reloadFeatureFlags()

        remoteConfigExecutor.shutdownAndAwaitTermination()

        val flags = sut.getAllFeatureFlags()

        val result = flags?.first()

        assertNotNull(result)
        assertIs<FeatureFlagResult>(result)
        assertEquals("4535-funnel-bar-viz", result.key)
        assertTrue(result.enabled)
        assertNull(result.variant)
        assertTrue(result.payload as Boolean)
        assertTrue(result.value as Boolean)

        sut.close()
    }

    @Test
    fun `getFeatureFlagResult returns the result after reloaded`() {
        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")
        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.reloadFeatureFlags()
        remoteConfigExecutor.shutdownAndAwaitTermination()

        val result = sut.getFeatureFlagResult("4535-funnel-bar-viz")
        assertNotNull(result)
        assertEquals("4535-funnel-bar-viz", result.key)
        assertTrue(result.enabled)
        assertNull(result.variant)
        assertTrue(result.payload as Boolean)
        assertTrue(result.value as Boolean)

        sut.close()
    }

    @Test
    fun `getFeatureFlagResult returns null when flag does not exist`() {
        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")
        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.reloadFeatureFlags()
        remoteConfigExecutor.shutdownAndAwaitTermination()

        val result = sut.getFeatureFlagResult("non-existent-flag")
        assertNull(result)

        sut.close()
    }

    @Test
    fun `getFeatureFlagResult returns null when SDK not enabled`() {
        val sut = PostHog.with(PostHogConfig(PROJECT_TOKEN))
        sut.close()

        val result = sut.getFeatureFlagResult("4535-funnel-bar-viz")
        assertNull(result)
    }

    @Test
    fun `getFeatureFlagResult captures feature flag event when enabled`() {
        val file = File("src/test/resources/json/basic-flags-with-non-active-flags.json")
        val responseFlagsApi = file.readText()
        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        http.enqueue(
            MockResponse()
                .setBody(""),
        )
        val url = http.url("/")
        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.reloadFeatureFlags()
        remoteConfigExecutor.shutdownAndAwaitTermination()

        // remove from the http queue
        http.takeRequest()

        val result = sut.getFeatureFlagResult("4535-funnel-bar-viz")
        assertNotNull(result)
        assertTrue(result.value as Boolean)

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first { it.event == "\$feature_flag_called" }

        assertEquals("4535-funnel-bar-viz", theEvent.properties!!["\$feature_flag"])
        assertEquals(true, theEvent.properties!!["\$feature_flag_response"])

        sut.close()
    }

    @Test
    fun `getFeatureFlagResult does not capture event when sendFeatureFlagEvent is false`() {
        val file = File("src/test/resources/json/basic-flags-with-non-active-flags.json")
        val responseFlagsApi = file.readText()
        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        http.enqueue(
            MockResponse()
                .setBody(""),
        )
        val url = http.url("/")
        val sut = getSut(url.toString(), preloadFeatureFlags = false, sendFeatureFlagEvent = false)

        sut.reloadFeatureFlags()
        remoteConfigExecutor.shutdownAndAwaitTermination()

        // remove the flags request from the http queue
        http.takeRequest()

        val result = sut.getFeatureFlagResult("4535-funnel-bar-viz", sendFeatureFlagEvent = false)
        assertNotNull(result)
        assertTrue(result.value as Boolean)

        sut.flush()
        queueExecutor.shutdownAndAwaitTermination()

        val batchRequest = http.takeRequest(100, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertNull(batchRequest, "No events should be captured when sendFeatureFlagEvent is false")

        sut.close()
    }

    @Test
    fun `do not preload feature flags if disabled`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        remoteConfigExecutor.shutdownAndAwaitTermination()

        assertEquals(0, http.requestCount)

        sut.close()
    }

    @Test
    fun `includes evaluation_contexts in feature flag request when configured`() {
        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut =
            getSut(
                url.toString(),
                preloadFeatureFlags = false,
                evaluationContexts = listOf("production", "web", "checkout"),
            )

        sut.reloadFeatureFlags()

        remoteConfigExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val body = request.body.unGzip()
        val flagsRequest = serializer.deserialize<Map<String, Any>>(body.reader())

        @Suppress("UNCHECKED_CAST")
        val evaluationContexts = flagsRequest["evaluation_contexts"] as? List<String>
        assertEquals(listOf("production", "web", "checkout"), evaluationContexts)

        sut.close()
    }

    @Test
    fun `does not capture any event if optOut`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.optOut()

        sut.capture(
            EVENT,
            DISTINCT_ID,
            props,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
            groups = groups,
        )

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(0, http.requestCount)

        sut.close()
    }

    @Test
    fun `captures an event if optIn back again`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.optOut()

        sut.capture(
            EVENT,
            DISTINCT_ID,
            props,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
            groups = groups,
        )

        queueExecutor.awaitExecution()

        sut.optIn()

        sut.capture(
            EVENT,
            DISTINCT_ID,
            props,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
            groups = groups,
        )

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(1, http.requestCount)

        sut.close()
    }

    @Test
    fun `optIn notifies PostHogOptInReceiver integrations`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = FakePostHogIntegration()

        val sut = getSut(url.toString(), optOut = true, integration = integration, preloadFeatureFlags = false)

        sut.optIn()

        assertEquals(1, integration.onOptInCount)
        assertTrue(integration.installed)

        sut.close()
    }

    @Test
    fun `optOut uninstalls integrations and optIn reinstalls them`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = FakePostHogIntegration()

        val sut = getSut(url.toString(), integration = integration, preloadFeatureFlags = false)

        assertTrue(integration.installed)

        sut.optOut()
        assertFalse(integration.installed)

        sut.optIn()
        assertTrue(integration.installed)

        sut.close()
    }

    @Test
    fun `optIn restarts session replay that was recording at optOut`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(false)
        val myPrefs = PostHogMemoryPreferences()
        myPrefs.setValue(SESSION_REPLAY, emptyMap<String, String>())

        val sut = getSut(url.toString(), cachePreferences = myPrefs, preloadFeatureFlags = false, integration = integration)
        config.sessionReplay = true
        sut.startSessionReplay()

        sut.optOut()
        integration.reset()
        sut.optIn()

        assertTrue(integration.startCalled)
        assertEquals(false, integration.resumeCurrent)

        sut.close()
    }

    @Test
    fun `session replay handler sees event properties as changed by beforeSend`() {
        val http = mockHttp()
        val integration = PostHogSessionReplayHandlerFake(true)
        val sut =
            getSut(
                http.url("/").toString(),
                preloadFeatureFlags = false,
                integration = integration,
                beforeSend = { event ->
                    // a copying hook, so the original map is left as the caller passed it
                    event.copy(properties = event.properties?.toMutableMap()?.apply { this["amount"] = 50 })
                },
            )

        sut.capture("purchase", properties = mapOf("amount" to 150))

        assertEquals("purchase", integration.lastEventName)
        assertEquals(50, integration.lastEventProperties?.get("amount"))

        sut.close()
    }

    @Test
    fun `an uncaught exception sends the pending replay batch after capturing it and before delegating`() {
        val http = mockHttp()
        val replay = PostHogSessionReplayHandlerFake(true)
        val calls = mutableListOf<String>()
        val sut =
            getSut(http.url("/").toString(), preloadFeatureFlags = false, integration = replay) { endpoint ->
                object : PostHogQueueInterface<PostHogEvent> {
                    override val size = 0

                    override fun add(record: PostHogEvent) {}

                    override fun flush() {
                        if (endpoint == PostHogApiEndpoint.BATCH) calls.add("flush")
                    }

                    override fun clear() {}

                    override fun start() {}

                    override fun stop() {}
                }
            }
        val replayTimeouts = mutableListOf<Long>()
        replay.onSendPendingReplayEvents = { timeoutMs ->
            calls.add("replay after ${replay.lastEventName}")
            replayTimeouts.add(timeoutMs)
        }
        val previous = Thread.UncaughtExceptionHandler { _, _ -> calls.add("delegate") }
        var installed: Thread.UncaughtExceptionHandler? = previous
        val adapter =
            object : UncaughtExceptionHandlerAdapter {
                override fun getDefaultUncaughtExceptionHandler() = installed

                override fun setDefaultUncaughtExceptionHandler(exceptionHandler: Thread.UncaughtExceptionHandler?) {
                    installed = exceptionHandler
                }
            }
        val crashHandler = PostHogErrorTrackingAutoCaptureIntegration(config, adapter, enabledGate = { true })
        crashHandler.install(sut)
        try {
            crashHandler.uncaughtException(Thread.currentThread(), RuntimeException("crash"))

            assertEquals(listOf("replay after \$exception", "flush", "delegate"), calls)
            // Bounded, so a busy replay executor can't hang the crash.
            assertTrue(replayTimeouts.single() in 1..1_000)
        } finally {
            crashHandler.uninstall()
            sut.close()
        }
    }

    // Records the default handler the way Thread does, without touching the JVM's.
    private class FakeHandlerAdapter(var installed: Thread.UncaughtExceptionHandler?) : UncaughtExceptionHandlerAdapter {
        override fun getDefaultUncaughtExceptionHandler() = installed

        override fun setDefaultUncaughtExceptionHandler(exceptionHandler: Thread.UncaughtExceptionHandler?) {
            installed = exceptionHandler
        }
    }

    @Test
    fun `without exception autocapture, an uncaught exception sends the pending replay batch and still delegates`() {
        val http = mockHttp()
        val replay = PostHogSessionReplayHandlerFake(true)
        val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, integration = replay)
        val calls = mutableListOf<String>()
        val replayTimeouts = mutableListOf<Long>()
        replay.onSendPendingReplayEvents = { timeoutMs ->
            calls.add("replay")
            replayTimeouts.add(timeoutMs)
        }
        val previous = Thread.UncaughtExceptionHandler { _, _ -> calls.add("delegate") }
        val adapter = FakeHandlerAdapter(previous)
        val crashHandler = PostHogReplayCrashIntegration(config, autoCaptureHandlesCrash = { false }, adapter)
        crashHandler.install(sut)
        try {
            adapter.installed!!.uncaughtException(Thread.currentThread(), RuntimeException("crash"))

            assertEquals(listOf("replay", "delegate"), calls)
            assertTrue(replayTimeouts.single() in 1..1_000)
            // Replay only: no $exception is captured.
            assertNotEquals("\$exception", replay.lastEventName)
        } finally {
            crashHandler.uninstall()
            sut.close()
        }
        assertSame(previous, adapter.installed)
    }

    @Test
    fun `with exception autocapture on, an uncaught exception sends the pending replay batch once`() {
        val http = mockHttp()
        val replay = PostHogSessionReplayHandlerFake(true)
        val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, integration = replay)
        var replaySends = 0
        replay.onSendPendingReplayEvents = { replaySends++ }
        var delegated = 0
        val adapter = FakeHandlerAdapter(Thread.UncaughtExceptionHandler { _, _ -> delegated++ })
        val autoCapture = PostHogErrorTrackingAutoCaptureIntegration(config, adapter, enabledGate = { true })
        val crashHandler = PostHogReplayCrashIntegration(config, autoCapture::capturesUncaughtExceptions, adapter)
        // The order setup() installs them in: the replay handler ends up first in the chain.
        autoCapture.install(sut)
        crashHandler.install(sut)
        try {
            adapter.installed!!.uncaughtException(Thread.currentThread(), RuntimeException("crash"))

            assertEquals(1, replaySends)
            assertEquals(1, delegated)
        } finally {
            crashHandler.uninstall()
            autoCapture.uninstall()
            sut.close()
        }
    }

    @Test
    fun `the replay crash handler still delegates when the client closes during the send`() {
        val http = mockHttp()
        val replay = PostHogSessionReplayHandlerFake(true)
        val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, integration = replay)
        var delegated = 0
        val adapter = FakeHandlerAdapter(Thread.UncaughtExceptionHandler { _, _ -> delegated++ })
        val crashHandler = PostHogReplayCrashIntegration(config, autoCaptureHandlesCrash = { false }, adapter)
        crashHandler.install(sut)
        // A close() on another thread while the crashing thread waits on the send.
        replay.onSendPendingReplayEvents = { crashHandler.uninstall() }
        try {
            crashHandler.uncaughtException(Thread.currentThread(), RuntimeException("crash"))

            assertEquals(1, delegated)
        } finally {
            sut.close()
        }
    }

    @Test
    fun `the replay crash send waits for a busy replay queue to write the batch to disk`() {
        val http = mockHttp()
        val storagePrefix = tmpDir.newFolder().absolutePath
        val replay = PostHogSessionReplayHandlerFake(true)
        // A high flushAt keeps the batch on disk instead of uploading it.
        val sut =
            getSut(
                http.url("/").toString(),
                flushAt = 100,
                storagePrefix = storagePrefix,
                preloadFeatureFlags = false,
                integration = replay,
            )
        // What the replay integration's send does: capture the batch into the replay queue.
        replay.onSendPendingReplayEvents = { sut.capture("\$snapshot", properties = props) }
        val snapshotsDir = File(storagePrefix, "snapshots")
        var filesWhenDelegated = -1
        val adapter =
            FakeHandlerAdapter(Thread.UncaughtExceptionHandler { _, _ -> filesWhenDelegated = snapshotsDir.walk().count { it.isFile } })
        val crashHandler = PostHogReplayCrashIntegration(config, autoCaptureHandlesCrash = { false }, adapter)
        crashHandler.install(sut)
        // Earlier work still holds the replay queue's executor.
        replayQueueExecutor.submit { Thread.sleep(100) }
        try {
            adapter.installed!!.uncaughtException(Thread.currentThread(), RuntimeException("crash"))

            assertEquals(1, filesWhenDelegated)
        } finally {
            crashHandler.uninstall()
            sut.close()
        }
    }

    @Test
    fun `crash flush persists existing pending replay batch when network callback blocks past crash budget`() {
        val postHogServer = MockWebServer().apply { start() }
        val appServer = MockWebServer().apply { start() }
        val queueExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("CrashProof9Queue"))
        val replayQueueExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("CrashProof9ReplayQueue"))
        val remoteConfigExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("CrashProof9RemoteConfig"))
        val cachedEventsExecutor = Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("CrashProof9Cached"))
        val callbackEntered = CountDownLatch(1)
        val releaseCallback = CountDownLatch(1)
        val storageRoot = tmpDir.newFolder()
        val snapshotsDir = File(storageRoot, "snapshots")
        val loopbackDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            }

        val replay = PostHogSessionReplayHandlerFake(true).apply { batchesReplayEvents = true }
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true))
                setValue(
                    SESSION_REPLAY,
                    mapOf("endpoint" to "/s/", "networkPayloadCapture" to mapOf("recordHeaders" to false, "recordBody" to false)),
                )
            }
        val localConfig =
            PostHogConfig(PROJECT_TOKEN, postHogServer.url("/").toString()).apply {
                storagePrefix = File(storageRoot, "events").absolutePath
                replayStoragePrefix = snapshotsDir.absolutePath
                logsStoragePrefix = File(storageRoot, "logs").absolutePath
                aiStoragePrefix = File(storageRoot, "ai").absolutePath
                flushAt = 100
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
                cachePreferences = prefs
                sessionReplay = true
                maskCapturedNetworkRequestProvider = {
                    PostHogMaskCapturedNetworkRequest { captured ->
                        callbackEntered.countDown()
                        releaseCallback.await(2, TimeUnit.SECONDS)
                        captured
                    }
                }
                addIntegration(replay)
            }

        @Suppress("DEPRECATION")
        val sut =
            PostHog.withInternal(
                localConfig,
                queueExecutor,
                replayQueueExecutor,
                remoteConfigExecutor,
                cachedEventsExecutor,
                reloadFeatureFlags = false,
            ) as PostHog

        val sendCalls = AtomicInteger(0)
        replay.onSendPendingReplayEvents = {
            sendCalls.incrementAndGet()
            sut.capture(
                PostHogEventName.SNAPSHOT.event,
                properties =
                    mapOf(
                        "\$snapshot_data" to listOf(mapOf("type" to 3, "timestamp" to 1_000L)),
                        "\$snapshot_source" to "mobile",
                    ),
            )
        }

        val client =
            OkHttpClient.Builder()
                .dns(loopbackDns)
                .addInterceptor(PostHogOkHttpInterceptor(captureNetworkTelemetry = true, postHog = sut))
                .build()

        try {
            sut.startSession()
            appServer.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
            val req = Request.Builder().url(appServer.url("/slow-mask").newBuilder().host("api.example.com").build()).build()
            client.newCall(req).execute().use { resp ->
                assertEquals("ok", resp.body?.string())
            }
            assertTrue(callbackEntered.await(5, TimeUnit.SECONDS))

            sut.sendPendingReplayEventsBeforeCrash()

            val persistedFiles = if (snapshotsDir.exists()) snapshotsDir.walk().count { it.isFile } else 0
            assertEquals(1, sendCalls.get(), "Expected sendPendingReplayEvents to be called despite blocked network callback")
            assertEquals(1, persistedFiles, "Expected pre-existing replay batch to be persisted to disk before crash exit")
        } finally {
            releaseCallback.countDown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            sut.close()
            queueExecutor.shutdownAndAwaitTermination()
            replayQueueExecutor.shutdownAndAwaitTermination()
            remoteConfigExecutor.shutdownAndAwaitTermination()
            cachedEventsExecutor.shutdownAndAwaitTermination()
            appServer.shutdown()
            postHogServer.shutdown()
        }
    }

    @Test
    fun `an uninstalled replay crash handler left in the chain sends nothing but still delegates`() {
        val http = mockHttp()
        val replay = PostHogSessionReplayHandlerFake(true)
        val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, integration = replay)
        var replaySends = 0
        replay.onSendPendingReplayEvents = { replaySends++ }
        var delegated = 0
        val adapter = FakeHandlerAdapter(Thread.UncaughtExceptionHandler { _, _ -> delegated++ })
        val crashHandler = PostHogReplayCrashIntegration(config, autoCaptureHandlesCrash = { false }, adapter)
        crashHandler.install(sut)
        // A handler installed after ours keeps it as its delegate, so uninstall can't unlink it.
        val later = Thread.UncaughtExceptionHandler { thread, throwable -> crashHandler.uncaughtException(thread, throwable) }
        adapter.installed = later
        crashHandler.uninstall()
        try {
            assertSame(later, adapter.installed)
            later.uncaughtException(Thread.currentThread(), RuntimeException("crash"))

            assertEquals(0, replaySends)
            assertEquals(1, delegated)
        } finally {
            sut.close()
        }
    }

    @Test
    fun `setup links the replay crash handler only when session replay is enabled, and close unlinks it`() {
        val http = mockHttp()
        val original = Thread.getDefaultUncaughtExceptionHandler()
        try {
            val withoutReplay = getSut(http.url("/").toString(), preloadFeatureFlags = false)
            assertSame(original, Thread.getDefaultUncaughtExceptionHandler())
            withoutReplay.close()

            val withReplay = getSut(http.url("/").toString(), preloadFeatureFlags = false, sessionReplay = true)
            assertTrue(Thread.getDefaultUncaughtExceptionHandler() is PostHogReplayCrashIntegration)
            withReplay.close()
            assertSame(original, Thread.getDefaultUncaughtExceptionHandler())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(original)
        }
    }

    @Test
    fun `with session replay and exception autocapture on, close restores the handler chain`() {
        val http = mockHttp()
        val original = Thread.getDefaultUncaughtExceptionHandler()
        try {
            val first = getSut(http.url("/").toString(), preloadFeatureFlags = false, sessionReplay = true, errorTrackingAutoCapture = true)
            first.close()
            assertSame(original, Thread.getDefaultUncaughtExceptionHandler())

            // A client set up again still links its exception autocapture.
            val second =
                getSut(http.url("/").toString(), preloadFeatureFlags = false, sessionReplay = true, errorTrackingAutoCapture = true)
            assertIs<PostHogReplayCrashIntegration>(Thread.getDefaultUncaughtExceptionHandler())
            assertTrue(
                config.integrations.filterIsInstance<PostHogErrorTrackingAutoCaptureIntegration>().single().capturesUncaughtExceptions(),
            )
            second.close()
            assertSame(original, Thread.getDefaultUncaughtExceptionHandler())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(original)
            PostHogErrorTrackingAutoCaptureIntegration.resetForTests()
        }
    }

    @Test
    fun `close restores the handler chain when exception autocapture links after the replay crash handler`() {
        val http = mockHttp()
        val original = Thread.getDefaultUncaughtExceptionHandler()
        try {
            val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, sessionReplay = true)
            val autoCapture = config.integrations.filterIsInstance<PostHogErrorTrackingAutoCaptureIntegration>().single()
            // What a fresh remote config turning autocapture on does after setup.
            config.errorTrackingConfig.autoCapture = true
            autoCapture.install(sut)
            assertSame(autoCapture, Thread.getDefaultUncaughtExceptionHandler())

            sut.close()

            assertSame(original, Thread.getDefaultUncaughtExceptionHandler())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(original)
            PostHogErrorTrackingAutoCaptureIntegration.resetForTests()
        }
    }

    @Test
    fun `session replay handler is not told about an event beforeSend dropped`() {
        val http = mockHttp()
        val integration = PostHogSessionReplayHandlerFake(true)
        // an event the queue never saw must not reach the replay trigger matching
        val sut =
            getSut(
                http.url("/").toString(),
                preloadFeatureFlags = false,
                integration = integration,
                beforeSend = { event -> if (event.event == "purchase") null else event },
            )

        sut.capture("purchase", properties = mapOf("amount" to 150))

        assertFalse(integration.onEventCalled)

        sut.close()
    }

    @Test
    fun `optIn does not restart session replay the app stopped`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(false)
        val myPrefs = PostHogMemoryPreferences()
        myPrefs.setValue(SESSION_REPLAY, emptyMap<String, String>())

        val sut = getSut(url.toString(), cachePreferences = myPrefs, preloadFeatureFlags = false, integration = integration)
        config.sessionReplay = true
        sut.startSessionReplay()
        sut.stopSessionReplay()

        sut.optOut()
        integration.reset()
        sut.optIn()

        // the reinstalled handler lost the stop with the uninstall: it is told again
        assertTrue(integration.onStopRequestedCalled)
        assertFalse(integration.startCalled)

        sut.close()
    }

    @Test
    fun `optIn restarts session replay the app started itself`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(false)
        val myPrefs = PostHogMemoryPreferences()
        myPrefs.setValue(SESSION_REPLAY, emptyMap<String, String>())

        // sessionReplay config stays off: the app starts the recording by hand
        val sut = getSut(url.toString(), cachePreferences = myPrefs, preloadFeatureFlags = false, integration = integration)
        sut.startSessionReplay()

        sut.optOut()
        integration.reset()
        sut.optIn()

        assertTrue(integration.startCalled)

        sut.close()
    }

    @Test
    fun `optIn restarts session replay the app started that is waiting for an event trigger`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(false)
        integration.activateOnStart = false
        val myPrefs = PostHogMemoryPreferences()
        myPrefs.setValue(SESSION_REPLAY, emptyMap<String, String>())

        val sut = getSut(url.toString(), cachePreferences = myPrefs, preloadFeatureFlags = false, integration = integration)
        sut.startSessionReplay()
        assertFalse(integration.isActive())

        sut.optOut()
        integration.reset()
        sut.optIn()

        assertTrue(integration.startCalled)
        assertEquals(false, integration.resumeCurrent)

        sut.close()
    }

    @Test
    fun `optIn ignores a session replay stop made while opted out`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(false)
        val myPrefs = PostHogMemoryPreferences()
        myPrefs.setValue(SESSION_REPLAY, emptyMap<String, String>())

        val sut = getSut(url.toString(), cachePreferences = myPrefs, preloadFeatureFlags = false, integration = integration)
        sut.startSessionReplay()

        sut.optOut()
        sut.stopSessionReplay()
        integration.reset()
        sut.optIn()

        assertTrue(integration.startCalled)

        sut.close()
    }

    @Test
    fun `under React Native optIn holds session replay the app stopped until it starts it again`() {
        PostHogSessionManager.isReactNative = true
        try {
            val http = mockHttp()
            val url = http.url("/")
            val integration = PostHogSessionReplayHandlerFake(false)
            val myPrefs = PostHogMemoryPreferences()
            myPrefs.setValue(SESSION_REPLAY, emptyMap<String, String>())

            val sut = getSut(url.toString(), cachePreferences = myPrefs, preloadFeatureFlags = false, integration = integration)
            // Under React Native the native side doesn't create the session; JS hands it over.
            PostHogSessionManager.setSessionId(java.util.UUID.randomUUID())
            config.sessionReplay = true
            sut.startSessionReplay()
            sut.stopSessionReplay()

            sut.optOut()
            integration.reset()
            sut.optIn()

            // the reinstalled handler lost the stop with the uninstall: it is told again, so its
            // automatic starts stay held
            assertTrue(integration.onStopRequestedCalled)
            assertFalse(integration.startCalled)

            // only the app's next start lifts the hold
            sut.startSessionReplay()
            assertTrue(integration.onStartRequestedCalled)
            assertTrue(integration.startCalled)

            sut.close()
        } finally {
            PostHogSessionManager.isReactNative = false
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `under React Native optIn holds stopped session replay before re-applying the cached remote config`() {
        PostHogSessionManager.isReactNative = true
        try {
            val remoteConfigResponse = File("src/test/resources/json/basic-remote-config-no-flags.json").readText()
            val http = mockHttp(response = MockResponse().setBody(remoteConfigResponse))
            val url = http.url("/")
            val integration = PostHogSessionReplayHandlerFake(false)

            val sut = getSut(url.toString(), integration = integration, sessionReplay = true)
            remoteConfigExecutor.shutdownAndAwaitTermination()
            sut.stopSessionReplay()

            sut.optOut()
            integration.reset()
            // a remote config delivery is an automatic start path: the hold has to be back by then
            var heldBeforeRemoteConfig: Boolean? = null
            integration.onRemoteConfigDelivered = { heldBeforeRemoteConfig = integration.onStopRequestedCalled }
            sut.optIn()

            assertEquals(true, heldBeforeRemoteConfig)

            sut.close()
        } finally {
            PostHogSessionManager.isReactNative = false
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `under React Native optIn restarts session replay the app started without holding it`() {
        PostHogSessionManager.isReactNative = true
        try {
            val http = mockHttp()
            val url = http.url("/")
            val integration = PostHogSessionReplayHandlerFake(false)
            val myPrefs = PostHogMemoryPreferences()
            myPrefs.setValue(SESSION_REPLAY, emptyMap<String, String>())

            val sut = getSut(url.toString(), cachePreferences = myPrefs, preloadFeatureFlags = false, integration = integration)
            // Under React Native the native side doesn't create the session; JS hands it over.
            PostHogSessionManager.setSessionId(java.util.UUID.randomUUID())
            sut.startSessionReplay()

            sut.optOut()
            // ignored while opted out, so it must not turn into a hold either
            sut.stopSessionReplay()
            integration.reset()
            sut.optIn()

            assertTrue(integration.startCalled)
            assertFalse(integration.onStopRequestedCalled)

            sut.close()
        } finally {
            PostHogSessionManager.isReactNative = false
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `optIn holds stopped session replay before re-applying the cached remote config`() {
        val remoteConfigResponse = File("src/test/resources/json/basic-remote-config-no-flags.json").readText()
        val http = mockHttp(response = MockResponse().setBody(remoteConfigResponse))
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(false)

        val sut = getSut(url.toString(), integration = integration, sessionReplay = true)
        remoteConfigExecutor.shutdownAndAwaitTermination()
        sut.stopSessionReplay()

        sut.optOut()
        integration.reset()
        // a remote config delivery is an automatic start path: the hold has to be back by then
        var heldBeforeRemoteConfig: Boolean? = null
        integration.onRemoteConfigDelivered = { heldBeforeRemoteConfig = integration.onStopRequestedCalled }
        sut.optIn()

        assertEquals(true, heldBeforeRemoteConfig)

        sut.close()
    }

    @Test
    fun `optIn starts session replay when launched opted out with it enabled`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(false)
        val myPrefs = PostHogMemoryPreferences()
        myPrefs.setValue(SESSION_REPLAY, emptyMap<String, String>())

        val sut =
            getSut(
                url.toString(),
                optOut = true,
                sessionReplay = true,
                cachePreferences = myPrefs,
                preloadFeatureFlags = false,
                integration = integration,
            )
        sut.optIn()

        assertTrue(integration.startCalled)
        assertEquals(false, integration.resumeCurrent)

        sut.close()
    }

    @Test
    fun `optIn ignores a session replay start made while opted out`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(false)
        val myPrefs = PostHogMemoryPreferences()
        myPrefs.setValue(SESSION_REPLAY, emptyMap<String, String>())

        val sut = getSut(url.toString(), cachePreferences = myPrefs, preloadFeatureFlags = false, integration = integration)
        sut.optOut()
        sut.startSessionReplay()
        integration.reset()
        sut.optIn()

        assertFalse(integration.startCalled)

        sut.close()
    }

    @Test
    fun `optIn does not start session replay when launched opted out with it disabled`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(false)
        val myPrefs = PostHogMemoryPreferences()
        myPrefs.setValue(SESSION_REPLAY, emptyMap<String, String>())

        val sut =
            getSut(url.toString(), optOut = true, cachePreferences = myPrefs, preloadFeatureFlags = false, integration = integration)
        sut.optIn()

        assertFalse(integration.startCalled)

        sut.close()
    }

    @Test
    fun `optIn starts a new session when replay is wanted but its flag holds it off`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(false)

        val sut = getSut(url.toString(), sessionReplay = true, preloadFeatureFlags = false, integration = integration)
        val sessionAtOptOut = sut.getSessionId()

        sut.optOut()
        integration.reset()
        sut.optIn()

        assertFalse(integration.startCalled)
        assertNotEquals(sessionAtOptOut, sut.getSessionId())

        sut.close()
    }

    @Test
    fun `optIn keeps the session when the app stopped replay before opting out`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(false)
        val myPrefs = PostHogMemoryPreferences()
        myPrefs.setValue(SESSION_REPLAY, emptyMap<String, String>())

        val sut =
            getSut(url.toString(), sessionReplay = true, cachePreferences = myPrefs, preloadFeatureFlags = false, integration = integration)
        sut.stopSessionReplay()
        val sessionAtOptOut = sut.getSessionId()

        sut.optOut()
        sut.optIn()

        assertEquals(sessionAtOptOut, sut.getSessionId())

        sut.close()
    }

    @Test
    fun `flags-loaded replay start can't land after a concurrent optOut`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(false)
        val myPrefs = PostHogMemoryPreferences()
        myPrefs.setValue(SESSION_REPLAY, emptyMap<String, String>())

        val sut = getSut(url.toString(), cachePreferences = myPrefs, preloadFeatureFlags = false, integration = integration)
        config.sessionReplay = true
        PostHog::class.java.getDeclaredField("sessionReplayWanted").apply { isAccessible = true }.set(sut, true)
        @Suppress("UNCHECKED_CAST")
        val onFlagsLoaded =
            PostHog::class.java.getDeclaredMethod("internalOnFeatureFlagsLoaded", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
                .invoke(sut, 0) as (Boolean) -> Unit

        // optOut runs while the flags-loaded callback is between reading the handler and starting it
        var optOut: Thread? = null
        integration.onIsActive = {
            if (optOut == null) {
                optOut = thread { sut.optOut() }
                val deadline = System.currentTimeMillis() + 5000
                while (optOut!!.state != Thread.State.BLOCKED && optOut!!.state != Thread.State.TERMINATED) {
                    check(System.currentTimeMillis() < deadline) { "optOut never blocked or finished" }
                    Thread.sleep(1)
                }
            }
        }
        onFlagsLoaded(false)
        optOut!!.join()

        assertTrue(sut.isOptOut())
        assertFalse(integration.isActive())

        sut.close()
    }

    @Test
    fun `concurrent stopSessionReplay and startSessionReplay leave intent matching the recording`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(false)
        val myPrefs = PostHogMemoryPreferences()
        myPrefs.setValue(SESSION_REPLAY, emptyMap<String, String>())

        val sut = getSut(url.toString(), cachePreferences = myPrefs, preloadFeatureFlags = false, integration = integration)
        sut.startSessionReplay()

        // startSessionReplay runs while stopSessionReplay has recorded its intent but not yet stopped
        var start: Thread? = null
        integration.onStop = {
            if (start == null) {
                start = thread { sut.startSessionReplay() }
                val deadline = System.currentTimeMillis() + 5000
                while (start!!.state != Thread.State.BLOCKED && start!!.state != Thread.State.TERMINATED) {
                    check(System.currentTimeMillis() < deadline) { "start never blocked or finished" }
                    Thread.sleep(1)
                }
            }
        }
        sut.stopSessionReplay()
        start!!.join()
        integration.onStop = null
        val recording = integration.isActive()

        sut.optOut()
        integration.reset()
        sut.optIn()

        // optIn restarts replay only if it was still recording, i.e. the start took effect
        assertEquals(recording, integration.startCalled)

        sut.close()
    }

    @Test
    fun `concurrent startSessionReplay and stopSessionReplay leave intent matching the recording`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(false)
        val myPrefs = PostHogMemoryPreferences()
        myPrefs.setValue(SESSION_REPLAY, emptyMap<String, String>())

        val sut = getSut(url.toString(), cachePreferences = myPrefs, preloadFeatureFlags = false, integration = integration)

        // stopSessionReplay runs while startSessionReplay has recorded its intent but not yet started
        var stop: Thread? = null
        integration.onIsActive = {
            if (stop == null) {
                stop = thread { sut.stopSessionReplay() }
                val deadline = System.currentTimeMillis() + 5000
                while (stop!!.state != Thread.State.BLOCKED && stop!!.state != Thread.State.TERMINATED) {
                    check(System.currentTimeMillis() < deadline) { "stop never blocked or finished" }
                    Thread.sleep(1)
                }
            }
        }
        sut.startSessionReplay()
        stop!!.join()
        integration.onIsActive = null
        val recording = integration.isActive()

        sut.optOut()
        integration.reset()
        sut.optIn()

        assertEquals(recording, integration.startCalled)

        sut.close()
    }

    @Test
    fun `optOut applies consent together with its integration transition`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = FakePostHogIntegration()

        val sut = getSut(url.toString(), integration = integration, preloadFeatureFlags = false)
        val setupLock =
            PostHogStateless::class.java.getDeclaredField("setupLock").apply { isAccessible = true }.get(sut)

        val optOut: Thread
        val optIn: Thread
        synchronized(setupLock) {
            optOut = thread { sut.optOut() }
            awaitBlocked(optOut)
            // optOut is waiting to uninstall, so its consent must not be visible yet
            assertFalse(sut.isOptOut())

            optIn = thread { sut.optIn() }
            awaitBlocked(optIn)
        }
        optOut.join()
        optIn.join()

        // whichever ran last, integrations match the final consent
        assertEquals(!sut.isOptOut(), integration.installed)

        sut.close()
    }

    @Test
    fun `optIn does not deadlock while feature flags are loading`() {
        val remoteConfigResponse = File("src/test/resources/json/basic-remote-config.json").readText()
        val http = mockHttp(response = MockResponse().setBody(remoteConfigResponse))
        // hold the /flags response so optIn runs while the remote config load is still in flight
        http.enqueue(MockResponse().setBody(responseFlagsApi).setBodyDelay(1, TimeUnit.SECONDS))
        val url = http.url("/")
        // optIn hands cached surveys to a surveys integration when it reinstalls it
        val surveysIntegration =
            object : PostHogIntegration, PostHogSurveysHandler {
                override fun onReset() {}

                override fun onEvent(
                    event: String,
                    properties: Map<String, Any>?,
                ) {}

                override fun onSurveysLoaded(surveys: List<Survey>) {}
            }

        val sut = getSut(url.toString(), integration = surveysIntegration)
        http.takeRequest()
        http.takeRequest()

        val consent =
            thread {
                sut.optOut()
                sut.optIn()
            }
        consent.join(5000)
        assertFalse(consent.isAlive)

        remoteConfigExecutor.shutdownAndAwaitTermination()
        assertFalse(sut.isOptOut())

        sut.close()
    }

    @Test
    fun `optIn re-applies the cached remote config to reinstalled integrations`() {
        val remoteConfigResponse = File("src/test/resources/json/basic-remote-config-no-flags.json").readText()
        val http = mockHttp(response = MockResponse().setBody(remoteConfigResponse))
        val url = http.url("/")
        val integration = FakePostHogIntegration()

        val sut = getSut(url.toString(), integration = integration)
        remoteConfigExecutor.shutdownAndAwaitTermination()
        assertEquals(1, integration.remoteConfigCount)

        sut.optOut()
        sut.optIn()

        assertEquals(2, integration.remoteConfigCount)

        sut.close()
    }

    private fun awaitBlocked(thread: Thread) {
        val deadline = System.currentTimeMillis() + 5000
        while (thread.state != Thread.State.BLOCKED) {
            check(System.currentTimeMillis() < deadline) { "thread never blocked" }
            Thread.sleep(1)
        }
    }

    @Test
    fun `setup does not install integrations while opted out`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = FakePostHogIntegration()

        val sut = getSut(url.toString(), optOut = true, integration = integration, preloadFeatureFlags = false)

        assertFalse(integration.installed)

        sut.optIn()
        assertTrue(integration.installed)

        sut.close()
    }

    @Test
    fun `optIn and optOut only reinstall integrations when the state changes`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = FakePostHogIntegration()

        val sut = getSut(url.toString(), integration = integration, preloadFeatureFlags = false)

        sut.optIn()
        assertEquals(1, integration.installCount)

        sut.optOut()
        sut.optOut()
        assertEquals(1, integration.uninstallCount)

        sut.close()
    }

    @Test
    fun `remote config does not reach integrations while opted out`() {
        val integration = FakePostHogIntegration()
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        val url = http.url("/")

        val sut = getSut(url.toString(), optOut = true, integration = integration)

        remoteConfigExecutor.shutdownAndAwaitTermination()

        assertEquals(0, integration.remoteConfigCount)

        sut.close()
    }

    @Test
    fun `captures an event`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.capture(
            EVENT,
            DISTINCT_ID,
            props,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
            groups = groups,
        )

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()

        assertEquals(1, http.requestCount)
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        assertEquals("Bearer $PROJECT_TOKEN", request.headers["Authorization"])

        val theEvent = batch.batch.first()
        assertEquals(EVENT, theEvent.event)
        assertEquals(DISTINCT_ID, theEvent.distinctId)
        assertNotNull(theEvent.timestamp)
        assertNotNull(theEvent.uuid)
        assertEquals("value", theEvent.properties!!["prop"] as String)
        assertEquals(userProps, theEvent.properties!!["\$set"])
        assertEquals(userPropsOnce, theEvent.properties!!["\$set_once"])
        assertEquals(groups, theEvent.properties!!["\$groups"])

        sut.close()
    }

    @Test
    fun `capture preserves caller-provided session_id over the session manager`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)
        sut.startSession()
        val managerSessionId = PostHogSessionManager.getActiveSessionId()
        assertNotNull(managerSessionId)

        val callerSessionId = TimeBasedEpochGenerator.generate().toString()
        assertNotEquals(managerSessionId.toString(), callerSessionId)

        sut.capture(
            EVENT,
            DISTINCT_ID,
            properties = mapOf("\$session_id" to callerSessionId),
        )

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val theEvent = captureV1Events(content).first()

        assertEquals(callerSessionId, theEvent["session_id"])

        sut.close()
    }

    @Test
    fun `getter rotation fires session replay handler onSessionIdChanged`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(true)
        val sut = getSut(url.toString(), preloadFeatureFlags = false, integration = integration)

        // Force the manager into an expired state: stamp sessionStartedAt with an old
        // timestamp via setSessionId, then bump the clock back to "now" so the getter's
        // expiry check trips. Foreground so the getter rotates instead of clearing.
        PostHogSessionManager.setAppInBackground(false)
        val twentyFiveHoursMs = 25L * 60 * 60 * 1000
        val realNow = System.currentTimeMillis()
        val fakeDate = TestDateProvider(realNow - twentyFiveHoursMs)
        PostHogSessionManager.setDateProvider(fakeDate)
        PostHogSessionManager.setSessionId(java.util.UUID.randomUUID())
        fakeDate.nowMs = realNow

        // setSessionId may have triggered onSessionIdChanged via other paths during setup;
        // reset before the assertion so we measure the rotation specifically.
        integration.onSessionIdChangedCalled = false

        sut.getSessionId() // triggers getter rotation since we're past 24h

        assertTrue(integration.onSessionIdChangedCalled)

        PostHogSessionManager.setDateProvider(com.posthog.internal.PostHogDeviceDateProvider())
        sut.close()
    }

    private fun screenCaptureInFlightOnRotationBy(capture: (PostHogInterface) -> Unit): Boolean? {
        val http = mockHttp()
        val integration = PostHogSessionReplayHandlerFake(true)
        val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, integration = integration)

        PostHogSessionManager.setAppInBackground(false)
        val realNow = System.currentTimeMillis()
        val fakeDate = TestDateProvider(realNow - 25L * 60 * 60 * 1000)
        PostHogSessionManager.setDateProvider(fakeDate)
        PostHogSessionManager.setSessionId(java.util.UUID.randomUUID())
        fakeDate.nowMs = realNow
        integration.reset()

        capture(sut)
        val pending = integration.screenCaptureInFlightOnSessionIdChanged

        PostHogSessionManager.setDateProvider(com.posthog.internal.PostHogDeviceDateProvider())
        return pending
    }

    @Test
    fun `a screen capture that rotates the session runs the session listener with the screen capture in flight`() {
        assertEquals(true, screenCaptureInFlightOnRotationBy { it.screen("checkout") })
    }

    @Test
    fun `a capture that rotates the session runs the session listener with no screen capture in flight`() {
        assertEquals(false, screenCaptureInFlightOnRotationBy { it.capture("purchase") })
    }

    @Test
    fun `a rotation after a screen capture runs the session listener with no screen capture in flight`() {
        assertEquals(
            false,
            screenCaptureInFlightOnRotationBy {
                PostHogSessionManager.setDateProvider(com.posthog.internal.PostHogDeviceDateProvider())
                it.screen("checkout")
                PostHogSessionManager.setSessionId(java.util.UUID.randomUUID())
            },
        )
    }

    private class TestDateProvider(var nowMs: Long) : com.posthog.internal.PostHogDateProvider {
        override fun currentDate(): java.util.Date = java.util.Date(nowMs)

        override fun addSecondsToCurrentDate(seconds: Int): java.util.Date {
            val cal = java.util.Calendar.getInstance()
            cal.timeInMillis = nowMs
            cal.add(java.util.Calendar.SECOND, seconds)
            return cal.time
        }

        override fun currentTimeMillis(): Long = nowMs

        override fun nanoTime(): Long = System.nanoTime()
    }

    @Test
    fun `capture uses generated distinctId if not given`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.capture(
            EVENT,
            properties = props,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
            groups = groups,
        )

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()

        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()

        assertNotNull(theEvent.distinctId)

        sut.close()
    }

    @Test
    fun `capture feature view`() {
        val http = mockHttp()
        val url = http.url("/")
        val featureFlag = "new_feature"
        val userPropertyKey = PostHogEventName.FEATURE_VIEW.event + "/" + featureFlag

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.captureFeatureView(flag = featureFlag)

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        val properties = theEvent.properties as? Map<*, *>
        val userProperties = properties?.get("\$set") as? Map<*, *>

        assertEquals(PostHogEventName.FEATURE_VIEW.event, theEvent.event)
        assertEquals(featureFlag, properties?.get("feature_flag"))
        assertEquals(null, properties?.get("feature_flag_variant"))
        assertEquals(true, userProperties?.get(userPropertyKey))

        sut.close()
    }

    @Test
    fun `capture feature view adds variant`() {
        val http = mockHttp()
        val url = http.url("/")
        val featureFlag = "new_feature"
        val flagVariant = "variant1"

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.captureFeatureView(flag = featureFlag, flagVariant = flagVariant)

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        val properties = theEvent.properties as? Map<*, *>

        assertEquals(PostHogEventName.FEATURE_VIEW.event, theEvent.event)
        assertEquals(flagVariant, properties?.get("feature_flag_variant"))

        sut.close()
    }

    @Test
    fun `capture feature view gets variant using getFeatureFlag`() {
        val file = File("src/test/resources/json/basic-flags-with-non-active-flags.json")
        val responseFlagsApi = file.readText()
        val http =
            mockHttp(
                response = MockResponse().setBody(responseFlagsApi),
            )
        http.enqueue(MockResponse().setBody(""))
        val url = http.url("/")
        val featureFlag = "splashScreenName"
        val expectedVariant = "SplashV2"
        val userPropertyKey = PostHogEventName.FEATURE_VIEW.event + "/" + featureFlag

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.reloadFeatureFlags()
        remoteConfigExecutor.shutdownAndAwaitTermination()

        http.takeRequest()

        sut.captureFeatureView(flag = featureFlag)

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        val properties = theEvent.properties as? Map<*, *>
        val userProperties = properties?.get("\$set") as? Map<*, *>

        assertEquals(expectedVariant, properties?.get("feature_flag_variant"))
        assertEquals(expectedVariant, userProperties?.get(userPropertyKey))

        sut.close()
    }

    @Test
    fun `capture feature interaction`() {
        val http = mockHttp()
        val url = http.url("/")
        val featureFlag = "new_feature"
        val userPropertyKey = PostHogEventName.FEATURE_INTERACTION.event + "/" + featureFlag

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.captureFeatureInteraction(flag = featureFlag)

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        val properties = theEvent.properties as? Map<*, *>
        val userProperties = properties?.get("\$set") as? Map<*, *>

        assertEquals(PostHogEventName.FEATURE_INTERACTION.event, theEvent.event)
        assertEquals(featureFlag, properties?.get("feature_flag"))
        assertEquals(null, properties?.get("feature_flag_variant"))
        assertEquals(true, userProperties?.get(userPropertyKey))

        sut.close()
    }

    @Test
    fun `capture feature interaction adds variant`() {
        val http = mockHttp()
        val url = http.url("/")
        val featureFlag = "new_feature"
        val flagVariant = "variant1"

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.captureFeatureInteraction(flag = featureFlag, flagVariant = flagVariant)

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        val properties = theEvent.properties as? Map<*, *>

        assertEquals(PostHogEventName.FEATURE_INTERACTION.event, theEvent.event)
        assertEquals(flagVariant, properties?.get("feature_flag_variant"))

        sut.close()
    }

    @Test
    fun `capture feature interaction gets variant using getFeatureFlag`() {
        val file = File("src/test/resources/json/basic-flags-with-non-active-flags.json")
        val responseFlagsApi = file.readText()
        val http =
            mockHttp(
                response = MockResponse().setBody(responseFlagsApi),
            )
        http.enqueue(MockResponse().setBody(""))
        val url = http.url("/")
        val featureFlag = "splashScreenName"
        val expectedVariant = "SplashV2"
        val userPropertyKey = PostHogEventName.FEATURE_INTERACTION.event + "/" + featureFlag

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.reloadFeatureFlags()
        remoteConfigExecutor.shutdownAndAwaitTermination()

        http.takeRequest()

        sut.captureFeatureInteraction(flag = featureFlag)

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        val properties = theEvent.properties as? Map<*, *>
        val userProperties = properties?.get("\$set") as? Map<*, *>

        assertEquals(expectedVariant, properties?.get("feature_flag_variant"))
        assertEquals(expectedVariant, userProperties?.get(userPropertyKey))

        sut.close()
    }

    @Test
    fun `a caller groups map adds to stored groups, and typed groups win per key`() {
        val http = mockHttp()
        val prefs = PostHogMemoryPreferences()
        prefs.setValue(GROUPS, mapOf("org" to "stored", "company" to "stored"))
        val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, cachePreferences = prefs, reloadFeatureFlags = false)

        sut.capture(
            EVENT,
            DISTINCT_ID,
            properties = mapOf("\$groups" to mapOf("company" to "caller", "team" to "t1")),
            groups = mapOf("team" to "typed"),
        )

        queueExecutor.shutdownAndAwaitTermination()

        val properties = serializer.deserialize<PostHogBatchEvent>(http.takeRequest().body.unGzip().reader()).batch.first().properties!!
        assertEquals(mapOf("org" to "stored", "company" to "caller", "team" to "typed"), properties["\$groups"])

        sut.close()
    }

    @Test
    fun `typed per-call values win key by key over the same maps in properties`() {
        val http = mockHttp()
        val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false)

        sut.capture(
            EVENT,
            DISTINCT_ID,
            properties =
                mapOf(
                    "\$set" to mapOf("plan" to "free", "seen" to true),
                    "\$set_once" to mapOf("first" to "a", "source" to "ad"),
                    "\$groups" to mapOf("company" to "caller", "team" to "t1"),
                ),
            userProperties = mapOf("plan" to "pro"),
            userPropertiesSetOnce = mapOf("first" to "b"),
            groups = mapOf("company" to "typed"),
        )

        queueExecutor.shutdownAndAwaitTermination()

        val properties = serializer.deserialize<PostHogBatchEvent>(http.takeRequest().body.unGzip().reader()).batch.first().properties!!
        assertEquals(mapOf("plan" to "pro", "seen" to true), properties["\$set"])
        assertEquals(mapOf("first" to "b", "source" to "ad"), properties["\$set_once"])
        assertEquals(mapOf("company" to "typed", "team" to "t1"), properties["\$groups"])

        sut.close()
    }

    @Test
    fun `drops an event whose name is empty, also after beforeSend`() {
        val http = mockHttp()
        val sut =
            getSut(http.url("/").toString(), preloadFeatureFlags = false, beforeSend = {
                if (it.event == "blanked") it.copy(event = "") else it
            })
        val logger = TestLogger()
        config.logger = logger

        sut.capture("")
        sut.capture("blanked")
        sut.capture(EVENT)

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(1, http.requestCount)
        assertEquals(EVENT, serializer.deserialize<PostHogBatchEvent>(http.takeRequest().body.unGzip().reader()).batch.single().event)
        assertEquals(1, logger.messages.count { it == "Dropping an event with an empty name." })
        assertTrue(logger.messages.none { it.contains("was dropped") })

        sut.close()
    }

    @Test
    fun `captures an event with a custom timestamp`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        val customTimestamp = date // Use the predefined test date from Utils.kt

        sut.capture(
            EVENT,
            DISTINCT_ID,
            timestamp = customTimestamp,
        )

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()

        assertEquals(1, http.requestCount)
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        assertEquals("Bearer $PROJECT_TOKEN", request.headers["Authorization"])

        val theEvent = batch.batch.first()
        assertNotNull(theEvent.timestamp)
        assertNotNull(theEvent.uuid)
        assertEquals(EVENT, theEvent.event)
        assertEquals(DISTINCT_ID, theEvent.distinctId)
        assertEquals(theEvent.timestamp, customTimestamp)

        sut.close()
    }

    @Test
    fun `captures an identify event`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.identify(
            DISTINCT_ID,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
        )

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()

        assertEquals(1, http.requestCount)
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals("\$identify", theEvent.event)
        assertEquals(DISTINCT_ID, theEvent.distinctId)
        assertNotNull(theEvent.properties!!["\$anon_distinct_id"])
        assertEquals(userProps, theEvent.properties!!["\$set"])
        assertEquals(userPropsOnce, theEvent.properties!!["\$set_once"])

        sut.close()
    }

    @Test
    fun `does not capture an identify event with invalid distinct id`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.identify(
            "   ",
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
        )

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(0, http.requestCount)

        sut.close()
    }

    @Test
    fun `does not capture an identify event if identified`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.identify(
            DISTINCT_ID,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
        )

        sut.identify(
            "anotherDistinctId",
        )

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(1, http.requestCount)

        sut.close()
    }

    @Test
    fun `captures a set event if identified`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, flushAt = 2)

        sut.identify(
            DISTINCT_ID,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
        )

        val userProps = mapOf("user1" to "theResult")
        val userPropsOnce = mapOf("logged" to false)

        sut.identify(
            DISTINCT_ID,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
        )

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()

        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.last()

        assertEquals("\$set", theEvent.event)
        assertEquals(userProps, theEvent.properties!!["\$set"])
        assertEquals(userPropsOnce, theEvent.properties!!["\$set_once"])

        sut.close()
    }

    @Test
    fun `does not capture duplicate set event if identify called with same properties`() {
        val http = mockHttp(total = 3)
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, flushAt = 2)

        // First identify - captures $identify event
        sut.identify(
            DISTINCT_ID,
        )

        // Second identify with same distinctId - captures $set event (first time with these props)
        sut.identify(
            DISTINCT_ID,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
        )

        // Third identify with same distinctId and same properties - should NOT capture another $set event
        sut.identify(
            DISTINCT_ID,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
        )

        sut.flush()
        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()

        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        assertEquals(1, http.requestCount)
        // Should only have 2 events: $identify and $set (the duplicate $set should be ignored)
        assertEquals(2, batch.batch.size)
        assertEquals("\$identify", batch.batch[0].event)
        assertEquals("\$set", batch.batch[1].event)

        sut.close()
    }

    @Test
    fun `captures set event after properties change in identify`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, flushAt = 3)

        // First identify
        sut.identify(
            DISTINCT_ID,
        )

        // Second identify with same distinctId - captures $set event
        sut.identify(
            DISTINCT_ID,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
        )

        // Third identify with same distinctId but DIFFERENT properties - should capture another $set event
        val newUserProps = mapOf("different" to "value")
        sut.identify(
            DISTINCT_ID,
            userProperties = newUserProps,
            userPropertiesSetOnce = userPropsOnce,
        )

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()

        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        // Should have 3 events: $identify, $set, $set (different props)
        assertEquals(3, batch.batch.size)
        assertEquals("\$identify", batch.batch[0].event)
        assertEquals("\$set", batch.batch[1].event)
        assertEquals("\$set", batch.batch[2].event)
        assertEquals(newUserProps, batch.batch[2].properties!!["\$set"])

        sut.close()
    }

    @Test
    fun `does not capture a set event if different user`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.identify(
            DISTINCT_ID,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
        )

        val userProps = mapOf("user1" to "theResult")
        val userPropsOnce = mapOf("logged" to false)

        sut.identify(
            "different user",
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
        )

        queueExecutor.shutdownAndAwaitTermination()

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()

        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.last()

        assertEquals(1, batch.batch.size)
        assertEquals("\$identify", theEvent.event)

        sut.close()
    }

    @Test
    fun `captures an identify event post reset`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.identify(
            DISTINCT_ID,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
        )

        sut.reset()

        sut.identify(
            DISTINCT_ID,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
        )

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(2, http.requestCount)

        sut.close()
    }

    @Test
    fun `sets is_identified property for identified user`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.identify(
            DISTINCT_ID,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
        )

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(1, http.requestCount)

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()

        assertTrue(theEvent.properties!!["\$is_identified"] as Boolean)

        sut.close()
    }

    @Test
    fun `sets is_identified property for non identified user`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.capture(
            "test",
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
        )

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(1, http.requestCount)

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()

        assertFalse(theEvent.properties!!["\$is_identified"] as Boolean)

        sut.close()
    }

    @Test
    fun `captures an alias event`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.alias(
            "theAlias",
        )

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()

        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals("\$create_alias", theEvent.event)
        assertNotNull(theEvent.distinctId)
        assertEquals("theAlias", theEvent.properties!!["alias"] as String)
        assertEquals(theEvent.distinctId, theEvent.properties!!["distinct_id"] as String)

        sut.close()
    }

    @Test
    fun `alias does not throw when getAnonymousId throws`() {
        val http = mockHttp()
        val url = http.url("/")
        var aliasEvents = 0

        val config =
            PostHogConfig(PROJECT_TOKEN, url.toString()).apply {
                storagePrefix = tmpDir.newFolder().absolutePath
                preloadFeatureFlags = false
                getAnonymousId = { throw IllegalStateException("id provider unavailable") }
                addBeforeSend { event ->
                    if (event.event == "\$create_alias") aliasEvents++
                    event
                }
            }
        val sut =
            PostHog.withInternal(
                config,
                queueExecutor,
                replayQueueExecutor,
                remoteConfigExecutor,
                cachedEventsExecutor,
                false,
            )

        assertNull(runCatching { sut.alias("theAlias") }.exceptionOrNull())

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(0, aliasEvents)

        sut.close()
        http.shutdown()
    }

    @Test
    fun `beforeSend runs once per capture`() {
        val http = mockHttp()
        val url = http.url("/")
        var calls = 0

        val sut =
            getSut(url.toString(), preloadFeatureFlags = false, beforeSend = {
                calls++
                it
            })

        sut.capture("event")

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(1, calls)

        sut.close()
        http.shutdown()
    }

    @Test
    fun `an event edited by beforeSend is sent as edited`() {
        val http = mockHttp()
        val url = http.url("/")
        var calls = 0

        val sut =
            getSut(url.toString(), preloadFeatureFlags = false, beforeSend = {
                it.copy(distinctId = "hooked-${++calls}")
            })

        sut.capture("event")

        queueExecutor.shutdownAndAwaitTermination()

        val batch = serializer.deserialize<PostHogBatchEvent>(http.takeRequest().body.unGzip().reader())
        assertEquals("hooked-1", batch.batch.first().distinctId)

        sut.close()
        http.shutdown()
    }

    @Test
    fun `an event is dropped when beforeSend opts out`() {
        val http = mockHttp()
        val url = http.url("/")
        lateinit var sut: PostHogInterface

        sut =
            getSut(url.toString(), preloadFeatureFlags = false, beforeSend = {
                sut.optOut()
                it
            })

        sut.capture("event")

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(0, http.requestCount)

        sut.close()
        http.shutdown()
    }

    @Test
    fun `beforeSend sees the minimal feature flag called event`() {
        val file = File("src/test/resources/json/basic-flags-minimal-flag-called-events.json")
        val http = mockHttp(response = MockResponse().setBody(file.readText()))
        http.enqueue(MockResponse().setBody(""))
        val url = http.url("/")
        val seenProperties = mutableListOf<Set<String>>()

        val sut =
            getSut(url.toString(), preloadFeatureFlags = false, beforeSend = {
                if (it.event == "\$feature_flag_called") seenProperties.add(it.properties.orEmpty().keys.toSet())
                it
            })
        sut.register("myCustomProp", "value")

        sut.reloadFeatureFlags()
        remoteConfigExecutor.shutdownAndAwaitTermination()

        sut.getFeatureFlag("IAmInactive")
        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(1, seenProperties.size)
        assertFalse(seenProperties.first().contains("myCustomProp"))

        sut.close()
        http.shutdown()
    }

    @Test
    fun `creates a group`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.group("theType", "theKey", groupProps)

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()

        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals("\$groupidentify", theEvent.event)
        assertNotNull(theEvent.distinctId)
        assertEquals("theType", theEvent.properties!!["\$group_type"] as String)
        assertEquals("theKey", theEvent.properties!!["\$group_key"] as String)
        assertEquals(groupProps, theEvent.properties!!["\$group_set"])

        sut.close()
    }

    @Test
    fun `group identify carries session and identity properties but not groups`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.group("theType", "theKey", groupProps)

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()

        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals("\$groupidentify", theEvent.event)
        assertNotNull(captureV1Events(content).first()["session_id"])
        assertFalse(theEvent.properties!!["\$is_identified"] as Boolean)
        assertFalse(theEvent.properties!!.containsKey("\$groups"))

        sut.close()
    }

    @Test
    fun `merges group`() {
        val http = mockHttp()
        val url = http.url("/")

        val myPrefs = PostHogMemoryPreferences()
        val groups = mutableMapOf("theType2" to "theKey2")
        myPrefs.setValue(GROUPS, groups)
        val sut = getSut(url.toString(), flushAt = 2, preloadFeatureFlags = false, cachePreferences = myPrefs, reloadFeatureFlags = false)

        sut.group("theType", "theKey", groupProps)

        sut.capture("test", groups = mutableMapOf("theType3" to "theKey3"))

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()

        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.last()

        val allGroups = mutableMapOf<String, Any>()
        allGroups.putAll(groups)
        allGroups["theType"] = "theKey"
        allGroups["theType3"] = "theKey3"
        assertEquals(allGroups, theEvent.properties!!["\$groups"])

        sut.close()
    }

    @Test
    fun `registers a property for the next events`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.register("newRegister", true)

        sut.capture(
            EVENT,
            DISTINCT_ID,
            props,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
            groups = groups,
        )

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()

        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()

        assertTrue(theEvent.properties!!["newRegister"] as Boolean)

        sut.close()
    }

    @Test
    fun `fills the SDK library identity as a pair over a registered half`() {
        val http = mockHttp()
        val url = http.url("/")
        val sut = getSut(url.toString(), flushAt = 2, preloadFeatureFlags = false, context = TestPostHogContext())

        sut.register("\$lib", "custom-wrapper")
        sut.capture(EVENT, DISTINCT_ID)
        sut.unregister("\$lib")
        sut.register("\$lib_version", "orphan-version")
        sut.capture(EVENT, DISTINCT_ID)

        queueExecutor.shutdownAndAwaitTermination()

        val batch = serializer.deserialize<PostHogBatchEvent>(http.takeRequest().body.unGzip().reader())
        val identities = batch.batch.map { it.properties!!["\$lib"] to it.properties!!["\$lib_version"] }
        assertEquals(
            listOf<Pair<Any?, Any?>>(
                // another library's name never gets this SDK's version
                "custom-wrapper" to null,
                // a lone version doesn't replace the SDK's own pair
                "posthog-android" to "1.2.3",
            ),
            identities,
        )

        sut.close()
        http.shutdown()
    }

    @Test
    fun `fills the SDK library identity as a pair over a per-call half`() {
        val http = mockHttp()
        val url = http.url("/")
        val sut = getSut(url.toString(), flushAt = 4, preloadFeatureFlags = false, context = TestPostHogContext())

        sut.capture(EVENT, DISTINCT_ID, mapOf("\$lib" to "custom-wrapper"))
        sut.capture(EVENT, DISTINCT_ID, mapOf("\$lib_version" to "orphan-version"))
        sut.capture(EVENT, DISTINCT_ID, mapOf("\$lib" to "posthog-android"))
        sut.capture(EVENT, DISTINCT_ID, mapOf("\$lib" to "custom-wrapper", "\$lib_version" to "9.9.9"))

        queueExecutor.shutdownAndAwaitTermination()

        val batch = serializer.deserialize<PostHogBatchEvent>(http.takeRequest().body.unGzip().reader())
        val identities = batch.batch.map { it.properties!!["\$lib"] to it.properties!!["\$lib_version"] }
        assertEquals(
            listOf<Pair<Any?, Any?>>(
                "custom-wrapper" to null,
                "posthog-android" to "1.2.3",
                // this SDK's own name only gets the missing version
                "posthog-android" to "1.2.3",
                "custom-wrapper" to "9.9.9",
            ),
            identities,
        )

        sut.close()
        http.shutdown()
    }

    @Test
    fun `setAppLanguage sends the normalized language, survives reset and clears`() {
        val http = mockHttp()
        val url = http.url("/")
        val sut = getSut(url.toString(), flushAt = 3, preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.setAppLanguage(" pt_BR ")
        sut.capture(EVENT, DISTINCT_ID)
        sut.reset()
        sut.capture(EVENT, DISTINCT_ID)
        sut.setAppLanguage(null)
        sut.capture(EVENT, DISTINCT_ID)

        queueExecutor.shutdownAndAwaitTermination()

        val batch = serializer.deserialize<PostHogBatchEvent>(http.takeRequest().body.unGzip().reader())
        val languages = batch.batch.map { it.properties!!["\$app_language"] }
        assertEquals(listOf("pt-BR", "pt-BR", null), languages)

        sut.close()
    }

    @Test
    fun `app language prefers registered, then set, then detected`() {
        val http = mockHttp()
        val url = http.url("/")
        val context =
            object : PostHogContext by TestPostHogContext() {
                override fun getDynamicContext() = mapOf("\$app_language" to "en")
            }
        val sut = getSut(url.toString(), flushAt = 3, preloadFeatureFlags = false, reloadFeatureFlags = false, context = context)

        sut.capture(EVENT, DISTINCT_ID)
        sut.setAppLanguage("de")
        sut.capture(EVENT, DISTINCT_ID)
        sut.register("\$app_language", "fr")
        sut.capture(EVENT, DISTINCT_ID)

        queueExecutor.shutdownAndAwaitTermination()

        val batch = serializer.deserialize<PostHogBatchEvent>(http.takeRequest().body.unGzip().reader())
        assertEquals(listOf<Any?>("en", "de", "fr"), batch.batch.map { it.properties!!["\$app_language"] })

        sut.close()
    }

    @Test
    fun `registers ignore internal keys`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.register("version", "123")

        sut.capture(
            EVENT,
            DISTINCT_ID,
            props,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
            groups = groups,
        )

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()

        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()

        assertNull(theEvent.properties!!["version"])

        sut.close()
    }

    @Test
    fun `unregister removes property`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.register("newRegister", true)

        sut.unregister("newRegister")

        sut.capture(
            EVENT,
            DISTINCT_ID,
            props,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
            groups = groups,
        )

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()

        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()

        assertNull(theEvent.properties!!["newRegister"])

        sut.close()
    }

    @Test
    fun `merges properties`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.capture(
            EVENT,
            DISTINCT_ID,
            props,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
            groups = groups,
        )

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()

        assertEquals(1, http.requestCount)
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        assertEquals("Bearer $PROJECT_TOKEN", request.headers["Authorization"])

        val theEvent = batch.batch.first()
        assertEquals(EVENT, theEvent.event)
        assertEquals(DISTINCT_ID, theEvent.distinctId)
        assertNotNull(theEvent.timestamp)
        assertNotNull(theEvent.uuid)
        assertEquals("value", theEvent.properties!!["prop"] as String)
        assertEquals(userProps, theEvent.properties!!["\$set"])
        assertEquals(userPropsOnce, theEvent.properties!!["\$set_once"])
        assertEquals(groups, theEvent.properties!!["\$groups"])

        sut.close()
    }

    @Test
    fun `close not capture events after closing`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.close()

        sut.capture(
            EVENT,
            DISTINCT_ID,
            props,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
            groups = groups,
        )

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(0, http.requestCount)
    }

    @Test
    fun `close flushes pending events before tearing down`() {
        val http = mockHttp()
        val url = http.url("/")

        // flushAt above 1 so the captured event stays queued instead of
        // auto-flushing on capture, and only close() triggers delivery
        val sut = getSut(url.toString(), flushAt = 2, preloadFeatureFlags = false)

        sut.capture(EVENT, DISTINCT_ID)

        sut.close()

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(1, http.requestCount)
    }

    @Test
    fun `reads legacy shared prefs and set distinctId and AnonId`() {
        val http = mockHttp()
        val url = http.url("/")

        val myPrefs = PostHogMemoryPreferences()
        myPrefs.setValue(PROJECT_TOKEN, """{"anonymousId":"anonId","distinctId":"disId"}""")
        val sut = getSut(url.toString(), preloadFeatureFlags = false, cachePreferences = myPrefs)

        sut.capture(
            EVENT,
            properties = props,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
            groups = groups,
        )

        queueExecutor.shutdownAndAwaitTermination()

        assertNull(myPrefs.getValue(PROJECT_TOKEN))

        val request = http.takeRequest()

        assertEquals(1, http.requestCount)
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals("disId", theEvent.distinctId)

        sut.close()
    }

    @Test
    fun `distinctId returns same value after identify`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.identify("myNewDistinctId")

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals("myNewDistinctId", sut.distinctId())
    }

    @Test
    fun `reuse anonymousId when flag reuseAnonymousId is true`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, reuseAnonymousId = true)

        val anonymousId = sut.distinctId()
        sut.reset()

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(anonymousId, sut.distinctId())
    }

    @Test
    fun `anonymousId is not overwritten on re-identify when reuseAnonymousId is true`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, reuseAnonymousId = true)

        val anonymousId = sut.distinctId()
        sut.identify("myDistinctId")
        sut.identify("myNewDistinctId")
        sut.reset()

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(anonymousId, sut.distinctId())
    }

    @Test
    fun `do not link anonymousId on identify when reuseAnonymousId is true`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, reuseAnonymousId = true)

        sut.identify("myDistinctId")

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()

        assertEquals(1, http.requestCount)
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()

        assertNull(theEvent.properties!!["\$anon_distinct_id"])
    }

    @Test
    fun `do not send feature flags called event twice`() {
        val file = File("src/test/resources/json/basic-flags-no-errors.json")
        val responseFlagsApi = file.readText()

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        http.enqueue(
            MockResponse()
                .setBody(""),
        )
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.reloadFeatureFlags()

        remoteConfigExecutor.shutdownAndAwaitTermination()

        // remove from the http queue
        http.takeRequest()

        assertTrue(sut.getFeatureFlag("4535-funnel-bar-viz") as Boolean)

        queueExecutor.awaitExecution()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals("\$feature_flag_called", theEvent.event)

        assertEquals(true, theEvent.properties!!["\$feature/4535-funnel-bar-viz"])

        @Suppress("UNCHECKED_CAST")
        val theFlags = theEvent.properties!!["\$active_feature_flags"] as List<String>
        assertTrue(theFlags.contains("4535-funnel-bar-viz"))

        assertEquals("4535-funnel-bar-viz", theEvent.properties!!["\$feature_flag"])
        assertEquals(true, theEvent.properties!!["\$feature_flag_response"])

        assertTrue(sut.getFeatureFlag("4535-funnel-bar-viz") as Boolean)

        queueExecutor.awaitExecution()

        // just the 2 events
        assertEquals(2, http.requestCount)

        sut.close()
    }

    @Test
    fun `allows for modification of the uuid generation mechanism`() {
        val expected = TimeBasedEpochGenerator.generate()
        val config =
            PostHogConfig(PROJECT_TOKEN, getAnonymousId = {
                assertNotEquals(it, expected, "Expect two unique UUIDs")
                expected
            })
        // now generate an event
        val sut = PostHog.with(config)
        assertEquals(expected.toString(), sut.distinctId(), "It should use the injected uuid instead")
    }

    @Test
    fun `enables debug mode`() {
        val config = PostHogConfig(PROJECT_TOKEN)
        val sut = PostHog.with(config)

        sut.debug(true)

        assertTrue(config.debug)

        sut.close()
    }

    @Test
    fun `disables debug mode`() {
        val config =
            PostHogConfig(PROJECT_TOKEN).apply {
                debug = true
            }
        val sut = PostHog.with(config)

        sut.debug(false)

        assertFalse(config.debug)
    }

    @Test
    fun `reset preserves the push dedupe id`() {
        val http = mockHttp()
        val url = http.url("/")
        val preferences = PostHogMemoryPreferences()
        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, cachePreferences = preferences)

        preferences.setValue(PUSH_OPENED_MESSAGE_IDS, "0:1700000000%abcdef")

        sut.reset()

        // Device state, not user data: clearing it would let a process-death restore be counted as a
        // second tap of the same notification.
        assertEquals("0:1700000000%abcdef", preferences.getValue(PUSH_OPENED_MESSAGE_IDS))

        sut.close()
    }

    @Test
    fun `reset preserves the rejected push key marker`() {
        val http = mockHttp()
        val url = http.url("/")
        val preferences = PostHogMemoryPreferences()
        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, cachePreferences = preferences)

        preferences.setValue(PUSH_SUBSCRIPTION_REJECTED, "phc_key:1700000000")

        sut.reset()

        // A logout does not make an invalid project API key valid, so clearing this would put the
        // device back to re-posting a doomed registration on every launch.
        assertEquals("phc_key:1700000000", preferences.getValue(PUSH_SUBSCRIPTION_REJECTED))

        sut.close()
    }

    @Test
    fun `reset session id when reset is called`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.capture(
            EVENT,
            DISTINCT_ID,
            props,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
            groups = groups,
        )

        queueExecutor.awaitExecution()

        var request = http.takeRequest()

        assertEquals(1, http.requestCount)
        var content = request.body.unGzip()
        var batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        var theEvent = batch.batch.first()
        val currentSessionId = captureV1Events(content).first()["session_id"]
        assertNotNull(currentSessionId)

        sut.reset()

        sut.capture(
            EVENT,
            DISTINCT_ID,
            props,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
            groups = groups,
        )

        queueExecutor.shutdownAndAwaitTermination()

        request = http.takeRequest()

        assertEquals(2, http.requestCount)
        content = request.body.unGzip()
        batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        theEvent = batch.batch.first()
        val newSessionId = captureV1Events(content).first()["session_id"]
        assertNotNull(newSessionId)

        assertTrue(currentSessionId != newSessionId)

        sut.close()
    }

    @Test
    fun `capture snapshot event should set session id`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.capture(
            "\$snapshot",
            DISTINCT_ID,
            props,
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
            groups = groups,
        )

        replayQueueExecutor.awaitExecution()

        val request = http.takeRequest()

        assertEquals(1, http.requestCount)
        val content = request.body.unGzip()
        val batch = serializer.deserialize<List<PostHogEvent>>(content.reader())

        val theEvent = batch.first()
        val currentSessionId = theEvent.properties!!["\$session_id"]
        assertNotNull(currentSessionId)
        assertEquals("\$snapshot", theEvent.event)

        sut.reset()

        sut.close()
    }

    @Test
    fun `reset clears saved survey progress`() {
        val http = mockHttp()
        val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)
        try {
            config.cachePreferences?.setValue(PostHogPreferences.SURVEY_PROGRESS, mapOf("survey" to "saved"))
            sut.reset()
            assertNull(config.cachePreferences?.getValue(PostHogPreferences.SURVEY_PROGRESS))
        } finally {
            sut.close()
            http.shutdown()
        }
    }

    @Test
    fun `reset reloads flags as anon user`() {
        // setup's /config reports no flags, so the only /flags request comes from reset
        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(File("src/test/resources/json/basic-remote-config-no-flags.json").readText()),
            )
        http.enqueue(MockResponse().setBody(responseFlagsApi))
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = true)

        sut.reset()

        remoteConfigExecutor.shutdownAndAwaitTermination()

        assertEquals("/array/${PROJECT_TOKEN}/config", http.takeRequest().path)
        val request = http.takeRequest()
        assertEquals(2, http.requestCount)
        assertEquals("/flags/?v=2", request.path)

        sut.close()
    }

    @Test
    fun `logger uses System out by default`() {
        val http = mockHttp()
        val url = http.url("/")
        val sut = getSut(url.toString())

        assertTrue(config.logger is PostHogPrintLogger)

        sut.close()
    }

    @Test
    fun `isSessionReplayActive returns false if disabled`() {
        val http = mockHttp()
        val url = http.url("/")
        val sut = getSut(url.toString())

        sut.close()

        assertFalse(sut.isSessionReplayActive())
    }

    @Test
    fun `isSessionReplayActive returns false if sessionReplayHandler returns false`() {
        val http = mockHttp()
        val url = http.url("/")
        val sut = getSut(url.toString(), integration = PostHogSessionReplayHandlerFake(false))

        assertFalse(sut.isSessionReplayActive())

        sut.close()
    }

    @Test
    fun `isSessionReplayActive returns false if PostHogSessionManager returns false`() {
        val http = mockHttp()
        val url = http.url("/")
        val sut = getSut(url.toString(), integration = PostHogSessionReplayHandlerFake(true))

        PostHogSessionManager.endSession()

        assertFalse(sut.isSessionReplayActive())

        sut.close()
    }

    @Test
    fun `isSessionReplayActive returns true if session is running`() {
        val http = mockHttp()
        val url = http.url("/")
        val sut = getSut(url.toString(), integration = PostHogSessionReplayHandlerFake(true))

        assertTrue(sut.isSessionReplayActive())

        sut.close()
    }

    @Test
    fun `startSessionReplay does nothing if disabled`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(true)
        val sut = getSut(url.toString(), integration = integration)

        sut.close()

        sut.startSessionReplay()

        assertFalse(integration.startCalled)
    }

    @Test
    fun `startSessionReplay does nothing if isSessionReplayFlagEnabled returns false`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(true)

        val sut = getSut(url.toString(), preloadFeatureFlags = false, integration = integration)

        sut.startSessionReplay()

        assertFalse(integration.startCalled)
    }

    @Test
    fun `startSessionReplay does nothing if sessionReplayHandler returns false`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(true)

        val myPrefs = PostHogMemoryPreferences()
        val sessionReplayConfig = emptyMap<String, String>()
        myPrefs.setValue(SESSION_REPLAY, sessionReplayConfig)

        val sut = getSut(url.toString(), cachePreferences = myPrefs, preloadFeatureFlags = false, integration = integration)

        sut.startSessionReplay()

        assertFalse(integration.startCalled)
    }

    @Test
    fun `startSessionReplay starts session with resumeCurrent`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(false)

        val myPrefs = PostHogMemoryPreferences()
        val sessionReplayConfig = emptyMap<String, String>()
        myPrefs.setValue(SESSION_REPLAY, sessionReplayConfig)

        val sut = getSut(url.toString(), cachePreferences = myPrefs, preloadFeatureFlags = false, integration = integration)

        val currentSessionId = sut.getSessionId()

        sut.startSessionReplay()

        assertEquals(currentSessionId, sut.getSessionId())
        assertTrue(integration.startCalled)
        assertTrue(integration.resumeCurrent == true)
    }

    @Test
    fun `under React Native a refused start request still reaches the replay handler`() {
        PostHogSessionManager.isReactNative = true
        try {
            val http = mockHttp()
            val url = http.url("/")
            val integration = PostHogSessionReplayHandlerFake(false)

            val myPrefs = PostHogMemoryPreferences()
            // the linked flag is missing from the never-loaded flags: the replay flag is off
            myPrefs.setValue(SESSION_REPLAY, mapOf("endpoint" to "/b/", "linkedFlag" to "replay-flag"))

            val sut =
                getSut(
                    url.toString(),
                    preloadFeatureFlags = false,
                    integration = integration,
                    cachePreferences = myPrefs,
                    sessionReplay = true,
                )

            sut.stopSessionReplay()
            assertTrue(integration.onStopRequestedCalled)
            sut.startSessionReplay()

            // the request must reach the handler even though the flag gate refused the start
            assertTrue(integration.onStartRequestedCalled)
            assertFalse(integration.startCalled)
        } finally {
            PostHogSessionManager.isReactNative = false
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `under React Native an opted out start request does not reach the replay handler`() {
        PostHogSessionManager.isReactNative = true
        try {
            val http = mockHttp()
            val url = http.url("/")
            val integration = PostHogSessionReplayHandlerFake(false)

            val myPrefs = PostHogMemoryPreferences()
            myPrefs.setValue(SESSION_REPLAY, mapOf("endpoint" to "/b/"))

            val sut =
                getSut(
                    url.toString(),
                    preloadFeatureFlags = false,
                    integration = integration,
                    cachePreferences = myPrefs,
                    sessionReplay = true,
                )

            sut.stopSessionReplay()
            sut.optOut()
            integration.reset()
            sut.startSessionReplay()

            // opted out, the JS stop must keep holding: the request must not lift it
            assertFalse(integration.onStartRequestedCalled)
            assertFalse(integration.startCalled)
        } finally {
            PostHogSessionManager.isReactNative = false
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `under React Native a flags reload does not restart a recorder JS stopped`() {
        PostHogSessionManager.isReactNative = true
        try {
            val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
            val url = http.url("/")
            val integration = PostHogSessionReplayHandlerFake(false)

            val myPrefs = PostHogMemoryPreferences()
            myPrefs.setValue(SESSION_REPLAY, mapOf("endpoint" to "/b/"))

            val sut =
                getSut(
                    url.toString(),
                    preloadFeatureFlags = false,
                    integration = integration,
                    cachePreferences = myPrefs,
                    sessionReplay = true,
                )

            // Under React Native the native side doesn't create the session; JS hands it over.
            val sessionId = java.util.UUID.randomUUID()
            PostHogSessionManager.setSessionId(sessionId)

            sut.startSessionReplay()
            assertTrue(integration.startCalled)
            sut.stopSessionReplay()
            assertFalse(integration.isActive())

            integration.reset()
            val loaded = CountDownLatch(1)
            sut.reloadFeatureFlags(PostHogFeatureFlagsCallback { loaded.countDown() })
            assertTrue(loaded.await(10, TimeUnit.SECONDS), "Feature flags reload did not finish")

            // The flags-loaded callback must not drive the explicit start and clear the JS stop.
            assertFalse(integration.startCalled)
            assertFalse(integration.isActive())
        } finally {
            PostHogSessionManager.isReactNative = false
            PostHogSessionManager.endSession()
        }
    }

    @Test
    fun `a flags reload notifies the replay handler even when replay is already active`() {
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(false)

        val myPrefs = PostHogMemoryPreferences()
        myPrefs.setValue(SESSION_REPLAY, mapOf("endpoint" to "/b/"))

        val sut =
            getSut(
                url.toString(),
                preloadFeatureFlags = false,
                integration = integration,
                cachePreferences = myPrefs,
                sessionReplay = true,
            )

        sut.startSessionReplay()
        assertTrue(integration.isActive())

        integration.reset()
        val loaded = CountDownLatch(1)
        sut.reloadFeatureFlags(PostHogFeatureFlagsCallback { loaded.countDown() })
        assertTrue(loaded.await(10, TimeUnit.SECONDS), "Feature flags reload did not finish")

        // flags can move the trigger group gates and minimum of a recording that is already running
        assertTrue(integration.onFeatureFlagsLoadedCalled)
        assertFalse(integration.startCalled)

        sut.close()
    }

    @Test
    fun `a flags reload does not restart a recorder the app stopped`() {
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(false)

        val myPrefs = PostHogMemoryPreferences()
        myPrefs.setValue(SESSION_REPLAY, mapOf("endpoint" to "/b/"))

        val sut =
            getSut(
                url.toString(),
                preloadFeatureFlags = false,
                integration = integration,
                cachePreferences = myPrefs,
                sessionReplay = true,
            )

        sut.startSessionReplay()
        assertTrue(integration.startCalled)
        sut.stopSessionReplay()
        assertFalse(integration.isActive())

        integration.reset()
        val loaded = CountDownLatch(1)
        sut.reloadFeatureFlags(PostHogFeatureFlagsCallback { loaded.countDown() })
        assertTrue(loaded.await(10, TimeUnit.SECONDS), "Feature flags reload did not finish")

        assertFalse(integration.startCalled)
        assertFalse(integration.onStartRequestedCalled)

        // the app's next start request starts it again
        sut.startSessionReplay()
        assertTrue(integration.onStartRequestedCalled)
        assertTrue(integration.startCalled)
    }

    @Test
    fun `custom event carries only the required replay debug keys from the replay handler`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = replayHandlerWithFullBundle()
        val sut =
            getSut(url.toString(), sessionReplay = true, preloadFeatureFlags = false, reloadFeatureFlags = false, integration = integration)
        sut.startSession()

        sut.capture(EVENT)

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val props = batch.batch.first().properties!!
        assertEquals("buffering", props["\$recording_status"])
        assertEquals("trigger_pending", props["\$sdk_debug_replay_event_trigger_status"])
        assertEquals("trigger_disabled", props["\$sdk_debug_replay_linked_flag_trigger_status"])
        assertEquals(1, (props["\$sdk_debug_replay_internal_buffer_length"] as Number).toInt())
        assertFalse(props.containsKey("\$sdk_debug_pending_queue_size"))
        assertFalse(props.containsKey("\$sdk_debug_replay_capture_mode"))
        assertFalse(props.containsKey("\$sdk_debug_replay_flush_hold_reason"))
        assertFalse(props.containsKey("\$sdk_debug_replay_pending_trigger_conditions"))
        assertFalse(props.containsKey("\$sdk_debug_session_start"))

        sut.close()
    }

    @Test
    fun `exception event carries debug properties from the replay handler`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration =
            PostHogSessionReplayHandlerFake(false).apply {
                debugProperties =
                    mapOf(
                        "\$recording_status" to "disabled",
                        "\$sdk_debug_replay_capture_mode" to "wireframe",
                    )
            }
        val sut =
            getSut(url.toString(), sessionReplay = true, preloadFeatureFlags = false, reloadFeatureFlags = false, integration = integration)

        sut.captureException(RuntimeException("boom"))

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals("\$exception", theEvent.event)
        assertEquals("disabled", theEvent.properties!!["\$recording_status"])
        assertEquals("wireframe", theEvent.properties!!["\$sdk_debug_replay_capture_mode"])
        assertNotNull(theEvent.properties!!["\$sdk_debug_session_start"])
        assertFalse(theEvent.properties!!.containsKey("\$sdk_debug_pending_queue_size"))
        assertFalse(theEvent.properties!!.containsKey("\$sdk_debug_replay_throttle_delay_ms"))
        assertFalse(theEvent.properties!!.containsKey("\$sdk_debug_current_session_duration"))

        sut.close()
    }

    @Test
    fun `captured event reports disabled recording status when no replay integration is installed`() {
        val http = mockHttp()
        val url = http.url("/")
        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.capture(EVENT)

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals("disabled", theEvent.properties!!["\$recording_status"])
        assertFalse(theEvent.properties!!.containsKey("\$sdk_debug_replay_capture_mode"))

        sut.close()
    }

    @Test
    fun `captured event carries an active recording status verbatim from the replay handler`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration =
            PostHogSessionReplayHandlerFake(true).apply {
                debugProperties =
                    mapOf(
                        "\$recording_status" to "active",
                        "\$sdk_debug_replay_capture_mode" to "screenshot",
                    )
            }
        val sut =
            getSut(url.toString(), sessionReplay = true, preloadFeatureFlags = false, reloadFeatureFlags = false, integration = integration)

        sut.capture(SDK_EVENT)

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals("active", theEvent.properties!!["\$recording_status"])
        assertEquals("screenshot", theEvent.properties!!["\$sdk_debug_replay_capture_mode"])

        sut.close()
    }

    @Test
    fun `caller and registered properties win over debug properties of the same name`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration =
            PostHogSessionReplayHandlerFake(true).apply {
                debugProperties = mapOf("\$recording_status" to "active")
            }
        val sut =
            getSut(url.toString(), sessionReplay = true, preloadFeatureFlags = false, reloadFeatureFlags = false, integration = integration)
        sut.register("\$recording_status", "registered")
        sut.register("\$sdk_debug_replay_event_trigger_status", "registered")

        sut.capture(EVENT, properties = mapOf("\$recording_status" to "caller", "\$sdk_debug_pending_queue_size" to -1))

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals("caller", theEvent.properties!!["\$recording_status"])
        assertEquals("registered", theEvent.properties!!["\$sdk_debug_replay_event_trigger_status"])
        assertEquals(-1, (theEvent.properties!!["\$sdk_debug_pending_queue_size"] as Number).toInt())

        sut.close()
    }

    @Test
    fun `snapshot event carries none of the debug properties`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(true)

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, integration = integration)

        sut.capture(
            "\$snapshot",
            DISTINCT_ID,
            props,
        )

        replayQueueExecutor.awaitExecution()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<List<PostHogEvent>>(content.reader())

        val theEvent = batch.first()
        assertEquals("\$snapshot", theEvent.event)
        assertFalse(theEvent.properties!!.containsKey("\$recording_status"))
        assertFalse(theEvent.properties!!.containsKey("\$sdk_debug_session_start"))
        assertFalse(theEvent.properties!!.containsKey("\$sdk_debug_current_session_duration"))
        assertFalse(theEvent.properties!!.containsKey("\$sdk_debug_pending_queue_size"))

        sut.close()
    }

    @Test
    fun `event is still captured and error key is set when debugProperties throws`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration =
            PostHogSessionReplayHandlerFake(true).apply {
                throwOnDebugProperties = true
            }
        val sut =
            getSut(url.toString(), sessionReplay = true, preloadFeatureFlags = false, reloadFeatureFlags = false, integration = integration)

        sut.capture(SDK_EVENT)

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals(SDK_EVENT, theEvent.event)
        assertNotNull(theEvent.properties!!["\$sdk_debug_error_capturing_properties"])
        assertFalse(theEvent.properties!!.containsKey("\$recording_status"))
        // The session and queue keys do not come from the replay handler, so they survive its throw.
        assertNotNull(theEvent.properties!!["\$sdk_debug_session_start"])
        assertFalse(theEvent.properties!!.containsKey("\$sdk_debug_pending_queue_size"))

        sut.close()
    }

    private fun replayHandlerWithFullBundle(): PostHogSessionReplayHandlerFake =
        PostHogSessionReplayHandlerFake(false).apply {
            debugProperties =
                mapOf(
                    "\$recording_status" to "buffering",
                    "\$sdk_debug_replay_event_trigger_status" to "trigger_pending",
                    "\$sdk_debug_replay_linked_flag_trigger_status" to "trigger_disabled",
                    "\$sdk_debug_replay_internal_buffer_length" to 1,
                    "\$sdk_debug_replay_flush_hold_reason" to "awaiting_remote_config",
                    "\$sdk_debug_replay_pending_trigger_conditions" to listOf("event_trigger"),
                    "\$sdk_debug_replay_capture_mode" to "wireframe",
                )
        }

    private fun capturedEvents(http: MockWebServer): List<PostHogEvent> {
        queueExecutor.shutdownAndAwaitTermination()
        return serializer.deserialize<PostHogBatchEvent>(http.takeRequest().body.unGzip().reader())!!.batch
    }

    private val PostHogEvent.carriesReplayDebugBundle: Boolean
        get() = properties!!.containsKey("\$sdk_debug_replay_capture_mode")

    private fun replayDebugSut(
        http: MockWebServer,
        flushAt: Int,
        beforeSend: PostHogBeforeSend? = null,
    ): PostHogInterface =
        getSut(
            http.url("/").toString(),
            flushAt = flushAt,
            preloadFeatureFlags = false,
            reloadFeatureFlags = false,
            integration = replayHandlerWithFullBundle(),
            beforeSend = beforeSend,
            sessionReplay = true,
        )

    private fun assertReplayOffShape(props: Map<String, Any>) {
        assertEquals("disabled", props["\$recording_status"])
        assertTrue(
            props.keys.none { it.startsWith("\$sdk_debug_replay_") },
            "unexpected replay keys: ${props.keys.filter { it.startsWith("\$sdk_debug_replay_") }}",
        )
        assertFalse(props.containsKey("\$sdk_debug_session_start"))
        assertFalse(props.containsKey("\$sdk_debug_pending_queue_size"))
    }

    private fun assertReplayDebugKeysKept(props: Map<String, Any>) {
        assertEquals("buffering", props["\$recording_status"])
        assertEquals("trigger_pending", props["\$sdk_debug_replay_event_trigger_status"])
        assertEquals("trigger_disabled", props["\$sdk_debug_replay_linked_flag_trigger_status"])
        assertNotNull(props["\$sdk_debug_replay_internal_buffer_length"])
        assertFalse(props.containsKey("\$sdk_debug_pending_queue_size"))
    }

    private fun replayRemoteConfigServer(
        configBody: String,
        release: CountDownLatch? = null,
    ): MockWebServer {
        val http = httpServers.create()
        http.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path?.endsWith("/config") == true) {
                        release?.await()
                        return MockResponse().setBody(configBody)
                    }
                    return MockResponse().setBody("")
                }
            }
        http.start()
        return http
    }

    private fun capturedBatchEvents(http: MockWebServer): List<PostHogEvent> {
        queueExecutor.shutdownAndAwaitTermination()
        while (true) {
            val request = assertNotNull(http.takeRequest(5, TimeUnit.SECONDS))
            if (request.path!!.contains("/i/v1/analytics/events")) {
                return serializer.deserialize<PostHogBatchEvent>(request.body.unGzip().reader())!!.batch
            }
        }
    }

    private fun replayRemoteConfigSut(http: MockWebServer): PostHogInterface =
        getSut(
            http.url("/").toString(),
            preloadFeatureFlags = false,
            integration = replayHandlerWithFullBundle(),
            reloadFeatureFlags = true,
            sessionReplay = true,
        ).also { remoteConfigExecutor.shutdownAndAwaitTermination() }

    @Test
    fun `replay disabled in config sends only recording status`() {
        val http = mockHttp()
        val sut =
            getSut(
                http.url("/").toString(),
                flushAt = 2,
                preloadFeatureFlags = false,
                reloadFeatureFlags = false,
                integration = replayHandlerWithFullBundle(),
            )
        sut.startSession()

        sut.capture(EVENT)
        sut.capture(SDK_EVENT)

        capturedEvents(http).forEach { assertReplayOffShape(it.properties!!) }

        sut.close()
    }

    @Test
    fun `explicit stopSessionReplay sends only recording status`() {
        val http = mockHttp()
        val sut = replayDebugSut(http, flushAt = 1)
        sut.startSession()
        sut.stopSessionReplay()

        sut.capture(SDK_EVENT)

        assertReplayOffShape(capturedEvents(http).first().properties!!)

        sut.close()
    }

    @Test
    fun `remote Boolean false sends only recording status`() {
        val http = replayRemoteConfigServer("""{"sessionRecording": false}""")
        val sut = replayRemoteConfigSut(http)
        sut.startSession()

        sut.capture(SDK_EVENT)

        assertReplayOffShape(capturedBatchEvents(http).first().properties!!)

        sut.close()
    }

    @Test
    fun `quota limited sends only recording status`() {
        val http =
            replayRemoteConfigServer("""{"sessionRecording": {"endpoint": "/s/"}, "quotaLimited": ["mobile_recordings"]}""")
        val sut = replayRemoteConfigSut(http)
        sut.startSession()

        sut.capture(SDK_EVENT)

        assertReplayOffShape(capturedBatchEvents(http).first().properties!!)

        sut.close()
    }

    @Test
    fun `remote Boolean false keeps replay debug keys until the running recorder stops`() {
        val http = replayRemoteConfigServer("""{"sessionRecording": false}""")
        val handler = replayHandlerWithFullBundle()
        val sut =
            getSut(
                http.url("/").toString(),
                flushAt = 2,
                preloadFeatureFlags = false,
                integration = handler,
                reloadFeatureFlags = true,
                sessionReplay = true,
            )
        remoteConfigExecutor.awaitExecution()
        sut.startSession()
        handler.start(resumeCurrent = false)
        assertTrue(sut.isSessionReplayActive())

        sut.capture(SDK_EVENT)
        handler.stop()
        sut.capture(SDK_EVENT)

        val events = capturedBatchEvents(http)
        assertReplayDebugKeysKept(events[0].properties!!)
        assertReplayOffShape(events[1].properties!!)

        sut.close()
    }

    @Test
    fun `remote config without a sessionRecording key sends only recording status`() {
        val http = replayRemoteConfigServer("""{"hasFeatureFlags": false}""")
        val sut = replayRemoteConfigSut(http)
        sut.startSession()

        sut.capture(SDK_EVENT)

        assertReplayOffShape(capturedBatchEvents(http).first().properties!!)

        sut.close()
    }

    private fun sequencedRemoteConfigServer(vararg configBodies: String): MockWebServer {
        val configCalls = AtomicInteger()
        val http = httpServers.create()
        http.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path?.endsWith("/config") == true) {
                        val index = configCalls.getAndIncrement().coerceAtMost(configBodies.lastIndex)
                        return MockResponse().setBody(configBodies[index])
                    }
                    return MockResponse().setBody("")
                }
            }
        http.start()
        return http
    }

    private fun reloadRemoteConfig(sut: PostHogInterface) {
        config.remoteConfigHolder!!.loadRemoteConfig(sut.distinctId(), anonymousId = null, groups = null)
        remoteConfigExecutor.awaitExecution()
    }

    private fun assertRemoteOffThenOnRestoresReplayDebugKeys(
        offConfig: String,
        onConfig: String,
    ) {
        val http = sequencedRemoteConfigServer(offConfig, onConfig)
        val sut =
            getSut(
                http.url("/").toString(),
                flushAt = 2,
                preloadFeatureFlags = false,
                integration = replayHandlerWithFullBundle(),
                reloadFeatureFlags = true,
                sessionReplay = true,
            )
        remoteConfigExecutor.awaitExecution()
        sut.startSession()

        sut.capture(SDK_EVENT)
        reloadRemoteConfig(sut)
        sut.capture(SDK_EVENT)

        val events = capturedBatchEvents(http)
        assertEquals(2, events.size)
        assertReplayOffShape(events[0].properties!!)
        assertReplayDebugKeysKept(events[1].properties!!)

        sut.close()
    }

    @Test
    fun `remote replay off then on restores replay debug keys`() {
        assertRemoteOffThenOnRestoresReplayDebugKeys(
            offConfig = """{"sessionRecording": false}""",
            onConfig = """{"sessionRecording": {"endpoint": "/s/"}}""",
        )
    }

    @Test
    fun `lifted quota limit restores replay debug keys`() {
        assertRemoteOffThenOnRestoresReplayDebugKeys(
            offConfig = """{"sessionRecording": {"endpoint": "/s/"}, "quotaLimited": ["mobile_recordings"]}""",
            onConfig = """{"sessionRecording": {"endpoint": "/s/"}}""",
        )
    }

    @Test
    fun `no remote config yet keeps replay debug keys`() {
        val http = mockHttp()
        val sut = replayDebugSut(http, flushAt = 1)
        sut.startSession()

        sut.capture(SDK_EVENT)

        assertReplayDebugKeysKept(capturedEvents(http).first().properties!!)

        sut.close()
    }

    @Test
    fun `sampled out session keeps replay debug keys`() {
        val http = replayRemoteConfigServer("""{"sessionRecording": {"endpoint": "/s/", "sampleRate": 0}}""")
        val sut = replayRemoteConfigSut(http)
        sut.startSession()

        sut.capture(SDK_EVENT)

        assertReplayDebugKeysKept(capturedBatchEvents(http).first().properties!!)

        sut.close()
    }

    @Test
    fun `linked flag pending keeps replay debug keys`() {
        val http = replayRemoteConfigServer("""{"sessionRecording": {"endpoint": "/s/", "linkedFlag": "replay-flag"}}""")
        val sut = replayRemoteConfigSut(http)
        sut.startSession()

        sut.capture(SDK_EVENT)

        assertReplayDebugKeysKept(capturedBatchEvents(http).first().properties!!)

        sut.close()
    }

    @Test
    fun `event trigger pending keeps replay debug keys`() {
        val http = replayRemoteConfigServer("""{"sessionRecording": {"endpoint": "/s/", "eventTriggers": ["checkout"]}}""")
        val sut = replayRemoteConfigSut(http)
        sut.startSession()

        sut.capture(SDK_EVENT)

        assertReplayDebugKeysKept(capturedBatchEvents(http).first().properties!!)

        sut.close()
    }

    // sessionReplay is false and the first /config is held until beforeConfig has run
    private fun replayAfterFirstRemoteConfig(beforeConfig: (PostHogInterface) -> Unit): PostHogInterface {
        val release = CountDownLatch(1)
        val http = replayRemoteConfigServer("""{"sessionRecording": {"endpoint": "/s/"}}""", release)
        val sut =
            getSut(
                http.url("/").toString(),
                preloadFeatureFlags = false,
                integration = PostHogSessionReplayHandlerFake(false),
                reloadFeatureFlags = true,
            )
        beforeConfig(sut)
        release.countDown()
        remoteConfigExecutor.shutdownAndAwaitTermination()
        return sut
    }

    @Test
    fun `startSessionReplay before the first remote config starts once it arrives`() {
        val sut = replayAfterFirstRemoteConfig { it.startSessionReplay() }

        assertTrue(sut.isSessionReplayActive())

        sut.close()
    }

    @Test
    fun `first remote config does not start replay that was never requested`() {
        val sut = replayAfterFirstRemoteConfig { }

        assertFalse(sut.isSessionReplayActive())

        sut.close()
    }

    @Test
    fun `stopSessionReplay before the first remote config cancels the pending start`() {
        val sut =
            replayAfterFirstRemoteConfig {
                it.startSessionReplay()
                it.stopSessionReplay()
            }

        assertFalse(sut.isSessionReplayActive())

        sut.close()
    }

    @Test
    fun `optOut before the first remote config cancels the pending start`() {
        val sut =
            replayAfterFirstRemoteConfig {
                it.startSessionReplay()
                it.optOut()
            }

        assertFalse(sut.isSessionReplayActive())

        sut.close()
    }

    @Test
    fun `awaiting first remote config keeps replay debug keys`() {
        val release = CountDownLatch(1)
        val http = replayRemoteConfigServer("""{"sessionRecording": false}""", release)
        val sut =
            getSut(
                http.url("/").toString(),
                preloadFeatureFlags = false,
                integration = replayHandlerWithFullBundle(),
                reloadFeatureFlags = true,
                sessionReplay = true,
            )
        sut.startSession()

        try {
            sut.capture(SDK_EVENT)

            val props = capturedBatchEvents(http).first().properties!!
            assertReplayDebugKeysKept(props)
            assertEquals("awaiting_remote_config", props["\$sdk_debug_replay_flush_hold_reason"])
        } finally {
            release.countDown()
        }

        sut.close()
    }

    @Test
    fun `manual start while sessionReplay false keeps replay debug keys`() {
        val http = mockHttp()
        val sut =
            getSut(
                http.url("/").toString(),
                preloadFeatureFlags = false,
                reloadFeatureFlags = false,
                integration = replayHandlerWithFullBundle(),
            )
        sut.startSession()
        sut.startSessionReplay()

        sut.capture(SDK_EVENT)

        assertReplayDebugKeysKept(capturedEvents(http).first().properties!!)

        sut.close()
    }

    @Test
    fun `restart after stop restores replay debug keys`() {
        val http = mockHttp()
        val sut = replayDebugSut(http, flushAt = 2)
        sut.startSession()

        sut.stopSessionReplay()
        sut.capture(SDK_EVENT)
        sut.startSessionReplay()
        sut.capture(SDK_EVENT)

        val events = capturedEvents(http)
        assertReplayOffShape(events[0].properties!!)
        assertReplayDebugKeysKept(events[1].properties!!)
        assertTrue(events[1].carriesReplayDebugBundle)
        assertNotNull(events[1].properties!!["\$sdk_debug_session_start"])

        sut.close()
    }

    @Test
    fun `restarting replay after stop restores replay debug keys`() {
        val http = httpServers.create()
        http.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.endsWith("/config") -> MockResponse().setBody("""{"sessionRecording": {"endpoint": "/s/"}}""")
                        path.contains("/flags") -> MockResponse().setBody("""{"featureFlags": {}, "featureFlagPayloads": {}}""")
                        else -> MockResponse().setBody("")
                    }
                }
            }
        http.start()
        val handler = replayHandlerWithFullBundle()
        val sut =
            getSut(
                http.url("/").toString(),
                flushAt = 2,
                preloadFeatureFlags = false,
                integration = handler,
                reloadFeatureFlags = true,
                sessionReplay = true,
            )
        remoteConfigExecutor.awaitExecution()
        sut.startSession()

        sut.stopSessionReplay()
        sut.capture(SDK_EVENT)
        // an explicit stop holds through flags reloads, so the app restarts it
        sut.startSessionReplay()
        remoteConfigExecutor.awaitExecution()
        assertTrue(sut.isSessionReplayActive())
        sut.capture(SDK_EVENT)

        val events = capturedBatchEvents(http)
        assertReplayOffShape(events[0].properties!!)
        assertReplayDebugKeysKept(events[1].properties!!)

        sut.close()
    }

    @Test
    fun `optIn after optOut restores replay debug keys`() {
        val http = mockHttp()
        val sut = replayDebugSut(http, flushAt = 1)
        sut.optOut()
        sut.optIn()
        sut.startSession()

        sut.capture(SDK_EVENT)

        assertReplayDebugKeysKept(capturedEvents(http).first().properties!!)

        sut.close()
    }

    @Test
    fun `off state does not consume the debug bundle window`() {
        val http = mockHttp()
        val clock = TestDateProvider(System.currentTimeMillis())
        val sut = replayDebugSut(http, flushAt = 3)
        config.dateProvider = clock
        sut.startSession()

        sut.stopSessionReplay()
        sut.capture(SDK_EVENT)
        clock.nowMs += 1_000
        sut.capture(SDK_EVENT)
        clock.nowMs += 1_000
        sut.startSessionReplay()
        sut.capture(SDK_EVENT)

        val events = capturedEvents(http)
        assertEquals(listOf(false, false, true), events.map { it.carriesReplayDebugBundle })
        assertReplayOffShape(events[0].properties!!)
        assertReplayOffShape(events[1].properties!!)
        assertReplayDebugKeysKept(events[2].properties!!)

        sut.close()
    }

    @Test
    fun `pending queue size is attached only once the queue reaches flushAt`() {
        val http = mockHttp()
        val sut = getSut(http.url("/").toString(), flushAt = 3, preloadFeatureFlags = false, reloadFeatureFlags = false)

        repeat(3) { sut.capture(EVENT) }

        val events = capturedEvents(http)
        assertEquals(listOf(false, false, false), events.map { it.properties!!.containsKey("\$sdk_debug_pending_queue_size") })

        sut.close()
    }

    @Test
    fun `a backed-up queue reports its size on the next event`() {
        val http = mockHttp()
        val sut = getSut(http.url("/").toString(), flushAt = 3, preloadFeatureFlags = false, reloadFeatureFlags = false)
        var connected = false
        config.networkStatus =
            object : PostHogNetworkStatus {
                override fun isConnected(): Boolean = connected
            }

        repeat(3) { sut.capture(EVENT) }
        queueExecutor.awaitExecution()
        assertEquals(0, http.requestCount)
        sut.capture(EVENT)

        connected = true
        sut.flush()
        val events = capturedEvents(http)
        assertEquals(listOf(null, null, null, 3), events.map { it.properties!!["\$sdk_debug_pending_queue_size"] })

        sut.close()
    }

    @Test
    fun `replay debug bundle is attached at most once every 30 seconds while required keys stay on every event`() {
        val http = mockHttp()
        val clock = TestDateProvider(System.currentTimeMillis())
        val sut = replayDebugSut(http, flushAt = 3)
        config.dateProvider = clock

        sut.capture(SDK_EVENT)
        clock.nowMs += 29_000
        sut.capture(SDK_EVENT)
        clock.nowMs += 1_000
        sut.capture(SDK_EVENT)

        val events = capturedEvents(http)
        assertEquals(listOf(true, false, true), events.map { it.carriesReplayDebugBundle })
        events.forEach {
            assertEquals("buffering", it.properties!!["\$recording_status"])
            assertEquals("trigger_pending", it.properties!!["\$sdk_debug_replay_event_trigger_status"])
            assertEquals("trigger_disabled", it.properties!!["\$sdk_debug_replay_linked_flag_trigger_status"])
            assertNotNull(it.properties!!["\$sdk_debug_replay_internal_buffer_length"])
            assertFalse(it.properties!!.containsKey("\$sdk_debug_pending_queue_size"))
        }

        sut.close()
    }

    @Test
    fun `replay debug bundle follows the wall clock, not a future event timestamp`() {
        val http = mockHttp()
        val clock = TestDateProvider(System.currentTimeMillis())
        val sut = replayDebugSut(http, flushAt = 3)
        config.dateProvider = clock

        sut.capture(SDK_EVENT, timestamp = Date(clock.nowMs + 60 * 60 * 1000))
        clock.nowMs += 30_000
        sut.capture(SDK_EVENT, timestamp = Date(clock.nowMs))
        clock.nowMs += 1_000
        sut.capture(SDK_EVENT, timestamp = Date(clock.nowMs))

        assertEquals(listOf(true, true, false), capturedEvents(http).map { it.carriesReplayDebugBundle })

        sut.close()
    }

    @Test
    fun `replay debug window stays shut when the wall clock moves backwards until it catches up`() {
        val http = mockHttp()
        val clock = TestDateProvider(System.currentTimeMillis())
        val sut = replayDebugSut(http, flushAt = 3)
        config.dateProvider = clock

        sut.capture(SDK_EVENT)
        clock.nowMs -= 60_000
        sut.capture(SDK_EVENT)
        clock.nowMs += 90_000
        sut.capture(SDK_EVENT)

        assertEquals(listOf(true, false, true), capturedEvents(http).map { it.carriesReplayDebugBundle })

        sut.close()
    }

    @Test
    fun `feature flag called and custom events carry the required replay keys but never the bundle, and do not arm the window`() {
        val http = mockHttp()
        val clock = TestDateProvider(System.currentTimeMillis())
        val sut = replayDebugSut(http, flushAt = 3)
        config.dateProvider = clock

        sut.capture(PostHogEventName.FEATURE_FLAG_CALLED.event, properties = mapOf("\$feature_flag" to "flag"))
        sut.capture(EVENT)
        clock.nowMs += 1_000
        sut.capture(SDK_EVENT)

        val events = capturedEvents(http)
        assertEquals(listOf(false, false, true), events.map { it.carriesReplayDebugBundle })
        events.forEach {
            assertEquals("buffering", it.properties!!["\$recording_status"])
            assertFalse(it.properties!!.containsKey("\$sdk_debug_pending_queue_size"))
        }

        sut.close()
    }

    @Test
    fun `an event dropped by beforeSend releases its claim without starting the window`() {
        val http = mockHttp()
        val clock = TestDateProvider(System.currentTimeMillis())
        val sut = replayDebugSut(http, flushAt = 2, beforeSend = { if (it.event == "\$dropped") null else it })
        config.dateProvider = clock

        sut.capture("\$dropped")
        sut.capture(SDK_EVENT)
        clock.nowMs += 1_000
        sut.capture(SDK_EVENT)

        val events = capturedEvents(http)
        assertEquals(listOf(SDK_EVENT, SDK_EVENT), events.map { it.event })
        assertEquals(listOf(true, false), events.map { it.carriesReplayDebugBundle })

        sut.close()
    }

    @Test
    fun `an event without the bundle does not consume the window when the interval elapses mid-capture`() {
        val http = mockHttp()
        val clock = TestDateProvider(System.currentTimeMillis())
        val sut =
            replayDebugSut(http, flushAt = 3, beforeSend = {
                if (it.event == "\$inside") clock.nowMs += 6_000
                it
            })
        config.dateProvider = clock

        sut.capture("\$first")
        clock.nowMs += 29_000
        sut.capture("\$inside")
        clock.nowMs += 1_000
        sut.capture("\$after")

        assertEquals(listOf(true, false, true), capturedEvents(http).map { it.carriesReplayDebugBundle })

        sut.close()
    }

    @Test
    fun `a deduplicated identify set does not arm the window`() {
        val http = mockHttp()
        val clock = TestDateProvider(System.currentTimeMillis())
        val sut = replayDebugSut(http, flushAt = 4)
        config.dateProvider = clock

        sut.identify("user_dedup")
        clock.nowMs += 31_000
        sut.identify("user_dedup", userProperties = mapOf("name" to "John"))
        clock.nowMs += 31_000
        sut.identify("user_dedup", userProperties = mapOf("name" to "John"))
        sut.capture("\$after")
        clock.nowMs += 1_000
        sut.capture("\$throttled")

        val events = capturedEvents(http)
        assertEquals(listOf("\$identify", "\$set", "\$after", "\$throttled"), events.map { it.event })
        assertEquals(listOf(true, true, true, false), events.map { it.carriesReplayDebugBundle })

        sut.close()
    }

    @Test
    fun `an SDK event captured from inside beforeSend does not also carry the bundle`() {
        val http = mockHttp()
        lateinit var sut: PostHogInterface
        sut =
            replayDebugSut(http, flushAt = 2, beforeSend = {
                if (it.event == "\$outer") sut.capture("\$inner")
                it
            })

        sut.capture("\$outer")

        val carriers = capturedEvents(http).filter { it.carriesReplayDebugBundle }
        assertEquals(listOf("\$outer"), carriers.map { it.event })

        sut.close()
    }

    @Test
    fun `an SDK event renamed by beforeSend still carries the bundle and consumes the window`() {
        val http = mockHttp()
        val clock = TestDateProvider(System.currentTimeMillis())
        val sut = replayDebugSut(http, flushAt = 2, beforeSend = { if (it.event == "\$renamed") it.copy(event = "custom name") else it })
        config.dateProvider = clock

        sut.capture("\$renamed")
        clock.nowMs += 1_000
        sut.capture("\$after")

        val events = capturedEvents(http)
        assertEquals(listOf("custom name", "\$after"), events.map { it.event })
        assertEquals(listOf(true, false), events.map { it.carriesReplayDebugBundle })

        sut.close()
    }

    @Test
    fun `a custom event renamed to an SDK name by beforeSend carries no bundle and does not consume the window`() {
        val http = mockHttp()
        val clock = TestDateProvider(System.currentTimeMillis())
        val sut = replayDebugSut(http, flushAt = 2, beforeSend = { if (it.event == "custom name") it.copy(event = "\$renamed") else it })
        config.dateProvider = clock

        sut.capture("custom name")
        clock.nowMs += 1_000
        sut.capture("\$after")

        val events = capturedEvents(http)
        assertEquals(listOf("\$renamed", "\$after"), events.map { it.event })
        assertEquals(listOf(false, true), events.map { it.carriesReplayDebugBundle })

        sut.close()
    }

    @Test
    fun `the replay debug window starts when the event is accepted, not while beforeSend runs`() {
        val http = mockHttp()
        val clock = TestDateProvider(System.currentTimeMillis())
        val sut =
            replayDebugSut(http, flushAt = 2, beforeSend = {
                if (it.event == "\$slow") clock.nowMs += 31_000
                it
            })
        config.dateProvider = clock

        sut.capture("\$slow")
        sut.capture("\$next")

        assertEquals(listOf(true, false), capturedEvents(http).map { it.carriesReplayDebugBundle })

        sut.close()
    }

    @Test
    fun `an outstanding claim does not expire while beforeSend outlasts the interval`() {
        val http = mockHttp()
        val clock = TestDateProvider(System.currentTimeMillis())
        lateinit var sut: PostHogInterface
        var nested = false
        sut =
            replayDebugSut(http, flushAt = 2, beforeSend = {
                if (it.event == "\$slow" && !nested) {
                    nested = true
                    clock.nowMs += 31_000
                    sut.capture("\$inner")
                }
                it
            })
        config.dateProvider = clock

        sut.capture("\$slow")

        val carriers = capturedEvents(http).filter { it.carriesReplayDebugBundle }
        assertEquals(listOf("\$slow"), carriers.map { it.event })

        sut.close()
    }

    @Test
    fun `a claimer routed to the replay queue as a snapshot releases its claim`() {
        val http = mockHttp()
        val clock = TestDateProvider(System.currentTimeMillis())
        val sut =
            replayDebugSut(http, flushAt = 2, beforeSend = {
                if (it.event == "\$becomes_snapshot") it.copy(event = PostHogEventName.SNAPSHOT.event) else it
            })
        config.dateProvider = clock

        sut.capture("\$becomes_snapshot")
        sut.capture(SDK_EVENT)
        clock.nowMs += 1_000
        sut.capture(SDK_EVENT)

        assertEquals(listOf(true, false), capturedEvents(http).map { it.carriesReplayDebugBundle })

        sut.close()
    }

    @Test
    fun `no internal replay debug state reaches a queued event`() {
        val http = mockHttp()
        val sut = replayDebugSut(http, flushAt = 1)

        sut.capture(SDK_EVENT)

        val props = capturedEvents(http).single().properties!!
        assertTrue(props.keys.none { it.startsWith("\$__") }, "unexpected internal keys: ${props.keys}")

        sut.close()
    }

    @Test
    fun `closing the SDK clears the replay debug window`() {
        val http = mockHttp()
        val clock = TestDateProvider(System.currentTimeMillis())
        val sut = replayDebugSut(http, flushAt = 2)
        config.dateProvider = clock

        sut.capture(SDK_EVENT)
        sut.capture(SDK_EVENT)
        assertEquals(listOf(true, false), capturedEvents(http).map { it.carriesReplayDebugBundle })
        sut.close()

        val carried = CopyOnWriteArrayList<Boolean>()
        val newConfig =
            PostHogConfig(PROJECT_TOKEN, http.url("/").toString()).apply {
                storagePrefix = tmpDir.newFolder().absolutePath
                preloadFeatureFlags = false
                sessionReplay = true
                addIntegration(replayHandlerWithFullBundle())
                dateProvider = clock
                addBeforeSend {
                    carried.add(it.properties!!.containsKey("\$sdk_debug_replay_capture_mode"))
                    it
                }
            }
        sut.setup(newConfig)
        sut.capture(SDK_EVENT)

        assertTrue(carried.isNotEmpty())
        assertTrue(carried.all { it })

        sut.close()
    }

    @Test
    fun `does not send feature flag called for the v1 linked flag when session starts`() {
        val file = File("src/test/resources/json/basic-flags-recording-bool-linked-enabled.json")
        val responseFlagsApi = file.readText()

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        http.enqueue(
            MockResponse()
                .setBody(""),
        )
        val url = http.url("/")

        // Recording config comes from /config (cached); the /flags reload re-arms from the cache and
        // evaluates the linked flag.
        val cachePreferences = PostHogMemoryPreferences()
        cachePreferences.setValue(SESSION_REPLAY, mapOf("endpoint" to "/b/", "linkedFlag" to "session-replay-flag"))

        val integration = PostHogSessionReplayHandlerFake(true)
        val sut =
            getSut(
                url.toString(),
                preloadFeatureFlags = false,
                integration = integration,
                cachePreferences = cachePreferences,
            )

        sut.reloadFeatureFlags()

        remoteConfigExecutor.shutdownAndAwaitTermination()

        // remove from the http queue
        http.takeRequest()

        sut.startSessionReplay()

        queueExecutor.shutdownAndAwaitTermination()

        val events =
            http.takeRequest(1, TimeUnit.SECONDS)?.let {
                serializer.deserialize<PostHogBatchEvent>(it.body.unGzip().reader()).batch
            }.orEmpty()
        assertTrue(events.none { it.event == "\$feature_flag_called" })

        sut.close()
    }

    private fun linkedFlagFlagsServer(): MockWebServer {
        val flagsBody = File("src/test/resources/json/basic-flags-recording-bool-linked-enabled.json").readText()
        return httpServers.create().apply {
            dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        if (request.path?.startsWith("/flags") == true) {
                            MockResponse().setBody(flagsBody)
                        } else {
                            MockResponse().setBody("")
                        }
                }
            start()
        }
    }

    private fun linkedFlagCalledEvents(events: List<PostHogEvent>) =
        events.filter {
            it.event == "\$feature_flag_called" && it.properties?.get("\$feature_flag") == "session-replay-flag"
        }

    private fun loadFlagsWithCachedReplayConfig(
        sessionReplay: Map<String, Any>,
        resetFirst: Boolean,
    ): Triple<PostHogInterface, PostHogMemoryPreferences, List<PostHogEvent>> {
        val http = linkedFlagFlagsServer()
        val cachePreferences = PostHogMemoryPreferences()
        cachePreferences.setValue(SESSION_REPLAY, sessionReplay)
        cachePreferences.setValue(FEATURE_FLAGS, mapOf("previous-user-flag" to true))
        val events = CopyOnWriteArrayList<PostHogEvent>()
        val sut =
            getSut(
                http.url("/").toString(),
                preloadFeatureFlags = false,
                integration = PostHogSessionReplayHandlerFake(true),
                cachePreferences = cachePreferences,
                beforeSend = { event ->
                    events.add(event)
                    event
                },
            )
        if (resetFirst) {
            sut.reset()
        } else {
            cachePreferences.remove(FEATURE_FLAGS)
        }

        sut.reloadFeatureFlags()
        remoteConfigExecutor.awaitExecution()

        return Triple(sut, cachePreferences, linkedFlagCalledEvents(events.toList()))
    }

    private fun assertResponseFlagsServedAndPersisted(
        sut: PostHogInterface,
        cachePreferences: PostHogMemoryPreferences,
    ) {
        assertEquals(
            mapOf("4535-funnel-bar-viz" to true, "session-replay-flag" to true),
            cachePreferences.getValue(FEATURE_FLAGS),
        )
        assertEquals(true, sut.getFeatureFlag("4535-funnel-bar-viz"))
        assertEquals(true, sut.getFeatureFlag("session-replay-flag"))
        assertNull(sut.getFeatureFlag("previous-user-flag"))
    }

    @Test
    fun `a first flags load with a linked flag keeps the response flags in memory and on disk`() {
        val (sut, cachePreferences, linkedFlagCalled) =
            loadFlagsWithCachedReplayConfig(
                mapOf("endpoint" to "/b/", "linkedFlag" to "session-replay-flag"),
                resetFirst = false,
            )

        assertResponseFlagsServedAndPersisted(sut, cachePreferences)
        assertTrue(linkedFlagCalled.isEmpty())
    }

    @Test
    fun `a flags load after reset with a linked flag serves the new flags`() {
        val (sut, cachePreferences, linkedFlagCalled) =
            loadFlagsWithCachedReplayConfig(
                mapOf("endpoint" to "/b/", "linkedFlag" to "session-replay-flag"),
                resetFirst = true,
            )

        assertResponseFlagsServedAndPersisted(sut, cachePreferences)
        assertTrue(linkedFlagCalled.isEmpty())
    }

    @Test
    fun `a flags load after reset without a linked flag serves the new flags`() {
        val (sut, cachePreferences, linkedFlagCalled) =
            loadFlagsWithCachedReplayConfig(mapOf("endpoint" to "/b/"), resetFirst = true)

        assertResponseFlagsServedAndPersisted(sut, cachePreferences)
        assertTrue(linkedFlagCalled.isEmpty())
    }

    @Test
    fun `a first flags load with a v2 flag leg keeps the response flags in memory and on disk`() {
        val (sut, cachePreferences, flagLegCalled) =
            loadFlagsWithCachedReplayConfig(v2FlagLegRecording("session-replay-flag"), resetFirst = false)

        assertResponseFlagsServedAndPersisted(sut, cachePreferences)
        assertTrue(flagLegCalled.isEmpty())
    }

    @Test
    fun `a flags load after reset with a v2 flag leg serves the new flags`() {
        val (sut, cachePreferences, flagLegCalled) =
            loadFlagsWithCachedReplayConfig(v2FlagLegRecording("session-replay-flag"), resetFirst = true)

        assertResponseFlagsServedAndPersisted(sut, cachePreferences)
        assertTrue(flagLegCalled.isEmpty())
    }

    private fun assertReplayFlagSilentThenAppReadSends(sessionReplay: Map<String, Any>) {
        val http = linkedFlagFlagsServer()
        val cachePreferences = PostHogMemoryPreferences()
        cachePreferences.setValue(SESSION_REPLAY, sessionReplay)
        val events = CopyOnWriteArrayList<PostHogEvent>()
        val sut =
            getSut(
                http.url("/").toString(),
                preloadFeatureFlags = false,
                integration = PostHogSessionReplayHandlerFake(true),
                cachePreferences = cachePreferences,
                beforeSend = { event ->
                    events.add(event)
                    event
                },
            )

        sut.reloadFeatureFlags()
        remoteConfigExecutor.awaitExecution()
        assertTrue(linkedFlagCalledEvents(events.toList()).isEmpty())

        assertEquals(true, sut.getFeatureFlag("session-replay-flag"))

        val appRead = linkedFlagCalledEvents(events.toList())
        assertEquals(1, appRead.size)
        assertEquals(true, appRead.single().properties?.get("\$feature_flag_response"))
    }

    @Test
    fun `v1 linked flag sends no feature flag called, then an app read of the same flag sends one`() {
        assertReplayFlagSilentThenAppReadSends(mapOf("endpoint" to "/b/", "linkedFlag" to "session-replay-flag"))
    }

    @Test
    fun `v2 flag leg sends no feature flag called, then an app read of the same flag sends one`() {
        assertReplayFlagSilentThenAppReadSends(v2FlagLegRecording("session-replay-flag"))
    }

    private fun v2FlagLegRecording(vararg flags: String) =
        mapOf(
            "endpoint" to "/b/",
            "version" to 2,
            "triggerGroups" to
                flags.mapIndexed { index, flag ->
                    mapOf("id" to "g$index", "sampleRate" to 1.0, "conditions" to mapOf("flag" to flag))
                },
        )

    private fun featureFlagCalledEventsAfterReloads(
        cachedRecording: Map<String, Any?>,
        reloads: Int = 1,
    ): List<PostHogEvent> {
        val flagsResponse = File("src/test/resources/json/basic-flags-recording-bool-linked-enabled.json").readText()
        val http = mockHttp(total = reloads + 3, response = MockResponse().setBody(flagsResponse))
        val cachePreferences = PostHogMemoryPreferences()
        cachePreferences.setValue(SESSION_REPLAY, cachedRecording)

        val sut =
            getSut(
                http.url("/").toString(),
                preloadFeatureFlags = false,
                integration = PostHogSessionReplayHandlerFake(true),
                cachePreferences = cachePreferences,
            )

        val requests = mutableListOf<RecordedRequest>()
        repeat(reloads) {
            val loaded = CountDownLatch(1)
            sut.reloadFeatureFlags { loaded.countDown() }
            assertTrue(loaded.await(5, TimeUnit.SECONDS), "flags reload should complete")
            requests.add(http.takeRequest())
        }
        remoteConfigExecutor.shutdownAndAwaitTermination()

        sut.startSessionReplay()
        queueExecutor.shutdownAndAwaitTermination()

        while (true) {
            requests.add(http.takeRequest(1, TimeUnit.SECONDS) ?: break)
        }
        sut.close()

        val events = mutableListOf<PostHogEvent>()
        for (request in requests) {
            events.addAll(serializer.deserialize<PostHogBatchEvent>(request.body.unGzip().reader()).batch.orEmpty())
        }

        return events.filter { it.event == "\$feature_flag_called" }
    }

    @Test
    fun `does not send feature flag called for a v2 trigger group flag leg`() {
        val events = featureFlagCalledEventsAfterReloads(v2FlagLegRecording("session-replay-flag"))

        assertTrue(events.isEmpty())
    }

    @Test
    fun `repeated flags reloads with a linked flag send no feature flag called`() {
        val events =
            featureFlagCalledEventsAfterReloads(
                mapOf("endpoint" to "/b/", "linkedFlag" to "session-replay-flag"),
                reloads = 3,
            )

        assertTrue(events.isEmpty())
    }

    private fun reSetupFlagCalledEvents(cachedRecording: Map<String, Any?>): List<PostHogEvent> {
        val http = mockHttp()
        val cachePreferences = PostHogMemoryPreferences()
        cachePreferences.setValue(SESSION_REPLAY, cachedRecording)
        cachePreferences.setValue(FEATURE_FLAGS, mapOf("session-replay-flag" to true))

        // first setup: preload runs before remoteConfigHolder exists, so it can't reach sendFeatureFlagCalled
        val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, cachePreferences = cachePreferences)
        sut.close()

        val flagCalled = CopyOnWriteArrayList<PostHogEvent>()
        val newConfig =
            PostHogConfig(PROJECT_TOKEN, http.url("/").toString()).apply {
                storagePrefix = tmpDir.newFolder().absolutePath
                preloadFeatureFlags = false
                this.cachePreferences = cachePreferences
                addBeforeSend { event ->
                    if (event.event == "\$feature_flag_called") flagCalled.add(event)
                    event
                }
            }
        sut.setup(newConfig)

        assertEquals(true, sut.getFeatureFlag("session-replay-flag"))
        sut.close()
        return flagCalled.filter { it.properties?.get("\$feature_flag") == "session-replay-flag" }
    }

    @Test
    fun `during re-setup a v2 flag leg preload does not suppress the first app read exposure`() {
        val events =
            reSetupFlagCalledEvents(
                mapOf(
                    "endpoint" to "/b/",
                    "version" to 2,
                    "triggerGroups" to
                        listOf(mapOf("id" to "g0", "sampleRate" to 1.0, "conditions" to mapOf("flag" to "session-replay-flag"))),
                ),
            )

        assertEquals(1, events.size)
    }

    @Test
    fun `during re-setup a v1 linked flag preload does not suppress the first app read exposure`() {
        val events = reSetupFlagCalledEvents(mapOf("endpoint" to "/b/", "linkedFlag" to "session-replay-flag"))

        assertEquals(1, events.size)
    }

    @Test
    fun `feature flag read while opted out sends its feature flag called event on the read after optIn`() {
        val http = linkedFlagFlagsServer()
        val flagCalled = CopyOnWriteArrayList<PostHogEvent>()
        val sut =
            getSut(
                http.url("/").toString(),
                preloadFeatureFlags = false,
                optOut = true,
                beforeSend = { event ->
                    if (event.event == "\$feature_flag_called") flagCalled.add(event)
                    event
                },
            )

        sut.reloadFeatureFlags()
        remoteConfigExecutor.awaitExecution()
        sut.getFeatureFlag("session-replay-flag")
        assertTrue(flagCalled.isEmpty())

        sut.optIn()
        sut.getFeatureFlag("session-replay-flag")

        assertEquals(1, flagCalled.count { it.properties?.get("\$feature_flag") == "session-replay-flag" })
    }

    @Test
    fun `v1 linkedFlag next to v2 groups sends no feature flag called event for either flag`() {
        val events =
            featureFlagCalledEventsAfterReloads(
                v2FlagLegRecording("4535-funnel-bar-viz") + mapOf("linkedFlag" to "session-replay-flag"),
            )

        assertTrue(events.isEmpty())
    }

    @Test
    fun `startSessionReplay starts session with resumeCurrent false`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(false)

        val myPrefs = PostHogMemoryPreferences()
        val sessionReplayConfig = emptyMap<String, String>()
        myPrefs.setValue(SESSION_REPLAY, sessionReplayConfig)

        val sut = getSut(url.toString(), cachePreferences = myPrefs, preloadFeatureFlags = false, integration = integration)

        val currentSessionId = sut.getSessionId()

        sut.startSessionReplay(resumeCurrent = false)

        assertNotEquals(currentSessionId, sut.getSessionId())
        assertTrue(integration.startCalled)
        assertTrue(integration.resumeCurrent == false)
    }

    @Test
    fun `stopSessionReplay stops session if active`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration = PostHogSessionReplayHandlerFake(false)

        val myPrefs = PostHogMemoryPreferences()
        val sessionReplayConfig = emptyMap<String, String>()
        myPrefs.setValue(SESSION_REPLAY, sessionReplayConfig)

        val sut = getSut(url.toString(), cachePreferences = myPrefs, preloadFeatureFlags = false, integration = integration)

        sut.startSessionReplay()
        sut.stopSessionReplay()

        assertTrue(integration.stopCalled)
    }

    @Test
    fun `stopSessionReplay forwards stop when replay is inactive`() {
        val http = mockHttp()
        val integration = PostHogSessionReplayHandlerFake(false)
        val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, integration = integration)

        sut.stopSessionReplay()

        assertTrue(integration.stopCalled)
    }

    @Test
    @Suppress("DEPRECATION")
    fun `captureException captures exception with correct properties`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        val causeException = Exception("I am the cause")
        val exception = RuntimeException("Test exception message", causeException)
        val additionalProperties = mapOf("custom_key" to "custom_value")

        sut.captureException(exception, additionalProperties)

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(1, http.requestCount)

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batchEvents = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val event = batchEvents.batch.first()
        assertEquals(PostHogEventName.EXCEPTION.event, event.event)

        val properties = event.properties ?: emptyMap()

        // Verify basic exception properties
        assertEquals("error", properties["\$exception_level"])
        assertEquals("custom_value", properties["custom_key"])

        // Verify exception list structure - should contain both main exception and cause
        val exceptionList = properties["\$exception_list"] as List<*>
        assertEquals(2, exceptionList.size)

        // The ThrowableCoercer processes the exception chain with main exception first, then cause
        val exceptions = exceptionList.map { it as Map<*, *> }

        // The first exception should be the main RuntimeException
        val mainException = exceptions[0]
        assertEquals("RuntimeException", mainException["type"])
        assertEquals("Test exception message", mainException["value"])

        // The second exception should be the cause Exception
        val causeExceptionData = exceptions[1]
        assertEquals("Exception", causeExceptionData["type"])
        assertEquals("I am the cause", causeExceptionData["value"])

        val threadId = getThreadId(Thread.currentThread())
        // Verify both exceptions have the required structure
        // Check main exception structure
        assertEquals("RuntimeException", mainException["type"])
        assertEquals(threadId, (mainException["thread_id"] as Number).toLong())

        // Check cause exception structure
        assertEquals("Exception", causeExceptionData["type"])
        assertEquals(threadId, (causeExceptionData["thread_id"] as Number).toLong())

        // Verify mechanism structure for main exception: item 0, generic, no parent
        val mechanism = mainException["mechanism"] as Map<*, *>
        assertEquals(true, mechanism["handled"])
        assertEquals(false, mechanism["synthetic"])
        assertEquals("generic", mechanism["type"])
        assertEquals(0, (mechanism["exception_id"] as Number).toInt())
        assertFalse(mechanism.containsKey("parent_id"))

        // Verify mechanism structure for cause exception: item 1, chained, parent is item 0
        val causeMechanism = causeExceptionData["mechanism"] as Map<*, *>
        assertEquals(true, causeMechanism["handled"])
        assertEquals(false, causeMechanism["synthetic"])
        assertEquals("chained", causeMechanism["type"])
        assertEquals(1, (causeMechanism["exception_id"] as Number).toInt())
        assertEquals(0, (causeMechanism["parent_id"] as Number).toInt())

        // Verify stack trace structure for main exception
        val stackTraceMainException = mainException["stacktrace"] as Map<*, *>
        assertEquals("raw", stackTraceMainException["type"])

        val framesMainException = stackTraceMainException["frames"] as List<*>
        assertTrue(framesMainException.isNotEmpty())

        // Verify first frame structure
        val firstFrameMainException = framesMainException.first() as Map<*, *>
        assertTrue(firstFrameMainException.containsKey("module"))
        assertTrue(firstFrameMainException.containsKey("function"))
        assertEquals("java", firstFrameMainException["platform"])

        // Frames are emitted in canonical bottom-up order: frames[0] is the outermost/entry point,
        // the last frame is the crash site. This is the reverse of Java's native innermost-first stackTrace.
        val nativeMainFrames = exception.stackTrace
        assertEquals(nativeMainFrames.size, framesMainException.size)
        assertEquals(nativeMainFrames.last().methodName, firstFrameMainException["function"])
        // The crash site (last frame) is the in-app test method that threw.
        val lastFrameMainException = framesMainException.last() as Map<*, *>
        assertEquals(nativeMainFrames.first().methodName, lastFrameMainException["function"])
        assertTrue(lastFrameMainException["in_app"] as Boolean)
        assertTrue(lastFrameMainException["lineno"] is Number)

        // Verify stack trace structure for cause exception
        val stackTraceCauseException = causeExceptionData["stacktrace"] as Map<*, *>
        assertEquals("raw", stackTraceCauseException["type"])

        val framesCauseException = stackTraceCauseException["frames"] as List<*>
        assertTrue(framesCauseException.isNotEmpty())

        // Verify first frame structure
        val firstFrameCauseException = framesCauseException.first() as Map<*, *>
        assertTrue(firstFrameCauseException.containsKey("module"))
        assertTrue(firstFrameCauseException.containsKey("function"))
        assertEquals("java", firstFrameCauseException["platform"])

        // Canonical bottom-up order also applies to the cause's frames.
        val nativeCauseFrames = causeException.stackTrace
        assertEquals(nativeCauseFrames.size, framesCauseException.size)
        assertEquals(nativeCauseFrames.last().methodName, firstFrameCauseException["function"])
        // The crash site (last frame) is the in-app test method that threw.
        val lastFrameCauseException = framesCauseException.last() as Map<*, *>
        assertEquals(nativeCauseFrames.first().methodName, lastFrameCauseException["function"])
        assertTrue(lastFrameCauseException["in_app"] as Boolean)
        assertTrue(lastFrameCauseException["lineno"] is Number)

        sut.close()
    }

    @Test
    @Suppress("DEPRECATION")
    fun `captureException unwraps and captures exception with correct properties`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        val causeException = RuntimeException("Test exception message")
        val thread = Thread()
        val exception = PostHogThrowable(causeException, thread = thread)
        val additionalProperties = mapOf("custom_key" to "custom_value")

        sut.captureException(exception, additionalProperties)

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(1, http.requestCount)

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batchEvents = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val event = batchEvents.batch.first()
        assertEquals(PostHogEventName.EXCEPTION.event, event.event)

        val properties = event.properties ?: emptyMap()

        // Verify basic exception properties
        assertEquals("fatal", properties["\$exception_level"])
        assertEquals("custom_value", properties["custom_key"])

        // Verify exception list structure - should contain both main exception and cause
        val exceptionList = properties["\$exception_list"] as List<*>
        assertEquals(1, exceptionList.size)

        // The ThrowableCoercer processes the exception chain with main exception first, then cause
        val exceptions = exceptionList.map { it as Map<*, *> }

        // The first exception should be the main RuntimeException
        val mainException = exceptions[0]
        assertEquals("RuntimeException", mainException["type"])
        assertEquals("Test exception message", mainException["value"])

        assertEquals(getThreadId(thread), (mainException["thread_id"] as Number).toLong())

        // Verify mechanism structure for main exception
        val mechanism = mainException["mechanism"] as Map<*, *>
        assertEquals(false, mechanism["handled"])
        assertEquals(false, mechanism["synthetic"])
        assertEquals("onuncaughtexception", mechanism["type"])
        // A single-item list carries no chain ids at all.
        assertFalse(mechanism.containsKey("exception_id"))
        assertFalse(mechanism.containsKey("parent_id"))

        // Verify stack trace structure for main exception
        val stackTraceMainException = mainException["stacktrace"] as Map<*, *>
        assertEquals("raw", stackTraceMainException["type"])

        val framesMainException = stackTraceMainException["frames"] as List<*>
        assertTrue(framesMainException.isNotEmpty())

        // Verify first frame structure
        val firstFrameMainException = framesMainException.first() as Map<*, *>
        assertTrue(firstFrameMainException.containsKey("module"))
        assertTrue(firstFrameMainException.containsKey("function"))
        assertEquals("java", firstFrameMainException["platform"])

        // Frames are emitted in canonical bottom-up order (entry point first, crash site last),
        // the reverse of Java's native innermost-first stackTrace.
        val nativeMainFrames = causeException.stackTrace
        assertEquals(nativeMainFrames.size, framesMainException.size)
        assertEquals(nativeMainFrames.last().methodName, firstFrameMainException["function"])
        // The crash site (last frame) is the in-app test method that threw.
        val lastFrameMainException = framesMainException.last() as Map<*, *>
        assertEquals(nativeMainFrames.first().methodName, lastFrameMainException["function"])
        assertTrue(lastFrameMainException["in_app"] as Boolean)
        assertTrue(lastFrameMainException["lineno"] is Number)

        sut.close()
    }

    // stand-in for com.facebook.react.common.JavascriptException, so React Native
    // stays off the test classpath
    private class JavascriptExceptionStub(message: String) : RuntimeException(message)

    // a fresh throwable on every `cause` read defeats any identity- or equality-based
    // cycle guard, so only a bounded walk terminates on this chain
    private class SelfRegeneratingCauseException : RuntimeException("regenerating") {
        override val cause: Throwable
            get() = SelfRegeneratingCauseException()
    }

    private class ValueEqualException(message: String, cause: Throwable? = null) :
        RuntimeException(message, cause) {
        override fun equals(other: Any?): Boolean = other is ValueEqualException && other.message == message

        override fun hashCode(): Int = message?.hashCode() ?: 0
    }

    @Test
    fun `captureException drops events whose throwable matches ignoredExceptionTypes`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)
        config.errorTrackingConfig.ignoredExceptionTypes.add(JavascriptExceptionStub::class.java)

        sut.captureException(JavascriptExceptionStub("Unhandled JS Exception"))

        queueExecutor.shutdownAndAwaitTermination()
        assertEquals(0, http.requestCount)

        sut.close()
    }

    @Test
    fun `captureException drops events whose cause chain contains an ignored type`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)
        config.errorTrackingConfig.ignoredExceptionTypes.add(JavascriptExceptionStub::class.java)

        val wrapped =
            RuntimeException(
                "wrapper",
                JavascriptExceptionStub("Unhandled JS Exception"),
            )
        sut.captureException(wrapped)

        queueExecutor.shutdownAndAwaitTermination()
        assertEquals(0, http.requestCount)

        sut.close()
    }

    @Test
    fun `captureException keeps events whose throwable is not in ignoredExceptionTypes`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)
        config.errorTrackingConfig.ignoredExceptionTypes.add(JavascriptExceptionStub::class.java)

        sut.captureException(IllegalStateException("normal failure"))

        queueExecutor.shutdownAndAwaitTermination()
        assertEquals(1, http.requestCount)

        sut.close()
    }

    @Test
    fun `captureException drops events whose throwable is a subclass of an ignored type`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)
        // matching is isInstance, not name equality: the stub extends RuntimeException
        config.errorTrackingConfig.ignoredExceptionTypes.add(RuntimeException::class.java)

        sut.captureException(JavascriptExceptionStub("Unhandled JS Exception"))

        queueExecutor.shutdownAndAwaitTermination()
        assertEquals(0, http.requestCount)

        sut.close()
    }

    @Test
    fun `captureException drops uncaught-handler wrapped throwables of an ignored type`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)
        config.errorTrackingConfig.ignoredExceptionTypes.add(JavascriptExceptionStub::class.java)

        // the uncaught-exception handler wraps throwables in PostHogThrowable before capture
        sut.captureException(PostHogThrowable(JavascriptExceptionStub("Unhandled JS Exception")))

        queueExecutor.shutdownAndAwaitTermination()
        assertEquals(0, http.requestCount)

        sut.close()
    }

    // the deadline turns a regression (an unbounded cause walk never returns) into a
    // prompt failure instead of a stalled test worker
    @Test(timeout = 10_000)
    fun `captureException with ignored types terminates on a self-regenerating cause chain`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)
        config.errorTrackingConfig.ignoredExceptionTypes.add(JavascriptExceptionStub::class.java)

        sut.captureException(SelfRegeneratingCauseException())

        queueExecutor.shutdownAndAwaitTermination()
        assertEquals(1, http.requestCount)

        sut.close()
    }

    @Test
    fun `captureException drops an ignored type behind value-equal duplicate causes`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)
        config.errorTrackingConfig.ignoredExceptionTypes.add(JavascriptExceptionStub::class.java)

        // an equality-based cycle guard would stop at the second value-equal wrapper
        // and never reach the ignored cause behind it
        val chain =
            ValueEqualException(
                "same",
                ValueEqualException("same", JavascriptExceptionStub("Unhandled JS Exception")),
            )
        sut.captureException(chain)

        queueExecutor.shutdownAndAwaitTermination()
        assertEquals(0, http.requestCount)

        sut.close()
    }

    // $exception_list entry as ThrowableCoercer serializes it: module = package,
    // type = class name with the package prefix stripped
    private fun exceptionListEntry(clazz: Class<out Throwable>): Map<String, Any> {
        val module = clazz.`package`?.name
        val type = if (module != null) clazz.name.replace("$module.", "") else clazz.name
        return if (module != null) {
            mapOf("type" to type, "module" to module)
        } else {
            mapOf("type" to type)
        }
    }

    @Test
    fun `capture drops externally-built exception events whose list contains an ignored type`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)
        config.errorTrackingConfig.ignoredExceptionTypes.add(JavascriptExceptionStub::class.java)

        // hybrid SDKs forward exceptions through capture() with a pre-serialized
        // $exception_list instead of a throwable
        sut.capture(
            "\$exception",
            properties =
                mapOf(
                    "\$exception_list" to
                        listOf(
                            exceptionListEntry(RuntimeException::class.java),
                            exceptionListEntry(JavascriptExceptionStub::class.java),
                        ),
                ),
        )

        queueExecutor.shutdownAndAwaitTermination()
        assertEquals(0, http.requestCount)

        sut.close()
    }

    @Test
    fun `capture keeps externally-built exception events whose list has no ignored type`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)
        config.errorTrackingConfig.ignoredExceptionTypes.add(JavascriptExceptionStub::class.java)

        sut.capture(
            "\$exception",
            properties =
                mapOf(
                    "\$exception_list" to
                        listOf(
                            exceptionListEntry(IllegalStateException::class.java),
                        ),
                ),
        )

        queueExecutor.shutdownAndAwaitTermination()
        assertEquals(1, http.requestCount)

        sut.close()
    }

    @Test
    fun `sets default person properties on SDK setup when enabled`() {
        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(File("src/test/resources/json/basic-remote-config.json").readText()),
            )
        http.enqueue(MockResponse().setBody(responseFlagsApi))
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = true, context = TestPostHogContext())

        remoteConfigExecutor.shutdownAndAwaitTermination()

        // Find the flags request
        val flagsRequest =
            (0 until http.requestCount).asSequence()
                .map { http.takeRequest() }
                .firstOrNull { it.path?.contains("/flags/") == true }

        assertNotNull(flagsRequest, "No flags request found")

        val content = flagsRequest.body.unGzip()
        val requestBody = serializer.deserialize<Map<String, Any>>(content.reader())

        // Verify person_properties are present
        val personProperties = requestBody["person_properties"] as? Map<*, *>
        assertNotNull(personProperties, "Person properties not found in request")

        // Verify expected default properties are set
        assertEquals(
            mapOf(
                "\$app_version" to "1.0.0",
                "\$app_build" to "100",
                "\$app_namespace" to "my-namespace",
                "\$os_name" to "Android",
                "\$os_version" to "13",
                "\$device_type" to "Mobile",
                "\$lib" to "posthog-android",
                "\$lib_version" to "1.2.3",
            ),
            personProperties,
        )

        sut.close()
        http.shutdown()
    }

    @Test
    fun `does not set default person properties when disabled`() {
        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        // Create config with setDefaultPersonProperties = false
        config =
            PostHogConfig(PROJECT_TOKEN, url.toString()).apply {
                this.storagePrefix = tmpDir.newFolder().absolutePath
                this.setDefaultPersonProperties = false
                this.preloadFeatureFlags = false
                this.context = TestPostHogContext()
            }

        val sut =
            PostHog.withInternal(
                config,
                queueExecutor,
                replayQueueExecutor,
                remoteConfigExecutor,
                cachedEventsExecutor,
                true,
            )

        // Manually trigger flags reload
        sut.reloadFeatureFlags()

        remoteConfigExecutor.shutdownAndAwaitTermination()

        // Find the flags request
        val flagsRequest =
            (0 until http.requestCount).asSequence()
                .map { http.takeRequest() }
                .firstOrNull { it.path?.contains("/flags/") == true }

        assertNotNull(flagsRequest, "No flags request found")

        val content = flagsRequest.body.unGzip()
        val requestBody = serializer.deserialize<Map<String, Any>>(content.reader())

        // Verify person_properties are either absent or empty
        val personProperties = requestBody["person_properties"] as? Map<*, *>
        // Should be null or empty since setDefaultPersonProperties is false
        assertTrue(
            personProperties == null || personProperties.isEmpty(),
            "Person properties should not be set when disabled",
        )

        sut.close()
        http.shutdown()
    }

    @Test
    fun `automatically sets person properties from identify call`() {
        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut =
            getSut(url.toString(), preloadFeatureFlags = false, context = TestPostHogContext())

        val userProps =
            mapOf(
                "email" to "user@example.com",
                "plan" to "premium",
                "age" to 30,
            )

        val userPropsOnce =
            mapOf(
                "initial_signup_date" to "2024-01-01",
            )

        // Call identify with user properties
        sut.identify(
            "test_user_123",
            userProperties = userProps,
            userPropertiesSetOnce = userPropsOnce,
        )

        // Reload feature flags to trigger a flags request
        sut.reloadFeatureFlags()

        remoteConfigExecutor.shutdownAndAwaitTermination()

        // Find the flags request
        val flagsRequest =
            (0 until http.requestCount).asSequence()
                .map { http.takeRequest() }
                .firstOrNull { it.path?.contains("/flags/") == true }

        assertNotNull(flagsRequest, "No flags request found")

        val content = flagsRequest.body.unGzip()
        val requestBody = serializer.deserialize<Map<String, Any>>(content.reader())

        // Verify person_properties are present
        val personProperties = requestBody["person_properties"] as? Map<*, *>
        assertNotNull(personProperties, "Person properties not found in request")

        // Verify properties from identify() are included
        assertEquals("user@example.com", personProperties["email"], "email should match")
        assertEquals("premium", personProperties["plan"], "plan should match")
        assertEquals(30, personProperties["age"], "age should match")

        // Verify userPropertiesSetOnce are also included
        assertEquals(
            "2024-01-01",
            personProperties["initial_signup_date"],
            "initial_signup_date should match",
        )

        // Verify default properties are also present (merged with user properties)
        assertNotNull(personProperties["\$app_version"], "app_version should still be present")
        assertNotNull(personProperties["\$os_name"], "os_name should still be present")

        sut.close()
        http.shutdown()
    }

    @Test
    fun `person properties from identify override default properties`() {
        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut =
            getSut(url.toString(), preloadFeatureFlags = false, context = TestPostHogContext())

        // Set a property that conflicts with a default property
        val userProps =
            mapOf(
                "\$device_type" to "custom_device",
                "custom_prop" to "custom_value",
            )

        sut.identify("test_user", userProperties = userProps)
        sut.reloadFeatureFlags()

        remoteConfigExecutor.shutdownAndAwaitTermination()

        val flagsRequest =
            (0 until http.requestCount).asSequence()
                .map { http.takeRequest() }
                .firstOrNull { it.path?.contains("/flags/") == true }

        assertNotNull(flagsRequest, "No flags request found")

        val content = flagsRequest.body.unGzip()
        val requestBody = serializer.deserialize<Map<String, Any>>(content.reader())

        val personProperties = requestBody["person_properties"] as? Map<*, *>
        assertNotNull(personProperties, "Person properties not found in request")

        // User-provided property should override the default
        assertEquals(
            "custom_device",
            personProperties["${'$'}device_type"],
            "\$device_type should be overridden by user value",
        )
        assertEquals(
            "custom_value",
            personProperties["custom_prop"],
            "custom_prop should be present",
        )

        // Other default properties should still be present
        assertNotNull(personProperties["\$app_version"], "app_version should still be present")

        sut.close()
        http.shutdown()
    }

    @Test
    fun `setPersonPropertiesForFlags works without person processing`() {
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        val url = http.url("/")

        val cachePreferences = PostHogMemoryPreferences()
        val sut =
            getSut(
                url.toString(),
                cachePreferences = cachePreferences,
                personProfiles = PersonProfiles.NEVER,
                preloadFeatureFlags = false,
            )

        sut.setPersonPropertiesForFlags(mapOf("email" to "test@example.com", "plan" to "pro"))

        val cachedProps = cachePreferences.getValue(PERSON_PROPERTIES_FOR_FLAGS) as? Map<*, *>
        assertEquals("test@example.com", cachedProps?.get("email"))
        assertEquals("pro", cachedProps?.get("plan"))

        sut.close()
        http.shutdown()
    }

    @Test
    fun `setGroupPropertiesForFlags works without person processing`() {
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        val url = http.url("/")

        val cachePreferences = PostHogMemoryPreferences()
        val sut =
            getSut(
                url.toString(),
                cachePreferences = cachePreferences,
                personProfiles = PersonProfiles.NEVER,
                preloadFeatureFlags = false,
            )

        sut.setGroupPropertiesForFlags("company", mapOf("name" to "Acme", "plan" to "enterprise"))

        val cachedProps = cachePreferences.getValue(GROUP_PROPERTIES_FOR_FLAGS) as? Map<*, *>
        val companyProps = cachedProps?.get("company") as? Map<*, *>
        assertEquals("Acme", companyProps?.get("name"))
        assertEquals("enterprise", companyProps?.get("plan"))

        sut.close()
        http.shutdown()
    }

    @Test
    fun `setPersonProperties captures set event`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        val userPropertiesToSet = mapOf("email" to "user@example.com", "plan" to "premium")
        val userPropertiesToSetOnce = mapOf("initial_url" to "/blog")

        sut.setPersonProperties(userPropertiesToSet, userPropertiesToSetOnce)

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()

        assertEquals(1, http.requestCount)
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals("\$set", theEvent.event)
        assertNotNull(theEvent.distinctId)
        assertEquals(userPropertiesToSet, theEvent.properties!!["\$set"])
        assertEquals(userPropertiesToSetOnce, theEvent.properties!!["\$set_once"])

        sut.close()
    }

    @Test
    fun `setPersonProperties with only userPropertiesToSet`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        val userPropertiesToSet = mapOf("email" to "user@example.com")

        sut.setPersonProperties(userPropertiesToSet)

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()

        assertEquals(1, http.requestCount)
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals("\$set", theEvent.event)
        assertEquals(userPropertiesToSet, theEvent.properties!!["\$set"])

        sut.close()
    }

    @Test
    fun `setPersonProperties with only userPropertiesToSetOnce`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        val userPropertiesToSetOnce = mapOf("initial_url" to "/signup")

        sut.setPersonProperties(userPropertiesToSetOnce = userPropertiesToSetOnce)

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()

        assertEquals(1, http.requestCount)
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals("\$set", theEvent.event)
        assertEquals(userPropertiesToSetOnce, theEvent.properties!!["\$set_once"])

        sut.close()
    }

    @Test
    fun `setPersonProperties ignores call with empty properties`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.setPersonProperties(emptyMap(), emptyMap())

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(0, http.requestCount)

        sut.close()
    }

    @Test
    fun `setPersonProperties ignores call with null properties`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        sut.setPersonProperties(null, null)

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(0, http.requestCount)

        sut.close()
    }

    @Test
    fun `setPersonProperties deduplicates identical calls`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        val userPropertiesToSet = mapOf("email" to "user@example.com")

        // First call should succeed
        sut.setPersonProperties(userPropertiesToSet)

        // Second identical call should be ignored
        sut.setPersonProperties(userPropertiesToSet)

        queueExecutor.shutdownAndAwaitTermination()

        // Only one event should be sent
        assertEquals(1, http.requestCount)

        sut.close()
    }

    @Test
    fun `setPersonProperties allows different properties after reset`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        val userPropertiesToSet = mapOf("email" to "user@example.com")

        // First call
        sut.setPersonProperties(userPropertiesToSet)

        queueExecutor.awaitExecution()

        assertEquals(1, http.requestCount)

        // Reset clears the cache
        sut.reset()

        // Same properties should now be allowed again
        sut.setPersonProperties(userPropertiesToSet)

        queueExecutor.shutdownAndAwaitTermination()

        // Should have 2 events now
        assertEquals(2, http.requestCount)

        sut.close()
    }

    @Test
    fun `setPersonProperties allows different properties`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, flushAt = 2)

        val userPropertiesToSet1 = mapOf("email" to "user@example.com")
        val userPropertiesToSet2 = mapOf("email" to "other@example.com")

        sut.setPersonProperties(userPropertiesToSet1)
        sut.setPersonProperties(userPropertiesToSet2)

        queueExecutor.shutdownAndAwaitTermination()

        // Both events should be sent
        assertEquals(1, http.requestCount)

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        assertEquals(2, batch.batch.size)

        sut.close()
    }

    @Test
    fun `setPersonProperties is blocked when personProfiles is NEVER`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, personProfiles = PersonProfiles.NEVER)

        val userPropertiesToSet = mapOf("email" to "user@example.com")

        sut.setPersonProperties(userPropertiesToSet)

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(0, http.requestCount)

        sut.close()
    }

    @Test
    fun `setPersonProperties updates person properties for flags`() {
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        val url = http.url("/")

        val cachePreferences = PostHogMemoryPreferences()
        val sut = getSut(url.toString(), preloadFeatureFlags = false, cachePreferences = cachePreferences)

        val userPropertiesToSet = mapOf("email" to "user@example.com", "plan" to "premium")
        val userPropertiesToSetOnce = mapOf("initial_url" to "/blog")

        sut.setPersonProperties(userPropertiesToSet, userPropertiesToSetOnce)

        queueExecutor.shutdownAndAwaitTermination()

        // Verify person properties for flags were updated
        val cachedProps = cachePreferences.getValue(PERSON_PROPERTIES_FOR_FLAGS) as? Map<*, *>
        assertNotNull(cachedProps)
        assertEquals("user@example.com", cachedProps["email"])
        assertEquals("premium", cachedProps["plan"])
        // setOnce properties should be included too
        assertEquals("/blog", cachedProps["initial_url"])

        sut.close()
        http.shutdown()
    }

    @Test
    fun `setPersonProperties deduplicates calls with same properties in different order`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        // Create two maps with the same data but potentially different insertion order
        val userPropertiesToSet1 = linkedMapOf("email" to "user@example.com", "plan" to "premium", "name" to "John")
        val userPropertiesToSet2 = linkedMapOf("plan" to "premium", "name" to "John", "email" to "user@example.com")

        // First call
        sut.setPersonProperties(userPropertiesToSet1)

        // Second call with same data but different key order - should be deduplicated
        sut.setPersonProperties(userPropertiesToSet2)

        queueExecutor.shutdownAndAwaitTermination()

        // Only one event should be sent since the content is the same
        assertEquals(1, http.requestCount)

        sut.close()
    }

    @Test
    fun `setPersonProperties resends an update that beforeSend dropped`() {
        val http = mockHttp()
        var setEvents = 0
        val sut =
            getSut(http.url("/").toString(), preloadFeatureFlags = false, beforeSend = {
                if (it.event == "\$set" && ++setEvents == 1) null else it
            })

        sut.setPersonProperties(mapOf("email" to "user@example.com"))
        sut.setPersonProperties(mapOf("email" to "user@example.com"))
        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(1, http.requestCount)

        sut.close()
    }

    @Test
    fun `setPersonProperties resends an update that beforeSend made personless`() {
        val http = mockHttp(total = 2)
        var setEvents = 0
        val sut =
            getSut(http.url("/").toString(), preloadFeatureFlags = false, beforeSend = {
                if (it.event == "\$set" && ++setEvents == 1) it.properties!!["\$process_person_profile"] = false
                it
            })

        sut.setPersonProperties(mapOf("email" to "user@example.com"))
        sut.setPersonProperties(mapOf("email" to "user@example.com"))

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(2, http.requestCount)
        val flags =
            List(2) {
                val options = captureV1Events(http.takeRequest().body.unGzip()).single()["options"] as Map<*, *>?
                options?.get("process_person_profile")
            }
        assertEquals(listOf<Any?>(false, null), flags)

        sut.close()
    }

    @Test
    fun `setPersonProperties sends an update made while opted out after opting in`() {
        val http = mockHttp()
        val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, optOut = true)

        sut.setPersonProperties(mapOf("email" to "user@example.com"))
        sut.optIn()
        sut.setPersonProperties(mapOf("email" to "user@example.com"))
        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(1, http.requestCount)

        sut.close()
    }

    @Test
    fun `identify skips a set that repeats the properties its identify event sent`() {
        val http = mockHttp()
        val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, flushAt = 2)

        sut.identify(DISTINCT_ID, userProperties = userProps)
        sut.identify(DISTINCT_ID, userProperties = userProps)
        sut.setPersonProperties(mapOf("plan" to "pro"))

        val events = capturedEvents(http)
        assertEquals(listOf("\$identify", "\$set"), events.map { it.event })
        assertEquals(mapOf("plan" to "pro"), events[1].properties!!["\$set"])

        sut.close()
    }

    @Test
    fun `identify resends set properties that beforeSend removed from the identify event`() {
        val http = mockHttp()
        val sut =
            getSut(
                http.url("/").toString(),
                preloadFeatureFlags = false,
                reloadFeatureFlags = false,
                flushAt = 2,
                beforeSend = {
                    if (it.event == "\$identify") it.properties!!.remove("\$set")
                    it
                },
            )

        sut.identify(DISTINCT_ID, userProperties = userProps)
        sut.setPersonProperties(userProps)
        sut.flush()

        val events = capturedEvents(http)
        assertEquals(listOf("\$identify", "\$set"), events.map { it.event })
        assertEquals(userProps, events[1].properties!!["\$set"])

        sut.close()
    }

    @Test
    fun `identify with a person property the hash cannot serialize still identifies`() {
        val http = mockHttp()
        val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.identify(DISTINCT_ID, userProperties = mapOf("score" to Double.NaN))

        assertEquals(DISTINCT_ID, sut.distinctId())

        sut.close()
    }

    @Test
    fun `identify with person properties too deeply nested to hash still identifies`() {
        val http = mockHttp()
        val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)
        var nested: Map<String, Any> = mapOf("leaf" to 1)
        repeat(100_000) { nested = mapOf("child" to nested) }

        sut.identify(DISTINCT_ID, userProperties = nested)

        assertEquals(DISTINCT_ID, sut.distinctId())

        sut.close()
    }

    @Test
    fun `setPersonProperties sends every update the hash cannot serialize`() {
        val http = mockHttp()
        val sut =
            getSut(http.url("/").toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, flushAt = 2)

        sut.setPersonProperties(mapOf("score" to Double.NaN, "plan" to 1))
        sut.setPersonProperties(mapOf("score" to Double.NaN, "plan" to "1"))
        sut.flush()

        val events = capturedEvents(http)
        assertEquals(listOf("\$set", "\$set"), events.map { it.event })
        assertEquals("1", events[1].properties!!["\$set"].let { it as Map<*, *> }["plan"])

        sut.close()
    }

    @Test
    fun `setPersonProperties deduplicates calls with same setOnce properties in different order`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        // Create two maps with the same data but potentially different insertion order
        val userPropertiesToSetOnce1 = linkedMapOf("initial_url" to "/blog", "referrer" to "google", "campaign" to "summer")
        val userPropertiesToSetOnce2 = linkedMapOf("campaign" to "summer", "initial_url" to "/blog", "referrer" to "google")

        // First call
        sut.setPersonProperties(userPropertiesToSetOnce = userPropertiesToSetOnce1)

        // Second call with same data but different key order - should be deduplicated
        sut.setPersonProperties(userPropertiesToSetOnce = userPropertiesToSetOnce2)

        queueExecutor.shutdownAndAwaitTermination()

        // Only one event should be sent since the content is the same
        assertEquals(1, http.requestCount)

        sut.close()
    }

    @Test
    fun `setPersonProperties deduplicates calls with nested maps in different order`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        // Create two maps with nested maps in different key order
        val nested1 = linkedMapOf("city" to "London", "country" to "UK", "zip" to "12345")
        val nested2 = linkedMapOf("zip" to "12345", "city" to "London", "country" to "UK")

        val userPropertiesToSet1 = linkedMapOf("name" to "John", "address" to nested1)
        val userPropertiesToSet2 = linkedMapOf("address" to nested2, "name" to "John")

        // First call
        sut.setPersonProperties(userPropertiesToSet1)

        // Second call with same data but different key order at both levels - should be deduplicated
        sut.setPersonProperties(userPropertiesToSet2)

        queueExecutor.shutdownAndAwaitTermination()

        // Only one event should be sent since the content is the same
        assertEquals(1, http.requestCount)

        sut.close()
    }

    @Test
    fun `does not capture duplicate set event if setPersonProperties called with same properties`() {
        val http = mockHttp(total = 3)
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, flushAt = 1)

        val userPropertiesToSet = mapOf("email" to "user@example.com", "plan" to "premium")
        val userPropertiesToSetOnce = mapOf("initial_url" to "/blog")

        // First call - should capture $set event
        sut.setPersonProperties(userPropertiesToSet, userPropertiesToSetOnce)

        // Second call with same properties - should NOT capture another $set event
        sut.setPersonProperties(userPropertiesToSet, userPropertiesToSetOnce)

        // Third call with same properties - should NOT capture another $set event
        sut.setPersonProperties(userPropertiesToSet, userPropertiesToSetOnce)

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()

        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        assertEquals(1, http.requestCount)
        // Should only have 1 event - the duplicate $set events should be ignored
        assertEquals(1, batch.batch.size)
        assertEquals("\$set", batch.batch[0].event)
        assertEquals(userPropertiesToSet, batch.batch[0].properties!!["\$set"])
        assertEquals(userPropertiesToSetOnce, batch.batch[0].properties!!["\$set_once"])

        sut.close()
    }

    // Mirrors the Android Direct Boot behavior: while unavailable, persisted values are
    // unreadable and writes buffer in memory; the buffer flushes once the store unlocks.
    private class LockablePreferences : PostHogPreferences {
        val persisted = PostHogMemoryPreferences()
        private val pending = mutableMapOf<String, Any>()
        var available = false
            set(value) {
                field = value
                if (value) {
                    pending.forEach { (key, pendingValue) -> persisted.setValue(key, pendingValue) }
                    pending.clear()
                }
            }

        override fun getValue(
            key: String,
            defaultValue: Any?,
        ): Any? = if (available) persisted.getValue(key, defaultValue) else pending[key] ?: defaultValue

        override fun setValue(
            key: String,
            value: Any,
        ) {
            if (available) persisted.setValue(key, value) else pending[key] = value
        }

        override fun clear(except: List<String>) {
            if (available) persisted.clear(except) else pending.keys.retainAll { except.contains(it) }
        }

        override fun remove(key: String) {
            if (available) persisted.remove(key) else pending.remove(key)
        }

        override fun getAll(): Map<String, Any> = if (available) persisted.getAll() else pending.toMap()

        override fun isAvailable(): Boolean = available
    }

    @Test
    fun `getDeviceId does not overwrite a persisted identity while preferences are unavailable`() {
        val http = mockHttp()
        val url = http.url("/")

        val preferences = LockablePreferences()
        preferences.persisted.setValue(ANONYMOUS_ID, "returning-anon-id")
        preferences.persisted.setValue(DEVICE_ID, "returning-device-id")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, cachePreferences = preferences)

        // While locked the persisted id is unreadable, so a stable transient one is handed out
        val lockedDeviceId = sut.getDeviceId()
        assertTrue(lockedDeviceId.isNotBlank())
        assertEquals(lockedDeviceId, sut.getDeviceId())

        preferences.available = true

        // and the persisted identity survives the unlock instead of being overwritten
        assertEquals("returning-device-id", sut.getDeviceId())
        assertEquals("returning-anon-id", sut.getAnonymousId())

        sut.close()
    }

    @Test
    fun `getDeviceId generated while preferences are unavailable persists after unlock on a fresh install`() {
        val http = mockHttp()
        val url = http.url("/")

        val preferences = LockablePreferences()
        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, cachePreferences = preferences)

        val lockedDeviceId = sut.getDeviceId()
        assertNull(preferences.persisted.getValue(DEVICE_ID))

        preferences.available = true

        // nothing was persisted, so the id minted while locked is kept and persists now
        assertEquals(lockedDeviceId, sut.getDeviceId())
        assertEquals(lockedDeviceId, preferences.persisted.getValue(DEVICE_ID))

        sut.close()
    }

    @Test
    fun `capture while preferences are unavailable does not clobber the persisted identified state`() {
        val http = mockHttp()
        val url = http.url("/")

        val preferences = LockablePreferences()
        preferences.persisted.setValue(ANONYMOUS_ID, "returning-anon-id")
        preferences.persisted.setValue(DISTINCT_ID, "user-123")
        preferences.persisted.setValue(IS_IDENTIFIED, true)

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, cachePreferences = preferences)

        // reads isIdentified while locked; the computed fallback must not be buffered
        sut.capture("locked event")
        preferences.available = true

        assertEquals(true, preferences.persisted.getValue(IS_IDENTIFIED))

        sut.close()
    }

    @Test
    fun `persisted opt-out is honored once preferences become available`() {
        val http = mockHttp()
        val url = http.url("/")

        val preferences = LockablePreferences()
        preferences.persisted.setValue(OPT_OUT, true)

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, cachePreferences = preferences)

        // while locked the persisted choice is unreadable; the config default applies
        assertFalse(sut.isOptOut())

        preferences.available = true

        assertTrue(sut.isOptOut())
        assertEquals(true, preferences.persisted.getValue(OPT_OUT))

        sut.close()
    }

    @Test
    fun `optOut called while preferences are unavailable persists after unlock`() {
        val http = mockHttp()
        val url = http.url("/")

        val preferences = LockablePreferences()
        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, cachePreferences = preferences)

        sut.optOut()
        assertTrue(sut.isOptOut())

        preferences.available = true

        // the explicit runtime choice wins over the deferred re-read
        assertTrue(sut.isOptOut())
        assertEquals(true, preferences.persisted.getValue(OPT_OUT))

        sut.close()
    }

    @Test
    fun `persisted opt-out is honored after setup`() {
        val http = mockHttp()
        val url = http.url("/")

        val preferences = PostHogMemoryPreferences()
        preferences.setValue(OPT_OUT, true)

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, cachePreferences = preferences)

        assertTrue(sut.isOptOut())

        sut.close()
    }

    @Test
    fun `the config gates group as the first call when persistOptOut is false`() {
        val http = mockHttp()
        val sut =
            getSut(
                http.url("/").toString(),
                optOut = true,
                persistOptOut = false,
                preloadFeatureFlags = false,
                reloadFeatureFlags = false,
                cachePreferences = storedOptOut(false),
                personProfiles = PersonProfiles.ALWAYS,
            )

        sut.group("company", "acme")

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(0, http.requestCount)

        sut.close()
    }

    @Test
    fun `persisted opt-out gates group as the first call`() {
        val http = mockHttp()
        val url = http.url("/")

        val preferences = PostHogMemoryPreferences()
        preferences.setValue(OPT_OUT, true)

        val sut =
            getSut(
                url.toString(),
                preloadFeatureFlags = false,
                reloadFeatureFlags = false,
                cachePreferences = preferences,
                personProfiles = PersonProfiles.ALWAYS,
            )

        sut.group("company", "acme")

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(0, http.requestCount)

        sut.close()
    }

    @Test
    fun `persisted opt-out is honored again after close and re-setup`() {
        val http = mockHttp()
        val url = http.url("/")

        val preferences = PostHogMemoryPreferences()
        preferences.setValue(OPT_OUT, true)

        // the same instance is re-setup with a fresh config (the static shared API does this),
        // so the resolved value latched into the old config must not satisfy the new one
        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, cachePreferences = preferences)
        assertTrue(sut.isOptOut())
        sut.close()

        val newConfig =
            PostHogConfig(PROJECT_TOKEN, url.toString()).apply {
                this.storagePrefix = tmpDir.newFolder().absolutePath
                this.preloadFeatureFlags = false
                this.cachePreferences = preferences
            }
        sut.setup(newConfig)

        assertTrue(sut.isOptOut())

        sut.close()
    }

    @Test
    fun `persisted person processing is re-read once preferences become available`() {
        val http = mockHttp()
        val url = http.url("/")

        val preferences = LockablePreferences()
        preferences.persisted.setValue(PERSON_PROCESSING, true)

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, cachePreferences = preferences)

        // reads the flag while locked; the miss must not be cached for the process
        sut.capture("locked event")
        preferences.available = true
        sut.capture("unlocked event")

        queueExecutor.shutdownAndAwaitTermination()

        val lockedBatch = serializer.deserialize<PostHogBatchEvent>(http.takeRequest().body.unGzip().reader())
        assertEquals(false, lockedBatch.batch[0].options?.get("process_person_profile"))
        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())
        assertNull(batch.batch[0].options?.get("process_person_profile"))

        sut.close()
    }

    @Test
    fun `reset while preferences are unavailable hands out a new transient anonymous id`() {
        val http = mockHttp()
        val url = http.url("/")

        val preferences = LockablePreferences()
        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, cachePreferences = preferences)

        val lockedAnonymousId = sut.getAnonymousId()
        sut.reset()

        assertNotEquals(lockedAnonymousId, sut.getAnonymousId())

        sut.close()
    }

    @Test
    fun `getDeviceId returns a non-empty value after setup`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        val deviceId = sut.getDeviceId()
        assertTrue(deviceId.isNotBlank())

        sut.close()
    }

    @Test
    fun `getDeviceId equals anonymousId on first init`() {
        val http = mockHttp()
        val url = http.url("/")

        val cachePreferences = PostHogMemoryPreferences()
        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, cachePreferences = cachePreferences)

        val deviceId = sut.getDeviceId()
        val distinctId = sut.distinctId()

        // On first init with no identify, distinctId equals the anonymous ID
        assertEquals(distinctId, deviceId)

        sut.close()
    }

    @Test
    fun `getDeviceId persists across SDK restarts`() {
        val http = mockHttp()
        val url = http.url("/")

        val cachePreferences = PostHogMemoryPreferences()
        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, cachePreferences = cachePreferences)

        val originalDeviceId = sut.getDeviceId()
        sut.close()

        // Re-init with same preferences
        val sut2 = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, cachePreferences = cachePreferences)

        assertEquals(originalDeviceId, sut2.getDeviceId())

        sut2.close()
    }

    @Test
    fun `getDeviceId is preserved across identify`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, personProfiles = PersonProfiles.ALWAYS)

        val originalDeviceId = sut.getDeviceId()
        sut.identify("user-123")

        assertEquals(originalDeviceId, sut.getDeviceId())
        assertEquals("user-123", sut.distinctId())

        sut.close()
    }

    @Test
    fun `getDeviceId is preserved across reset`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, personProfiles = PersonProfiles.ALWAYS)

        val originalDeviceId = sut.getDeviceId()
        sut.identify("user-123")
        sut.reset()

        assertEquals(originalDeviceId, sut.getDeviceId())
        // distinct_id should have changed after reset
        assertNotEquals("user-123", sut.distinctId())

        sut.close()
    }

    @Test
    fun `project-level remote config is preserved across reset`() {
        val http = mockHttp()
        val url = http.url("/")

        val cachePreferences = PostHogMemoryPreferences()
        cachePreferences.setValue(SESSION_REPLAY, mapOf("endpoint" to "/b/"))
        cachePreferences.setValue(ERROR_TRACKING, mapOf("autocaptureExceptions" to true))
        cachePreferences.setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true))
        cachePreferences.setValue(
            SURVEYS,
            listOf(mapOf("id" to "s1", "name" to "Test Survey", "type" to "popover", "questions" to emptyList<Any>())),
        )

        val sut =
            getSut(
                url.toString(),
                preloadFeatureFlags = false,
                reloadFeatureFlags = false,
                surveys = true,
                cachePreferences = cachePreferences,
            )

        sut.identify("user-123")
        sut.reset()

        // reset() keeps the project-level config so each can re-arm on the next /flags reload.
        assertNotNull(cachePreferences.getValue(SESSION_REPLAY))
        assertNotNull(cachePreferences.getValue(ERROR_TRACKING))
        assertNotNull(cachePreferences.getValue(CAPTURE_PERFORMANCE))
        assertNotNull(cachePreferences.getValue(SURVEYS))

        sut.close()
    }

    @Test
    fun `device_id is sent in flags request`() {
        val file = File("src/test/resources/json/flags-v1/basic-flags-no-errors.json")
        val responseFlagsApi = file.readText()

        val http =
            mockHttp(
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)

        val deviceId = sut.getDeviceId()
        assertTrue(deviceId.isNotBlank())

        sut.reloadFeatureFlags()
        remoteConfigExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val body = request.body.unGzip()
        val flagsRequest = serializer.deserialize<Map<String, Any>>(body.reader())

        assertEquals(deviceId, flagsRequest["\$device_id"])

        sut.close()
    }

    @Test
    fun `device_id remains the same in flags request after identify`() {
        val file = File("src/test/resources/json/flags-v1/basic-flags-no-errors.json")
        val responseFlagsApi = file.readText()

        val http =
            mockHttp(
                total = 3,
                response =
                    MockResponse()
                        .setBody(responseFlagsApi),
            )
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, personProfiles = PersonProfiles.ALWAYS)

        val deviceId = sut.getDeviceId()
        sut.identify("user-123")

        // Drain the $identify batch event that gets flushed automatically
        queueExecutor.awaitExecution()
        http.takeRequest()

        sut.reloadFeatureFlags()
        remoteConfigExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val body = request.body.unGzip()
        val flagsRequest = serializer.deserialize<Map<String, Any>>(body.reader())

        assertEquals(deviceId, flagsRequest["\$device_id"])

        sut.close()
    }

    @Test
    fun `getDeviceId lazy-inits for upgrades from older SDK versions`() {
        val http = mockHttp()
        val url = http.url("/")

        // Simulate an upgrade: preferences have an anonymous ID but no device_id
        val cachePreferences = PostHogMemoryPreferences()
        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, cachePreferences = cachePreferences)

        // The device_id should have been initialized during setup
        val deviceId = sut.getDeviceId()
        assertTrue(deviceId.isNotBlank())

        // Clear the device_id to simulate an upgrade scenario where initDeviceId wasn't called
        cachePreferences.remove("deviceId")

        // getDeviceId should lazy-init from the anonymous ID
        val lazyDeviceId = sut.getDeviceId()
        assertTrue(lazyDeviceId.isNotBlank())
        assertEquals(deviceId, lazyDeviceId)

        sut.close()
    }

    private fun exceptionStepMessages(event: com.posthog.PostHogEvent): List<Any?> {
        @Suppress("UNCHECKED_CAST")
        val steps = event.properties!!["\$exception_steps"] as? List<Map<String, Any>> ?: return emptyList()
        return steps.map { it["\$message"] }
    }

    @Test
    fun `an event from a previous run does not carry the current user's registered properties or groups`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)
        sut.identify("current-user")
        sut.register("plan", "pro")
        sut.group("company", "acme")
        sut.addExceptionStep("current run")

        sut.capture(
            "\$exception",
            distinctId = "dead-user",
            properties = mapOf("\$exception_level" to "fatal", PostHog.PREVIOUS_RUN_EVENT_KEY to true),
        )
        queueExecutor.shutdownAndAwaitTermination()

        val events = mutableListOf<com.posthog.PostHogEvent>()
        while (true) {
            val request = http.takeRequest(1, java.util.concurrent.TimeUnit.SECONDS) ?: break
            events += serializer.deserialize<PostHogBatchEvent>(request.body.unGzip().reader()).batch
        }
        val event = events.first { it.event == "\$exception" }
        assertEquals("dead-user", event.distinctId)
        assertNull(event.properties!!["plan"])
        assertNull(event.properties!!["\$groups"])
        assertNull(event.properties!!["\$exception_steps"])
        assertNull(event.properties!![PostHog.PREVIOUS_RUN_EVENT_KEY])
        assertEquals("fatal", event.properties!!["\$exception_level"])

        sut.close()
    }

    @Test
    fun `an event from a previous run does not carry the current user's flags, identified state or screen`() {
        val http = mockHttp(response = MockResponse().setBody(responseFlagsApi))
        http.enqueue(MockResponse().setBody(""))
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false)
        sut.reloadFeatureFlags()
        remoteConfigExecutor.shutdownAndAwaitTermination()
        http.takeRequest()
        sut.identify("current-user")
        sut.screen("Checkout")

        sut.capture(
            "\$exception",
            distinctId = "dead-user",
            properties = mapOf("\$exception_level" to "fatal", PostHog.PREVIOUS_RUN_EVENT_KEY to true),
        )
        queueExecutor.shutdownAndAwaitTermination()

        val events = mutableListOf<com.posthog.PostHogEvent>()
        while (true) {
            val request = http.takeRequest(1, java.util.concurrent.TimeUnit.SECONDS) ?: break
            events += serializer.deserialize<PostHogBatchEvent>(request.body.unGzip().reader()).batch
        }
        val event = events.first { it.event == "\$exception" }
        assertEquals("dead-user", event.distinctId)
        assertNull(event.properties!!["\$feature/4535-funnel-bar-viz"])
        assertNull(event.properties!!["\$active_feature_flags"])
        assertNull(event.properties!!["\$is_identified"])
        assertNull(event.properties!!["\$screen_name"])

        sut.close()
    }

    @Test
    fun `an event from a previous run keeps its own session and never gets the current one`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)
        assertNotNull(sut.getSessionId())

        sut.capture("\$exception", distinctId = "dead-user", properties = mapOf(PostHog.PREVIOUS_RUN_EVENT_KEY to true))
        sut.capture(
            "\$exception",
            distinctId = "dead-user",
            properties = mapOf(PostHog.PREVIOUS_RUN_EVENT_KEY to true, "\$session_id" to "dead-session"),
        )
        queueExecutor.shutdownAndAwaitTermination()

        // capture v1 sends the session at the event's root
        val events = mutableListOf<Map<String, Any?>>()
        while (true) {
            val request = http.takeRequest(1, java.util.concurrent.TimeUnit.SECONDS) ?: break
            events += captureV1Events(request.body.unGzip())
        }
        val exceptions = events.filter { it["event"] == "\$exception" }
        assertEquals(2, exceptions.size)
        assertNull(exceptions[0]["session_id"])
        assertEquals("dead-session", exceptions[1]["session_id"])

        sut.close()
    }

    @Test
    fun `an event from a previous run does not rotate the current session`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)
        val before = PostHogSessionManager.peekSessionId()
        // the current session is past its 24 hours, so reading it through the manager would rotate it
        val later = System.currentTimeMillis() + (1000L * 60 * 60 * 24) + 1
        PostHogSessionManager.setDateProvider(
            object : com.posthog.internal.PostHogDateProvider {
                override fun currentDate() = java.util.Date(later)

                override fun addSecondsToCurrentDate(seconds: Int) = java.util.Date(later + seconds * 1000L)

                override fun currentTimeMillis() = later

                override fun nanoTime() = System.nanoTime()
            },
        )
        try {
            sut.capture("\$exception", distinctId = "dead-user", properties = mapOf(PostHog.PREVIOUS_RUN_EVENT_KEY to true))
            assertEquals(before, PostHogSessionManager.peekSessionId())
        } finally {
            PostHogSessionManager.setDateProvider(com.posthog.internal.PostHogDeviceDateProvider())
            sut.close()
        }
    }

    @Test
    fun `an event from a previous run keeps that run's person processing, not the current one`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)
        // the current user is anonymous, so its own events go without person processing
        sut.capture(
            "\$exception",
            distinctId = "dead-user",
            properties = mapOf(PostHog.PREVIOUS_RUN_EVENT_KEY to true, PostHog.PREVIOUS_RUN_PERSON_PROCESSING_KEY to true),
        )
        sut.capture(
            "\$exception",
            distinctId = "dead-anonymous-user",
            properties = mapOf(PostHog.PREVIOUS_RUN_EVENT_KEY to true, PostHog.PREVIOUS_RUN_PERSON_PROCESSING_KEY to false),
        )
        queueExecutor.shutdownAndAwaitTermination()

        val events = mutableListOf<Map<String, Any?>>()
        while (true) {
            val request = http.takeRequest(1, java.util.concurrent.TimeUnit.SECONDS) ?: break
            events += captureV1Events(request.body.unGzip())
        }
        val exceptions = events.filter { it["event"] == "\$exception" }

        @Suppress("UNCHECKED_CAST")
        fun personProcessing(event: Map<String, Any?>) = (event["options"] as? Map<String, Any?>)?.get("process_person_profile")
        assertNull(personProcessing(exceptions[0]))
        assertEquals(false, personProcessing(exceptions[1]))
        @Suppress("UNCHECKED_CAST")
        val properties = exceptions[0]["properties"] as Map<String, Any?>
        assertNull(properties[PostHog.PREVIOUS_RUN_PERSON_PROCESSING_KEY])

        sut.close()
    }

    @Test
    fun `addExceptionStep attaches ordered steps to the exception event`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.addExceptionStep("A", mapOf("screen" to "cart"))
        sut.addExceptionStep("B")
        sut.addExceptionStep("C")

        sut.captureException(RuntimeException("boom"))

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals("\$exception", theEvent.event)
        assertEquals(listOf("A", "B", "C"), exceptionStepMessages(theEvent))

        sut.close()
    }

    @Test
    fun `addExceptionStep does not overwrite caller-provided exception steps`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.addExceptionStep("buffered")

        sut.captureException(
            RuntimeException("boom"),
            properties = mapOf("\$exception_steps" to listOf(mapOf("\$message" to "caller"))),
        )

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        assertEquals(listOf("caller"), exceptionStepMessages(batch.batch.first()))

        sut.close()
    }

    @Test
    fun `exception steps persist across captures and identity changes`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, flushAt = 100)

        sut.addExceptionStep("A")
        sut.addExceptionStep("B")
        sut.captureException(RuntimeException("first"))

        sut.reset()

        sut.addExceptionStep("C")
        sut.captureException(RuntimeException("second"))

        // flushAt is high so neither capture triggers a flush on its own; flush explicitly
        // so both events land in a single batch
        sut.flush()
        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val exceptions = batch.batch.filter { it.event == "\$exception" }
        assertEquals(listOf("A", "B"), exceptionStepMessages(exceptions[0]))
        assertEquals(listOf("A", "B", "C"), exceptionStepMessages(exceptions[1]))

        sut.close()
    }

    @Test
    fun `addExceptionStep is a no-op when exception steps are disabled`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut =
            getSut(
                url.toString(),
                preloadFeatureFlags = false,
                reloadFeatureFlags = false,
                exceptionStepsEnabled = false,
            )

        sut.addExceptionStep("A")
        sut.captureException(RuntimeException("boom"))

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        assertTrue(exceptionStepMessages(batch.batch.first()).isEmpty())

        sut.close()
    }

    @Test
    fun `addExceptionStep is a no-op when maxBytes is not positive`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut =
            getSut(
                url.toString(),
                preloadFeatureFlags = false,
                reloadFeatureFlags = false,
                exceptionStepsMaxBytes = 0,
            )

        sut.addExceptionStep("A")
        sut.captureException(RuntimeException("boom"))

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        assertTrue(exceptionStepMessages(batch.batch.first()).isEmpty())

        sut.close()
    }

    @Test
    fun `addExceptionStep clears the buffer on optOut and stops buffering while opted out`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.addExceptionStep("before opt-out")
        sut.optOut()
        sut.addExceptionStep("while opted out")
        sut.optIn()

        sut.captureException(RuntimeException("boom"))

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        assertTrue(exceptionStepMessages(batch.batch.first()).isEmpty())

        sut.close()
    }

    @Test
    fun `exception steps attach to a generic capture of the exception event`() {
        // Hybrid SDKs (RN/Flutter) forward steps via addExceptionStep and emit the
        // exception through the generic capture() entry point rather than captureException.
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.addExceptionStep("A")
        sut.addExceptionStep("B")

        sut.capture("\$exception", properties = mapOf("\$exception_message" to "boom"))

        queueExecutor.shutdownAndAwaitTermination()

        val request = http.takeRequest()
        val content = request.body.unGzip()
        val batch = serializer.deserialize<PostHogBatchEvent>(content.reader())

        val theEvent = batch.batch.first()
        assertEquals("\$exception", theEvent.event)
        assertEquals(listOf("A", "B"), exceptionStepMessages(theEvent))

        sut.close()
    }

    @Test
    fun `registerPushNotificationToken posts to push_subscriptions endpoint`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.registerPushNotificationToken(
            deviceToken = "fcm-token",
            appId = "firebase-project",
        )

        queueExecutor.awaitExecution()

        val request = http.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/push_subscriptions/", request.path)

        val parsed = serializer.deserialize<Map<String, Any>>(request.body.unGzip().reader())
        assertEquals("fcm-token", parsed["device_token"])
        assertEquals("firebase-project", parsed["app_id"])
        assertFalse(parsed.containsKey("platform"))
        assertEquals(sut.distinctId(), parsed["distinct_id"])

        sut.close()
    }

    @Test
    fun `explicit FID registration refreshes a delivered subscription while automatic registration skips it`() {
        val http = mockHttp(total = 2)
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.registerPushNotificationToken(
            deviceToken = "firebase-fid",
            appId = "firebase-project",
        )

        queueExecutor.awaitExecution()

        val request = http.takeRequest()
        val parsed = serializer.deserialize<Map<String, Any>>(request.body.unGzip().reader())
        assertEquals("firebase-fid", parsed["device_token"])
        assertEquals("firebase-project", parsed["app_id"])

        (sut as PostHogPushSubscriptionReceiver)
            .registerPushNotificationTokenIfNeeded("firebase-fid", "firebase-project")
        queueExecutor.awaitExecution()
        assertEquals(1, http.requestCount)

        // Firebase may report a successful registration with the same FID after a delivery failure.
        sut.registerPushNotificationToken("firebase-fid", "firebase-project")
        queueExecutor.awaitExecution()
        val refreshed = http.takeRequest(2, TimeUnit.SECONDS)
        assertNotNull(refreshed)
        assertEquals("POST", refreshed.method)
        assertEquals(
            parsed,
            serializer.deserialize<Map<String, Any>>(refreshed.body.unGzip().reader()),
        )
        assertEquals(2, http.requestCount)

        sut.close()
    }

    @Test
    fun `delivered refresh followed by identify registers an unlinked user`() {
        val http = mockHttp(total = 10)
        val storagePrefix = tmpDir.newFolder().absolutePath
        val preferences = PostHogMemoryPreferences()
        val pushExecutors = mutableListOf<java.util.concurrent.ExecutorService>()

        fun pushExecutorOf(client: PostHogInterface): java.util.concurrent.ExecutorService {
            val field = PostHog::class.java.getDeclaredField("pushExecutor")
            field.isAccessible = true
            return (field.get(client) as java.util.concurrent.ExecutorService).also { pushExecutors.add(it) }
        }

        fun fencePush(executor: java.util.concurrent.ExecutorService) {
            executor.submit {}.get(5, TimeUnit.SECONDS)
        }

        try {
            val first =
                getSut(
                    http.url("/").toString(),
                    flushAt = 100,
                    storagePrefix = storagePrefix,
                    preloadFeatureFlags = false,
                    reloadFeatureFlags = false,
                    reuseAnonymousId = true,
                    cachePreferences = preferences,
                )
            val firstPush = pushExecutorOf(first)
            val guestId = first.distinctId()
            first.registerPushNotificationToken("firebase-fid", "firebase-project")
            fencePush(firstPush)
            assertNotNull(http.takeRequest(2, TimeUnit.SECONDS))
            first.close()
            fencePush(firstPush)

            val restarted =
                getSut(
                    http.url("/").toString(),
                    flushAt = 100,
                    storagePrefix = storagePrefix,
                    preloadFeatureFlags = false,
                    reloadFeatureFlags = false,
                    reuseAnonymousId = true,
                    cachePreferences = preferences,
                )
            val push = pushExecutorOf(restarted)
            fencePush(push)
            assertEquals(guestId, restarted.distinctId())
            val heldCompletion = java.util.concurrent.atomic.AtomicReference<((String?) -> Unit)?>(null)
            config.pushIdentityProvider = { id, _, completion ->
                if (id == guestId) {
                    heldCompletion.set(completion)
                } else {
                    completion("jwt-B")
                }
            }

            restarted.registerPushNotificationToken("firebase-fid", "firebase-project")
            fencePush(push)
            assertNotNull(heldCompletion.get())
            restarted.identify("identified-B")
            fencePush(push)
            heldCompletion.get()?.invoke("jwt-A")
            fencePush(push)
            fencePush(push)

            val request = assertNotNull(http.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("/api/push_subscriptions/", request.path)
            val body = serializer.deserialize<Map<String, Any>>(request.body.unGzip().reader())
            assertEquals("identified-B", body["distinct_id"])
            assertEquals("jwt-B", body["identity_token"])
        } finally {
            clients.forEach { it.close() }
            pushExecutors.forEach { it.shutdownAndAwaitTermination() }
        }
    }

    @Test
    fun `registerPushNotificationToken is a no-op when optOut`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), optOut = true, preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.registerPushNotificationToken("fcm-token", "firebase-project")
        queueExecutor.awaitExecution()

        assertEquals(0, http.requestCount)

        sut.close()
    }

    @Test
    fun `registerPushNotificationToken is a no-op when deviceToken is blank`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.registerPushNotificationToken("   ", "firebase-project")
        queueExecutor.awaitExecution()

        assertEquals(0, http.requestCount)

        sut.close()
    }

    @Test
    fun `registerPushNotificationToken is a no-op when appId is blank`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.registerPushNotificationToken("fcm-token", "")
        queueExecutor.awaitExecution()

        assertEquals(0, http.requestCount)

        sut.close()
    }

    @Test
    fun `registerPushNotificationToken after close does not crash and sends nothing`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)
        sut.close()

        sut.registerPushNotificationToken("fcm-token", "firebase-project")

        assertEquals(0, http.requestCount)
    }

    @Test
    fun `capturePushNotificationOpened maps title body and posthog map into notification props`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        // Vector 1: posthog map spread into $notification_* props alongside title/body.
        sut.capturePushNotificationOpened(
            title = "Hello",
            body = "World",
            payload = mapOf("posthog" to mapOf("campaign" to "summer", "message_id" to "42")),
        )

        queueExecutor.shutdownAndAwaitTermination()

        val theEvent = firstBatchEvent(http)
        assertEquals("\$push_notification_opened", theEvent.event)
        assertEquals("Hello", theEvent.properties!!["\$notification_title"])
        assertEquals("World", theEvent.properties!!["\$notification_body"])
        assertEquals("summer", theEvent.properties!!["\$notification_campaign"])
        assertEquals("42", theEvent.properties!!["\$notification_message_id"])

        sut.close()
    }

    @Test
    fun `capturePushNotificationOpened parses posthog data supplied as a json string`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        // FCM data maps are string->string, so the posthog entry arrives as a JSON string.
        sut.capturePushNotificationOpened(
            title = "Hello",
            body = "World",
            payload = mapOf("posthog" to """{"campaign":"summer","message_id":"42"}"""),
        )

        queueExecutor.shutdownAndAwaitTermination()

        val theEvent = firstBatchEvent(http)
        assertEquals("summer", theEvent.properties!!["\$notification_campaign"])
        assertEquals("42", theEvent.properties!!["\$notification_message_id"])

        sut.close()
    }

    @Test
    fun `capturePushNotificationOpened without posthog key only sets title and body`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        // Vector 2: no posthog key -> only title/body props.
        sut.capturePushNotificationOpened(
            title = "Hello",
            body = "World",
            payload = mapOf("google.message_id" to "abc"),
        )

        queueExecutor.shutdownAndAwaitTermination()

        val theEvent = firstBatchEvent(http)
        assertEquals("Hello", theEvent.properties!!["\$notification_title"])
        assertEquals("World", theEvent.properties!!["\$notification_body"])
        assertTrue(
            theEvent.properties!!.keys.none {
                it.startsWith("\$notification_") && it !in setOf("\$notification_title", "\$notification_body")
            },
        )

        sut.close()
    }

    @Test
    fun `capturePushNotificationOpened captures even when all params are null`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.capturePushNotificationOpened()

        queueExecutor.shutdownAndAwaitTermination()

        val theEvent = firstBatchEvent(http)
        assertEquals("\$push_notification_opened", theEvent.event)

        sut.close()
    }

    @Test
    fun `capturePushNotificationOpened sets notification_action for a non-default action`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        sut.capturePushNotificationOpened(title = "Hello", body = "World", action = "reply")

        queueExecutor.shutdownAndAwaitTermination()

        val theEvent = firstBatchEvent(http)
        assertEquals("reply", theEvent.properties!!["\$notification_action"])

        sut.close()
    }

    @Test
    fun `capturePushNotificationOpened omits empty title body and action`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        // Empty strings are treated as absent (matches iOS), so no empty-valued props are sent.
        sut.capturePushNotificationOpened(title = "", body = "", action = "")

        queueExecutor.shutdownAndAwaitTermination()

        val theEvent = firstBatchEvent(http)
        assertEquals("\$push_notification_opened", theEvent.event)
        assertTrue(theEvent.properties!!.keys.none { it.startsWith("\$notification_") })

        sut.close()
    }

    @Test
    fun `capturePushNotificationOpened is a no-op when optOut`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), optOut = true, preloadFeatureFlags = false, reloadFeatureFlags = false)

        // Vector 6: opted out -> no event.
        sut.capturePushNotificationOpened(title = "Hello", body = "World")

        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(0, http.requestCount)

        sut.close()
    }

    private val stepOne = """{"workflow_id":"wf-1","invocation_id":"inv-1","action_id":"step-1"}"""
    private val stepTwo = """{"workflow_id":"wf-1","invocation_id":"inv-1","action_id":"step-2"}"""
    private val pushOpens = CopyOnWriteArrayList<PostHogEvent>()
    private var pushOpenHttp: MockWebServer? = null

    private fun getPushOpenSut(optOut: Boolean = false): PostHogInterface =
        getSut(
            mockHttp().also { pushOpenHttp = it }.url("/").toString(),
            optOut = optOut,
            preloadFeatureFlags = false,
            reloadFeatureFlags = false,
            beforeSend = { event ->
                if (event.event == "\$push_notification_opened") pushOpens.add(event)
                null
            },
        )

    private fun PostHogInterface.captureAutomaticPushOpen(
        posthog: Any?,
        messageId: String = "m-1",
    ) = capturePushNotificationOpened(payload = mapOf("google.message_id" to messageId, "posthog" to posthog))

    private fun PostHogInterface.captureManualPushOpen(posthog: Any?) =
        capturePushNotificationOpened(title = "Hello", body = "World", payload = mapOf("posthog" to posthog))

    @Test
    fun `capturePushNotificationOpened skips a manual repeat of an automatically captured PostHog push`() {
        val sut = getPushOpenSut()

        sut.captureAutomaticPushOpen(stepOne)
        sut.captureManualPushOpen(stepOne)
        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(1, pushOpens.size)
        assertNull(pushOpens.single().properties!!["\$notification_title"])
        assertEquals("inv-1", pushOpens.single().properties!!["\$notification_invocation_id"])

        sut.close()
    }

    @Test
    fun `capturePushNotificationOpened skips an automatic repeat of a manually captured PostHog push`() {
        val sut = getPushOpenSut()

        sut.captureManualPushOpen(mapOf("workflow_id" to "wf-1", "invocation_id" to "inv-1", "action_id" to "step-1"))
        sut.captureAutomaticPushOpen(stepOne)
        sut.captureManualPushOpen(stepOne)
        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(1, pushOpens.size)
        assertEquals("Hello", pushOpens.single().properties!!["\$notification_title"])

        sut.close()
    }

    @Test
    fun `capturePushNotificationOpened captures a resend of the same workflow step`() {
        val sut = getPushOpenSut()

        sut.captureAutomaticPushOpen(stepOne, messageId = "m-1")
        sut.captureAutomaticPushOpen(stepOne, messageId = "m-2")
        sut.captureManualPushOpen(stepOne)
        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(2, pushOpens.size)

        sut.close()
    }

    @Test
    fun `capturePushNotificationOpened skips a repeat report of the same delivery`() {
        val sut = getPushOpenSut()

        sut.captureAutomaticPushOpen(stepOne, messageId = "m-1")
        sut.captureAutomaticPushOpen(stepOne, messageId = "m-1")
        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(1, pushOpens.size)

        sut.close()
    }

    @Test
    fun `capturePushNotificationOpened skips a resend when the first capture carried no delivery id`() {
        val sut = getPushOpenSut()

        sut.captureManualPushOpen(stepOne)
        sut.captureAutomaticPushOpen(stepOne, messageId = "m-2")
        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(1, pushOpens.size)

        sut.close()
    }

    @Test
    fun `capturePushNotificationOpened keys PostHog pushes by invocation and action`() {
        val sut = getPushOpenSut()
        val noAction = """{"workflow_id":"wf-1","invocation_id":"inv-1"}"""
        val otherRun = """{"workflow_id":"wf-1","invocation_id":"inv-2","action_id":"step-1"}"""

        listOf(stepOne, stepTwo, noAction, otherRun).forEach { sut.captureAutomaticPushOpen(it) }
        listOf(stepOne, stepTwo, noAction, otherRun).forEach { sut.captureManualPushOpen(it) }
        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(
            listOf("inv-1" to "step-1", "inv-1" to "step-2", "inv-1" to null, "inv-2" to "step-1"),
            pushOpens.map {
                it.properties!!["\$notification_invocation_id"] to it.properties!!["\$notification_action_id"]
            },
        )

        sut.close()
    }

    @Test
    fun `capturePushNotificationOpened never dedupes a push without a posthog entry`() {
        val sut = getPushOpenSut()

        sut.capturePushNotificationOpened(payload = mapOf("google.message_id" to "m-1"))
        sut.capturePushNotificationOpened(title = "Hello", payload = mapOf("google.message_id" to "m-1"))
        sut.capturePushNotificationOpened()
        sut.capturePushNotificationOpened()
        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(4, pushOpens.size)

        sut.close()
    }

    @Test
    fun `capturePushNotificationOpened never dedupes a push with a malformed posthog entry`() {
        val sut = getPushOpenSut()
        val malformed =
            listOf(
                "{not json",
                """{"action_id":"step-1"}""",
                """{"invocation_id":""}""",
                """{"invocation_id":42}""",
                """["inv-1"]""",
                42,
            )

        malformed.forEach {
            sut.captureAutomaticPushOpen(it)
            sut.captureManualPushOpen(it)
        }
        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(malformed.size * 2, pushOpens.size)

        sut.close()
    }

    @Test
    fun `capturePushNotificationOpened captures a repeat once the dedupe window has passed`() {
        val sut = getPushOpenSut()
        var millis = 0L
        config.dateProvider =
            object : PostHogDateProvider by PostHogDeviceDateProvider() {
                override fun currentTimeMillis(): Long = millis
            }

        sut.captureAutomaticPushOpen(stepOne)
        millis = TimeUnit.MINUTES.toMillis(5) - 1
        sut.captureManualPushOpen(stepOne)
        millis = TimeUnit.MINUTES.toMillis(5)
        sut.captureManualPushOpen(stepOne)
        sut.captureAutomaticPushOpen(stepOne)
        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(listOf(null, "Hello"), pushOpens.map { it.properties!!["\$notification_title"] })

        sut.close()
    }

    @Test
    fun `capturePushNotificationOpened captures a repeat once the wall clock has moved backwards`() {
        val sut = getPushOpenSut()
        var millis = TimeUnit.MINUTES.toMillis(5)
        config.dateProvider =
            object : PostHogDateProvider by PostHogDeviceDateProvider() {
                override fun currentTimeMillis(): Long = millis
            }

        sut.captureAutomaticPushOpen(stepOne)
        millis -= TimeUnit.SECONDS.toMillis(60)
        sut.captureManualPushOpen(stepOne)
        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(listOf(null, "Hello"), pushOpens.map { it.properties!!["\$notification_title"] })

        sut.close()
    }

    @Test
    fun `capturePushNotificationOpened captures once when two reports of one tap race`() {
        val sut = getPushOpenSut()
        val sampled = CountDownLatch(1)
        val secondReportDone = CountDownLatch(1)
        val clock = AtomicLong(TimeUnit.MINUTES.toMillis(5))
        // Parks the first report between sampling the clock and admitting it, so the second report
        // samples later but is admitted first — the inversion that would read as a backwards clock.
        config.dateProvider =
            object : PostHogDateProvider by PostHogDeviceDateProvider() {
                override fun currentTimeMillis(): Long {
                    val now = clock.getAndIncrement()
                    if (sampled.count > 0) {
                        sampled.countDown()
                        secondReportDone.await(200, TimeUnit.MILLISECONDS)
                    }
                    return now
                }
            }

        val firstReport = thread { sut.captureAutomaticPushOpen(stepOne) }
        sampled.await()
        thread { sut.captureManualPushOpen(stepOne) }.join()
        secondReportDone.countDown()
        firstReport.join()
        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(1, pushOpens.size)

        sut.close()
    }

    @Test
    fun `capturePushNotificationOpened evicts the oldest open at the cap`() {
        val sut = getPushOpenSut()

        repeat(21) {
            sut.captureAutomaticPushOpen("""{"invocation_id":"inv-$it","action_id":"step-1"}""")
        }
        sut.captureManualPushOpen("""{"invocation_id":"inv-0","action_id":"step-1"}""")
        sut.captureManualPushOpen("""{"invocation_id":"inv-20","action_id":"step-1"}""")
        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(22, pushOpens.size)
        assertEquals("inv-0", pushOpens.last().properties!!["\$notification_invocation_id"])

        sut.close()
    }

    @Test
    fun `capturePushNotificationOpened does not record a push skipped while opted out`() {
        val sut = getPushOpenSut(optOut = true)

        sut.captureAutomaticPushOpen(stepOne)
        sut.optIn()
        sut.captureManualPushOpen(stepOne)
        sut.captureAutomaticPushOpen(stepOne)
        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(listOf<Any?>("Hello"), pushOpens.map { it.properties!!["\$notification_title"] })

        sut.close()
    }

    @Test
    fun `capturePushNotificationOpened is a no-op after close`() {
        val sut = getPushOpenSut()
        sut.close()

        sut.captureAutomaticPushOpen(stepOne)
        sut.captureManualPushOpen(stepOne)
        queueExecutor.shutdownAndAwaitTermination()

        assertEquals(0, pushOpens.size)
    }

    @Test
    fun `flush retries a push subscription registration deferred while offline`() {
        val http = mockHttp()
        val url = http.url("/")

        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)

        var connected = false
        config.networkStatus =
            object : PostHogNetworkStatus {
                override fun isConnected(): Boolean = connected
            }

        sut.registerPushNotificationToken("fcm-token", "firebase-project")
        queueExecutor.awaitExecution()
        assertEquals(0, http.requestCount)

        connected = true
        sut.flush()
        queueExecutor.awaitExecution()

        val request = http.takeRequest()
        // exactly one request: the queue flush must not have consumed the pending record
        // (regression: the pending file used to live inside the queue's scan directory)
        assertEquals("/api/push_subscriptions/", request.path)
        assertEquals(1, http.requestCount)

        sut.close()
    }

    private fun firstBatchEvent(http: okhttp3.mockwebserver.MockWebServer): PostHogEvent {
        val content = http.takeRequest().body.unGzip()
        return serializer.deserialize<PostHogBatchEvent>(content.reader())!!.batch.first()
    }

    @Test
    fun `session debug keys follow a caller-provided session id`() {
        val http = mockHttp()
        val url = http.url("/")
        val sut =
            getSut(
                url.toString(),
                preloadFeatureFlags = false,
                reloadFeatureFlags = false,
                integration = PostHogSessionReplayHandlerFake(false),
                sessionReplay = true,
            )
        sut.startSession()
        val managerStart = PostHogSessionManager.getSessionStartedAt()
        assertTrue(managerStart > 0)

        // A bridge-supplied id from an older session: uuid7 stamped one hour before the manager's.
        val oneHourMs = 60L * 60 * 1000
        TimeBasedEpochGenerator.setDateProvider(TestDateProvider(managerStart - oneHourMs))
        val callerSessionId = TimeBasedEpochGenerator.generate()
        TimeBasedEpochGenerator.setDateProvider(com.posthog.internal.PostHogDeviceDateProvider())

        sut.capture(SDK_EVENT, DISTINCT_ID, properties = mapOf("\$session_id" to callerSessionId.toString()))
        queueExecutor.shutdownAndAwaitTermination()

        val theEvent = captureV1Events(http.takeRequest().body.unGzip()).first()
        val props = theEvent["properties"] as Map<*, *>
        assertEquals(callerSessionId.toString(), theEvent["session_id"])
        assertEquals(managerStart - oneHourMs, (props["\$sdk_debug_session_start"] as Number).toLong())

        sut.close()
    }

    @Test
    fun `session debug keys are omitted for a non-v7 caller session id`() {
        val http = mockHttp()
        val url = http.url("/")
        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false)
        sut.startSession()

        sut.capture(SDK_EVENT, DISTINCT_ID, properties = mapOf("\$session_id" to java.util.UUID.randomUUID().toString()))
        queueExecutor.shutdownAndAwaitTermination()

        val props = serializer.deserialize<PostHogBatchEvent>(http.takeRequest().body.unGzip().reader()).batch.first().properties!!
        assertEquals("disabled", props["\$recording_status"])
        assertFalse(props.containsKey("\$sdk_debug_session_start"))

        sut.close()
    }

    @Test
    fun `a previous-run exception carries none of the debug keys`() {
        val http = mockHttp()
        val url = http.url("/")
        val integration =
            PostHogSessionReplayHandlerFake(true).apply {
                debugProperties = mapOf("\$recording_status" to "active", "\$sdk_debug_replay_capture_mode" to "screenshot")
            }
        val sut = getSut(url.toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, integration = integration)
        sut.startSession()
        val launchSessionStart = PostHogSessionManager.getSessionStartedAt()

        // The call PostHogNativeCrashIntegration makes on the next launch for a previous process's crash.
        val crashedAt = java.util.Date(launchSessionStart - 24L * 60 * 60 * 1000)
        sut.capture(PostHogEventName.EXCEPTION.event, properties = mapOf("\$exception_list" to emptyList<Any>()), timestamp = crashedAt)
        queueExecutor.shutdownAndAwaitTermination()

        val props = serializer.deserialize<PostHogBatchEvent>(http.takeRequest().body.unGzip().reader()).batch.first().properties!!
        assertFalse(props.containsKey("\$recording_status"))
        assertTrue(
            props.keys.none {
                it.startsWith("\$sdk_debug_")
            },
            "unexpected debug keys: ${props.keys.filter { it.startsWith("\$sdk_debug_") }}",
        )

        sut.close()
    }

    @Test
    fun `a backdated event within the current session keeps the debug keys`() {
        val http = mockHttp()
        val url = http.url("/")
        val sut =
            getSut(
                url.toString(),
                preloadFeatureFlags = false,
                reloadFeatureFlags = false,
                integration = PostHogSessionReplayHandlerFake(false),
                sessionReplay = true,
            )
        sut.startSession()
        val start = PostHogSessionManager.getSessionStartedAt()

        sut.capture(SDK_EVENT, DISTINCT_ID, timestamp = java.util.Date(start + 1))
        queueExecutor.shutdownAndAwaitTermination()

        val props = serializer.deserialize<PostHogBatchEvent>(http.takeRequest().body.unGzip().reader()).batch.first().properties!!
        assertEquals("disabled", props["\$recording_status"])
        assertEquals(start, (props["\$sdk_debug_session_start"] as Number).toLong())

        sut.close()
    }

    private fun heldFlagsServer(
        hold: AtomicBoolean,
        arrived: CountDownLatch,
        release: CountDownLatch,
    ): MockWebServer {
        val heldBody = File("src/test/resources/json/basic-flags-recording-bool-linked-enabled.json").readText()
        val laterBody = """{"featureFlags":{"other-flag":true}}"""
        return httpServers.create().apply {
            dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        if (request.path?.startsWith("/flags") == true) {
                            if (hold.compareAndSet(true, false)) {
                                arrived.countDown()
                                release.await(10, TimeUnit.SECONDS)
                                MockResponse().setBody(heldBody)
                            } else {
                                MockResponse().setBody(laterBody)
                            }
                        } else {
                            MockResponse().setBody("")
                        }
                }
            start()
        }
    }

    @Test
    fun `a flags response in flight at reset is neither served nor persisted for the new identity`() {
        val hold = AtomicBoolean(true)
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val http = heldFlagsServer(hold, arrived, release)
        val prefs = PostHogMemoryPreferences()
        val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, cachePreferences = prefs)

        sut.reloadFeatureFlags()
        assertTrue(arrived.await(5, TimeUnit.SECONDS))
        sut.reset()
        release.countDown()
        remoteConfigExecutor.awaitExecution()

        assertNull(sut.getFeatureFlag("session-replay-flag", null))
        assertNull(prefs.getValue(FEATURE_FLAGS))
    }

    @Test
    fun `the reload reset requests after a stale flags response loads the new identity's flags`() {
        val hold = AtomicBoolean(false)
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val http = heldFlagsServer(hold, arrived, release)
        val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, reloadFeatureFlags = true)
        remoteConfigExecutor.awaitExecution()

        hold.set(true)
        sut.reloadFeatureFlags()
        assertTrue(arrived.await(5, TimeUnit.SECONDS))
        sut.reset()
        release.countDown()
        remoteConfigExecutor.awaitExecution()

        assertNull(sut.getFeatureFlag("session-replay-flag", null))
        assertEquals(true, sut.getFeatureFlag("other-flag", null))
    }

    @Test
    fun `a flags reload requested before reset is not sent after it`() {
        val hold = AtomicBoolean(true)
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val http = heldFlagsServer(hold, arrived, release)
        val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false)

        sut.reloadFeatureFlags()
        assertTrue(arrived.await(5, TimeUnit.SECONDS))
        var errorsLoading: Boolean? = null
        sut.reloadFeatureFlags { errorsLoading = it.errorsLoading }
        sut.reset()
        release.countDown()
        remoteConfigExecutor.awaitExecution()

        assertEquals(1, http.requestCount)
        assertNull(sut.getFeatureFlag("other-flag", null))
        assertEquals(true, errorsLoading)
    }

    @Test
    fun `a reset during the flags cache write leaves no flags on disk`() {
        val http = heldFlagsServer(AtomicBoolean(false), CountDownLatch(1), CountDownLatch(1))
        val inner = PostHogMemoryPreferences()
        val resetDone = AtomicBoolean(false)
        var sut: PostHogInterface? = null
        val prefs =
            object : PostHogPreferences by inner {
                override fun setValue(
                    key: String,
                    value: Any,
                ) {
                    if (key == FEATURE_FLAGS && resetDone.compareAndSet(false, true)) {
                        thread { sut!!.reset() }.join()
                    }
                    inner.setValue(key, value)
                }
            }
        sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, reloadFeatureFlags = false, cachePreferences = prefs)

        sut.reloadFeatureFlags()
        remoteConfigExecutor.awaitExecution()

        assertTrue(resetDone.get())
        assertNull(inner.getValue(FEATURE_FLAGS))
    }

    @Test
    fun `a flags request that read its groups before reset is not served after it`() {
        val http =
            httpServers.create().apply {
                dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            if (request.path?.startsWith("/flags") != true) return MockResponse().setBody("")
                            val body = request.body.unGzip().reader().readText()
                            return if (body.contains("acme")) {
                                MockResponse().setBody("""{"featureFlags":{"a-flag":true}}""")
                            } else {
                                MockResponse().setBody("""{"featureFlags":{"b-flag":true}}""")
                            }
                        }
                    }
                start()
            }
        val inner = PostHogMemoryPreferences()
        val racerParked = CountDownLatch(1)
        val racerRelease = CountDownLatch(1)
        val racerName = "flags-groups-racer"
        val prefs =
            object : PostHogPreferences by inner {
                override fun getValue(
                    key: String,
                    defaultValue: Any?,
                ): Any? {
                    val value = inner.getValue(key, defaultValue)
                    if (key == GROUPS && Thread.currentThread().name == racerName) {
                        racerParked.countDown()
                        racerRelease.await(10, TimeUnit.SECONDS)
                    }
                    return value
                }
            }
        val sut = getSut(http.url("/").toString(), preloadFeatureFlags = false, reloadFeatureFlags = true, cachePreferences = prefs)
        sut.group("company", "acme")
        remoteConfigExecutor.awaitExecution()

        val racer = thread(name = racerName) { sut.reloadFeatureFlags() }
        assertTrue(racerParked.await(5, TimeUnit.SECONDS))
        sut.reset()
        remoteConfigExecutor.awaitExecution()
        racerRelease.countDown()
        racer.join(5000)
        remoteConfigExecutor.awaitExecution()

        assertNull(sut.getFeatureFlag("a-flag", null))
        assertEquals(true, sut.getFeatureFlag("b-flag", null))
    }

    @Test
    fun `flags reload completing session rotation between isSessionReplayActive and reconciliation does not deactivate replay`() {
        val server = httpServers.create()
        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true))
                setValue(
                    SESSION_REPLAY,
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogConfig(PROJECT_TOKEN, server.url("/").toString()).apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                cachePreferences = prefs
                sessionReplay = true
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
            }

        val active = AtomicBoolean(false)
        val rotateOnNextFlags = AtomicBoolean(false)
        val completeRotationOnNextIsActiveRead = AtomicBoolean(false)
        val handler =
            object : PostHogIntegration, PostHogSessionReplayHandler {
                override fun install(postHog: PostHogInterface) {}

                override fun uninstall() {}

                override fun start(resumeCurrent: Boolean) {
                    active.set(true)
                }

                override fun stop() {
                    active.set(false)
                }

                override fun isActive(): Boolean {
                    val current = active.get()
                    if (!current && completeRotationOnNextIsActiveRead.compareAndSet(true, false)) {
                        active.set(true)
                        config.replayNetworkState.completeSessionRotation(resumed = true)
                    }
                    return current
                }

                override fun debugProperties(): Map<String, Any> = emptyMap()

                override fun onEvent(
                    event: String,
                    properties: Map<String, Any>?,
                ) {}

                override fun onSessionIdChanged() {}

                override fun onFeatureFlagsLoaded() {
                    if (rotateOnNextFlags.compareAndSet(true, false)) {
                        config.replayNetworkState.beginSessionRotation()
                        active.set(false)
                        completeRotationOnNextIsActiveRead.set(true)
                    }
                }
            }
        config.addIntegration(handler)

        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.contains("/config") ->
                            MockResponse()
                                .setResponseCode(200)
                                .setBody("""{"hasFeatureFlags":true,"sessionRecording":{"endpoint":"/s/"}}""")
                        path.contains("/flags") ->
                            MockResponse().setResponseCode(500).setBody("error")
                        else -> MockResponse().setResponseCode(200).setBody("{}")
                    }
                }
            }

        val postHog = PostHog.with(config) as PostHog
        val blockerStarted = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)
        val payloadTaskRan = AtomicBoolean(false)
        try {
            assertTrue(postHog.isSessionReplayActive())
            val stopGenBefore = config.replayNetworkState.getStopGeneration()
            val snapshotBefore = config.replayNetworkState.captureStartSnapshot(currentlyActiveFromInstance = true)
            assertTrue(snapshotBefore.replayActiveAtStart)

            assertTrue(
                config.replayNetworkCaptureProcessor.enqueue(0L) {
                    blockerStarted.countDown()
                    releaseBlocker.await(5, TimeUnit.SECONDS)
                },
            )
            assertTrue(blockerStarted.await(5, TimeUnit.SECONDS))
            assertTrue(
                config.replayNetworkCaptureProcessor.enqueue(128L) {
                    payloadTaskRan.set(true)
                },
            )

            rotateOnNextFlags.set(true)
            val reloadDone = CountDownLatch(1)
            postHog.reloadFeatureFlags { reloadDone.countDown() }
            assertTrue(reloadDone.await(5, TimeUnit.SECONDS))

            releaseBlocker.countDown()
            assertTrue(config.replayNetworkCaptureProcessor.awaitIdle(5_000L))

            assertTrue(active.get())
            assertFalse(config.replayNetworkState.isSessionRotationInProgress())
            assertEquals(stopGenBefore, config.replayNetworkState.getStopGeneration())
            assertTrue(config.replayNetworkState.canRecordContinuous(snapshotBefore, currentlyActiveFromInstance = true))
            assertTrue(payloadTaskRan.get())
        } finally {
            releaseBlocker.countDown()
            postHog.close()
        }
    }

    @Test
    fun `remote config callback completing session rotation between isSessionReplayActive and reconciliation does not deactivate replay`() {
        val server = httpServers.create()
        val storage = tmpDir.newFolder().absolutePath
        val prefs =
            PostHogMemoryPreferences().apply {
                setValue(CAPTURE_PERFORMANCE, mapOf("network_timing" to true))
                setValue(
                    SESSION_REPLAY,
                    mapOf(
                        "endpoint" to "/s/",
                        "networkPayloadCapture" to mapOf("recordHeaders" to true, "recordBody" to true),
                    ),
                )
            }
        val config =
            PostHogConfig(PROJECT_TOKEN, server.url("/").toString()).apply {
                storagePrefix = File(storage, "events").absolutePath
                replayStoragePrefix = File(storage, "snapshots").absolutePath
                logsStoragePrefix = File(storage, "logs").absolutePath
                aiStoragePrefix = File(storage, "ai").absolutePath
                cachePreferences = prefs
                sessionReplay = true
                preloadFeatureFlags = false
                sendFeatureFlagEvent = false
            }

        val active = AtomicBoolean(false)
        val rotateOnNextRemoteConfig = AtomicBoolean(false)
        val completeRotationOnNextIsActiveRead = AtomicBoolean(false)
        val handler =
            object : PostHogIntegration, PostHogSessionReplayHandler {
                override fun install(postHog: PostHogInterface) {}

                override fun uninstall() {}

                override fun start(resumeCurrent: Boolean) {
                    active.set(true)
                }

                override fun stop() {
                    active.set(false)
                }

                override fun isActive(): Boolean {
                    val current = active.get()
                    if (!current && completeRotationOnNextIsActiveRead.compareAndSet(true, false)) {
                        active.set(true)
                        config.replayNetworkState.completeSessionRotation(resumed = true)
                    }
                    return current
                }

                override fun onRemoteConfig(loaded: Boolean) {
                    if (loaded && rotateOnNextRemoteConfig.compareAndSet(true, false)) {
                        config.replayNetworkState.beginSessionRotation()
                        active.set(false)
                        completeRotationOnNextIsActiveRead.set(true)
                    }
                }

                override fun debugProperties(): Map<String, Any> = emptyMap()

                override fun onEvent(
                    event: String,
                    properties: Map<String, Any>?,
                ) {}

                override fun onSessionIdChanged() {}

                override fun onFeatureFlagsLoaded() {}
            }
        config.addIntegration(handler)

        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.contains("/config") ->
                            MockResponse()
                                .setResponseCode(200)
                                .setBody("""{"hasFeatureFlags":true,"sessionRecording":{"endpoint":"/s/"}}""")
                        path.contains("/flags") ->
                            MockResponse()
                                .setResponseCode(200)
                                .setBody("""{"featureFlags":{"flag-a":true}}""")
                        else -> MockResponse().setResponseCode(200).setBody("{}")
                    }
                }
            }

        val postHog = PostHog.with(config) as PostHog
        try {
            assertTrue(postHog.isSessionReplayActive())
            val stopGenBefore = config.replayNetworkState.getStopGeneration()
            val snapshotBefore = config.replayNetworkState.captureStartSnapshot(currentlyActiveFromInstance = true)
            assertTrue(snapshotBefore.replayActiveAtStart)

            rotateOnNextRemoteConfig.set(true)
            val reloadDone = CountDownLatch(1)
            postHog.reloadFeatureFlags { reloadDone.countDown() }
            assertTrue(reloadDone.await(5, TimeUnit.SECONDS))

            assertTrue(active.get())
            assertFalse(config.replayNetworkState.isSessionRotationInProgress())
            assertEquals(stopGenBefore, config.replayNetworkState.getStopGeneration())
            assertTrue(config.replayNetworkState.canRecordContinuous(snapshotBefore, currentlyActiveFromInstance = true))
        } finally {
            postHog.close()
        }
    }
}
