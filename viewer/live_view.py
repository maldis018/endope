#!/usr/bin/env -S uv run --script
# /// script
# requires-python = ">=3.12"
# dependencies = ["pygame>=2.6"]
# ///
"""Live Suear endoscope viewer with roll correction, relayed through a phone.

The phone joins the scope's Wi-Fi and runs ``suear_snap -F`` (see
client/suear_snap.c), which writes each JPEG frame preceded by a 16-byte
header carrying the scope's raw accelerometer word. This script pulls that
stream over ``adb exec-out``, turns the accelerometer reading into a roll
angle, and rotates each frame so the picture stays upright as the probe is
twisted. Battery status comes from the client's log on the phone.

Keys in the window:
    r      toggle rotation correction
    c      calibrate: treat the current orientation as upright
    f      flip the rotation direction
    q/Esc  quit

Disclaimer: provided as is, with no warranty of correct function.

Last modified: 2026-12-09

Platforms: Python 3.12+, Linux (tested on Fedora, KDE Plasma on Wayland).
Should work wherever pygame and adb run, but only Linux was tested.

Naming conventions: snake_case for functions/variables, PascalCase for
classes, UPPER_CASE for constants.

Non-standard-library imports: pygame. The inline script metadata above lets
``uv`` install it: run ``./viewer/live_view.py`` or
``uv run viewer/live_view.py``.
"""

from __future__ import annotations

import argparse
import io
import json
import logging
import math
import os
import re
import shutil
import struct
import subprocess
import sys
import threading
import time
from dataclasses import dataclass
from pathlib import Path
from typing import BinaryIO, Final

import pygame

logger = logging.getLogger(__name__)

# Paths of the client binary, locally and on the phone.
LOCAL_BINARY: Final[Path] = (
    Path(__file__).resolve().parent.parent / "build" / "suear_snap-android-arm64"
)
REMOTE_BINARY: Final[str] = "/data/local/tmp/suear_snap"
REMOTE_LOG: Final[str] = "/data/local/tmp/suear_live.log"

# Framed stream header written by suear_snap -F.
FRAME_MAGIC: Final[bytes] = b"SUEF"
FRAME_HEADER: Final[struct.Struct] = struct.Struct("<4sIIB3x")
MAX_JPEG_BYTES: Final[int] = 2 * 1024 * 1024

# Below this |(y, z)| in counts (about 1 g = 64) the probe points nearly
# straight up or down and roll is undefined, so the angle is held.
MIN_ROLL_MAGNITUDE_COUNTS: Final[float] = 20.0

# Low-pass factor per frame for the roll vector (0 = frozen, 1 = no smoothing).
ROLL_SMOOTHING: Final[float] = 0.35

# Where the calibration (upright offset, direction) is remembered.
SETTINGS_PATH: Final[Path] = Path.home() / ".config" / "suear-viewer.json"

DEFAULT_WINDOW_PIXELS: Final[int] = 720
BATTERY_LINE: Final[re.Pattern[str]] = re.compile(r"battery (\d+)%( charging)?")


@dataclass(frozen=True)
class Accel:
    """One accelerometer sample in sensor counts (about 64 per g)."""

    x: int
    y: int
    z: int

    @property
    def roll_degrees(self) -> float:
        """Roll around the probe axis (x), from the y and z components."""
        return math.degrees(math.atan2(self.y, self.z))

    @property
    def roll_magnitude(self) -> float:
        """Length of the (y, z) component; small when the probe is vertical."""
        return math.hypot(self.y, self.z)


@dataclass(frozen=True)
class Frame:
    """One JPEG frame plus its accelerometer sample, if the scope sent one."""

    jpeg: bytes
    accel: Accel | None


