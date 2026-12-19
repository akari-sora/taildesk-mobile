# Stylus input and display feasibility

Checked 2026-12-19 against upstream `LewisOrton/tailremote` at
`fcf31442351744d04ca732b5cd0fa0e9da79eb20` (v2.3.x era) and this repo.

## Does the host accept pressure / tilt / hover / barrel roll?

**Pressure, tilt, azimuth, barrel roll: no.** Evidence:

- The binary input protocol is fixed-length frames: mouse move `0x01`
  (10 bytes), mouse button `0x02`/`0x03` (11 bytes), wheel `0x04`
  (15 bytes), key `0x05`/`0x06` (4+n bytes). Upstream
  `macos/Tests/HostHTTPServerTests/BinaryInputTests.swift` asserts that
  truncated **and oversized** frames decode to `nil`, and unknown opcodes
  (e.g. `0x07`) are rejected. There is no spare field to smuggle pressure
  into, and appending bytes makes the host drop the whole frame.
- Code search over the whole upstream repo: `pressure` only matches
  backpressure, `tilt`/`stylus`/`barrel` have zero matches, and
  `web/input-touch.js` only distinguishes `pointerType === 'mouse'`.
  The browser viewer never sends pen data, and no JSON message type for
  pen input exists alongside `text`/`sas`.
- So the official native apps' Pencil pressure/tilt/hover marketing
  implies a host protocol extension that is not in the public repo yet
  (their apps are closed-source). We cannot forward what the host drops.

**Hover: yes, as plain mouse move.** A move frame with no button held is
already the hover path (upstream tests call it "stale unordered hover
mousemove"). Both platforms now use it for pen hover.

## What this branch implements (host-supported today)

- **Android (S Pen / stylus)**: tool-type detection, absolute positioning
  (pen tip = cursor, no trackpad gain), pen-down holds a button,
  pen-up releases, historical samples forwarded point by point,
  `ACTION_HOVER_ENTER`/`ACTION_HOVER_MOVE` move the cursor without a button, stylus primary
  side button and eraser end map to right button, secondary to middle,
  finger/palm events ignored while the pen is down.
- **iOS (Apple Pencil)**: `UITouch.type == .pencil` absolute positioning,
  coalesced samples forwarded point by point, `UIHoverGestureRecognizer` restricted to
  pencil for hover, finger events ignored while the pencil is down.
- Pressure/force, tilt, azimuth and barrel roll are **not read at all**:
  there is no wire format to send them in, so reading (or normalizing)
  them would be dead code. They get wired the day upstream opens a field.
- State-machine hardening (review fixes): pen takeover invalidates any
  finger gesture (releasing a finger drag, cancelling long-press) and
  finger/palm touches are swallowed until they all lift; every
  clear-state path (session switch, background, reset) releases the pen
  button first; hover never steals the cursor during a finger gesture;
  pen-down in the letterbox is ignored instead of clamped to the edge;
  absolute positioning does not edge-follow the zoomed view (following
  would move the content under the pen tip and make strokes jitter).

## 120 Hz / HDR / external display feasibility (not implemented)

- **120 fps stream**: already negotiable. `VALID_FPS = [30, 60, 90, 120]`
  in `crates/tr-proto/src/signaling.rs`, and Android `StreamMode.HIGH`
  already requests 120 fps / 40 Mbps. What is missing is display-side
  pacing: Android does not request a 120 Hz display mode
  (`Surface.setFrameRate` / preferred display mode), iOS does not set
  `CADisplayLink.preferredFrameRateRange`. Decoder throughput at 120 fps
  is device-dependent and unverified on real hardware. Small, safe next
  step; needs a 120 Hz phone to verify.
- **HDR**: not a client-only change. The host encodes HEVC/H.264 SDR
  (4:2:0) today; true 10-bit HDR needs host capture + encode changes
  (upstream issue #12 tracks Windows HDR capture, tone-mapped to SDR for
  now), plus client color management: Android MediaCodec output surface
  is created without HDR color-space metadata, iOS uses
  `AVSampleBufferDisplayLayer` + VideoToolbox without EDR
  (`CAEDRMetadata`, `wantsExtendedDynamicRangeContent`). Blocked on host.
- **External display**: Android renders to a single `Surface` from the
  session view; a second display needs a `Presentation` + second surface
  swap (the decoder already supports surface replacement on rotation /
  fold, which is the hard part). iOS needs a `UIScreen` scene / external
  display window; the app is single-scene today. Both are medium-size,
  no protocol change needed, unverifiable without hardware here.

## Not verified

No physical S Pen device, iPad/Pencil, 120 Hz phone, or external monitor
was available. Unit tests cover the pure mapping logic; the View-layer
integration compiles only in CI (no local Android/iOS toolchain in the
dev VM). Hover behavior in particular depends on hardware reporting
hover events (S Pen on Galaxy Tab/Note-class devices, Pencil Pro/2 on
supported iPads).
