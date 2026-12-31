package com.posthog.server.internal

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.posthog.FeatureFlagResult
import com.posthog.PostHogConfig
import com.posthog.PostHogOnFeatureFlags
import com.posthog.internal.FeatureFlag
import com.posthog.internal.FlagDefinition
import com.posthog.internal.LocalEvaluationResponse
import com.posthog.internal.PostHogApi
import com.posthog.internal.PostHogApiError
import com.posthog.internal.PostHogFeatureFlagsInterface
import com.posthog.internal.PostHogFlagsResponse
import com.posthog.internal.PropertyGroup
import com.posthog.server.PostHogFlagDefinitionCacheProvider
import com.posthog.server.PostHogUnresolvedFlagReason
import java.io.IOException
import java.io.StringReader
import java.io.StringWriter
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CompletionStage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal class PostHogFeatureFlags(
    private val config: PostHogConfig,
    private val api: PostHogApi,
    private val cacheMaxAgeMs: Int,
    private val cacheMaxSize: Int,
    private val localEvaluation: Boolean = false,
    private val personalApiKey: String? = null,
    private val pollIntervalSeconds: Int = 30,
    private val onFeatureFlags: PostHogOnFeatureFlags? = null,
    private val pollerEnabled: Boolean = true,
    private val flagDefinitionCacheProvider: PostHogFlagDefinitionCacheProvider? = null,
    private val missingFlagKeysMaxSize: Int = DEFAULT_MISSING_FLAG_KEYS_MAX_SIZE,
    private val missingFlagProbeWaitTimeoutMs: Long = MISSING_FLAG_PROBE_WAIT_TIMEOUT_MS,
    private val flagDefinitionCacheProviderTimeoutMs: Long = FLAG_DEFINITION_CACHE_PROVIDER_TIMEOUT_MS,
) : PostHogFeatureFlagsInterface {
    @Volatile
    private var cache =
        PostHogFeatureFlagCache(
            maxSize = cacheMaxSize,
            maxAgeMs = cacheMaxAgeMs,
        )

    private val missingFlagKeysLock = Object()
    private val knownMissingFlagKeys = boundedFlagEvidenceMap<Unit>()
    private val knownRemoteFlagKeys = boundedFlagEvidenceMap<Long>()
    private val inFlightMissingFlagProbes = mutableMapOf<String, MissingFlagProbe>()
    private var missingFlagKeysGeneration: Long = 0
    private var remoteFlagEvidenceSequence: Long = 0

    // Publish definitions and their immutable matcher together; one evaluation pass retains this snapshot.
    private data class DefinitionSnapshot(
        val flagsByKey: Map<String, FlagDefinition>?,
        val groupTypeMapping: Map<String, String>?,
        val cohorts: Map<String, PropertyGroup>?,
        val evaluator: FlagEvaluator,
        val minimalFlagCalledEvents: Boolean,
        // Definition models use identity equality; compare their normalized endpoint data instead.
        val cacheData: Map<String, Any?>?,
    )

    @Volatile
    private var definitionSnapshot: DefinitionSnapshot? = null

    private val flagDefinitions: Map<String, FlagDefinition>?
        get() = definitionSnapshot?.flagsByKey

    private val isPollingDisabled: Boolean = pollIntervalSeconds == 0

    @Volatile
    private var poller: LocalEvaluationPoller? = null

    @Volatile
    private var definitionsLoaded = false

    @Volatile
    private var definitionsLoadedAt: Long? = null

    // Flag key to the fingerprint of the definition last warned about as never locally resolvable.
    private val warnedUnresolvableFlags = mutableMapOf<String, String>()

    @Volatile
    private var isLoading = false

    private val loadLock = Object()

    // Guarded by loadLock. Throttles read-triggered loads while polling is disabled and no load has succeeded.
    private var readRetryBackoffMs = READ_RETRY_INITIAL_BACKOFF_MS
    private var nextReadRetryAtMillis = 0L

    /**
     * ETag for conditional requests to reduce bandwidth when polling for feature flags.
     * When flags haven't changed, the server returns 304 Not Modified instead of the full payload.
     */
    @Volatile
    private var etag: String? = null

    init {
        try {
            startPoller()
        } catch (e: Throwable) {
            config.logger.log("Poller failed to init: $e")
            stopPoller()
        }

        if (!localEvaluation) {
            try {
                onFeatureFlags?.loaded()
            } catch (e: Throwable) {
                config.logger.log("Error in onFeatureFlags callback: ${e.message}")
            }
        }
    }

    override fun getFeatureFlagResult(
        key: String,
        distinctId: String?,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
    ): FeatureFlagResult? = getFeatureFlagResult(key, distinctId, groups, personProperties, groupProperties, knownAbsent = null)

    internal fun getFeatureFlagResult(
        key: String,
        distinctId: String?,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
        knownAbsent: KnownAbsentPropertyKeys?,
        deviceId: String? = null,
    ): FeatureFlagResult? {
        if (distinctId == null) {
            return null
        }
        val flag =
            resolveFeatureFlag(
                key,
                distinctId,
                groups,
                personProperties,
                groupProperties,
                knownAbsent,
                deviceId,
            ) ?: return null

        if (flag.failed == true) return null
        return FeatureFlagResult(key, flag.enabled, flag.variant, flag.metadata?.payload)
    }

    internal fun getFeatureFlag(
        key: String,
        defaultValue: Any? = null,
        distinctId: String? = null,
        groups: Map<String, String>? = null,
        personProperties: Map<String, Any?>? = null,
        groupProperties: Map<String, Map<String, Any?>>? = null,
    ): Any? {
        val result =
            getFeatureFlagResult(
                key,
                distinctId,
                groups,
                personProperties,
                groupProperties,
            )
        return when {
            result == null -> defaultValue
            result.variant != null -> result.variant
            else -> result.enabled
        }
    }

    internal fun getFeatureFlagPayload(
        key: String,
        defaultValue: Any? = null,
        distinctId: String? = null,
        groups: Map<String, String>? = null,
        personProperties: Map<String, Any?>? = null,
        groupProperties: Map<String, Map<String, Any?>>? = null,
    ): Any? {
        return getFeatureFlagResult(
            key,
            distinctId,
            groups,
            personProperties,
            groupProperties,
        )?.payload ?: defaultValue
    }

    private fun resolveFeatureFlag(
        key: String,
        distinctId: String,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
        knownAbsent: KnownAbsentPropertyKeys?,
        deviceId: String?,
    ): FeatureFlag? {
        val cachedFlags =
            getFeatureFlagsFromCache(distinctId, groups, personProperties, groupProperties, knownAbsent, deviceId)
        if (cachedFlags != null) {
            config.logger.log("Feature flags cache hit for distinctId: $distinctId")
            val flag = cachedFlags[key]
            // A local value wins over an unreadable record, as in getFeatureFlags.
            if (flag != null && !(flag.isUnreadable() && localEvaluation)) {
                return flag
            }
        }

        if (localEvaluation) {
            loadFlagDefinitionsForRead()

            val snapshot = definitionSnapshot
            val flagDef = snapshot?.flagsByKey?.get(key)
            if (flagDef != null) {
                try {
                    config.logger.log("Attempting local evaluation for flag '$key' for distinctId: $distinctId")
                    val props = localPersonProperties(distinctId, personProperties)

                    val result =
                        computeFlagLocally(
                            snapshot = snapshot,
                            key = key,
                            distinctId = distinctId,
                            personProperties = props,
                            groups = groups,
                            groupProperties = groupProperties,
                            knownAbsent = knownAbsent,
                            deviceId = deviceId,
                        )

                    val flag = buildFeatureFlagFromResult(key, result, flagDef)
                    config.logger.log("Local evaluation successful for flag '$key'")
                    return flag
                } catch (e: InconclusiveMatchException) {
                    config.logger.log("Local evaluation inconclusive for flag '$key': ${e.message}")
                    // Fall through to remote evaluation
                } catch (e: Throwable) {
                    config.logger.log("Local evaluation failed for flag '$key': ${e.message}")
                    // Fall through to remote evaluation
                }
            }
        }

        // Local evaluation not available or failed - fall back to API
        // Fetch and cache all flags, then return the specific one
        config.logger.log("Feature flag cache miss for distinctId: $distinctId, calling API")
        return getFeatureFlagsFromRemote(
            distinctId,
            groups,
            personProperties,
            groupProperties,
            knownAbsent = knownAbsent,
            deviceId = deviceId,
        ).flags?.get(key)
    }

    private fun getFeatureFlagsFromCache(
        distinctId: String,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
        knownAbsent: KnownAbsentPropertyKeys? = null,
        deviceId: String? = null,
    ): Map<String, FeatureFlag>? {
        val cacheKey =
            FeatureFlagCacheKey(
                distinctId = distinctId,
                groups = groups,
                personProperties = personProperties,
                groupProperties = groupProperties,
                knownAbsent = knownAbsent,
                deviceId = deviceId,
            )

        return cache.get(cacheKey)
    }

    /**
     * The result of one local evaluation pass. [flags] holds every flag that resolved, whether or
     * not [needsRemote] is set, so callers can fill only the gaps from `/flags`. [unresolved] holds
     * why each flag with a local definition did not resolve.
     */
    private data class LocalEvaluationOutcome(
        val flags: Map<String, FeatureFlag>,
        val needsRemote: Boolean,
        val missingDefinitionKeys: Set<String>,
        val unresolved: Map<String, PostHogUnresolvedFlagReason>,
        val minimalFlagCalledEvents: Boolean,
    )

    private class MissingFlagProbe {
        private val done = CountDownLatch(1)

        fun complete() = done.countDown()

        fun await(timeoutMs: Long): Boolean =
            try {
                done.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
    }

    private data class MissingFlagProbePlan(
        val generation: Long,
        val currentlyMissing: Set<String>,
        val knownRemote: Map<String, Long>,
        val owned: Set<String>,
        val waiting: List<MissingFlagProbe>,
        val probe: MissingFlagProbe?,
    )

    /**
     * Evaluate flags against the definitions held in memory, recording failures per flag.
     *
     * @param flagKeys when non-null, only these keys are evaluated. This scopes the loop, never
     *   [flagDefinitions] itself: [computeFlagLocally] resolves flag dependencies through the full
     *   map, so narrowing the field would make every dependent flag inconclusive.
     * @return null when local evaluation is unavailable: disabled, or definitions never loaded.
     */
    private fun evaluateFlagsLocally(
        distinctId: String,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
        flagKeys: List<String>?,
        knownAbsent: KnownAbsentPropertyKeys? = null,
        deviceId: String? = null,
    ): LocalEvaluationOutcome? {
        if (!localEvaluation) {
            return null
        }

        loadFlagDefinitionsForRead()

        val snapshot = definitionSnapshot
        val currentFlagDefinitions = snapshot?.flagsByKey
        if (currentFlagDefinitions == null) {
            return null
        }

        config.logger.log("Attempting local evaluation for distinctId: $distinctId")
        val localFlags = mutableMapOf<String, FeatureFlag>()
        val unresolved = mutableMapOf<String, PostHogUnresolvedFlagReason>()
        val props = localPersonProperties(distinctId, personProperties)
        val requestedKeys = flagKeys?.toHashSet()
        var needsRemote = false

        for ((key, flagDef) in currentFlagDefinitions) {
            if (requestedKeys != null && key !in requestedKeys) {
                continue
            }

            try {
                val result =
                    computeFlagLocally(
                        snapshot = snapshot,
                        key = key,
                        distinctId = distinctId,
                        personProperties = props,
                        groups = groups,
                        groupProperties = groupProperties,
                        knownAbsent = knownAbsent,
                        deviceId = deviceId,
                    )

                localFlags[key] = buildFeatureFlagFromResult(key, result, flagDef)
            } catch (e: InconclusiveMatchException) {
                config.logger.log("Local evaluation inconclusive for flag '$key': ${e.message}")
                unresolved[key] = e.reason
                needsRemote = true
            } catch (e: Exception) {
                config.logger.log("Local evaluation failed for flag '$key': ${e.message}")
                needsRemote = true
            }
        }

        val missingDefinitionKeys =
            flagKeys
                ?.distinct()
                ?.filterNot { currentFlagDefinitions.containsKey(it) }
                ?.toSet()
                .orEmpty()
        if (missingDefinitionKeys.isNotEmpty()) {
            config.logger.log(
                "No local definition for requested flag(s) ${missingDefinitionKeys.joinToString(", ")} - " +
                    "eligible for remote fallback",
            )
        }

        config.logger.log("Local evaluation resolved ${localFlags.size} flags, needsRemote=$needsRemote")
        return LocalEvaluationOutcome(localFlags, needsRemote, missingDefinitionKeys, unresolved, snapshot.minimalFlagCalledEvents)
    }

    private fun localPersonProperties(
        distinctId: String,
        personProperties: Map<String, Any?>?,
    ): MutableMap<String, Any?> {
        val props = (personProperties ?: EMPTY_PROPERTIES).toMutableMap()
        props.putIfAbsent("distinct_id", distinctId)
        return props
    }

    private fun getFeatureFlagsFromRemote(
        distinctId: String,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
        flagKeys: List<String>? = null,
        disableGeoip: Boolean = false,
        bypassCache: Boolean = false,
        onResponse: ((PostHogFlagsResponse) -> Unit)? = null,
        knownAbsent: KnownAbsentPropertyKeys? = null,
        deviceId: String? = null,
    ): FeatureFlagCacheEntry {
        // A refresh replaces the cache; an in-flight response may only populate its original cache.
        val responseCache = cache
        val cacheKey =
            FeatureFlagCacheKey(
                distinctId = distinctId,
                groups = groups,
                personProperties = personProperties,
                groupProperties = groupProperties,
                flagKeys = flagKeys,
                disableGeoip = disableGeoip,
                knownAbsent = knownAbsent,
                deviceId = deviceId,
            )

        if (!bypassCache) {
            val cached = responseCache.getEntry(cacheKey)
            if (cached?.flags != null) {
                return cached
            }
        }

        return try {
            val responseGeneration = synchronized(missingFlagKeysLock) { missingFlagKeysGeneration }
            val response =
                api.flags(
                    distinctId,
                    anonymousId = null,
                    deviceId = deviceId,
                    groups = groups,
                    personProperties = personProperties,
                    groupProperties = groupProperties,
                    flagKeys = flagKeys,
                    disableGeoip = disableGeoip,
                    personPropertyKeysKnownAbsent = knownAbsent?.person,
                    groupPropertyKeysKnownAbsent = knownAbsent?.groups,
                )
            val entry =
                responseCache.put(
                    cacheKey,
                    response?.flags,
                    response?.requestId,
                    response?.evaluatedAt,
                    computeResponseError(response),
                    response?.minimalFlagCalledEvents == true,
                )
            if (response != null) {
                reconcileReturnedFlagEvidence(responseGeneration, response)
                onResponse?.invoke(response)
            }
            // Return this request's envelope even if a refresh replaced the cache while it was in flight.
            entry
        } catch (e: SocketTimeoutException) {
            config.logger.log("Loading remote feature flags timed out: $e")
            responseCache.put(cacheKey, null, error = FeatureFlagError.TIMEOUT)
        } catch (e: ConnectException) {
            config.logger.log("Loading remote feature flags connection failed: $e")
            responseCache.put(cacheKey, null, error = FeatureFlagError.CONNECTION_ERROR)
        } catch (e: UnknownHostException) {
            config.logger.log("Loading remote feature flags DNS lookup failed: $e")
            responseCache.put(cacheKey, null, error = FeatureFlagError.CONNECTION_ERROR)
        } catch (e: PostHogApiError) {
            config.logger.log("Loading remote feature flags API error: $e")
            responseCache.put(cacheKey, null, error = FeatureFlagError.apiError(e.statusCode))
        } catch (e: Throwable) {
            config.logger.log("Loading remote feature flags failed: $e")
            responseCache.put(cacheKey, null, error = FeatureFlagError.UNKNOWN_ERROR)
        }
    }

    /**
     * Compute error string from a successful API response.
     * Returns null if there are no errors in the response.
     */
    private fun computeResponseError(response: PostHogFlagsResponse?): String? {
        val errors = mutableListOf<String>()
        if (response?.errorsWhileComputingFlags == true) {
            errors.add(FeatureFlagError.ERRORS_WHILE_COMPUTING)
        }
        if (response?.quotaLimited?.contains("feature_flags") == true) {
            errors.add(FeatureFlagError.QUOTA_LIMITED)
        }
        return if (errors.isNotEmpty()) errors.joinToString(",") else null
    }

    override fun getFeatureFlags(
        distinctId: String?,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
    ): Map<String, FeatureFlag>? {
        if (distinctId == null) {
            config.logger.log("getFeatureFlags called but no distinctId available for API call")
            return null
        }

        val cached = getFeatureFlagsFromCache(distinctId, groups, personProperties, groupProperties)
        if (cached != null) {
            val unevaluatedKeys = cached.filterValues { it.yieldsToLocal() }.keys
            if (unevaluatedKeys.isEmpty()) return cached
            // Cache hits may use loaded definitions, but leave missing-definition retries to refresh.
            val local =
                if (flagDefinitions != null) {
                    evaluateFlagsLocally(distinctId, groups, personProperties, groupProperties, flagKeys = unevaluatedKeys.toList())
                } else {
                    null
                }
            return cached.filterValues { it.failed != true } + local?.flags.orEmpty()
        }

        val local = evaluateFlagsLocally(distinctId, groups, personProperties, groupProperties, flagKeys = null)
        if (local != null && !local.needsRemote) {
            return local.flags
        }

        val remoteFlags = getFeatureFlagsFromRemote(distinctId, groups, personProperties, groupProperties).flags
        val successfulRemoteFlags = remoteFlags?.filterValues { it.failed != true }
        if (local == null || remoteFlags == null) return successfulRemoteFlags
        // Preserve local pairs only for failed and unreadable records; other remote precedence is unchanged.
        val retainedLocalFlags = local.flags.filterKeys { remoteFlags[it]?.yieldsToLocal() == true }
        return successfulRemoteFlags.orEmpty() + retainedLocalFlags
    }

    override fun clear() {
        cache.clear()
        clearKnownMissingFlagKeys()
        etag = null
        config.logger.log("Feature flags cache cleared")
    }

    override fun shutDown() {
        stopPoller()
        shutdownFlagDefinitionCacheProvider()
    }

    /**
     * Load feature flag definitions from a shared cache or from the API for local evaluation.
     * Uses ETag for conditional requests to reduce bandwidth when flags haven't changed.
     */
    public fun loadFeatureFlagDefinitions() {
        loadFeatureFlagDefinitions(throttleAutomaticLoad = false)
    }

    // With polling disabled, the asynchronous startup load can race a read-triggered load, so it
    // also skips the load once definitions exist, waits for an in-flight load instead of starting
    // another, and honors the retry backoff.
    internal fun loadFlagDefinitionsForPoller() {
        loadFeatureFlagDefinitions(throttleAutomaticLoad = isPollingDisabled)
    }

    private fun loadFlagDefinitionsForRead() {
        if (flagDefinitions != null || definitionsLoaded) {
            return
        }
        config.logger.log("Flag definitions not loaded, loading now")
        loadFeatureFlagDefinitions(throttleAutomaticLoad = isPollingDisabled)
    }

    /**
     * @param throttleAutomaticLoad when true (read retries and the startup load with polling disabled), skips
     *   the load once definitions are loaded, waits for an in-flight load instead of starting another, and
     *   skips the load until the backoff after the last failed load has passed, so reads with
     *   polling disabled don't send one request each during an outage.
     */
    private fun loadFeatureFlagDefinitions(throttleAutomaticLoad: Boolean) {
        if (!localEvaluation) {
            return
        }
        if (!localEvaluationEnabled()) {
            logMissingPersonalApiKey()
            return
        }

        var wasWaitingForLoad = false

        synchronized(loadLock) {
            // Another load may have succeeded after this read saw no definitions.
            if (throttleAutomaticLoad && !isLoading && (flagDefinitions != null || definitionsLoaded)) {
                return
            }

            if (throttleAutomaticLoad && !isLoading && config.dateProvider.currentTimeMillis() < nextReadRetryAtMillis) {
                config.logger.log("Flag definitions load skipped, waiting for the retry backoff after a failed load")
                return
            }

            while (isLoading) {
                wasWaitingForLoad = true
                try {
                    loadLock.wait()
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    config.logger.log("Interrupted while waiting for flag definitions to load")
                    return
                }
            }

            // A throttled automatic load waits for an in-flight load but never starts another one after it.
            if (wasWaitingForLoad && flagDefinitions != null) {
                config.logger.log("Definitions loaded by another thread, skipping duplicate request")
                return
            }
            if (wasWaitingForLoad && throttleAutomaticLoad) {
                config.logger.log("In-flight definitions load failed, skipping duplicate request")
                return
            }

            isLoading = true
        }

        var shouldFetch = true

        try {
            shouldFetch = shouldFetchFlagDefinitions()

            if (!shouldFetch) {
                val loadedFromCache = loadFeatureFlagDefinitionsFromCache()
                if (loadedFromCache) {
                    return
                }

                if (definitionsLoaded) {
                    config.logger.log("Flag definition cache empty, keeping existing definitions")
                    return
                }

                if (personalApiKey == null) {
                    config.logger.log("Flag definition cache unavailable before initial load, waiting for cached definitions")
                    return
                }

                config.logger.log("Flag definition cache empty before initial load, falling back to API")
            }

            if (personalApiKey == null) {
                logMissingPersonalApiKey()
                return
            }

            config.logger.log("Loading feature flags for local evaluation")
            val response = api.localEvaluation(personalApiKey, etag)

            // If 304 Not Modified, keep using cached data (update ETag if server sent a new one)
            if (!response.wasModified) {
                etag = response.etag ?: etag
                clearKnownMissingFlagKeys()
                config.logger.log("Feature flags not modified, using cached definitions")
                if (shouldFetch) {
                    republishFlagDefinitionsWhenCacheEmpty()
                }
                return
            }

            // On failure (no result), preserve existing ETag for retry
            val apiResponse = response.result
            if (apiResponse == null) {
                return
            }

            // Success: update ETag (or clear if server stopped sending one)
            etag = response.etag

            val cacheData = buildFlagDefinitionCacheData(apiResponse)
            applyFlagDefinitions(apiResponse, cacheData)

            config.logger.log("Loaded ${apiResponse.flags?.size ?: 0} feature flags for local evaluation")

            // With a cache provider the ETag stands for what the shared cache holds, not for what
            // this instance holds. Drop it whenever these definitions did not reach the cache,
            // otherwise the next poll gets a 304 with nothing to publish and every follower keeps
            // the old definitions.
            if (flagDefinitionCacheProvider != null) {
                val publishedToCache = shouldFetch && cacheData != null && storeFlagDefinitionsInCache(cacheData)
                if (!publishedToCache) {
                    etag = null
                }
            }

            notifyFeatureFlagsLoaded()
        } catch (e: PostHogApiError) {
            // Clear ETag on API errors (4xx/5xx) so next request starts fresh
            etag = null
            config.logger.log("Failed to load feature flags for local evaluation: ${e.message}")
        } catch (e: IOException) {
            // Preserve ETag on network errors - likely transient, retry with same ETag
            config.logger.log("Network error loading feature flags (will retry): ${e.message}")
        } catch (e: Throwable) {
            // Clear ETag on unexpected errors
            etag = null
            config.logger.log("Unexpected error loading feature flags: ${e.message}")
        } finally {
            synchronized(loadLock) {
                if (!definitionsLoaded) {
                    nextReadRetryAtMillis = config.dateProvider.currentTimeMillis() + readRetryBackoffMs
                    readRetryBackoffMs = minOf(readRetryBackoffMs * 2, READ_RETRY_MAX_BACKOFF_MS)
                }
                isLoading = false
                loadLock.notifyAll()
            }
        }
    }

    private fun shouldFetchFlagDefinitions(): Boolean {
        // Cache-only readers must not claim the provider's fetch leadership.
        if (personalApiKey == null) {
            return false
        }
        val provider = flagDefinitionCacheProvider ?: return true
        return awaitFlagDefinitionCacheProvider(
            errorDescription = "Error in flag definition cache provider shouldFetchFlagDefinitions",
        ) {
            provider.shouldFetchFlagDefinitions()
        } ?: true
    }

    private fun loadFeatureFlagDefinitionsFromCache(): Boolean {
        val provider = flagDefinitionCacheProvider ?: return false
        val cachedData =
            awaitFlagDefinitionCacheProvider(
                errorDescription = "Error loading feature flag definitions from cache provider",
            ) {
                provider.getFlagDefinitions()
            } ?: return false

        val cachedJson =
            try {
                serializeFlagDefinitionCacheData(cachedData)
            } catch (e: Throwable) {
                config.logger.logWarning("Ignoring malformed feature flag definitions from cache provider: ${e.message}")
                return false
            }
        // Gson would coerce a number or boolean key to a string, so keys are checked before parsing.
        if (hasNonStringFlagKey(JsonParser.parseString(cachedJson))) {
            config.logger.logWarning("Ignoring malformed feature flag definitions from cache provider: flag without a key or filters")
            return false
        }

        val response =
            try {
                // Parsed from the string, not the tree, because Gson's tree reader truncates fractional ints.
                config.serializer.deserialize<LocalEvaluationResponse>(StringReader(cachedJson))
            } catch (e: Throwable) {
                config.logger.logWarning("Ignoring malformed feature flag definitions from cache provider: ${e.message}")
                return false
            }
        val flags = response.flags
        if (flags == null) {
            config.logger.logWarning("Ignoring malformed feature flag definitions from cache provider: missing flags list")
            return false
        }
        if (hasMalformedFlag(flags)) {
            config.logger.logWarning("Ignoring malformed feature flag definitions from cache provider: flag without a key or filters")
            return false
        }

        return try {
            applyFlagDefinitions(response, buildFlagDefinitionCacheData(response))
            config.logger.log("Loaded ${flags.size} feature flags from flag definition cache")
            notifyFeatureFlagsLoaded()
            true
        } catch (e: Throwable) {
            config.logger.logWarning("Error loading feature flag definitions from cache provider: ${e.message}")
            false
        }
    }

    private fun hasNonStringFlagKey(cachedJson: JsonElement): Boolean {
        val flags = (cachedJson as? JsonObject)?.get("flags") as? JsonArray ?: return false
        return flags.any { flag ->
            val key = (flag as? JsonObject)?.get("key") as? JsonPrimitive
            flag is JsonObject && (key == null || !key.isString || key.asString.isBlank())
        }
    }

    // Gson leaves non-null Kotlin fields null when the JSON omits them.
    @Suppress("SENSELESS_COMPARISON")
    private fun hasMalformedFlag(flags: List<FlagDefinition>): Boolean =
        flags.any { it == null || it.key.isNullOrBlank() || it.filters == null }

    private fun <T> awaitFlagDefinitionCacheProvider(
        errorDescription: String,
        call: () -> CompletionStage<T>,
    ): T? = awaitFlagDefinitionCacheProviderResult(errorDescription, call)?.value

    private class FlagDefinitionCacheProviderResult<T>(val value: T)

    /** Returns null when the call failed or timed out, so a successful null result stays distinguishable. */
    private fun <T> awaitFlagDefinitionCacheProviderResult(
        errorDescription: String,
        call: () -> CompletionStage<T>,
    ): FlagDefinitionCacheProviderResult<T>? {
        val future =
            try {
                call().toCompletableFuture()
            } catch (e: Throwable) {
                config.logger.logWarning("$errorDescription: ${e.message}")
                return null
            }

        return try {
            FlagDefinitionCacheProviderResult(future.get(flagDefinitionCacheProviderTimeoutMs, TimeUnit.MILLISECONDS))
        } catch (e: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            config.logger.logWarning("$errorDescription: interrupted")
            null
        } catch (e: TimeoutException) {
            future.cancel(true)
            config.logger.logWarning("$errorDescription: timed out after ${flagDefinitionCacheProviderTimeoutMs}ms")
            null
        } catch (e: ExecutionException) {
            config.logger.logWarning("$errorDescription: ${e.cause?.message ?: e.message}")
            null
        } catch (e: Throwable) {
            config.logger.logWarning("$errorDescription: ${e.message}")
            null
        }
    }

    private fun serializeFlagDefinitionCacheData(data: Map<String, Any?>): String {
        val writer = StringWriter()
        config.serializer.serialize(data, writer)
        return writer.toString()
    }

    private fun buildFlagDefinitionCacheData(response: LocalEvaluationResponse): Map<String, Any?>? {
        return try {
            val cacheData: Map<String, Any?> =
                mapOf(
                    "flags" to (response.flags ?: emptyList<FlagDefinition>()),
                    "group_type_mapping" to (response.groupTypeMapping ?: emptyMap<String, String>()),
                    "cohorts" to (response.cohorts ?: emptyMap<String, PropertyGroup>()),
                    "property_matching_version" to response.propertyMatchingVersion,
                    "minimal_flag_called_events" to response.minimalFlagCalledEvents,
                )
            val writer = StringWriter()
            config.serializer.serialize(cacheData, writer)
            config.serializer.deserialize<Map<String, Any?>>(StringReader(writer.toString()))
        } catch (e: Throwable) {
            config.logger.logWarning("Error preparing flag definitions for cache provider: ${e.message}")
            null
        }
    }

    /**
     * A 304 leaves this instance with nothing to publish, so a cache key that was evicted or
     * flushed would stay empty until the definitions change. Rewrite the definitions this
     * instance already holds when the cache reports that it has none.
     */
    private fun republishFlagDefinitionsWhenCacheEmpty() {
        val provider = flagDefinitionCacheProvider ?: return
        val cachedResult =
            awaitFlagDefinitionCacheProviderResult(
                errorDescription = "Error reading feature flag definitions from cache provider",
            ) {
                provider.getFlagDefinitions()
            } ?: return
        if (cachedResult.value != null) {
            return
        }

        val cacheData =
            synchronized(loadLock) {
                if (definitionsLoaded) definitionSnapshot?.cacheData else null
            } ?: return

        config.logger.log("Flag definition cache empty on unmodified response, republishing definitions")
        storeFlagDefinitionsInCache(cacheData)
    }

    private fun storeFlagDefinitionsInCache(data: Map<String, Any?>): Boolean {
        val provider = flagDefinitionCacheProvider ?: return true
        return awaitFlagDefinitionCacheProviderResult(
            errorDescription = "Error storing feature flag definitions in cache provider",
        ) {
            provider.onFlagDefinitionsReceived(data)
        } != null
    }

    private fun applyFlagDefinitions(
        response: LocalEvaluationResponse,
        cacheData: Map<String, Any?>?,
    ) {
        var appliedSnapshot: DefinitionSnapshot? = null
        val invalidated =
            synchronized(missingFlagKeysLock) {
                synchronized(loadLock) {
                    if (cacheData == null || cacheData != definitionSnapshot?.cacheData) {
                        definitionSnapshot =
                            DefinitionSnapshot(
                                response.flags?.associateBy { it.key },
                                response.groupTypeMapping,
                                response.cohorts,
                                FlagEvaluator(config, response.propertyMatchingVersion),
                                response.minimalFlagCalledEvents == true,
                                cacheData,
                            )
                        cache = PostHogFeatureFlagCache(maxSize = cacheMaxSize, maxAgeMs = cacheMaxAgeMs)
                        // Unchanged definitions cannot add a warning, so only a new snapshot is checked.
                        appliedSnapshot = definitionSnapshot
                    }
                    definitionsLoaded = true
                    definitionsLoadedAt = System.currentTimeMillis()
                }
                invalidateMissingFlagStateLocked()
            }
        invalidated.forEach { it.complete() }
        appliedSnapshot?.let { warnAboutUnresolvableFlags(recordUnresolvableFlags(it)) }
    }

    /**
     * Returns the flags whose definition local evaluation can never resolve and that were not
     * warned about at their current definition, grouped by reason, and remembers them. Also tells
     * the snapshot's evaluator which flags passed the check.
     *
     * Keys absent from the loaded definitions or restricted to client runtime are forgotten. Other
     * flags that are inactive or resolvable for a while keep their entry, so they warn again only
     * when they return with a different definition.
     */
    private fun recordUnresolvableFlags(snapshot: DefinitionSnapshot): Map<PostHogUnresolvedFlagReason, List<String>> {
        val flagsByKey = snapshot.flagsByKey.orEmpty()
        val groupTypeMapping = snapshot.groupTypeMapping.orEmpty()
        val cohorts = snapshot.cohorts.orEmpty()
        val unresolvable = linkedMapOf<PostHogUnresolvedFlagReason, MutableList<String>>()
        val flagsWithSupportedFilters = mutableSetOf<String>()
        synchronized(warnedUnresolvableFlags) {
            warnedUnresolvableFlags.keys.retainAll(flagsByKey.keys)
            for ((key, flag) in flagsByKey) {
                val isClientOnly = flag.evaluationRuntime == "client"
                if (isClientOnly) warnedUnresolvableFlags.remove(key)
                val reason =
                    try {
                        snapshot.evaluator.definitionUnresolvedReason(flag, flagsByKey, groupTypeMapping, cohorts)
                    } catch (e: Exception) {
                        config.logger.log("Could not check whether flag '$key' resolves locally: ${e.message}")
                        continue
                    }
                if (reason == null) {
                    // An inactive flag skips the check, so its filters are unknown.
                    if (flag.active) flagsWithSupportedFilters.add(key)
                    continue
                }
                if (isClientOnly) continue
                val fingerprint = definitionFingerprint(flag)
                if (warnedUnresolvableFlags.put(key, fingerprint) != fingerprint) {
                    unresolvable.getOrPut(reason) { mutableListOf() }.add(key)
                }
            }
        }
        snapshot.evaluator.flagsWithSupportedFilters = flagsWithSupportedFilters
        return unresolvable
    }

    // The version alone misses edits that the endpoint serves without a version bump.
    private fun definitionFingerprint(flag: FlagDefinition): String {
        val json =
            try {
                StringWriter().also { config.serializer.serialize(flag, it) }.toString()
            } catch (e: Throwable) {
                ""
            }
        return "${flag.version}:${json.hashCode()}"
    }

    private fun warnAboutUnresolvableFlags(unresolvable: Map<PostHogUnresolvedFlagReason, List<String>>) {
        unresolvable[PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY]?.let { keys ->
            config.logger.logWarning(
                "PostHog: You are using local evaluation but ${keys.size} flag(s) have experience continuity " +
                    "enabled and cannot be resolved locally " +
                    "(reason: ${PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY.value}): ${keys.joinToString(", ")}. " +
                    "Evaluating these flags makes a /flags request, or leaves them unresolved with local-only " +
                    "evaluation. To evaluate them locally, turn off experience continuity on these flags in PostHog.",
            )
        }
        unresolvable[PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION]?.let { keys ->
            config.logger.logWarning(
                "PostHog: You are using local evaluation but ${keys.size} flag(s) use something local evaluation " +
                    "does not support, such as a static cohort, an unknown operator, a malformed value, " +
                    "or a missing or circular flag dependency " +
                    "(reason: ${PostHogUnresolvedFlagReason.UNSUPPORTED_DEFINITION.value}): ${keys.joinToString(", ")}. " +
                    "Evaluating these flags makes a /flags request when evaluation reaches that part, or leaves them " +
                    "unresolved with local-only evaluation. To evaluate them locally, change these flags in PostHog " +
                    "or upgrade posthog-server.",
            )
        }
    }

    private fun clearKnownMissingFlagKeys() {
        val invalidated = synchronized(missingFlagKeysLock) { invalidateMissingFlagStateLocked() }
        invalidated.forEach { it.complete() }
    }

    private fun invalidateMissingFlagStateLocked(): List<MissingFlagProbe> {
        knownMissingFlagKeys.clear()
        knownRemoteFlagKeys.clear()
        missingFlagKeysGeneration++
        return inFlightMissingFlagProbes.values.distinct().also { inFlightMissingFlagProbes.clear() }
    }

    private fun notifyFeatureFlagsLoaded() {
        try {
            onFeatureFlags?.loaded()
        } catch (e: Throwable) {
            config.logger.log("Error in onFeatureFlags callback: ${e.message}")
        }
    }

    /**
     * Convert evaluation result to FeatureFlag object
     */
    private fun buildFeatureFlagFromResult(
        key: String,
        result: Any?,
        flagDef: FlagDefinition,
    ): FeatureFlag {
        val (enabled, variant) =
            when (result) {
                is String -> true to result
                is Boolean -> result to null
                else -> false to null
            }

        val payload =
            if (result != null) {
                flagDef.filters.payloads?.get(result.toString())?.toString()
            } else {
                null
            }

        return FeatureFlag(
            key = key,
            enabled = enabled,
            variant = variant,
            metadata =
                com.posthog.internal.FeatureFlagMetadata(
                    id = flagDef.id,
                    payload = payload,
                    version = flagDef.version,
                    hasExperiment = flagDef.hasExperiment,
                    evaluationRuntime = flagDef.evaluationRuntime,
                ),
            reason =
                com.posthog.internal.EvaluationReason(
                    code = LOCAL_EVALUATION_REASON_CODE,
                    description = LOCAL_EVALUATION_REASON_DESCRIPTION,
                    condition_index = null,
                ),
        )
    }

    /**
     * Start the poller for local evaluation if enabled
     */
    private fun startPoller() {
        if (!localEvaluation || !pollerEnabled) {
            return
        }

        if (!localEvaluationEnabled()) {
            logMissingPersonalApiKey()
            return
        }

        synchronized(this) {
            if (poller == null) {
                poller =
                    LocalEvaluationPoller(
                        config = config,
                        pollIntervalSeconds = pollIntervalSeconds,
                        execute = { loadFlagDefinitionsForPoller() },
                    )
                poller?.start()
            }
        }
    }

    /**
     * Stop the local evaluation poller if it is running
     */
    private fun stopPoller() {
        synchronized(this) {
            poller?.stop()
            poller = null
        }
    }

    private fun shutdownFlagDefinitionCacheProvider() {
        val provider = flagDefinitionCacheProvider ?: return
        awaitFlagDefinitionCacheProvider(
            errorDescription = "Error shutting down flag definition cache provider",
        ) {
            provider.shutdown()
        }
    }

    /**
     * Compute a flag locally using the evaluation engine
     */
    private fun computeFlagLocally(
        snapshot: DefinitionSnapshot,
        key: String,
        distinctId: String,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
        knownAbsent: KnownAbsentPropertyKeys?,
        deviceId: String?,
    ): Any? {
        val flags = snapshot.flagsByKey ?: return null
        val flag = flags[key] ?: return null

        return snapshot.evaluator.computeFlag(
            flag = flag,
            context =
                FlagEvaluationContext(
                    distinctId = distinctId,
                    groups = groups,
                    personProperties = personProperties ?: EMPTY_PROPERTIES,
                    groupProperties = groupProperties,
                    knownAbsent = knownAbsent,
                    groupTypeMapping = snapshot.groupTypeMapping,
                    // Like the flags service, an explicit device ID wins over the `$device_id` person property.
                    deviceId = deviceId ?: (personProperties?.get("\$device_id") as? String)?.takeIf { it.isNotBlank() },
                ),
            cohortProperties = snapshot.cohorts ?: EMPTY_COHORT_PROPERTIES,
            flagsByKey = flags,
            evaluationCache = mutableMapOf(),
        )
    }

    private fun localEvaluationEnabled(): Boolean {
        return localEvaluation && (personalApiKey != null || flagDefinitionCacheProvider != null)
    }

    private fun logMissingPersonalApiKey() {
        config.logger.log("Fetching feature flag definitions requires a personal API key. This call will be ignored.")
    }

    fun getRemoteConfigPayload(flagKey: String): Any? {
        val secretKey = personalApiKey
        if (secretKey == null) {
            config.logger.logWarning(
                "Fetching a remote config payload requires a personal API key. This call will be ignored.",
            )
            return null
        }
        if (flagKey.isBlank() || flagKey == "." || flagKey == "..") {
            config.logger.logWarning("The flag key '$flagKey' is not valid for a remote config payload. No request was sent.")
            return null
        }
        val body =
            try {
                api.flagRemoteConfigPayload(flagKey, secretKey)
            } catch (e: PostHogApiError) {
                config.logger.logWarning("Loading the remote config payload for flag '$flagKey' failed with status ${e.statusCode}.")
                return null
            } catch (e: IOException) {
                config.logger.logWarning("Loading the remote config payload for flag '$flagKey' failed: $e")
                return null
            } catch (e: Throwable) {
                config.logger.logWarning("Loading the remote config payload for flag '$flagKey' failed unexpectedly: $e")
                return null
            }
        // The server answers a flag that has no payload with an empty 2xx body.
        if (body.isNullOrBlank()) return null
        val parsed =
            try {
                parseStrictJson(body)
            } catch (e: Throwable) {
                config.logger.logWarning(
                    "Loading the remote config payload for flag '$flagKey' failed: the response body is not valid JSON.",
                )
                return null
            }
        if (parsed !is String) return parsed
        return try {
            parseStrictJson(parsed)
        } catch (e: IOException) {
            parsed
        } catch (e: JsonParseException) {
            parsed
        }
    }

    // The shared Gson is lenient, so this reads through a strict JsonReader instead of Gson.fromJson.
    @Throws(IOException::class)
    private fun parseStrictJson(json: String): Any? {
        val reader = JsonReader(StringReader(json))
        val value = config.serializer.gson.getAdapter(Any::class.java).read(reader)
        if (reader.peek() != JsonToken.END_DOCUMENT) throw IOException("Trailing data after the JSON value")
        return value
    }

    /**
     * Get the requestId from the cache for the given distinctId and groups
     */
    override fun getRequestId(
        distinctId: String?,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
    ): String? = getCacheEntry(distinctId, groups, personProperties, groupProperties)?.requestId

    /**
     * Get the evaluatedAt from the cache for the given distinctId and groups
     */
    override fun getEvaluatedAt(
        distinctId: String?,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
    ): Long? = getCacheEntry(distinctId, groups, personProperties, groupProperties)?.evaluatedAt

    internal fun getCacheEntry(
        distinctId: String?,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
        knownAbsent: KnownAbsentPropertyKeys? = null,
        deviceId: String? = null,
    ): FeatureFlagCacheEntry? {
        if (distinctId == null) {
            return null
        }
        val cacheKey =
            FeatureFlagCacheKey(
                distinctId = distinctId,
                groups = groups,
                personProperties = personProperties,
                groupProperties = groupProperties,
                knownAbsent = knownAbsent,
                deviceId = deviceId,
            )
        return cache.getEntry(cacheKey)
    }

    /**
     * Get feature flag error for the given flag key and user context.
     * Returns a comma-separated string of error types if any errors occurred during evaluation.
     *
     * Possible error values:
     * - "errors_while_computing_flags": Server returned errorsWhileComputingFlags=true
     * - "flag_missing": Requested flag not in API response
     * - "quota_limited": Rate/quota limit exceeded
     * - "timeout": Request timed out
     * - "connection_error": Network connectivity issue
     * - "api_error_XXX": API returned error with status code XXX
     * - "unknown_error": Unexpected error
     *
     * Multiple errors are joined with commas, e.g., "errors_while_computing_flags,flag_missing"
     */
    override fun getFeatureFlagDetails(
        key: String,
        distinctId: String?,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
    ): FeatureFlag? = getCacheEntry(distinctId, groups, personProperties, groupProperties)?.flags?.get(key)

    /**
     * Resolve every flag for the given identity in a single pass, returning the rich envelope used
     * by the [com.posthog.server.PostHogFeatureFlagEvaluations] snapshot.
     *
     * Local evaluation runs first and wins: whatever the definitions in memory resolve is kept.
     * Unresolved requested keys trigger `/flags`, which receives the caller's original [flagKeys]
     * scope, including keys that resolved locally.
     */
    internal fun evaluateFlags(
        distinctId: String,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
        flagKeys: List<String>?,
        onlyEvaluateLocally: Boolean,
        disableGeoip: Boolean,
        knownAbsent: KnownAbsentPropertyKeys? = null,
        deviceId: String? = null,
    ): EvaluateFlagsResult {
        if (flagKeys?.isEmpty() == true) {
            return EMPTY_EVALUATE_FLAGS_RESULT
        }

        if (onlyEvaluateLocally && personalApiKey == null && flagDefinitionCacheProvider == null) {
            logMissingPersonalApiKey()
            return EMPTY_EVALUATE_FLAGS_RESULT
        }

        val cacheKey =
            FeatureFlagCacheKey(
                distinctId = distinctId,
                groups = groups,
                personProperties = personProperties,
                groupProperties = groupProperties,
                flagKeys = flagKeys,
                disableGeoip = disableGeoip,
                knownAbsent = knownAbsent,
                deviceId = deviceId,
            )
        // With polling disabled, reads are the only automatic recovery after a failed initial load,
        // so the backoff-guarded retry runs before a cached entry can end the call.
        if (isPollingDisabled && localEvaluationEnabled()) {
            loadFlagDefinitionsForRead()
        }
        // Without definitions there is nothing to evaluate locally, so an existing entry ends the
        // call. This keeps the cached-failure backoff, and caps the blocking `/local_evaluation`
        // attempt below: a personal API key that always fails never sets `definitionsLoaded`.
        if (flagDefinitions == null) {
            cache.getEntry(cacheKey)?.let { entry ->
                // Local-only mode uses the entry's existence, never its values.
                if (onlyEvaluateLocally) {
                    return EMPTY_EVALUATE_FLAGS_RESULT
                }
                val flags = entry.flags?.filterValues { it.failed != true } ?: EMPTY_FLAGS
                return EvaluateFlagsResult(
                    flags = flags,
                    locallyEvaluated = flags.mapValues { isLocallyEvaluated(it.value) },
                    requestId = entry.requestId,
                    evaluatedAt = entry.evaluatedAt,
                    definitionsLoadedAt = definitionsLoadedAt,
                    responseError = entry.error,
                    unresolvedFlags = EMPTY_UNRESOLVED_FLAGS,
                    remoteMinimalFlagCalledEvents = entry.minimalFlagCalledEvents,
                )
            }
        }

        val local =
            evaluateFlagsLocally(
                distinctId,
                groups,
                personProperties,
                groupProperties,
                flagKeys,
                knownAbsent,
                deviceId,
            )

        val localFlags = local?.flags ?: EMPTY_FLAGS
        val missingDefinitionKeys = local?.missingDefinitionKeys.orEmpty()
        val hasMissingKeyToProbe =
            synchronized(missingFlagKeysLock) {
                missingDefinitionKeys.any {
                    knownMissingFlagKeys[it] == null || flagDefinitions?.containsKey(it) == true
                }
            }

        if (local != null && ((!local.needsRemote && !hasMissingKeyToProbe) || onlyEvaluateLocally)) {
            val continuityFlagKeys =
                local.unresolved.filterValues { it == PostHogUnresolvedFlagReason.EXPERIENCE_CONTINUITY }.keys
            if (onlyEvaluateLocally && continuityFlagKeys.isNotEmpty()) {
                config.logger.log(
                    "Local-only evaluation omitted flag(s) ${continuityFlagKeys.joinToString(", ")}: " +
                        "experience continuity is incompatible with local evaluation. " +
                        "Allow remote evaluation or turn off experience continuity for these flags.",
                )
            }
            return EvaluateFlagsResult(
                flags = localFlags,
                locallyEvaluated = localFlags.mapValues { true },
                requestId = null,
                evaluatedAt = null,
                definitionsLoadedAt = definitionsLoadedAt,
                responseError = null,
                unresolvedFlags = local.unresolved,
                localMinimalFlagCalledEvents = local.minimalFlagCalledEvents,
            )
        }

        if (onlyEvaluateLocally) {
            return EMPTY_EVALUATE_FLAGS_RESULT
        }

        val entry =
            if (missingDefinitionKeys.isNotEmpty()) {
                evaluateMissingFlagsRemotely(
                    cacheKey,
                    distinctId,
                    groups,
                    personProperties,
                    groupProperties,
                    flagKeys,
                    disableGeoip,
                    missingDefinitionKeys,
                    local?.needsRemote == true,
                    knownAbsent,
                    deviceId,
                )
            } else {
                cache.getEntry(cacheKey)
                    ?: getFeatureFlagsFromRemote(
                        distinctId,
                        groups,
                        personProperties,
                        groupProperties,
                        flagKeys,
                        disableGeoip,
                        knownAbsent = knownAbsent,
                        deviceId = deviceId,
                    )
            }

        // Forward the caller's original scope to `/flags`; locally resolved values win below.
        // Local wins: `/flags` fills the gaps, it never overwrites a key local evaluation resolved.
        // Same precedence as posthog-python, which skips remote keys already in
        // `locally_evaluated_keys`. Note a group flag evaluated without `groups` resolves locally to
        // `false`, and that now beats the server's answer — pass `groups` when gating on one.
        val successfulRemoteFlags = entry?.flags?.filterValues { it.failed != true } ?: EMPTY_FLAGS
        val merged = LinkedHashMap(successfulRemoteFlags).apply { putAll(localFlags) }
        applyDefinitionRuntimes(merged)
        return EvaluateFlagsResult(
            flags = merged,
            locallyEvaluated = merged.mapValues { it.key in localFlags },
            requestId = entry?.requestId,
            evaluatedAt = entry?.evaluatedAt,
            definitionsLoadedAt = definitionsLoadedAt,
            responseError = entry?.error,
            // A flag stays unresolved only when `/flags` failed or did not return it.
            unresolvedFlags = local?.unresolved?.filterKeys { it !in merged }.orEmpty(),
            localMinimalFlagCalledEvents = local?.minimalFlagCalledEvents == true,
            remoteMinimalFlagCalledEvents = entry?.minimalFlagCalledEvents == true,
        )
    }

    /**
     * The definition in memory is the only source of the runtime, so a flag that fell back to
     * `/flags` keeps the runtime it is configured for and a caller filtering flags to forward does
     * not drop it because one person property was missing. This only reaches "all" and "server"
     * flags: `/flags` answers this SDK as a server runtime and leaves "client" flags out, so a
     * "client" flag that does not resolve locally is not in [flags] at all.
     */
    private fun applyDefinitionRuntimes(flags: MutableMap<String, FeatureFlag>) {
        val definitions = flagDefinitions ?: return
        for (slot in flags.entries) {
            val runtime = (definitions[slot.key] ?: continue).evaluationRuntime
            val flag = slot.value
            if (flag.metadata?.evaluationRuntime != runtime) {
                slot.setValue(flag.withEvaluationRuntime(runtime))
            }
        }
    }

    private fun evaluateMissingFlagsRemotely(
        cacheKey: FeatureFlagCacheKey,
        distinctId: String,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
        flagKeys: List<String>?,
        disableGeoip: Boolean,
        missingDefinitionKeys: Set<String>,
        localNeedsRemote: Boolean,
        knownAbsent: KnownAbsentPropertyKeys?,
        deviceId: String?,
    ): FeatureFlagCacheEntry? {
        while (true) {
            val plan = planMissingFlagProbe(missingDefinitionKeys)

            if (plan.waiting.isNotEmpty()) {
                if (!plan.waiting.all { it.await(missingFlagProbeWaitTimeoutMs) }) return null
                continue
            }

            val refreshMadeKeysLocal = plan.currentlyMissing.size < missingDefinitionKeys.size
            val needsRemote =
                localNeedsRemote || refreshMadeKeysLocal || plan.knownRemote.isNotEmpty() || plan.owned.isNotEmpty()
            if (!needsRemote) return null

            var entry = cache.getEntry(cacheKey)
            val bypassCache = shouldBypassCacheFor(plan, refreshMadeKeysLocal, entry)
            if (bypassCache) entry = null
            var response: PostHogFlagsResponse? = null
            return try {
                if (entry != null) {
                    entry
                } else {
                    getFeatureFlagsFromRemote(
                        distinctId,
                        groups,
                        personProperties,
                        groupProperties,
                        flagKeys,
                        disableGeoip,
                        bypassCache = bypassCache,
                        onResponse = { response = it },
                        knownAbsent = knownAbsent,
                        deviceId = deviceId,
                    )
                }
            } finally {
                completeMissingFlagProbe(plan, response)
            }
        }
    }

    private fun planMissingFlagProbe(missingDefinitionKeys: Set<String>): MissingFlagProbePlan =
        synchronized(missingFlagKeysLock) {
            val current = missingDefinitionKeys.filterNot { flagDefinitions?.containsKey(it) == true }.toSet()
            val remote = current.mapNotNull { key -> knownRemoteFlagKeys[key]?.let { key to it } }.toMap()
            val unknown =
                current.filterNotTo(mutableSetOf()) {
                    knownMissingFlagKeys[it] != null || knownRemoteFlagKeys[it] != null
                }
            val waiting = unknown.mapNotNull { inFlightMissingFlagProbes[it] }.distinct()
            val probe = if (unknown.isNotEmpty() && waiting.isEmpty()) MissingFlagProbe() else null
            if (probe != null) unknown.forEach { inFlightMissingFlagProbes[it] = probe }
            MissingFlagProbePlan(
                missingFlagKeysGeneration,
                current,
                remote,
                if (probe == null) emptySet() else unknown,
                waiting,
                probe,
            )
        }

    private fun shouldBypassCacheFor(
        plan: MissingFlagProbePlan,
        refreshMadeKeysLocal: Boolean,
        entry: FeatureFlagCacheEntry?,
    ): Boolean =
        plan.owned.isNotEmpty() ||
            refreshMadeKeysLocal ||
            plan.knownRemote.keys.any { entry?.flags?.containsKey(it) != true }

    private fun completeMissingFlagProbe(
        plan: MissingFlagProbePlan,
        response: PostHogFlagsResponse?,
    ) {
        val probe = plan.probe
        val returned = response?.flags.orEmpty().keys
        synchronized(missingFlagKeysLock) {
            if (missingFlagKeysGeneration == plan.generation) {
                // Positive evidence applies even when another unknown key owned the fallback.
                plan.currentlyMissing.filterTo(mutableSetOf()) { it in returned }.forEach {
                    retainKnownRemoteFlagKeyLocked(it)
                }
                if (response?.isCleanForSuppression() == true) {
                    for (key in plan.owned) {
                        if (key !in returned && key !in knownRemoteFlagKeys) {
                            retainKnownMissingFlagKeyLocked(key)
                        }
                    }
                    for ((key, evidenceSequence) in plan.knownRemote) {
                        // A delayed omission cannot replace positive evidence published after this probe began.
                        if (key !in returned && knownRemoteFlagKeys[key] == evidenceSequence) {
                            retainKnownMissingFlagKeyLocked(key)
                        }
                    }
                }
            }
            if (probe != null) {
                plan.owned.forEach {
                    if (inFlightMissingFlagProbes[it] === probe) inFlightMissingFlagProbes.remove(it)
                }
            }
        }
        probe?.complete()
    }

    private fun reconcileReturnedFlagEvidence(
        responseGeneration: Long,
        response: PostHogFlagsResponse,
    ) {
        val returned = response.flags.orEmpty().keys
        if (returned.isEmpty()) return
        synchronized(missingFlagKeysLock) {
            if (missingFlagKeysGeneration != responseGeneration) return
            returned.filterTo(mutableSetOf()) {
                it in knownMissingFlagKeys || it in knownRemoteFlagKeys
            }.forEach {
                retainKnownRemoteFlagKeyLocked(it)
            }
        }
    }

    private fun retainKnownMissingFlagKeyLocked(key: String) {
        knownRemoteFlagKeys.remove(key)
        knownMissingFlagKeys[key] = Unit
    }

    private fun retainKnownRemoteFlagKeyLocked(key: String) {
        knownMissingFlagKeys.remove(key)
        remoteFlagEvidenceSequence++
        knownRemoteFlagKeys[key] = remoteFlagEvidenceSequence
    }

    private fun <V> boundedFlagEvidenceMap(): LinkedHashMap<String, V> =
        object : LinkedHashMap<String, V>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>?): Boolean =
                size > missingFlagKeysMaxSize.coerceAtLeast(0)
        }

    private fun PostHogFlagsResponse.isCleanForSuppression(): Boolean =
        !errorsWhileComputingFlags &&
            quotaLimited?.contains("feature_flags") != true

    /** Whether a remote record says nothing about the flag, so a locally evaluated value wins over it. */
    private fun FeatureFlag.yieldsToLocal(): Boolean = failed == true || isUnreadable()

    private fun isLocallyEvaluated(flag: FeatureFlag): Boolean {
        return flag.reason?.code == LOCAL_EVALUATION_REASON_CODE
    }

    override fun getFeatureFlagError(
        key: String,
        distinctId: String?,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
    ): String? = getFeatureFlagError(key, distinctId, groups, personProperties, groupProperties, knownAbsent = null)

    internal fun getFeatureFlagError(
        key: String,
        distinctId: String?,
        groups: Map<String, String>?,
        personProperties: Map<String, Any?>?,
        groupProperties: Map<String, Map<String, Any?>>?,
        knownAbsent: KnownAbsentPropertyKeys?,
        deviceId: String? = null,
    ): String? {
        if (distinctId == null) {
            return null
        }

        return getFeatureFlagError(key, getCacheEntry(distinctId, groups, personProperties, groupProperties, knownAbsent, deviceId))
    }

    /** The `$feature_flag_error` of [key] in [entry], the cache entry of the evaluation that produced its value. */
    internal fun getFeatureFlagError(
        key: String,
        entry: FeatureFlagCacheEntry?,
    ): String? {
        if (entry == null) {
            return FeatureFlagError.UNKNOWN_ERROR
        }

        // If request failed entirely (flags is null), return the cached error
        if (entry.flags == null) {
            return entry.error ?: FeatureFlagError.UNKNOWN_ERROR
        }

        val flagError =
            when {
                entry.flags[key]?.failed == true -> FeatureFlagError.EVALUATION_FAILED
                !entry.flags.containsKey(key) -> FeatureFlagError.FLAG_MISSING
                entry.flags[key]?.isUnreadable() == true -> FeatureFlagError.UNKNOWN_ERROR
                else -> null
            }
        return listOfNotNull(entry.error, flagError).takeIf { it.isNotEmpty() }?.joinToString(",")
    }

    internal companion object {
        internal const val LOCAL_EVALUATION_REASON_CODE: String = "local_evaluation"
        internal const val LOCAL_EVALUATION_REASON_DESCRIPTION: String = "Evaluated locally"
        private const val FLAG_DEFINITION_CACHE_PROVIDER_TIMEOUT_MS: Long = 10_000
        private const val MISSING_FLAG_PROBE_WAIT_TIMEOUT_MS: Long = 10_000
        private const val DEFAULT_MISSING_FLAG_KEYS_MAX_SIZE: Int = 1_000
        private const val READ_RETRY_INITIAL_BACKOFF_MS: Long = 5_000
        private const val READ_RETRY_MAX_BACKOFF_MS: Long = 60_000

        private val EMPTY_PROPERTIES: Map<String, Any?> = emptyMap()
        private val EMPTY_COHORT_PROPERTIES: Map<String, PropertyGroup> = emptyMap()
        private val EMPTY_FLAGS: Map<String, FeatureFlag> = emptyMap()
        private val EMPTY_LOCALLY_EVALUATED: Map<String, Boolean> = emptyMap()
        private val EMPTY_UNRESOLVED_FLAGS: Map<String, PostHogUnresolvedFlagReason> = emptyMap()
        private val EMPTY_EVALUATE_FLAGS_RESULT =
            EvaluateFlagsResult(
                flags = EMPTY_FLAGS,
                locallyEvaluated = EMPTY_LOCALLY_EVALUATED,
                requestId = null,
                evaluatedAt = null,
                definitionsLoadedAt = null,
                responseError = null,
                unresolvedFlags = EMPTY_UNRESOLVED_FLAGS,
            )
    }
}