def decode_accel(word: int) -> Accel:
    """Unpack the accelerometer word from the video header.

    Layout (from getangleyz in libWifiCamera.so, confirmed by a rotation
    test): z = bits 0-8, sign bit 9; y = bits 10-18, sign bit 19;
    x = bits 20-28, sign bit 29. A set sign bit means negative.

    Args:
        word: The u32 at offset 6 of a type-1 video fragment header.

    Returns:
        The decoded sample.

    Examples:
        >>> decode_accel(0x0050FC02)
        Accel(x=5, y=63, z=2)
    """

    def axis(shift: int) -> int:
        value = (word >> shift) & 0x1FF
        return -value if (word >> (shift + 9)) & 1 else value

    return Accel(x=axis(20), y=axis(10), z=axis(0))


def read_exact(stream: BinaryIO, size_bytes: int) -> bytes | None:
    """Read exactly ``size_bytes`` from a pipe, or None at end of stream."""
    chunks = bytearray()
    while len(chunks) < size_bytes:
        chunk = stream.read(size_bytes - len(chunks))
        if not chunk:
            return None
        chunks += chunk
    return bytes(chunks)


def read_frame(stream: BinaryIO) -> Frame | None:
    """Read one framed JPEG from the client's -F output.

    Args:
        stream: The binary stdout of ``adb exec-out suear_snap -F``.

    Returns:
        The next frame, or None when the stream ends.

    Raises:
        ValueError: If the header is corrupt (bad magic or length).
    """
    header = read_exact(stream, FRAME_HEADER.size)
    if header is None:
        return None
    magic, length_bytes, accel_word, flags = FRAME_HEADER.unpack(header)
    if magic != FRAME_MAGIC or not 0 < length_bytes <= MAX_JPEG_BYTES:
        raise ValueError(f"corrupt frame header {header.hex()}")
    jpeg = read_exact(stream, length_bytes)
    if jpeg is None:
        return None
    accel = decode_accel(accel_word) if flags & 1 else None
    return Frame(jpeg=jpeg, accel=accel)


class LatestFrame:
    """Single-slot mailbox: the reader overwrites, the UI takes the newest.

    Dropping stale frames keeps latency low when the UI falls behind.
    """

    def __init__(self) -> None:
        """Create an empty mailbox."""
        self._lock = threading.Lock()
        self._frame: Frame | None = None
        self.received_count = 0
        self.ended = False

    def put(self, frame: Frame) -> None:
        """Store a new frame, replacing any one not yet taken."""
        with self._lock:
            self._frame = frame
            self.received_count += 1

    def take(self) -> Frame | None:
        """Return the newest frame since the last call, or None."""
        with self._lock:
            frame, self._frame = self._frame, None
            return frame


class RollFilter:
    """Smooths the roll angle and applies calibration and direction.

    Smoothing is done on the unit vector rather than the angle so it
    behaves across the -180/180 wrap.
    """

    def __init__(self, offset_degrees: float, direction: int) -> None:
        """Start with a saved calibration.

        Args:
            offset_degrees: Roll reading that counts as upright.
            direction: +1 or -1, the sign applied to the correction.
        """
        self.offset_degrees = offset_degrees
        self.direction = direction
        self._vector: tuple[float, float] | None = None

    def update(self, accel: Accel) -> None:
        """Feed one sample; ignored while the probe points straight up/down."""
        if accel.roll_magnitude < MIN_ROLL_MAGNITUDE_COUNTS:
            return
        sample = (accel.z / accel.roll_magnitude, accel.y / accel.roll_magnitude)
        if self._vector is None:
            self._vector = sample
            return
        cos_part, sin_part = self._vector
        self._vector = (
            cos_part + ROLL_SMOOTHING * (sample[0] - cos_part),
            sin_part + ROLL_SMOOTHING * (sample[1] - sin_part),
        )

    @property
    def roll_degrees(self) -> float | None:
        """Smoothed roll reading, or None before the first usable sample."""
        if self._vector is None:
            return None
        return math.degrees(math.atan2(self._vector[1], self._vector[0]))

    def correction_degrees(self) -> float:
        """Counter-clockwise rotation to apply to the frame for display."""
        roll = self.roll_degrees
        if roll is None:
            return 0.0
        return self.direction * (roll - self.offset_degrees)

    def calibrate(self) -> None:
        """Treat the current orientation as upright."""
        if (roll := self.roll_degrees) is not None:
            self.offset_degrees = roll


