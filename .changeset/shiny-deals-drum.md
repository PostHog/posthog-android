---
"posthog": patch
"posthog-android": patch
---

Limit session replay network bodies held in memory to 16 MB until they are written to disk, for `PostHogOkHttpInterceptor` and React Native, and cap waiting React Native records at 32 with a body and 1,024 without one, dropping new records past a limit.
