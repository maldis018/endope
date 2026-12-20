#!/usr/bin/env -S uv run --script
# /// script
# requires-python = ">=3.12"
# dependencies = []
# ///
"""Mock Suear camera for testing suear_snap on loopback.

Plays the scope on 127.0.0.1: answers device info (0x01), LED (0x0a) and open
video (0x04) on UDP 10005 and 10006, then streams type-1 picture fragments of
a small valid JPEG to the picture port the client named in open video, and
pushes status packets to UDP 10007. The wire format is in docs/protocol.md.

Usage:
    ./tools/mock_cam.py                       # then, in another shell:
    client/suear_snap -i 127.0.0.1 -R cap.sdump -n 0 -t 5 -S > /dev/null
    ./tools/suear_dump.py summary cap.sdump

Options worth knowing:
    --drop-every N    omit one fragment of every Nth frame (the middle one, or
                      with --drop-which last the last one, which the client
                      can only notice when the next frame id arrives)
    --stop-after S    go silent S seconds after open video, to exercise the
                      client's re-send (a new open video resumes the stream,
                      as it did on the real scope; suear_snap -N never sends it)
    --resume-after D  with --stop-after, resume by itself after D more seconds
    --max-frames N    stop streaming after N frames (makes runs countable)
    --replay DUMP     replay the received picture and status datagrams of a
                      raw dump with their original timing

The client's open video payload differs by address: at 192.168.1.1 it carries
the picture port (and aux port) only, 4 bytes; at any other address, such as
127.0.0.1, it adds a u32 time(), 8 bytes. The mock reads only the first two
bytes (the picture port), so it accepts both.

Disclaimer: provided as is, with no warranty of correct function.

Last modified: 2026-12-19

Platforms: Python 3.12+, standard library only. Tested on Linux.

Naming conventions: snake_case for functions/variables, PascalCase for
classes, UPPER_CASE for constants.

Non-standard-library imports: none (suear_dump.py from this directory is
used for --replay). The inline script metadata above lets ``uv`` run it
directly: ``./tools/mock_cam.py`` or ``uv run tools/mock_cam.py``.
"""

from __future__ import annotations

import argparse
import base64
import select
import signal
import socket
import struct
import sys
import threading
import time
from pathlib import Path
from typing import Final

import suear_dump

CMD_MAGIC: Final[bytes] = bytes.fromhex("eeffeeff")
PORT_INFO: Final[int] = 10005
PORT_VIDEO: Final[int] = 10006
PORT_STATUS: Final[int] = 10007

CMD_DEVINFO: Final[int] = 0x0001
CMD_OPEN_VIDEO: Final[int] = 0x0004
CMD_STATUS: Final[int] = 0x0009
CMD_LED: Final[int] = 0x000A

STATUS_OK: Final[int] = 0
STATUS_ERROR: Final[int] = 2  # what the real scope returns for commands it lacks

# Commands each port answers.
INFO_COMMANDS: Final[frozenset[int]] = frozenset({CMD_DEVINFO, CMD_LED})
VIDEO_COMMANDS: Final[frozenset[int]] = frozenset({CMD_OPEN_VIDEO})

# A 32x32 gradient JPEG, 316 bytes. Frames are this plus a padding comment.
TINY_JPEG: Final[bytes] = base64.b64decode(
    "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDABQODxIPDRQSEBIXFRQYHjIhHhwcHj0sLiQySUBMS0dARkVQWnNi"
    "UFVtVkVGZIhlbXd7gYKBTmCNl4x9lnN+gXz/2wBDARUXFx4aHjshITt8U0ZTfHx8fHx8fHx8fHx8fHx8fHx8"
    "fHx8fHx8fHx8fHx8fHx8fHx8fHx8fHx8fHx8fHx8fHz/wAARCAAgACADASIAAhEBAxEB/8QAFgABAQEAAAAA"
    "AAAAAAAAAAAAAAMF/8QAFRABAQAAAAAAAAAAAAAAAAAAABL/xAAXAQEBAQEAAAAAAAAAAAAAAAAABgEF/8QA"
    "FREBAQAAAAAAAAAAAAAAAAAAABT/2gAMAwEAAhEDEQA/AMiikqKZMo6FaKSoomKEqKTopRTOFQpRSdFExQ//"
    "2Q=="
)
MAX_COMMENT_BYTES: Final[int] = 0xFFFF - 2

