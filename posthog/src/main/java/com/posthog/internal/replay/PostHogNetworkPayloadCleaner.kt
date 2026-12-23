package com.posthog.internal.replay

import com.posthog.PostHogCapturedNetworkRequest
import com.posthog.PostHogMaskCapturedNetworkRequest
import com.posthog.internal.PostHogLogger
import okhttp3.Headers
import okhttp3.HttpUrl
import okio.Buffer
import okio.Sink
import okio.Timeout
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

internal const val REDACTED_HEADER_VALUE: String = "redacted"

internal const val MAX_NETWORK_BODY_SIZE_BYTES: Int = 1_000_000

internal const val BODY_TOO_LARGE_MARKER: String =
    "[SessionReplay] Body too large to record (> 1000000 bytes)"

private const val EVENT_STREAM_CONTENT_TYPE = "text/event-stream"
private const val MIN_CREDIT_CARD_LENGTH = 13
private const val UUID_LENGTH = 36
private const val LUHN_MAX_SINGLE_DIGIT = 9
private const val LUHN_MODULUS = 10
private const val ASCII_NUL = 0x00
private const val ASCII_BACKSPACE = 0x08
private const val ASCII_VERTICAL_TAB = 0x0B
private const val ASCII_FORM_FEED = 0x0C
private const val ASCII_SHIFT_OUT = 0x0E
private const val ASCII_UNIT_SEPARATOR = 0x1F
private const val ASCII_DELETE = 0x7F

private const val MASK_CALLBACK_FAILURE_MESSAGE =
    "Network capture masking callback failed; dropping the record. " +
        "Further masking failures will not be logged for this interceptor."

private const val CREDIT_CARD_NETWORK_PATTERN =
    "^(?:(4[0-9]{12}(?:[0-9]{3}){0,2})" +
        "|((?:5[1-5][0-9]{2}|222[1-9]|22[3-9][0-9]|2[3-6][0-9]{2}|27[01][0-9]|2720)[0-9]{12})" +
        "|(6(?:011|5[0-9]{2})[0-9]{12})" +
        "|(3[47][0-9]{13})" +
        "|(3(?:0[0-5]|[68][0-9])[0-9]{11})" +
        "|((?:2131|1800|35[0-9]{3})[0-9]{11}))$"

private val SENSITIVE_HEADER_NAMES =
    setOf(
        "authorization",
        "x-forwarded-for",
        "cookie",
        "set-cookie",
        "x-api-key",
        "x-real-ip",
        "remote-addr",
        "forwarded",
        "proxy-authorization",
        "x-csrf-token",
        "x-csrftoken",
        "x-xsrf-token",
        "location",
    )

private val SENSITIVE_HEADER_SUBSTRINGS =
    listOf(
        "auth",
        "token",
        "secret",
        "session",
        "api-key",
        "apikey",
        "api_key",
        "credential",
        "password",
        "passwd",
        "cookie",
        "csrf",
        "xsrf",
        "appcheck",
        "jwt",
    )

private val BINARY_CONTENT_TYPE_SUBSTRINGS =
    listOf(
        "image/",
        "video/",
        "audio/",
        "font/",
        "application/octet-stream",
        "application/pdf",
        "application/zip",
        "application/wasm",
        "application/proto",
        "+proto",
        "application/x-protobuf",
        "application/protobuf",
        "application/x-google-protobuf",
        "application/vnd.google.protobuf",
        "application/grpc",
    )

private val PAYLOAD_HOST_DENY_LIST =
    listOf(
        ".lr-ingest.io",
        ".ingest.sentry.io",
        ".clarity.ms",
        "google-analytics.com",
        "analytics.google.com",
        "nr-data.net",
        "datadoghq.com",
        "datadoghq.eu",
        "ddog-gov.com",
        "segment.io",
        "rudderstack.com",
        "amplitude.com",
        "mixpanel.com",
        "hotjar.com",
        "hotjar.io",
        "fullstory.com",
    )

private val SENSITIVE_BODY_KEYWORDS =
    listOf(
        "password",
        "secret",
        "passwd",
        "api_key",
        "apikey",
        "auth",
        "credentials",
        "mysql_pwd",
        "privatekey",
        "private_key",
        "token",
    )

private val CREDIT_CARD_LENGTHS = intArrayOf(19, 16, 15, 14, 13)

private val UUID_REGEX =
    Regex("[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}")

