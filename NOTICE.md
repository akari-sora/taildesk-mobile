# Protocol Interoperability & Licensing Notice

This client interoperates with TailRemote hosts (protocol checked up to v2.3.1; live sessions recorded against v2.1.0) ([LewisOrton/tailremote](https://github.com/LewisOrton/tailremote), licensed under AGPL-3.0).
Protocol wire formats, HTTP signaling headers, and host behavioral constraints were checked against
TailRemote source documentation (v2.1.0 originally, rechecked against v2.3.1); this codebase is NOT a clean-room reimplementation.

The checks recorded in this repository are unit tests, a loopback smoke tool, and emulator and
simulator launches, plus two sessions against a live TailRemote v2.1.0 host run from the upstream
release binaries on a CI machine in Direct mode: the command-line smoke tool against a Windows host,
and the iOS app in a simulator against a macOS host on the same machine. The Android app has not
run a session against a live host.

## License of this project

Copyright (C) 2026 taildesk-mobile contributors

This program is free software: you can redistribute it and/or modify it under the terms of the GNU
Affero General Public License as published by the Free Software Foundation, version 3 of the License
only (SPDX identifier `AGPL-3.0-only`). It is distributed in the hope that it will be useful, but
WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
PARTICULAR PURPOSE. The full text is in [LICENSE](LICENSE).

- Core WebRTC engine: `str0m` 0.26.0 and `dimpl` 0.9.0 (MIT OR Apache-2.0). The other Rust
  dependencies resolved in `Cargo.lock` declare permissive licenses in their crates.io metadata
  (MIT, Apache-2.0, ISC, BSD, Unicode-3.0, Zlib and similar); this was read from the metadata, not
  from a legal review.
- Releasing this project under AGPL-3.0 does not settle distribution through app stores. Before any
  App Store / Google Play submission, the store terms still have to be reviewed against AGPL-3.0
  (the alternative is a separate commercial/dual license from the upstream author).
- Anyone who distributes a binary, or lets users interact with a modified version over a network,
  has to offer the corresponding source under the same license (AGPL-3.0 sections 6 and 13).

## Timing constants

Two timing values in this code are the same as the official client's, as described in the project's
protocol notes:

- 8 ms wheel coalescing window (`WHEEL_COALESCE_WINDOW`).
- 1.5 s without an accepted frame before a keyframe is requested (`STALL_KEYFRAME_INTERVAL`).

The other values were chosen for this project and are not taken from the official client:

- 420 ms long-press threshold (Android view).
- 45 ms hover settle delay (`HOVER_SETTLE_DELAY`).
- 512-character text chunks.
- 300 ms minimum spacing between keyframe requests (`KEYFRAME_REQUEST_MIN_INTERVAL`).
- Stall requests back off by doubling up to 24 s (`STALL_KEYFRAME_INTERVAL_CAP`).
- 5 s of ICE disconnection before a session is reported lost (`CONNECTION_LOST_GRACE`).
- Reconnect schedule: 500 ms doubling to a 30 s cap, at least 2 s in direct mode, give up after
  180 s of waiting (`RECONNECT_BASE_DELAY_MS`, `RECONNECT_MAX_DELAY_MS`,
  `RECONNECT_DIRECT_MIN_DELAY_MS`, `RECONNECT_GIVE_UP_AFTER_MS`).
- SPS parsing limits: 4096 bytes and 16384 pixels per side (`MAX_SPS_BYTES`, `MAX_VIDEO_DIMENSION`).
- Android decoder: 5 ms input dequeue timeout, at most 16 output events per call, 1280x720 when no
  size is known, 1 MiB minimum input size hint (`INPUT_DEQUEUE_TIMEOUT_US`,
  `MAX_OUTPUT_EVENTS_PER_CALL`, `FALLBACK_CONFIGURE_SIZE`, `MIN_INPUT_SIZE_HINT`).