MAX_FRAGMENTS_PER_FRAME: Final[int] = 255  # byte 4 of the header is a u8
HEADER_LEN: Final[int] = 16
MAX_FRAGMENT_BYTES: Final[int] = (
    4096 - HEADER_LEN
)  # the client reads datagrams of up to 4096
IMAGE_WIDTH: Final[int] = (
    640  # the real header says 640x480 even though the JPEG is 480x480
)
IMAGE_HEIGHT: Final[int] = 480
MAC_TAIL: Final[bytes] = bytes.fromhex("a19f")
ACCEL_AT_REST: Final[tuple[int, int, int]] = (
    -4,
    58,
    -31,
)  # x, y, z as observed on the scope
FLAGS_ACCEL_VALID: Final[int] = 0x01


def pack_accel(x: int, y: int, z: int) -> int:
    """Pack the accelerometer word of a type-1 header (docs/protocol.md).

    z is bits 0-8 (sign bit 9), y bits 10-18 (sign bit 19), x bits 20-28
    (sign bit 29).
    """
    word = 0
    for shift, value in ((0, z), (10, y), (20, x)):
        if abs(value) > 0x1FF:
            raise ValueError(f"accelerometer value {value} does not fit in 9 bits")
        word |= abs(value) << shift
        if value < 0:
            word |= 1 << (shift + 9)
    return word


def build_jpeg(frame_no: int, size: int) -> bytes:
    """A valid JPEG of about ``size`` bytes: TINY_JPEG plus a padding comment."""
    label = f"mock frame {frame_no}".encode()
    pad = max(0, size - len(TINY_JPEG) - 4 - len(label))
    comment = label + b"\x00" * pad
    if len(comment) > MAX_COMMENT_BYTES:
        raise ValueError(f"frame size {size} is too large for one JPEG comment")
    return (
        TINY_JPEG[:2]
        + b"\xff\xfe"
        + struct.pack(">H", len(comment) + 2)
        + comment
        + TINY_JPEG[2:]
    )


def build_reply(request: bytes, status: int, payload: bytes = b"") -> bytes:
    """A command reply: the request's magic, seq and command, then status and payload."""
    return (
        CMD_MAGIC
        + request[4:8]
        + bytes([0x01, status])
        + struct.pack("<H", len(payload))
        + payload
    )


def devinfo_payload() -> bytes:
    """0x80 bytes shaped like the real scope's reply (docs/protocol.md "Observed")."""
    strings = [
        b"YPC",
        b"BK7231U-XRH-X6",
        b"wifi disconnected",
        b"V10",
        b"BK7231U-XRH-Suear-mock",
    ]
    body = bytes([0x01]) + b"".join(s + b"\x00" for s in strings)
    body += bytes.fromhex("44730727a19f")  # a MAC, 44:73:07:27:a1:9f
    return body.ljust(0x80, b"\x00")  # capability byte +0x7c stays 0: no aux port


