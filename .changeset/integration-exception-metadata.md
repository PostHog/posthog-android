---
"posthog": patch
"posthog-server": patch
---

Let SDK integrations set the mechanism and handled state of an exception, and skip one that was already captured. With `captureUncaughtExceptions`, the server SDK no longer sends an exception again that the app captured itself and that then ends a worker thread.
