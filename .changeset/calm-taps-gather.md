---
"posthog-android": patch
---

Session replay now sends recorded touches in batches instead of one `$snapshot` event per touch down and touch up, so touch-heavy sessions (drawing, stylus input) write far fewer event files to disk. A batch is sent 500 ms after the last touch, at most 2 seconds after its first touch, when the session changes, when the app goes to the background, or when recording stops. Each touch keeps its own timestamp, and the batch event carries the first touch's timestamp.
