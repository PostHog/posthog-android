---
"posthog-maven-plugin": minor
---

Upload the ProGuard or R8 mapping of an obfuscated build with its sources. Set `proguardMapping` and bind the `upload-sources` goal to the `package` phase after ProGuard, and the goal writes `posthog-meta.properties` into the obfuscated jar (`proguardJar`), so PostHog deobfuscates each frame before it shows its code. Needs hog 1.2.0 or newer.
