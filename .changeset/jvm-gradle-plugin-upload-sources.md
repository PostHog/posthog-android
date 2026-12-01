---
"posthog-android-gradle-plugin": minor
---

Add the `com.posthog.jvm` plugin for server JVM applications. Its `uploadPostHogJvmSources` task runs `posthog-cli jvm upload` to upload the `main` sources and writes the id they were uploaded under and the id of the build's release into `posthog-meta.properties` in the `main` resources, so error tracking shows source code on the frames of exceptions `posthog-server` captures, and reports the build's release. The upload also includes the sources that annotation processors generate, and uploads UTF-8 copies of Java sources that `compileJava` reads in another encoding. By default only a CI build uploads, and not offline or in a `java-library` project, and a missing `posthog-cli`, missing credentials or a failed upload only logs a warning. Set `posthog { requireUpload = true }` to upload from every build and fail it when the upload can't run.
