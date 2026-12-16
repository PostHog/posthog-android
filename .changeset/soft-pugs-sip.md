---
"posthog": patch
"posthog-android": patch
---

`getAllFeatureFlags()` now returns the flags cached from the previous session before the first flag load, and events and logs captured once that cache has loaded carry them.
