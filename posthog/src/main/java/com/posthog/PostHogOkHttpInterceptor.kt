package com.posthog

import com.posthog.internal.BoundedResponseBodyCapture
import com.posthog.internal.PostHogNetworkTimingResponseBody
import com.posthog.internal.replay.BODY_TOO_LARGE_MARKER
import com.posthog.internal.replay.BoundedCaptureSink
import com.posthog.internal.replay.PostHogReplayNetworkCaptureProcessor
import com.posthog.internal.replay.REDACTED_HEADER_VALUE
import com.posthog.internal.replay.RRPluginEvent
import com.posthog.internal.replay.RawBodyCaptureResult
import com.posthog.internal.replay.RequestReplayStartSnapshot
import com.posthog.internal.replay.applyMaskCallback
import com.posthog.internal.replay.capture
import com.posthog.internal.replay.cleanHeaders
import com.posthog.internal.replay.decodeBodyBytesStrictly
import com.posthog.internal.replay.exceedsPayloadSizeLimit
import com.posthog.internal.replay.hostDenyListMarker
import com.posthog.internal.replay.isBinaryContentType
import com.posthog.internal.replay.isEventStreamContentType
import com.posthog.internal.replay.isSensitiveHeader
import com.posthog.internal.replay.replayBodyByteCount
import com.posthog.internal.replay.stripUrlCredentialsAndFragment
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSink
import okio.ForwardingSink
import okio.buffer
import java.io.IOException
import java.net.HttpURLConnection.HTTP_NOT_MODIFIED
import java.net.HttpURLConnection.HTTP_NO_CONTENT
import java.nio.charset.Charset
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Interceptor that captures network telemetry for session replay and, when
 * [PostHogConfig.tracingHeaders] is configured, injects PostHog tracing headers into matching
 * OkHttp requests.
 *
 * Install this interceptor on each [okhttp3.OkHttpClient] whose requests should be captured or
 * annotated with tracing headers. When `captureNetworkBodies` is enabled, eligible streaming and
 * multipart [RequestBody] instances are wrapped passively during `writeTo` (immutable [FormBody]
 * instances are read without wrapping), so register this interceptor as the last application
 * interceptor — after any interceptor that inspects concrete [RequestBody] subclasses such as
 * [MultipartBody]. When no retry or redirect changes the request, `response.request` is restored
 * to the original request for callers and upstream application interceptors; when an
 * [okhttp3.Authenticator], network interceptor, or body-preserving redirect rebuilds the request,
 * `response.request.body` is unwrapped back to the original [RequestBody] while preserving the
 * final URL, method, headers, and tags. OkHttp network interceptors (`addNetworkInterceptor`) and
 * [okhttp3.Authenticator]s themselves still observe the wrapped [RequestBody] on non-[FormBody]
 * requests while `captureNetworkBodies` is enabled.
 *
 * Recorded requests exclude the SDK's own ingestion requests and WebSocket upgrades. The recorded
 * URL strips any user name, password, and `#fragment`. Recorded duration ends when the response
 * body is fully read or closed (or at the response headers when there is no body to read), so a
 * body that is never read or closed is not recorded. Request and response headers and bodies can
 * be opted into on `PostHogSessionReplayConfig` (when also enabled in remote session replay
 * settings); post-copy cleaning and [PostHogMaskCapturedNetworkRequest] run off the HTTP path on a
 * bounded serial background queue.
 *
 * @param captureNetworkTelemetry Whether to capture network timing telemetry for session replay.
 * @param postHog Optional SDK instance to use; when omitted, the global [PostHog] singleton is used.
 */
