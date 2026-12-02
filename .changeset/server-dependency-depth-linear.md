---
"posthog-server": patch
---

Keep flag dependency evaluation linear for dependency chains deeper than 100. A flag result computed while the depth limit or the evaluation budget cut off a dependency below it is remembered with the depth it was reached at, until a flag cut off below it is cached. A value is kept per depth and reused only at that depth. A failure is kept at the shallowest depth that failed and reused there or deeper, where it stays conservatively inconclusive and defers to the server. So a shorter path, or a path that can now finish within the limit, evaluates the flag again instead of reading a result that holds only on the other path, and a chain reached from different depths isn't walked again on every reference. Caching unrelated flags doesn't discard these results. Cycles are still never cached.
