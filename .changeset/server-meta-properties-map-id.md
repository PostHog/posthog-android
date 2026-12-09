---
"posthog-server": minor
---

Read `posthog-meta.properties` on the classpath when `releaseIdentifier` isn't set, as `hog error-tracking process --kind jvm --meta-out` (hog 1.1.0 or newer) wrote it at build time. Exception frames carry its map id, and exception events carry its release id as `$release_id`, so PostHog reports the build's release. Other events don't carry it. An explicit `releaseIdentifier` still wins, and then neither is read.
