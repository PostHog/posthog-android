---
"posthog-server": patch
---

`reloadFeatureFlags()` now always loads flag definitions again. Before, if a poll or the first load was already running, the reload was skipped and the older definitions from that load were kept.
