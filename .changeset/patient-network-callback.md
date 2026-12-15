---
'posthog-android': patch
---

Fix an ANR on Android where `setup()` waited on the main thread while registering for network changes
