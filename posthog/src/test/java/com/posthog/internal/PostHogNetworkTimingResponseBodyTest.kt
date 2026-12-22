package com.posthog.internal

import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class PostHogNetworkTimingResponseBodyTest {
    @Test
    fun `bytes are unchanged compared to the plain body`() {
        val payload = ByteArray(20_000) { (it % 256).toByte() }
        val mediaType = "application/octet-stream".toMediaType()
        val plain = payload.toResponseBody(mediaType)
        val events = mutableListOf<Boolean>()
        val wrapped = PostHogNetworkTimingResponseBody(payload.toResponseBody(mediaType)) { events.add(it) }

        val expectedBytes = plain.use { it.bytes() }
        val actualBytes = wrapped.use { it.bytes() }

        assertContentEquals(expectedBytes, actualBytes)
        assertEquals(listOf(false), events)
    }

    @Test
    fun `delegates contentType and contentLength`() {
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val body =
            PostHogNetworkTimingResponseBody("{\"ok\":true}".toResponseBody(mediaType)) {}
        try {
            assertEquals(mediaType, body.contentType())
            assertEquals(11L, body.contentLength())
        } finally {
            body.close()
        }

        val unknownLengthBody =
            object : ResponseBody() {
                override fun contentType(): MediaType? = null

                override fun contentLength(): Long = -1L

                override fun source(): BufferedSource = Buffer().writeUtf8("chunk")
            }
        val wrappedUnknown = PostHogNetworkTimingResponseBody(unknownLengthBody) {}
        try {
            assertNull(wrappedUnknown.contentType())
            assertEquals(-1L, wrappedUnknown.contentLength())
        } finally {
            wrappedUnknown.close()
        }
    }

    @Test
    fun `records once when the body is exhausted and closed`() {
        val events = mutableListOf<Boolean>()
        val wrapped = PostHogNetworkTimingResponseBody("hello world".toResponseBody()) { events.add(it) }

        val content = wrapped.source().readUtf8()
        assertEquals("hello world", content)
        assertEquals(listOf(false), events)

        wrapped.close()
        assertEquals(listOf(false), events)
    }

    @Test
    fun `does not record on a partial read until close`() {
        val events = mutableListOf<Boolean>()
        // Exceeds Okio's 8 KB internal buffer read so a 5-byte read stays incomplete.
        val wrapped = PostHogNetworkTimingResponseBody("a".repeat(20_000).toResponseBody()) { events.add(it) }

        val partial = Buffer()
        val read = wrapped.source().read(partial, 5L)
        assertEquals(5L, read)
        assertEquals("aaaaa", partial.readUtf8())
        assertTrue(events.isEmpty())

        wrapped.close()
        assertEquals(listOf(true), events)
    }

    @Test
    fun `records as complete when bytes read reach contentLength without waiting for EOF or close`() {
        val events = mutableListOf<Boolean>()
        var readCalls = 0
        val delegate =
            object : ResponseBody() {
                private val inner =
                    object : Source {
                        override fun read(
                            sink: Buffer,
                            byteCount: Long,
                        ): Long {
                            readCalls++
                            check(readCalls == 1) { "unexpected read after reaching contentLength" }
                            sink.writeUtf8("hello")
                            return 5L
                        }

                        override fun timeout(): Timeout = Timeout.NONE

                        override fun close() = Unit
                    }.buffer()

                override fun contentType(): MediaType? = null

                override fun contentLength(): Long = 5L

                override fun source(): BufferedSource = inner
            }
        val wrapped = PostHogNetworkTimingResponseBody(delegate) { events.add(it) }

        assertEquals("hello", wrapped.source().readUtf8(5L))
        assertEquals(1, readCalls)
        assertEquals(listOf(false), events)

        wrapped.close()
        assertEquals(listOf(false), events)
    }

    @Test
    fun `does not finish early when contentLength is unknown or zero`() {
        listOf(-1L, 0L).forEach { length ->
            val events = mutableListOf<Boolean>()
            val delegate =
                object : ResponseBody() {
                    private val inner =
                        object : Source {
                            private var sent = false

                            override fun read(
                                sink: Buffer,
                                byteCount: Long,
                            ): Long {
                                if (sent) {
                                    return -1L
                                }
                                sent = true
                                sink.writeUtf8("hello")
                                return 5L
                            }

                            override fun timeout(): Timeout = Timeout.NONE

                            override fun close() = Unit
                        }.buffer()

                    override fun contentType(): MediaType? = null

                    override fun contentLength(): Long = length

                    override fun source(): BufferedSource = inner
                }
            val wrapped = PostHogNetworkTimingResponseBody(delegate) { events.add(it) }

            assertEquals("hello", wrapped.source().readUtf8(5L))
            assertTrue(events.isEmpty(), "contentLength=$length should not finish before EOF or close")

            wrapped.close()
            assertEquals(listOf(true), events, "contentLength=$length closed before EOF")
        }
    }

    @Test
    fun `records as incomplete on EOF before contentLength`() {
        val events = mutableListOf<Boolean>()
        val delegate =
            object : ResponseBody() {
                private val inner =
                    object : Source {
                        private var sent = false

                        override fun read(
                            sink: Buffer,
                            byteCount: Long,
                        ): Long {
                            if (sent) {
                                return -1L
                            }
                            sent = true
                            sink.write(ByteArray(500))
                            return 500L
                        }

                        override fun timeout(): Timeout = Timeout.NONE

                        override fun close() = Unit
                    }.buffer()

                override fun contentType(): MediaType? = null

                override fun contentLength(): Long = 1_000L

                override fun source(): BufferedSource = inner
            }
        val wrapped = PostHogNetworkTimingResponseBody(delegate) { events.add(it) }

        assertEquals(500, wrapped.source().readByteArray().size)
        assertEquals(listOf(true), events)

        wrapped.close()
        assertEquals(listOf(true), events)
    }

    @Test
    fun `records once when closed early without reading`() {
        val events = mutableListOf<Boolean>()
        val wrapped = PostHogNetworkTimingResponseBody("hello world".toResponseBody()) { events.add(it) }

        wrapped.close()

        assertEquals(listOf(true), events)
    }

    @Test
    fun `records once when closed twice`() {
        val events = mutableListOf<Boolean>()
        val wrapped = PostHogNetworkTimingResponseBody("hello world".toResponseBody()) { events.add(it) }

        wrapped.close()
        wrapped.close()

        assertEquals(listOf(true), events)
    }

    @Test
    fun `records once when source is closed directly`() {
        val events = mutableListOf<Boolean>()
        val wrapped = PostHogNetworkTimingResponseBody("hello world".toResponseBody()) { events.add(it) }

        wrapped.source().close()
        wrapped.close()

        assertEquals(listOf(true), events)
    }

    @Test
    fun `records once when read is attempted after close`() {
        val events = mutableListOf<Boolean>()
        val wrapped = PostHogNetworkTimingResponseBody("hello world".toResponseBody()) { events.add(it) }

        wrapped.source().close()
        assertFailsWith<IllegalStateException> {
            wrapped.source().read(Buffer(), 4L)
        }

        assertEquals(listOf(true), events)
    }

    @Test
    fun `records once when body is closed without touching source and read is attempted after`() {
        val events = mutableListOf<Boolean>()
        val closed = mutableListOf<Boolean>()
        val delegate =
            object : ResponseBody() {
                private val inner =
                    object : Source {
                        override fun read(
                            sink: Buffer,
                            byteCount: Long,
                        ): Long {
                            check(closed.isEmpty()) { "closed" }
                            return -1L
                        }

                        override fun timeout(): Timeout = Timeout.NONE

                        override fun close() {
                            closed.add(true)
                        }
                    }.buffer()

                override fun contentType(): MediaType? = null

                override fun contentLength(): Long = 10L

                override fun source(): BufferedSource = inner
            }
        val wrapped = PostHogNetworkTimingResponseBody(delegate) { events.add(it) }

        wrapped.close()
        assertEquals(listOf(true), closed)
        assertEquals(listOf(true), events)

        assertFailsWith<IllegalStateException> {
            wrapped.source().read(Buffer(), 4L)
        }
        assertEquals(listOf(true), events)
    }

    @Test
    fun `closing after reading still invokes delegate close override and closes wrapper buffer`() {
        val events = mutableListOf<Boolean>()
        var delegateClosed = 0
        val delegate =
            object : ResponseBody() {
                private val inner = Buffer().writeUtf8("hello world")

                override fun contentType(): MediaType? = null

                override fun contentLength(): Long = 11L

                override fun source(): BufferedSource = inner

                override fun close() {
                    delegateClosed++
                    super.close()
                }
            }
        val wrapped = PostHogNetworkTimingResponseBody(delegate) { events.add(it) }

        val partial = Buffer()
        assertEquals(5L, wrapped.source().read(partial, 5L))
        assertEquals("hello", partial.readUtf8())

        wrapped.close()

        assertEquals(1, delegateClosed)
        assertEquals(listOf(false), events)
        assertFailsWith<IllegalStateException> {
            wrapped.source().read(Buffer(), 1L)
        }
    }

    @Test
    fun `an IOException in read triggers failure callback once and rethrows the same object`() {
        val failure = IOException("connection reset")
        val events = mutableListOf<Boolean>()
        val wrapped = PostHogNetworkTimingResponseBody(throwingBody(failure)) { events.add(it) }

        val thrown = assertFailsWith<IOException> { wrapped.use { it.string() } }

        assertSame(failure, thrown)
        assertEquals(listOf(true), events)
    }

    @Test
    fun `a RuntimeException in read triggers failure callback once and rethrows the same object`() {
        val failure = IllegalStateException("corrupt stream")
        val events = mutableListOf<Boolean>()
        val wrapped = PostHogNetworkTimingResponseBody(throwingBody(failure)) { events.add(it) }

        val thrown = assertFailsWith<IllegalStateException> { wrapped.use { it.string() } }

        assertSame(failure, thrown)
        assertEquals(listOf(true), events)
    }

    @Test
    fun `a throwing source accessor triggers failure callback once and rethrows the same object`() {
        val failure = IllegalStateException("source unavailable")
        val events = mutableListOf<Boolean>()
        val brokenBody =
            object : ResponseBody() {
                override fun contentType(): MediaType? = null

                override fun contentLength(): Long = 10L

                override fun source(): BufferedSource = throw failure

                override fun close() = Unit
            }
        val wrapped = PostHogNetworkTimingResponseBody(brokenBody) { events.add(it) }

        val thrown = assertFailsWith<IllegalStateException> { wrapped.use { it.source() } }

        assertSame(failure, thrown)
        assertEquals(listOf(true), events)
    }

    @Test
    fun `a throwing recorder callback never breaks reading or closing`() {
        val readBody =
            PostHogNetworkTimingResponseBody("payload".toResponseBody()) {
                throw IllegalStateException("recorder boom")
            }
        assertEquals("payload", readBody.use { it.string() })

        val closeBody =
            PostHogNetworkTimingResponseBody("payload".toResponseBody()) {
                throw IllegalStateException("recorder boom")
            }
        closeBody.close()
    }

    @Test
    fun `a throwing recorder callback does not replace a read exception`() {
        val failure = IOException("stream failed")
        val wrapped =
            PostHogNetworkTimingResponseBody(throwingBody(failure)) {
                throw IllegalStateException("recorder boom")
            }

        val thrown = assertFailsWith<IOException> { wrapped.use { it.string() } }

        assertSame(failure, thrown)
    }

    private fun throwingBody(failure: Throwable): ResponseBody {
        val source =
            object : Source {
                private var sentChunk = false

                override fun read(
                    sink: Buffer,
                    byteCount: Long,
                ): Long {
                    if (!sentChunk) {
                        sentChunk = true
                        sink.writeUtf8("part")
                        return 4L
                    }
                    throw failure
                }

                override fun timeout(): Timeout = Timeout.NONE

                override fun close() = Unit
            }.buffer()

        return object : ResponseBody() {
            override fun contentType(): MediaType? = null

            override fun contentLength(): Long = 100L

            override fun source(): BufferedSource = source
        }
    }
}
