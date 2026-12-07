---
"posthog-android-gradle-plugin": minor
---

`com.posthog.jvm` uploads the ProGuard or R8 mapping of an obfuscated build with its sources. Set `proguardTask`, `proguardMapping` and `proguardJar`, and the upload runs after that task and writes `posthog-meta.properties` into the obfuscated jar, so PostHog deobfuscates each frame before it shows its code. Needs hog 1.2.0 or newer.
