---
"posthog-server": patch
---

Keep events queued and retry them when capture answers 429 (rate limited) or keeps answering 408 (timeout). Before, the whole batch was dropped.