public class PostHogOkHttpInterceptor(
    captureNetworkTelemetry: Boolean = true,
    private val postHog: PostHogInterface? = null,
) : Interceptor {
    @Volatile
    private var captureNetworkTelemetryProvider: () -> Boolean = { captureNetworkTelemetry }

    @Volatile
    private var captureNetworkTelemetryOffGenerationProvider: (() -> Long)? = null

    @JvmOverloads
    public constructor(captureNetworkTelemetry: Boolean = true) : this(captureNetworkTelemetry, null)

    @PostHogInternal
    @JvmOverloads
    public constructor(
        captureNetworkTelemetryProvider: () -> Boolean,
        captureNetworkTelemetryOffGenerationProvider: (() -> Long)? = null,
        postHog: PostHogInterface? = null,
    ) : this(captureNetworkTelemetry = true, postHog = postHog) {
        this.captureNetworkTelemetryProvider = captureNetworkTelemetryProvider
        this.captureNetworkTelemetryOffGenerationProvider = captureNetworkTelemetryOffGenerationProvider
    }

    @PostHogVisibleForTesting
    @Volatile
    internal var responseBodyChunkCopier: ((Buffer, Buffer, Long, Long) -> Unit)? = null

    private val maskingFailureLogged = AtomicBoolean(false)

    private val currentPostHog: PostHogInterface
        get() = postHog ?: PostHog

    private fun isNetworkCaptureEnabled(config: PostHogConfig?): Boolean {
        val remoteConfig = config?.remoteConfigHolder ?: return false
        return remoteConfig.isCaptureNetworkTimingEnabled()
    }

    private fun isProviderEnabled(provider: (() -> Boolean)?): Boolean =
        try {
            provider?.invoke() == true
        } catch (_: Throwable) {
            false
        }

    private fun isCaptureNetworkTelemetryEnabled(): Boolean = isProviderEnabled(captureNetworkTelemetryProvider)

    private fun readTelemetryOffGeneration(): Long? {
        val provider = captureNetworkTelemetryOffGenerationProvider ?: return null
        return try {
            provider.invoke()
        } catch (_: Throwable) {
            null
        }
    }

    private fun isTelemetryOffGenerationCurrent(token: NetworkLifecycleToken): Boolean {
        if (captureNetworkTelemetryOffGenerationProvider == null) {
            return true
        }
        val expected = token.telemetryOffGenerationAtStart ?: return false
        val current = readTelemetryOffGeneration() ?: return false
        return current == expected
    }

    private fun isHeaderCaptureEnabled(config: PostHogConfig?): Boolean =
        isProviderEnabled(config?.captureNetworkHeadersProvider) &&
            config?.remoteConfigHolder?.isSessionRecordingNetworkHeadersEnabled() == true

    private fun isBodyCaptureEnabled(config: PostHogConfig?): Boolean =
        isProviderEnabled(config?.captureNetworkBodiesProvider) &&
            config?.remoteConfigHolder?.isSessionRecordingNetworkBodyEnabled() == true

    private fun isHeaderCaptureAllowed(lifecycleToken: NetworkLifecycleToken): Boolean =
        lifecycleToken.headersEnabledAtStart && isHeaderCaptureEnabled(lifecycleToken.config)

    private fun isBodyCaptureAllowed(lifecycleToken: NetworkLifecycleToken): Boolean =
        lifecycleToken.bodiesEnabledAtStart && isBodyCaptureEnabled(lifecycleToken.config)

    private fun resolveMaskCallback(config: PostHogConfig?): PostHogMaskCapturedNetworkRequest? {
        return try {
            config?.maskCapturedNetworkRequestProvider?.invoke()
        } catch (_: Throwable) {
            null
        }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val baseToken = captureLifecycleToken()
        val request = addPostHogTracingHeaders(chain.request())

        if (!shouldRecord(request, baseToken)) {
            return chain.proceed(request)
        }

        val lifecycleToken = withStartSnapshot(baseToken)
        if (lifecycleToken.startSnapshot?.explicitlyStoppedAtStart == true) {
            return chain.proceed(request)
        }

        val requestBodyPlan =
            if (request.body != null &&
                isBodyCaptureAllowed(lifecycleToken) &&
                canRecordSafely(lifecycleToken)
            ) {
                planRequestBodyCapture(
                    request = request,
                    shouldContinueCopying = { canContinueBodyCopyMidStream(lifecycleToken) },
                )
            } else {
                RequestBodyCapturePlan()
            }
        val wireRequest =
            if (requestBodyPlan.wrappedBody != null) {
                request.newBuilder().method(request.method, requestBodyPlan.wrappedBody).build()
            } else {
                request
            }

        val start = currentTimeMillis(lifecycleToken.config)
        var preCapturedRequestBody: CapturedRawBody? = null
        val rawResponse =
            try {
                chain.proceed(wireRequest).also {
                    preCapturedRequestBody = requestBodyPlan.consumeCapturedBody()
                }
            } catch (e: IOException) {
                recordNetworkEvent(
                    request,
                    null,
                    start,
                    lifecycleToken,
                    NetworkCaptureOutcome(requestBody = requestBodyPlan.consumeCapturedBody()),
                )
                throw e
            } catch (e: RuntimeException) {
                recordNetworkEvent(
                    request,
                    null,
                    start,
                    lifecycleToken,
                    NetworkCaptureOutcome(requestBody = requestBodyPlan.consumeCapturedBody()),
                )
                throw e
            } finally {
                requestBodyPlan.release()
            }
        val response = restoreOriginalRequest(rawResponse, request, wireRequest)

        if (response.request.url != request.url && isOwnIngestionRequest(response.request.url, lifecycleToken.config)) {
            return response
        }

        if (!canRecordSafely(lifecycleToken)) {
            return response
        }

        val effectiveRequestBody =
            if (preCapturedRequestBody != null && response.request.body != null) {
                hostDenyListMarker(response.request.url.host)?.let { CapturedRawBody.Marker(it) }
                    ?: preCapturedRequestBody
            } else {
                preCapturedRequestBody
            }

        val body = response.body
        if (body == null || !hasBodyToRead(request, response, body)) {
            recordNetworkEvent(
                request,
                response,
                start,
                lifecycleToken,
                NetworkCaptureOutcome(requestBody = effectiveRequestBody),
            )
            return response
        }

        return try {
            val bodyCaptureEnabled = isBodyCaptureAllowed(lifecycleToken)
            val plan =
                planResponseBodyCapture(
                    request = request,
                    response = response,
                    body = body,
                    bodyCaptureEnabled = bodyCaptureEnabled,
                    shouldContinueCopying = { canContinueBodyCopyMidStream(lifecycleToken) },
                    chunkCopier = responseBodyChunkCopier,
                )
            val trustContentLength = !wasTransparentlyDecompressed(response)
            val wrappedBody =
                PostHogNetworkTimingResponseBody(
                    delegate = body,
                    bodyCapture = plan.streamCapture,
                    trustContentLengthForCompletion = trustContentLength,
                ) { incomplete, rawResult ->
                    val capturedResponseBody =
                        plan.presetBody
                            ?: if (incomplete) null else rawResult.toCapturedRawBody(plan.charset)
                    recordNetworkEvent(
                        request,
                        response,
                        start,
                        lifecycleToken,
                        NetworkCaptureOutcome(
                            incomplete = incomplete,
                            requestBody = effectiveRequestBody,
                            responseBody = capturedResponseBody,
                        ),
                    )
                }
            response.newBuilder().body(wrappedBody).build()
        } catch (e: Throwable) {
            runCatching {
                if (isLifecycleCurrent(lifecycleToken)) {
                    lifecycleToken.config?.logger?.log("Failed to wrap response body for network telemetry: $e")
                }
            }
            response
        }
    }

    private fun restoreOriginalRequest(
        response: Response,
        originalRequest: Request,
        wireRequest: Request,
    ): Response {
        if (wireRequest === originalRequest) {
            return response
        }
        val finalRequest = response.request
        if (finalRequest === wireRequest) {
            return response.newBuilder().request(originalRequest).build()
        }
        val wrappedBody = finalRequest.body as? PostHogNetworkCaptureRequestBody ?: return response
        val unwrappedRequest = finalRequest.newBuilder().method(finalRequest.method, wrappedBody.delegate).build()
        return response.newBuilder().request(unwrappedRequest).build()
    }

    private fun resolvePostHogInstance(): PostHogInterface {
        val client = currentPostHog
        return if (client === PostHog) PostHog.sharedInstance() else client
    }

    private fun captureLifecycleToken(): NetworkLifecycleToken {
        val instance = resolvePostHogInstance()
        val config =
            try {
                instance.getConfig<PostHogConfig>()
            } catch (_: Throwable) {
                null
            }
        return NetworkLifecycleToken(
            instance = instance,
            generation = config?.networkLifecycleGeneration?.get(),
            config = config,
            telemetryOffGenerationAtStart = readTelemetryOffGeneration(),
        )
    }

    private fun withStartSnapshot(baseToken: NetworkLifecycleToken): NetworkLifecycleToken {
        val config = baseToken.config
        val timingEnabledAtStart =
            isTelemetryOffGenerationCurrent(baseToken) &&
                isCaptureNetworkTelemetryEnabled() &&
                isNetworkCaptureEnabled(config)
        val headersResolvedAtStart = timingEnabledAtStart && isHeaderCaptureEnabled(config)
        val bodiesResolvedAtStart = timingEnabledAtStart && isBodyCaptureEnabled(config)
        val resolvedPayloadsAtStart = headersResolvedAtStart || bodiesResolvedAtStart
        val startSnapshot =
            if (resolvedPayloadsAtStart || resolveMaskCallback(config) != null) {
                val observedEpoch = config?.replayNetworkState?.currentTransitionEpoch()
                val activeAtStart =
                    try {
                        baseToken.instance.isSessionReplayActive()
                    } catch (_: Throwable) {
                        false
                    }
                config?.replayNetworkState?.captureStartSnapshot(activeAtStart, observedEpoch)
            } else {
                config?.replayNetworkState?.captureTimingOnlyStartSnapshot()
            }
        val replayActiveAtStart = startSnapshot?.replayActiveAtStart == true
        return NetworkLifecycleToken(
            instance = baseToken.instance,
            generation = baseToken.generation,
            config = config,
            telemetryOffGenerationAtStart = baseToken.telemetryOffGenerationAtStart,
            startSnapshot = startSnapshot,
            headersEnabledAtStart = replayActiveAtStart && headersResolvedAtStart,
            bodiesEnabledAtStart = replayActiveAtStart && bodiesResolvedAtStart,
        )
    }

    private fun isLifecycleCurrent(token: NetworkLifecycleToken): Boolean {
        val current = resolvePostHogInstance()
        if (current !== token.instance) {
            return false
        }
        val currentConfig = current.getConfig<PostHogConfig>()
        if (currentConfig !== token.config) {
            return false
        }
        return currentConfig?.networkLifecycleGeneration?.get() == token.generation
    }

    private fun currentTimeMillis(config: PostHogConfig?): Long {
        return try {
            config?.dateProvider?.currentTimeMillis()
        } catch (_: Throwable) {
            null
        } ?: System.currentTimeMillis()
    }

    private fun canRecord(lifecycleToken: NetworkLifecycleToken): Boolean {
        if (!isLifecycleCurrent(lifecycleToken) ||
            !isTelemetryOffGenerationCurrent(lifecycleToken) ||
            !isCaptureNetworkTelemetryEnabled() ||
            lifecycleToken.instance.isOptOut() ||
            !isNetworkCaptureEnabled(lifecycleToken.config)
        ) {
            return false
        }
        val replayState = lifecycleToken.config?.replayNetworkState
        val observedEpoch = replayState?.currentTransitionEpoch()
        val activeNow = lifecycleToken.instance.isSessionReplayActive()
        return replayState?.canRecordContinuous(lifecycleToken.startSnapshot, activeNow, observedEpoch) ?: activeNow
    }

    private fun canRecordSafely(lifecycleToken: NetworkLifecycleToken): Boolean {
        return try {
            canRecord(lifecycleToken)
        } catch (e: Throwable) {
            runCatching {
                if (isLifecycleCurrent(lifecycleToken)) {
                    lifecycleToken.config?.logger?.log("Failed to check network telemetry recording gates: $e")
                }
            }
            false
        }
    }

    private fun canContinueBodyCopyMidStream(lifecycleToken: NetworkLifecycleToken): Boolean {
        return isBodyCaptureAllowed(lifecycleToken) && canRecordSafely(lifecycleToken)
    }

    private fun shouldRecord(
        request: Request,
        lifecycleToken: NetworkLifecycleToken,
    ): Boolean {
        return try {
            isLifecycleCurrent(lifecycleToken) &&
                isTelemetryOffGenerationCurrent(lifecycleToken) &&
                isCaptureNetworkTelemetryEnabled() &&
                lifecycleToken.config?.replayNetworkState?.isExplicitlyStopped() != true &&
                !lifecycleToken.instance.isOptOut() &&
                !request.header("Upgrade").equals("websocket", ignoreCase = true) &&
                !isOwnIngestionRequest(request.url, lifecycleToken.config)
        } catch (e: Throwable) {
            runCatching {
                if (isLifecycleCurrent(lifecycleToken)) {
                    lifecycleToken.config?.logger?.log("Failed to decide whether to record a network request: $e")
                }
            }
            false
        }
    }

    private fun addPostHogTracingHeaders(request: Request): Request {
        val config = currentPostHog.getConfig<PostHogConfig>() ?: return request

        return addTracingHeadersToRequest(
            request = request,
            hostnames = config.tracingHeaders,
            distinctId = currentPostHog.distinctId(),
            sessionId = currentPostHog.getSessionId()?.toString(),
        )
    }

    private fun recordNetworkEvent(
        request: Request,
        response: Response?,
        start: Long,
        lifecycleToken: NetworkLifecycleToken,
        outcome: NetworkCaptureOutcome = NetworkCaptureOutcome(),
    ) {
        try {
            if (!canRecord(lifecycleToken)) {
                return
            }
            val end = currentTimeMillis(lifecycleToken.config)
            enqueueNetworkEvent(request, response, start, end, lifecycleToken, outcome)
        } catch (e: Throwable) {
            runCatching {
                if (isLifecycleCurrent(lifecycleToken)) {
                    lifecycleToken.config?.logger?.log("Failed to record a network request: $e")
                }
            }
        }
    }

    private fun enqueueNetworkEvent(
        request: Request,
        response: Response?,
        start: Long,
        end: Long,
        lifecycleToken: NetworkLifecycleToken,
        outcome: NetworkCaptureOutcome,
    ) {
        val processor = lifecycleToken.config?.replayNetworkCaptureProcessor ?: return
        val allowHeaders = isHeaderCaptureAllowed(lifecycleToken)
        val rawRequestHeaders = if (allowHeaders) request.headers else null
        val requestBodyContentType =
            if (allowHeaders) {
                try {
                    request.body?.contentType()?.toString()
                } catch (_: Throwable) {
                    null
                }
            } else {
                null
            }
        val rawResponseHeaders = if (allowHeaders) response?.headers else null
        val bodyEnabledNow = isBodyCaptureAllowed(lifecycleToken)
        val queuedReqBody = if (bodyEnabledNow) outcome.requestBody else null
        val queuedRespBody = if (bodyEnabledNow) outcome.responseBody else null
        val copiedBodyBytes = (queuedReqBody?.copiedByteCount ?: 0L) + (queuedRespBody?.copiedByteCount ?: 0L)
        val capturedSessionId = lifecycleToken.instance.getSessionId()?.toString()
        val dropOnNonExplicitStop = lifecycleToken.startSnapshot?.dropOnNonExplicitStop != false
        val hasHeaders = allowHeaders && (rawRequestHeaders != null || rawResponseHeaders != null)
        val hasBody = copiedBodyBytes > 0L || queuedReqBody != null || queuedRespBody != null
        val hasMaskCallback = resolveMaskCallback(lifecycleToken.config) != null
        val countsTowardRecordCap = hasHeaders || hasBody || hasMaskCallback
        val queued =
            QueuedNetworkCapture(
                requestUrl = request.url,
                method = request.method,
                start = start,
                end = end,
                statusCode = response?.code,
                transferSize = if (response != null && !outcome.incomplete) transferSizeOf(request, response) else null,
                rawRequestHeaders = rawRequestHeaders,
                requestBodyContentType = requestBodyContentType,
                rawResponseHeaders = rawResponseHeaders,
                requestBody = queuedReqBody,
                responseBody = queuedRespBody,
                capturedSessionId = capturedSessionId,
                lifecycleToken = lifecycleToken,
                countsTowardRecordCap = countsTowardRecordCap,
            )
        processor.enqueueWithLease(
            copiedBodyBytes,
            dropOnNonExplicitStop = dropOnNonExplicitStop,
            countsTowardRecordCap = countsTowardRecordCap,
        ) { lease ->
            processQueuedNetworkEvent(queued, lease)
        }
    }

    private fun processQueuedNetworkEvent(
        queued: QueuedNetworkCapture,
        lease: PostHogReplayNetworkCaptureProcessor.BudgetLease,
    ) {
        val lifecycleToken = queued.lifecycleToken
        try {
            if (!canRecord(lifecycleToken)) {
                return
            }
            val url = stripUrlCredentialsAndFragment(queued.requestUrl)
            val eventTimestamp = maxOf(queued.start, queued.end)
            val duration = eventTimestamp - queued.start

            val captureHeaders = isHeaderCaptureAllowed(lifecycleToken)
            val requestHeaders =
                if (captureHeaders && queued.rawRequestHeaders != null) {
                    cleanHeaders(queued.rawRequestHeaders).also { cleaned ->
                        val bodyContentType = queued.requestBodyContentType
                        if (queued.rawRequestHeaders["Content-Type"] == null && bodyContentType != null) {
                            cleaned["content-type"] =
                                if (isSensitiveHeader("content-type")) REDACTED_HEADER_VALUE else bodyContentType
                        }
                    }
                } else {
                    null
                }
            val responseHeaders =
                if (captureHeaders && queued.rawResponseHeaders != null) {
                    cleanHeaders(queued.rawResponseHeaders)
                } else {
                    null
                }

            val captureBodies = isBodyCaptureAllowed(lifecycleToken)
            val decodedRequestBody = if (captureBodies) decodeCapturedRawBody(queued.requestBody) else null
            val decodedResponseBody = if (captureBodies) decodeCapturedRawBody(queued.responseBody) else null

            val captured =
                PostHogCapturedNetworkRequest(
                    url = url,
                    method = queued.method,
                    statusCode = queued.statusCode,
                    requestHeaders = requestHeaders,
                    responseHeaders = responseHeaders,
                    requestBody = decodedRequestBody?.value,
                    responseBody = decodedResponseBody?.value,
                    timestamp = queued.start,
                    duration = duration,
                    transferSize = queued.transferSize,
                )
            val masked =
                applyMaskCallback(
                    request = captured,
                    callback = resolveMaskCallback(lifecycleToken.config),
                    failureLogged = maskingFailureLogged,
                    logger = lifecycleToken.config?.logger,
                    scrubRequestBody = decodedRequestBody?.isPlaceholderMarker != true,
                    scrubResponseBody = decodedResponseBody?.isPlaceholderMarker != true,
                ) ?: return

            if (!canRecord(lifecycleToken)) {
                return
            }
            if (!isHeaderCaptureAllowed(lifecycleToken)) {
                masked.requestHeaders = null
                masked.responseHeaders = null
            }
            if (!isBodyCaptureAllowed(lifecycleToken)) {
                masked.requestBody = null
                masked.responseBody = null
            }
            // Dropped whole when it doesn't fit: without its bodies it would get past a beforeSend hook that filters by body.
            val bodyBytes =
                replayBodyByteCount(masked.requestBody, decodedRequestBody?.placeholderMarker) +
                    replayBodyByteCount(masked.responseBody, decodedResponseBody?.placeholderMarker)
            if (!lease.resize(bodyBytes)) {
                return
            }

            val requestMap =
                mutableMapOf<String, Any>(
                    "name" to masked.url,
                    "method" to masked.method,
                    "timestamp" to masked.timestamp,
                    "duration" to masked.duration,
                    "initiatorType" to "fetch",
                    "entryType" to "resource",
                )
            masked.statusCode?.let { requestMap["responseStatus"] = it }
            masked.transferSize?.let { requestMap["transferSize"] = it }
            masked.requestHeaders?.let { requestMap["requestHeaders"] = it.toMap() }
            masked.responseHeaders?.let { requestMap["responseHeaders"] = it.toMap() }
            masked.requestBody?.let { requestMap["requestBody"] = it }
            masked.responseBody?.let { requestMap["responseBody"] = it }

            val requests = listOf(requestMap)
            val payload = mapOf<String, Any>("requests" to requests)
            val events = listOf(RRPluginEvent("rrweb/network@1", payload, eventTimestamp))

            // Sent with the replay's pending touches, in order, when the client's replay handler takes them.
            val startSnapshot = lifecycleToken.startSnapshot
            val dropOnNonExplicitStop = startSnapshot?.dropOnNonExplicitStop != false
            val expectedStopGeneration =
                startSnapshot?.let {
                    if (dropOnNonExplicitStop) it.stopGenerationAtStart else it.explicitStopGenerationAtStart
                }
            val client = lifecycleToken.instance as? PostHog
            // A custom client can capture the record later or more than once.
            val onConsumed = lease.deferRelease(waitsForCapture = client != null)
            val batched =
                try {
                    client?.captureReplayEvents(
                        events = events,
                        sessionId = queued.capturedSessionId,
                        dropOnNonExplicitStop = dropOnNonExplicitStop,
                        onConsumed = onConsumed,
                        expectedStopGeneration = expectedStopGeneration,
                        countsTowardRecordCap = queued.countsTowardRecordCap,
                    ) == true
                } catch (e: Throwable) {
                    onConsumed()
                    throw e
                }
            if (!batched) {
                try {
                    if (canRecord(lifecycleToken)) {
                        events.capture(lifecycleToken.instance, queued.capturedSessionId)
                    }
                } finally {
                    onConsumed()
                }
            }
        } catch (e: Throwable) {
            runCatching {
                if (isLifecycleCurrent(lifecycleToken)) {
                    lifecycleToken.config?.logger?.log("Failed to record a network request: $e")
                }
            }
        }
    }
}

