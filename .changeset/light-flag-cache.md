---
'posthog': patch
'posthog-android': patch
---

Fix slow `setup()` and ANRs on Android when many feature flag payloads are cached, unless setup reads a flag for session replay (a linked flag or v2 trigger groups) or a cached survey
