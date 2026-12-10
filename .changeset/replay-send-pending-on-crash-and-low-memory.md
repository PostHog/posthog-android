---
"posthog": patch
"posthog-android": patch
---

With `sessionReplay` enabled, session replay now sends the touches still waiting in a batch when the app crashes, even without exception autocapture, and when the system reports critical memory pressure (Android 13 and lower), so the replay leading up to a crash or a low-memory kill isn't lost.