private sealed class CapturedRawBody {
    abstract val copiedByteCount: Long

    class Marker(
        val value: String,
    ) : CapturedRawBody() {
        override val copiedByteCount: Long
            get() = 0L
    }

    class Bytes(
        val bytes: ByteArray,
        val charset: Charset,
    ) : CapturedRawBody() {
        override val copiedByteCount: Long
            get() = bytes.size.toLong()
    }
}

private class DecodedBody(
    val value: String,
    val isPlaceholderMarker: Boolean,
) {
    val placeholderMarker: String?
        get() = value.takeIf { isPlaceholderMarker }
}

private class NetworkCaptureOutcome(
    val incomplete: Boolean = false,
    val requestBody: CapturedRawBody? = null,
    val responseBody: CapturedRawBody? = null,
)

private class ResponseBodyCapturePlan(
    val streamCapture: BoundedResponseBodyCapture? = null,
    val presetBody: CapturedRawBody? = null,
    val charset: Charset = Charsets.UTF_8,
)

private class QueuedNetworkCapture(
    val requestUrl: HttpUrl,
    val method: String,
    val start: Long,
    val end: Long,
    val statusCode: Int?,
    val transferSize: Long?,
    val rawRequestHeaders: Headers?,
    val requestBodyContentType: String?,
    val rawResponseHeaders: Headers?,
    val requestBody: CapturedRawBody?,
    val responseBody: CapturedRawBody?,
    val capturedSessionId: String?,
    val lifecycleToken: NetworkLifecycleToken,
    val countsTowardRecordCap: Boolean,
)

