---
"posthog-server": minor
"posthog": patch
---

Support device ID bucketing in local feature flag evaluation. Add `deviceId` to `PostHogEvaluateFlagsOptions`, `PostHogFeatureFlagOptions` and `PostHogFeatureFlagResultOptions`. A flag with `bucketing_identifier` set to `device_id` hashes the device ID instead of the distinct ID for the rollout and variant of its person conditions. Without an explicit device ID, a non-blank `$device_id` person property is used. Without either, every person condition whose filters match is inconclusive with `missing_context`, whatever its rollout or variants, so the flag falls back to `/flags` (or stays unresolved with `onlyEvaluateLocally`). A filter mismatch still resolves the condition locally, and a higher-precedence reason such as `unsupported_definition` is kept. Group-aggregated flags keep bucketing on the group key. An explicit device ID is sent to `/flags` as `$device_id` on fallback.
