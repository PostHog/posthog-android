---
"posthog-server": patch
---

Keep flag dependency evaluation linear for dependency chains deeper than 100. A flag result, value or failure, computed while the depth limit or the evaluation budget cut off a dependency below it is remembered with the depth it was reached at. A failure is reused from that depth or deeper, and a value only at that depth, until a flag cut off below it is cached, so a shorter path, or a path that can now finish within the limit, evaluates the flag again instead of reading a result that holds only on the other path. Caching unrelated flags doesn't discard it. Cycles are still never cached.
