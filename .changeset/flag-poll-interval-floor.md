---
'posthog-server': minor
---

Local evaluation `pollIntervalSeconds` now has a 5 second minimum: lower and negative values are raised to 5 seconds and a warning is logged. Set it to `0` to disable recurring polling. Flag definitions still load once at startup, and `reloadFeatureFlags()` still fetches them. With polling disabled, a warning says that definitions refresh only through `reloadFeatureFlags()`, and if the initial load failed, flag reads retry it with a backoff that starts at 5 seconds and doubles up to 60 seconds, instead of on every read.

**Breaking changes:**

- `pollIntervalSeconds = 0`, or a negative value, used to make the poller fail to start, so definitions loaded on the first flag read instead. `0` now loads definitions at startup in the background, disables recurring polling, and retries a failed load on flag reads after a backoff of 5 to 60 seconds. A negative value is raised to 5 seconds.
- `pollIntervalSeconds` from 1 to 4 used to poll at that rate. It now polls every 5 seconds and logs a warning.
