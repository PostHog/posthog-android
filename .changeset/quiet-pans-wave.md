---
"posthog": patch
"posthog-android": patch
---

Move the R8 keep rules for the event and feature flag models, Gson and OkHttp from the `posthog-android` AAR into the `com.posthog:posthog` jar (`META-INF/proguard/posthog.pro`), next to the classes they keep. The AAR now ships only the Android rules. The OkHttp rules were in the AAR twice and are now in the jar once. A JVM app that shrinks `com.posthog:posthog` or `posthog-server` with R8 or the ProGuard Gradle plugin now gets these rules too.