private fun RawBodyCaptureResult.toCapturedRawBody(charset: Charset): CapturedRawBody? =
    when (this) {
        is RawBodyCaptureResult.Overflowed -> CapturedRawBody.Marker(BODY_TOO_LARGE_MARKER)
        is RawBodyCaptureResult.Bytes -> CapturedRawBody.Bytes(bytes, charset)
        is RawBodyCaptureResult.EmptyOrAborted -> null
    }

private fun decodeCapturedRawBody(rawBody: CapturedRawBody?): DecodedBody? {
    return when (rawBody) {
        is CapturedRawBody.Marker -> DecodedBody(rawBody.value, isPlaceholderMarker = true)
        is CapturedRawBody.Bytes ->
            decodeBodyBytesStrictly(rawBody.bytes, rawBody.charset)?.let {
                DecodedBody(it, isPlaceholderMarker = false)
            }
        null -> null
    }
}

private class RequestBodyCapturePlan(
    val wrappedBody: PostHogNetworkCaptureRequestBody? = null,
    private var presetBody: CapturedRawBody? = null,
) {
    fun consumeCapturedBody(): CapturedRawBody? {
        val preset = presetBody
        presetBody = null
        return preset ?: wrappedBody?.consumeCapturedBody()
    }

    fun release() {
        presetBody = null
        wrappedBody?.release()
    }
}

