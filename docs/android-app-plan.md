# Android app plan

**Endope** is a small, modern Android replacement for the Suear app. It connects to the scope, shows the live picture upright, shows battery, and saves snapshots. Nothing else unless it earns its place.

Inputs: [protocol.md](protocol.md), the working C client (`client/suear_snap.c`) and the desktop viewer (`viewer/live_view.py`), whose roll filter and frame handling carry over directly.

## Decisions already made

- Android app, after the protocol work.
- LED is always on. The app sends LED on at connect and has no LED control.
- Name: **Endope**. App ID `dev.aldis.endope`, photos in `Pictures/Endope`. Name conflict check on 2026-12-19 (web and Justia trademark listings, not an official USPTO or EUIPO search) found no app or trademark using it; run an official search before any Play Store release.
- The picture is shown square and rotated upright by default. A **circular mask** like the Suear app's is an option, off by default, for people who find the spinning square distracting.
- Snapshots are saved as seen: rotated, and masked if the mask is on. Saving the original camera JPEG is a setting.
- No hardware-button feature. The scope's button does not report presses over Wi-Fi.
- No exposure or image controls. The scope rejects them (status 2) and auto-exposure is all there is.

## Goals and non-goals

Goals:

1. Open the app, and within a couple of seconds see a live, upright picture.
2. Battery level and charging state always visible.
3. One-tap snapshot saved to the phone's photo library.
4. Survives the real-world mess: camera restarts, dropped frames, the phone wandering off to mobile data.

Non-goals for v1: video recording, an in-app gallery, multiple cameras, cloud anything, accounts, ads, analytics. Video recording is wanted, as a later phase (see Phase 6).

## Technology

| Area | Choice | Why |
|---|---|---|
| Language | Kotlin | Standard for new Android work. |
| UI | Jetpack Compose with Material 3 | Modern look with little code; dynamic colour (Material You) for free. |
| Concurrency | Kotlin coroutines and Flow | Natural fit for a packet stream and a state machine. |
| Protocol | Pure Kotlin, `DatagramSocket` | No NDK. The protocol is small, and a JVM module can be unit-tested on the desktop. |
| Settings | Jetpack DataStore (Preferences) | Replaces `~/.config/suear-viewer.json`. |
| Snapshots | `MediaStore` into `Pictures/Endope` | No storage permission needed on API 29 and up. |
| Build | Gradle wrapper, Kotlin DSL, version catalog | Reproducible from the command line; no Android Studio required. |
| DI | None, a hand-written app container | Two or three objects do not need Hilt. |

- Application ID: `dev.aldis.endope`.
- minSdk 29 (Android 10): gives `WifiNetworkSpecifier` for in-app connection and scoped storage for snapshots without permissions. targetSdk and compileSdk 37, matching the installed platform.
- JDK: the installed OpenJDK 27 is likely newer than the Android Gradle Plugin supports. Use a JDK 21 toolchain (Gradle toolchains can provision it).

## Architecture

Two Gradle modules:

```
:protocol   pure Kotlin/JVM, no Android imports
:app        Android, Compose UI, depends on :protocol
```

### `:protocol`

- `Packets.kt`: command header encode/decode (magic `EE FF EE FF`, seq, cmd, status, length), command builders (devinfo 0x01, LED 0x0a, open video 0x04), status payload decode (battery, charging, sensor ok), accelerometer word decode. Ported from `suear_snap.c` and `decode_accel` in `live_view.py`.
- `FrameAssembler`: collects type-1 fragments into JPEG byte arrays. Keyed by frame id, with fragment order and completeness taken from packet-sequence contiguity plus the last flag and an `FF D8` start. Phase 0 found byte 4 is a count on the last fragment only, not an index, so a byte 4 mismatch is counted, not treated as a drop (see protocol.md "Phase 0 results"). Drops incomplete frames, never stitches across frames. The fragment count per frame varies with the picture (11 to 31 seen), so it is never hard-coded. Emits `Frame(jpeg, accel, frameId, receivedAt)`.
- `RollFilter`: port of the Python filter. Unit-vector smoothing (0.35), holds the angle when `|(y, z)|` is under 20, offset and direction, calibrate.
- `ScopeSession`: the state machine and sockets (below). Takes a socket factory so the app can bind sockets to the Wi-Fi network and tests can use loopback.
- `CameraAddress`: defaults to `192.168.1.1`, overridable in debug builds for the mock camera.

### `ScopeSession` state machine

```
Idle -> Connecting -> Streaming -> Reconnecting -> Streaming ...
                \-> Failed(reason)
```

- Connecting: bind the picture socket (ephemeral), bind the status socket (10007), send devinfo, send LED on, send open video with the picture port.
- Streaming: three coroutines on `Dispatchers.IO`: picture receiver feeding the assembler, status receiver (acking when byte 8 is set, as the C client does), and a watchdog.
- Watchdog: no frame for 2 s re-sends open video (what the C client does today and what recovered from the button-hold restart). No frame for about 10 s moves to `Reconnecting`, which re-runs devinfo and open video. Reports `Failed` only when the Wi-Fi network itself is gone.
- Outputs: `StateFlow<SessionState>`, `StateFlow<Battery?>`, `SharedFlow<Frame>` with a buffer of 1 and drop-oldest, so a slow decoder skips frames instead of falling behind (same as the desktop `LatestFrame` mailbox).
- Stats for the debug overlay: fps, dropped frames, last status time.

