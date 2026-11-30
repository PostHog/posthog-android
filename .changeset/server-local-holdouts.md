---
"posthog-server": patch
"posthog": patch
---

Evaluate experiment holdouts locally. A flag with a holdout now resolves to `holdout-<id>` for a held-out identifier, with the payload stored under that key, and otherwise continues with its release conditions, instead of falling back to `/flags` with `unsupported_definition`. Membership hashes `holdout-<bucketing value>` like `/flags`: the group key for a group flag, the device ID for a device-bucketed flag, otherwise the distinct ID. A device-bucketed flag without a device ID and a holdout between 0% and 100% is inconclusive with `missing_context`. Feature enrollment still wins over the holdout, and a holdout without an integer `id` or numeric `exclusion_percentage` counts as no holdout.
