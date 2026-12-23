package com.posthog.internal

import com.posthog.internal.replay.BODY_TOO_LARGE_MARKER
import com.posthog.internal.replay.MAX_NETWORK_BODY_SIZE_BYTES
import com.posthog.internal.replay.RawBodyCaptureResult
import com.posthog.internal.replay.decodeBodyBytesStrictly
import okhttp3.MediaType
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import java.nio.charset.Charset
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private fun copyBufferChunk(
    source: Buffer,
    target: Buffer,
    offset: Long,
    byteCount: Long,
) {
    source.copyTo(target, offset, byteCount)
}

internal class BoundedResponseBodyCapture(
    private val maxBytes: Int = MAX_NETWORK_BODY_SIZE_BYTES,
    private val charset: Charset = Charsets.UTF_8,
    private val overflowMarker: String = BODY_TOO_LARGE_MARKER,
    private val shouldContinueCopying: () -> Boolean = { true },
    private val copyChunk: (source: Buffer, target: Buffer, offset: Long, byteCount: Long) -> Unit = ::copyBufferChunk,
) {
    private val lock = Any()
    private var buffer: Buffer? = Buffer()
    private var capturedBytes: Long = 0L
    private var overflowed = false
    private var aborted = false
    private var failed = false
    private var consumed = false

    internal val bufferedByteCount: Long
        get() = synchronized(lock) { buffer?.size ?: 0L }

    internal val isOverflowed: Boolean
        get() = synchronized(lock) { overflowed }

    internal val isAborted: Boolean
        get() = synchronized(lock) { aborted }

    internal fun onBytesRead(
        sink: Buffer,
        bytesRead: Long,
    ) {
        if (bytesRead <= 0L) {
            return
        }
        synchronized(lock) {
            if (consumed || failed || aborted || overflowed) {
                return
            }
            val keepCopying =
                try {
                    shouldContinueCopying()
                } catch (_: Throwable) {
                    false
                }
            if (!keepCopying) {
                aborted = true
                val current = buffer
                buffer = null
                runCatching { current?.clear() }
                return
            }
            try {
                if (bytesRead > maxBytes.toLong() - capturedBytes) {
                    overflowed = true
                    val current = buffer
                    buffer = null
                    runCatching { current?.clear() }
                    return
                }
                val target = buffer ?: return
                copyChunk(sink, target, sink.size - bytesRead, bytesRead)
                capturedBytes += bytesRead
            } catch (_: Throwable) {
                failed = true
                val current = buffer
                buffer = null
                runCatching { current?.clear() }
            }
        }
    }

    internal fun consumeRawBytes(incomplete: Boolean): RawBodyCaptureResult {
        synchronized(lock) {
            val current = buffer
            buffer = null
            if (consumed) {
                runCatching { current?.clear() }
                return RawBodyCaptureResult.EmptyOrAborted
            }
            consumed = true
            if (incomplete || failed || aborted) {
                runCatching { current?.clear() }
                return RawBodyCaptureResult.EmptyOrAborted
            }
            if (overflowed) {
                runCatching { current?.clear() }
                return RawBodyCaptureResult.Overflowed
            }
            val bytes =
                try {
                    current?.readByteArray()
                } catch (_: Throwable) {
                    runCatching { current?.clear() }
                    null
                }
            return if (bytes == null || bytes.isEmpty()) {
                RawBodyCaptureResult.EmptyOrAborted
            } else {
                RawBodyCaptureResult.Bytes(bytes)
            }
        }
    }

    internal fun decodeRawResult(raw: RawBodyCaptureResult): String? {
        return when (raw) {
            is RawBodyCaptureResult.Overflowed -> overflowMarker
            is RawBodyCaptureResult.Bytes -> decodeBodyBytesStrictly(raw.bytes, charset)
            is RawBodyCaptureResult.EmptyOrAborted -> null
        }
    }

    internal fun consume(incomplete: Boolean): String? {
        return decodeRawResult(consumeRawBytes(incomplete))
    }
}