### `:app`

- `WifiConnector`: finds or joins the scope's network. If the phone is already on an SSID starting `Suear-`, use that `Network`. Otherwise request one with `WifiNetworkSpecifier` (SSID prefix pattern), which shows the system "connect to device" dialog and keeps mobile data working for everything else.
- Network binding (important): the scope's AP has no internet, so Android may send traffic over mobile data instead. That is why testing so far needed mobile data off. Every socket gets `Network.bindSocket()` with the Wi-Fi `Network`, so mobile data can stay on.
- `FrameDecoder`: decodes JPEG off the main thread with `BitmapFactory` and `inBitmap` reuse (all frames are 480x480), so there is no per-frame allocation churn at 17 fps.
- `ViewerViewModel`: owns the session for the lifetime of the viewer screen, starts it in `onStart`, stops it in `onStop` (sockets closed, LED left as is). Combines frame, roll angle, battery and state into one UI state.
- `SnapshotSaver`: default renders the frame as seen (rotated, masked if the mask is on, black outside the picture) to a JPEG in MediaStore. A setting saves the original camera JPEG bytes instead (unrotated, lossless).
- `SettingsRepository`: DataStore for auto-rotate, circular mask, rotation offset, flip direction, snapshot orientation, keep screen on.

## Screens and design

The look: Material 3, dynamic colour, edge-to-edge, dark by default around the picture. The picture is the product, so chrome is minimal and floats over it.

### 1. Connect screen

Shown when there is no session. Centred illustration (the app icon), one line of status, one primary button.

- "Turn on the scope and tap Connect". Tapping runs `WifiConnector`.
- While connecting: progress indicator and "Looking for Suear-XXXX".
- Failure: plain message and a retry button. Examples: "No scope found nearby", "Connected to Wi-Fi but the scope did not answer".
- If the phone is already on the scope's network when the app opens, skip straight to the viewer.

### 2. Viewer screen (the main screen)