private class PostHogNetworkCaptureRequestBody(
    val delegate: RequestBody,
    private val charset: Charset,
    shouldContinueCopying: () -> Boolean,
) : RequestBody() {
    private val capturedBodyRef = AtomicReference<CapturedRawBody?>(null)
    private val shouldContinueCopyingRef = AtomicReference<(() -> Boolean)?>(shouldContinueCopying)

    fun consumeCapturedBody(): CapturedRawBody? = capturedBodyRef.getAndSet(null)

    fun release() {
        capturedBodyRef.set(null)
        shouldContinueCopyingRef.set(null)
    }

    override fun contentType(): MediaType? = delegate.contentType()

    override fun contentLength(): Long = delegate.contentLength()

    override fun isDuplex(): Boolean = delegate.isDuplex()

    override fun isOneShot(): Boolean = delegate.isOneShot()

    override fun writeTo(sink: BufferedSink) {
        capturedBodyRef.set(null)
        val attemptSink = BoundedCaptureSink()
        val initialCheck = shouldContinueCopyingRef.get()
        var copyingAllowed =
            if (initialCheck == null) {
                false
            } else {
                try {
                    initialCheck()
                } catch (_: Throwable) {
                    false
                }
            }
        val teeSink =
            object : ForwardingSink(sink) {
                override fun write(
                    source: Buffer,
                    byteCount: Long,
                ) {
                    if (copyingAllowed && !attemptSink.overflowed && byteCount > 0L) {
                        try {
                            val check = shouldContinueCopyingRef.get()
                            if (check == null || !check()) {
                                copyingAllowed = false
                                attemptSink.abort()
                            } else {
                                attemptSink.copyFrom(source, byteCount)
                                if (attemptSink.overflowed) {
                                    copyingAllowed = false
                                }
                            }
                        } catch (_: Throwable) {
                            copyingAllowed = false
                            attemptSink.abort()
                        }
                    }
                    super.write(source, byteCount)
                }
            }
        val teeBufferedSink = teeSink.buffer()
        try {
            delegate.writeTo(teeBufferedSink)
            if (teeBufferedSink.isOpen) {
                teeBufferedSink.emit()
            }
        } catch (e: Throwable) {
            runCatching { attemptSink.abort() }
            throw e
        }
        try {
            val result =
                if (copyingAllowed || attemptSink.overflowed) {
                    attemptSink.finishRawBytes().toCapturedRawBody(charset)
                } else {
                    attemptSink.abort()
                    null
                }
            if (shouldContinueCopyingRef.get() != null) {
                capturedBodyRef.set(result)
                if (shouldContinueCopyingRef.get() == null) {
                    capturedBodyRef.set(null)
                }
            }
        } catch (_: Throwable) {
            runCatching { attemptSink.abort() }
            capturedBodyRef.set(null)
        }
    }
}

