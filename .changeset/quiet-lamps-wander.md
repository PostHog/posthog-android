---
"posthog": patch
---

Session replay v2 trigger groups now send `$feature_flag_called` for each flag a group uses, once per flag and not once per group, like the v1 linked flag. This reverses the behavior released in android-v4.1.0, which sent no event for v2 flag legs. A user whose SDK evaluates the group flag now counts as exposed to an experiment on that flag. The event follows `sendFeatureFlagEvent` and the existing per-value dedupe, so each flag key and value sends one more event until the SDK resets. React Native is unchanged.
