package com.posthog

/**
 * A network request captured for session replay, passed to [PostHogMaskCapturedNetworkRequest]
 * after mandatory privacy cleaning has been applied.
 *
 * Callers may mutate properties in place or return a new [PostHogCapturedNetworkRequest] instance
 * from [PostHogMaskCapturedNetworkRequest.mask].
 *
 * [toString] summarizes request metadata, header counts, and body lengths without printing header
 * or body contents.
 *
 * @property url Recorded request URL with any embedded user credentials and `#fragment` already
 *   removed.
 * @property method HTTP request method (for example, `"GET"` or `"POST"`).
 * @property statusCode HTTP response status code, or `null` when no response was received.
 * @property requestHeaders Captured request headers with lowercase names and sensitive values
 *   replaced by `"redacted"`, or `null` when header capture is disabled or unavailable.
 * @property responseHeaders Captured response headers with lowercase names and sensitive values
 *   replaced by `"redacted"`, or `null` when header capture is disabled or no response was received.
 * @property requestBody Captured request body string (or a size/deny-list placeholder), or `null`
 *   when body capture is disabled, absent, or ineligible.
 * @property responseBody Captured response body string (or a size/deny-list placeholder), or
 *   `null` when body capture is disabled, absent, incomplete, or ineligible.
 * @property timestamp Request start timestamp in epoch milliseconds.
 * @property duration Request duration in milliseconds.
 * @property transferSize Combined request and response byte length (`0` for cache hits), or `null`
 *   when unknown or incomplete.
 */
public class PostHogCapturedNetworkRequest
    @JvmOverloads
    public constructor(
        public var url: String,
        public var method: String,
        public var statusCode: Int? = null,
        public var requestHeaders: MutableMap<String, String>? = null,
        public var responseHeaders: MutableMap<String, String>? = null,
        public var requestBody: String? = null,
        public var responseBody: String? = null,
        public var timestamp: Long = 0L,
        public var duration: Long = 0L,
        public var transferSize: Long? = null,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is PostHogCapturedNetworkRequest) return false
            return url == other.url &&
                method == other.method &&
                statusCode == other.statusCode &&
                requestHeaders == other.requestHeaders &&
                responseHeaders == other.responseHeaders &&
                requestBody == other.requestBody &&
                responseBody == other.responseBody &&
                timestamp == other.timestamp &&
                duration == other.duration &&
                transferSize == other.transferSize
        }

        // Avoid Long.hashCode(long), which is unavailable on Android API 23.
        override fun hashCode(): Int {
            var result = url.hashCode()
            result = 31 * result + method.hashCode()
            result = 31 * result + (statusCode ?: 0)
            result = 31 * result + (requestHeaders?.hashCode() ?: 0)
            result = 31 * result + (responseHeaders?.hashCode() ?: 0)
            result = 31 * result + (requestBody?.hashCode() ?: 0)
            result = 31 * result + (responseBody?.hashCode() ?: 0)
            result = 31 * result + (timestamp xor (timestamp ushr 32)).toInt()
            result = 31 * result + (duration xor (duration ushr 32)).toInt()
            result = 31 * result + (transferSize?.let { (it xor (it ushr 32)).toInt() } ?: 0)
            return result
        }

        override fun toString(): String =
            "PostHogCapturedNetworkRequest(" +
                "url=$url, " +
                "method=$method, " +
                "statusCode=$statusCode, " +
                "requestHeadersCount=${requestHeaders?.size}, " +
                "responseHeadersCount=${responseHeaders?.size}, " +
                "requestBodyLength=${requestBody?.length}, " +
                "responseBodyLength=${responseBody?.length}, " +
                "timestamp=$timestamp, " +
                "duration=$duration, " +
                "transferSize=$transferSize)"
    }
