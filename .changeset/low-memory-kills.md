---
"posthog": minor
"posthog-android": minor
---

Add `errorTrackingConfig.captureLowMemoryKills` (Android 11+, off by default, SDK setting only: it does not depend on remote config or `autoCapture`). It captures a fatal `OutOfMemory` `$exception` when the system killed the app because the device was low on memory, while the app was in the foreground, visible or perceptible. Background kills are ignored. The event carries the app's memory at the last memory warning (`$memory_footprint_bytes`, `$memory_available_bytes`, `$memory_pressure`, `$memory_pressure_events`, `$memory_pressure_at`, named like the iOS SDK's) and its memory when it was killed (`$app_exit_rss_bytes`, `$app_exit_pss_bytes`). While it is on, native crashes and low memory kills are linked to the user of the run that died, and to its session if one was active. A low memory kill is only sent when that run saved its user. Native crash and low memory kill events no longer carry the current run's `$exception_steps`, and an event from another user's run no longer carries the current user's registered properties, groups, feature flags or screen name.
