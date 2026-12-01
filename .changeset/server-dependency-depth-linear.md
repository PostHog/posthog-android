---
"posthog-server": patch
---

Keep flag dependency evaluation linear for dependency chains deeper than 100. A flag that ran out of depth or evaluation budget below it is remembered with the depth it was reached at, so only a shorter path evaluates it again, and a flag that a shorter path can resolve now resolves locally instead of staying unresolved. A resolved dependency is cached even when a deeper branch below it ran out of depth. Cycles are still never cached.
