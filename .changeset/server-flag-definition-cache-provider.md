---
'posthog-server': patch
'posthog': patch
---

Make the shared flag definition cache provider more robust. Cached data without a `flags` list, or with a flag that has no key, is ignored instead of clearing loaded definitions. `minimal_flag_called_events` is kept when definitions pass through the cache, and locally evaluated flags now send minimal `$feature_flag_called` events when the definitions (from the API or the cache) enable it and the flag is not linked to an experiment. Provider failures are logged as warnings even when debug logging is off. Methods of `PostHogBlockingFlagDefinitionCacheProvider` now run on their own threads, so the 10 second provider timeout applies to them. An instance without a personal API key no longer logs key messages when the cache is empty.
