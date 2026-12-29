---
"posthog": patch
"posthog-android": patch
---

Start session replay once the first remote config allows it when `startSessionReplay()` was called before it arrived with `sessionReplay` set to `false`, instead of dropping the request.
