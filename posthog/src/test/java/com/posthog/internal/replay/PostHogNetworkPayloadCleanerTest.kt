package com.posthog.internal.replay

import com.posthog.PostHogCapturedNetworkRequest
import com.posthog.PostHogMaskCapturedNetworkRequest
import com.posthog.TestLogger
import com.posthog.internal.PostHogLogger
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import okio.buffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class PostHogNetworkPayloadCleanerTest {
    private val exactSensitiveHeaderNames =
        listOf(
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

    private val substringSensitiveHeaderSamples =
        listOf(
            "X-My-Auth-Header",
            "X-Gist-Encoded-User-Token",
            "X-Custom-Secret",
            "X-Session-Id",
            "My-Api-Key",
            "My-ApiKey",
            "My_Api_Key",
            "X-User-Credential",
            "X-Password-Hash",
            "X-Passwd",
            "Custom-Cookie-Jar",
            "My-Csrf",
            "My-Xsrf",
            "X-Firebase-AppCheck",
            "X-JWT-Assertion",
        )

    @Test
    fun `stripUrlCredentialsAndFragment strips credentials and fragment while preserving query`() {
        val fullUrl = "https://user:pw@example.com/api/items?query=1&page=2#section-1".toHttpUrl()
        assertEquals(
            "https://example.com/api/items?query=1&page=2",
            stripUrlCredentialsAndFragment(fullUrl),
        )
        assertEquals(
            "https://example.com/api/items?query=1",
            stripUrlCredentialsAndFragment("https://user@example.com/api/items?query=1#frag".toHttpUrl()),
        )
        assertEquals(
            "https://example.com/api/items?query=1",
            stripUrlCredentialsAndFragment("https://example.com/api/items?query=1#frag".toHttpUrl()),
        )
        assertEquals(
            "https://example.com/api/items?query=1",
            stripUrlCredentialsAndFragment("https://example.com/api/items?query=1#".toHttpUrl()),
        )
        assertEquals(
            "https://example.com:8443/v1/search?query=1",
            stripUrlCredentialsAndFragment("https://example.com:8443/v1/search?query=1".toHttpUrl()),
        )
    }

    @Test
    fun `redacts all 13 exact sensitive header names regardless of case`() {
        assertEquals(13, exactSensitiveHeaderNames.size)
        for (headerName in exactSensitiveHeaderNames) {
            val mixedCase =
                headerName
                    .mapIndexed { index, ch ->
                        if (index % 2 == 0) ch.uppercaseChar() else ch.lowercaseChar()
                    }.joinToString("")
            val upperCase = headerName.uppercase(Locale.ROOT)

            assertTrue(isSensitiveHeader(headerName), "Expected lowercase '$headerName' to be sensitive")
            assertTrue(isSensitiveHeader(mixedCase), "Expected mixed-case '$mixedCase' to be sensitive")
            assertTrue(isSensitiveHeader(upperCase), "Expected uppercase '$upperCase' to be sensitive")

            val cleanedMixed = cleanHeaders(Headers.headersOf(mixedCase, "sensitive-value"))
            assertEquals(mapOf(headerName to REDACTED_HEADER_VALUE), cleanedMixed)

            val cleanedUpper = cleanHeaders(Headers.headersOf(upperCase, "sensitive-value"))
            assertEquals(mapOf(headerName to REDACTED_HEADER_VALUE), cleanedUpper)
        }
    }

    @Test
    fun `redacts all 15 sensitive header substrings in custom header names`() {
        assertEquals(15, substringSensitiveHeaderSamples.size)
        for (sample in substringSensitiveHeaderSamples) {
            val lowerExpected = sample.lowercase(Locale.ROOT)
            assertFalse(lowerExpected in exactSensitiveHeaderNames, "Sample '$sample' should test substring matching")
            assertTrue(isSensitiveHeader(sample), "Expected '$sample' to match sensitive substring")
            assertTrue(
                isSensitiveHeader(sample.uppercase(Locale.ROOT)),
                "Expected uppercase '$sample' to match sensitive substring",
            )

            val cleaned = cleanHeaders(Headers.headersOf(sample, "custom-secret-value"))
            assertEquals(mapOf(lowerExpected to REDACTED_HEADER_VALUE), cleaned)
        }
    }

    @Test
    fun `redacts Location AppCheck and JWT headers while keeping non-redirect location headers unredacted`() {
        val headers =
            Headers.headersOf(
                "Location",
                "https://example.com/callback?code=oauth-secret",
                "X-Firebase-AppCheck",
                "appcheck-value",
                "X-JWT",
                "eyJhbGciOiJIUzI1NiJ9.payload.sig",
                "X-JWT-Assertion",
                "assertion-value",
                "Content-Location",
                "/items/42",
                "X-User-Location",
                "GB",
                "X-Geo-Location",
                "51.5074,-0.1278",
            )

        assertFalse(isSensitiveHeader("Content-Location"))
        assertFalse(isSensitiveHeader("X-User-Location"))
        assertFalse(isSensitiveHeader("X-Geo-Location"))

        assertEquals(
            mapOf(
                "location" to REDACTED_HEADER_VALUE,
                "x-firebase-appcheck" to REDACTED_HEADER_VALUE,
                "x-jwt" to REDACTED_HEADER_VALUE,
                "x-jwt-assertion" to REDACTED_HEADER_VALUE,
                "content-location" to "/items/42",
                "x-user-location" to "GB",
                "x-geo-location" to "51.5074,-0.1278",
            ),
            cleanHeaders(headers),
        )
    }

    @Test
    fun `sensitive header matching is locale-independent under Turkish default locale`() {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
        try {
            assertTrue(isSensitiveHeader("COOKIE"))
            assertTrue(isSensitiveHeader("X-API-KEY"))
            assertTrue(isSensitiveHeader("X-SESSION-ID"))
            assertTrue(isSensitiveHeader("LOCATION"))
            assertTrue(isSensitiveHeader("X-FIREBASE-APPCHECK"))

            val cleaned =
                cleanHeaders(
                    Headers.headersOf(
                        "COOKIE",
                        "sid=123",
                        "X-API-KEY",
                        "key-456",
                        "Content-Type",
                        "application/json",
                    ),
                )
            assertEquals(
                mapOf(
                    "cookie" to "redacted",
                    "x-api-key" to "redacted",
                    "content-type" to "application/json",
                ),
                cleaned,
            )
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun `preserves non-sensitive header values with lowercased names`() {
        val nonSensitive =
            listOf(
                "Content-Type" to "application/json; charset=utf-8",
                "Accept" to "application/json",
                "Cache-Control" to "no-cache",
                "X-Request-Id" to "req-12345",
            )
        assertFalse(isSensitiveHeader(""))
        for ((name, _) in nonSensitive) {
            assertFalse(isSensitiveHeader(name), "Did not expect '$name' to be marked sensitive")
        }

        val headers =
            Headers.Builder().apply {
                for ((name, value) in nonSensitive) {
                    add(name, value)
                }
            }.build()

        val cleaned = cleanHeaders(headers)
        assertEquals(
            mapOf(
                "content-type" to "application/json; charset=utf-8",
                "accept" to "application/json",
                "cache-control" to "no-cache",
                "x-request-id" to "req-12345",
            ),
            cleaned,
        )
    }

    @Test
    fun `joins multi-value non-sensitive headers and collapses multi-value sensitive headers to redacted`() {
        val headers =
            Headers.Builder()
                .add("Accept", "application/json")
                .add("accept", "text/plain")
                .add("Set-Cookie", "a=1; Path=/")
                .add("set-cookie", "b=2; HttpOnly")
                .build()

        val cleaned = cleanHeaders(headers)
        assertEquals("application/json, text/plain", cleaned["accept"])
        assertEquals("redacted", cleaned["set-cookie"])
        assertEquals(2, cleaned.size)
    }

    @Test
    fun `empty headers produce an empty mutable map`() {
        val cleaned = cleanHeaders(Headers.headersOf())
        assertTrue(cleaned.isEmpty())

        cleaned["x-added-by-callback"] = "ok"
        assertEquals("ok", cleaned["x-added-by-callback"])
    }

    private fun newFullRequest(
        url: String = "https://example.com/orders",
        method: String = "POST",
        statusCode: Int? = 201,
        requestHeaders: MutableMap<String, String>? = mutableMapOf("content-type" to "application/json"),
        responseHeaders: MutableMap<String, String>? = mutableMapOf("x-request-id" to "abc"),
        requestBody: String? = """{"sku":"book"}""",
        responseBody: String? = """{"ok":true}""",
        timestamp: Long = 1_735_000_000_123L,
        duration: Long = 245L,
        transferSize: Long? = 512L,
    ): PostHogCapturedNetworkRequest =
        PostHogCapturedNetworkRequest(
            url = url,
            method = method,
            statusCode = statusCode,
            requestHeaders = requestHeaders,
            responseHeaders = responseHeaders,
            requestBody = requestBody,
            responseBody = responseBody,
            timestamp = timestamp,
            duration = duration,
            transferSize = transferSize,
        )

    @Test
    fun `PostHogCapturedNetworkRequest supports defaults, mutation, equals, and hashCode without data class ABI`() {
        val minimal = PostHogCapturedNetworkRequest(url = "https://example.com/items", method = "GET")
        assertEquals("https://example.com/items", minimal.url)
        assertEquals("GET", minimal.method)
        assertNull(minimal.statusCode)
        assertNull(minimal.requestHeaders)
        assertNull(minimal.responseHeaders)
        assertNull(minimal.requestBody)
        assertNull(minimal.responseBody)
        assertEquals(0L, minimal.timestamp)
        assertEquals(0L, minimal.duration)
        assertNull(minimal.transferSize)
        assertEquals(minimal, PostHogCapturedNetworkRequest(url = "https://example.com/items", method = "GET"))
        assertEquals(
            minimal.hashCode(),
            PostHogCapturedNetworkRequest(url = "https://example.com/items", method = "GET").hashCode(),
        )

        val declaredMethodNames = PostHogCapturedNetworkRequest::class.java.declaredMethods.map { it.name }.toSet()
        assertFalse("copy" in declaredMethodNames)
        assertFalse("copy\$default" in declaredMethodNames)
        assertTrue(declaredMethodNames.none { it.startsWith("component") })

        val full = newFullRequest()
        val identical = newFullRequest()

        assertEquals(full, full)
        assertEquals(full, identical)
        assertEquals(full.hashCode(), identical.hashCode())
        assertFalse(full.equals(null))
        assertFalse(full.equals("not-a-request"))

        val variants =
            listOf(
                newFullRequest(url = "https://example.com/other"),
                newFullRequest(method = "PUT"),
                newFullRequest(statusCode = 200),
                newFullRequest(statusCode = null),
                newFullRequest(requestHeaders = mutableMapOf("accept" to "*/*")),
                newFullRequest(requestHeaders = mutableMapOf("content-type" to "text/plain")),
                newFullRequest(requestHeaders = null),
                newFullRequest(responseHeaders = mutableMapOf("x-other" to "abc")),
                newFullRequest(responseHeaders = mutableMapOf("x-request-id" to "xyz")),
                newFullRequest(responseHeaders = null),
                newFullRequest(requestBody = """{"sku":"pen"}"""),
                newFullRequest(requestBody = null),
                newFullRequest(responseBody = """{"ok":false}"""),
                newFullRequest(responseBody = null),
                newFullRequest(timestamp = 1_735_000_000_124L),
                newFullRequest(duration = 246L),
                newFullRequest(transferSize = 1024L),
                newFullRequest(transferSize = null),
            )
        for (variant in variants) {
            assertNotEquals(full, variant)
            assertNotEquals(full.hashCode(), variant.hashCode())
        }

        // Upper 32 bits of 64-bit Long fields must participate in hashCode.
        assertNotEquals(
            newFullRequest(timestamp = 1L shl 40).hashCode(),
            newFullRequest(timestamp = 2L shl 40).hashCode(),
        )
        assertNotEquals(
            newFullRequest(duration = 1L shl 40).hashCode(),
            newFullRequest(duration = 2L shl 40).hashCode(),
        )
        assertNotEquals(
            newFullRequest(transferSize = 1L shl 40).hashCode(),
            newFullRequest(transferSize = 2L shl 40).hashCode(),
        )

        val mutated = PostHogCapturedNetworkRequest(url = minimal.url, method = minimal.method)
        mutated.url = "https://example.com/mutated"
        mutated.method = "DELETE"
        mutated.statusCode = 204
        mutated.requestHeaders = mutableMapOf("x-trace" to "1")
        mutated.responseHeaders = mutableMapOf("x-resp" to "2")
        mutated.requestBody = "req"
        mutated.responseBody = "resp"
        mutated.timestamp = 100L
        mutated.duration = 25L
        mutated.transferSize = 0L
        assertEquals("https://example.com/mutated", mutated.url)
        assertEquals("DELETE", mutated.method)
        assertEquals(204, mutated.statusCode)
        assertEquals(mutableMapOf("x-trace" to "1"), mutated.requestHeaders)
        assertEquals(mutableMapOf("x-resp" to "2"), mutated.responseHeaders)
        assertEquals("req", mutated.requestBody)
        assertEquals("resp", mutated.responseBody)
        assertEquals(100L, mutated.timestamp)
        assertEquals(25L, mutated.duration)
        assertEquals(0L, mutated.transferSize)
    }

    @Test
    fun `PostHogCapturedNetworkRequest toString summarizes metadata without leaking headers or bodies`() {
        val sensitiveRequestBody = """{"password":"req-secret-body-value","token":"bearer-xyz"}"""
        val sensitiveResponseBody = """{"apiKey":"resp-secret-body-value","session":"cookie-abc"}"""
        val captured =
            PostHogCapturedNetworkRequest(
                url = "https://api.example.com/v1/checkout",
                method = "POST",
                statusCode = 201,
                requestHeaders =
                    mutableMapOf(
                        "authorization" to "Bearer secret-req-header-token",
                        "x-custom-req-key" to "secret-req-header-val",
                    ),
                responseHeaders =
                    mutableMapOf(
                        "set-cookie" to "sid=secret-resp-cookie-val",
                    ),
                requestBody = sensitiveRequestBody,
                responseBody = sensitiveResponseBody,
                timestamp = 1_735_000_000_123L,
                duration = 245L,
                transferSize = 512L,
            )

        val rendered = captured.toString()

        assertTrue(rendered.startsWith("PostHogCapturedNetworkRequest("))
        assertTrue("url=https://api.example.com/v1/checkout" in rendered)
        assertTrue("method=POST" in rendered)
        assertTrue("statusCode=201" in rendered)
        assertTrue("requestHeadersCount=2" in rendered)
        assertTrue("responseHeadersCount=1" in rendered)
        assertTrue("requestBodyLength=${sensitiveRequestBody.length}" in rendered)
        assertTrue("responseBodyLength=${sensitiveResponseBody.length}" in rendered)
        assertTrue("timestamp=1735000000123" in rendered)
        assertTrue("duration=245" in rendered)
        assertTrue("transferSize=512" in rendered)

        val forbiddenSubstrings =
            listOf(
                "authorization",
                "Bearer",
                "secret-req-header-token",
                "x-custom-req-key",
                "secret-req-header-val",
                "set-cookie",
                "sid=",
                "secret-resp-cookie-val",
                "password",
                "req-secret-body-value",
                "bearer-xyz",
                "apiKey",
                "resp-secret-body-value",
                "cookie-abc",
            )
        for (forbidden in forbiddenSubstrings) {
            assertFalse(
                rendered.contains(forbidden, ignoreCase = true),
                "toString() must not contain '$forbidden': $rendered",
            )
        }

        val minimalRendered = PostHogCapturedNetworkRequest(url = "https://api.example.com/ping", method = "GET").toString()
        assertTrue("url=https://api.example.com/ping" in minimalRendered)
        assertTrue("method=GET" in minimalRendered)
        assertTrue("statusCode=null" in minimalRendered)
        assertTrue("requestHeadersCount=null" in minimalRendered)
        assertTrue("responseHeadersCount=null" in minimalRendered)
        assertTrue("requestBodyLength=null" in minimalRendered)
        assertTrue("responseBodyLength=null" in minimalRendered)
        assertTrue("transferSize=null" in minimalRendered)

        val emptyPayloadRendered =
            PostHogCapturedNetworkRequest(
                url = "https://api.example.com/empty",
                method = "HEAD",
                requestHeaders = mutableMapOf(),
                responseHeaders = mutableMapOf(),
                requestBody = "",
                responseBody = "",
            ).toString()
        assertTrue("requestHeadersCount=0" in emptyPayloadRendered)
        assertTrue("responseHeadersCount=0" in emptyPayloadRendered)
        assertTrue("requestBodyLength=0" in emptyPayloadRendered)
        assertTrue("responseBodyLength=0" in emptyPayloadRendered)
    }

    @Test
    fun `applyMaskCallback returns input unchanged when callback is null`() {
        val logger = TestLogger()
        val failureLogged = AtomicBoolean(false)
        val request = PostHogCapturedNetworkRequest(url = "https://example.com/api", method = "GET")

        val result = applyMaskCallback(request, callback = null, failureLogged = failureLogged, logger = logger)

        assertSame(request, result)
        assertFalse(failureLogged.get())
        assertTrue(logger.messages.isEmpty())
    }

    @Test
    fun `applyMaskCallback supports in-place mutation and copy without re-running header redaction`() {
        val logger = TestLogger()
        val failureLogged = AtomicBoolean(false)
        val cleanedHeaders = cleanHeaders(Headers.headersOf("Authorization", "Bearer top-secret"))
        val request =
            PostHogCapturedNetworkRequest(
                url = "https://example.com/users/42",
                method = "POST",
                statusCode = 200,
                requestHeaders = cleanedHeaders,
                requestBody = """{"email":"person@example.com"}""",
            )

        val mutatingCallback =
            PostHogMaskCapturedNetworkRequest { captured ->
                captured.url = "https://example.com/users/:id"
                captured.requestHeaders?.put("authorization", "[masked-by-caller]")
                captured.requestBody = """{"email":"***"}"""
                captured
            }

        val mutatedResult =
            applyMaskCallback(
                request,
                callback = mutatingCallback,
                failureLogged = failureLogged,
                logger = logger,
            )
        assertNotNull(mutatedResult)
        assertSame(request, mutatedResult)
        assertEquals("https://example.com/users/:id", mutatedResult.url)
        assertEquals("[masked-by-caller]", mutatedResult.requestHeaders?.get("authorization"))
        assertEquals("""{"email":"***"}""", mutatedResult.requestBody)

        val copyingCallback =
            PostHogMaskCapturedNetworkRequest { captured ->
                PostHogCapturedNetworkRequest(
                    url = captured.url,
                    method = captured.method,
                    statusCode = captured.statusCode,
                    requestHeaders = captured.requestHeaders,
                    responseHeaders = captured.responseHeaders,
                    requestBody = captured.requestBody,
                    responseBody = "[custom-response]",
                    timestamp = captured.timestamp,
                    duration = captured.duration,
                    transferSize = captured.transferSize,
                )
            }
        val copiedResult =
            applyMaskCallback(
                request,
                callback = copyingCallback,
                failureLogged = failureLogged,
                logger = logger,
            )
        assertNotNull(copiedResult)
        assertEquals("[custom-response]", copiedResult.responseBody)
        assertTrue(logger.messages.isEmpty())
    }

    @Test
    fun `applyMaskCallback drops record when callback returns null`() {
        val logger = TestLogger()
        val failureLogged = AtomicBoolean(false)
        val request = PostHogCapturedNetworkRequest(url = "https://example.com/private", method = "GET")

        val result =
            applyMaskCallback(
                request,
                callback = PostHogMaskCapturedNetworkRequest { null },
                failureLogged = failureLogged,
                logger = logger,
            )

        assertNull(result)
        assertFalse(failureLogged.get())
        assertTrue(logger.messages.isEmpty())
    }

    @Test
    fun `applyMaskCallback drops record on throw and logs a safe message at most once per flag`() {
        val logger = TestLogger()
        val failureLogged = AtomicBoolean(false)
        val request =
            PostHogCapturedNetworkRequest(
                url = "https://example.com/secret-url-path",
                method = "POST",
                requestHeaders = mutableMapOf("x-custom" to "secret-header-val"),
                requestBody = "secret-request-body",
                responseBody = "secret-response-body",
            )

        val first =
            applyMaskCallback(
                request,
                callback =
                    PostHogMaskCapturedNetworkRequest {
                        throw IllegalStateException("callback exploded on secret-exception-detail")
                    },
                failureLogged = failureLogged,
                logger = logger,
            )
        val second =
            applyMaskCallback(
                request,
                callback =
                    PostHogMaskCapturedNetworkRequest {
                        throw AssertionError("second failure secret-assertion-detail")
                    },
                failureLogged = failureLogged,
                logger = logger,
            )

        assertNull(first)
        assertNull(second)
        assertTrue(failureLogged.get())
        assertEquals(1, logger.messages.size)

        val logged = logger.messages.single()
        assertFalse(logged.contains("secret-url-path"))
        assertFalse(logged.contains("secret-header-val"))
        assertFalse(logged.contains("secret-request-body"))
        assertFalse(logged.contains("secret-response-body"))
        assertFalse(logged.contains("secret-exception-detail"))
        assertFalse(logged.contains("secret-assertion-detail"))

        val secondInterceptorFlag = AtomicBoolean(false)
        val third =
            applyMaskCallback(
                request,
                callback = PostHogMaskCapturedNetworkRequest { throw RuntimeException("boom") },
                failureLogged = secondInterceptorFlag,
                logger = logger,
            )
        assertNull(third)
        assertTrue(secondInterceptorFlag.get())
        assertEquals(2, logger.messages.size)
    }

    @Test
    fun `applyMaskCallback swallows logger failures and null loggers when callback throws`() {
        val throwingLogger =
            object : PostHogLogger {
                override fun log(message: String) {
                    throw RuntimeException("logger failed")
                }

                override fun isEnabled(): Boolean = true
            }
        val request = PostHogCapturedNetworkRequest(url = "https://example.com/api", method = "GET")

        assertNull(
            applyMaskCallback(
                request,
                callback = PostHogMaskCapturedNetworkRequest { throw RuntimeException("boom") },
                failureLogged = AtomicBoolean(false),
                logger = throwingLogger,
            ),
        )
        assertNull(
            applyMaskCallback(
                request,
                callback = PostHogMaskCapturedNetworkRequest { throw RuntimeException("boom") },
                failureLogged = AtomicBoolean(false),
                logger = null,
            ),
        )
    }

    @Test
    fun `identifies all 15 binary content types case-insensitively including parameters`() {
        val binarySamples =
            listOf(
                "image/png",
                "Image/WebP",
                "video/mp4",
                "VIDEO/WEBM; codecs=\"vp9\"",
                "audio/mpeg",
                "Audio/Ogg; rate=48000",
                "font/woff2",
                "FONT/TTF",
                "application/octet-stream",
                "Application/Octet-Stream; name=blob.bin",
                "application/pdf",
                "APPLICATION/PDF; version=1.7",
                "application/zip",
                "Application/Zip",
                "application/wasm",
                "APPLICATION/WASM",
                "application/proto",
                "Application/Proto; charset=utf-8",
                "application/connect+proto",
                "application/grpc+proto",
                "application/vnd.custom+PROTO",
                "application/x-protobuf",
                "APPLICATION/X-PROTOBUF",
                "application/protobuf",
                "Application/Protobuf",
                "application/x-google-protobuf",
                "APPLICATION/X-GOOGLE-PROTOBUF",
                "application/vnd.google.protobuf",
                "Application/Vnd.Google.Protobuf",
                "application/grpc",
                "APPLICATION/GRPC",
                "application/grpc-web",
                "application/grpc-web+proto",
            )
        for (sample in binarySamples) {
            assertTrue(isBinaryContentType(sample), "Expected '$sample' to be detected as binary")
        }

        val nonBinarySamples =
            listOf(
                "application/json",
                "application/json; charset=utf-8",
                "application/connect+json",
                "application/graphql+json",
                "application/problem+json",
                "application/x-www-form-urlencoded",
                "multipart/form-data; boundary=abc",
                "text/plain; charset=utf-8",
                "text/html",
                "text/event-stream",
                "",
                "   ",
            )
        for (sample in nonBinarySamples) {
            assertFalse(isBinaryContentType(sample), "Did not expect '$sample' to be detected as binary")
        }
        assertFalse(isBinaryContentType(null))
    }

    @Test
    fun `identifies text event-stream content type case-insensitively`() {
        assertTrue(isEventStreamContentType("text/event-stream"))
        assertTrue(isEventStreamContentType("Text/Event-Stream; charset=utf-8"))
        assertTrue(isEventStreamContentType("TEXT/EVENT-STREAM"))

        assertFalse(isEventStreamContentType("application/json"))
        assertFalse(isEventStreamContentType("text/plain"))
        assertFalse(isEventStreamContentType("image/png"))
        assertFalse(isEventStreamContentType(""))
        assertFalse(isEventStreamContentType(null))
    }

    @Test
    fun `hostDenyListMarker matches all 16 denied hosts and rejects lookalikes`() {
        val exactAndSubdomainDeniedHosts =
            listOf(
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
        assertEquals(13, exactAndSubdomainDeniedHosts.size)
        for (domain in exactAndSubdomainDeniedHosts) {
            assertEquals("$domain is in deny list", hostDenyListMarker(domain))
            assertEquals("api.$domain is in deny list", hostDenyListMarker("api.$domain"))
            assertEquals(
                "sub.$domain is in deny list",
                hostDenyListMarker("  SUB.${domain.uppercase(Locale.ROOT)}  "),
            )
        }

        val subdomainOnlyDeniedSuffixes =
            listOf(
                "app.lr-ingest.io" to "lr-ingest.io",
                "o123.ingest.sentry.io" to "ingest.sentry.io",
                "x.clarity.ms" to "clarity.ms",
            )
        assertEquals(3, subdomainOnlyDeniedSuffixes.size)
        for ((matchingSubdomain, bareSuffix) in subdomainOnlyDeniedSuffixes) {
            assertEquals("$matchingSubdomain is in deny list", hostDenyListMarker(matchingSubdomain))
            assertEquals(
                "$matchingSubdomain is in deny list",
                hostDenyListMarker(matchingSubdomain.uppercase(Locale.ROOT)),
            )
            assertNull(hostDenyListMarker("not$bareSuffix"), "Expected 'not$bareSuffix' not to match '.$bareSuffix'")
            assertNull(hostDenyListMarker(bareSuffix), "Expected bare '$bareSuffix' not to match '.$bareSuffix'")
        }

        assertNull(hostDenyListMarker("example.com"))
        assertNull(hostDenyListMarker("us.i.posthog.com"))
        assertNull(hostDenyListMarker(null))
        assertNull(hostDenyListMarker(""))
        assertNull(hostDenyListMarker("   "))
    }

    @Test
    fun `body eligibility, deny list, and keyword scrubbing are locale-independent under Turkish locale`() {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
        try {
            assertTrue(isBinaryContentType("IMAGE/PNG"))
            assertTrue(isBinaryContentType("AUDIO/MPEG"))
            assertTrue(isBinaryContentType("VIDEO/MP4"))
            assertTrue(isBinaryContentType("APPLICATION/ZIP"))
            assertTrue(isBinaryContentType("APPLICATION/X-GOOGLE-PROTOBUF"))
            assertTrue(isBinaryContentType("APPLICATION/GRPC"))
            assertTrue(isEventStreamContentType("TEXT/EVENT-STREAM"))
            assertEquals("api.mixpanel.com is in deny list", hostDenyListMarker("API.MIXPANEL.COM"))
            assertEquals(
                "[SessionRecording] Request body redacted as might contain: api_key",
                scrubBody("""{"API_KEY":"123"}""", isRequest = true),
            )
            assertEquals(
                "[SessionRecording] Response body redacted as might contain: credentials",
                scrubBody("""{"CREDENTIALS":"abc"}""", isRequest = false),
            )
            assertEquals(
                "[SessionRecording] Request body redacted as might contain: privatekey",
                scrubBody("""{"PRIVATEKEY":"xyz"}""", isRequest = true),
            )
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun `exceedsPayloadSizeLimit enforces 1000000 byte limit across declared length and header`() {
        assertEquals(1_000_000, MAX_NETWORK_BODY_SIZE_BYTES)
        assertEquals("[SessionReplay] Body too large to record (> 1000000 bytes)", BODY_TOO_LARGE_MARKER)

        assertFalse(exceedsPayloadSizeLimit(-1L))
        assertFalse(exceedsPayloadSizeLimit(0L))
        assertFalse(exceedsPayloadSizeLimit(999_999L))
        assertFalse(exceedsPayloadSizeLimit(1_000_000L))
        assertTrue(exceedsPayloadSizeLimit(1_000_001L))

        assertFalse(exceedsPayloadSizeLimit(-1L, contentLengthHeader = null))
        assertFalse(exceedsPayloadSizeLimit(-1L, contentLengthHeader = ""))
        assertFalse(exceedsPayloadSizeLimit(-1L, contentLengthHeader = "   "))
        assertFalse(exceedsPayloadSizeLimit(-1L, contentLengthHeader = "abc"))
        assertFalse(exceedsPayloadSizeLimit(-1L, contentLengthHeader = "-1"))
        assertFalse(exceedsPayloadSizeLimit(-1L, contentLengthHeader = "0"))
        assertFalse(exceedsPayloadSizeLimit(-1L, contentLengthHeader = "1000000"))
        assertFalse(exceedsPayloadSizeLimit(-1L, contentLengthHeader = " 1000000 "))
        assertTrue(exceedsPayloadSizeLimit(-1L, contentLengthHeader = "1000001"))
        assertTrue(exceedsPayloadSizeLimit(-1L, contentLengthHeader = " 1000001 "))
        assertTrue(exceedsPayloadSizeLimit(1_000_001L, contentLengthHeader = "50"))
        assertTrue(exceedsPayloadSizeLimit(50L, contentLengthHeader = "1000001"))
    }

    @Test
    fun `BoundedCaptureSink omits body when zero bytes are written`() {
        val sink = BoundedCaptureSink()
        assertFalse(sink.overflowed)
        assertFalse(sink.isBufferReleased)
        assertEquals(0L, sink.bufferedByteCount)

        sink.write(Buffer(), 0L)
        assertFalse(sink.overflowed)
        assertFalse(sink.isBufferReleased)

        assertNull(sink.finish())
        assertTrue(sink.isBufferReleased)
        assertEquals(0L, sink.bufferedByteCount)

        val rawEmptySink = BoundedCaptureSink()
        rawEmptySink.write(Buffer(), 0L)
        assertSame(RawBodyCaptureResult.EmptyOrAborted, rawEmptySink.finishRawBytes())
        assertTrue(rawEmptySink.isBufferReleased)

        val rawBytesSink = BoundedCaptureSink()
        val helloBuffer = Buffer().writeUtf8("hello")
        rawBytesSink.write(helloBuffer, helloBuffer.size)
        val rawBytesResult = assertIs<RawBodyCaptureResult.Bytes>(rawBytesSink.finishRawBytes())
        assertContentEquals("hello".toByteArray(Charsets.UTF_8), rawBytesResult.bytes)
        assertTrue(rawBytesSink.isBufferReleased)

        val zeroCapOverflow = BoundedCaptureSink(maxBytes = 0)
        val oneByte = Buffer().writeUtf8("a")
        zeroCapOverflow.write(oneByte, oneByte.size)
        assertEquals(0L, oneByte.size)
        assertTrue(zeroCapOverflow.overflowed)
        assertTrue(zeroCapOverflow.isBufferReleased)
        assertEquals(BODY_TOO_LARGE_MARKER, zeroCapOverflow.finish())

        val rawOverflowSink = BoundedCaptureSink(maxBytes = 0)
        val overflowByte = Buffer().writeUtf8("a")
        rawOverflowSink.write(overflowByte, overflowByte.size)
        assertSame(RawBodyCaptureResult.Overflowed, rawOverflowSink.finishRawBytes())

        val negativeCap = BoundedCaptureSink(maxBytes = -1)
        assertTrue(negativeCap.overflowed)
        assertTrue(negativeCap.isBufferReleased)
        assertEquals(BODY_TOO_LARGE_MARKER, negativeCap.finish())
    }

    @Test
    fun `strict decoding rejects disallowed ASCII control chars and valid-UTF8 protobuf while preserving JSON`() {
        assertNull(decodeBodyBytesStrictly(ByteArray(0)))

        assertNull(decodeBodyBytesStrictly(byteArrayOf(0xC3.toByte(), 0x28.toByte())))
        assertNull(decodeBodyBytesStrictly(byteArrayOf(0x80.toByte())))
        assertNull(decodeBodyBytesStrictly(byteArrayOf(0xE2.toByte(), 0x82.toByte())))

        val disallowedCodes = (0x00..0x08).toList() + listOf(0x0B, 0x0C) + (0x0E..0x1F).toList() + listOf(0x7F)
        for (code in disallowedCodes) {
            val sample = "prefix${code.toChar()}suffix"
            assertTrue(
                containsDisallowedControlChars(sample),
                "Expected control code 0x${code.toString(16)} to be rejected",
            )
            assertNull(
                decodeBodyBytesStrictly(sample.toByteArray(Charsets.UTF_8)),
                "Expected decodeBodyBytesStrictly to reject 0x${code.toString(16)}",
            )
        }

        // Valid UTF-8 2-field protobuf login payload whose wire tags/lengths are ASCII control bytes.
        val protobufLoginHex =
            "0a0f616461406578616d706c652e636f6d121568756e746572322d636f72726563742d686f727365"
        val protobufBytes = hexToBytes(protobufLoginHex)
        val rawUtf8 = String(protobufBytes, Charsets.UTF_8)
        assertTrue(rawUtf8.contains("ada@example.com"))
        assertTrue(rawUtf8.contains("hunter2-correct-horse"))
        assertTrue(containsDisallowedControlChars(rawUtf8))
        assertNull(decodeBodyBytesStrictly(protobufBytes))

        val protobufSink = BoundedCaptureSink()
        val protobufBuffer = Buffer().write(protobufBytes)
        protobufSink.write(protobufBuffer, protobufBuffer.size)
        assertNull(protobufSink.finish())

        val allPrintableAscii = (0x20..0x7E).map { it.toChar() }.joinToString("")
        assertFalse(containsDisallowedControlChars(allPrintableAscii))
        assertEquals(
            allPrintableAscii,
            decodeBodyBytesStrictly(allPrintableAscii.toByteArray(Charsets.UTF_8)),
        )

        val rfc8259Json = "{\r\n\t\"note\": \"caf\u00e9\"\n}"
        assertFalse(containsDisallowedControlChars(rfc8259Json))
        assertEquals(rfc8259Json, decodeBodyBytesStrictly(rfc8259Json.toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun `BoundedCaptureSink captures exact 1000000 byte payload across multiple chunks`() {
        val sink = BoundedCaptureSink()
        val chunkA = "a".repeat(400_000)
        val chunkB = "b".repeat(400_000)
        val chunkC = "c".repeat(200_000)

        for (chunk in listOf(chunkA, chunkB, chunkC)) {
            val source = Buffer().writeUtf8(chunk)
            sink.write(source, source.size)
            assertEquals(0L, source.size)
        }
        sink.write(Buffer(), 0L)

        assertFalse(sink.overflowed)
        assertFalse(sink.isBufferReleased)
        assertEquals(1_000_000L, sink.bufferedByteCount)

        val result = sink.finish()
        assertNotNull(result)
        assertEquals(1_000_000, result.length)
        assertEquals(chunkA + chunkB + chunkC, result)
        assertTrue(sink.isBufferReleased)
        assertEquals(0L, sink.bufferedByteCount)
    }

    @Test
    fun `BoundedCaptureSink frees buffer immediately on byte 1000001 and skips subsequent writes`() {
        val sink = BoundedCaptureSink()

        val firstChunk = Buffer().writeUtf8("x".repeat(600_000))
        sink.write(firstChunk, firstChunk.size)
        assertEquals(0L, firstChunk.size)
        assertFalse(sink.overflowed)
        assertFalse(sink.isBufferReleased)
        assertEquals(600_000L, sink.bufferedByteCount)

        val secondChunk = Buffer().writeUtf8("y".repeat(400_000))
        sink.write(secondChunk, secondChunk.size)
        assertEquals(0L, secondChunk.size)
        assertFalse(sink.overflowed)
        assertFalse(sink.isBufferReleased)
        assertEquals(1_000_000L, sink.bufferedByteCount)

        val overflowByte = Buffer().writeUtf8("z")
        sink.write(overflowByte, overflowByte.size)
        assertEquals(0L, overflowByte.size)
        assertTrue(sink.overflowed)
        assertTrue(sink.isBufferReleased)
        assertEquals(0L, sink.bufferedByteCount)

        val trailingChunk = Buffer().writeUtf8("w".repeat(250_000))
        sink.write(trailingChunk, trailingChunk.size)
        assertEquals(0L, trailingChunk.size)
        assertTrue(sink.overflowed)
        assertTrue(sink.isBufferReleased)
        assertEquals(0L, sink.bufferedByteCount)

        val smallTrailingChunk = Buffer().writeUtf8("tail")
        sink.write(smallTrailingChunk, smallTrailingChunk.size)
        assertEquals(0L, smallTrailingChunk.size)
        assertEquals(0L, sink.bufferedByteCount)

        assertEquals(BODY_TOO_LARGE_MARKER, sink.finish())
    }

    @Test
    fun `BoundedCaptureSink honors charset and preserves bytes across BufferedSink close`() {
        val sink = BoundedCaptureSink()
        val latin1Bytes = "caf\u00e9".toByteArray(Charsets.ISO_8859_1)

        val buffered = sink.buffer()
        buffered.write(latin1Bytes)
        buffered.flush()
        buffered.close()

        assertFalse(sink.isBufferReleased)
        assertEquals(4L, sink.bufferedByteCount)
        assertEquals("caf\u00e9", sink.finish(Charsets.ISO_8859_1))
        assertTrue(sink.isBufferReleased)
    }

    @Test
    fun `BoundedCaptureSink does not pin oversized Okio segments for small chunks`() {
        val sink = BoundedCaptureSink()
        val chunk = "a".repeat(64)
        val count = 7800 // 499,200 bytes (< 1 MB)
        for (i in 0 until count) {
            val src = Buffer().writeUtf8(chunk)
            sink.copyFrom(src, src.size)
            src.clear()
        }
        val buffer = sink.javaClass.getDeclaredField("buffer").apply { isAccessible = true }.get(sink) as Buffer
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
        assertEquals(chunk.repeat(count), sink.finish())
    }

    @Test
    fun `scrubBody redacts all 11 keywords case-insensitively in priority order`() {
        val orderedKeywords =
            listOf(
                "password" to "PassWord",
                "secret" to "SeCrEt",
                "passwd" to "Passwd",
                "api_key" to "Api_Key",
                "apikey" to "ApiKey",
                "auth" to "AuTh",
                "credentials" to "CrEdEnTiAlS",
                "mysql_pwd" to "MySql_Pwd",
                "privatekey" to "PrivateKey",
                "private_key" to "Private_Key",
                "token" to "ToKeN",
            )
        assertEquals(11, orderedKeywords.size)

        for ((keyword, mixedCase) in orderedKeywords) {
            val upper = keyword.uppercase(Locale.ROOT)
            assertEquals(
                "[SessionRecording] Request body redacted as might contain: $keyword",
                scrubBody("""{"$keyword":"val"}""", isRequest = true),
            )
            assertEquals(
                "[SessionRecording] Request body redacted as might contain: $keyword",
                scrubBody("""{"$upper":"val"}""", isRequest = true),
            )
            assertEquals(
                "[SessionRecording] Response body redacted as might contain: $keyword",
                scrubBody("""{"$mixedCase":"val"}""", isRequest = false),
            )
        }

        // Non-substring adjacent pairs in reverse order prove priority order rather than text offset.
        val priorityPairs =
            listOf(
                "password" to "secret",
                "secret" to "passwd",
                "passwd" to "api_key",
                "api_key" to "apikey",
                "apikey" to "auth",
                "auth" to "credentials",
                "credentials" to "mysql_pwd",
                "mysql_pwd" to "privatekey",
                "privatekey" to "private_key",
                "private_key" to "token",
            )
        for ((higherPriority, lowerPriority) in priorityPairs) {
            assertEquals(
                "[SessionRecording] Request body redacted as might contain: $higherPriority",
                scrubBody("$lowerPriority and $higherPriority", isRequest = true),
            )
        }
    }

    @Test
    fun `scrubBody redacts valid Luhn credit cards across networks and formats`() {
        val validCards =
            listOf(
                "4111111111111111",
                "4012888888881",
                "5555555555554444",
                "2221000000000009",
                "2223003122003222",
                "2223 0031 2200 3222",
                "2223-0031-2200-3222",
                "2230000000000008",
                "2500000000000001",
                "2719000000000008",
                "2720000000000005",
                "2720999999999996",
                "6011111111111117",
                "6500000000000002",
                "378282246310005",
                "340000000000009",
                "30569309025904",
                "36000000000008",
                "3530111333300000",
                "213100000000001",
                "180000000000002",
                "4111 1111 1111 1111",
                "4111-1111-1111-1111",
                "99411111111111111199",
            )
        for (card in validCards) {
            assertEquals(
                "[SessionRecording] Request body redacted",
                scrubBody("""{"card":"$card"}""", isRequest = true),
                "Expected valid card '$card' to be redacted in request",
            )
            assertEquals(
                "[SessionRecording] Response body redacted",
                scrubBody("""{"card":"$card"}""", isRequest = false),
                "Expected valid card '$card' to be redacted in response",
            )
        }

        // Credit card check takes priority over keyword redaction.
        assertEquals(
            "[SessionRecording] Request body redacted",
            scrubBody("""{"password":"x","card":"4111111111111111"}""", isRequest = true),
        )
        assertEquals(
            "[SessionRecording] Response body redacted",
            scrubBody("""{"bad":"4111111111111112","good":"4111111111111111"}""", isRequest = false),
        )
        assertEquals(
            "[SessionRecording] Request body redacted",
            scrubBody("""{"note":"card1 4242 4242 4242 4242 3rd floor"}""", isRequest = true),
        )

        val nonRedactedInputs =
            listOf(
                """{"card":"4111111111111112"}""",
                """{"card":"4111 1111 1111 1112"}""",
                """{"card":"5555-5555-5555-4445"}""",
                """{"card":"2220000000000000"}""",
                """{"card":"2220999999999991"}""",
                """{"card":"2721000000000004"}""",
                """{"card":"2223003122003223"}""",
                """{"id":"abc4111111111111111def"}""",
                """{"id":"_4111111111111111"}""",
                """{"id":"4111111111111111_"}""",
            )
        for (input in nonRedactedInputs) {
            assertEquals(input, scrubBody(input, isRequest = true), "Expected '$input' not to be redacted")
        }
    }

    @Test
    fun `scrubBody redacts valid US SSNs and ignores invalid groups or identifier-wrapped runs`() {
        val redactedSsnPayloads =
            listOf(
                """{"ssn":"123-45-6789"}""",
                """{"ssn":"123456789"}""",
                "ssn=123-45-6789",
                "id_123-45-6789 ",
                " 123456789_end",
                "ref=a123-45-6789b&ssn=123-45-6789",
            )
        for (payload in redactedSsnPayloads) {
            assertEquals(
                "[SessionRecording] Request body redacted",
                scrubBody(payload, isRequest = true),
                "Expected '$payload' to be redacted as SSN",
            )
        }
        assertEquals(
            "[SessionRecording] Response body redacted",
            scrubBody("""{"note":"123-45-6789","city":"London"}""", isRequest = false),
        )
        assertEquals(
            "[SessionRecording] Response body redacted",
            scrubBody("""{"token":"abc","ssn":"123-45-6789"}""", isRequest = false),
        )

        val nonRedactedSsnPayloads =
            listOf(
                """{"ssn":"000-12-3456"}""",
                """{"ssn":"666-12-3456"}""",
                """{"ssn":"123-00-4567"}""",
                """{"ssn":"123-45-0000"}""",
                """{"ssn":"000123456"}""",
                """{"ssn":"666123456"}""",
                """{"ssn":"123004567"}""",
                """{"ssn":"123450000"}""",
                """{"phone":"1234567890"}""",
                """{"id":"a123-45-6789b"}""",
                """{"id":"A123456789Z"}""",
                """{"id":"_123-45-6789_"}""",
                """{"uuid":"550e8400-e29b-41d4-a716-a123456789bc"}""",
                """{"arabic":"١٢٣-٤٥-٦٧٨٩"}""",
            )
        for (payload in nonRedactedSsnPayloads) {
            assertEquals(payload, scrubBody(payload, isRequest = true), "Expected '$payload' not to be redacted")
        }
    }

    @Test
    fun `scrubBody preserves null, empty, and clean payloads unchanged`() {
        assertNull(scrubBody(null, isRequest = true))
        assertNull(scrubBody(null, isRequest = false))
        assertEquals("", scrubBody("", isRequest = true))

        val cleanJson = """{"count":42,"uuid":"550e8400-e29b-41d4-a716-446655440000"}"""
        assertEquals(cleanJson, scrubBody(cleanJson, isRequest = true))
        assertEquals(cleanJson, scrubBody(cleanJson, isRequest = false))
    }

    @Test
    fun `applyMaskCallback scrubs bodies by default when callback is null and honors scrub flags`() {
        val logger = TestLogger()
        val failureLogged = AtomicBoolean(false)

        val requestWithSecrets =
            PostHogCapturedNetworkRequest(
                url = "https://example.com/login",
                method = "POST",
                requestBody = """{"password":"123"}""",
                responseBody = """{"token":"abc"}""",
            )
        val scrubbed =
            applyMaskCallback(
                requestWithSecrets,
                callback = null,
                failureLogged = failureLogged,
                logger = logger,
            )
        assertSame(requestWithSecrets, scrubbed)
        assertEquals(
            "[SessionRecording] Request body redacted as might contain: password",
            scrubbed?.requestBody,
        )
        assertEquals(
            "[SessionRecording] Response body redacted as might contain: token",
            scrubbed?.responseBody,
        )

        val deniedHostMarkerRequest =
            PostHogCapturedNetworkRequest(
                url = "https://auth.segment.io/v1/batch",
                method = "POST",
                requestBody = "auth.segment.io is in deny list",
                responseBody = "auth.segment.io is in deny list",
            )
        val preservedMarkers =
            applyMaskCallback(
                deniedHostMarkerRequest,
                callback = null,
                failureLogged = failureLogged,
                logger = logger,
                scrubRequestBody = false,
                scrubResponseBody = false,
            )
        assertEquals("auth.segment.io is in deny list", preservedMarkers?.requestBody)
        assertEquals("auth.segment.io is in deny list", preservedMarkers?.responseBody)

        val mixedMarkerAndBody =
            PostHogCapturedNetworkRequest(
                url = "https://example.com/upload",
                method = "POST",
                requestBody = BODY_TOO_LARGE_MARKER,
                responseBody = """{"secret":"s3cr3t"}""",
            )
        val partiallyScrubbed =
            applyMaskCallback(
                mixedMarkerAndBody,
                callback = null,
                failureLogged = failureLogged,
                logger = logger,
                scrubRequestBody = false,
                scrubResponseBody = true,
            )
        assertEquals(BODY_TOO_LARGE_MARKER, partiallyScrubbed?.requestBody)
        assertEquals(
            "[SessionRecording] Response body redacted as might contain: secret",
            partiallyScrubbed?.responseBody,
        )

        // Real payload containing the same text is still scrubbed when scrub flags are true.
        val realPayloadWithDenyText =
            PostHogCapturedNetworkRequest(
                url = "https://example.com/echo",
                method = "POST",
                requestBody = "auth.segment.io is in deny list",
                responseBody = """{"ok":true}""",
            )
        val scrubbedRealPayload =
            applyMaskCallback(
                realPayloadWithDenyText,
                callback = null,
                failureLogged = failureLogged,
                logger = logger,
            )
        assertEquals(
            "[SessionRecording] Request body redacted as might contain: auth",
            scrubbedRealPayload?.requestBody,
        )
        assertEquals("""{"ok":true}""", scrubbedRealPayload?.responseBody)
    }

    @Test
    fun `applyMaskCallback skips default scrubber before and after user callback`() {
        val logger = TestLogger()
        val failureLogged = AtomicBoolean(false)
        val rawRequestBody = """{"author":"Ada","password":"secret"}"""
        val rawResponseBody = """{"author":"Grace","ssn":"123-45-6789"}"""
        val request =
            PostHogCapturedNetworkRequest(
                url = "https://example.com/books",
                method = "POST",
                statusCode = 200,
                requestBody = rawRequestBody,
                responseBody = rawResponseBody,
            )

        var observedRequestBody: String? = null
        var observedResponseBody: String? = null
        val result =
            applyMaskCallback(
                request,
                callback =
                    PostHogMaskCapturedNetworkRequest { captured ->
                        observedRequestBody = captured.requestBody
                        observedResponseBody = captured.responseBody
                        PostHogCapturedNetworkRequest(
                            url = captured.url,
                            method = captured.method,
                            statusCode = captured.statusCode,
                            requestHeaders = captured.requestHeaders,
                            responseHeaders = captured.responseHeaders,
                            requestBody = """{"author":"Ada"}""",
                            responseBody = """{"author":"Grace"}""",
                            timestamp = captured.timestamp,
                            duration = captured.duration,
                            transferSize = captured.transferSize,
                        )
                    },
                failureLogged = failureLogged,
                logger = logger,
            )

        assertEquals(rawRequestBody, observedRequestBody)
        assertEquals(rawResponseBody, observedResponseBody)
        assertNotNull(result)
        assertEquals("""{"author":"Ada"}""", result.requestBody)
        assertEquals("""{"author":"Grace"}""", result.responseBody)
        assertFalse(failureLogged.get())
        assertTrue(logger.messages.isEmpty())
    }

    @Test
    fun `hostDenyListMarker strips trailing dots from FQDN hosts`() {
        assertEquals("api.segment.io is in deny list", hostDenyListMarker("api.segment.io."))
        assertEquals("api.segment.io is in deny list", hostDenyListMarker("API.SEGMENT.IO..."))
        assertEquals("app.lr-ingest.io is in deny list", hostDenyListMarker("app.lr-ingest.io."))
        assertNull(hostDenyListMarker("..."))
    }

    @Test
    fun `scrubBody handles 1MB zero digit run quickly without redacting`() {
        val payload = "0".repeat(1_000_000)
        val startNs = System.nanoTime()
        val result = scrubBody(payload, isRequest = false)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertEquals(payload, result)
        assertTrue(elapsedMs < 250L, "Expected 1MB zero run scrub under 250ms, took ${elapsedMs}ms")
    }

    @Test
    fun `scrubBody redacts 19-digit Visa PANs and preserves Luhn-invalid and UUID values`() {
        assertEquals(
            "[SessionRecording] Request body redacted",
            scrubBody("""{"pan":"4479667352342682672"}""", isRequest = true),
        )
        assertEquals(
            "[SessionRecording] Response body redacted",
            scrubBody("""{"pan":"4479 6673 5234 2682 672"}""", isRequest = false),
        )
        assertEquals(
            "[SessionRecording] Request body redacted",
            scrubBody("""{"pan":"4479-6673-5234-2682-672"}""", isRequest = true),
        )
        val invalid = """{"pan":"4479667352342682673"}"""
        assertEquals(invalid, scrubBody(invalid, isRequest = false))

        val cardLikeUuid = """{"id":"41111111-1111-1111-a716-446655440000"}"""
        assertEquals(cardLikeUuid, scrubBody(cardLikeUuid, isRequest = false))
        val regularUuid = """{"optionId":"a2086e30-2564-40d2-b260-074641cd3b89"}"""
        assertEquals(regularUuid, scrubBody(regularUuid, isRequest = false))
    }

    private fun hexToBytes(hex: String): ByteArray {
        return ByteArray(hex.length / 2) { index ->
            val offset = index * 2
            hex.substring(offset, offset + 2).toInt(16).toByte()
        }
    }
}
