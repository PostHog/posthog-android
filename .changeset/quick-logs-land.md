---
"posthog": patch
"posthog-android": patch
---

Session replay sends console logs and network requests right away again, together with any touches still waiting to be sent, instead of holding them for up to 2 seconds. Only touches are batched. When the app crashes with an uncaught exception, the touches still waiting are sent to the replay queue before the crash is flushed, waiting at most 300 ms. Native crashes, ANRs and the process being killed still lose them.