private const val MAX_MULTIPART_INSPECTION_DEPTH: Int = 8

private fun isUnsupportedStreamingRequestBody(
    body: RequestBody,
    depth: Int = 0,
): Boolean =
    body.isOneShot() ||
        body.isDuplex() ||
        (
            body is MultipartBody &&
                (depth >= MAX_MULTIPART_INSPECTION_DEPTH || body.parts.any { isUnsupportedStreamingRequestBody(it.body, depth + 1) })
        )

private fun hasExcludedMultipartPart(
    body: RequestBody,
    depth: Int = 0,
): Boolean =
    body is MultipartBody &&
        (
            depth >= MAX_MULTIPART_INSPECTION_DEPTH ||
                body.parts.any { part ->
                    val partHeaders = part.headers
                    hasNonIdentityContentEncoding(partHeaders?.values("Content-Encoding").orEmpty()) ||
                        hasDisallowedBodyContentType(
                            part.body.contentType(),
                            partHeaders?.values("Content-Type").orEmpty(),
                        ) ||
                        hasExcludedMultipartPart(part.body, depth + 1)
                }
        )

private fun planRequestBodyCapture(
    request: Request,
    shouldContinueCopying: () -> Boolean,
): RequestBodyCapturePlan {
    val body = request.body ?: return RequestBodyCapturePlan()
    return try {
        if (isUnsupportedStreamingRequestBody(body)) {
            return RequestBodyCapturePlan()
        }
        val declaredLength = body.contentLength()
        val contentLengthHeader = request.header("Content-Length")
        if (declaredLength == 0L || (declaredLength < 0L && contentLengthHeader?.trim()?.toLongOrNull() == 0L)) {
            return RequestBodyCapturePlan()
        }
        if (hasNonIdentityContentEncoding(request.headers("Content-Encoding"))) {
            return RequestBodyCapturePlan()
        }
        val bodyContentType = body.contentType()
        val headerContentTypes = request.headers("Content-Type")
        if (hasDisallowedBodyContentType(bodyContentType, headerContentTypes) || hasExcludedMultipartPart(body)) {
            return RequestBodyCapturePlan()
        }
        val headerContentType = headerContentTypes.lastOrNull()
        hostDenyListMarker(request.url.host)?.let {
            return RequestBodyCapturePlan(presetBody = CapturedRawBody.Marker(it))
        }
        if (exceedsPayloadSizeLimit(declaredLength, contentLengthHeader)) {
            return RequestBodyCapturePlan(presetBody = CapturedRawBody.Marker(BODY_TOO_LARGE_MARKER))
        }
        val charset = resolveCharset(bodyContentType, headerContentType)
        if (body is FormBody) {
            if (!shouldContinueCopying()) {
                return RequestBodyCapturePlan()
            }
            val sink = BoundedCaptureSink()
            val buffer = Buffer()
            try {
                body.writeTo(buffer)
                if (buffer.size > 0L) {
                    sink.copyFrom(buffer, buffer.size)
                }
            } finally {
                buffer.clear()
            }
            return RequestBodyCapturePlan(presetBody = sink.finishRawBytes().toCapturedRawBody(charset))
        }
        RequestBodyCapturePlan(
            wrappedBody =
                PostHogNetworkCaptureRequestBody(
                    delegate = body,
                    charset = charset,
                    shouldContinueCopying = shouldContinueCopying,
                ),
        )
    } catch (_: Throwable) {
        RequestBodyCapturePlan()
    }
}

