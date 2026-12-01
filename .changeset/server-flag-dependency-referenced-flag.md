---
"posthog-server": patch
---

A flag dependency now evaluates only the flag it references, as the flags service does. An earlier flag in its `dependency_chain` no longer decides the comparison, so dependents of an early-access flag resolve locally even when a flag its skipped release conditions depend on is off or can't be evaluated locally. A missing definition anywhere in the chain is still `unsupported_definition`. A dependency cut off by the depth limit or a malformed cycle no longer stays unresolved for a shallower reference in the same evaluation, a cycle back to the flag being evaluated can't re-enter it, and one evaluation computes at most 10,000 dependencies before the rest are `unresolved_dependency`.
