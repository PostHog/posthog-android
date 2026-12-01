---
"posthog-server": patch
"posthog": patch
---

Evaluate experiment holdouts locally. A flag with a holdout now resolves to `holdout-<id>` for a held-out identifier, with the payload stored under that key, and otherwise continues with its release conditions, instead of falling back to `/flags` with `unsupported_definition`. Membership hashes `holdout-<bucketing value>` like `/flags`: the group key for a group flag, the device ID for a device-bucketed person flag, otherwise the distinct ID. A device-bucketed person flag without a device ID and a holdout above 0%, 100% included, is inconclusive with `missing_context`, as is a group flag without its group key, unless the flag's definition carries a higher-precedence reason such as `unsupported_definition`. A holdout `id` written as an integral decimal such as `727.0`, as a cache provider decoding numbers as doubles stores it, is read as that id. Feature enrollment still wins over the holdout, and a holdout without an integral numeric `id` or a numeric `exclusion_percentage` counts as no holdout.
