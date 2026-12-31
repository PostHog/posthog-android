---
"posthog": patch
"posthog-android": patch
"posthog-server": patch
---

`group` and `groupStateless` now drop a call whose group type or group key is blank, logging a warning instead of storing the empty group and sending a `$groupidentify` event that cannot be attributed.
