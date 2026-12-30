# Getting started

The Android SDK runs in Android apps.

To send your first event, add the dependency, then call `PostHogAndroid.setup` once in `Application.onCreate` with your project token and host from your [project settings](https://app.posthog.com/project/settings).

After `setup`, PostHog captures app lifecycle events, such as `Application Opened`, by itself. Use `capture` for your own events.

The SDK supports Android 6.0 (API level 23) and newer. Add it to your app's `build.gradle.kts`:

```kotlin
dependencies {
    implementation("com.posthog:posthog-android:4.+")
}
```

Initialize it once, in `Application.onCreate`:

```kotlin
val config = PostHogAndroidConfig("<ph_project_token>", host = "<ph_client_api_host>")
PostHogAndroid.setup(this, config)
```

Versions before 3.72.0 take `apiKey` instead of `projectToken`.

Capture an event and identify the user:

```kotlin
PostHog.capture("button_clicked", properties = mapOf("plan" to "pro"))
PostHog.identify("user-123", userProperties = mapOf("email" to "max@example.com"))
```

Flush queued events before the app process ends:

```kotlin
PostHog.flush()
PostHog.close()
```

Every `PostHog.*` method below is also available on the instance that `PostHogAndroid.with(context, config)` returns.

## Offline behavior

The SDK keeps capturing events while the device is offline. It stores them in a queue in the device's file storage and sends them when the device is online again.

- `maxQueueSize` sets the maximum queue size. When the queue is full, the SDK deletes the oldest event first.
- The SDK sends queued events when the app restarts and the device is online.
- If you call `flush()` while the device is offline, it returns early and sends nothing.
- `pushNotificationSubscriptionMaxRetries` limits only push-notification subscription retries, not event delivery.

## Connect requests to backend events

Set `tracingHeaders` and install `PostHogOkHttpInterceptor` on each `OkHttpClient` whose requests should carry PostHog context. This links requests to backend events, errors and LLM traces captured by a server-side PostHog SDK.

```kotlin
import com.posthog.PostHogOkHttpInterceptor
import com.posthog.android.PostHogAndroid
import com.posthog.android.PostHogAndroidConfig
import okhttp3.OkHttpClient

val config = PostHogAndroidConfig("<ph_project_token>", host = "<ph_client_api_host>").apply {
    tracingHeaders = listOf("api.example.com")
}
PostHogAndroid.setup(this, config)

val httpClient = OkHttpClient.Builder()
    .addInterceptor(PostHogOkHttpInterceptor())
    .build()
```

Use exact hostnames, with no protocol, path, port or wildcard subdomain. Matching requests include `X-POSTHOG-DISTINCT-ID` and `X-POSTHOG-SESSION-ID` only when their values are available.

With session replay, the interceptor also records network timing. The SDK's own ingestion requests and WebSocket upgrades are not recorded, and the user name, password and `#fragment` are removed from the recorded URL. `duration` ends when the response body is fully read or closed (or at the response headers when there is no body to read), so a body the app never reads or closes is not recorded. `transferSize` is omitted on an early close or mid-body read failure.

To include request and response headers or bodies in session replay, turn on the matching options on `config.sessionReplayConfig` and enable header or payload capture in your PostHog project settings:

```kotlin
import com.posthog.PostHogMaskCapturedNetworkRequest

config.sessionReplayConfig.captureNetworkHeaders = true
config.sessionReplayConfig.captureNetworkBodies = true
config.sessionReplayConfig.maskCapturedNetworkRequest = PostHogMaskCapturedNetworkRequest { request ->
    if (request.url.contains("/login")) null else request
}
```

Both options default to `false` and require network timing capture to be active and session replay to stay continuously active from request start until the record is batched. Sensitive headers (including `Authorization`, cookies, API keys, CSRF tokens, `Location`, AppCheck, and JWT headers) are replaced with `"redacted"`; binary, protobuf/gRPC, `text/event-stream`, undecoded compressed, invalid-text, and non-whitespace ASCII control-character bodies, as well as one-shot or duplex request bodies, are skipped; denied analytics hosts and bodies over 1,000,000 bytes are replaced with placeholder markers; and a default scrubber redacts common secret keywords, payment card numbers, and US Social Security numbers when `maskCapturedNetworkRequest` is not set. Post-copy redaction and `maskCapturedNetworkRequest` run off the HTTP thread on a serial background queue that holds at most 32 pending records (1,024 for records without headers, bodies, or a mask callback); React Native records with a body share the same 32 slots. Captured bodies, including those from React Native, count toward a shared limit of 16,000,000 bytes until they are written to disk, so a slow replay upload can use it up. A record whose bodies don't fit, before or after masking, is dropped whole, including its timing. The byte limit never drops a request without a body, but any request past the pending-record limits above is dropped. Setting `maskCapturedNetworkRequest` replaces the default body scrubber; returning `null` drops the record. Because `PostHogOkHttpInterceptor` runs as an OkHttp application interceptor, headers added later by OkHttp internals (such as `Content-Length` from `RequestBody`, `Cookie` from a `CookieJar`, `Accept-Encoding`, `Host`, and the default `User-Agent`) and requests made outside the configured `OkHttpClient` are not captured; `Content-Type` from `RequestBody.contentType()` is captured when no explicit `Content-Type` header is set. When `captureNetworkBodies` is enabled, eligible streaming and multipart `RequestBody` instances are wrapped passively during `writeTo` (immutable `FormBody` instances are read without wrapping), so register `PostHogOkHttpInterceptor` as the last application interceptor (after any interceptor inspecting concrete `RequestBody` subclasses like `MultipartBody`). When no retry or redirect changes the request, `response.request` is restored to the original request for callers and upstream application interceptors; when an `Authenticator`, network interceptor, or body-preserving redirect rebuilds the request, `response.request.body` is unwrapped back to the original `RequestBody` while preserving the final URL, method, headers, and tags. OkHttp network interceptors (`addNetworkInterceptor`) and `Authenticator`s themselves still observe the wrapped `RequestBody` on non-`FormBody` requests while `captureNetworkBodies` is enabled.

## Permissions

The SDK declares `android.permission.INTERNET` and `android.permission.ACCESS_NETWORK_STATE`, and Android's manifest merger adds them to your app. It doesn't declare or need an Android `Service`.

## Google Play Data safety form

Releasing on Google Play? See [what the store asks for](https://posthog.com/docs/session-replay/mobile#app-store-and-google-play-requirements), including which data types to declare for PostHog.

## Older versions

These docs cover version 4.x.x. To check your version, look at the `com.posthog:posthog-android` line in your Gradle files, or run `./gradlew dependencies` and search for `posthog-android`.

If you use version 3.x.x, see the [3.x.x reference](https://posthog.com/docs/libraries/android/3.x.x). To upgrade, follow the [migration guide](https://posthog.com/docs/libraries/android/migration).