private val CREDIT_CARD_CANDIDATE_REGEX =
    Regex("(?<![0-9A-Za-z_])([0-9][0-9 -]{11,}[0-9])(?![0-9A-Za-z_])")

private val CREDIT_CARD_NETWORK_REGEX = Regex(CREDIT_CARD_NETWORK_PATTERN)

private val SSN_CANDIDATE_REGEX =
    Regex("(?<![0-9])(?!000|666)[0-9]{3}-?(?!00)[0-9]{2}-?(?!0000)[0-9]{4}(?![0-9])")

internal sealed class RawBodyCaptureResult {
    internal object EmptyOrAborted : RawBodyCaptureResult()

    internal object Overflowed : RawBodyCaptureResult()

    internal class Bytes(
        internal val bytes: ByteArray,
    ) : RawBodyCaptureResult()
}

internal fun stripUrlCredentialsAndFragment(url: HttpUrl): String {
    if (url.encodedUsername.isEmpty() && url.encodedPassword.isEmpty() && url.encodedFragment == null) {
        return url.toString()
    }
    return url.newBuilder().username("").password("").fragment(null).build().toString()
}

private fun isLowercaseSensitiveHeader(lower: String): Boolean {
    return lower in SENSITIVE_HEADER_NAMES || SENSITIVE_HEADER_SUBSTRINGS.any { lower.contains(it) }
}

internal fun isSensitiveHeader(name: String): Boolean {
    return isLowercaseSensitiveHeader(name.lowercase(Locale.ROOT))
}

internal fun cleanHeaders(headers: Headers): MutableMap<String, String> {
    val cleaned = LinkedHashMap<String, String>(headers.size)
    for (i in 0 until headers.size) {
        val name = headers.name(i).lowercase(Locale.ROOT)
        if (isLowercaseSensitiveHeader(name)) {
            cleaned[name] = REDACTED_HEADER_VALUE
        } else {
            val value = headers.value(i)
            val existing = cleaned[name]
            cleaned[name] = if (existing != null) "$existing, $value" else value
        }
    }
    return cleaned
}

internal fun exceedsPayloadSizeLimit(
    declaredContentLength: Long,
    contentLengthHeader: String? = null,
): Boolean {
    val maxBytes = MAX_NETWORK_BODY_SIZE_BYTES.toLong()
    val headerLength = contentLengthHeader?.trim()?.toLongOrNull()
    return declaredContentLength > maxBytes || (headerLength != null && headerLength > maxBytes)
}

internal fun isBinaryContentType(contentType: String?): Boolean {
    if (contentType.isNullOrEmpty()) {
        return false
    }
    val lower = contentType.lowercase(Locale.ROOT)
    return BINARY_CONTENT_TYPE_SUBSTRINGS.any { lower.contains(it) }
}

internal fun isEventStreamContentType(contentType: String?): Boolean {
    return contentType?.lowercase(Locale.ROOT)?.contains(EVENT_STREAM_CONTENT_TYPE) == true
}

internal fun hostDenyListMarker(hostname: String?): String? {
    val lower = hostname?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT).orEmpty()
    return if (lower.isNotEmpty() && PAYLOAD_HOST_DENY_LIST.any { lower.endsWith(it) }) {
        "$lower is in deny list"
    } else {
        null
    }
}

/**
 * Writes raw byte slices into [target] so Okio compacts small chunks into contiguous
 * target-owned segments instead of sharing each source segment's 8 KB backing array.
 */
internal class BufferWriteOutputStream(
    private val target: Buffer,
) : OutputStream() {
    override fun write(b: Int) {
        target.writeByte(b)
    }

    override fun write(
        b: ByteArray,
        off: Int,
        len: Int,
    ) {
        target.write(b, off, len)
    }
}

