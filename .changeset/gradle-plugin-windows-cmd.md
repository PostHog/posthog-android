---
"posthog-android-gradle-plugin": patch
---

On Windows, when the upload tasks run the CLI through `cmd`, as they do for the `hog.cmd` launcher that npm installs, they refuse a CLI path or an argument that `cmd` would change, such as one with `&` or `%` in it, or a CLI path with a space next to an argument with a space, instead of running it. A `hog.exe` runs directly and takes any argument.
