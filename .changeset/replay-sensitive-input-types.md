---
"posthog-android": patch
---

Session replay now masks more fields when `maskAllTextInputs` is off, matching iOS and Flutter: email, phone, person name, postal address and URI input types, and fields whose `autofillHints` (API 26+) mark a password, card detail, one-time code, username, email, phone, name, address or birth date. An explicit `ph-no-mask` still unmasks them. Jetpack Compose text fields are unchanged; only password fields are detected there.
