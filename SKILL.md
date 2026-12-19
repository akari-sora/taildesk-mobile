---
name: taildesk-mobile
description: Install, set up, and troubleshoot TailDesk, the free open-source native Android and iOS client for TailRemote hosts, including saved-device discovery and optional Tailscale API device import.
---

# TailDesk Mobile Agent Skill

TailDesk (`https://github.com/akari-sora/taildesk-mobile`) is a free,
open-source native Android and iOS client for TailRemote hosts. The core is
Rust (str0m WebRTC) with thin Kotlin and Swift shells and hardware video
decoding. Unlike a browser viewer, it is a real app: it keeps a **My
Devices** list, probes saved hosts on open, and can import devices from the
Tailscale API so new machines appear by themselves.

## Principles

- **Reply in the user's language.**
- **Be fully agentic**: build, install, configure, and verify yourself. Ask
  the user only for account login, OS permission prompts, or secrets they
  must type into the app themselves.
- **Never ask for secrets in chat.** Host tokens and Tailscale OAuth client
  secrets are typed into the app, where they are stored only in Android
  Keystore / iOS Keychain. Never put them in files, logs, issues, or commits.
- **Never invent verification.** Say plainly what was checked (CI, emulator,
  simulator, real device) and what was not.

## 1. What the user needs

1. A TailRemote host running on the computer they want to control
   (macOS, Windows, or Omarchy / Arch Linux). Host install is covered by
   the upstream project; do not reimplement it here.
2. The phone on the same network as the host: the same Tailscale tailnet
   (recommended), or the same LAN / VPN for Direct mode.
3. TailDesk on the phone (below).

## 2. Install TailDesk

- **Android**: build the debug APK from source or take it from the GitHub
  Actions Android job artifacts. There is no Gradle wrapper in the repo;
  CI generates one (Gradle 8.9). Building locally needs the Android NDK
  toolchain (`aarch64-linux-android-clang`) for the Rust core; without it
  the build stops at the `aws-lc-sys` build script. Install with
  `adb install -r <apk>` when a device is attached.
- **iOS**: there is no `.xcodeproj`; generate it from `ios/project.yml`
  with XcodeGen, then build in Xcode. CI builds an unsigned simulator app
  when the commit message contains `[ci ios]`. A physical iPhone needs the
  user's own signing team; never ask for their Apple ID password.
- Verify the install by launching the app to the connect page. A cold
  start that stays in the foreground with no FATAL in logcat (Android) is
  the minimum bar; connecting to a real host is the real test.

## 3. First connection and My Devices

- Connect once by host address (for example `mac8` short name once a
  tailnet suffix is learned, a full `*.ts.net` name, or a LAN address)
  plus the host token if the host requires one.
- On a successful connection the device is saved. From then on, opening
  the app probes every saved device (`GET /api/device`, no token sent)
  and lists online state, latency, and whether it is already being
  viewed. Tap to connect or switch; long-press to forget, which also
  deletes the stored token.
- Android: if the Tailscale VPN is off, the app sends Tailscale's official
  `com.tailscale.ipn.CONNECT_VPN` broadcast to wake it. It never sends
  DISCONNECT.
- Explain the limit honestly: mobile apps cannot read the local Tailscale
  peer list (sandbox; the official Tailscale app exposes no peer API), so
  zero-config discovery of never-seen devices is impossible on the phone.
  Saved-device probing plus the optional import below is the answer.

## 4. Optional: Tailscale API device import

For users who want new machines to appear without typing anything:

1. The user creates a read-only OAuth client in the Tailscale Admin
   console (Settings -> Trust credentials) with only the
   `devices:core:read` scope. This needs tailnet admin; the credential is
   revocable there at any time.
2. The user pastes the client ID and secret into TailDesk's import
   settings themselves. The secret is stored only in Keystore / Keychain.
3. The app exchanges it at `POST https://api.tailscale.com/api/v2/oauth/token`
   with `scope=devices:core:read`, lists
   `GET /api/v2/tailnet/-/devices`, keeps desktop-OS devices, merges them
   into My Devices, and probes each with `/api/device` for real latency.
4. On 400/401/403 the stored credential is cleared automatically; tell the
   user to create a fresh read-only client rather than widening scopes.
   Never suggest an API access token (broad, expires) or embedding any
   developer secret in the app.

## 5. Troubleshooting

- **Device shows offline**: check the host is running, the phone's
  Tailscale is connected to the same tailnet, and the name resolves.
  Probe manually with `curl -k https://<host>:7443/api/device`; a healthy
  host answers JSON with `"service":"tailremote"`. No answer means
  network/host, not the app.
- **Needs pairing / token rejected**: the host rotated its token or the
  saved token is stale. Reconnect once with the current token; the saved
  device updates in place.
- **Connects but black screen / ICE stalls**: signaling is `tcp:7443`,
  media is peer-to-peer UDP. Check Tailscale ACLs/grants and host firewall
  for viewer-to-host `tcp:7443` + `udp:*`. A DERP relay path adds latency;
  check `tailscale netcheck` on the host for direct vs relay.
- **Import finds nothing**: confirm the OAuth client has exactly
  `devices:core:read`, the tailnet has desktop-OS devices, and those
  hosts actually run TailRemote (import lists tailnet devices; only
  probed TailRemote hosts become connectable).
- **Build failures**: Android without NDK stops at `aws-lc-sys`; iOS needs
  XcodeGen before Xcode sees a project. Prefer the GitHub Actions builds
  when the local toolchain is missing, and say so.

## 6. Reporting bugs

- Redact tailnet DNS names, IPs, emails, and tokens as `<redacted>` in any
  public report. Never attach logs containing tokens or OAuth secrets.
- Include: phone OS and model, app commit or build, host OS and TailRemote
  version, network mode (Tailscale / LAN / VPN), exact error text, and
  whether `/api/device` answered.
- File at `https://github.com/akari-sora/taildesk-mobile/issues` after
  checking for duplicates.
