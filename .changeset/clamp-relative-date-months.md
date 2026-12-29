---
"posthog-server": patch
---

Fix local flag evaluation of relative dates in months and years: `-2m` on March 31 now means January 28 and `-4y` on February 29 now means February 28, as in the other SDKs. A wildcard semver such as `١.*` with non-ASCII digits is no longer read as a version, so it falls back to the server.
