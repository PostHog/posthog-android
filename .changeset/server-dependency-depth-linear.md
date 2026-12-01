---
"posthog-server": patch
---

Keep flag dependency evaluation linear for dependency chains deeper than 100. A flag result, value or failure, computed while the depth limit or the evaluation budget cut off a dependency below it is remembered with the depth it was reached at. It's reused only from that depth or deeper while no other flag result was cached since, so a shorter path, or a path that can now finish within the limit, evaluates the flag again instead of reading a result that holds only on the deeper path. Cycles are still never cached.
