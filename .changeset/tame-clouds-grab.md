---
"posthog-server": patch
"posthog-server-openfeature": patch
---

Send the events still queued when the app exits without calling `close()`, or while `close()` is still running. This works for a normal exit, `System.exit`, SIGTERM, SIGINT and an uncaught exception on the main thread. The exit code doesn't change. If PostHog can't be reached, the exit can take up to 5 seconds longer. `close()` now also waits for a flush that is already running and then sends the rest, where it used to drop those events.