private fun planResponseBodyCapture(
    request: Request,
    response: Response,
    body: ResponseBody,
    bodyCaptureEnabled: Boolean,
    shouldContinueCopying: () -> Boolean,
    chunkCopier: ((Buffer, Buffer, Long, Long) -> Unit)?,
): ResponseBodyCapturePlan {
    if (!bodyCaptureEnabled) {
        return ResponseBodyCapturePlan()
    }
    if (hasNonIdentityContentEncoding(response.headers("Content-Encoding"))) {
        return ResponseBodyCapturePlan()
    }
    val bodyContentType =
        try {
            body.contentType()
        } catch (_: Throwable) {
            null
        }
    val headerContentTypes = response.headers("Content-Type")
    if (hasDisallowedBodyContentType(bodyContentType, headerContentTypes)) {
        return ResponseBodyCapturePlan()
    }
    val headerContentType = headerContentTypes.lastOrNull()
    (hostDenyListMarker(response.request.url.host) ?: hostDenyListMarker(request.url.host))?.let {
        return ResponseBodyCapturePlan(presetBody = CapturedRawBody.Marker(it))
    }
    val declaredLength =
        try {
            body.contentLength()
        } catch (_: Throwable) {
            -1L
        }
    if (exceedsPayloadSizeLimit(declaredLength, response.header("Content-Length"))) {
        return ResponseBodyCapturePlan(
            presetBody = CapturedRawBody.Marker(BODY_TOO_LARGE_MARKER),
        )
    }
    val charset = resolveCharset(bodyContentType, headerContentType)
    val streamCapture =
        BoundedResponseBodyCapture(
            charset = charset,
            shouldContinueCopying = shouldContinueCopying,
            copyChunk = chunkCopier,
        )
    return ResponseBodyCapturePlan(streamCapture = streamCapture, charset = charset)
}