internal class BoundedCaptureSink(
    private val maxBytes: Int = MAX_NETWORK_BODY_SIZE_BYTES,
) : Sink {
    private var buffer: Buffer? = if (maxBytes < 0) null else Buffer()
    private var targetStream: BufferWriteOutputStream? = buffer?.let { BufferWriteOutputStream(it) }
    private var totalWritten: Long = 0L

    internal val isBufferReleased: Boolean
        get() = buffer == null

    internal val bufferedByteCount: Long
        get() = buffer?.size ?: 0L

    internal var overflowed: Boolean = maxBytes < 0
        private set

    override fun write(
        source: Buffer,
        byteCount: Long,
    ) {
        if (byteCount <= 0L) {
            return
        }
        if (overflowed || byteCount > maxBytes.toLong() - totalWritten) {
            overflowed = true
            releaseBuffer()
            source.skip(byteCount)
        } else {
            totalWritten += byteCount
            val out = targetStream
            if (out != null) {
                source.copyTo(out, 0L, byteCount)
            }
            source.skip(byteCount)
        }
    }

    internal fun copyFrom(
        source: Buffer,
        byteCount: Long,
    ) {
        if (byteCount <= 0L) {
            return
        }
        if (overflowed || byteCount > maxBytes.toLong() - totalWritten) {
            overflowed = true
            releaseBuffer()
            return
        }
        totalWritten += byteCount
        val out = targetStream ?: return
        source.copyTo(out, 0L, byteCount)
    }

    internal fun abort() {
        overflowed = false
        releaseBuffer()
    }

    override fun flush() {
        // Bytes stay buffered in memory up to maxBytes.
    }

    override fun timeout(): Timeout = Timeout.NONE

    override fun close() {
        // Keep buffered bytes available until finish() is called after BufferedSink.close().
    }

    internal fun finishRawBytes(): RawBodyCaptureResult {
        val result =
            if (overflowed) {
                RawBodyCaptureResult.Overflowed
            } else {
                val bytes =
                    try {
                        buffer?.readByteArray()
                    } catch (_: Throwable) {
                        null
                    }
                if (bytes == null || bytes.isEmpty()) {
                    RawBodyCaptureResult.EmptyOrAborted
                } else {
                    RawBodyCaptureResult.Bytes(bytes)
                }
            }
        releaseBuffer()
        return result
    }

    internal fun finish(charset: Charset = Charsets.UTF_8): String? {
        return when (val raw = finishRawBytes()) {
            is RawBodyCaptureResult.Overflowed -> BODY_TOO_LARGE_MARKER
            is RawBodyCaptureResult.Bytes -> decodeBodyBytesStrictly(raw.bytes, charset)
            is RawBodyCaptureResult.EmptyOrAborted -> null
        }
    }

    private fun releaseBuffer() {
        targetStream = null
        buffer?.clear()
        buffer = null
    }
}

internal fun containsDisallowedControlChars(text: String): Boolean {
    for (ch in text) {
        if (isDisallowedControlCode(ch.code)) {
            return true
        }
    }
    return false
}

private fun isDisallowedControlCode(code: Int): Boolean {
    return code in ASCII_NUL..ASCII_BACKSPACE ||
        code == ASCII_VERTICAL_TAB ||
        code == ASCII_FORM_FEED ||
        code in ASCII_SHIFT_OUT..ASCII_UNIT_SEPARATOR ||
        code == ASCII_DELETE
}

internal fun decodeBodyBytesStrictly(
    bytes: ByteArray,
    charset: Charset = Charsets.UTF_8,
): String? {
    if (bytes.isEmpty()) {
        return null
    }
    val decoded =
        try {
            charset
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: Throwable) {
            null
        }
    return if (decoded == null || containsDisallowedControlChars(decoded)) {
        null
    } else {
        decoded
    }
}

private fun stripSpacesAndHyphens(value: String): String {
    if (' ' !in value && '-' !in value) {
        return value
    }
    val sb = StringBuilder(value.length)
    for (ch in value) {
        if (ch != ' ' && ch != '-') {
            sb.append(ch)
        }
    }
    return sb.toString()
}

private fun passesLuhnCheck(
    cardNumber: String,
    start: Int,
    length: Int,
): Boolean {
    var sum = 0
    var shouldDouble = false
    for (index in start + length - 1 downTo start) {
        var digit = cardNumber[index] - '0'
        if (shouldDouble) {
            digit *= 2
            if (digit > LUHN_MAX_SINGLE_DIGIT) {
                digit -= LUHN_MAX_SINGLE_DIGIT
            }
        }
        sum += digit
        shouldDouble = !shouldDouble
    }
    return sum % LUHN_MODULUS == 0
}

private fun containsValidCardInCandidate(candidate: String): Boolean {
    for (start in 0..(candidate.length - MIN_CREDIT_CARD_LENGTH)) {
        if (candidate[start] !in '1'..'6') {
            continue
        }
        for (length in CREDIT_CARD_LENGTHS) {
            if (start + length <= candidate.length &&
                passesLuhnCheck(candidate, start, length) &&
                CREDIT_CARD_NETWORK_REGEX.matches(candidate.substring(start, start + length))
            ) {
                return true
            }
        }
    }
    return false
}

