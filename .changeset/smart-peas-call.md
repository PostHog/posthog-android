---
"posthog": patch
"posthog-android": patch
---

Fix flags from a `/flags` response being lost from memory and from the cache when session replay has a linked flag, on the first load and after `reset()`.
