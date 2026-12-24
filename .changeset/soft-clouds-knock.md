---
"posthog": minor
"posthog-android": minor
---

Add opt-in session replay network header and body capture (`captureNetworkHeaders`, `captureNetworkBodies`, and `maskCapturedNetworkRequest` on `PostHogSessionReplayConfig`, plus `PostHogCapturedNetworkRequest` and `PostHogMaskCapturedNetworkRequest`, off by default and requiring matching project settings), strip `#fragment` from recorded network URLs, and drop unbatched network items across `stopSessionReplay()`.
