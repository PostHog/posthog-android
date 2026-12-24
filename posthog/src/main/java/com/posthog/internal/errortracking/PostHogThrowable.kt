package com.posthog.internal.errortracking

import com.posthog.PostHogInternal

/**
 * Carries what a capture boundary knows about [cause] into the `$exception` event: how it was
 * captured ([mechanism]) and whether the app handled it. The wrapper itself is never serialized.
 *
 * Not part of the public API; visible only because of the multi-module architecture.
 */
@PostHogInternal
public class PostHogThrowable
    @JvmOverloads
    public constructor(
        throwable: Throwable,
        public val thread: Thread = Thread.currentThread(),
        // Whether the uncaught boundary is expected to terminate the process ($exception_level fatal)
        // or only the crashing thread ($exception_level error). Defaults to fatal: on Android any
        // uncaught exception kills the app; the server SDK supplies a per-thread policy.
        public val isFatal: Boolean = true,
        public val handled: Boolean = false,
        // Canonical capture-boundary category from the sdk-specs exception-event-metadata spec; the
        // concrete hook goes into the event-level $exception_source, not in here.
        public val mechanism: String = "onuncaughtexception",
        // Added to the event's properties, e.g. heap usage at the time of an OutOfMemoryError.
        public val properties: Map<String, Any> = emptyMap(),
    ) : Throwable(throwable) {
        // Nobody reads the wrapper's own stack trace. The constructor that turns it off needs Android API 24.
        override fun fillInStackTrace(): Throwable = this
    }
