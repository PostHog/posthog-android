---
"posthog": patch
"posthog-android": patch
---

Limit session replay network bodies waiting to be written to disk to 16 MB: past it, new network records with bodies are dropped whole.
