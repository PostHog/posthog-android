---
"posthog": patch
---

Session replay state for hybrid SDKs now has `headersDisableGeneration` and `bodyDisableGeneration`, so network headers and bodies are left out when their capture was turned off remotely while the request was running, even if it was turned on again before it finished.
