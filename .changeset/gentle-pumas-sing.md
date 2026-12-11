---
'posthog': patch
'posthog-android': patch
---

Survey targeting checks and session replay flags no longer send `$feature_flag_called`. A survey's linked, targeting and internal targeting flags are read silently for every key, not only keys starting with `survey-targeting-`. The session replay linked flag and the flags used by v2 trigger groups are still evaluated, but the SDK no longer reports them, so they no longer count as an exposure to an experiment. For v2 trigger group flags this reverses the reporting added in posthog 7.4.0 and posthog-android 4.3.0. Reading a flag from your own code still sends the event once per flag value.
