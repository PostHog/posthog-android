---
"posthog-android-gradle-plugin": patch
---

On Windows, run the `posthog-cli.exe` that the npm package installs, instead of its `posthog-cli.cmd` launcher, so that arguments no longer pass through `cmd`. When only the launcher can run, the upload tasks refuse a CLI path or an argument that `cmd` would change, such as one with `&` or `%` in it, or a CLI path with a space next to an argument with a space, instead of running it. A configured `posthog-cli.exe` or `posthog-cli.cmd` name is now found on `PATH`.
