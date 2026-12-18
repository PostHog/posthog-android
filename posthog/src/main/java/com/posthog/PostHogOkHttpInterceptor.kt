package com.posthog

import com.posthog.internal.replay.RRPluginEvent
import com.posthog.internal.replay.capture
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.HttpURLConnection.HTTP_NOT_MODIFIED

/**
 * Interceptor that captures network telemetry for session replay and, when
 * [PostHogConfig.tracingHeaders] is configured, injects PostHog tracing headers into matching
 * OkHttp requests.
 *
 * Install this interceptor on each [okhttp3.OkHttpClient] whose requests should be captured or
 * annotated with tracing headers.
 *
 * Recorded requests exclude the SDK's own ingestion requests and WebSocket upgrades. The recorded
 * URL has no user name or password.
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

    private val isSessionReplayActive: Boolean
        get() = postHog?.isSessionReplayActive() ?: PostHog.isSessionReplayActive()

    private val isNetworkCaptureEnabled: Boolean
        get() {
            val config = currentPostHog.getConfig<PostHogConfig>() ?: return true
            val remoteConfig = config.remoteConfigHolder
            // if remote config hasn't loaded yet, default to true (don't block locally enabled capture)
            return remoteConfig?.isCaptureNetworkTimingEnabled() ?: true
        }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = addPostHogTracingHeaders(chain.request())

        val config = currentPostHog.getConfig<PostHogConfig>()
        if (!shouldRecord(request, config)) {
            return chain.proceed(request)
        }

        val start = currentTimeMillis(config)
        val response =
            try {
                chain.proceed(request)
            } catch (e: IOException) {
                recordNetworkEvent(request, null, start, config)
                throw e
            } catch (e: RuntimeException) {
                recordNetworkEvent(request, null, start, config)
                throw e
            }

        recordNetworkEvent(request, response, start, config)

        return response
    }

    private fun currentTimeMillis(config: PostHogConfig?): Long {
        return try {
            config?.dateProvider?.currentTimeMillis()
        } catch (e: Throwable) {
            null
        } ?: System.currentTimeMillis()
    }

    private fun shouldRecord(
        request: Request,
        config: PostHogConfig?,
    ): Boolean {
        return try {
            captureNetworkTelemetry &&
                !currentPostHog.isOptOut() &&
                !request.header("Upgrade").equals("websocket", ignoreCase = true) &&
                !isOwnIngestionRequest(request.url, config)
        } catch (e: Throwable) {
            config?.logger?.log("Failed to decide whether to record a network request: $e")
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
        config: PostHogConfig?,
    ) {
        try {
            captureNetworkEvent(request, response, start, currentTimeMillis(config))
        } catch (e: Throwable) {
            config?.logger?.log("Failed to record a network request: $e")
        }
    }

    private fun captureNetworkEvent(
        request: Request,
        response: Response?,
        start: Long,
        end: Long,
    ) {
        // do not capture network events if locally or remotely disabled, or if session replay is disabled
        if (!captureNetworkTelemetry || !isNetworkCaptureEnabled || !isSessionReplayActive) {
            return
        }
        val url = request.url.newBuilder().username("").password("").build().toString()
        val method = request.method

        val requestMap = mutableMapOf<String, Any>()

        if (response != null) {
            requestMap["responseStatus"] = response.code
            transferSizeOf(request, response)?.let {
                requestMap["transferSize"] = it
            }
        }

        requestMap.putAll(
            mapOf(
                "name" to url,
                "method" to method,
                "timestamp" to start,
                "duration" to (end - start),
                "initiatorType" to "fetch",
                "entryType" to "resource",
            ),
        )
        val requests = listOf(requestMap)
        val payload = mapOf<String, Any>("requests" to requests)

        val events = listOf(RRPluginEvent("rrweb/network@1", payload, end))

        // Sent with the replay's pending touches, in order, when the client's replay handler takes them.
        val batched =
            when (val client = postHog) {
                // PostHog itself (the companion) is the shared instance, as the default is.
                null, PostHog -> PostHog.captureReplayEvents(events)
                is PostHog -> client.captureReplayEvents(events)
                else -> false
            }
        if (!batched) {
            // its not guaranteed that the posthog instance is set
            events.capture(postHog)
        }
    }
}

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