- Full-screen black background, picture centred and scaled to fit the rotated diagonal (as the desktop viewer does, so it doesn't pulse in size while rotating). Rotation is a Compose `graphicsLayer { rotationZ = angle }`, done on the GPU.
- Circular mask (when on): `clip(CircleShape)` on the picture layer, the circle inscribed in the 480x480 frame. A circle looks the same at every angle, so only the content turns and the edge stays still. With the mask on, the picture is scaled by its side instead of its diagonal, so it is about 40% larger on screen.
- Top bar, translucent: battery icon with percentage and a charging bolt, connection quality dot (green streaming, amber reconnecting), settings button.
- Bottom: one large circular shutter button (snapshot), with a small auto-rotate toggle to its side. A brief flash and haptic tick on capture, and a thumbnail that opens the saved photo in the system photo viewer.
- Gestures: pinch to zoom and pan (digital zoom, handy for inspecting), double-tap to reset. Long-press the picture to calibrate "this way up".
- Rotation of the phone: the viewer works in portrait and landscape; the picture rotation is independent of the phone's.
- Screen stays on while streaming.
- Reconnecting: last frame stays up, dimmed, with "Reconnecting..." chip. Never a blank screen.
- Low battery (20% and under, not charging): a one-time snackbar.

### 3. Settings (bottom sheet from the viewer)

- Auto-rotate on/off
- Circular mask on/off (off by default)
- Flip rotation direction
- Calibrate upright / reset calibration
- Snapshot: as seen (default) / original
- Keep screen on
- Debug section (collapsed): fps, dropped frames, raw accelerometer, devinfo strings (firmware `V10`, chip, MAC), camera address override in debug builds
- About: version, licences

### Branding

- Name: Endope. Launcher label "Endope".
- Adaptive launcher icon and monochrome themed icon, derived from `assets/icon.svg`.

## Phases

Each phase ends with something runnable and a check that proves it.

### Phase 0: close the protocol questions that affect the design

Using the existing C client on the phone:

1. Fragment index: log byte 4 for every fragment of several frames. If it counts 0, 1, 2..., key the assembler by index. Check: a 60 s log shows the pattern. Result: byte 4 is a count, not an index (protocol.md "Phase 0 results").
2. Keepalive: stream for 10 minutes without re-sending open video. Check: frames still arriving at the end, or note the interval at which they stop.
3. AP security: is `Suear-XXXX` open or password-protected? Decides what `WifiNetworkSpecifier` needs.
4. Two clients: does the scope serve two phones, or does the second one steal the stream? Decides the error message.
5. Record a fixture: add a raw-dump mode to `suear_snap` (every datagram with a timestamp) and capture about 10 s of video plus status, including a dropped frame. This becomes the unit-test fixture for `:protocol`.

### Phase 1: project skeleton

- Gradle wrapper, version catalog, `:protocol` and `:app` modules, Compose and Material 3, app ID, minSdk 29, empty Connect screen, adaptive icon.
- Check: `./gradlew assembleDebug` succeeds, the APK installs over USB adb and launches.

### Phase 2: protocol module

- Port packets, assembler, roll filter, session state machine.
- Unit tests: header round trip, status decode (the observed `0x0116` gives 11%, not charging), accelerometer decode (the observed rest values), roll filter wrap-around (same case as the Python test), assembler on the Phase 0 fixture (expected frame count, dropped frame dropped and never stitched), session against a loopback fake camera (connect, stream, camera goes silent, re-send, recover).
- Check: `./gradlew :protocol:test` passes on the desktop, no phone needed.

### Phase 3: first light on the phone

- `WifiConnector`, socket binding, decoder, a bare viewer that shows frames with no controls.
- Check: with mobile data on, the phone connects and shows a live picture at about 17 fps. This is the milestone that replaces the adb relay.

### Phase 4: the real viewer

- Rotation with the roll filter, circular mask option, battery and charging in the top bar, reconnect handling, keep screen on, pinch zoom, settings sheet with DataStore.
- Check: twist the probe and the picture stays upright, with and without the mask; plug in the charger and the bolt appears within one status interval (1.5 s seen in Phase 0 at a low battery, about 4 s documented before); power-cycle the scope and the app recovers without a tap.

### Phase 5: snapshots and polish

- Shutter, MediaStore save, thumbnail, haptics, Connect screen states and error copy, predictive back, dark and light themes, accessibility labels and touch targets, landscape layout.
- Check: snapshot appears in Google Photos (or the system gallery) under `Pictures/Endope`; TalkBack reads every control.

### Phase 6 (later): video recording

- Record button beside the shutter. Encode frames as seen (rotated, masked if on) to H.264 MP4 with `MediaCodec` and `MediaMuxer`, saved to `Movies/Endope`. The camera's PCM audio packets (type 5) are a possible extra, unverified on this scope.
- Frame timing comes from receive timestamps, so dropped frames hold the previous image rather than speeding the video up.
- Check: a 1-minute recording plays back in the system gallery at real speed, upright.

### Release

- Signed release build with R8. Sideload, or GitHub releases. Play Store is not required for personal use; if wanted later, it needs a privacy policy (simple: the app collects nothing) and the nearby-Wi-Fi permission declaration.

## Permissions

- `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_NETWORK_STATE`.
- `NEARBY_WIFI_DEVICES` (API 33 and up, with `neverForLocation`) for `WifiNetworkSpecifier`; on API 29 to 32 that needs `ACCESS_FINE_LOCATION` instead. Asked for only when the user taps Connect, and only if the phone is not already on the scope's network.
- `ACCESS_LOCAL_NETWORK` (API 37 and up) for any traffic to the scope, even when the phone is already on its network. Without it Android drops the packets (UDP sends fail with EPERM), which first showed on an Android 17 phone on 2026-12-28. Asked for together with the one above, when the user taps Connect; both are in the Nearby devices group, so there is one prompt at most.
- No camera, storage, or microphone permissions. (The Suear app asks for camera and location; this app does not need the camera one.)

## Testing strategy

- `:protocol` unit tests on the JVM, driven by the Phase 0 fixture and a loopback fake camera. Fast, no hardware.
- Debug builds can point at a different camera address, so the existing `mock_cam.py` (or a Kotlin port) can serve an emulator. The emulator needs `adb emu redir` for UDP 10007 and the picture port, so the real phone is the main test device and the emulator is a fallback.
- Manual hardware checklist per phase (the checks above), run on the real scope.
- Compose UI tests only for the Connect screen states; the viewer is verified by hand.

## Risks

| Risk | Effect | Mitigation |
|---|---|---|
| Android routes traffic to mobile data | No video | Bind every socket to the Wi-Fi `Network`; use `WifiNetworkSpecifier`. |
| Android drops a no-internet Wi-Fi network | Stream stops | Specifier networks are held while requested; the session reconnects on loss. |
| About 6% frame loss | Stutter | Show the last good frame; never show partial frames. |
| Camera restarts (seen after a long button hold) | Freeze | Watchdog re-sends open video, then full reconnect. |
| Battery reading is voltage-based and jumps while charging | Misleading level | Show the bolt prominently while charging; consider smoothing the reported value. |
| Decoder too slow on older phones | Lag | Drop-oldest frame buffer and `inBitmap` reuse. 480x480 JPEG at 17 fps is light. |
| AGP and JDK 27 mismatch | Build fails | Gradle toolchain pinned to JDK 21. |

## Desktop tools

Kept for debugging: `viewer/live_view.py` (the Python viewer) and `client/suear_snap.c`, which it pushes to the phone as the relay. The ffplay script `scripts/live.sh` was removed on 2026-12-19.

## Open decisions for the user

None at the moment. Name, snapshot default, the mask option and video recording were decided on 2026-12-19.
