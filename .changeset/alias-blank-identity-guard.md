---
"posthog": patch
"posthog-server": patch
---

Drop a stateless `alias` call with a blank distinct id or a blank alias, logging a warning instead of sending a malformed `$create_alias` event.
