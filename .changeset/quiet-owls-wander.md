---
"posthog": patch
"posthog-android": patch
---

Drop a `/flags` response that was still in flight when `reset()` ran, so the new identity is no longer served or persisted the previous identity's flags. A reload queued before `reset()` is also skipped.
