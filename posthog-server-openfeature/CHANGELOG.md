## Next

## 0.1.5

### Patch Changes

- 5276f00: Send the events still queued when the app exits without calling `close()`, or while `close()` is still running. This works for a normal exit, `System.exit`, SIGTERM, SIGINT and an uncaught exception on the main thread. The exit code doesn't change. If PostHog can't be reached, the exit can take up to 5 seconds longer. `close()` now also waits for a flush that is already running and then sends the rest, where it used to drop those events.

## 0.1.4

### Patch Changes

- e43eb5a: testing release

## 0.1.3

### Patch Changes

- b3afe48: Treat failed detailed feature flag records as unavailable values and payloads, independently of response-wide errors. Preserve successful cached values on errored client refreshes and same-context local decisions during server fallback. Report failed direct reads as evaluation failures without tracking caller defaults as evaluated responses.

## 0.1.2

### Patch Changes

- 6a80525: Avoid unnecessary Calendar allocations when reading device-clock timestamps.

## 0.1.1

### Patch Changes

- fb584fd: Upgrade OkHttp to 4.12.1 to block compromised eMudhra intermediate certificates.

## 0.1.0

### Minor Changes

- 4580464: Add `PostHogProvider`, an OpenFeature provider for the PostHog server-side JVM SDK
