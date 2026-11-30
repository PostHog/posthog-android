---
"posthog-server": minor
"posthog": patch
---

Support device ID bucketing in local feature flag evaluation. Add `deviceId` to `PostHogEvaluateFlagsOptions`, `PostHogFeatureFlagOptions` and `PostHogFeatureFlagResultOptions`. A flag with `bucketing_identifier` set to `device_id` hashes the device ID instead of the distinct ID for the rollout and variant of its person conditions. Without an explicit device ID, a non-empty `$device_id` person property is used. Without either, a person condition whose rollout or variant depends on the hash is inconclusive with `missing_context`, so the flag falls back to `/flags` (or stays unresolved with `onlyEvaluateLocally`). Group-aggregated flags keep bucketing on the group key. An explicit device ID is sent to `/flags` as `$device_id` on fallback.
