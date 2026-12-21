---
"posthog": minor
"posthog-android": minor
---

Add `errorTrackingConfig.captureLowMemoryKills` (Android 11+, off by default). It captures a fatal `OutOfMemory` `$exception` when the system killed the app for low memory while the app was in the foreground, visible or perceptible. Background kills are ignored. Native crashes and low memory kills are now linked to the session and user of the process that died. An uncaught `OutOfMemoryError` now adds heap usage to its event, and the SDK keeps a small memory reserve that it frees so the event can still be captured.
