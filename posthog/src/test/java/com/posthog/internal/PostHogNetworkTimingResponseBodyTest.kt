package com.posthog.internal

import com.posthog.internal.replay.RawBodyCaptureResult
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
import kotlin.test.assertFalse
import kotlin.test.assertIs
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

    @Test
    fun `captures complete fixed-length body when totalBytesRead reaches contentLength before EOF`() {
        val events = mutableListOf<Pair<Boolean, String?>>()
        var readCalls = 0
        val chunks = listOf("hello ", "world")
        val delegate =
            object : ResponseBody() {
                private val inner =
                    object : Source {
                        override fun read(
                            sink: Buffer,
                            byteCount: Long,
                        ): Long {
                            check(readCalls < chunks.size) { "unexpected read after reaching contentLength" }
                            val chunk = chunks[readCalls++]
                            sink.writeUtf8(chunk)
                            return chunk.length.toLong()
                        }

                        override fun timeout(): Timeout = Timeout.NONE

                        override fun close() = Unit
                    }.buffer()

                override fun contentType(): MediaType? = null

                override fun contentLength(): Long = 11L

                override fun source(): BufferedSource = inner
            }
        val capture = BoundedResponseBodyCapture()
        val wrapped =
            PostHogNetworkTimingResponseBody(delegate, capture) { incomplete, body ->
                events.add(incomplete to body)
            }

        assertEquals("hello world", wrapped.source().readUtf8(11L))
        assertEquals(2, readCalls)
        assertEquals(0L, capture.bufferedByteCount)
        assertEquals(listOf<Pair<Boolean, String?>>(false to "hello world"), events)

        wrapped.close()
        assertEquals(listOf<Pair<Boolean, String?>>(false to "hello world"), events)
    }

    @Test
    fun `captures only newly read bytes for unknown-length multi-chunk body into pre-populated sink`() {
        val directCapture = BoundedResponseBodyCapture()
        val prePopulatedSink = Buffer().writeUtf8("existing-prefix-")

        prePopulatedSink.writeUtf8("part-1-")
        directCapture.onBytesRead(prePopulatedSink, 7L)
        prePopulatedSink.writeUtf8("part-2")
        directCapture.onBytesRead(prePopulatedSink, 6L)

        assertEquals("existing-prefix-part-1-part-2", prePopulatedSink.readUtf8())
        assertEquals("part-1-part-2", directCapture.consume(incomplete = false))
        assertEquals(0L, directCapture.bufferedByteCount)

        val events = mutableListOf<Pair<Boolean, String?>>()
        val capture = BoundedResponseBodyCapture()
        val wrapped =
            PostHogNetworkTimingResponseBody(
                chunkedBody(contentLength = -1L, chunks = listOf("alpha-", "beta-", "gamma")),
                capture,
            ) { incomplete, body ->
                events.add(incomplete to body)
            }

        assertTrue(wrapped.source().request(16L))
        val callerSink = Buffer().writeUtf8("existing-prefix-")
        while (wrapped.source().read(callerSink, 8_192L) != -1L) {
            // Drain remaining bytes into pre-populated caller sink.
        }
        wrapped.close()

        assertEquals("existing-prefix-alpha-beta-gamma", callerSink.readUtf8())
        assertEquals(0L, capture.bufferedByteCount)
        assertEquals(listOf<Pair<Boolean, String?>>(false to "alpha-beta-gamma"), events)
    }

    @Test
    fun `captures exact 1000000-byte body without overflowing`() {
        val payload = ByteArray(1_000_000) { ('a'.code + (it % 26)).toByte() }
        val expectedString = String(payload, Charsets.UTF_8)
        val events = mutableListOf<Pair<Boolean, String?>>()
        val capture = BoundedResponseBodyCapture()
        val wrapped =
            PostHogNetworkTimingResponseBody(payload.toResponseBody(), capture) { incomplete, body ->
                events.add(incomplete to body)
            }

        val actualBytes = wrapped.use { it.bytes() }

        assertContentEquals(payload, actualBytes)
        assertFalse(capture.isOverflowed)
        assertEquals(0L, capture.bufferedByteCount)
        assertEquals(1, events.size)
        assertFalse(events.single().first)
        assertEquals(expectedString, events.single().second)
    }

    @Test
    fun `overflows at 1000001 bytes mid-stream freeing buffer before EOF and emits overflow marker on EOF`() {
        val payload = ByteArray(1_000_001) { ('a'.code + (it % 26)).toByte() }
        var eofReturned = false
        val delegate =
            object : ResponseBody() {
                private val inner =
                    object : Source {
                        private var offset = 0

                        override fun read(
                            sink: Buffer,
                            byteCount: Long,
                        ): Long {
                            val remaining = payload.size - offset
                            if (remaining == 0) {
                                eofReturned = true
                                return -1L
                            }
                            val toWrite = minOf(byteCount, remaining.toLong()).toInt()
                            sink.write(payload, offset, toWrite)
                            offset += toWrite
                            return toWrite.toLong()
                        }

                        override fun timeout(): Timeout = Timeout.NONE

                        override fun close() = Unit
                    }.buffer()

                override fun contentType(): MediaType? = null

                override fun contentLength(): Long = -1L

                override fun source(): BufferedSource = inner
            }
        val events = mutableListOf<Pair<Boolean, String?>>()
        val capture = BoundedResponseBodyCapture()
        val wrapped =
            PostHogNetworkTimingResponseBody(delegate, capture) { incomplete, body ->
                events.add(incomplete to body)
            }

        val callerSink = Buffer()
        while (callerSink.size < 500_000L) {
            val read = wrapped.source().read(callerSink, 500_000L - callerSink.size)
            check(read > 0L)
        }
        assertFalse(capture.isOverflowed)
        assertTrue(capture.bufferedByteCount >= 500_000L)
        assertFalse(eofReturned)
        assertTrue(events.isEmpty())

        while (callerSink.size < 1_000_001L) {
            val read = wrapped.source().read(callerSink, 1_000_001L - callerSink.size)
            check(read > 0L)
        }
        assertFalse(eofReturned)
        assertTrue(events.isEmpty())
        assertTrue(capture.isOverflowed)
        assertEquals(0L, capture.bufferedByteCount)

        assertEquals(-1L, wrapped.source().read(callerSink, 8_192L))
        assertTrue(eofReturned)
        assertEquals(
            listOf<Pair<Boolean, String?>>(false to "[SessionReplay] Body too large to record (> 1000000 bytes)"),
            events,
        )
        assertContentEquals(payload, callerSink.readByteArray())
        wrapped.close()
    }

    @Test
    fun `early close and mid-stream IOException discard partial or overflowed capture and report null body`() {
        val partialEvents = mutableListOf<Pair<Boolean, String?>>()
        val partialCapture = BoundedResponseBodyCapture()
        val partialBody =
            PostHogNetworkTimingResponseBody("a".repeat(20_000).toResponseBody(), partialCapture) { incomplete, body ->
                partialEvents.add(incomplete to body)
            }
        assertEquals(5L, partialBody.source().read(Buffer(), 5L))
        assertTrue(partialCapture.bufferedByteCount > 0L)
        partialBody.close()
        assertEquals(0L, partialCapture.bufferedByteCount)
        assertEquals(listOf<Pair<Boolean, String?>>(true to null), partialEvents)

        val ioFailure = IOException("reset mid-stream")
        val ioEvents = mutableListOf<Pair<Boolean, String?>>()
        val ioCapture = BoundedResponseBodyCapture()
        val ioBody =
            PostHogNetworkTimingResponseBody(throwingBody(ioFailure), ioCapture) { incomplete, body ->
                ioEvents.add(incomplete to body)
            }
        assertSame(ioFailure, assertFailsWith<IOException> { ioBody.use { it.string() } })
        assertEquals(0L, ioCapture.bufferedByteCount)
        assertEquals(listOf<Pair<Boolean, String?>>(true to null), ioEvents)

        val overflowCloseEvents = mutableListOf<Pair<Boolean, String?>>()
        val overflowCloseCapture = BoundedResponseBodyCapture(maxBytes = 100)
        val overflowCloseBody =
            PostHogNetworkTimingResponseBody(
                "b".repeat(20_000).toResponseBody(),
                overflowCloseCapture,
            ) { incomplete, body ->
                overflowCloseEvents.add(incomplete to body)
            }
        assertEquals(200L, overflowCloseBody.source().read(Buffer(), 200L))
        assertTrue(overflowCloseCapture.isOverflowed)
        assertEquals(0L, overflowCloseCapture.bufferedByteCount)
        overflowCloseBody.close()
        assertEquals(listOf<Pair<Boolean, String?>>(true to null), overflowCloseEvents)

        val overflowIoFailure = IOException("reset after overflow")
        val overflowIoEvents = mutableListOf<Pair<Boolean, String?>>()
        val overflowIoCapture = BoundedResponseBodyCapture(maxBytes = 2)
        val overflowIoBody =
            PostHogNetworkTimingResponseBody(throwingBody(overflowIoFailure), overflowIoCapture) { incomplete, body ->
                overflowIoEvents.add(incomplete to body)
            }
        assertSame(overflowIoFailure, assertFailsWith<IOException> { overflowIoBody.use { it.string() } })
        assertTrue(overflowIoCapture.isOverflowed)
        assertEquals(0L, overflowIoCapture.bufferedByteCount)
        assertEquals(listOf<Pair<Boolean, String?>>(true to null), overflowIoEvents)
    }

    @Test
    fun `decodes captured body using configured non-UTF-8 charset`() {
        val text = "caf\u00e9"
        val isoBytes = text.toByteArray(Charsets.ISO_8859_1)
        val mediaType = "text/plain; charset=iso-8859-1".toMediaType()
        val events = mutableListOf<Pair<Boolean, String?>>()
        val capture = BoundedResponseBodyCapture(charset = Charsets.ISO_8859_1)
        val wrapped =
            PostHogNetworkTimingResponseBody(isoBytes.toResponseBody(mediaType), capture) { incomplete, body ->
                events.add(incomplete to body)
            }

        val actualBytes = wrapped.use { it.bytes() }

        assertContentEquals(isoBytes, actualBytes)
        assertEquals(0L, capture.bufferedByteCount)
        assertEquals(listOf<Pair<Boolean, String?>>(false to text), events)
    }

    @Test
    fun `isolates copyChunk RuntimeException and Error without breaking caller reads`() {
        val failures =
            listOf<Throwable>(
                IllegalStateException("copy failed"),
                OutOfMemoryError("simulated capture oom"),
                AssertionError("simulated capture assertion"),
            )

        failures.forEach { failure ->
            var copyCalls = 0
            val capture =
                BoundedResponseBodyCapture(
                    copyChunk = { source, target, offset, byteCount ->
                        copyCalls++
                        if (copyCalls == 1) {
                            source.copyTo(target, offset, byteCount)
                        } else {
                            throw failure
                        }
                    },
                )
            val events = mutableListOf<Pair<Boolean, String?>>()
            val wrapped =
                PostHogNetworkTimingResponseBody(
                    chunkedBody(contentLength = -1L, chunks = listOf("chunk1-", "chunk2-", "chunk3")),
                    capture,
                ) { incomplete, body ->
                    events.add(incomplete to body)
                }

            val callerText = wrapped.use { it.string() }

            assertEquals("chunk1-chunk2-chunk3", callerText)
            assertEquals(2, copyCalls)
            assertEquals(0L, capture.bufferedByteCount)
            assertEquals(listOf<Pair<Boolean, String?>>(false to null), events)
        }
    }

    @Test
    fun `shouldContinueCopying flipping false mid-stream frees partial buffer immediately and stops copying`() {
        var keepCopying = true
        var gateCalls = 0
        var copyCalls = 0
        val capture =
            BoundedResponseBodyCapture(
                shouldContinueCopying = {
                    gateCalls++
                    keepCopying
                },
                copyChunk = { source, target, offset, byteCount ->
                    copyCalls++
                    source.copyTo(target, offset, byteCount)
                },
            )
        val rawEvents = mutableListOf<Pair<Boolean, RawBodyCaptureResult>>()
        val wrapped =
            PostHogNetworkTimingResponseBody(
                delegate = chunkedBody(contentLength = -1L, chunks = listOf("chunk-1-", "chunk-2-", "chunk-3")),
                bodyCapture = capture,
                trustContentLengthForCompletion = true,
            ) { incomplete, raw ->
                rawEvents.add(incomplete to raw)
            }

        val callerSink = Buffer()
        assertEquals(8L, wrapped.source().read(callerSink, 8L))
        assertFalse(capture.isAborted)
        assertEquals(8L, capture.bufferedByteCount)
        assertEquals(1, gateCalls)
        assertEquals(1, copyCalls)
        assertTrue(rawEvents.isEmpty())

        keepCopying = false
        assertEquals(8L, wrapped.source().read(callerSink, 8L))
        assertTrue(capture.isAborted)
        assertEquals(0L, capture.bufferedByteCount)
        assertEquals(2, gateCalls)
        assertEquals(1, copyCalls)
        assertTrue(rawEvents.isEmpty())

        assertEquals(7L, wrapped.source().read(callerSink, 7L))
        assertTrue(capture.isAborted)
        assertEquals(0L, capture.bufferedByteCount)
        assertEquals(2, gateCalls)
        assertEquals(1, copyCalls)
        assertTrue(rawEvents.isEmpty())

        assertEquals(-1L, wrapped.source().read(callerSink, 8_192L))
        assertEquals("chunk-1-chunk-2-chunk-3", callerSink.readUtf8())
        assertEquals(1, rawEvents.size)
        assertFalse(rawEvents.single().first)
        assertSame(RawBodyCaptureResult.EmptyOrAborted, rawEvents.single().second)
        wrapped.close()
    }

    @Test
    fun `shouldContinueCopying throwing aborts capture safely without breaking caller reads`() {
        var calls = 0
        val capture =
            BoundedResponseBodyCapture(
                shouldContinueCopying = {
                    calls++
                    if (calls == 1) {
                        true
                    } else {
                        throw IllegalStateException("lifecycle gate failed")
                    }
                },
            )
        val events = mutableListOf<Pair<Boolean, String?>>()
        val wrapped =
            PostHogNetworkTimingResponseBody(
                chunkedBody(contentLength = -1L, chunks = listOf("part-1-", "part-2")),
                capture,
            ) { incomplete, body ->
                events.add(incomplete to body)
            }

        assertEquals("part-1-part-2", wrapped.use { it.string() })
        assertTrue(capture.isAborted)
        assertEquals(0L, capture.bufferedByteCount)
        assertEquals(listOf<Pair<Boolean, String?>>(false to null), events)
    }

    @Test
    fun `untrusted or exceeded contentLength waits for EOF and captures all decompressed chunks`() {
        val chunk1 = "a".repeat(86)
        val chunk2 = "b".repeat(20)
        val expectedFull = chunk1 + chunk2

        val untrustedCapture = BoundedResponseBodyCapture()
        val untrustedEvents = mutableListOf<Pair<Boolean, RawBodyCaptureResult>>()
        val untrustedWrapped =
            PostHogNetworkTimingResponseBody(
                delegate = chunkedBody(contentLength = 67L, chunks = listOf(chunk1, chunk2)),
                bodyCapture = untrustedCapture,
                trustContentLengthForCompletion = false,
            ) { incomplete, raw ->
                untrustedEvents.add(incomplete to raw)
            }

        val callerSink = Buffer()
        assertEquals(86L, untrustedWrapped.source().read(callerSink, 86L))
        assertTrue(untrustedEvents.isEmpty(), "Must not finish after chunk 1 exceeds compressed Content-Length")
        assertEquals(86L, untrustedCapture.bufferedByteCount)

        assertEquals(20L, untrustedWrapped.source().read(callerSink, 20L))
        assertTrue(untrustedEvents.isEmpty(), "Must wait for EOF when Content-Length is untrusted")

        assertEquals(-1L, untrustedWrapped.source().read(callerSink, 8_192L))
        assertEquals(expectedFull, callerSink.readUtf8())
        assertEquals(1, untrustedEvents.size)
        assertFalse(untrustedEvents.single().first)
        val capturedBytes = assertIs<RawBodyCaptureResult.Bytes>(untrustedEvents.single().second)
        assertEquals(expectedFull, String(capturedBytes.bytes, Charsets.UTF_8))
        untrustedWrapped.close()

        val exactChunk1 = "c".repeat(67)
        val exactEvents = mutableListOf<Pair<Boolean, RawBodyCaptureResult>>()
        val exactWrapped =
            PostHogNetworkTimingResponseBody(
                delegate = chunkedBody(contentLength = 67L, chunks = listOf(exactChunk1, chunk2)),
                bodyCapture = BoundedResponseBodyCapture(),
                trustContentLengthForCompletion = false,
            ) { incomplete, raw ->
                exactEvents.add(incomplete to raw)
            }
        val exactSink = Buffer()
        assertEquals(67L, exactWrapped.source().read(exactSink, 67L))
        assertTrue(exactEvents.isEmpty(), "Untrusted Content-Length must not finish even on exact byte match")
        while (exactWrapped.source().read(exactSink, 8_192L) != -1L) {
            // Drain remaining chunk and EOF.
        }
        assertEquals(1, exactEvents.size)
        assertFalse(exactEvents.single().first)
        val exactBytes = assertIs<RawBodyCaptureResult.Bytes>(exactEvents.single().second)
        assertEquals(exactChunk1 + chunk2, String(exactBytes.bytes, Charsets.UTF_8))
        exactWrapped.close()

        val shorterPayload = "d".repeat(40)
        val shorterEvents = mutableListOf<Pair<Boolean, RawBodyCaptureResult>>()
        val shorterWrapped =
            PostHogNetworkTimingResponseBody(
                delegate = chunkedBody(contentLength = 67L, chunks = listOf(shorterPayload)),
                bodyCapture = BoundedResponseBodyCapture(),
                trustContentLengthForCompletion = false,
            ) { incomplete, raw ->
                shorterEvents.add(incomplete to raw)
            }
        assertEquals(shorterPayload, shorterWrapped.use { it.string() })
        assertEquals(1, shorterEvents.size)
        assertFalse(shorterEvents.single().first)
        val shorterBytes = assertIs<RawBodyCaptureResult.Bytes>(shorterEvents.single().second)
        assertEquals(shorterPayload, String(shorterBytes.bytes, Charsets.UTF_8))

        val exceededEvents = mutableListOf<Pair<Boolean, String?>>()
        val exceededWrapped =
            PostHogNetworkTimingResponseBody(
                chunkedBody(contentLength = 67L, chunks = listOf(chunk1, chunk2)),
                BoundedResponseBodyCapture(),
            ) { incomplete, body ->
                exceededEvents.add(incomplete to body)
            }
        val exceededSink = Buffer()
        assertEquals(86L, exceededWrapped.source().read(exceededSink, 86L))
        assertTrue(exceededEvents.isEmpty(), "Exceeding expectedLength must disable early completion")
        while (exceededWrapped.source().read(exceededSink, 8_192L) != -1L) {
            // Drain chunk 2 and EOF.
        }
        assertEquals(expectedFull, exceededSink.readUtf8())
        assertEquals(listOf<Pair<Boolean, String?>>(false to expectedFull), exceededEvents)
        exceededWrapped.close()
    }

    private fun chunkedBody(
        contentLength: Long,
        chunks: List<String>,
    ): ResponseBody {
        val source =
            object : Source {
                private var index = 0

                override fun read(
                    sink: Buffer,
                    byteCount: Long,
                ): Long {
                    if (index >= chunks.size) {
                        return -1L
                    }
                    val chunk = chunks[index++]
                    sink.writeUtf8(chunk)
                    return chunk.length.toLong()
                }

                override fun timeout(): Timeout = Timeout.NONE

                override fun close() = Unit
            }.buffer()

        return object : ResponseBody() {
            override fun contentType(): MediaType? = null

            override fun contentLength(): Long = contentLength

            override fun source(): BufferedSource = source
        }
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

    @Test
    fun `BoundedResponseBodyCapture does not pin oversized Okio segments for small chunks`() {
        val capture = BoundedResponseBodyCapture()
        val chunk = "a".repeat(64)
        val count = 7800 // 499,200 bytes (< 1 MB)
        for (i in 0 until count) {
            val src = Buffer().writeUtf8(chunk)
            capture.onBytesRead(src, src.size)
            src.clear()
        }
        val buffer = capture.javaClass.getDeclaredField("buffer").apply { isAccessible = true }.get(capture) as Buffer
        val headField = Buffer::class.java.getDeclaredField("head").apply { isAccessible = true }
        val head = headField.get(buffer)!!
        val dataField = head.javaClass.getDeclaredField("data").apply { isAccessible = true }
        val nextField = head.javaClass.getDeclaredField("next").apply { isAccessible = true }
        val arrays = java.util.IdentityHashMap<Any, Boolean>()
        var node: Any? = head
        do {
            arrays[dataField.get(node)] = true
            node = nextField.get(node)
        } while (node != null && node !== head)
        val pinnedBytes = arrays.size * 8192L
        assertTrue(pinnedBytes <= 1_048_576L, "Expected <= 1 MB pinned segment bytes for ${buffer.size} bytes, got $pinnedBytes")
        assertEquals(chunk.repeat(count), capture.consume(incomplete = false))
    }
}
