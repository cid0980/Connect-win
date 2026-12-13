# Mahiru voice and motion · 1.9.0

Enable the floating overlay and choose **Mahiru · Offline voice**. English and Japanese use bundled recordings. Set **Mute voice** and leave **English speech bubbles** enabled for captions alone. Volume is relative to Android media volume. Silent, vibrate, Do Not Disturb and active calls suppress speech. No microphone, remote speech service or call log is used.

Choose a situation in the selector and press **Preview selected reaction**. Preview plays the main line, even with that automatic reaction disabled. A call preview does not pause work or initiate a call. The original seven-pose demo remains separate. Waiting, completion and ringing have alternate lines. Mouth opening and width follow 40 ms loudness and spectral estimates with smoothing, not phoneme recognition. The renderer uses aligned key poses, eased mesh motion and a separate phone pivot, not a full skeletal model.

- Send authenticated POST `/agent/status` with `state: working` and renew it for long operations. Direct GUI actions also mark short bursts of work. Explicit `done` or `/phone/notify-complete` triggers completion. Expiry, pause, disconnect and call end never signal completion.
- Android’s outside-touch notification is best effort. No outside coordinates or screen contents are saved. Recent injected gestures are filtered by duration; overlapping physical taps can be missed. Tap the character area for the personal greeting. The minus control waves before collapsing; tap the avatar to restore.
- Phone state permission improves call detection. Audio modes are a fallback and may also indicate a voice chat. Detection polls every 400 ms. While paused, new automation requests are refused, streams stop, continuous touches are released, and batches check for interruption between steps. `/status` exposes `call_paused`. Already dispatched OS actions or running processes cannot reliably be recalled. After a call, send fresh instructions; the bridge does not replay interrupted batches. Disabling spoken reactions does not disable this pause.
- Error reactions follow bridge error events; the line is not an automatic retry. Low battery triggers at 15% or below while unplugged, resetting at 20% or when charging. Sleep follows inactivity and is rate limited. Welcome back requires at least 15 minutes locked or screen-off with the overlay running.

## Device checks before release

Check all 13 previews in both languages, mute and captions, volume, tap cooldowns, move/resize and mini/restore. During a test call, verify the pause flag, interruption of a harmless wait-only batch, absence of audio after answering, and fresh requests only after hang-up. Check overlays on light and dark screens. Some dialers and sensitive Android screens hide third-party overlays.