@dataclass
class Status:
    """Latest battery reading parsed from the client's log."""

    battery_percent: int | None = None
    charging: bool = False


def load_settings() -> tuple[float, int]:
    """Load the saved calibration, falling back to offset 0, direction +1."""
    try:
        data = json.loads(SETTINGS_PATH.read_text())
        offset = float(data["offset_degrees"])
        direction = 1 if int(data["direction"]) >= 0 else -1
        return offset, direction
    except FileNotFoundError:
        return 0.0, 1
    except (ValueError, KeyError, TypeError, json.JSONDecodeError):
        logger.warning("ignoring unreadable settings in %s", SETTINGS_PATH)
        return 0.0, 1


def save_settings(roll_filter: RollFilter) -> None:
    """Remember the calibration for next time."""
    SETTINGS_PATH.parent.mkdir(parents=True, exist_ok=True)
    SETTINGS_PATH.write_text(
        json.dumps(
            {
                "offset_degrees": roll_filter.offset_degrees,
                "direction": roll_filter.direction,
            }
        )
    )


class PhoneRelay:
    """Runs the client on the phone and exposes its frame and status streams."""

    def __init__(self, serial: str) -> None:
        """Remember which device to use; nothing starts until ``start``."""
        self.serial = serial
        self.video: subprocess.Popen[bytes] | None = None
        self.log_tail: subprocess.Popen[str] | None = None

    def adb(self, *args: str) -> list[str]:
        """Build an adb command line for this device."""
        return ["adb", "-s", self.serial, *args]

    def start(self) -> None:
        """Push the client, then start the video stream and the log tail."""
        if not LOCAL_BINARY.is_file():
            raise FileNotFoundError(f"build {LOCAL_BINARY} first")
        subprocess.run(
            self.adb("push", str(LOCAL_BINARY), REMOTE_BINARY),
            check=True,
            capture_output=True,
        )
        subprocess.run(
            self.adb("shell", f"chmod 755 {REMOTE_BINARY}; true > {REMOTE_LOG}"),
            check=True,
        )
        # exec-out keeps the stream binary-clean but merges the remote
        # stderr into stdout, so the client's stderr goes to a log file.
        # stdin must not be a terminal: if it is, adb gives the remote
        # command a pty and the JPEG bytes never reach our pipe.
        self.video = subprocess.Popen(
            self.adb("exec-out", f"{REMOTE_BINARY} -F 2>{REMOTE_LOG}"),
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
        )
        self.log_tail = subprocess.Popen(
            self.adb("shell", "-T", f"tail -f {REMOTE_LOG}"),
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            text=True,
        )

    def stop(self) -> None:
        """Stop local helpers and the client on the phone."""
        for process in (self.video, self.log_tail):
            if process is not None and process.poll() is None:
                process.terminate()
        # -x matches the process name only; -f would match the shell too.
        subprocess.run(
            self.adb("shell", "pkill -x suear_snap"),
            capture_output=True,
            check=False,
        )


def read_frames_forever(relay: PhoneRelay, mailbox: LatestFrame) -> None:
    """Thread body: move frames from the phone into the mailbox."""
    assert relay.video is not None and relay.video.stdout is not None
    try:
        while (frame := read_frame(relay.video.stdout)) is not None:
            mailbox.put(frame)
    except ValueError:
        logger.exception("video stream corrupted")
    finally:
        mailbox.ended = True


def read_status_forever(relay: PhoneRelay, status: Status) -> None:
    """Thread body: parse battery lines from the client's log."""
    assert relay.log_tail is not None and relay.log_tail.stdout is not None
    for line in relay.log_tail.stdout:
        if match := BATTERY_LINE.search(line):
            status.battery_percent = int(match.group(1))
            status.charging = match.group(2) is not None
            logger.info("%s", line.strip())


