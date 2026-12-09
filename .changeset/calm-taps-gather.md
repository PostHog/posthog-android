---
"posthog": patch
"posthog-android": patch
---

Session replay now sends recorded touches, console logs and network requests in batches instead of one `$snapshot` event each, so busy sessions (drawing, stylus input, chatty logs or network traffic) write far fewer event files to disk. A batch is sent when these records pause for 500 ms, every 2 seconds while they keep coming, when the app goes to the background, and when the app calls `stopSessionReplay()`. Records still waiting to be sent when the session changes, when remote config turns recording off, or when the replay discards what it was holding (at most the last 0.5 to 2 seconds) are dropped. So are records still waiting when the app calls `close()`, which turns the SDK off before they are sent.
