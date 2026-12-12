# Making input fast: the actual bottleneck was me, not the phone

## The measurement that reframed everything

The on-device gesture engine ticks at **16 ms**. The Cloudflare quick tunnel round trip
measures **300-800 ms**.

So for every joystick step there are two controls, and they differ by a factor of ~25:

| Path | Cost per input event |
|---|---|
| `ContinuousTouchEngine` tick, on-device | **16 ms** |
| `/gui/touch` move over the tunnel | **300-800 ms** |
| Waiting for `/capture/status` to confirm it landed | another **300-800 ms** |

A four-second walk, driven the way this agent had been driving it, was:

```
touch down -> status -> move -> status -> move -> status -> move -> status -> up -> status
  ~8 round trips = 3-6 seconds of pure network for 4 seconds of walking
```

The phone was never the problem. **The agent was steering a joystick from a datacentre**, one
frame of intent per round trip, and then reading the result back over the same slow link.

Any "make the touch faster" work that stays inside the gesture engine is therefore wasted
effort: that code is already ~25x faster than the transport feeding it.

## The rule this implies

> **Anything that needs to happen faster than a tunnel round trip must be decided on the
> phone.** The tunnel is a control channel for intent, not a real-time bus.

Corollary: the right unit of remote work is not a gesture, it is **a closed-loop task**.

## What `POST /gui/batch` gained (v1.7.1)

`/gui/batch` already ran steps sequentially on-device, which was the right shape. What it
lacked was any way to *observe* during the sequence, so anything conditional collapsed back
into one round trip per attempt.

| Op | Purpose |
|---|---|
| `wait_until` | block on the phone until a condition holds |
| `settle` | wait until the screen stops changing (an animation finished) |
| `assert` | fail the batch if a condition does not hold |
| `repeat` | re-run a step N times server-side, no network between |

`wait_until` conditions:

```
{"type":"change"}            frame store seq advanced - a tap did something
{"type":"pixel", x,y,color, tolerance}
{"type":"stable", ms}        screen has been unchanged for ms
```

Plus `{"op":"hold","repeat":N}` and `repeat_gap_ms`, so a "walk forward" is one request with
one hold per leg rather than a stream of moves.

### Why `change` matters most

"Tap, then find out whether it worked" was the most common interaction in this project and the
most expensive: dispatch, sleep, screenshot, compare, decide. Locally that becomes a 40 ms poll
against a frame store in the same process.

## What is still open

- `published` is roughly **half** of `arrived` (4.4 vs 9 fps). Something between acquire and
  publish drops every second frame. Free performance for the taking, cause unknown.
- `capture_not_running` still reads like a working-but-slow pipeline; a stale sensor read as a
  live one caused a wrong "Genshin is unviable" conclusion. Fix pending.
- The remote loop is ~1500 ms measured tap-to-seen in Genshin. Batching removes *my* round
  trips from a multi-step action, but a single reflex still cannot cross the tunnel in time -
  which is why the reflex engine, not batching, is the long-term answer for real-time play.

## v1.8.0: cheaper round trips and fewer of them

None of this changes auth: every endpoint still needs `X-Bridge-Token`, checked in
constant time, exactly as before. Gains below are expected, not yet measured on the phone;
run `python agent/connectwin_client.py bench` before and after to get real numbers.

### Fast capture stays alive
- One `VirtualDisplay` per screen-capture grant. Rotation and `/capture/width` resize it in
  place; `/capture/restart` swaps in a fresh surface. Before, each of these created a second
  display, which Android 14+ refuses, so capture died silently and every shot dropped to the
  ~3 fps accessibility path.
- Stall auto-heal: if accessibility saw the screen change but no frame arrived for 2.5 s, the
  surface is renewed (at most every 5 s). Counted in `/capture/status` → `diag.auto_heals`.

### Send less
- **Skip unchanged frames.** Pass the `seq` you already have as `since_seq` (query, JSON body
  or `X-Since-Seq` header) or send `If-None-Match: <ETag>`:
  - `/screenshot`, `/capture/frame` → `304` with `X-Unchanged: 1` and no body
  - `/shot`, batch `shot`, WS JSON `shot` → `{"ok":true,"unchanged":true,"seq":N}`
  - WS binary `0x01 SHOT` + trailing `since_seq:u32` → 5-byte `0x83 UNCHANGED [seq:u32]`
- **Smaller defaults.** `/shot` and `/capture/frame` now return 540 px at quality 65
  (were 720/72 and 720/70), about half the bytes. Pass `max_width=720` for the old size.
  The capture surface itself stays 720 wide, so frame rate is unaffected.
- **Crops and PNG on the fast path.** `region=x,y,w,h` (screen pixels) and `format=png` are
  now cut from the live frame (~20-40 ms) instead of forcing a slow accessibility shot.
- **Binary over WS.** WS JSON `shot` with `"binary":true` sends the image as a `0x81` binary
  frame (no base64) plus a small JSON line with its metadata.
- Raw image responses carry `X-Frame-Seq`, `X-Frame-Age-Ms`, `ETag`, `X-Frame-W/H`,
  `X-Orig-W/H`, `X-Region`, `X-Capture-Source`.
- `/ui/wait` and batch `wait` accept `"state":false` to skip the full screen-state dump in
  the reply when you only need to know the element appeared.

### Wait less
- `/ui/wait` wakes on the next accessibility event instead of polling every 250 ms.
- Slow-path screenshots reuse a shot under 333 ms old (dropped on any tap, swipe, key or UI
  change) and wait exactly the time Android requires between shots instead of fixed
  380/760/1140 ms sleeps.
- WebSocket frames go out in one write, with TCP no-delay on every connection (removes up to
  ~40 ms of Nagle + delayed-ACK wait per small message).
- Server pings every open WebSocket every 10 s so idle sockets are not closed by the 30 s
  read timeout and the next command does not pay a reconnect.
- The Arena completion monitor walks the UI tree on a background thread instead of the main
  thread, so it no longer delays accessibility events and gestures.

### Tunnel
- Default protocol is now **Auto** (QUIC first, HTTP/2 if the network blocks UDP). On Auto,
  a run that never reaches Cloudflare's edge is restarted after 30 s, and after two such runs
  the tunnel uses HTTP/2 until it is restarted. Pick Auto / QUIC / HTTP/2 in the app's
  Tunnel card. The protocol actually used is written to the log ("Edge connection up").
