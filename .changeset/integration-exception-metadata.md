---
"posthog": patch
"posthog-server": patch
---

Let SDK integrations set the mechanism and handled state of an exception, and skip one the app already captured itself. With `captureUncaughtExceptions`, the server SDK no longer sends an exception again that the app captured itself and that then ends a worker thread.
