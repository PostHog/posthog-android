---
'posthog': patch
'posthog-android': patch
---

Fix slow `setup()` and ANRs on Android when many feature flag payloads are cached, unless session replay uses a linked flag or v2 trigger groups
