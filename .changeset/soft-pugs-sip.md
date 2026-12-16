---
"posthog": patch
"posthog-android": patch
---

`getAllFeatureFlags()` now returns the flags cached from the previous session before the first flag load, and events and logs captured once that cache has loaded carry them. It returns `null` instead of an empty list when no flags are cached, and a session replay linked flag is now checked against the cached flags until the first flag load, so replay can start before it.
