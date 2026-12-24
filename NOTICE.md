# Origin and licences

## Where the protocol comes from

TailDesk talks to computers that run [TailRemote](https://github.com/LewisOrton/tailremote), which is licensed under AGPL-3.0.
The message formats, HTTP headers and rules of the host were checked against the source code and documents of TailRemote:
first version 2.1.0, later up to 2.4.0. TailDesk is therefore **not** a clean-room implementation.
Which versions were tried in practice is in [docs/TESTED.md](docs/TESTED.md).

## Licence of this project

Copyright (C) 2026 taildesk-mobile contributors

This program is free software: you can redistribute it and/or modify it under the terms of the GNU
Affero General Public License as published by the Free Software Foundation, version 3 of the License
only (SPDX identifier `AGPL-3.0-only`). It is distributed in the hope that it will be useful, but
WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
PARTICULAR PURPOSE. The full text is in [LICENSE](LICENSE).

- Releasing this project under AGPL-3.0 does not settle distribution through app stores. Before any
  App Store / Google Play submission, the store terms still have to be reviewed against AGPL-3.0
  (the alternative is a separate commercial/dual license from the upstream author).
- Anyone who distributes a binary, or lets users interact with a modified version over a network,
  has to offer the corresponding source under the same license (AGPL-3.0 sections 6 and 13).

## Software inside the app

- Rust packages: `Cargo.lock` names every one with its version. The WebRTC part is `str0m` 0.26.0 with `dimpl` 0.9.0;
  the encryption is `aws-lc-rs`, which contains the C library AWS-LC.
- The Rust standard library, and the packages inside it.
- The Android app also contains the Kotlin standard library and the JetBrains annotations (both Apache-2.0).
  It uses no androidx, no Google Play services and no other library.
- The iOS app contains no package besides the Rust ones.

`scripts/third-party.py` writes the full list with all licence texts. These licences ask for their text to go along with the
program, so the output, `THIRD-PARTY-NOTICES.txt`, belongs next to every published APK.

## Timing constants

Two timing values in this code are the same as the official client's, as described in the project's
protocol notes:

- 8 ms wheel coalescing window (`WHEEL_COALESCE_WINDOW`).
- 1.5 s without an accepted frame before a keyframe is requested (`STALL_KEYFRAME_INTERVAL`).

The other values were chosen for this project and are not taken from the official client:

- 350 ms until a held finger starts a drag (both apps).
- 45 ms hover settle delay (`HOVER_SETTLE_DELAY`).
- 512-character text chunks.
- 300 ms minimum spacing between keyframe requests (`KEYFRAME_REQUEST_MIN_INTERVAL`).
- Stall requests back off by doubling up to 24 s (`STALL_KEYFRAME_INTERVAL_CAP`).
- 5 s of ICE disconnection before a session is reported lost (`CONNECTION_LOST_GRACE`); without any packet from the host,
  unstable after 2 s and lost after 6 s (`QUIET_AFTER`, `LOST_AFTER`).
- Reconnect schedule: 500 ms doubling to a 30 s cap, at least 2 s in direct mode, give up after
  180 s of waiting (`RECONNECT_BASE_DELAY_MS`, `RECONNECT_MAX_DELAY_MS`,
  `RECONNECT_DIRECT_MIN_DELAY_MS`, `RECONNECT_GIVE_UP_AFTER_MS`).
- SPS parsing limits: 4096 bytes and 16384 pixels per side (`MAX_SPS_BYTES`, `MAX_VIDEO_DIMENSION`).
- Android decoder: 5 ms input dequeue timeout, 1280x720 when no size is known, 1 MiB minimum input size hint
  (`INPUT_DEQUEUE_TIMEOUT_US`, `FALLBACK_CONFIGURE_SIZE`, `MIN_INPUT_SIZE_HINT`).
