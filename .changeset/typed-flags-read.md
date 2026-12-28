---
"posthog": minor
"posthog-android": minor
"posthog-server": minor
---

Feature flags are now requested with `/flags?v=4`, whose records carry one typed value. The existing methods and events read the same as before: a string value is the variant, and a number or object value reads as enabled with the value as its payload. A record with a field of the wrong type now reads as disabled instead of failing the whole response. Servers that do not support `/flags?v=4` keep working.
