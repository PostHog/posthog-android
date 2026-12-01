---
"posthog": patch
"posthog-android": patch
---

Keep `$os_name`, `$os_version`, `$device_type`, `$app_version`, `$referring_domain` and the utm and click-ID campaign properties on minimal `$feature_flag_called` events, so a session that starts with a flag call keeps its initial OS, device type and attribution.
