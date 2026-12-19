---
'posthog-server': minor
'posthog': patch
---

Make the shared flag definition cache provider more robust. Cached data without a `flags` list, or with a flag that has a blank key or no filters, is ignored instead of clearing loaded definitions. `minimal_flag_called_events` is kept when definitions pass through the cache. `$feature_flag_called` events are now minimal when the flag is not linked to an experiment and the source that evaluated it enables minimal events: the definitions (from the API or the cache) for locally evaluated flags, and the `/flags` response for flags evaluated remotely. A `PostHogFeatureFlagEvaluations` snapshot keeps the setting it was evaluated with. A failed cache read after a `304 Not Modified` response no longer rewrites the cache. Provider failures are logged as warnings even when debug logging is off. Methods of `PostHogBlockingFlagDefinitionCacheProvider` now run on their own threads, so the 10 second provider timeout applies to them. An instance without a personal API key no longer logs key messages when the cache is empty.
