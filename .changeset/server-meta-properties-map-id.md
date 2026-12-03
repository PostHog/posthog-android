---
"posthog-server": minor
---

Read `posthog-meta.properties` on the classpath when `releaseIdentifier` isn't set, as `posthog-maven-plugin`, the `com.posthog.jvm` Gradle plugin or `posthog-cli jvm upload --meta-out` wrote it at build time. Exception frames carry its map id, and exception events carry its release id as `$release_id`, so PostHog reports the build's release. An explicit `releaseIdentifier` still wins, and then neither is read.