internal class PostHogNetworkTimingResponseBody(
    private val delegate: ResponseBody,
    private val bodyCapture: BoundedResponseBodyCapture? = null,
    trustContentLengthForCompletion: Boolean,
    onFinishRaw: (incomplete: Boolean, capturedBody: RawBodyCaptureResult) -> Unit,
) : ResponseBody() {
    internal constructor(
        delegate: ResponseBody,
        bodyCapture: BoundedResponseBodyCapture?,
        onFinish: (incomplete: Boolean, capturedBody: String?) -> Unit,
    ) : this(
        delegate = delegate,
        bodyCapture = bodyCapture,
        trustContentLengthForCompletion = true,
        onFinishRaw = { incomplete, raw ->
            val decoded =
                if (bodyCapture != null) {
                    bodyCapture.decodeRawResult(raw)
                } else {
                    when (raw) {
                        is RawBodyCaptureResult.Overflowed -> BODY_TOO_LARGE_MARKER
                        is RawBodyCaptureResult.Bytes -> decodeBodyBytesStrictly(raw.bytes)
                        is RawBodyCaptureResult.EmptyOrAborted -> null
                    }
                }
            onFinish(incomplete, decoded)
        },
    )

    internal constructor(
        delegate: ResponseBody,
        onFinish: (incomplete: Boolean) -> Unit,
    ) : this(
        delegate = delegate,
        bodyCapture = null,
        trustContentLengthForCompletion = true,
        onFinishRaw = { incomplete, _ -> onFinish(incomplete) },
    )

    private val recorded = AtomicBoolean(false)
    private val totalBytesRead = AtomicLong(0L)
    private val expectedLength: Long =
        try {
            delegate.contentLength()
        } catch (_: Throwable) {
            -1L
        }

    @Volatile
    private var expectedLengthTrusted: Boolean = trustContentLengthForCompletion && expectedLength > 0L

    @Volatile
    private var onFinishRaw: ((incomplete: Boolean, capturedBody: RawBodyCaptureResult) -> Unit)? = onFinishRaw

    private val sourceLazy: Lazy<BufferedSource> =
        lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
            val delegateSource =
                try {
                    delegate.source()
                } catch (e: Throwable) {
                    finish(incomplete = true)
                    throw e
                }
            object : ForwardingSource(delegateSource) {
                override fun read(
                    sink: Buffer,
                    byteCount: Long,
                ): Long {
                    val bytesRead =
                        try {
                            super.read(sink, byteCount)
                        } catch (e: Throwable) {
                            finish(incomplete = true)
                            throw e
                        }
                    if (bytesRead > 0L) {
                        bodyCapture?.onBytesRead(sink, bytesRead)
                    }
                    if (bytesRead == -1L) {
                        finish(incomplete = expectedLengthTrusted && totalBytesRead.get() < expectedLength)
                    } else if (bytesRead > 0L && expectedLengthTrusted) {
                        val total = totalBytesRead.addAndGet(bytesRead)
                        if (total == expectedLength) {
                            finish(incomplete = false)
                        } else if (total > expectedLength) {
                            expectedLengthTrusted = false
                        }
                    }
                    return bytesRead
                }

                override fun close() {
                    try {
                        super.close()
                    } finally {
                        finish(incomplete = true)
                    }
                }
            }.buffer()
        }

    override fun contentType(): MediaType? = delegate.contentType()

    override fun contentLength(): Long = delegate.contentLength()

    override fun source(): BufferedSource = sourceLazy.value

    override fun close() {
        try {
            if (sourceLazy.isInitialized()) {
                super.close()
            }
        } finally {
            try {
                delegate.close()
            } finally {
                finish(incomplete = true)
            }
        }
    }

    private fun finish(incomplete: Boolean) {
        if (!recorded.compareAndSet(false, true)) {
            return
        }
        val capturedBody =
            try {
                bodyCapture?.consumeRawBytes(incomplete) ?: RawBodyCaptureResult.EmptyOrAborted
            } catch (_: Throwable) {
                RawBodyCaptureResult.EmptyOrAborted
            }
        val callback = onFinishRaw
        onFinishRaw = null
        try {
            callback?.invoke(incomplete, capturedBody)
        } catch (_: Throwable) {
            // Never let telemetry recording break host-app reads or closes.
        }
    }
}
