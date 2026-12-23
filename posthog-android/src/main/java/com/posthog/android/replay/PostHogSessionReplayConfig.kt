package com.posthog.android.replay

import com.posthog.PostHogExperimental
import com.posthog.PostHogMaskCapturedNetworkRequest
import com.posthog.android.replay.internal.MAX_SCREENSHOT_SCALE
import com.posthog.android.replay.internal.MIN_SCREENSHOT_SCALE

/**
 * Android session replay capture options.
 *
 * Use this as `PostHogAndroidConfig.sessionReplayConfig` when enabling session replay through
 * `PostHogConfig.sessionReplay`.
 *
 * Windows that set `FLAG_SECURE` are recorded as a solid black frame, and their touches are not recorded.
 */
public class PostHogSessionReplayConfig
    @JvmOverloads
    constructor(
        /**
         * Enable masking of all text and text input fields
         * Defaults to true
         * When the project's mobile replay setting turns on text masking in remote config, masking stays on
         * even if this is false. Remote config never turns local masking off.
         */
        public var maskAllTextInputs: Boolean = true,
        /**
         * Enable masking of all images to a placeholder
         * Defaults to true
         * When the project's mobile replay setting turns on image masking in remote config, masking stays on
         * even if this is false. Remote config never turns local masking off.
         */
        public var maskAllImages: Boolean = true,
        /**
         * Enable capturing of logcat as console events
         * Defaults to true
         */
        public var captureLogcat: Boolean = true,
        /**
         * Throttling delay used to reduce the number of snapshots captured and reduce performance impact.
         * The lower the number, the more snapshots are captured and the higher the performance impact.
         * Defaults to 1000ms = 1s.
         */
        public var throttleDelayMs: Long = 1000,
        /**
         * Local sample rate for session recording, a value between 0.0 and 1.0.
         * When set, this takes precedence over the remote config sample rate.
         * `null` means no local override, so the SDK uses the remote config value.
         * Defaults to `null`.
         */
        public var sampleRate: Double? = null,
    ) {
        /**
         * Capture touch coordinates in session replay. Defaults to true.
         * Set before SDK setup. Runtime changes are not supported.
         * Screenshot and view capture are unaffected.
         * Touches inside views marked `ph-no-capture` or `postHogMask()` nodes are never recorded.
         * Disable this when other touch positions could reveal sensitive input, such as taps on
         * fields masked only by `maskAllTextInputs`.
         */
        public var captureTouches: Boolean = true

        /**
         * Verifies mask alignment for session replay screenshots.
         * This can preserve screenshots during pixel-only redraws, including continuously animated
         * content, but performs additional view hierarchy walks while a screenshot is captured.
         * Defaults to false. Windows with a Compose root always use the verified path regardless
         * of this flag, so setting it to false does not disable verification for them.
         */
        @PostHogExperimental
        public var verifyScreenshotMaskAlignment: Boolean = false

        /**
         * WebP compression quality for screenshots, clamped to 0..100. Defaults to 30.
         * Higher values generally retain more detail and produce larger payloads.
         * Compression is lossy, except on Android 10 (API 29), where the platform's legacy
         * WebP encoder uses lossless compression at quality 100.
         * Does not change screenshot resolution.
         */
        @PostHogExperimental
        @Volatile
        public var screenshotCompressionQuality: Int = 30
            set(value) {
                field = value.coerceIn(0, 100)
            }

        /**
         * Multiplier for the physical width and height of screenshot captures, clamped to 0.1..1.0.
         * `null` (default) captures one pixel per dp (1/density), so screens with a density of 1 or
         * less capture at full resolution. For example, 0.5 captures half the width and height.
         * Dimensions are rounded up to at least one pixel; the logical replay viewport is unchanged.
         * NaN and infinite values reset the scale to `null`.
         * Does not change compression quality or color mode.
         */
        @PostHogExperimental
        @Volatile
        public var screenshotScale: Float? = null
            set(value) {
                field = value?.takeIf { it.isFinite() }?.coerceIn(MIN_SCREENSHOT_SCALE, MAX_SCREENSHOT_SCALE)
            }

        /**
         * Pixel format used for screenshot captures. Defaults to [PostHogScreenshotColorMode.ARGB_8888]
         * to preserve alpha and color precision before lossy WebP compression.
         * [PostHogScreenshotColorMode.RGB_565] uses less bitmap memory but reduces color precision
         * and removes alpha, making transparent activity window regions appear black. In composed
         * scenes, dialogs use ARGB_8888 to preserve transparency. Devices that reject RGB_565 fall
         * back to ARGB_8888.
         */
        @PostHogExperimental
        @Volatile
        public var screenshotColorMode: PostHogScreenshotColorMode = PostHogScreenshotColorMode.ARGB_8888

        /**
         * Captures HTTP request and response headers on network requests recorded for session replay
         * by [com.posthog.PostHogOkHttpInterceptor]. Defaults to `false`.
         *
         * Requires both this option and header capture in the project's remote session replay
         * settings to be enabled, in addition to network timing capture and session replay staying
         * continuously active from request start until the record is placed in a replay batch.
         *
         * Header names are normalized to lowercase, multi-value headers are joined with `", "`, and
         * sensitive header values (such as authorization, cookies, API keys, tokens, secrets,
         * sessions, credentials, passwords, CSRF/XSRF tokens, forwarding headers, `location`,
         * AppCheck, and JWT headers) are replaced with `"redacted"` before
         * [maskCapturedNetworkRequest] runs.
         */
        @Volatile
        public var captureNetworkHeaders: Boolean = false

        /**
         * Captures HTTP request and response bodies on network requests recorded for session replay
         * by [com.posthog.PostHogOkHttpInterceptor]. Defaults to `false`.
         *
         * Requires both this option and body capture in the project's remote session replay settings
         * to be enabled, in addition to network timing capture and session replay staying
         * continuously active from request start until the record is placed in a replay batch.
         *
         * Binary, protobuf/gRPC, `text/event-stream`, undecoded compressed, invalid-text, and
         * non-whitespace ASCII control-character bodies, one-shot or duplex request bodies, and
         * streamed response bodies closed before completion are skipped. Denied analytics and
         * monitoring hosts record a deny-list marker, and bodies over `1,000,000` bytes record a
         * size-limit marker without truncating. When [maskCapturedNetworkRequest] is `null`, a
         * default scrubber redacts bodies matching payment card numbers, US Social Security numbers,
         * or common secret keywords.
         */
        @Volatile
        public var captureNetworkBodies: Boolean = false

        /**
         * Optional callback to inspect, redact, or drop each network request recorded for session
         * replay by [com.posthog.PostHogOkHttpInterceptor]. Defaults to `null`.
         *
         * Runs off the application's HTTP thread on a bounded serial background queue after mandatory
         * cleaning (own-ingestion and WebSocket filtering, URL credential and `#fragment` stripping,
         * sensitive header redaction, body eligibility checks, host deny-list replacement, and the
         * `1,000,000`-byte body cap). Setting this callback replaces the default body keyword and
         * pattern scrubber, and mandatory content cleaning is not re-applied to the returned value
         * (runtime capture and lifecycle gates are re-checked after it returns).
         *
         * Return a [com.posthog.PostHogCapturedNetworkRequest] to record it, or return `null` to drop
         * the network record from the replay. Uncaught exceptions from this callback are caught and
         * drop the record.
         */
        @Volatile
        public var maskCapturedNetworkRequest: PostHogMaskCapturedNetworkRequest? = null
    }
