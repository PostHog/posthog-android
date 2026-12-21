package com.posthog.internal

import okhttp3.MediaType
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import java.util.concurrent.atomic.AtomicBoolean

internal class PostHogNetworkTimingResponseBody(
    private val delegate: ResponseBody,
    onFinish: (failed: Boolean) -> Unit,
) : ResponseBody() {
    private val recorded = AtomicBoolean(false)

    @Volatile
    private var onFinish: ((failed: Boolean) -> Unit)? = onFinish

    private val sourceLazy: Lazy<BufferedSource> =
        lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
            val delegateSource =
                try {
                    delegate.source()
                } catch (e: Throwable) {
                    finish(failed = true)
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
                            finish(failed = true)
                            throw e
                        }
                    if (bytesRead == -1L) {
                        finish(failed = false)
                    }
                    return bytesRead
                }

                override fun close() {
                    try {
                        super.close()
                    } finally {
                        finish(failed = false)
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
                finish(failed = false)
            }
        }
    }

    private fun finish(failed: Boolean) {
        if (!recorded.compareAndSet(false, true)) {
            return
        }
        val callback = onFinish
        onFinish = null
        try {
            callback?.invoke(failed)
        } catch (_: Throwable) {
            // Never let telemetry recording break host-app reads or closes.
        }
    }
}
