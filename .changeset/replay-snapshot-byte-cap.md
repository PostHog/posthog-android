---
"posthog": patch
"posthog-android": patch
---

Session replay now caps each `/s/` request at about 0.9 MB of uncompressed snapshots, as posthog-js does, so a request of large screenshots isn't rejected for being too big. Self-hosted instances accept about 1 MB per replay request by default (PostHog Cloud allows 64 MB). Snapshots past the cap go in the next request, and a snapshot larger than the cap on its own is still sent alone. The queue also flushes as soon as that many bytes are waiting, before `flushAt` snapshots are queued.