class MockCamera:
    """The camera: two command ports, a picture stream and status pushes.

    Counters (``frames_sent``, ``frames_dropped``, ``fragments_sent``,
    ``status_sent``) say what was put on the wire, so a test can compare them
    with what a client captured. A frame counts in ``frames_dropped`` when a
    fragment was deliberately omitted, and in ``frames_sent`` always.
    """

    def __init__(
        self,
        host: str = "127.0.0.1",
        info_port: int = PORT_INFO,
        video_port: int = PORT_VIDEO,
        status_port: int = PORT_STATUS,
        fps: float = 17.0,
        frame_bytes: int = 18000,
        fragment_bytes: int = 1400,
        drop_every: int = 0,
        drop_which: str = "middle",
        stop_after: float | None = None,
        resume_after: float | None = None,
        max_frames: int | None = None,
        status_interval: float = 4.0,
        battery: int = 52,
        byte4: str = "last-count",
        status_acks: bool = False,
        replay: list[suear_dump.Record] | None = None,
        verbose: bool = False,
    ) -> None:
        if fps <= 0:
            raise ValueError("fps must be positive")
        if not 1 <= fragment_bytes <= MAX_FRAGMENT_BYTES:
            raise ValueError(f"fragment size must be 1 to {MAX_FRAGMENT_BYTES} bytes")
        if drop_every < 0:
            raise ValueError("drop-every must not be negative")
        if drop_which not in ("middle", "last"):
            raise ValueError("drop-which must be 'middle' or 'last'")
        if byte4 not in ("count", "last-count"):
            raise ValueError("byte4 must be 'count' or 'last-count'")
        if status_interval <= 0:
            raise ValueError("status interval must be positive")
        if not 0 <= battery <= 100:
            raise ValueError("battery must be 0 to 100")
        if resume_after is not None and stop_after is None:
            raise ValueError("resume-after needs stop-after")
        frame_len = len(build_jpeg(0, frame_bytes))
        self.fragments_per_frame = -(-frame_len // fragment_bytes)
        if self.fragments_per_frame > MAX_FRAGMENTS_PER_FRAME:
            raise ValueError(
                f"frames of {self.fragments_per_frame} fragments do not fit the one byte "
                f"fragment count (at most {MAX_FRAGMENTS_PER_FRAME}); raise fragment-bytes "
                "or lower frame-bytes"
            )
        if drop_every and self.fragments_per_frame < 3:
            raise ValueError(
                "drop-every needs frames of at least 3 fragments "
                f"(these are {self.fragments_per_frame}); raise frame-bytes or lower fragment-bytes"
            )
        self.host = host
        self.fps = fps
        self.frame_bytes = frame_bytes
        self.fragment_bytes = fragment_bytes
        self.drop_every = drop_every
        self.drop_which = drop_which
        self.stop_after = stop_after
        self.resume_after = resume_after
        self.max_frames = max_frames
        self.status_interval = status_interval
        self.battery = battery
        self.byte4 = byte4
        self.status_acks = status_acks
        self.replay = replay
        self.verbose = verbose

        self.frames_sent = 0
        self.frames_dropped = 0
        self.fragments_sent = 0
        self.status_sent = 0
        self.status_acks_received = 0
        self.open_video_requests = 0
        self.finished = threading.Event()

        self._info = self._bind(info_port)
        try:
            self._video = self._bind(video_port)
        except OSError:
            self._info.close()
            raise
        self.info_port = self._info.getsockname()[1]
        self.video_port = self._video.getsockname()[1]
        self._out = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self._status_port = status_port
        self._lock = threading.Lock()
        self._stop = threading.Event()
        self._threads: list[threading.Thread] = []
        self._dest: tuple[str, int] | None = None
        self._led_status = 1  # on, brightness 100, as the real scope reports
        self._led_value = 100
        self._first_open: float | None = None
        self._silent = False
        self._outage_done = False
        self._silent_since = 0.0
        self._resume_requested = False
        self._seq = 0
        self._frame_id = 0

    def _bind(self, port: int) -> socket.socket:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            sock.bind((self.host, port))
        except OSError:
            sock.close()
            raise
        return sock

    def _log(self, text: str) -> None:
        if self.verbose:
            print(f"mock_cam: {text}", file=sys.stderr, flush=True)

    # Command handling

    def handle_command(
        self, data: bytes, source: tuple[str, int], port_kind: str
    ) -> bytes | None:
        """Reply to one datagram on the info or video port, or None to stay silent."""
        if len(data) < 12 or data[:4] != CMD_MAGIC:
            return None
        cmd = struct.unpack_from("<H", data, 6)[0]
        known = INFO_COMMANDS if port_kind == "info" else VIDEO_COMMANDS
        if cmd not in known:
            return build_reply(data, STATUS_ERROR)
        if cmd == CMD_DEVINFO:
            return build_reply(data, STATUS_OK, devinfo_payload())
        if cmd == CMD_LED:
            return self._handle_led(data)
        return self._handle_open_video(data, source)

    def _handle_led(self, data: bytes) -> bytes:
        if len(data) < 15:
            return build_reply(data, STATUS_ERROR)
        op_byte = data[12]
        if op_byte >> 4 == 1:  # set; a get (op 0) just reads
            self._led_status, self._led_value = data[13], data[14]
        return build_reply(
            data, STATUS_OK, bytes([op_byte, self._led_status, self._led_value])
        )

    def _handle_open_video(self, data: bytes, source: tuple[str, int]) -> bytes:
        # Payload: u16 picture port, then either a u16 aux port (4 bytes in
        # all at 192.168.1.1) or aux port plus u32 time() (8 bytes elsewhere).
        if len(data) < 14:
            return build_reply(data, STATUS_ERROR)
        picture_port = struct.unpack_from("<H", data, 12)[0]
        if picture_port == 0:
            return build_reply(data, STATUS_ERROR)
        with self._lock:
            self.open_video_requests += 1
            self._dest = (source[0], picture_port)
            now = time.monotonic()
            if self._first_open is None:
                self._first_open = now
            elif self._silent:
                self._resume_requested = True
        self._log(
            f"open video from {source[0]}, picture port {picture_port}, {len(data) - 12} byte payload"
        )
        return build_reply(data, STATUS_OK)

    def _serve(self) -> None:
        socks = {self._info: "info", self._video: "video", self._out: "ack"}
        while not self._stop.is_set():
            ready, _, _ = select.select(list(socks), [], [], 0.1)
            for sock in ready:
                try:
                    data, source = sock.recvfrom(4096)
                except OSError:
                    continue
                if socks[sock] == "ack":
                    self._count_ack(data)
                    continue
                reply = self.handle_command(data, source, socks[sock])
                if reply is not None:
                    sock.sendto(reply, source)

    def _count_ack(self, data: bytes) -> None:
        """Count a client's ack of a status push: the 12 byte header with byte 8 cleared."""
        if len(data) == 12 and data[:4] == CMD_MAGIC and data[8] == 0:
            self.status_acks_received += 1

    # Streaming

    def _status_packet(self) -> bytes:
        value = self.battery << 1 | 1 << 8  # not charging, sensor ok
        payload = (
            bytes([0x01]) + struct.pack("<H", value) + bytes([0x01]) + b"\x00" * 13
        )
        header = CMD_MAGIC + struct.pack("<HH", self.status_sent & 0xFFFF, CMD_STATUS)
        ack_requested = int(self.status_acks)
        return (
            header
            + bytes([ack_requested, 0])
            + struct.pack("<H", len(payload))
            + payload
        )

    def _fragments(self, frame_no: int) -> list[bytes]:
        jpeg = build_jpeg(frame_no, self.frame_bytes)
        chunks = [
            jpeg[i : i + self.fragment_bytes]
            for i in range(0, len(jpeg), self.fragment_bytes)
        ]
        count = len(chunks)
        packets = []
        for index, chunk in enumerate(chunks):
            last = index == count - 1
            byte4 = count if (self.byte4 == "count" or last) else 0
            header = struct.pack(
                "<BBBBBBI2sHH",
                1,
                (self._seq + index) & 0xFF,
                self._frame_id,
                int(last),
                byte4,
                FLAGS_ACCEL_VALID,
                pack_accel(*ACCEL_AT_REST),
                MAC_TAIL,
                IMAGE_WIDTH,
                IMAGE_HEIGHT,
            )
            packets.append(header + chunk)
        return packets

    def _send_frame(self, dest: tuple[str, int], frame_no: int) -> None:
        packets = self._fragments(frame_no)
        drop = self.drop_every and (frame_no + 1) % self.drop_every == 0
        omitted = -1
        if drop:
            omitted = (
                len(packets) // 2 if self.drop_which == "middle" else len(packets) - 1
            )
        for index, packet in enumerate(packets):
            if index != omitted:
                self._out.sendto(packet, dest)
                self.fragments_sent += 1
        # The sequence number advances for every fragment, sent or not, so a
        # dropped one shows up as a gap, as packet loss on the air would.
        self._seq = (self._seq + len(packets)) & 0xFF
        self._frame_id = (self._frame_id + 1) & 0xFF
        self.frames_sent += 1
        if drop:
            self.frames_dropped += 1

    def _stream(self) -> None:
        frame_no = 0
        next_frame = 0.0
        next_status = 0.0
        while not self._stop.is_set():
            now = time.monotonic()
            with self._lock:
                dest, first_open = self._dest, self._first_open
                resume = self._resume_requested
            if dest is None or first_open is None:
                time.sleep(0.005)
                continue
            running = now - first_open
            if (
                self.stop_after is not None
                and not self._outage_done
                and running >= self.stop_after
            ):
                self._outage_done = True
                self._silent_since = now
                with self._lock:
                    self._silent = True
                self._log(f"going silent at {running:.2f} s")
            if self._silent and (
                resume
                or (
                    self.resume_after is not None
                    and now - self._silent_since >= self.resume_after
                )
            ):
                with self._lock:
                    self._silent = False
                    self._resume_requested = False
                self._seq = self._frame_id = 0  # the real scope restarted its counters
                next_frame = next_status = 0.0
                self._log("resuming")
            if self._silent:
                time.sleep(0.005)
                continue
            if self.max_frames is not None and self.frames_sent >= self.max_frames:
                self._finish("max frames reached")
                return
            if next_frame == 0.0:
                next_frame = now
                next_status = now + min(1.0, self.status_interval)
            if now >= next_status:
                self._out.sendto(self._status_packet(), (dest[0], self._status_port))
                self.status_sent += 1
                next_status += self.status_interval
            if now >= next_frame:
                self._send_frame(dest, frame_no)
                frame_no += 1
                next_frame += 1.0 / self.fps
            else:
                time.sleep(min(0.005, next_frame - now))

    def _replay(self) -> None:
        assert self.replay is not None
        items = [
            r
            for r in self.replay
            if r.direction == suear_dump.DIR_RECEIVED
            and r.channel in (suear_dump.CH_PICTURE, suear_dump.CH_STATUS)
        ]
        while not self._stop.is_set():
            with self._lock:
                dest = self._dest
            if dest is not None:
                break
            time.sleep(0.005)
        else:
            return
        if not items:
            self._finish("nothing to replay")
            return
        start = time.monotonic()
        base = items[0].ts_us
        for rec in items:
            wait = start + (rec.ts_us - base) / 1e6 - time.monotonic()
            if wait > 0 and self._stop.wait(wait):
                return
            if rec.channel == suear_dump.CH_PICTURE:
                self._out.sendto(bytes(rec.payload), dest)
                self.fragments_sent += 1
            else:
                self._out.sendto(bytes(rec.payload), (dest[0], self._status_port))
                self.status_sent += 1
        self._finish("replay finished")

    def _finish(self, why: str) -> None:
        self._log(why)
        self.finished.set()

    # Lifecycle

    def start(self) -> None:
        targets = [
            self._serve,
            self._replay if self.replay is not None else self._stream,
        ]
        for target in targets:
            thread = threading.Thread(target=target, daemon=True)
            thread.start()
            self._threads.append(thread)

    def stop(self) -> None:
        self._stop.set()
        for thread in self._threads:
            thread.join(timeout=2)
        for sock in (self._info, self._video, self._out):
            sock.close()

    @property
    def picture_dest(self) -> tuple[str, int] | None:
        """Where pictures go: the source address and picture port of the last open video."""
        with self._lock:
            return self._dest

    def summary(self) -> str:
        if self.replay is not None:
            return (
                f"replayed {self.fragments_sent} picture and "
                f"{self.status_sent} status datagrams"
            )
        return (
            f"{self.frames_sent} frames sent ({self.frames_dropped} with an omitted fragment), "
            f"{self.fragments_sent} fragments, {self.status_sent} status packets "
            f"({self.status_acks_received} acked)"
        )


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Mock Suear camera on loopback.")
    parser.add_argument(
        "--host", default="127.0.0.1", help="address to bind (default: loopback)"
    )
    parser.add_argument("--fps", type=float, default=17.0)
    parser.add_argument(
        "--frame-bytes", type=int, default=18000, help="JPEG size (default 18000)"
    )
    parser.add_argument(
        "--fragment-bytes", type=int, default=1400, help="data bytes per fragment"
    )
    parser.add_argument(
        "--drop-every",
        type=int,
        default=0,
        metavar="N",
        help="omit one fragment of every Nth frame",
    )
    parser.add_argument(
        "--drop-which",
        choices=("middle", "last"),
        default="middle",
        help="which fragment --drop-every omits (default: the middle one)",
    )
    parser.add_argument(
        "--stop-after",
        type=float,
        metavar="S",
        help="go silent S seconds after open video",
    )
    parser.add_argument(
        "--resume-after",
        type=float,
        metavar="D",
        help="with --stop-after, resume after D seconds",
    )
    parser.add_argument(
        "--max-frames", type=int, metavar="N", help="stop streaming after N frames"
    )
    parser.add_argument("--status-interval", type=float, default=4.0, metavar="S")
    parser.add_argument(
        "--battery", type=int, default=52, help="battery percent in status packets"
    )
    parser.add_argument(
        "--byte4",
        choices=("count", "last-count"),
        default="last-count",
        help="fragment header byte 4: the fragment count on every fragment, or only on the last (0 elsewhere)",
    )
    parser.add_argument(
        "--status-acks",
        action="store_true",
        help="ask the client to ack each status push (request byte 8 set), and count the acks",
    )
    parser.add_argument(
        "--replay",
        type=Path,
        metavar="DUMP",
        help="replay picture and status datagrams from a raw dump",
    )
    parser.add_argument("--quiet", action="store_true", help="do not log events")
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    replay = None
    if args.replay is not None:
        try:
            replay = suear_dump.read_dump(args.replay)
        except (OSError, suear_dump.DumpError) as exc:
            print(f"error: can't replay {args.replay}: {exc}", file=sys.stderr)
            return 1
    try:
        camera = MockCamera(
            host=args.host,
            fps=args.fps,
            frame_bytes=args.frame_bytes,
            fragment_bytes=args.fragment_bytes,
            drop_every=args.drop_every,
            drop_which=args.drop_which,
            stop_after=args.stop_after,
            resume_after=args.resume_after,
            max_frames=args.max_frames,
            status_interval=args.status_interval,
            battery=args.battery,
            byte4=args.byte4,
            status_acks=args.status_acks,
            replay=replay,
            verbose=not args.quiet,
        )
    except ValueError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2
    except OSError as exc:
        print(
            f"error: can't bind {args.host} ports {PORT_INFO} and {PORT_VIDEO}: {exc.strerror or exc}",
            file=sys.stderr,
        )
        return 1
    # Handlers rather than KeyboardInterrupt, which a backgrounded shell job never gets.
    for sig in (signal.SIGINT, signal.SIGTERM):
        signal.signal(sig, lambda *_: camera.finished.set())
    camera.start()
    print(
        f"mock_cam: listening on {args.host} ports {PORT_INFO} and {PORT_VIDEO}",
        file=sys.stderr,
        flush=True,
    )
    camera.finished.wait()
    time.sleep(0.5)  # let the client drain its socket before the sockets close
    camera.stop()
    print(f"mock_cam: {camera.summary()}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
