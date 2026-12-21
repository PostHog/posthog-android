---
"posthog": minor
"posthog-android": minor
---

Add `errorTrackingConfig.captureLowMemoryKills` (Android 11+, off by default, SDK setting only: it does not depend on remote config or `autoCapture`). It captures a fatal `OutOfMemory` `$exception` when the system killed the app for low memory while the app was in the foreground, visible or perceptible. Background kills are ignored. The event carries the app's memory at the last memory warning (`$memory_footprint_bytes`, `$memory_available_bytes`, `$memory_pressure`, `$memory_pressure_events`, `$memory_pressure_at`, named like the iOS SDK's) and its memory when it was killed (`$app_exit_rss_bytes`, `$app_exit_pss_bytes`). While it is on, native crashes and low memory kills are linked to the session and user of the process that died. A low memory kill is only sent when that run saved its session and user. Native crash and low memory kill events no longer carry the current run's `$exception_steps`. An uncaught `OutOfMemoryError` now adds `$heap_used_bytes`, `$heap_max_bytes` and `$heap_total_bytes` to its event, and the SDK keeps a small memory reserve that it frees so the event can still be captured.
