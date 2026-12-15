---
'posthog-android': patch
---

Fix ANRs on Android 13+ where reading network time blocked the main thread during `setup()` and touch handling
