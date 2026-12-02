---
"posthog": patch
"posthog-android": patch
---

Keep more properties on minimal `$feature_flag_called` events:

- The ingestion inputs `$ip`, `$raw_user_agent`, `$host`, `$timezone` and `$cookieless_extra` now stay on every minimal event, so GeoIP and cookieless processing read the same values they read on other events.
- `$referring_domain` and the utm and click-ID campaign properties stay, so a session that starts with a flag call keeps its attribution.
- On posthog-android, `$os_name`, `$os_version`, `$device_type`, `$app_version`, `$os`, `$browser`, `$browser_version`, `$viewport_width`, `$viewport_height` and `$current_url` stay when the event carries them, so a session that starts or ends with a flag call keeps its initial device properties and its entry and end URL. posthog-server does not send minimal flag call events today. When it does, it will strip these, because on a server they describe the request, not the host.
