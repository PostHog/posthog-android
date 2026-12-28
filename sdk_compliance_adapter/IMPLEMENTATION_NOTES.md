# PostHog Android SDK Compliance Adapter - Implementation Notes

## Overview

This directory contains the compliance test adapter for the PostHog Android SDK. The adapter wraps the SDK and exposes a standardized HTTP API for automated compliance testing.

## Architecture

### Components

1. **adapter.kt** - Ktor-based HTTP server that implements the compliance adapter API
2. **TrackingInterceptor** - OkHttp interceptor that monitors HTTP requests made by the SDK
3. **AdapterState** - Tracks captured events, sent events, retries, and request metadata
4. **Docker** - Containerized build and runtime environment

### Key Implementation Details

#### HTTP Request Tracking

The adapter uses a custom OkHttpClient with a `TrackingInterceptor` that:
- Intercepts all HTTP requests to the `/i/v1/analytics/events` endpoint
- Parses request bodies to extract event UUIDs using regex
- Tracks request count, status codes, retry attempts (`PostHog-Attempt` minus one), and event counts
- Updates adapter state with request metadata

#### Event UUID Tracking

Events are tracked using two mechanisms:
1. **beforeSend hook** - Captures UUIDs as events are queued
2. **HTTP interceptor** - Extracts UUIDs from outgoing HTTP requests

This dual approach ensures UUIDs are available immediately when events are captured AND verified when actually sent.

#### SDK Configuration

The adapter configures the PostHog SDK for optimal testing:
- `flushAt = 1` - Send events immediately (or as configured)
- `flushIntervalSeconds` - Fast flush intervals for tests
- `personProfiles = ALWAYS` - The harness never identifies and expects person processing on unless an event opts out
- `debug = true` - Enable logging
- `httpClient` - Custom OkHttpClient with tracking interceptor

## SDK Modifications Required

To enable HTTP request tracking, the following changes were made to the core SDK:

### PostHogConfig.kt

Added optional `httpClient` parameter:

```kotlin
public var httpClient: okhttp3.OkHttpClient? = null
```

This allows test adapters to inject a custom OkHttpClient with interceptors.

### PostHogApi.kt

Modified to use injected client if provided:

```kotlin
private val client: OkHttpClient =
    config.httpClient ?: OkHttpClient.Builder()
        .proxy(config.proxy)
        .addInterceptor(GzipRequestInterceptor(config))
        .build()
```

Note: When providing a custom httpClient, the SDK uses it as-is without adding the gzip interceptor. The custom client is responsible for its own configuration.

**These changes are backward compatible** - existing code works unchanged.

## Development workflow

See [CONTRIBUTING.md](CONTRIBUTING.md) for local build and compliance test commands.

## SDK Type

The Android SDK advertises `capture_v1`, `capture_ai_v1`, `encoding_gzip`, `event_options`, `generated_payloads`, `log_capture`, `property_layers`, `fail_open`, `flags_response_v4` and `feature_flag_payloads`:
- Endpoints: `POST /i/v1/analytics/events` (`/capture`) and `POST /i/v1/ai/events` (`/capture_ai`)
- Format: `{created_at: "...", batch: [{event}, {event}]}` with the project token in an `Authorization: Bearer` header

Tests run with `--sdk-type server` flag; the harness selects the `capture_v1` and `capture_ai_v1` suites from the capabilities.

## API Endpoints

The adapter implements the standard compliance adapter API:

- `GET /health` - Health check with SDK version info
- `POST /init` - Initialize SDK with config
- `POST /capture` - Capture a single event
- `POST /capture_ai` - Capture a single AI event through `captureAi`
- `POST /flush` - Force flush all pending events
- `GET /state` - Get adapter state for assertions
- `POST /reset` - Reset SDK and adapter state

See [test-harness CONTRACT.yaml](https://github.com/PostHog/posthog-sdk-test-harness/blob/main/CONTRACT.yaml) for full API spec.

## Testing Philosophy

The adapter tests the **core PostHog SDK** (`:posthog` module) which contains:
- All HTTP communication logic
- Retry behavior with exponential backoff
- Event batching and queueing
- Error handling

The `:posthog-android` module is a thin wrapper that adds Android-specific features (lifecycle tracking, etc.) but doesn't change the core compliance behavior.

## Known Limitations

## References

- [Test Harness Repository](https://github.com/PostHog/posthog-sdk-test-harness)
- [Browser SDK Adapter](https://github.com/PostHog/posthog-js/tree/main/compliance/browser) - Reference implementation
- [Adapter Guide](https://github.com/PostHog/posthog-sdk-test-harness/blob/main/ADAPTER_GUIDE.md)
- [Contract Specification](https://github.com/PostHog/posthog-sdk-test-harness/blob/main/CONTRACT.yaml)
