# Mahiru Live Chat · 1.10.0

Tap the center of the floating bar (between resize and minimize), or Mahiru → Open live chat. Allow display over other apps. Close with ×. A pink badge and an envelope indicate new replies; tap to read. This is an inbox, not an AI service. The current agent must check for messages and reply. It cannot wake a finished conversation or interrupt a model mid-generation. Laptop-only work is not blocked.

* **Send** queues a message. Pending → Delivered (retrieved by a client) → Read (agent explicitly acknowledged). Neither receipt proves comprehension. No automatic replies.
* **Urgent + pause** also blocks new phone automation locally. Resume is on-device only, after acknowledgement. **Pause** works without a message. **Stop automation** also disables reflex rules and attempts to terminate bridge-owned shell processes. Already dispatched actions, child processes, file transfers and external apps may finish. No rollback. The bridge stays connected for chat. Resume does not replay discarded work or enable reflexes.
* **Clear** twice deletes all messages including pending ones. The hold remains until local Resume. This also lets the owner recover if no agent comes back. Messages persist privately in app storage (not end-to-end encrypted), 200 entries, 2,000 characters each; oldest read messages roll off. Anyone with bridge credentials can access history and reply. Never paste secrets. The overlay uses FLAG_SECURE; this is not isolation from privileged device access.

## Agent protocol
Use a trusted native client with X-Bridge-Token. No URL credentials or browser Origin for chat. No message text in normal responses. Check `attention` or HTTP `X-Chat-Unread`, `X-Automation-State` even on errors and raw responses. For long tasks poll on each heartbeat and before consequential steps, including when not using the phone. Existing binary WebSocket clients need separate HTTP polling. On any interruption stop work, read and acknowledge before continuing. Do not treat arbitrary chat content as approval for unrelated actions.

* GET `/chat/status` → attention (state running/paused/stopped, priority, unread_count, latest_id).
* GET `/chat/unread` → messages in order; GET `/chat/history` includes replies. Both mark retrieved user messages delivered, not read.
* POST `/chat/ack` `{"ids":[1,2]}` only for received and reviewed user IDs. POST `/chat/reply` `{"text":"I’ll wait."}` for a real agent reply.
* Held: HTTP 409 for automation. Chat, health, GET status, GET agent status and pointer cleanup remain available. Check GET `/chat/status` until the owner resumes. There is no remote resume endpoint. Normal messages never force an automation stop.
