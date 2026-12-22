package com.posthog.internal

import okhttp3.MediaType
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal class PostHogNetworkTimingResponseBody(
    private val delegate: ResponseBody,
    onFinish: (incomplete: Boolean) -> Unit,
) : ResponseBody() {
    private val recorded = AtomicBoolean(false)
    private val totalBytesRead = AtomicLong(0L)
    private val expectedLength: Long =
        try {
            delegate.contentLength()
        } catch (_: Throwable) {
            -1L
        }

    @Volatile
    private var onFinish: ((incomplete: Boolean) -> Unit)? = onFinish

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
                    if (bytesRead == -1L) {
                        finish(incomplete = expectedLength > 0L && totalBytesRead.get() < expectedLength)
                    } else if (expectedLength > 0L && bytesRead > 0L && totalBytesRead.addAndGet(bytesRead) >= expectedLength) {
                        finish(incomplete = false)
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
        val callback = onFinish
        onFinish = null
        try {
            callback?.invoke(incomplete)
        } catch (_: Throwable) {
            // Never let telemetry recording break host-app reads or closes.
        }
    }
}
