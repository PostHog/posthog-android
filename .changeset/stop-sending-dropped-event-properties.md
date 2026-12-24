---
"posthog": patch
"posthog-android": patch
"posthog-server": patch
---

Events no longer include properties PostHog does not store: `$active_feature_flags` is no longer added to captured events (including `capture` with `appendFeatureFlags` or a `flags` snapshot on the server), and `$feature_flag_called` no longer includes `$feature_flag_bootstrapped_payload`. `$feature/<key>` properties are unchanged, and a value you pass or register under these names is still sent. `PostHogStateless` no longer overwrites a registered `$active_feature_flags` value.
