package com.posthog.internal

import com.posthog.PostHogInternal
import okio.Buffer
import okio.BufferedSink
import okio.GzipSink
import okio.buffer

/**
 * Gzips what [write] writes into [sink], then closes [sink]. The SDK's one gzip implementation:
 * [GzipRequestInterceptor] compresses request bodies with it, and the React Native plugin through [gzip] for bytes.
 */
@PostHogInternal
public fun gzip(
    sink: BufferedSink,
    write: (BufferedSink) -> Unit,
) {
    GzipSink(sink).buffer().use(write)
}

/**
 * Gzips [bytes] the way [GzipRequestInterceptor] gzips request bodies.
 * Lets the React Native plugin compress posthog-react-native's capture requests with the SDK's code.
 */
@PostHogInternal
public fun gzip(bytes: ByteArray): ByteArray {
    val buffer = Buffer()
    gzip(buffer) { it.write(bytes) }
    return buffer.readByteArray()
}
