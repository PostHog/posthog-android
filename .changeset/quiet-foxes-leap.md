---
"posthog": patch
"posthog-android": patch
---

End session replay network item `duration` when the response body is fully read or closed (or at the response headers when there is no body to read), skip unread or unclosed bodies, and omit `transferSize` on early close or read failure.
