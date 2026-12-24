package com.posthog

import com.posthog.internal.PostHogApi
import com.posthog.internal.PostHogApiEndpoint
import com.posthog.internal.PostHogFeatureFlagCalledCache
import com.posthog.internal.PostHogFeatureFlagsInterface
import com.posthog.internal.PostHogMemoryPreferences
import com.posthog.internal.PostHogNoOpLogger
import com.posthog.internal.PostHogPreferences
import com.posthog.internal.PostHogPreferences.Companion.GROUPS
import com.posthog.internal.PostHogPreferences.Companion.OPT_OUT
import com.posthog.internal.PostHogPrintLogger
import com.posthog.internal.PostHogQueueInterface
import com.posthog.internal.PostHogThreadFactory
import com.posthog.internal.errortracking.PostHogThrowable
import com.posthog.internal.errortracking.ThrowableCoercer
import com.posthog.vendor.uuid.TimeBasedEpochGenerator
import java.util.Date
import java.util.IdentityHashMap
import java.util.SortedMap
import java.util.TreeMap
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

public open class PostHogStateless protected constructor(
    private val queueExecutor: ExecutorService =
        Executors.newSingleThreadScheduledExecutor(
            PostHogThreadFactory("PostHogQueueThread"),
        ),
    private val featureFlagsExecutor: ExecutorService =
        Executors.newSingleThreadScheduledExecutor(
            PostHogThreadFactory("PostHogFeatureFlagsThread"),
        ),
) : PostHogStatelessInterface {
    @Volatile
    protected var enabled: Boolean = false

    protected val setupLock: Any = Any()
    protected val optOutLock: Any = Any()
    private val warnedEmptyEventName = AtomicBoolean(false)
    private var featureFlagsCalled: PostHogFeatureFlagCalledCache? = null

    // Read on the capture path from any caller thread without setupLock.
    @JvmField
    @Volatile
    protected var config: PostHogConfig? = null

    protected var featureFlags: PostHogFeatureFlagsInterface? = null

    @Volatile
    protected var queue: PostHogQueueInterface<PostHogEvent>? = null
    protected var memoryPreferences: PostHogPreferences = PostHogMemoryPreferences()
    protected val throwableCoercer: ThrowableCoercer = ThrowableCoercer()

    public override fun <T : PostHogConfig> setup(config: T) {
        synchronized(setupLock) {
            try {
                if (enabled) {
                    config.logger.log("Setup called despite already being setup!")
                    return
                }
                config.logger =
                    if (config.logger is PostHogNoOpLogger) PostHogPrintLogger(config) else config.logger

                if (config.projectToken.isEmpty()) {
                    config.logger.logWarning(
                        "PostHog SDK is disabled because the project token is required and was empty after trimming whitespace.",
                    )
                    return
                }

                if (config.projectToken.startsWith("phx_")) {
                    config.logger.logWarning(
                        "PostHog SDK is disabled because the project token is a personal API key (phx_...), " +
                            "use your project token (phc_...).",
                    )
                    return
                }

                if (!projectTokens.add(config.projectToken)) {
                    config.logger.log("Project token: ${config.projectToken} already has a PostHog instance.")
                }

                config.cachePreferences = memoryPreferences
                val api = PostHogApi(config)
                val queue =
                    config.queueProvider(
                        config,
                        api,
                        PostHogApiEndpoint.BATCH,
                        config.storagePrefix,
                        queueExecutor,
                    )
                val remoteConfig = config.remoteConfigProvider(config, api, featureFlagsExecutor, null, null, null)

                // no need to lock optOut here since the setup is locked already
                if (config.persistOptOut) {
                    val optOut =
                        getPreferences().getValue(
                            OPT_OUT,
                            defaultValue = config.optOut,
                        ) as? Boolean
                    optOut?.let {
                        config.optOut = optOut
                    }
                }

                this.config = config
                this.queue = queue
                this.featureFlags = remoteConfig
                this.featureFlagsCalled =
                    PostHogFeatureFlagCalledCache(config.featureFlagCalledCacheSize)

                enabled = true

                queue.start()
            } catch (e: Throwable) {
                config.logger.log("Setup failed: $e.")
            }
        }
    }

    protected fun getPreferences(): PostHogPreferences {
        return config?.cachePreferences ?: memoryPreferences
    }

    public override fun close() {
        synchronized(setupLock) {
            try {
                if (!isEnabled()) {
                    return
                }

                // flush pending events before tearing down so queued data isn't lost
                queue?.flushForShutdown()

                enabled = false

                config?.let { config ->
                    projectTokens.remove(config.projectToken)

                    config.integrations.forEach {
                        try {
                            it.uninstall()
                        } catch (e: Throwable) {
                            config.logger
                                .log("Integration ${it.javaClass.name} failed to uninstall: $e.")
                        }
                    }
                }

                queue?.stop()
                featureFlags?.shutDown()
                featureFlagsCalled?.clear()
            } catch (e: Throwable) {
                config?.logger?.log("Close failed: $e.")
            }
        }
    }

    private fun buildProperties(
        properties: Map<String, Any>?,
        userProperties: Map<String, Any>?,
        userPropertiesSetOnce: Map<String, Any>?,
        groups: Map<String, String>?,
        appendGroups: Boolean = true,
    ): Map<String, Any> {
        val props = mutableMapOf<String, Any>()

        val registeredPrefs = getPreferences().getAll()
        if (registeredPrefs.isNotEmpty()) {
            props.putAll(registeredPrefs)
        }

        config?.context?.getStaticContext()?.let {
            props.putAll(it)
        }

        config?.context?.getDynamicContext()?.let {
            props.putAll(it)
        }

        if (config?.sendFeatureFlagEvent == true) {
            featureFlags?.getFeatureFlags()?.let {
                if (it.isNotEmpty()) {
                    val keys = mutableListOf<String>()
                    for (entry in it.entries) {
                        props["\$feature/${entry.key}"] = entry.value

                        // only add active feature flags; an empty variant reads as disabled
                        val active = entry.value != false && entry.value != ""

                        if (active) {
                            keys.add(entry.key)
                        }
                    }
                    props["\$active_feature_flags"] = keys
                }
            }
        }

        userProperties?.let {
            props["\$set"] = it
        }

        userPropertiesSetOnce?.let {
            props["\$set_once"] = it
        }

        if (appendGroups) {
            // merge groups
            mergeGroups(groups)?.let {
                props["\$groups"] = it
            }
        }

        // Session replay should have the SDK info as well
        config?.context?.getSdkInfo()?.let {
            props.putAll(it)
        }

        val currentGroups = props["\$groups"] as? Map<*, *>
        properties?.let {
            props.putAll(it)
        }
        putTypedValuesOverCaller(props, properties, userProperties, userPropertiesSetOnce, groups.takeIf { appendGroups }, currentGroups)

        if (config?.disableGeoIp == true) {
            props["\$geoip_disable"] = true
        }

        return props
    }

    /**
     * A typed per-call value wins key by key over the same map in the caller's [properties]:
     * `userProperties` over `$set`, `userPropertiesSetOnce` over `$set_once` and `groups` over `$groups`.
     * A caller `$groups` adds to [currentGroups] (the stored and per-call groups) instead of replacing them.
     */
    internal fun putTypedValuesOverCaller(
        props: MutableMap<String, Any>,
        properties: Map<String, Any>?,
        userProperties: Map<String, Any>?,
        userPropertiesSetOnce: Map<String, Any>?,
        groups: Map<String, String>?,
        currentGroups: Map<*, *>? = null,
    ) {
        for ((key, typed) in listOf("\$set" to userProperties, "\$set_once" to userPropertiesSetOnce, "\$groups" to groups)) {
            val caller = properties?.get(key) as? Map<*, *> ?: continue
            val merged = LinkedHashMap<Any?, Any?>()
            if (key == "\$groups") currentGroups?.let { merged.putAll(it) }
            if (typed == null && merged.isEmpty()) continue
            merged.putAll(caller)
            typed?.let { merged.putAll(it) }
            props[key] = merged
        }
    }

    protected fun mergeGroups(givenGroups: Map<String, String>?): Map<String, String>? {
        val preferences = getPreferences()

        @Suppress("UNCHECKED_CAST")
        val groups = preferences.getValue(GROUPS) as? Map<String, String>
        val newGroups = mutableMapOf<String, String>()

        groups?.let {
            newGroups.putAll(it)
        }

        givenGroups?.let {
            newGroups.putAll(it)
        }

        return newGroups.ifEmpty { null }
    }

    public override fun captureStateless(
        event: String,
        distinctId: String,
        properties: Map<String, Any>?,
        userProperties: Map<String, Any>?,
        userPropertiesSetOnce: Map<String, Any>?,
        groups: Map<String, String>?,
        timestamp: Date?,
    ) {
        captureStatelessEvent(event, distinctId, properties, userProperties, userPropertiesSetOnce, groups, timestamp)
    }

    /**
     * [captureStateless] with the minimal `$feature_flag_called` gate of the evaluation that produced
     * the event. A null [minimalFlagCalledEvents] uses [isMinimalFlagCalledEventsEnabled].
     */
    private fun captureStatelessEvent(
        event: String,
        distinctId: String,
        properties: Map<String, Any>?,
        userProperties: Map<String, Any>?,
        userPropertiesSetOnce: Map<String, Any>?,
        groups: Map<String, String>?,
        timestamp: Date?,
        minimalFlagCalledEvents: Boolean? = null,
    ) {
        try {
            if (!isEnabled()) {
                return
            }

            if (config?.optOut == true) {
                config?.logger?.log("PostHog is in OptOut state.")
                return
            }

            var groupIdentify = false
            if (event == GROUP_IDENTIFY) {
                groupIdentify = true
            }

            val mergedProperties =
                buildProperties(
                    properties = properties,
                    userProperties = userProperties,
                    userPropertiesSetOnce = userPropertiesSetOnce,
                    groups = groups,
                    appendGroups = !groupIdentify,
                )

            val eventProperties =
                minimizeIfFeatureFlagCalled(
                    event,
                    mergedProperties.toMutableMap(),
                    minimalFlagCalledEvents ?: isMinimalFlagCalledEventsEnabled(),
                )

            val postHogEvent =
                buildEvent(
                    event,
                    distinctId,
                    eventProperties,
                    timestamp,
                )
            if (postHogEvent == null) {
                val originalMessage = "PostHog event $event was dropped"
                val message =
                    if (PostHogEventName.isUnsafeEditable(event)) {
                        "$originalMessage. This can cause unexpected behavior."
                    } else {
                        originalMessage
                    }
                config?.logger?.log(message)
                return
            }
            if (isEmptyNameDropped(postHogEvent)) {
                return
            }

            queue?.add(postHogEvent)
        } catch (e: Throwable) {
            config?.logger?.log("Capture failed: $e.")
        }
    }

    protected fun buildEvent(
        event: String,
        distinctId: String,
        properties: MutableMap<String, Any>,
        timestamp: Date? = null,
        options: MutableMap<String, Any?>? = null,
        uuid: UUID? = null,
    ): PostHogEvent? = runBeforeSend(newEvent(event, distinctId, properties, timestamp, options, uuid), uuid)

    /**
     * Creates the event, without running `beforeSend`. A null [timestamp] means now, and a null
     * [uuid] gets a new UUID v7.
     */
    internal fun newEvent(
        event: String,
        distinctId: String,
        properties: MutableMap<String, Any>,
        timestamp: Date? = null,
        options: MutableMap<String, Any?>? = null,
        uuid: UUID? = null,
    ): PostHogEvent =
        PostHogEvent(
            event,
            distinctId,
            properties = properties,
            timestamp = timestamp ?: config?.dateProvider?.currentDate() ?: Date(),
            uuid = uuid ?: TimeBasedEpochGenerator.generate(),
        ).also { it.options = options }

    /**
     * Runs the `beforeSend` chain on [postHogEvent]. Returns null when a hook drops the event or
     * throws. When [uuid] is given, the result keeps it. [copyNested] copies the nested values even
     * without hooks, so the caller can't change the event after this returns.
     */
    internal fun runBeforeSend(
        postHogEvent: PostHogEvent,
        uuid: UUID?,
        copyNested: Boolean = false,
    ): PostHogEvent? {
        val beforeSendList = config?.beforeSendList ?: emptyList()

        // Hooks get their own nested values, so an edit never reaches the caller's objects.
        var eventChecked: PostHogEvent =
            if (beforeSendList.isEmpty() && !copyNested) postHogEvent else copyForHooks(postHogEvent)

        for (beforeSend in beforeSendList) {
            try {
                val result = beforeSend.run(eventChecked)
                if (result == null) {
                    config?.logger?.log("Event ${postHogEvent.event} was rejected in beforeSend function")
                    return null
                }
                // copy() and the constructor don't carry options, so a new event keeps the ones
                // the hook was given unless it sets its own.
                if (result !== eventChecked && result.options == null) {
                    result.options = eventChecked.options
                }
                eventChecked = result
            } catch (e: Throwable) {
                // The type only: the message can hold the values the hook was redacting.
                config?.logger?.log("Dropping event '${eventChecked.event}': beforeSend threw ${e.javaClass.name}.")
                return null
            }
        }

        // A given uuid is this capture's identity: beforeSend can return an event kept from an
        // earlier call, and a batch must never repeat a uuid.
        if (uuid != null && eventChecked.uuid != uuid) {
            val options = eventChecked.options
            eventChecked = eventChecked.copy(uuid = uuid).also { it.options = options }
        }

        return eventChecked
    }

    @Suppress("UNCHECKED_CAST")
    private fun copyForHooks(event: PostHogEvent): PostHogEvent {
        val copies = IdentityHashMap<Any, Any>()
        return event.copy(
            properties = event.properties?.let { copyContainers(it, copies) as MutableMap<String, Any> },
        ).also { it.options = event.options?.let { copyContainers(it, copies) as MutableMap<String, Any?> } }
    }

    /** [copies] keeps a cycle a cycle, so a hook can still remove it. */
    private fun copyContainers(
        value: Any?,
        copies: IdentityHashMap<Any, Any>,
    ): Any? {
        if (value == null) return null
        copies[value]?.let { return it }
        return when (value) {
            is Map<*, *> -> {
                // A sorted map keeps its comparator, so a hook's lookups still match the same keys.
                @Suppress("UNCHECKED_CAST")
                val copy: MutableMap<Any?, Any?> =
                    if (value is SortedMap<*, *>) TreeMap(value.comparator() as Comparator<Any?>?) else LinkedHashMap(value.size)
                copies[value] = copy
                value.forEach { (key, item) -> copy[key] = copyContainers(item, copies) }
                copy
            }
            is List<*> -> {
                val copy = ArrayList<Any?>(value.size)
                copies[value] = copy
                value.forEach { copy.add(copyContainers(it, copies)) }
                copy
            }
            is Array<*> -> copyArray(value, copies)
            is BooleanArray, is ByteArray, is CharArray, is ShortArray, is IntArray, is LongArray, is FloatArray, is DoubleArray -> {
                val length = java.lang.reflect.Array.getLength(value)
                val copy = java.lang.reflect.Array.newInstance(value.javaClass.componentType, length)
                System.arraycopy(value, 0, copy, 0, length)
                copies[value] = copy
                copy
            }
            else -> value
        }
    }

    /** Keeps the array's runtime type for hooks that cast it. An element whose copy doesn't fit that type stays as is. */
    private fun copyArray(
        array: Array<*>,
        copies: IdentityHashMap<Any, Any>,
    ): Any {
        val componentType = array.javaClass.componentType
        val copy = java.lang.reflect.Array.newInstance(componentType, array.size)
        copies[array] = copy
        array.forEachIndexed { index, item ->
            val itemCopy = copyContainers(item, copies)
            java.lang.reflect.Array.set(copy, index, if (componentType.isInstance(itemCopy)) itemCopy else item)
        }
        return copy
    }

    /**
     * Capture drops an event with an empty name, so the SDK drops it before queueing, after
     * beforeSend too. Logs only the first drop, with no event name.
     */
    internal fun isEmptyNameDropped(event: PostHogEvent): Boolean {
        if (event.event.isNotEmpty()) {
            return false
        }
        if (warnedEmptyEventName.compareAndSet(false, true)) {
            config?.logger?.log("Dropping an event with an empty name.")
        }
        return true
    }

    public override fun optIn() {
        if (!isEnabled()) {
            return
        }

        synchronized(optOutLock) {
            config?.optOut = false
            if (config?.persistOptOut != false) {
                getPreferences().setValue(OPT_OUT, false)
            }
        }
    }

    public override fun optOut() {
        if (!isEnabled()) {
            return
        }

        synchronized(optOutLock) {
            config?.optOut = true
            if (config?.persistOptOut != false) {
                getPreferences().setValue(OPT_OUT, true)
            }
        }
    }

    /**
     * Is Opt Out
     */
    public override fun isOptOut(): Boolean {
        if (!isEnabled()) {
            return true
        }
        return config?.optOut ?: true
    }

    public override fun aliasStateless(
        distinctId: String,
        alias: String,
    ) {
        if (!isEnabled()) {
            return
        }

        if (distinctId.isBlank()) {
            config?.logger?.log("alias call not allowed, distinctId is invalid: $distinctId.")
            return
        }

        if (alias.isBlank()) {
            config?.logger?.log("alias call not allowed, alias is invalid: $alias.")
            return
        }

        val props = mutableMapOf<String, Any>()
        props["alias"] = alias

        captureStateless("\$create_alias", distinctId, properties = props)
    }

    public override fun identify(
        distinctId: String,
        userProperties: Map<String, Any>?,
        userPropertiesSetOnce: Map<String, Any>?,
    ) {
        identifyStateless(distinctId, userProperties, userPropertiesSetOnce, timestamp = null)
    }

    /**
     * Identifies the user, optionally overriding the `$identify` event timestamp
     * @param timestamp the event timestamp override, or null to use the current time
     */
    protected fun identifyStateless(
        distinctId: String,
        userProperties: Map<String, Any>?,
        userPropertiesSetOnce: Map<String, Any>?,
        timestamp: Date?,
    ) {
        if (!isEnabled()) {
            return
        }

        if (distinctId.isBlank()) {
            config?.logger?.log("identify call not allowed, distinctId is invalid: $distinctId.")
            return
        }

        val props = mutableMapOf<String, Any>()

        captureStateless(
            "\$identify",
            distinctId = distinctId,
            properties = props,
            userProperties = userProperties,
            userPropertiesSetOnce = userPropertiesSetOnce,
            timestamp = timestamp,
        )
    }

    public override fun groupStateless(
        distinctId: String,
        type: String,
        key: String,
        groupProperties: Map<String, Any>?,
    ) {
        if (!isEnabled()) {
            return
        }

        val props = mutableMapOf<String, Any>()
        props["\$group_type"] = type
        props["\$group_key"] = key
        groupProperties?.let {
            props["\$group_set"] = it
        }

        captureStateless(GROUP_IDENTIFY, distinctId, properties = props)
    }

    public override fun isFeatureEnabledStateless(
        distinctId: String,
        key: String,
        defaultValue: Boolean,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
    ): Boolean {
        val value =
            getFeatureFlagStateless(
                distinctId,
                key,
                defaultValue,
                groups,
                personProperties,
                groupProperties,
            )

        if (value is Boolean) {
            return value
        }

        if (value is String) {
            return value.isNotEmpty()
        }

        return false
    }

    /**
     * Sends `$feature_flag_called` for a value read through the stateless getters. The server SDK
     * overrides it to read every property and the minimal-event gate from one cache entry.
     */
    @PostHogInternal
    protected open fun sendFeatureFlagCalled(
        distinctId: String,
        key: String,
        value: Any?,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
        sendFeatureFlagEvent: Boolean?,
    ) {
        val effectiveSendFeatureFlagEvent = sendFeatureFlagEvent ?: config?.sendFeatureFlagEvent ?: true
        if (!effectiveSendFeatureFlagEvent) return

        val props = mutableMapOf<String, Any>()
        featureFlags?.getRequestId(distinctId, groups, personProperties, groupProperties)
            ?.let { props["\$feature_flag_request_id"] = it }
        featureFlags?.getEvaluatedAt(distinctId, groups, personProperties, groupProperties)
            ?.let { props["\$feature_flag_evaluated_at"] = it }
        featureFlags?.getFeatureFlagError(key, distinctId, groups, personProperties, groupProperties)
            ?.let { props["\$feature_flag_error"] = it }
        featureFlags?.getFeatureFlagDetails(key, distinctId, groups, personProperties, groupProperties)?.let { details ->
            props["\$feature_flag_id"] = details.metadata.id
            props["\$feature_flag_version"] = details.metadata.version
            details.reason?.description?.let { props["\$feature_flag_reason"] = it }
            details.metadata.hasExperiment?.let { props["\$feature_flag_has_experiment"] = it }
        }

        captureFeatureFlagCalledEvent(distinctId, key, value, props, groups)
    }

    /**
     * Shared dedup-and-capture path for `$feature_flag_called`. Callers pass a pre-built properties
     * map and are responsible for whatever per-call gate they care about; this helper only enforces
     * the per-distinct-id dedup and routes through the queue. Both the existing per-flag accessor
     * (after applying its `sendFeatureFlagEvent` override) and the new feature-flag-evaluations
     * snapshot (after checking its own config) funnel through here so dedup stays uniform.
     *
     * `groups` is mixed into the dedup key so group-scoped flags fire a separate event for each
     * group a user is evaluated under, instead of dedup-ing across groups.
     *
     * [minimalFlagCalledEvents] is the minimal-event gate of the evaluation that produced the value,
     * or null to use [isMinimalFlagCalledEventsEnabled].
     */
    @PostHogInternal
    @JvmOverloads
    protected fun captureFeatureFlagCalledEvent(
        distinctId: String,
        key: String,
        value: Any?,
        properties: Map<String, Any>,
        groups: Map<String, String>? = null,
        minimalFlagCalledEvents: Boolean? = null,
    ) {
        val isNewlySeen = featureFlagsCalled?.add(distinctId, key, value, groups) ?: false
        if (!isNewlySeen) return

        val props = mutableMapOf<String, Any>()
        props.putAll(properties)
        props["\$feature_flag"] = key
        props["\$feature_flag_response"] = value ?: ""

        captureStatelessEvent(
            PostHogEventName.FEATURE_FLAG_CALLED.event,
            distinctId,
            properties = props,
            userProperties = null,
            userPropertiesSetOnce = null,
            groups = groups,
            timestamp = null,
            minimalFlagCalledEvents = minimalFlagCalledEvents,
        )
    }

    /**
     * Reduces a `$feature_flag_called` event to the cross-SDK minimal allowlist when the server
     * enabled minimal flag-called events for this team AND the evaluated flag is not linked to an
     * experiment. Any missing signal (gate absent from the response or cache, `has_experiment`
     * unknown) keeps the full legacy shape, and experiment-linked flags always send the full
     * envelope because experiment exposure analysis reads it. Other events pass through unchanged.
     */
    internal fun minimizeIfFeatureFlagCalled(
        event: String,
        properties: MutableMap<String, Any>,
        minimalFlagCalledEvents: Boolean = isMinimalFlagCalledEventsEnabled(),
    ): MutableMap<String, Any> {
        if (event != PostHogEventName.FEATURE_FLAG_CALLED.event) {
            return properties
        }
        if (!minimalFlagCalledEvents) {
            return properties
        }
        if (properties["\$feature_flag_has_experiment"] != false) {
            return properties
        }

        return properties
            .filterKeys { it in MINIMAL_FEATURE_FLAG_CALLED_PROPERTIES || it in minimalFlagCalledDeviceProperties }
            .toMutableMap()
    }

    /**
     * Device and URL properties that a client SDK also keeps on a minimal `$feature_flag_called` event.
     * A server SDK strips them, because on a server they describe the request it handles, not its
     * own host.
     */
    internal open val minimalFlagCalledDeviceProperties: Set<String>
        get() = emptySet()

    /**
     * Whether the server enabled minimal `$feature_flag_called` events for this team. The client
     * SDK stores its remote config on [PostHogConfig] rather than on [featureFlags], so it
     * overrides this to consult it there.
     */
    protected open fun isMinimalFlagCalledEventsEnabled(): Boolean {
        return featureFlags?.isMinimalFlagCalledEventsEnabled() == true
    }

    public override fun getFeatureFlagStateless(
        distinctId: String,
        key: String,
        defaultValue: Any?,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
    ): Any? {
        if (!isEnabled()) return defaultValue
        val result = featureFlags?.getFeatureFlagResult(key, distinctId, groups, personProperties, groupProperties)
        val flagValue = result?.value ?: defaultValue
        val failed =
            result == null &&
                featureFlags?.getFeatureFlagDetails(key, distinctId, groups, personProperties, groupProperties)?.failed == true
        sendFeatureFlagCalled(distinctId, key, if (failed) null else flagValue, groups, personProperties, groupProperties, null)
        return flagValue
    }

    public override fun getFeatureFlagPayloadStateless(
        distinctId: String,
        key: String,
        defaultValue: Any?,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
    ): Any? {
        if (!isEnabled()) return defaultValue
        return getFeatureFlagResultStateless(
            distinctId,
            key,
            groups,
            personProperties,
            groupProperties,
            sendFeatureFlagEvent = false,
        )?.payload ?: defaultValue
    }

    public override fun getFeatureFlagResultStateless(
        distinctId: String,
        key: String,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
        sendFeatureFlagEvent: Boolean?,
    ): FeatureFlagResult? {
        if (!isEnabled()) {
            return null
        }
        val result =
            featureFlags?.getFeatureFlagResult(
                key,
                distinctId,
                groups,
                personProperties,
                groupProperties,
            )

        sendFeatureFlagCalled(distinctId, key, result?.value, groups, personProperties, groupProperties, sendFeatureFlagEvent)

        return result
    }

    public override fun flush() {
        if (!isEnabled()) {
            return
        }
        queue?.flush()
    }

    protected fun isEnabled(): Boolean {
        if (!enabled) {
            config?.logger?.log("Setup isn't called.")
        }
        return enabled
    }

    override fun debug(enable: Boolean) {
        if (!isEnabled()) {
            return
        }
        config?.debug = enable
    }

    protected open fun <T : PostHogConfig> getConfig(): T? {
        @Suppress("UNCHECKED_CAST")
        return config as? T
    }

    internal fun isIgnoredThrowable(throwable: Throwable): Boolean {
        val ignored = config?.errorTrackingConfig?.ignoredExceptionTypes
        if (ignored.isNullOrEmpty()) {
            return false
        }
        // Start where the coercer starts: the PostHogThrowable transport wrapper is never
        // serialized, so matching it (or letting it consume walk capacity) would make the
        // suppression decision diverge from the visible chain.
        val root = if (throwable is PostHogThrowable) throwable.cause else throwable
        val match = root?.let { findIgnoredTypeInCauseChain(it, ignored) } ?: return false
        config?.logger?.log(
            "Skipping \$exception: ${match.name} (or a cause in its chain) matches ignoredExceptionTypes",
        )
        return true
    }

    private fun findIgnoredTypeInCauseChain(
        throwable: Throwable,
        ignored: List<Class<out Throwable>>,
    ): Class<out Throwable>? {
        // the same bounded, identity-based walk the coercer serializes, so the suppression
        // decision and the visible chain agree, and a pathological `cause` getter cannot hang
        // the capture path before the coercer's own bound applies
        for (link in ThrowableCoercer.walkCauseChain(throwable)) {
            ignored.firstOrNull { it.isInstance(link) }?.let { return it }
        }
        return null
    }

    override fun captureExceptionStateless(
        throwable: Throwable,
        distinctId: String?,
        properties: Map<String, Any>?,
    ) {
        captureExceptionEvent(
            throwable,
            distinctId = distinctId,
            groups = null,
            timestamp = null,
        ) { properties }
    }

    /**
     * The single pre-capture route for `$exception` events built from a [Throwable].
     *
     * Subclasses that need event fields [captureExceptionStateless] cannot carry (groups, an
     * explicit timestamp) must go through here rather than coercing the throwable and calling
     * [captureStateless] themselves, so the `ignoredExceptionTypes` prefilter, the
     * caller-properties-win merge order and the personless fallback stay in one place instead of
     * being re-implemented (and drifting) per capture path.
     *
     * [properties] is a provider invoked only once the enabled/opt-out state and the
     * `ignoredExceptionTypes` prefilter have all passed, so callers can build expensive enrichment
     * (e.g. a feature-flag evaluation that hits `/flags`) inside it without paying for an event
     * that is about to be dropped. Its result is merged AFTER the coerced exception properties, so
     * callers can override reserved keys such as `$exception_level`.
     *
     * This route never adds `$set`/`$set_once` of its own: `$exception` events are ingested by a
     * separate error-tracking pipeline with no ordering guarantee against the person pipeline, so
     * person updates are dropped server-side. Person properties therefore have no parameter here —
     * send them with a regular [captureStateless] call or `identify`. (A caller that writes the
     * reserved keys straight into [properties] still gets them serialized, same as any other
     * reserved key it chooses to override; they simply have no effect.)
     */
    @PostHogInternal
    protected fun captureExceptionEvent(
        throwable: Throwable,
        distinctId: String?,
        groups: Map<String, String>?,
        timestamp: Date?,
        properties: () -> Map<String, Any>?,
    ) {
        if (!isEnabled()) {
            return
        }

        try {
            // gate before the property provider runs: enrichment must not fire for an event that
            // opt-out or the ignore list is about to drop
            if (config?.optOut == true) {
                config?.logger?.log("PostHog is in OptOut state.")
                return
            }

            if (isIgnoredThrowable(throwable)) {
                return
            }

            val exceptionProperties =
                throwableCoercer.fromThrowableToPostHogProperties(
                    throwable,
                    inAppIncludes = config?.errorTrackingConfig?.inAppIncludes ?: listOf(),
                    inAppExcludes = config?.errorTrackingConfig?.inAppExcludes ?: listOf(),
                    releaseIdentifier = config?.releaseIdentifier,
                )

            properties()?.let {
                exceptionProperties.putAll(it)
            }

            var id = distinctId
            if (id.isNullOrBlank()) {
                exceptionProperties.set("\$process_person_profile", false)
                id = UUID.randomUUID().toString()
            }

            captureStateless(
                PostHogEventName.EXCEPTION.event,
                distinctId = id,
                properties = exceptionProperties,
                groups = groups,
                timestamp = timestamp,
            )
        } catch (e: Throwable) {
            // we swallow all exceptions that the SDK has thrown by trying to convert
            // a captured exception to a PostHog exception event
            config?.logger?.log("captureException has thrown an exception: $e.")
        }
    }

    public companion object : PostHogStatelessInterface {
        private var shared: PostHogStatelessInterface = PostHogStateless()
        private var defaultSharedInstance = shared

        private const val GROUP_IDENTIFY = "\$groupidentify"

        // Strict allowlist for minimal $feature_flag_called events, defined by the cross-SDK
        // contract: everything not listed here or in minimalFlagCalledDeviceProperties is stripped,
        // including other registered super properties, the rest of the context envelope, and the
        // $feature_flag_bootstrapped_* / $used_bootstrap_value fields this SDK otherwise sets. The list follows the shared
        // contract, so it may include properties this SDK does not set yet (e.g. locally_evaluated,
        // set only by posthog-server).
        private val MINIMAL_FEATURE_FLAG_CALLED_PROPERTIES =
            setOf(
                "\$feature_flag",
                "\$feature_flag_response",
                "\$feature_flag_has_experiment",
                "\$feature_flag_id",
                "\$feature_flag_version",
                "\$feature_flag_reason",
                "\$feature_flag_request_id",
                "\$feature_flag_evaluated_at",
                "\$feature_flag_error",
                "locally_evaluated",
                "\$groups",
                "\$process_person_profile",
                // Legacy option properties, e.g. registered as super properties, so they still become options.
                "\$cookieless_mode",
                "\$ignore_sent_at",
                "\$product_tour_id",
                "\$geoip_disable",
                "\$session_id",
                "\$window_id",
                "\$lib",
                "\$lib_version",
                // Ingestion reads these for GeoIP and for the cookieless distinct id and session id,
                // so they stay whether or not the event is in cookieless mode.
                "\$ip",
                "\$raw_user_agent",
                "\$host",
                "\$timezone",
                "\$cookieless_extra",
                // The sessions table takes a session's initial attribution from its first event. A
                // flag call can be that first event. The attribution keys are present only when the
                // app registered them as super properties.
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

        private val projectTokens = mutableSetOf<String>()

        @PostHogVisibleForTesting
        public fun overrideSharedInstance(postHog: PostHogStatelessInterface) {
            shared = postHog
        }

        @PostHogVisibleForTesting
        public fun resetSharedInstance() {
            shared = defaultSharedInstance
        }

        /**
         * Sets up the stateless SDK and returns an instance that you can hold and pass around.
         *
         * @param config SDK configuration.
         * @return The configured stateless PostHog client instance.
         */
        @Deprecated("Not supported in core 7.x.x. Use posthog-server for server-side JVM apps.")
        public fun <T : PostHogConfig> with(config: T): PostHogStatelessInterface {
            val instance = PostHogStateless()
            instance.setup(config)
            return instance
        }

        public override fun <T : PostHogConfig> setup(config: T) {
            shared.setup(config)
        }

        public override fun close() {
            shared.close()
        }

        public override fun captureStateless(
            event: String,
            distinctId: String,
            properties: Map<String, Any>?,
            userProperties: Map<String, Any>?,
            userPropertiesSetOnce: Map<String, Any>?,
            groups: Map<String, String>?,
            timestamp: Date?,
        ) {
            shared.captureStateless(
                event,
                distinctId = distinctId,
                properties = properties,
                userProperties = userProperties,
                userPropertiesSetOnce = userPropertiesSetOnce,
                groups = groups,
                timestamp = timestamp,
            )
        }

        public override fun identify(
            distinctId: String,
            userProperties: Map<String, Any>?,
            userPropertiesSetOnce: Map<String, Any>?,
        ) {
            shared.identify(
                distinctId,
                userProperties = userProperties,
                userPropertiesSetOnce = userPropertiesSetOnce,
            )
        }

        public override fun isFeatureEnabledStateless(
            distinctId: String,
            key: String,
            defaultValue: Boolean,
            groups: Map<String, String>?,
            personProperties: Map<String, Any?>?,
            groupProperties: Map<String, Map<String, Any?>>?,
        ): Boolean =
            shared.isFeatureEnabledStateless(
                distinctId,
                key,
                defaultValue,
                groups,
                personProperties,
                groupProperties,
            )

        public override fun getFeatureFlagStateless(
            distinctId: String,
            key: String,
            defaultValue: Any?,
            groups: Map<String, String>?,
            personProperties: Map<String, Any?>?,
            groupProperties: Map<String, Map<String, Any?>>?,
        ): Any? =
            shared.getFeatureFlagStateless(
                distinctId,
                key,
                defaultValue,
                groups,
                personProperties,
                groupProperties,
            )

        public override fun getFeatureFlagPayloadStateless(
            distinctId: String,
            key: String,
            defaultValue: Any?,
            groups: Map<String, String>?,
            personProperties: Map<String, Any?>?,
            groupProperties: Map<String, Map<String, Any?>>?,
        ): Any? =
            shared.getFeatureFlagPayloadStateless(
                distinctId,
                key,
                defaultValue,
                groups,
                personProperties,
                groupProperties,
            )

        public override fun getFeatureFlagResultStateless(
            distinctId: String,
            key: String,
            groups: Map<String, String>?,
            personProperties: Map<String, Any?>?,
            groupProperties: Map<String, Map<String, Any?>>?,
            sendFeatureFlagEvent: Boolean?,
        ): FeatureFlagResult? =
            shared.getFeatureFlagResultStateless(
                distinctId,
                key,
                groups,
                personProperties,
                groupProperties,
                sendFeatureFlagEvent,
            )

        public override fun flush() {
            shared.flush()
        }

        public override fun optIn() {
            shared.optIn()
        }

        public override fun optOut() {
            shared.optOut()
        }

        public override fun groupStateless(
            distinctId: String,
            type: String,
            key: String,
            groupProperties: Map<String, Any>?,
        ) {
            shared.groupStateless(distinctId, type, key, groupProperties = groupProperties)
        }

        public override fun aliasStateless(
            distinctId: String,
            alias: String,
        ) {
            shared.aliasStateless(distinctId, alias)
        }

        public override fun isOptOut(): Boolean = shared.isOptOut()

        override fun debug(enable: Boolean) {
            shared.debug(enable)
        }

        override fun captureExceptionStateless(
            throwable: Throwable,
            distinctId: String?,
            properties: Map<String, Any>?,
        ) {
            shared.captureExceptionStateless(throwable, distinctId, properties)
        }
    }
}
