---
"posthog-maven-plugin": minor
---

Add `posthog-maven-plugin` with an `upload-sources` goal. It runs `posthog-cli jvm upload` to upload the project's sources and writes the id they were uploaded under and the id of the build's release into `posthog-meta.properties`, so error tracking shows source code on the frames of exceptions `posthog-server` captures, and reports the build's release. By default only a CI build of an application module uploads, and a missing `posthog-cli`, missing credentials or a failed upload only logs a warning. Set `requireUpload` to upload from every build and fail it when the upload can't run.
