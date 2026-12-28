---
"posthog": patch
"posthog-android": patch
---

Limit session replay network bodies waiting to be written to disk to 16 MB: past it, `PostHogOkHttpInterceptor` drops new records with bodies and React Native sends them without bodies.
