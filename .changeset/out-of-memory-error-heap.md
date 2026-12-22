---
"posthog": minor
"posthog-android": minor
"posthog-server": minor
---

An uncaught `OutOfMemoryError` now adds `$heap_used_bytes`, `$heap_max_bytes` and `$heap_total_bytes` to its `$exception` event, and the SDK keeps a small memory reserve that it frees when one arrives, so the event can still be built.