private fun hasDisallowedBodyContentType(
    bodyContentType: MediaType?,
    headerContentTypes: List<String>,
): Boolean {
    val bodyTypeString = bodyContentType?.toString()
    return isBinaryContentType(bodyTypeString) ||
        isEventStreamContentType(bodyTypeString) ||
        headerContentTypes.any { isBinaryContentType(it) || isEventStreamContentType(it) }
}

private fun wasTransparentlyDecompressed(response: Response): Boolean {
    return hasNonIdentityContentEncoding(response.networkResponse?.headers("Content-Encoding").orEmpty()) &&
        !hasNonIdentityContentEncoding(response.headers("Content-Encoding"))
}

private fun hasNonIdentityContentEncoding(contentEncodings: List<String>): Boolean =
    contentEncodings.any { header ->
        header.split(',').any { token ->
            val trimmed = token.trim()
            trimmed.isNotEmpty() && !trimmed.equals("identity", ignoreCase = true)
        }
    }

private fun resolveCharset(
    bodyContentType: MediaType?,
    headerContentType: String?,
): Charset {
    return try {
        bodyContentType?.charset(null)
            ?: headerContentType?.toMediaTypeOrNull()?.charset(null)
            ?: Charsets.UTF_8
    } catch (_: Throwable) {
        Charsets.UTF_8
    }
}

private class NetworkLifecycleToken(
    val instance: PostHogInterface,
    val generation: Long?,
    val config: PostHogConfig?,
    val telemetryOffGenerationAtStart: Long? = null,
    val startSnapshot: RequestReplayStartSnapshot? = null,
    val headersEnabledAtStart: Boolean = false,
    val bodiesEnabledAtStart: Boolean = false,
)

private fun isOwnIngestionRequest(
    url: HttpUrl,
    config: PostHogConfig?,
): Boolean {
    val host = config?.host?.toHttpUrlOrNull() ?: return false
    if (url.scheme != host.scheme || url.host != host.host || url.port != host.port) {
        return false
    }

    val hostPrefix = host.encodedPath.trimEnd('/')
    val path = url.encodedPath
    if (path != hostPrefix && !path.startsWith("$hostPrefix/")) {
        return false
    }
    val relativePath = path.removePrefix(hostPrefix)

    return listOf(config.snapshotEndpoint, "/batch", "/e/", "/i/").any { isAtOrBelow(relativePath, it) }
}

private fun isAtOrBelow(
    path: String,
    listed: String,
): Boolean {
    val base = "/" + listed.trim().trim('/')
    return base != "/" && (path == base || path.startsWith("$base/"))
}

private fun isHeadRequest(
    request: Request,
    response: Response,
): Boolean =
    request.method == "HEAD" ||
        response.request.method == "HEAD" ||
        response.networkResponse?.request?.method == "HEAD"

private fun transferSizeOf(
    request: Request,
    response: Response,
): Long? {
    val network = response.networkResponse
    if (response.cacheResponse != null && (network == null || network.code == HTTP_NOT_MODIFIED)) {
        return 0
    }

    val requestSize = request.body?.contentLength() ?: 0
    val responseSize =
        if (isHeadRequest(request, response)) {
            0
        } else {
            response.body?.contentLength() ?: 0
        }
    if (requestSize < 0 || responseSize < 0) {
        return null
    }

    val total = requestSize + responseSize
    return if (total > 0) total else null
}

private fun hasBodyToRead(
    request: Request,
    response: Response,
    body: ResponseBody,
): Boolean {
    if (isHeadRequest(request, response)) {
        return false
    }
    if (response.code in 100..199 || response.code == HTTP_NO_CONTENT || response.code == HTTP_NOT_MODIFIED) {
        return false
    }
    val bodyLength =
        try {
            body.contentLength()
        } catch (_: Throwable) {
            return true
        }
    if (bodyLength == 0L) {
        return false
    }
    if (bodyLength > 0L) {
        return true
    }
    return response.header("Content-Length")?.trim()?.toLongOrNull() != 0L
}

private const val POSTHOG_DISTINCT_ID_HEADER = "X-POSTHOG-DISTINCT-ID"
private const val POSTHOG_SESSION_ID_HEADER = "X-POSTHOG-SESSION-ID"

private fun addTracingHeadersToRequest(
    request: Request,
    hostnames: List<String>?,
    distinctId: String,
    sessionId: String?,
): Request {
    if (sessionId.isNullOrBlank() && distinctId.isBlank()) {
        return request
    }

    val normalizedHostnames = normalizeTracingHeaderHostnames(hostnames) ?: return request
    if (normalizedHostnames.isEmpty()) {
        return request
    }

    val requestHost = request.url.host.lowercase()
    if (!normalizedHostnames.contains(requestHost)) {
        return request
    }

    val requestBuilder = request.newBuilder()

    if (!sessionId.isNullOrBlank()) {
        requestBuilder.header(POSTHOG_SESSION_ID_HEADER, sessionId)
    }

    if (distinctId.isNotBlank()) {
        requestBuilder.header(POSTHOG_DISTINCT_ID_HEADER, distinctId)
    }

    return requestBuilder.build()
}

private fun normalizeTracingHeaderHostnames(hostnames: List<String>?): Set<String>? {
    return hostnames
        ?.asSequence()
        ?.map { it.trim().lowercase() }
        ?.filter { it.isNotEmpty() }
        ?.toSet()
}
