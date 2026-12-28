---
"posthog-server": patch
---

Requeue the dequeued batch in PostHogMemoryQueue when a flush fails with an IOException (timeout, connection reset, DNS), instead of dropping it while the queue pauses for retry.
