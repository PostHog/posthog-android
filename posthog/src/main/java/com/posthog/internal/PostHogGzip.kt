package com.posthog.internal

import com.posthog.PostHogInternal
import okio.Buffer
import okio.GzipSink
import okio.buffer

/**
 * Gzips [bytes] with okio's [GzipSink], the same compressor [GzipRequestInterceptor] uses for request bodies.
 * Lets the React Native plugin compress posthog-react-native's capture requests with the SDK's code.
 */
@PostHogInternal
public fun gzip(bytes: ByteArray): ByteArray {
    val buffer = Buffer()
    GzipSink(buffer).buffer().use { it.write(bytes) }
    return buffer.readByteArray()
}
