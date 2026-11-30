---
"posthog": patch
"posthog-android": patch
---

Expose the SDK's gzip helper to the PostHog React Native plugin as `@PostHogInternal`, so React Native capture requests are compressed with the same code.
