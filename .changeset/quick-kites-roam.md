---
"posthog": patch
"posthog-android": patch
---

A feature flag read or a session replay linked flag report while the SDK is opted out no longer marks the flag value as reported, so the first read after `optIn()` sends `$feature_flag_called`. The same holds for a linked flag report made while the SDK is disabled, during a `setup()` after `close()`.
