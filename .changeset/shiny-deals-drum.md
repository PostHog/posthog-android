---
"posthog": patch
"posthog-android": patch
---

Limit session replay network records from React Native waiting to be processed to 16 MB of bodies, 32 records with headers or bodies, and 1,024 timing-only records, and drop new records past those limits.
