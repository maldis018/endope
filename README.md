<img src="assets/icon.svg" width="64" height="64" alt="">

# Endope

A small, modern Android viewer for Suear Wi-Fi ear scopes. Open the app and within a couple of seconds you get a live picture that stays upright as you twist the probe. Battery level is always visible, and one tap saves a snapshot to your photos.

Endope is an unofficial, independent project. It is not affiliated with or endorsed by the makers of Suear or of the official app. It talks to the scope over the same local Wi-Fi protocol, worked out from the official app (see [docs/protocol.md](docs/protocol.md)).

## Features

- **Connects on its own.** Endope checks whether the phone is already on the scope's network. If it isn't, it asks Android to join the scope's open Wi-Fi. The first time, Android shows a one-tap approval dialog. After that, reconnecting (including after the scope restarts or Wi-Fi drops) needs no taps.
- **Upright picture.** The scope's accelerometer is used to counter-rotate the picture as the probe turns. You can calibrate "this way up" with a long press, flip the direction, or turn auto-rotate off. An optional circular mask hides the spinning square corners.
- **Pinch to zoom**, double tap to reset.
- **Status at a glance:** scope battery and charging, link quality, and a reconnecting indicator. A warning appears when the scope battery runs low.
- **Snapshots** saved to `Pictures/Endope`, either as seen (rotated and masked) or as the original camera frame. A thumbnail opens the last picture in your gallery.
- **Scope light** switched on at connect, with a setting to turn it off (the scope gets warm with it on).
- Light and dark themes that follow the system, a landscape layout with side rails, TalkBack labels and actions, and keep-screen-on while viewing.

Not included: video recording (planned), an in-app gallery, accounts, ads, analytics, or any network use beyond the scope.

## Requirements

- Android 10 (API 29) or newer.
- A Suear Wi-Fi scope. Endope looks for a network named `Suear-XXXX` and the scope at `192.168.1.1`.
- An active VPN can block the connection to the scope; Endope tells you when that happens.
- On Android 17 and newer, Endope needs the Nearby devices permission to reach the scope at all. It asks when you tap Connect.

## Install

There are no published releases yet. Build the debug APK (below) and install it with:

```sh
adb install app/build/outputs/apk/debug/app-debug.apk
```

## Using it

1. Turn the scope on and open Endope.
2. Tap **Connect** and approve the Wi-Fi dialog the first time.
3. Twist the probe: the picture stays upright. To calibrate, hold the probe the way you want "up" to be and long press the picture.
4. Tap the shutter to save a snapshot. Tap the gear for settings: mask, rotation, snapshot style, scope light, keep screen on, and a debug panel with frame rate and accelerometer readings.

## For developers

### Repository layout

| Path | What it is |
|---|---|
| `app/` | The Android app (Kotlin, Jetpack Compose, Material 3). |
| `protocol/` | The scope protocol as a pure Kotlin/JVM module with no Android imports: packets, frame assembly, roll filter and the session state machine. Unit-tested on the desktop. |
| `client/suear_snap.c` | A small C client that grabs frames, reads battery and writes raw packet dumps. Builds on Linux and Android (NDK). |
| `viewer/live_view.py` | A desktop live viewer (pygame) that relays frames from a phone running `suear_snap` over `adb`. |
| `tools/mock_cam.py` | A mock scope for testing the app without hardware, including replaying recorded dumps. |
| `tools/suear_dump.py` | Reads raw dumps from `suear_snap -R` (summaries and per-fragment listings). |
| `docs/protocol.md` | The wire protocol: commands, video fragments, status push, accelerometer, and what was confirmed on a real scope. |
| `docs/android-app-plan.md` | The app's design and phase plan. |

### Build and test

Prerequisites:

- The Android SDK with platform `android-37.0`, found through `ANDROID_HOME` or a gitignored `local.properties` containing `sdk.dir=...`.
- Any JDK 17 or newer to launch the Gradle wrapper. The build compiles with a JDK 21 toolchain, which Gradle downloads on first use through the foojay resolver.

The full gate, as CI runs it:

```sh
./gradlew assembleDebug :protocol:test :app:testDebugUnitTest :app:lintDebug
```

The debug APK lands at `app/build/outputs/apk/debug/app-debug.apk`. Android Studio is not required.

CI also builds the C client and runs the Python checks:

```sh
gcc -O2 -Wall -Wextra -Werror -o /tmp/suear_snap client/suear_snap.c -lm
uvx ruff check viewer tools
uv run --python 3.12 python -m unittest discover -s tools
```

The Compose BOM is held at 2026.09.00 because Compose 1.13 requires compileSdk 37.1 and the SDK used here has 37.0. Bump both together.

### Testing without a scope

Run the mock camera on your computer, bound to an address the phone can reach:

```sh
python3 tools/mock_cam.py --host <your computer's LAN IP>
# or replay a recorded session:
python3 tools/mock_cam.py --host <IP> --replay protocol/src/test/resources/fixtures/p0_fixture.sdump
```

Then start a debug build pointed at it:

```sh
adb shell am start -n dev.aldis.endope/.MainActivity --es camera_host <IP>
```

The `camera_host` override exists only in debug builds. `python3 tools/mock_cam.py --help` lists options for dropped fragments, stalls, battery level and more.

### Contributing

Keep the protocol module free of Android imports so it stays testable on the JVM. Every guard or error branch gets a test that fails when the guard is removed. Run the full gate before opening a pull request.