def ensure_display_environment() -> None:
    """Point SDL at the desktop session when the terminal has no display set.

    Terminals started by a background service (for example T3 Code's) lack
    WAYLAND_DISPLAY and DISPLAY, and SDL then silently renders off-screen.
    If neither is set, use the first Wayland socket in XDG_RUNTIME_DIR.
    """
    if os.environ.get("WAYLAND_DISPLAY") or os.environ.get("DISPLAY"):
        return
    runtime_dir = os.environ.get("XDG_RUNTIME_DIR")
    if not runtime_dir:
        return
    sockets = sorted(
        path.name
        for path in Path(runtime_dir).glob("wayland-*")
        if not path.name.endswith(".lock") and path.is_socket()
    )
    if sockets:
        os.environ["WAYLAND_DISPLAY"] = sockets[0]
        logger.info("no display set; using Wayland socket %s", sockets[0])


def find_usb_device() -> str:
    """Return the serial of the first USB-attached adb device.

    Raises:
        RuntimeError: If no USB device is attached.
    """
    listing = subprocess.run(
        ["adb", "devices", "-l"], check=True, capture_output=True, text=True
    ).stdout
    for line in listing.splitlines()[1:]:
        fields = line.split()
        if len(fields) >= 2 and fields[1] == "device" and "usb:" in line:
            return fields[0]
    raise RuntimeError("no USB adb device found")


