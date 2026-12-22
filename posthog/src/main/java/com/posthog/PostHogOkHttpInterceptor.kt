package com.posthog

import com.posthog.internal.PostHogNetworkTimingResponseBody
import com.posthog.internal.replay.RRPluginEvent
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.IOException
import java.net.HttpURLConnection.HTTP_NOT_MODIFIED
import java.net.HttpURLConnection.HTTP_NO_CONTENT

/**
 * Interceptor that captures network telemetry for session replay and, when
 * [PostHogConfig.tracingHeaders] is configured, injects PostHog tracing headers into matching
 * OkHttp requests.
 *
 * Install this interceptor on each [okhttp3.OkHttpClient] whose requests should be captured or
 * annotated with tracing headers.
 *
 * Recorded requests exclude the SDK's own ingestion requests and WebSocket upgrades. The recorded
 * URL has no user name or password. Recorded duration ends when the response body is fully read or
 * closed (or at the response headers when there is no body to read), so a body that is never read
 * or closed is not recorded.
 *
 * @param captureNetworkTelemetry Whether to capture network timing telemetry for session replay.
 * @param postHog Optional SDK instance to use; when omitted, the global [PostHog] singleton is used.
 */
public class PostHogOkHttpInterceptor(
    private var captureNetworkTelemetry: Boolean = true,
    private val postHog: PostHogInterface? = null,
) : Interceptor {
    @JvmOverloads
    public constructor(captureNetworkTelemetry: Boolean = true) : this(captureNetworkTelemetry, null)

    private val currentPostHog: PostHogInterface
        get() = postHog ?: PostHog

    private fun isNetworkCaptureEnabled(config: PostHogConfig?): Boolean {
        val remoteConfig = config?.remoteConfigHolder ?: return true
        // if remote config hasn't loaded yet, default to true (don't block locally enabled capture)
        return remoteConfig.isCaptureNetworkTimingEnabled()
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val lifecycleToken = captureLifecycleToken()
        val request = addPostHogTracingHeaders(chain.request())

        if (!shouldRecord(request, lifecycleToken)) {
            return chain.proceed(request)
        }

        val start = currentTimeMillis(lifecycleToken.config)
        val response =
            try {
                chain.proceed(request)
            } catch (e: IOException) {
                recordNetworkEvent(request, null, start, lifecycleToken)
                throw e
            } catch (e: RuntimeException) {
                recordNetworkEvent(request, null, start, lifecycleToken)
                throw e
            }

        if (!canRecordSafely(lifecycleToken)) {
            return response
        }

        val body = response.body
        if (body == null || !hasBodyToRead(request, response, body)) {
            recordNetworkEvent(request, response, start, lifecycleToken)
            return response
        }

        return try {
            val wrappedBody =
                PostHogNetworkTimingResponseBody(body) { incomplete ->
                    recordNetworkEvent(request, response, start, lifecycleToken, incomplete = incomplete)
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

    private fun resolvePostHogInstance(): PostHogInterface {
        val client = currentPostHog
        return if (client === PostHog) PostHog.sharedInstance() else client
    }

    private fun captureLifecycleToken(): NetworkLifecycleToken {
        val instance = resolvePostHogInstance()
        val config = instance.getConfig<PostHogConfig>()
        val generation = config?.networkLifecycleGeneration?.get()
        return NetworkLifecycleToken(instance, generation, config)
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
        } catch (e: Throwable) {
            null
        } ?: System.currentTimeMillis()
    }

    private fun canRecord(lifecycleToken: NetworkLifecycleToken): Boolean {
        return isLifecycleCurrent(lifecycleToken) &&
            captureNetworkTelemetry &&
            !lifecycleToken.instance.isOptOut() &&
            isNetworkCaptureEnabled(lifecycleToken.config) &&
            lifecycleToken.instance.isSessionReplayActive()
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

    private fun shouldRecord(
        request: Request,
        lifecycleToken: NetworkLifecycleToken,
    ): Boolean {
        return try {
            isLifecycleCurrent(lifecycleToken) &&
                captureNetworkTelemetry &&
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
        incomplete: Boolean = false,
    ) {
        try {
            if (!canRecord(lifecycleToken)) {
                return
            }
            captureNetworkEvent(request, response, start, currentTimeMillis(lifecycleToken.config), lifecycleToken, incomplete)
        } catch (e: Throwable) {
            runCatching {
                if (isLifecycleCurrent(lifecycleToken)) {
                    lifecycleToken.config?.logger?.log("Failed to record a network request: $e")
                }
            }
        }
    }

    private fun captureNetworkEvent(
        request: Request,
        response: Response?,
        start: Long,
        end: Long,
        lifecycleToken: NetworkLifecycleToken,
        incomplete: Boolean = false,
    ) {
        // do not capture network events if lifecycle changed, opted out, locally or remotely disabled, or replay is disabled
        if (!canRecord(lifecycleToken)) {
            return
        }
        val url = request.url.newBuilder().username("").password("").build().toString()
        val method = request.method
        val eventTimestamp = maxOf(start, end)
        val duration = eventTimestamp - start

        val requestMap = mutableMapOf<String, Any>()

        if (response != null) {
            requestMap["responseStatus"] = response.code
            if (!incomplete) {
                transferSizeOf(request, response)?.let {
                    requestMap["transferSize"] = it
                }
            }
        }

        requestMap.putAll(
            mapOf(
                "name" to url,
                "method" to method,
                "timestamp" to start,
                "duration" to duration,
                "initiatorType" to "fetch",
                "entryType" to "resource",
            ),
        )
        val requests = listOf(requestMap)
        val payload = mapOf<String, Any>("requests" to requests)

        val events = listOf(RRPluginEvent("rrweb/network@1", payload, eventTimestamp))

        if (!canRecord(lifecycleToken)) {
            return
        }

        // Sent with the replay's pending touches, in order, when the client's replay handler takes them.
        val batched = (lifecycleToken.instance as? PostHog)?.captureReplayEvents(events) == true
        if (!batched) {
            lifecycleToken.instance.capture(
                PostHogEventName.SNAPSHOT.event,
                properties =
                    mapOf(
                        "\$snapshot_data" to events,
                        "\$snapshot_source" to "mobile",
                    ),
            )
        }
    }
}

private class NetworkLifecycleToken(
    val instance: PostHogInterface,
    val generation: Long?,
    val config: PostHogConfig?,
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

private fun transferSizeOf(
    request: Request,
    response: Response,
): Long? {
    val network = response.networkResponse
    if (response.cacheResponse != null && (network == null || network.code == HTTP_NOT_MODIFIED)) {
        return 0
    }

    val requestSize = request.body?.contentLength() ?: 0
    val responseSize = if (request.method == "HEAD") 0 else response.body?.contentLength() ?: 0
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
    if (request.method == "HEAD") {
        return false
    }
    if (response.code in 100..199 || response.code == HTTP_NO_CONTENT || response.code == HTTP_NOT_MODIFIED) {
        return false
    }
    return try {
        body.contentLength() != 0L
    } catch (_: Throwable) {
        true
    }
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
