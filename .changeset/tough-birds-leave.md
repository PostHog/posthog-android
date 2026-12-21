---
"posthog": patch
"posthog-android": patch
---

Session replay network timing now follows the remote `capturePerformance` value strictly: it is off until a remote config (cached or new) is loaded, `true` turns it on, a missing or invalid value turns it off, and `reset()` keeps it.
