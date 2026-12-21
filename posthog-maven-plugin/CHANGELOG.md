# posthog-maven-plugin

## 0.1.1

### Patch Changes

- e43eb5a: testing release

## 0.1.0

### Minor Changes

- e384f2d: Upload the ProGuard or R8 mapping of an obfuscated build with its sources. Set `proguardMapping` and bind the `upload-sources` goal to the `package` phase after ProGuard, and the goal writes `posthog-meta.properties` into the obfuscated jar (`proguardJar`), so PostHog deobfuscates each frame before it shows its code. Needs hog 1.2.0 or newer.
- e384f2d: Add `posthog-maven-plugin` with an `upload-sources` goal. It runs `hog error-tracking process --kind jvm` to upload the project's sources and writes the id they were uploaded under and the id of the build's release into `posthog-meta.properties`, so error tracking shows source code on the frames of exceptions `posthog-server` captures, and reports the build's release. By default only a CI build of an application module uploads, and a missing or outdated hog, missing credentials or a failed upload only logs a warning. Set `requireUpload` to upload from every build and fail it when the upload can't run, also when Maven runs offline.