private fun isInsideUuid(
    payload: String,
    start: Int,
    end: Int,
): Boolean {
    if (end - start > UUID_LENGTH) {
        return false
    }
    val windowStart = maxOf(0, start - UUID_LENGTH)
    val windowEnd = minOf(payload.length, end + UUID_LENGTH)
    val nearby = payload.substring(windowStart, windowEnd)
    var searchFrom = 0
    while (searchFrom <= nearby.length - UUID_LENGTH) {
        val match = UUID_REGEX.find(nearby, searchFrom) ?: return false
        val uuidStart = windowStart + match.range.first
        if (uuidStart <= start && end <= uuidStart + UUID_LENGTH) {
            return true
        }
        searchFrom = match.range.first + 1
    }
    return false
}

private fun containsCreditCardNumber(payload: String): Boolean {
    for (match in CREDIT_CARD_CANDIDATE_REGEX.findAll(payload)) {
        val digits = stripSpacesAndHyphens(match.value)
        if (digits.length >= MIN_CREDIT_CARD_LENGTH &&
            containsValidCardInCandidate(digits) &&
            !isInsideUuid(payload, match.range.first, match.range.last + 1)
        ) {
            return true
        }
    }
    return false
}

private fun isIdentifierChar(ch: Char): Boolean {
    return ch in '0'..'9' || ch in 'A'..'Z' || ch in 'a'..'z' || ch == '_'
}

private fun isWrappedInIdentifier(
    payload: String,
    range: IntRange,
): Boolean {
    val before = if (range.first > 0) payload[range.first - 1] else null
    val after = if (range.last + 1 < payload.length) payload[range.last + 1] else null
    return before != null && after != null && isIdentifierChar(before) && isIdentifierChar(after)
}

private fun containsSsn(payload: String): Boolean {
    return SSN_CANDIDATE_REGEX.findAll(payload).any { match ->
        !isWrappedInIdentifier(payload, match.range)
    }
}

private fun asciiLower(ch: Char): Char = if (ch in 'A'..'Z') (ch.code + ('a'.code - 'A'.code)).toChar() else ch

private fun containsAsciiIgnoreCase(
    haystack: String,
    lowercaseNeedle: String,
): Boolean {
    val needleLength = lowercaseNeedle.length
    if (needleLength == 0) return true
    val maxStart = haystack.length - needleLength
    if (maxStart < 0) return false
    val first = lowercaseNeedle[0]
    var i = 0
    while (i <= maxStart) {
        if (asciiLower(haystack[i]) == first) {
            var j = 1
            while (j < needleLength && asciiLower(haystack[i + j]) == lowercaseNeedle[j]) {
                j++
            }
            if (j == needleLength) {
                return true
            }
        }
        i++
    }
    return false
}

private fun findSensitiveBodyKeyword(payload: String): String? {
    return SENSITIVE_BODY_KEYWORDS.firstOrNull { containsAsciiIgnoreCase(payload, it) }
}

internal fun scrubBody(
    payload: String?,
    isRequest: Boolean,
): String? {
    if (payload == null) {
        return null
    }
    val label = if (isRequest) "Request" else "Response"
    return if (containsCreditCardNumber(payload) || containsSsn(payload)) {
        "[SessionRecording] $label body redacted"
    } else {
        val keyword = findSensitiveBodyKeyword(payload)
        if (keyword != null) {
            "[SessionRecording] $label body redacted as might contain: $keyword"
        } else {
            payload
        }
    }
}

internal fun applyMaskCallback(
    request: PostHogCapturedNetworkRequest,
    callback: PostHogMaskCapturedNetworkRequest?,
    failureLogged: AtomicBoolean,
    logger: PostHogLogger?,
    scrubRequestBody: Boolean = true,
    scrubResponseBody: Boolean = true,
): PostHogCapturedNetworkRequest? {
    if (callback == null) {
        if (scrubRequestBody) {
            request.requestBody = scrubBody(request.requestBody, isRequest = true)
        }
        if (scrubResponseBody) {
            request.responseBody = scrubBody(request.responseBody, isRequest = false)
        }
        return request
    }
    return try {
        callback.mask(request)
    } catch (_: Throwable) {
        if (failureLogged.compareAndSet(false, true)) {
            runCatching {
                logger?.log(MASK_CALLBACK_FAILURE_MESSAGE)
            }
        }
        null
    }
}
