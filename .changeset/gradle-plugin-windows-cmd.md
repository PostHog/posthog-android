---
"posthog-android-gradle-plugin": patch
---

On Windows, when the upload tasks run the CLI through `cmd`, as they do for the `hog.cmd` launcher that npm installs, they refuse a CLI path or an argument that `cmd` would change, such as one with `&` and no space, one with `%NAME%` in it, or a CLI path with a space next to an argument with a space, instead of running it. A path with a space, such as a OneDrive folder named after a company with `&` in it, still runs, because `cmd` reads the characters inside its quotes as they are. A `hog.exe` runs directly and takes any argument. The tasks start `cmd.exe` from System32 by its full path, and run the `hog.exe` of the npm package behind a `hog.cmd` on `PATH`, or else that `hog.cmd` by its full path, so a `cmd.exe` or `hog.cmd` in the project directory never runs instead.
