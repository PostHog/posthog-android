---
"posthog": patch
---

Route `GzipRequestInterceptor` through the shared gzip helper so request and React Native compression use one code path.