def render_frame(
    screen: pygame.Surface, frame: Frame, roll_filter: RollFilter, rotate: bool
) -> None:
    """Decode, rotate and draw one frame, scaled to fit the window."""
    # convert_alpha: rotate() pads the corners with transparency only when the
    # surface has per-pixel alpha; otherwise it uses the top-left pixel colour.
    image = pygame.image.load(io.BytesIO(frame.jpeg), "frame.jpg").convert_alpha()
    # With rotation on, scale by the frame's diagonal so it always fits and
    # doesn't pulse in size as it turns; otherwise fit its longest side.
    if rotate:
        reference_pixels = math.hypot(*image.get_size())
        image = pygame.transform.rotate(image, roll_filter.correction_degrees())
    else:
        reference_pixels = max(image.get_size())
    window_w, window_h = screen.get_size()
    scale = min(window_w, window_h) / reference_pixels
    size = (round(image.get_width() * scale), round(image.get_height() * scale))
    image = pygame.transform.smoothscale(image, size)
    screen.fill((0, 0, 0))
    screen.blit(image, image.get_rect(center=(window_w // 2, window_h // 2)))
    pygame.display.flip()


def window_title(status: Status, fps: float, rotate: bool) -> str:
    """Compose the window title from battery, frame rate and rotation state."""
    if status.battery_percent is None:
        battery = "battery ?"
    else:
        battery = f"battery {status.battery_percent}%"
        if status.charging:
            battery += " (charging)"
    rotation = "rotation on" if rotate else "rotation off"
    return f"Suear live | {battery} | {fps:.0f} fps | {rotation}"


def handle_key(key: int, roll_filter: RollFilter, rotate: bool) -> bool | None:
    """Apply a key press. Returns the new rotate flag, or None to quit."""
    match key:
        case pygame.K_q | pygame.K_ESCAPE:
            return None
        case pygame.K_r:
            return not rotate
        case pygame.K_c:
            roll_filter.calibrate()
            save_settings(roll_filter)
            logger.info("calibrated: upright = %.1f deg", roll_filter.offset_degrees)
        case pygame.K_f:
            roll_filter.direction = -roll_filter.direction
            save_settings(roll_filter)
            logger.info("rotation direction %+d", roll_filter.direction)
    return rotate


def run_window(mailbox: LatestFrame, status: Status, roll_filter: RollFilter) -> None:
    """Main UI loop: show the newest frame until the window is closed."""
    pygame.init()
    driver = pygame.display.get_driver()
    if driver in {"offscreen", "dummy", "evdev", "KMSDRM"}:
        raise RuntimeError(
            f"no desktop display available (SDL picked {driver!r}); "
            "set WAYLAND_DISPLAY or DISPLAY"
        )
    logger.debug("SDL video driver: %s", driver)
    screen = pygame.display.set_mode(
        (DEFAULT_WINDOW_PIXELS, DEFAULT_WINDOW_PIXELS), pygame.RESIZABLE
    )
    # Black until the first frame arrives (and after resizes, via render_frame).
    screen.fill((0, 0, 0))
    pygame.display.flip()
    clock = pygame.time.Clock()
    rotate, shown, window_start = True, 0, time.monotonic()
    first_drawn = False
    while not mailbox.ended:
        for event in pygame.event.get():
            if event.type == pygame.QUIT:
                return
            if event.type == pygame.KEYDOWN:
                if (new_rotate := handle_key(event.key, roll_filter, rotate)) is None:
                    return
                rotate = new_rotate
        if (frame := mailbox.take()) is not None:
            if frame.accel is not None:
                roll_filter.update(frame.accel)
            render_frame(screen, frame, roll_filter, rotate)
            if not first_drawn:
                logger.info("first frame drawn (SDL driver %s)", pygame.display.get_driver())
                first_drawn = True
            shown += 1
        elapsed_seconds = time.monotonic() - window_start
        if elapsed_seconds >= 1.0:
            fps = shown / elapsed_seconds
            pygame.display.set_caption(window_title(status, fps, rotate))
            shown, window_start = 0, time.monotonic()
        clock.tick(60)
    logger.error("video stream ended")


def build_parser() -> argparse.ArgumentParser:
    """Build the command-line parser."""
    parser = argparse.ArgumentParser(
        description=(
            "Live Suear endoscope viewer with roll correction. Needs an "
            "Android phone on USB that has joined the scope's Suear-XXXX Wi-Fi."
        ),
        epilog="Keys: r rotation on/off, c calibrate upright, f flip, q quit.",
    )
    parser.add_argument(
        "-s",
        "--serial",
        help="adb serial of the phone (default: first USB device)",
    )
    parser.add_argument(
        "-v", "--verbose", action="store_true", help="debug logging"
    )
    return parser


def main() -> None:
    """Entry point: start the phone relay and show the window."""
    args = build_parser().parse_args()
    logging.basicConfig(
        level=logging.DEBUG if args.verbose else logging.INFO,
        format="%(asctime)s %(levelname)s %(message)s",
    )
    if shutil.which("adb") is None:
        sys.exit("adb not found on PATH")
    if args.serial is not None and not re.fullmatch(r"[A-Za-z0-9._:-]+", args.serial):
        sys.exit(f"invalid adb serial: {args.serial!r}")
    try:
        serial = args.serial or find_usb_device()
    except RuntimeError as error:
        sys.exit(str(error))

    ensure_display_environment()
    relay = PhoneRelay(serial)
    mailbox, status = LatestFrame(), Status()
    roll_filter = RollFilter(*load_settings())
    try:
        relay.start()
        threading.Thread(
            target=read_frames_forever, args=(relay, mailbox), daemon=True
        ).start()
        threading.Thread(
            target=read_status_forever, args=(relay, status), daemon=True
        ).start()
        run_window(mailbox, status, roll_filter)
    except (FileNotFoundError, subprocess.CalledProcessError) as error:
        sys.exit(f"could not start the phone relay: {error}")
    except RuntimeError as error:
        sys.exit(str(error))
    except KeyboardInterrupt:
        pass  # Ctrl+C in the terminal: quit quietly; cleanup runs below
    finally:
        relay.stop()
        pygame.quit()


if __name__ == "__main__":
    main()
