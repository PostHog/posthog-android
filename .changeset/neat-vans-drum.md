---
'posthog-android-gradle-plugin': patch
---

Fix every build getting the same ProGuard map ID on AGP 9.4+ with core library desugaring, which kept crashes from being matched to their own mapping. Builds that differ only in the desugaring library version now get their own ID too. The build now fails if the mapping file is missing or empty instead of shipping an ID that can't be used.
