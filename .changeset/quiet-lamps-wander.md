---
"posthog": minor
"posthog-android": minor
---

Session replay v2 trigger groups now send `$feature_flag_called` for each flag a group uses, once per flag and not once per group, like the v1 linked flag. This reverses the behavior released in posthog 7.1.0 and posthog-android 4.1.0, which sent no event for v2 flag legs. It applies even when session replay is off in the app, and adds up to one event per flag key and value per launch. A user whose SDK evaluates the group flag now counts as exposed to an experiment on that flag. Until `/flags` responds, the first report of a launch can carry a cached or bootstrapped flag value. The event follows `sendFeatureFlagEvent` and the existing per-value dedupe, so a flag key and value sends no event when it was already reported since the last reset, for example by an app flag read. Under React Native the JavaScript SDK reports these flags and the linked flag, so the native SDK sends none for them.
