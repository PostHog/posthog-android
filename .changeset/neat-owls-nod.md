---
"posthog": patch
"posthog-android": patch
---

Narrow the R8 keep rules for session replay and surveys to the classes Gson reads and writes, so R8 can shrink and obfuscate the rest of both packages. The rules now ship in the `com.posthog:posthog` jar next to the classes they keep.
