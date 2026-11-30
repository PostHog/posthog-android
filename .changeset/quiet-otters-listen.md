---
"posthog": minor
"posthog-android": minor
---

Session replay now also masks all text and all images when the project setting in remote config turns them on (sessionRecording.masking.mobile.maskAllText and maskAllImages). The app config can still mask more; the project setting never turns masking off. Flutter apps get this once posthog-flutter reads the resolved masking flags.
