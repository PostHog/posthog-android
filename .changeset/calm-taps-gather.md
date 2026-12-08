---
"posthog-android": patch
---

Session replay now sends recorded touches in batches instead of one `$snapshot` event per touch down and touch up, so touch-heavy sessions (drawing, stylus input) write far fewer event files to disk. A batch is sent when touches pause for 500 ms, every 2 seconds during continuous touches, when the app goes to the background, and when the app calls `stopSessionReplay()`. Each touch keeps its own timestamp, and the batch event carries the first touch's timestamp. Touches still waiting to be sent when the session changes, or when remote config turns recording off (at most the last 0.5 to 2 seconds), are dropped.
