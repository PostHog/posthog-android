package com.posthog

/**
 * Callback invoked to inspect, redact, or drop a captured network request before it is recorded
 * for session replay.
 *
 * [mask] runs sequentially on a background SDK thread (not the main thread or the HTTP caller
 * thread). Implementations must be thread-safe when accessing shared application state.
 *
 * Mandatory privacy cleaning — own-ingestion filtering, URL credential and `#fragment` removal,
 * sensitive header redaction, body eligibility checks, host deny-list replacement, and body size
 * limits — runs before [mask] and is not reapplied to the returned [PostHogCapturedNetworkRequest].
 * Supplying this callback replaces the default body scrubber.
 *
 * Return the same (optionally mutated) or a new [PostHogCapturedNetworkRequest] instance to record
 * it, or `null` to drop the network record. If [mask] throws, the record is dropped without
 * affecting the application's HTTP call and a diagnostic message is logged at most once per
 * interceptor.
 */
public fun interface PostHogMaskCapturedNetworkRequest {
    /**
     * Masks or filters [request] before it is recorded for session replay.
     *
     * @param request Captured network request after mandatory privacy cleaning.
     * @return The request to record, or `null` to drop it.
     */
    public fun mask(request: PostHogCapturedNetworkRequest): PostHogCapturedNetworkRequest?
}
