package com.posthog.internal

import com.posthog.PostHogInternal
import okio.Buffer
import okio.BufferedSink
import okio.GzipSink
import okio.Sink
import okio.buffer

/**
 * Gzips [bytes] with the same compressor [GzipRequestInterceptor] uses for request bodies.
 * Lets the React Native plugin compress posthog-react-native's capture requests with the SDK's code.
 */
@PostHogInternal
public fun gzip(bytes: ByteArray): ByteArray {
    val buffer = Buffer()
    gzip(buffer) { it.write(bytes) }
    return buffer.readByteArray()
}

/**
 * Streams whatever [write] writes through a gzip compressor into [sink], then closes [sink].
 */
internal fun gzip(
    sink: Sink,
    write: (BufferedSink) -> Unit,
) {
    GzipSink(sink).buffer().use(write)
}
