package com.posthog

import com.posthog.internal.FeatureFlag
import com.posthog.internal.FeatureFlagMetadata
import com.posthog.internal.PostHogContext
import com.posthog.internal.PostHogFeatureFlagCalledCache
import com.posthog.internal.PostHogFeatureFlagsInterface
import com.posthog.internal.PostHogMemoryPreferences
import com.posthog.internal.PostHogPreferences
import com.posthog.internal.PostHogPreferences.Companion.GROUPS
import com.posthog.internal.PostHogPreferences.Companion.OPT_OUT
import com.posthog.internal.PostHogQueueInterface
import com.posthog.internal.PostHogSerializer
import com.posthog.internal.PostHogThreadFactory
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import java.io.File
import java.util.Date
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class PostHogStatelessTest {
    @get:Rule
    val tmpDir = TemporaryFolder()

    private val queueExecutor =
        Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestQueueStateless"))
    private val featureFlagsExecutor =
        Executors.newSingleThreadScheduledExecutor(PostHogThreadFactory("TestFeatureFlagsStateless"))
    private val serializer = PostHogSerializer(PostHogConfig(PROJECT_TOKEN))
    private lateinit var config: PostHogConfig
    private lateinit var sut: TestablePostHogStateless

    // Testable version of PostHogStateless that exposes protected methods
    private class TestablePostHogStateless(
        queueExecutor: java.util.concurrent.ExecutorService,
        featureFlagsExecutor: java.util.concurrent.ExecutorService,
    ) : PostHogStateless(queueExecutor, featureFlagsExecutor) {
        fun isEnabledPublic(): Boolean = isEnabled()

        fun setMockQueue(queue: PostHogQueueInterface<PostHogEvent>) {
            // setup() started a real queue with a repeating flush timer, and teardown stops only the mock.
            this.queue?.stop()
            this.queue = queue
        }

        fun setMockFeatureFlags(featureFlags: PostHogFeatureFlagsInterface) {
            this.featureFlags = featureFlags
        }

        fun testMergeGroups(givenGroups: Map<String, String>?): Map<String, String>? {
            return mergeGroups(givenGroups)
        }

        fun featureFlagsCalledCacheSize(): Int {
            val field = PostHogStateless::class.java.getDeclaredField("featureFlagsCalled")
            field.isAccessible = true
            return (field.get(this) as? PostHogFeatureFlagCalledCache)?.size() ?: 0
        }

        fun getPreferencesPublic(): PostHogPreferences {
            return getPreferences()
        }
    }

    // Mock classes for testing
    private class MockQueue : PostHogQueueInterface<PostHogEvent> {
        val events = mutableListOf<PostHogEvent>()
        var isStarted = false
        var isStopped = false
        var flushed = false

        override val size: Int
            get() = events.size

        override fun add(record: PostHogEvent) {
            events.add(record)
        }

        override fun start() {
            isStarted = true
        }

        override fun stop() {
            isStopped = true
        }

        override fun flush() {
            flushed = true
        }

        override fun clear() {
            events.clear()
        }
    }

    private class MockFeatureFlags : PostHogFeatureFlagsInterface {
        var minimalFlagCalledEvents = false
        private val flags = mutableMapOf<String, Any>()
        private val payloads = mutableMapOf<String, Any?>()
        private val details = mutableMapOf<String, FeatureFlag>()

        fun setFlag(
            key: String,
            value: Any,
        ) {
            flags[key] = value
        }

        fun setFlagDetails(
            key: String,
            flag: FeatureFlag,
        ) {
            flags[key] = flag.variant ?: flag.enabled
            details[key] = flag
        }

        fun setFlagWithPayload(
            key: String,
            flagValue: Any,
            payload: Any?,
        ) {
            flags[key] = flagValue
            payloads[key] = payload
        }

        fun clearFlag(key: String) {
            flags.remove(key)
            payloads.remove(key)
        }

        override fun getFeatureFlagResult(
            key: String,
            distinctId: String?,
            groups: Map<String, String>?,
            personProperties: Map<String, Any?>?,
            groupProperties: Map<String, Map<String, Any?>>?,
        ): FeatureFlagResult? {
            val value = flags[key] ?: return null
            val payload = payloads[key]

            val (enabled, variant) =
                when (value) {
                    is Boolean -> value to null
                    is String -> true to value
                    else -> return null
                }

            return FeatureFlagResult(key, enabled, variant, payload)
        }

        fun getFeatureFlag(
            key: String,
            defaultValue: Any? = null,
            distinctId: String? = null,
            groups: Map<String, String>? = null,
            personProperties: Map<String, Any?>? = null,
            groupProperties: Map<String, Map<String, Any?>>? = null,
        ): Any? {
            val result = getFeatureFlagResult(key, distinctId, groups, personProperties, groupProperties)
            return result?.value ?: defaultValue
        }

        fun getFeatureFlagPayload(
            key: String,
            defaultValue: Any? = null,
            distinctId: String? = null,
            groups: Map<String, String>? = null,
            personProperties: Map<String, Any?>? = null,
            groupProperties: Map<String, Map<String, Any?>>? = null,
        ): Any? {
            return getFeatureFlagResult(key, distinctId, groups, personProperties, groupProperties)?.payload ?: defaultValue
        }

        override fun getFeatureFlags(
            distinctId: String?,
            groups: Map<String, String>?,
            personProperties: Map<String, Any?>?,
            groupProperties: Map<String, Map<String, Any?>>?,
        ): Map<String, Any> {
            return flags.toMap()
        }

        override fun getRequestId(
            distinctId: String?,
            groups: Map<String, String>?,
            personProperties: Map<String, Any?>?,
            groupProperties: Map<String, Map<String, Any?>>?,
        ): String? {
            return null
        }

        override fun getEvaluatedAt(
            distinctId: String?,
            groups: Map<String, String>?,
            personProperties: Map<String, Any?>?,
            groupProperties: Map<String, Map<String, Any?>>?,
        ): Long? {
            return null
        }

        override fun getFeatureFlagDetails(
            key: String,
            distinctId: String?,
            groups: Map<String, String>?,
            personProperties: Map<String, Any?>?,
            groupProperties: Map<String, Map<String, Any?>>?,
        ): FeatureFlag? {
            return details[key]
        }

        override fun isMinimalFlagCalledEventsEnabled(): Boolean = minimalFlagCalledEvents

        override fun clear() {
            flags.clear()
            payloads.clear()
            details.clear()
        }
    }

    @BeforeTest
    fun setUp() {
        // Reset shared instance to avoid test interference
        PostHogStateless.resetSharedInstance()
    }

    @AfterTest
    fun tearDown() {
        if (::sut.isInitialized) {
            sut.close()
        }
        queueExecutor.shutdownAndAwaitTermination()
        featureFlagsExecutor.shutdownAndAwaitTermination()
        tmpDir.root.deleteRecursively()
    }

    private fun createConfig(
        host: String = "https://api.posthog.com",
        optOut: Boolean = false,
        sendFeatureFlagEvent: Boolean = true,
        personProfiles: PersonProfiles = PersonProfiles.ALWAYS,
        storagePrefix: String = tmpDir.newFolder().absolutePath,
    ): PostHogConfig {
        return PostHogConfig(PROJECT_TOKEN, host).apply {
            this.optOut = optOut
            this.sendFeatureFlagEvent = sendFeatureFlagEvent
            this.personProfiles = personProfiles
            this.storagePrefix = File(storagePrefix, "events").absolutePath
            this.cachePreferences = PostHogMemoryPreferences()
        }
    }

    private fun createStatelessInstance(): TestablePostHogStateless {
        return TestablePostHogStateless(queueExecutor, featureFlagsExecutor)
    }

    // Setup and Lifecycle Tests
    @Test
    fun `setup configures instance correctly`() {
        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)

        assertTrue(sut.isEnabledPublic())
    }

    @Test
    fun `setup no-ops for empty trimmed api key after logger initialization`() {
        sut = createStatelessInstance()
        val mockLogger = TestLogger()
        config = PostHogConfig(" \n\t ", "https://api.posthog.com").apply { logger = mockLogger }

        sut.setup(config)

        assertFalse(sut.isEnabledPublic())
        assertTrue(mockLogger.warnings.any { it.contains("PostHog SDK is disabled because the project token is required") })
    }

    @Test
    fun `setup no-ops for a personal API key`() {
        sut = createStatelessInstance()
        val mockLogger = TestLogger()
        config = PostHogConfig("phx_personal", "https://api.posthog.com").apply { logger = mockLogger }

        sut.setup(config)

        assertFalse(sut.isEnabledPublic())
        assertTrue(mockLogger.warnings.any { it.contains("PostHog SDK is disabled because the project token is a personal API key") })
    }

    @Test
    fun `setup logs warning when called multiple times`() {
        sut = createStatelessInstance()
        config = createConfig()
        val mockLogger = TestLogger()
        config.logger = mockLogger

        sut.setup(config)
        sut.setup(config)

        assertTrue(mockLogger.messages.any { it.contains("Setup called despite already being setup!") })
    }

    @Test
    fun `setup prevents duplicate API keys`() {
        val sut1 = createStatelessInstance()
        val sut2 = createStatelessInstance()
        val config1 = createConfig()
        val config2 = createConfig()
        val mockLogger = TestLogger()
        config2.logger = mockLogger

        sut1.setup(config1)
        sut2.setup(config2)

        assertTrue(mockLogger.messages.any { it.contains("already has a PostHog instance") })

        sut1.close()
        sut2.close()
    }

    @Test
    fun `close disables instance and stops queue`() {
        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        assertTrue(sut.isEnabledPublic())

        sut.close()
        assertFalse(sut.isEnabledPublic())
    }

    @Test
    fun `close handles errors gracefully`() {
        sut = createStatelessInstance()
        config = createConfig()
        val mockLogger = TestLogger()
        config.logger = mockLogger

        sut.close() // Close without setup

        // Should not throw exceptions
        assertFalse(sut.isEnabledPublic())
    }

    // Configuration Tests
    @Test
    fun `optOut sets correct state`() {
        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        assertFalse(sut.isOptOut())

        sut.optOut()
        assertTrue(sut.isOptOut())
    }

    @Test
    fun `optIn sets correct state`() {
        sut = createStatelessInstance()
        config = createConfig(optOut = true)

        sut.setup(config)
        assertTrue(sut.isOptOut())

        sut.optIn()
        assertFalse(sut.isOptOut())
    }

    @Test
    fun `stateless optOut preferences are isolated between instances`() {
        sut = createStatelessInstance()
        config = createConfig().apply { persistOptOut = true }
        sut.setup(config)
        sut.optOut()
        assertTrue(sut.isOptOut())
        assertEquals(true, sut.getPreferencesPublic().getValue(OPT_OUT))
        sut.close()

        // Stateless setup deliberately owns an instance-local memory store.
        sut = createStatelessInstance()
        config = createConfig().apply { persistOptOut = true }
        sut.setup(config)
        assertFalse(sut.isOptOut())
        assertNull(sut.getPreferencesPublic().getValue(OPT_OUT))
    }

    @Test
    fun `a stored optOut does not outrank the config when persistOptOut is false`() {
        sut = createStatelessInstance()
        sut.getPreferencesPublic().setValue(OPT_OUT, true)
        config = createConfig().apply { persistOptOut = false }

        sut.setup(config)

        assertFalse(sut.isOptOut())
    }

    @Test
    fun `a stored optOut outranks the config by default`() {
        sut = createStatelessInstance()
        sut.getPreferencesPublic().setValue(OPT_OUT, true)
        config = createConfig()

        sut.setup(config)

        assertTrue(sut.isOptOut())
    }

    @Test
    fun `optOut is not stored when persistOptOut is false`() {
        sut = createStatelessInstance()
        config = createConfig().apply { persistOptOut = false }

        sut.setup(config)
        sut.optOut()

        assertTrue(sut.isOptOut())
        assertNull(sut.getPreferencesPublic().getValue(OPT_OUT))
    }

    @Test
    fun `isOptOut returns true when not enabled`() {
        sut = createStatelessInstance()

        assertTrue(sut.isOptOut())
    }

    @Test
    fun `debug mode can be toggled`() {
        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        assertFalse(config.debug)

        sut.debug(true)
        assertTrue(config.debug)

        sut.debug(false)
        assertFalse(config.debug)
    }

    // Event Capture Tests
    @Test
    fun `captureStateless creates and queues event`() {
        val mockQueue = MockQueue()
        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        sut.captureStateless(
            event = "test_event",
            distinctId = "user123",
            properties = mapOf("prop1" to "value1"),
            userProperties = mapOf("name" to "John"),
            userPropertiesSetOnce = mapOf("signup_date" to "2024-01-01"),
            groups = mapOf("company" to "acme"),
        )

        assertEquals(1, mockQueue.events.size)
        val event = mockQueue.events.first()
        assertEquals("test_event", event.event)
        assertEquals("user123", event.distinctId)
        assertEquals("value1", event.properties!!["prop1"])
        assertEquals(mapOf("name" to "John"), event.properties!!["\$set"])
        assertEquals(mapOf("signup_date" to "2024-01-01"), event.properties!!["\$set_once"])
        assertEquals(mapOf("company" to "acme"), event.properties!!["\$groups"])
    }

    @Test
    fun `captureStateless drops an event with an empty name`() {
        val mockQueue = MockQueue()
        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        sut.captureStateless(event = "", distinctId = "user123")

        assertTrue(mockQueue.events.isEmpty())
    }

    @Test
    fun `captureStateless merges typed values over the same maps in properties per key`() {
        val mockQueue = MockQueue()
        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        sut.captureStateless(
            event = "test_event",
            distinctId = "user123",
            properties =
                mapOf(
                    "\$set" to mapOf("name" to "caller", "plan" to "free"),
                    "\$set_once" to mapOf("first" to "caller", "source" to "ad"),
                    "\$groups" to mapOf("company" to "caller", "team" to "core"),
                ),
            userProperties = mapOf("name" to "typed"),
            userPropertiesSetOnce = mapOf("first" to "typed"),
            groups = mapOf("company" to "typed"),
        )

        val properties = mockQueue.events.single().properties!!
        assertEquals(mapOf("name" to "typed", "plan" to "free"), properties["\$set"])
        assertEquals(mapOf("first" to "typed", "source" to "ad"), properties["\$set_once"])
        assertEquals(mapOf("company" to "typed", "team" to "core"), properties["\$groups"])
    }

    private class IgnoredExceptionStub(message: String) : RuntimeException(message)

    @Test
    fun `captureExceptionStateless drops throwables matching ignoredExceptionTypes`() {
        val mockQueue = MockQueue()
        sut = createStatelessInstance()
        config = createConfig()
        config.errorTrackingConfig.ignoredExceptionTypes.add(IgnoredExceptionStub::class.java)

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        sut.captureExceptionStateless(IgnoredExceptionStub("boom"), distinctId = "user123")

        assertEquals(0, mockQueue.events.size)
    }

    @Test
    fun `captureExceptionStateless keeps throwables not in ignoredExceptionTypes`() {
        val mockQueue = MockQueue()
        sut = createStatelessInstance()
        config = createConfig()
        config.errorTrackingConfig.ignoredExceptionTypes.add(IgnoredExceptionStub::class.java)

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        sut.captureExceptionStateless(IllegalStateException("boom"), distinctId = "user123")

        assertEquals(1, mockQueue.events.size)
        assertEquals("\$exception", mockQueue.events.first().event)
    }

    @Test
    fun `captureStateless does nothing when not enabled`() {
        val mockQueue = MockQueue()
        sut = createStatelessInstance()
        sut.setMockQueue(mockQueue)

        sut.captureStateless("test", "user123")

        assertEquals(0, mockQueue.events.size)
    }

    @Test
    fun `captureStateless does nothing when opted out`() {
        val mockQueue = MockQueue()
        sut = createStatelessInstance()
        config = createConfig(optOut = true)

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        sut.captureStateless("test", "user123")

        assertEquals(0, mockQueue.events.size)
    }

    @Test
    fun `captureStateless handles feature flags when enabled`() {
        val mockQueue = MockQueue()
        val mockFeatureFlags = MockFeatureFlags()
        mockFeatureFlags.setFlag("test_flag", true)
        mockFeatureFlags.setFlag("empty_variant_flag", "")

        sut = createStatelessInstance()
        config = createConfig(sendFeatureFlagEvent = true)

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        sut.setMockFeatureFlags(mockFeatureFlags)

        sut.captureStateless("test", "user123")

        assertEquals(1, mockQueue.events.size)
        val event = mockQueue.events.first()
        assertEquals(true, event.properties!!["\$feature/test_flag"])
        assertEquals("", event.properties!!["\$feature/empty_variant_flag"])
        assertFalse(event.properties!!.containsKey("\$active_feature_flags"))
    }

    @Test
    fun `captureStateless keeps a registered active_feature_flags value`() {
        val mockQueue = MockQueue()
        val mockFeatureFlags = MockFeatureFlags()
        mockFeatureFlags.setFlag("test_flag", true)

        sut = createStatelessInstance()
        config = createConfig(sendFeatureFlagEvent = true)

        sut.setup(config)
        sut.setMockQueue(mockQueue)
        sut.setMockFeatureFlags(mockFeatureFlags)
        sut.getPreferencesPublic().setValue("\$active_feature_flags", listOf("registered"))

        sut.captureStateless("test", "user123")
        sut.captureStateless("test", "user123", properties = mapOf("\$active_feature_flags" to listOf("custom")))

        assertEquals(2, mockQueue.events.size)
        assertEquals(true, mockQueue.events[0].properties!!["\$feature/test_flag"])
        assertEquals(listOf("registered"), mockQueue.events[0].properties!!["\$active_feature_flags"])
        assertEquals(listOf("custom"), mockQueue.events[1].properties!!["\$active_feature_flags"])
    }

    // Feature Flags Tests
    @Test
    fun `isFeatureEnabledStateless returns correct value`() {
        val mockFeatureFlags = MockFeatureFlags()
        mockFeatureFlags.setFlag("test_flag", true)

        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        sut.setMockFeatureFlags(mockFeatureFlags)

        assertTrue(sut.isFeatureEnabledStateless("user123", "test_flag"))
        assertFalse(sut.isFeatureEnabledStateless("user123", "non_existent_flag"))
    }

    @Test
    fun `isFeatureEnabledStateless returns default when not enabled`() {
        sut = createStatelessInstance()

        assertFalse(sut.isFeatureEnabledStateless("user123", "test_flag"))
        assertTrue(sut.isFeatureEnabledStateless("user123", "test_flag", true))
    }

    @Test
    fun `getFeatureFlagStateless returns correct value`() {
        val mockFeatureFlags = MockFeatureFlags()
        mockFeatureFlags.setFlag("string_flag", "variant_a")

        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        sut.setMockFeatureFlags(mockFeatureFlags)

        assertEquals("variant_a", sut.getFeatureFlagStateless("user123", "string_flag"))
        assertEquals("default", sut.getFeatureFlagStateless("user123", "non_existent", "default"))
    }

    @Test
    fun `getFeatureFlagPayloadStateless returns correct value`() {
        val mockFeatureFlags = MockFeatureFlags()
        mockFeatureFlags.setFlagWithPayload("payload_flag", true, mapOf("key" to "value"))

        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        sut.setMockFeatureFlags(mockFeatureFlags)

        assertEquals(
            mapOf("key" to "value"),
            sut.getFeatureFlagPayloadStateless("user123", "payload_flag"),
        )
        assertEquals(
            "default",
            sut.getFeatureFlagPayloadStateless("user123", "non_existent", "default"),
        )
    }

    @Test
    fun `getFeatureFlagResultStateless returns correct value`() {
        val mockFeatureFlags = MockFeatureFlags()
        mockFeatureFlags.setFlagWithPayload("test_flag", true, mapOf("key" to "value"))

        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        sut.setMockFeatureFlags(mockFeatureFlags)

        val result = sut.getFeatureFlagResultStateless("user123", "test_flag")
        assertNotNull(result)
        assertEquals("test_flag", result.key)
        assertTrue(result.enabled)
        assertNull(result.variant)
        assertEquals(mapOf("key" to "value"), result.payload)
        assertEquals(true, result.value)
    }

    @Test
    fun `getFeatureFlagResultStateless returns null for non-existent flag`() {
        val mockFeatureFlags = MockFeatureFlags()

        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        sut.setMockFeatureFlags(mockFeatureFlags)

        val result = sut.getFeatureFlagResultStateless("user123", "non_existent")
        assertNull(result)
    }

    @Test
    fun `getFeatureFlagResultStateless returns null when not enabled`() {
        sut = createStatelessInstance()

        val result = sut.getFeatureFlagResultStateless("user123", "test_flag")
        assertNull(result)
    }

    @Test
    fun `getFeatureFlagResultStateless returns variant flag correctly`() {
        val mockFeatureFlags = MockFeatureFlags()
        mockFeatureFlags.setFlag("variant_flag", "variant_a")

        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        sut.setMockFeatureFlags(mockFeatureFlags)

        val result = sut.getFeatureFlagResultStateless("user123", "variant_flag")
        assertNotNull(result)
        assertEquals("variant_flag", result.key)
        assertTrue(result.enabled)
        assertEquals("variant_a", result.variant)
        assertNull(result.payload)
        assertEquals("variant_a", result.value)
    }

    @Test
    fun `getFeatureFlagResultStateless captures feature flag called event`() {
        val mockQueue = MockQueue()
        val mockFeatureFlags = MockFeatureFlags()
        mockFeatureFlags.setFlag("test_flag", true)

        sut = createStatelessInstance()
        config = createConfig(sendFeatureFlagEvent = true)

        sut.setup(config)
        sut.setMockQueue(mockQueue)
        sut.setMockFeatureFlags(mockFeatureFlags)

        sut.getFeatureFlagResultStateless("user123", "test_flag")

        assertEquals(1, mockQueue.events.size)
        val event = mockQueue.events.first()
        assertEquals("\$feature_flag_called", event.event)
        assertEquals("user123", event.distinctId)
        assertEquals("test_flag", event.properties!!["\$feature_flag"])
        assertEquals(true, event.properties!!["\$feature_flag_response"])
        // no flag details available, so the has_experiment property is omitted
        assertFalse(event.properties!!.containsKey("\$feature_flag_has_experiment"))
    }

    @Test
    fun `feature flag called event reports has_experiment from flag metadata`() {
        val mockQueue = MockQueue()
        val mockFeatureFlags = MockFeatureFlags()
        mockFeatureFlags.setFlagDetails(
            "experiment_flag",
            FeatureFlag(
                key = "experiment_flag",
                enabled = true,
                variant = null,
                metadata = FeatureFlagMetadata(id = 1, payload = null, version = 1, hasExperiment = true),
                reason = null,
            ),
        )
        mockFeatureFlags.setFlagDetails(
            "plain_flag",
            FeatureFlag(
                key = "plain_flag",
                enabled = true,
                variant = null,
                metadata = FeatureFlagMetadata(id = 2, payload = null, version = 1, hasExperiment = false),
                reason = null,
            ),
        )

        sut = createStatelessInstance()
        config = createConfig(sendFeatureFlagEvent = true)

        sut.setup(config)
        sut.setMockQueue(mockQueue)
        sut.setMockFeatureFlags(mockFeatureFlags)

        sut.getFeatureFlagResultStateless("user123", "experiment_flag")
        sut.getFeatureFlagResultStateless("user123", "plain_flag")

        assertEquals(2, mockQueue.events.size)
        assertEquals(true, mockQueue.events[0].properties!!["\$feature_flag_has_experiment"])
        assertEquals(false, mockQueue.events[1].properties!!["\$feature_flag_has_experiment"])
    }

    @Test
    fun `minimal feature flag called event strips caller device properties and keeps ingestion inputs`() {
        val mockQueue = MockQueue()
        val mockFeatureFlags = MockFeatureFlags()
        mockFeatureFlags.minimalFlagCalledEvents = true
        mockFeatureFlags.setFlagDetails(
            "plain_flag",
            FeatureFlag(
                key = "plain_flag",
                enabled = true,
                variant = null,
                metadata = FeatureFlagMetadata(id = 2, payload = null, version = 1, hasExperiment = false),
                reason = null,
            ),
        )

        sut = createStatelessInstance()
        config =
            createConfig(sendFeatureFlagEvent = true).apply {
                // posthog-server passes request context properties to events through the dynamic context.
                context =
                    object : PostHogContext {
                        override fun getStaticContext(): Map<String, Any> = emptyMap()

                        override fun getDynamicContext(): Map<String, Any> =
                            mapOf(
                                "\$device_type" to "Mobile",
                                "\$os_name" to "iOS",
                                "\$os_version" to "17.0",
                                "\$app_version" to "2.0.0",
                                "\$os" to "iOS",
                                "\$browser" to "Chrome",
                                "\$browser_version" to "120",
                                "\$viewport_width" to 390,
                                "\$viewport_height" to 844,
                                "\$current_url" to "https://api.example.com/api/checkout",
                                "\$raw_user_agent" to "Mozilla/5.0 (iPhone)",
                                "\$ip" to "203.0.113.7",
                            )

                        override fun getSdkInfo(): Map<String, Any> = emptyMap()
                    }
            }

        sut.setup(config)
        sut.setMockQueue(mockQueue)
        sut.setMockFeatureFlags(mockFeatureFlags)

        sut.getFeatureFlagResultStateless("user123", "plain_flag")

        val properties = mockQueue.events.single().properties!!
        assertEquals(false, properties["\$feature_flag_has_experiment"])
        assertFalse(properties.containsKey("\$device_type"))
        assertFalse(properties.containsKey("\$os_name"))
        assertFalse(properties.containsKey("\$os_version"))
        assertFalse(properties.containsKey("\$app_version"))
        assertFalse(properties.containsKey("\$os"))
        assertFalse(properties.containsKey("\$browser"))
        assertFalse(properties.containsKey("\$browser_version"))
        assertFalse(properties.containsKey("\$viewport_width"))
        assertFalse(properties.containsKey("\$viewport_height"))
        assertFalse(properties.containsKey("\$current_url"))
        assertEquals("Mozilla/5.0 (iPhone)", properties["\$raw_user_agent"])
        assertEquals("203.0.113.7", properties["\$ip"])
    }

    @Test
    fun `feature flag called event omits has_experiment when metadata does not report it`() {
        val mockQueue = MockQueue()
        val mockFeatureFlags = MockFeatureFlags()
        mockFeatureFlags.setFlagDetails(
            "unreported_flag",
            FeatureFlag(
                key = "unreported_flag",
                enabled = true,
                variant = null,
                metadata = FeatureFlagMetadata(id = 3, payload = null, version = 1),
                reason = null,
            ),
        )

        sut = createStatelessInstance()
        config = createConfig(sendFeatureFlagEvent = true)

        sut.setup(config)
        sut.setMockQueue(mockQueue)
        sut.setMockFeatureFlags(mockFeatureFlags)

        sut.getFeatureFlagResultStateless("user123", "unreported_flag")

        assertEquals(1, mockQueue.events.size)
        assertFalse(mockQueue.events.first().properties!!.containsKey("\$feature_flag_has_experiment"))
    }

    @Test
    fun `getFeatureFlagResultStateless propagates parameters to feature flags`() {
        val mockFeatureFlags = mock<PostHogFeatureFlagsInterface>()

        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        sut.setMockFeatureFlags(mockFeatureFlags)

        val groups = mapOf("organization" to "org_123")
        val personProperties = mapOf("plan" to "premium")
        val groupProperties = mapOf("org_123" to mapOf("size" to "large"))

        sut.getFeatureFlagResultStateless(
            "user123",
            "test_flag",
            groups,
            personProperties,
            groupProperties,
        )

        verify(mockFeatureFlags).getFeatureFlagResult(
            "test_flag",
            "user123",
            groups,
            personProperties,
            groupProperties,
        )
    }

    // Identity Management Tests
    @Test
    fun `identify captures identify event when person processing allowed`() {
        val mockQueue = MockQueue()
        sut = createStatelessInstance()
        config = createConfig(personProfiles = PersonProfiles.ALWAYS)

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        sut.identify(
            distinctId = "user123",
            userProperties = mapOf("name" to "John"),
            userPropertiesSetOnce = mapOf("signup_date" to "2024-01-01"),
        )

        assertEquals(1, mockQueue.events.size)
        val event = mockQueue.events.first()
        assertEquals("\$identify", event.event)
        assertEquals("user123", event.distinctId)
    }

    @Test
    fun `identify does nothing with blank distinctId`() {
        val mockQueue = MockQueue()
        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        sut.identify("   ")

        assertEquals(0, mockQueue.events.size)
    }

    @Test
    fun `aliasStateless creates alias event`() {
        val mockQueue = MockQueue()
        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        sut.aliasStateless("user123", "alias456")

        assertEquals(1, mockQueue.events.size)
        val event = mockQueue.events.first()
        assertEquals("\$create_alias", event.event)
        assertEquals("user123", event.distinctId)
        assertEquals("alias456", event.properties!!["alias"])
    }

    // Group Management Tests
    @Test
    fun `groupStateless creates group identify event`() {
        val mockQueue = MockQueue()
        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        sut.groupStateless(
            distinctId = "user123",
            type = "company",
            key = "acme",
            groupProperties = mapOf("industry" to "tech"),
        )

        assertEquals(1, mockQueue.events.size)
        val event = mockQueue.events.first()
        assertEquals("\$groupidentify", event.event)
        assertEquals("user123", event.distinctId)
        assertEquals("company", event.properties!!["\$group_type"])
        assertEquals("acme", event.properties!!["\$group_key"])
        assertEquals(mapOf("industry" to "tech"), event.properties!!["\$group_set"])
    }

    // Error Handling Tests
    @Test
    fun `operations handle errors gracefully when not enabled`() {
        sut = createStatelessInstance()

        // Should not throw exceptions
        sut.captureStateless("test", "user123")
        sut.identify("user123")
        sut.aliasStateless("user123", "alias")
        sut.groupStateless("user123", "company", "acme")
        sut.flush()
        sut.debug(true)
    }

    @Test
    fun `flush calls queue flush when enabled`() {
        val mockQueue = MockQueue()
        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        sut.flush()

        assertTrue(mockQueue.flushed)
    }

    @Test
    fun `flush does nothing when not enabled`() {
        sut = createStatelessInstance()

        // Should not throw exceptions
        sut.flush()
    }

    // Companion Object Tests
    @Test
    fun `with factory method creates configured instance`() {
        val config = createConfig()

        @Suppress("DEPRECATION")
        val instance = PostHogStateless.with(config)

        // Since isEnabled is protected, we can only test through public interface
        assertFalse(instance.isOptOut())

        instance.close()
    }

    @Test
    fun `shared instance delegates to singleton`() {
        val config = createConfig()

        PostHogStateless.setup(config)
        assertTrue(PostHogStateless.isOptOut() == false)

        PostHogStateless.optOut()
        assertTrue(PostHogStateless.isOptOut())

        PostHogStateless.close()
    }

    @Test
    fun `overrideSharedInstance allows test customization`() {
        val mockInstance = MockPostHogStateless()

        PostHogStateless.overrideSharedInstance(mockInstance)
        PostHogStateless.optOut()

        assertTrue(mockInstance.optOutCalled)

        PostHogStateless.resetSharedInstance()
    }

    // Property Merging and Advanced Tests
    @Test
    fun `buildProperties merges all property sources correctly`() {
        val mockQueue = MockQueue()
        val mockFeatureFlags = MockFeatureFlags()
        mockFeatureFlags.setFlag("test_flag", "variant_a")

        val preferences = PostHogMemoryPreferences()
        preferences.setValue("registered_prop", "registered_value")

        sut = createStatelessInstance()
        config =
            createConfig().apply {
                cachePreferences = preferences
                sendFeatureFlagEvent = true
            }

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        sut.setMockFeatureFlags(mockFeatureFlags)

        sut.captureStateless(
            event = "test_event",
            distinctId = "user123",
            properties = mapOf("event_prop" to "event_value"),
            userProperties = mapOf("name" to "John"),
            userPropertiesSetOnce = mapOf("signup_date" to "2024-01-01"),
            groups = mapOf("company" to "acme"),
        )

        assertEquals(1, mockQueue.events.size)
        val event = mockQueue.events.first()

        // Check key property sources are merged
        assertEquals("event_value", event.properties!!["event_prop"])
        assertEquals(mapOf("name" to "John"), event.properties!!["\$set"])
        assertEquals(mapOf("signup_date" to "2024-01-01"), event.properties!!["\$set_once"])
        assertEquals(mapOf("company" to "acme"), event.properties!!["\$groups"])
        assertEquals("variant_a", event.properties!!["\$feature/test_flag"])
    }

    @Test
    fun `mergeGroups handles existing and new groups correctly`() {
        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)

        // Set up existing groups in preferences
        val existingGroups =
            mapOf("existing_group" to "existing_value", "shared_group" to "old_value")
        sut.getPreferencesPublic().setValue(GROUPS, existingGroups)

        // Merge with new groups (including one that overwrites existing)
        val newGroups = mapOf("new_group" to "new_value", "shared_group" to "new_value")
        val result = sut.testMergeGroups(newGroups)

        assertNotNull(result)
        assertEquals(3, result.size)
        // Existing group should be preserved
        assertEquals("existing_value", result["existing_group"])
        // New group should be added
        assertEquals("new_value", result["new_group"])
        // Shared group should be overwritten with new value
        assertEquals("new_value", result["shared_group"])
    }

    @Test
    fun `mergeGroups returns null when no groups exist`() {
        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)

        val result = sut.testMergeGroups(null)

        assertNull(result)
    }

    @Test
    fun `beforeSend callback can modify events`() {
        val mockQueue = MockQueue()
        sut = createStatelessInstance()
        config =
            createConfig().apply {
                addBeforeSend { event ->
                    event.copy(
                        properties =
                            event.properties?.toMutableMap()?.apply {
                                put("modified", true)
                            },
                    )
                }
            }

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        sut.captureStateless("test", "user123", mapOf("original" to "value"))

        assertEquals(1, mockQueue.events.size)
        val event = mockQueue.events.first()
        assertEquals(true, event.properties!!["modified"])
        assertEquals("value", event.properties!!["original"])
    }

    @Test
    fun `beforeSend callback can reject events`() {
        val mockQueue = MockQueue()
        sut = createStatelessInstance()
        config =
            createConfig().apply {
                addBeforeSend { null } // Reject all events
            }

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        sut.captureStateless("test", "user123")

        assertEquals(0, mockQueue.events.size)
    }

    @Test
    fun `beforeSend error handling does not crash`() {
        val mockQueue = MockQueue()
        val mockLogger = TestLogger()
        sut = createStatelessInstance()
        config =
            createConfig().apply {
                logger = mockLogger
                addBeforeSend { throw RuntimeException("Test error") }
            }

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        sut.captureStateless("test", "user123")

        assertEquals(0, mockQueue.events.size)
        val line = mockLogger.messages.single { it.contains("beforeSend") }
        assertTrue(line.contains("'test'"))
        assertTrue(line.contains("RuntimeException"))
        assertFalse(line.contains("Test error"))
    }

    @Test
    fun `feature flag called events are sent when feature flags accessed`() {
        val mockQueue = MockQueue()
        val mockFeatureFlags = MockFeatureFlags()
        mockFeatureFlags.setFlag("test_flag", true)

        sut = createStatelessInstance()
        config = createConfig(sendFeatureFlagEvent = true)

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        sut.setMockFeatureFlags(mockFeatureFlags)

        // Access feature flag
        sut.isFeatureEnabledStateless("user123", "test_flag")

        // Should generate feature flag called event
        assertEquals(1, mockQueue.events.size)
        val event = mockQueue.events.first()
        assertEquals("\$feature_flag_called", event.event)
        assertEquals("user123", event.distinctId)
        assertEquals("test_flag", event.properties!!["\$feature_flag"])
        assertEquals(true, event.properties!!["\$feature_flag_response"])
    }

    @Test
    fun `feature flag called events not sent when disabled`() {
        val mockQueue = MockQueue()
        val mockFeatureFlags = MockFeatureFlags()
        mockFeatureFlags.setFlag("test_flag", true)

        sut = createStatelessInstance()
        config = createConfig(sendFeatureFlagEvent = false)

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        sut.setMockFeatureFlags(mockFeatureFlags)

        sut.isFeatureEnabledStateless("user123", "test_flag")

        assertEquals(0, mockQueue.events.size)
    }

    @Test
    fun `feature flag called events are deduplicated per distinct ID`() {
        val mockQueue = MockQueue()
        val mockFeatureFlags = MockFeatureFlags()
        mockFeatureFlags.setFlag("test_flag", "variant_a")

        sut = createStatelessInstance()
        config = createConfig(sendFeatureFlagEvent = true)

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        sut.setMockFeatureFlags(mockFeatureFlags)

        // Same user accessing same flag multiple times - should deduplicate
        sut.getFeatureFlagStateless("user123", "test_flag")
        sut.getFeatureFlagStateless("user123", "test_flag")

        // Different user accessing same flag - should send separate event
        sut.getFeatureFlagStateless("user456", "test_flag")

        // Should generate two $feature_flag_called events (one per distinct ID)
        assertEquals(2, mockQueue.events.size)
        assertEquals("user123", mockQueue.events[0].distinctId)
        assertEquals("variant_a", mockQueue.events[0].properties!!["${'$'}feature_flag_response"])
        assertEquals("user456", mockQueue.events[1].distinctId)
        assertEquals("variant_a", mockQueue.events[1].properties!!["${'$'}feature_flag_response"])
    }

    @Test
    fun `close resets feature flag called cache before setup again`() {
        val firstQueue = MockQueue()
        val secondQueue = MockQueue()
        val mockFeatureFlags = MockFeatureFlags()
        mockFeatureFlags.setFlag("test_flag", "variant_a")

        sut = createStatelessInstance()
        config = createConfig(sendFeatureFlagEvent = true)

        sut.setup(config)
        sut.setMockQueue(firstQueue)
        sut.setMockFeatureFlags(mockFeatureFlags)

        sut.getFeatureFlagStateless("user123", "test_flag")
        sut.getFeatureFlagStateless("user123", "test_flag")
        assertEquals(1, firstQueue.events.size)
        assertEquals(1, sut.featureFlagsCalledCacheSize())

        sut.close()
        assertEquals(0, sut.featureFlagsCalledCacheSize())

        sut.setup(config)
        sut.setMockQueue(secondQueue)
        sut.setMockFeatureFlags(mockFeatureFlags)

        sut.getFeatureFlagStateless("user123", "test_flag")

        assertEquals(1, secondQueue.events.size)
        assertEquals("user123", secondQueue.events[0].distinctId)
        assertEquals("variant_a", secondQueue.events[0].properties!!["${'$'}feature_flag_response"])
    }

    @Test
    fun `feature flag called events are sent for different values of same flag`() {
        val mockQueue = MockQueue()
        val mockFeatureFlags = MockFeatureFlags()

        sut = createStatelessInstance()
        config = createConfig(sendFeatureFlagEvent = true)

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        sut.setMockFeatureFlags(mockFeatureFlags)

        // Access the same flag with different values
        mockFeatureFlags.setFlag("test_flag", "variant_a")
        sut.getFeatureFlagStateless("user123", "test_flag")

        mockFeatureFlags.setFlag("test_flag", "variant_b")
        sut.getFeatureFlagStateless("user123", "test_flag")

        // Should generate two separate events for different values
        assertEquals(2, mockQueue.events.size)
        assertEquals("variant_a", mockQueue.events[0].properties!!["${'$'}feature_flag_response"])
        assertEquals("variant_b", mockQueue.events[1].properties!!["${'$'}feature_flag_response"])
    }

    @Test
    fun `feature flag called events are sent when evaluated value changes from true to false to null`() {
        val mockQueue = MockQueue()
        val mockFeatureFlags = MockFeatureFlags()

        sut = createStatelessInstance()
        config = createConfig(sendFeatureFlagEvent = true)

        sut.setup(config)
        sut.setMockQueue(mockQueue)
        sut.setMockFeatureFlags(mockFeatureFlags)

        // First call with true
        mockFeatureFlags.setFlag("test_flag", true)
        sut.getFeatureFlagStateless("user123", "test_flag")

        // Second call with false
        mockFeatureFlags.setFlag("test_flag", false)
        sut.getFeatureFlagStateless("user123", "test_flag")

        // Third call returns null (flag not set, so returns defaultValue which is null)
        mockFeatureFlags.clearFlag("test_flag")
        sut.getFeatureFlagStateless("user123", "test_flag")

        // Should generate three separate events for different evaluated values
        assertEquals(3, mockQueue.events.size)
        assertEquals(true, mockQueue.events[0].properties!!["${'$'}feature_flag_response"])
        assertEquals(false, mockQueue.events[1].properties!!["${'$'}feature_flag_response"])
        assertEquals("", mockQueue.events[2].properties!!["${'$'}feature_flag_response"])
    }

    @Test
    fun `feature flag called cache evicts oldest entries when full`() {
        val mockQueue = MockQueue()
        val mockFeatureFlags = MockFeatureFlags()

        sut = createStatelessInstance()
        // Create config with small cache size for testing
        config =
            createConfig(sendFeatureFlagEvent = true).apply {
                featureFlagCalledCacheSize = 3
            }

        sut.setup(config)
        sut.setMockQueue(mockQueue)
        sut.setMockFeatureFlags(mockFeatureFlags)

        mockFeatureFlags.setFlag("test_flag", "variant_a")

        // Fill the cache with 3 entries
        sut.getFeatureFlagStateless("user1", "test_flag")
        sut.getFeatureFlagStateless("user2", "test_flag")
        sut.getFeatureFlagStateless("user3", "test_flag")

        // Should have 3 events
        assertEquals(3, mockQueue.events.size)

        // Add a 4th entry, which should evict the oldest (user1)
        sut.getFeatureFlagStateless("user4", "test_flag")

        // Should have 4 events total now
        assertEquals(4, mockQueue.events.size)

        // Access user1 again - should generate a new event since it was evicted
        sut.getFeatureFlagStateless("user1", "test_flag")

        // Should have 5 events (the user1 entry was evicted and re-added)
        // Cache now contains: [user3, user4, user1] (user2 was evicted)
        assertEquals(5, mockQueue.events.size)

        // Access user4 again - should NOT generate a new event (still in cache)
        sut.getFeatureFlagStateless("user4", "test_flag")

        // Should still have 5 events
        assertEquals(5, mockQueue.events.size)

        // Access user2 again - should generate a new event since it was evicted
        sut.getFeatureFlagStateless("user2", "test_flag")

        // Should have 6 events (user2 was evicted and re-added)
        assertEquals(6, mockQueue.events.size)
    }

    @Test
    fun `group identify event excludes groups from properties`() {
        val mockQueue = MockQueue()
        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        sut.groupStateless("user123", "company", "acme")

        assertEquals(1, mockQueue.events.size)
        val event = mockQueue.events.first()
        assertEquals("\$groupidentify", event.event)

        // Groups should not be included in $groups property for group identify events
        assertNull(event.properties!!["\$groups"])
    }

    // Timestamp Tests
    @Test
    fun `captureStateless with timestamp creates event with that timestamp`() {
        val mockQueue = MockQueue()
        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        val customTimestamp = Date(1234567890L)

        sut.captureStateless(
            event = "test_event",
            distinctId = "user123",
            properties = mapOf("prop1" to "value1"),
            userProperties = null,
            userPropertiesSetOnce = null,
            groups = null,
            timestamp = customTimestamp,
        )

        assertEquals(1, mockQueue.events.size)
        val event = mockQueue.events.first()
        assertEquals("test_event", event.event)
        assertEquals("user123", event.distinctId)
        assertEquals(customTimestamp, event.timestamp)
    }

    @Test
    fun `captureStateless without timestamp creates event with current timestamp`() {
        val mockQueue = MockQueue()
        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        val beforeCapture = Date()
        Thread.sleep(10) // Small delay to ensure time passes

        sut.captureStateless(
            event = "test_event",
            distinctId = "user123",
            properties = null,
            userProperties = null,
            userPropertiesSetOnce = null,
            groups = null,
            timestamp = null,
        )

        Thread.sleep(10) // Small delay to ensure time passes
        val afterCapture = Date()

        assertEquals(1, mockQueue.events.size)
        val event = mockQueue.events.first()
        assertNotNull(event.timestamp)

        // Verify timestamp is between before and after capture
        assertTrue(event.timestamp.time >= beforeCapture.time)
        assertTrue(event.timestamp.time <= afterCapture.time)
    }

    @Test
    fun `isFeatureEnabledStateless propagates parameters to feature flags as expected`() {
        val mockFeatureFlags = mock<PostHogFeatureFlagsInterface>()

        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        sut.setMockFeatureFlags(mockFeatureFlags)

        val groups = mapOf("organization" to "org_123")
        val personProperties = mapOf("plan" to "premium")
        val groupProperties = mapOf("org_123" to mapOf("size" to "large"))

        sut.isFeatureEnabledStateless(
            "user123",
            "test_flag",
            false,
            groups,
            personProperties,
            groupProperties,
        )

        verify(mockFeatureFlags).getFeatureFlagResult(
            "test_flag",
            "user123",
            groups,
            personProperties,
            groupProperties,
        )
    }

    @Test
    fun `getFeatureFlagStateless propagates parameters to feature flags as expected`() {
        val mockFeatureFlags = mock<PostHogFeatureFlagsInterface>()

        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        sut.setMockFeatureFlags(mockFeatureFlags)

        val groups = mapOf("organization" to "org_123")
        val personProperties = mapOf("plan" to "premium")
        val groupProperties = mapOf("org_123" to mapOf("size" to "large"))

        sut.getFeatureFlagStateless(
            "user123",
            "test_flag",
            "default",
            groups,
            personProperties,
            groupProperties,
        )

        verify(mockFeatureFlags).getFeatureFlagResult(
            "test_flag",
            "user123",
            groups,
            personProperties,
            groupProperties,
        )
    }

    @Test
    fun `getFeatureFlagPayloadStateless propagates parameters to feature flags as expected`() {
        val mockFeatureFlags = mock<PostHogFeatureFlagsInterface>()

        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        sut.setMockFeatureFlags(mockFeatureFlags)

        val groups = mapOf("organization" to "org_123")
        val personProperties = mapOf("plan" to "premium")
        val groupProperties = mapOf("org_123" to mapOf("size" to "large"))

        sut.getFeatureFlagPayloadStateless(
            "user123",
            "test_flag",
            null,
            groups,
            personProperties,
            groupProperties,
        )

        verify(mockFeatureFlags).getFeatureFlagResult(
            "test_flag",
            "user123",
            groups,
            personProperties,
            groupProperties,
        )
    }

    @Test
    fun `captureExceptionStateless creates exception event with properties`() {
        val mockQueue = MockQueue()
        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        val exception = RuntimeException("Test exception")
        val customProperties = mapOf("custom_prop" to "custom_value")

        sut.captureExceptionStateless(exception, properties = customProperties, distinctId = "user123")

        assertEquals(1, mockQueue.events.size)
        val event = mockQueue.events.first()
        assertEquals("\$exception", event.event)
        assertEquals("user123", event.distinctId)
        assertEquals("custom_value", event.properties!!["custom_prop"])
        assertNotNull(event.properties!!["\$exception_list"])
        assertNotNull(event.properties!!["\$exception_level"])
        assertNull(event.properties!!["\$process_person_profile"])
    }

    @Test
    fun `captureExceptionStateless stamps frames with map_id when releaseIdentifier is set`() {
        val mockQueue = MockQueue()
        sut = createStatelessInstance()
        config = createConfig()
        config.releaseIdentifier = "release-123"

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        sut.captureExceptionStateless(RuntimeException("Test exception"), distinctId = "user123")

        assertEquals(1, mockQueue.events.size)
        val exceptionList = mockQueue.events.first().properties!!["\$exception_list"] as List<*>
        val stacktrace = (exceptionList.first() as Map<*, *>)["stacktrace"] as Map<*, *>
        val frames = stacktrace["frames"] as List<*>
        assertTrue(frames.isNotEmpty())
        frames.forEach { frame ->
            assertEquals("release-123", (frame as Map<*, *>)["map_id"])
        }
    }

    @Test
    fun `captureExceptionStateless with distinctId uses provided distinctId`() {
        val mockQueue = MockQueue()
        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        val exception = RuntimeException("Test exception")

        sut.captureExceptionStateless(exception, distinctId = "custom-user-id")

        assertEquals(1, mockQueue.events.size)
        val event = mockQueue.events.first()
        assertEquals("custom-user-id", event.distinctId)
    }

    @Test
    fun `captureExceptionStateless without distinctId generates random UUID`() {
        val mockQueue = MockQueue()
        sut = createStatelessInstance()
        config = createConfig()

        sut.setup(config)
        sut.setMockQueue(mockQueue)

        val exception = RuntimeException("Test exception")

        sut.captureExceptionStateless(exception)

        assertEquals(1, mockQueue.events.size)
        val event = mockQueue.events.first()
        assertTrue(event.distinctId.isNotBlank())
        assertTrue(event.distinctId.matches(("[0-9a-fA-F-]{36}".toRegex())))
        assertEquals(false, event.properties!!["\$process_person_profile"])
    }

    @Test
    fun `captureExceptionStateless does nothing when not enabled`() {
        val mockQueue = MockQueue()
        sut = createStatelessInstance()
        sut.setMockQueue(mockQueue)

        val exception = RuntimeException("Test exception")

        sut.captureExceptionStateless(exception, distinctId = "user123")

        assertEquals(0, mockQueue.events.size)
    }

    @Test
    fun `companion delegates captureException to instance`() {
        val mockInstance = mock<PostHogStatelessInterface>()
        PostHogStateless.overrideSharedInstance(mockInstance)

        val exception = RuntimeException("Test exception")
        val distinctId = "user123"
        val properties = mapOf("custom_prop" to "custom_value")
        PostHogStateless.captureExceptionStateless(exception, distinctId, properties)

        verify(mockInstance).captureExceptionStateless(exception, distinctId, properties)

        PostHogStateless.resetSharedInstance()
    }

    // Helper classes
    private class MockPostHogStateless : PostHogStatelessInterface {
        var setupCalled = false
        var closeCalled = false
        var optOutCalled = false
        var optInCalled = false
        var captureCalled = false
        var identifyCalled = false
        var aliasCalled = false
        var groupCalled = false
        var flushCalled = false
        var debugCalled = false

        override fun <T : PostHogConfig> setup(config: T) {
            setupCalled = true
        }

        override fun close() {
            closeCalled = true
        }

        override fun captureStateless(
            event: String,
            distinctId: String,
            properties: Map<String, Any>?,
            userProperties: Map<String, Any>?,
            userPropertiesSetOnce: Map<String, Any>?,
            groups: Map<String, String>?,
            timestamp: Date?,
        ) {
            captureCalled = true
        }

        override fun identify(
            distinctId: String,
            userProperties: Map<String, Any>?,
            userPropertiesSetOnce: Map<String, Any>?,
        ) {
            identifyCalled = true
        }

        override fun flush() {
            flushCalled = true
        }

        override fun optIn() {
            optInCalled = true
        }

        override fun optOut() {
            optOutCalled = true
        }

        override fun isOptOut(): Boolean = false

        override fun debug(enable: Boolean) {
            debugCalled = true
        }

        override fun isFeatureEnabledStateless(
            distinctId: String,
            key: String,
            defaultValue: Boolean,
            groups: Map<String, String>?,
            personProperties: Map<String, Any?>?,
            groupProperties: Map<String, Map<String, Any?>>?,
        ): Boolean = defaultValue

        override fun getFeatureFlagStateless(
            distinctId: String,
            key: String,
            defaultValue: Any?,
            groups: Map<String, String>?,
            personProperties: Map<String, Any?>?,
            groupProperties: Map<String, Map<String, Any?>>?,
        ): Any? = defaultValue

        override fun getFeatureFlagPayloadStateless(
            distinctId: String,
            key: String,
            defaultValue: Any?,
            groups: Map<String, String>?,
            personProperties: Map<String, Any?>?,
            groupProperties: Map<String, Map<String, Any?>>?,
        ): Any? = defaultValue

        override fun groupStateless(
            distinctId: String,
            type: String,
            key: String,
            groupProperties: Map<String, Any>?,
        ) {
            groupCalled = true
        }

        override fun aliasStateless(
            distinctId: String,
            alias: String,
        ) {
            aliasCalled = true
        }

        override fun captureExceptionStateless(
            throwable: Throwable,
            distinctId: String?,
            properties: Map<String, Any>?,
        ) {
            captureCalled = true
        }

        override fun getFeatureFlagResultStateless(
            distinctId: String,
            key: String,
            groups: Map<String, String>?,
            personProperties: Map<String, Any?>?,
            groupProperties: Map<String, Map<String, Any?>>?,
            sendFeatureFlagEvent: Boolean?,
        ): FeatureFlagResult? = null
    }
}
