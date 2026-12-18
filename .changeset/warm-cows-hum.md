---
"posthog": patch
"posthog-android": patch
---

Session replay network items: the SDK's own ingestion requests and WebSocket upgrades are no longer recorded; the URL no longer contains a user name or password; failed requests are recorded without a status; timing is taken around the request on the SDK clock; `transferSize` is omitted when unknown; requests that start while opted out are not recorded.
