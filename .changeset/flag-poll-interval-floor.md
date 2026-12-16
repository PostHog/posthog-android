---
'posthog-server': minor
---

Local evaluation `pollIntervalSeconds` now has a 5 second minimum: lower and negative values are raised to 5 seconds and a warning is logged. Set it to 0 to disable recurring polling; flag definitions still load once at startup and `reloadFeatureFlags()` still fetches.
