"""Tests for mock_cam.py, and an end-to-end run of suear_snap against it.

Run from the repository root: ``python3 -m unittest discover -s tools``.

The end-to-end tests compile client/suear_snap.c and run it on loopback, so
they need a C compiler and UDP ports 10005 to 10007 free on 127.0.0.1. Without
either they are skipped with the reason.
"""

from __future__ import annotations

import contextlib
import io
import os
import re
import shutil
import signal
import socket
import struct
import subprocess
import tempfile
import threading
import time
import unittest
from collections.abc import Callable
from pathlib import Path
from unittest import mock

import mock_cam as mc
import suear_dump as sd

REPO = Path(__file__).resolve().parents[1]
CLIENT_SOURCE = REPO / "client" / "suear_snap.c"


def request(
    cmd: int, payload: bytes = b"", seq: int = 0x1234, length: int | None = None
) -> bytes:
    """A command request as suear_snap sends it."""
    n = len(payload) if length is None else length
    return mc.CMD_MAGIC + struct.pack("<HHBBH", seq, cmd, 1, 0, n) + payload


def reply_fields(reply: bytes) -> tuple[bytes, int, int, int, bytes]:
    """Magic, seq, cmd, status, payload of a reply."""
    magic, seq, cmd, _flag, status, length = struct.unpack_from("<4sHHBBH", reply)
    return magic, seq, cmd, status, reply[12 : 12 + length]


class ForgetfulSocket:
    """Wraps a socket and fails the first recvfrom with OSError, like a socket error mid-run."""

    def __init__(self, real: socket.socket) -> None:
        self.real = real
        self.failed = False

    def recvfrom(self, size: int) -> tuple[bytes, tuple[str, int]]:
        if not self.failed:
            self.failed = True
            raise OSError("simulated receive error")
        return self.real.recvfrom(size)

    def __getattr__(self, name: str) -> object:
        return getattr(self.real, name)


def receive_all(receiver: socket.socket) -> list[bytes]:
    """Datagrams that arrive on a socket with a timeout, up to the first quiet moment."""
    packets = []
    while True:
        try:
            packets.append(receiver.recv(4096))
        except TimeoutError:
            return packets


class CommandTests(unittest.TestCase):
    def setUp(self) -> None:
        self.camera = mc.MockCamera(info_port=0, video_port=0)
        self.addCleanup(self.camera.stop)
        self.source = ("127.0.0.1", 40000)

    def ask(self, data: bytes, kind: str = "info") -> bytes | None:
        return self.camera.handle_command(data, self.source, kind)

    def test_devinfo_reply(self) -> None:
        """Devinfo echoes magic, seq and command with status 0 and a 0x80 byte payload."""
        magic, seq, cmd, status, payload = reply_fields(
            self.ask(request(mc.CMD_DEVINFO, seq=77))
        )
        self.assertEqual(
            (magic, seq, cmd, status), (mc.CMD_MAGIC, 77, mc.CMD_DEVINFO, 0)
        )
        self.assertEqual(len(payload), 0x80)
        self.assertEqual(payload[0x7C], 0)  # no aux port, as on the real scope

    def test_open_video_accepts_both_payload_forms(self) -> None:
        """Open video works with the 192.168.1.1 form (4 byte payload) and the other form (8 bytes with time())."""
        forms = {
            "192.168.1.1": struct.pack("<HH", 5001, 0),
            "other address": struct.pack("<HHI", 5002, 0, int(time.time())),
        }
        lengths = {
            "192.168.1.1": 2,
            "other address": 8,
        }  # the length field the client sends
        for name, payload in forms.items():
            with self.subTest(name):
                reply = self.ask(
                    request(mc.CMD_OPEN_VIDEO, payload, length=lengths[name]), "video"
                )
                _, _, _, status, _ = reply_fields(reply)
                self.assertEqual(status, 0)
                self.assertEqual(
                    self.camera.picture_dest,
                    ("127.0.0.1", struct.unpack("<H", payload[:2])[0]),
                )

    def test_open_video_without_a_usable_port_is_an_error(self) -> None:
        """A payload under 2 bytes, or picture port 0, gets status 2 and does not set a destination."""
        for name, payload in {
            "no payload": b"",
            "one byte": b"\x01",
            "port 0": b"\x00\x00\x00\x00",
        }.items():
            with self.subTest(name):
                reply = self.ask(request(mc.CMD_OPEN_VIDEO, payload), "video")
                self.assertEqual(reply_fields(reply)[3], mc.STATUS_ERROR)
        self.assertIsNone(self.camera.picture_dest)

    def test_unknown_command_gets_the_scope_error_status(self) -> None:
        """Commands the scope lacks, such as exposure get, return status 2 and no payload."""
        _, seq, cmd, status, payload = reply_fields(self.ask(request(0x10, seq=5)))
        self.assertEqual((seq, cmd, status, payload), (5, 0x10, mc.STATUS_ERROR, b""))

    def test_command_on_the_wrong_port_is_an_error(self) -> None:
        """Open video on the info port, and devinfo on the video port, are refused."""
        self.assertEqual(
            reply_fields(
                self.ask(request(mc.CMD_OPEN_VIDEO, struct.pack("<H", 9)), "info")
            )[3],
            2,
        )
        self.assertEqual(reply_fields(self.ask(request(mc.CMD_DEVINFO), "video"))[3], 2)
        self.assertIsNone(self.camera.picture_dest)

    def test_garbage_gets_no_reply(self) -> None:
        """Datagrams with a bad magic or under 12 bytes are ignored."""
        self.assertIsNone(self.ask(b"\x00" * 20))
        self.assertIsNone(self.ask(mc.CMD_MAGIC + b"\x00" * 3))

    def test_led_get_set_get(self) -> None:
        """LED starts on at 100 as observed, a set is remembered and echoed, and a short request errors."""
        get = request(mc.CMD_LED, bytes([0x01, 0, 0]), length=3)
        self.assertEqual(reply_fields(self.ask(get))[4], bytes([0x01, 1, 100]))
        set_off = request(mc.CMD_LED, bytes([0x11, 0, 0]), length=3)
        self.assertEqual(reply_fields(self.ask(set_off))[4], bytes([0x11, 0, 0]))
        self.assertEqual(reply_fields(self.ask(get))[4], bytes([0x01, 0, 0]))
        self.assertEqual(
            reply_fields(self.ask(request(mc.CMD_LED, b"\x01")))[3], mc.STATUS_ERROR
        )


class ServingTests(unittest.TestCase):
    def make(self, **kw: object) -> mc.MockCamera:
        camera = mc.MockCamera(info_port=0, video_port=0, **kw)
        self.addCleanup(camera.stop)
        return camera

    def test_failed_bind_closes_its_socket(self) -> None:
        """A bind that fails does not leave the socket it opened behind."""
        created: list[socket.socket] = []

        class Recording(socket.socket):
            def __init__(self, *args: object, **kwargs: object) -> None:
                super().__init__(*args, **kwargs)
                created.append(self)

        taken = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.addCleanup(taken.close)
        taken.bind(("127.0.0.1", 0))
        with (
            mock.patch.object(mc.socket, "socket", Recording),
            self.assertRaises(OSError),
        ):
            mc.MockCamera(info_port=taken.getsockname()[1], video_port=0)
        self.assertEqual(len(created), 1)
        self.assertEqual(created[0].fileno(), -1)  # closed

    def test_serving_survives_a_socket_error(self) -> None:
        """An OSError while receiving is skipped, and the next request is still answered."""
        camera = self.make()
        camera._info = ForgetfulSocket(camera._info)  # type: ignore[assignment]
        camera.start()
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as client:
            client.settimeout(2)
            client.sendto(request(mc.CMD_DEVINFO), ("127.0.0.1", camera.info_port))
            reply, _ = client.recvfrom(4096)
        self.assertEqual(reply_fields(reply)[3], mc.STATUS_OK)

    def test_garbage_over_the_socket_does_not_kill_serving(self) -> None:
        """A datagram the mock ignores gets no reply, and the next valid request is still answered."""
        camera = self.make()
        camera.start()
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as client:
            client.settimeout(2)
            client.sendto(b"garbage", ("127.0.0.1", camera.info_port))
            client.sendto(request(mc.CMD_DEVINFO), ("127.0.0.1", camera.info_port))
            reply, _ = client.recvfrom(4096)
        self.assertEqual(reply_fields(reply)[:2], (mc.CMD_MAGIC, 0x1234))
        self.assertEqual(reply_fields(reply)[3], mc.STATUS_OK)

    def test_stop_after_streams_until_then_and_not_after(self) -> None:
        """With stop-after 0.5 the mock streams for about half a second, then sends nothing more."""
        camera = self.make(fps=30, stop_after=0.5)
        camera.start()
        receiver = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.addCleanup(receiver.close)
        receiver.bind(("127.0.0.1", 0))
        open_video(camera, receiver.getsockname()[1])
        time.sleep(0.3)
        before_outage = camera.frames_sent
        self.assertGreaterEqual(before_outage, 4)  # 30 fps, so about 9 by now
        time.sleep(0.6)
        after_outage = camera.frames_sent
        time.sleep(0.3)
        self.assertEqual(camera.frames_sent, after_outage)  # silent
        self.assertLess(
            after_outage, 25
        )  # it stopped near 15, not at the end of the run
        self.assertGreater(after_outage, before_outage)

    def test_status_ack_is_counted_only_when_it_is_one(self) -> None:
        """Only a 12 byte datagram with the command magic and byte 8 cleared counts as an ack."""
        camera = self.make()
        good = mc.CMD_MAGIC + struct.pack("<HHBBH", 1, mc.CMD_STATUS, 0, 0, 0)
        camera._count_ack(good)
        self.assertEqual(camera.status_acks_received, 1)
        not_acks = {
            "too long": good + b"\x00",
            "too short": good[:11],
            "wrong magic": b"\x00\x00\x00\x00" + good[4:],
            "byte 8 set": good[:8] + b"\x01" + good[9:],
        }
        for name, data in not_acks.items():
            with self.subTest(name):
                camera._count_ack(data)
                self.assertEqual(camera.status_acks_received, 1)

    def test_open_video_asks_for_a_resume_only_while_silent(self) -> None:
        """A repeated open video is a keepalive while streaming, and a resume request once the mock went silent."""
        camera = self.make()
        open_request = request(mc.CMD_OPEN_VIDEO, struct.pack("<HH", 5000, 0))
        source = ("127.0.0.1", 40000)
        camera.handle_command(open_request, source, "video")
        camera.handle_command(open_request, source, "video")  # a keepalive
        self.assertFalse(camera._resume_requested)
        camera._silent = True
        camera.handle_command(open_request, source, "video")
        self.assertTrue(camera._resume_requested)


class FrameTests(unittest.TestCase):
    def test_accelerometer_word_matches_the_documented_layout(self) -> None:
        """x=-4, y=58, z=-31 packs to the value computed by hand from docs/protocol.md."""
        self.assertEqual(mc.pack_accel(-4, 58, -31), 0x2040EA1F)

    def test_accelerometer_value_out_of_range(self) -> None:
        """A value that needs more than 9 bits is refused instead of corrupting a neighbour."""
        with self.assertRaises(ValueError):
            mc.pack_accel(0, 512, 0)

    def test_jpeg_is_padded_and_still_valid(self) -> None:
        """Frames reach the requested size, start FF D8, end FF D9, and differ per frame number."""
        a, b = mc.build_jpeg(1, 5000), mc.build_jpeg(2, 5000)
        self.assertEqual(len(a), 5000)
        self.assertTrue(a.startswith(b"\xff\xd8") and a.endswith(b"\xff\xd9"))
        self.assertNotEqual(a, b)
        with self.assertRaises(ValueError):
            mc.build_jpeg(0, 100_000)

    def make(self, **kw: object) -> mc.MockCamera:
        camera = mc.MockCamera(info_port=0, video_port=0, **kw)
        self.addCleanup(camera.stop)
        return camera

    def test_fragment_headers(self) -> None:
        """Fragments carry type 1, increasing seq, one frame id, the last flag only at the end, and the JPEG."""
        camera = self.make(frame_bytes=4000, fragment_bytes=1400)
        packets = camera._fragments(0)
        self.assertEqual(len(packets), 3)
        self.assertEqual([p[1] for p in packets], [0, 1, 2])
        self.assertEqual({p[0] for p in packets}, {1})
        self.assertEqual({p[2] for p in packets}, {0})
        self.assertEqual([p[3] for p in packets], [0, 0, 1])
        self.assertEqual({p[5] for p in packets}, {mc.FLAGS_ACCEL_VALID})
        self.assertEqual(
            {struct.unpack_from("<I", p, 6)[0] for p in packets}, {0x2040EA1F}
        )
        self.assertEqual(struct.unpack_from("<HH", packets[0], 12), (640, 480))
        self.assertEqual(b"".join(p[16:] for p in packets), mc.build_jpeg(0, 4000))

    def test_byte4_modes(self) -> None:
        """byte4 'count' puts the fragment count on every fragment; 'last-count' only on the last."""
        modes = {"count": [3, 3, 3], "last-count": [0, 0, 3]}
        for mode, expected in modes.items():
            with self.subTest(mode):
                camera = self.make(frame_bytes=4000, fragment_bytes=1400, byte4=mode)
                self.assertEqual([p[4] for p in camera._fragments(0)], expected)

    def test_dropped_frame_omits_the_middle_fragment_but_keeps_the_gap(self) -> None:
        """Every Nth frame loses its middle fragment; the sequence number still advances over it."""
        camera = self.make(frame_bytes=4000, fragment_bytes=1400, drop_every=2)
        receiver = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.addCleanup(receiver.close)
        receiver.bind(("127.0.0.1", 0))
        receiver.settimeout(0.5)
        dest = receiver.getsockname()
        for frame_no in (0, 1, 2):
            camera._send_frame(dest, frame_no)
        seqs = [packet[1] for packet in receive_all(receiver)]
        self.assertEqual(seqs, [0, 1, 2, 3, 5, 6, 7, 8])  # frame 1 lost seq 4
        self.assertEqual((camera.frames_sent, camera.frames_dropped), (3, 1))

    def test_drop_which_last_omits_the_last_fragment(self) -> None:
        """With drop-which last the frame loses the fragment that carries the last flag."""
        camera = self.make(
            frame_bytes=4000, fragment_bytes=1400, drop_every=1, drop_which="last"
        )
        receiver = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.addCleanup(receiver.close)
        receiver.bind(("127.0.0.1", 0))
        receiver.settimeout(0.5)
        camera._send_frame(receiver.getsockname(), 0)
        flags = [packet[3] for packet in receive_all(receiver)]
        self.assertEqual(flags, [0, 0])

    def test_rejected_settings(self) -> None:
        """Settings that cannot work are refused up front."""
        cases = {
            "fps": {"fps": 0},
            "fragment too big for the client's buffer": {"fragment_bytes": 4090},
            "more than 255 fragments per frame": {"fragment_bytes": 50},
            "empty fragments": {"fragment_bytes": 0},
            "negative battery": {"battery": -1},
            "negative drop": {"drop_every": -1},
            "bad drop-which": {"drop_which": "first"},
            "bad byte4": {"byte4": "index"},
            "status interval": {"status_interval": 0},
            "battery": {"battery": 101},
            "resume without stop": {"resume_after": 1.0},
            "drop with too few fragments": {
                "drop_every": 2,
                "frame_bytes": 2000,
                "fragment_bytes": 1400,
            },
        }
        for name, kw in cases.items():
            with self.subTest(name), self.assertRaises(ValueError):
                mc.MockCamera(info_port=0, video_port=0, **kw)


def open_video(camera: mc.MockCamera, picture_port: int) -> None:
    """Send the camera an open video request naming ``picture_port``, as the client does."""
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.sendto(
            request(mc.CMD_OPEN_VIDEO, struct.pack("<HH", picture_port, 0)),
            ("127.0.0.1", camera.video_port),
        )


def synthetic_dump_records() -> list[sd.Record]:
    """Records for a replay: two pictures and a status datagram 0.1 s apart, plus ones that must not replay."""

    def rec(ts_us: int, channel: int, direction: int, payload: bytes) -> sd.Record:
        return sd.Record(ts_us, channel, direction, memoryview(payload))

    return [
        rec(5_000, sd.CH_INFO, sd.DIR_RECEIVED, b"info reply"),
        rec(1_000_000, sd.CH_PICTURE, sd.DIR_RECEIVED, b"picture one"),
        rec(1_050_000, sd.CH_PICTURE, sd.DIR_SENT, b"not replayed"),
        rec(1_100_000, sd.CH_STATUS, sd.DIR_RECEIVED, b"status one"),
        rec(1_200_000, sd.CH_PICTURE, sd.DIR_RECEIVED, b"picture two"),
    ]


class ReplayTests(unittest.TestCase):
    def listen(self) -> socket.socket:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.addCleanup(sock.close)
        sock.bind(("127.0.0.1", 0))
        sock.settimeout(3)
        return sock

    def test_replays_received_pictures_and_status_with_original_timing(self) -> None:
        """Only received picture and status datagrams go out, in order, 0.1 s apart as recorded."""
        pictures, statuses = self.listen(), self.listen()
        camera = mc.MockCamera(
            info_port=0,
            video_port=0,
            status_port=statuses.getsockname()[1],
            replay=synthetic_dump_records(),
        )
        self.addCleanup(camera.stop)
        camera.start()
        open_video(camera, pictures.getsockname()[1])
        first = pictures.recv(4096)
        t_first = time.monotonic()
        status = statuses.recv(4096)
        t_status = time.monotonic()
        second = pictures.recv(4096)
        t_second = time.monotonic()
        self.assertEqual(
            (first, status, second), (b"picture one", b"status one", b"picture two")
        )
        self.assertGreater(t_status - t_first, 0.05)  # recorded 0.1 s apart
        self.assertGreater(t_second - t_status, 0.05)
        self.assertTrue(camera.finished.wait(2))
        self.assertEqual((camera.fragments_sent, camera.status_sent), (2, 1))
        self.assertEqual(camera.summary(), "replayed 2 picture and 1 status datagrams")

    def test_nothing_to_replay_finishes_instead_of_hanging(self) -> None:
        """A dump with no received picture or status datagrams (say, a control-only capture) ends the replay."""
        only_commands = [synthetic_dump_records()[0], synthetic_dump_records()[2]]
        camera = mc.MockCamera(info_port=0, video_port=0, replay=only_commands)
        self.addCleanup(camera.stop)
        camera.start()
        open_video(camera, self.listen().getsockname()[1])
        self.assertTrue(
            camera.finished.wait(2), "replay thread died or hung on an empty dump"
        )
        self.assertEqual(camera.fragments_sent, 0)


class MainTests(unittest.TestCase):
    def run_main(self, argv: list[str]) -> tuple[int, str]:
        err = io.StringIO()
        with contextlib.redirect_stderr(err):
            code = mc.main(argv)
        return code, err.getvalue()

    def test_unreadable_replay_file_is_exit_1(self) -> None:
        """A replay file that is missing, or is not a dump, exits 1 with a message and binds nothing."""
        with tempfile.TemporaryDirectory() as d:
            junk = Path(d) / "junk.sdump"
            junk.write_bytes(b"not a dump at all, but long enough")
            for name, path in {
                "missing": Path(d) / "none.sdump",
                "not a dump": junk,
            }.items():
                with self.subTest(name):
                    code, err = self.run_main(["--replay", str(path), "--quiet"])
                    self.assertEqual(code, 1)
                    self.assertIn("can't replay", err)

    def test_bad_setting_is_exit_2(self) -> None:
        """A setting the mock refuses exits 2 with the reason."""
        code, err = self.run_main(["--fps", "0"])
        self.assertEqual(code, 2)
        self.assertIn("fps must be positive", err)

    def test_port_in_use_is_exit_1(self) -> None:
        """If the info port is already bound, main says so and exits 1 instead of a traceback."""
        taken = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.addCleanup(taken.close)
        try:
            taken.bind(("127.0.0.1", mc.PORT_INFO))
        except OSError:
            pass  # already in use elsewhere, which is the condition under test
        code, err = self.run_main([])
        self.assertEqual(code, 1)
        self.assertIn("can't bind", err)

    def test_video_port_in_use_frees_the_info_port(self) -> None:
        """When only the video port is taken, the half-made camera does not keep the info port bound."""
        taken, spare = (
            socket.socket(socket.AF_INET, socket.SOCK_DGRAM) for _ in range(2)
        )
        self.addCleanup(taken.close)
        self.addCleanup(spare.close)
        taken.bind(("127.0.0.1", 0))
        spare.bind(("127.0.0.1", 0))
        info_port = spare.getsockname()[1]
        spare.close()  # free again, so the camera can take it
        try:
            mc.MockCamera(info_port=info_port, video_port=taken.getsockname()[1])
        except OSError as exc:
            # Keep the exception: its traceback holds the half-built camera, so
            # a leaked socket would still be bound below.
            failed = exc
        else:
            self.fail("the video port was taken, the camera should not start")
        again = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.addCleanup(again.close)
        again.bind(("127.0.0.1", info_port))  # raises if the failed camera leaked it
        self.assertIsInstance(failed, OSError)


def ports_free() -> str | None:
    """None if loopback ports 10005 to 10007 can be bound, else the reason they cannot."""
    for port in (mc.PORT_INFO, mc.PORT_VIDEO, mc.PORT_STATUS):
        probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            probe.bind(("127.0.0.1", port))
        except OSError as exc:
            return f"UDP port {port} on 127.0.0.1 is in use ({exc.strerror})"
        finally:
            probe.close()
    return None


class EndToEndTests(unittest.TestCase):
    """The host build of suear_snap against the mock camera on loopback."""

    @classmethod
    def setUpClass(cls) -> None:
        compiler = shutil.which("gcc") or shutil.which("cc")
        if compiler is None:
            raise unittest.SkipTest(
                "no C compiler (gcc or cc) on PATH to build client/suear_snap.c"
            )
        if (reason := ports_free()) is not None:
            raise unittest.SkipTest(reason)
        cls.tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.tmp.cleanup)
        cls.client = str(Path(cls.tmp.name) / "suear_snap")
        build = subprocess.run(
            [
                compiler,
                "-O2",
                "-Wall",
                "-Wextra",
                "-Werror",
                "-o",
                cls.client,
                str(CLIENT_SOURCE),
                "-lm",
            ],
            check=False,
            capture_output=True,
            text=True,
        )
        if build.returncode != 0:
            raise AssertionError(f"suear_snap does not build cleanly:\n{build.stderr}")

    def client_cmd(self, dump: str, *flags: str) -> list[str]:
        return [self.client, "-i", "127.0.0.1", "-R", dump, "-S", "-n", "0", *flags]

    def run_client(
        self,
        camera: mc.MockCamera,
        until: Callable[[str], bool],
        *flags: str,
        stop_signal: int = signal.SIGINT,
    ) -> tuple[int, str, list[sd.Record]]:
        """Run the client against the camera until ``until(stderr so far)``, then stop it with ``stop_signal``.

        Stopping on a condition, not on -t, keeps each run as short as the
        scenario. Returns the exit status, stderr and the parsed dump.
        """
        dump = Path(self.tmp.name) / "cap.sdump"
        # A dump left by an earlier run in this test would satisfy ``until`` before this run writes anything.
        dump.unlink(missing_ok=True)
        lines: list[str] = []
        camera.start()
        try:
            proc = subprocess.Popen(
                self.client_cmd(str(dump), "-t", "30", *flags),
                stdout=subprocess.DEVNULL,
                stderr=subprocess.PIPE,
                text=True,
            )
            reader = threading.Thread(
                target=lambda: lines.extend(proc.stderr), daemon=True
            )
            reader.start()
            deadline = time.monotonic() + 15
            while time.monotonic() < deadline and not until("".join(lines)):
                time.sleep(0.05)
            time.sleep(0.15)  # let the client drain its socket
            proc.send_signal(stop_signal)
            proc.wait(timeout=5)
            reader.join(timeout=2)
            proc.stderr.close()
        finally:
            camera.stop()
        return proc.returncode, "".join(lines), sd.read_dump(dump)

    def test_summary_matches_what_the_mock_sent(self) -> None:
        """Frames, dropped frames, fragments, status packets and acks in the dump equal what the mock sent."""
        camera = mc.MockCamera(
            fps=30, max_frames=36, drop_every=4, status_interval=0.25, status_acks=True
        )
        code, stderr, records = self.run_client(
            camera, lambda _: camera.finished.is_set(), "-N", "-P", "1"
        )
        self.assertEqual(code, 0, stderr)
        s = sd.summarize(records)
        self.assertEqual(camera.frames_dropped, 9)
        self.assertEqual(len(s.dropped_frames), camera.frames_dropped)
        self.assertEqual(
            len(s.complete_frames), camera.frames_sent - camera.frames_dropped
        )
        self.assertEqual(len(s.fragments), camera.fragments_sent)
        self.assertEqual(len(s.status_times_s), camera.status_sent)
        self.assertGreaterEqual(camera.status_sent, 2)
        self.assertEqual({st.battery for st in s.statuses}, {52})
        self.assertEqual(s.counts[(sd.CH_INFO, sd.DIR_SENT)], 1)
        self.assertEqual(s.counts[(sd.CH_VIDEO, sd.DIR_SENT)], 1)
        # Each status push asked for an ack; the client sent one and dumped it.
        self.assertEqual(camera.status_acks_received, camera.status_sent)
        self.assertEqual(s.counts[(sd.CH_STATUS, sd.DIR_SENT)], camera.status_sent)
        self.assertEqual(s.counts[(sd.CH_INFO, sd.DIR_RECEIVED)], 1)
        self.assertEqual(s.counts[(sd.CH_VIDEO, sd.DIR_RECEIVED)], 1)
        # Channels are told apart by port: devinfo (0x01) on info, open video (0x04) on video.
        sent_cmd = {
            r.channel: int.from_bytes(r.payload[6:8], "little")
            for r in records
            if r.direction == sd.DIR_SENT and r.channel in (sd.CH_INFO, sd.CH_VIDEO)
        }
        self.assertEqual(sent_cmd, {sd.CH_INFO: 0x01, sd.CH_VIDEO: 0x04})
        # Frames the client logged as dropped show up in the -P line too.
        last = re.findall(r"progress: [\d.]+s, (\d+) frames, (\d+) dropped", stderr)[-1]
        self.assertGreaterEqual(int(last[1]), 5)
        # The client's own counts agree with the dump's.
        self.assertIn(f"{len(s.complete_frames)} frame(s) saved", stderr)
        self.assertEqual(stderr.count("dropped frame"), camera.frames_dropped)

    def test_progress_line_counts_frames_dropped_and_status(self) -> None:
        """The -P line carries live counters, and counts a frame that lost its last fragment as dropped."""
        camera = mc.MockCamera(
            fps=30, max_frames=36, drop_every=4, drop_which="last", status_interval=0.5
        )
        code, stderr, records = self.run_client(
            camera, lambda _: camera.finished.is_set(), "-P", "1"
        )
        self.assertEqual(code, 0, stderr)
        # The client never saw a last fragment to complain at, so it logs no dropped frame...
        self.assertNotIn("dropped frame", stderr)
        # ...but the progress line counts them, as does the dump.
        progress = re.findall(
            r"progress: ([\d.]+)s, (\d+) frames, (\d+) dropped, (\d+) status packets, ([\d.]+)s since last frame",
            stderr,
        )
        self.assertTrue(progress, stderr)
        _, frames, dropped, statuses, _ = progress[-1]
        self.assertGreater(int(frames), 10)
        self.assertGreaterEqual(int(dropped), 5)
        self.assertGreaterEqual(int(statuses), 1)
        self.assertEqual(
            len(sd.summarize(records).dropped_frames), camera.frames_dropped
        )

    def test_no_resend_logs_the_gap_and_stays_quiet(self) -> None:
        """With -N a 2.2 s outage logs its start and end, and open video is not sent again."""
        camera = mc.MockCamera(fps=30, max_frames=20, stop_after=0.2, resume_after=2.2)
        code, stderr, records = self.run_client(
            camera, lambda err: "video gap ended" in err, "-N"
        )
        self.assertEqual(code, 0, stderr)
        self.assertIn("video gap started", stderr)
        self.assertIn("video gap ended", stderr)
        self.assertNotIn("re-sending open video", stderr)
        self.assertEqual(camera.open_video_requests, 1)
        self.assertEqual(sd.summarize(records).counts[(sd.CH_VIDEO, sd.DIR_SENT)], 1)

    def test_resend_without_n_restarts_the_stream(self) -> None:
        """Without -N the client re-sends open video after the gap, and that resumes the stream."""
        camera = mc.MockCamera(fps=30, max_frames=20, stop_after=0.2)
        code, stderr, records = self.run_client(
            camera, lambda _: camera.finished.is_set()
        )
        self.assertEqual(code, 0, stderr)
        self.assertIn("re-sending open video", stderr)
        self.assertNotIn("video gap started", stderr)
        self.assertGreaterEqual(camera.open_video_requests, 2)
        s = sd.summarize(records)
        self.assertEqual(len(s.complete_frames), 20)
        self.assertTrue(any(length > 1.9 for _, length in s.gaps), s.gaps)  # the outage

    def run_failing_dump(
        self, wrapper: list[str], dump: str
    ) -> subprocess.CompletedProcess[str]:
        """Run the client with a camera that would let it succeed, so only the dump can make it fail."""
        camera = mc.MockCamera(fps=30)
        camera.start()
        try:
            return subprocess.run(
                [
                    *wrapper,
                    self.client,
                    "-i",
                    "127.0.0.1",
                    "-R",
                    dump,
                    "-S",
                    "-n",
                    "0",
                    "-t",
                    "3",
                ],
                check=False,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.PIPE,
                text=True,
                timeout=15,
            )
        finally:
            camera.stop()

    def test_unwritable_dump_is_an_error(self) -> None:
        """A dump that cannot be opened fails the run at once, even though the camera is there."""
        done = self.run_failing_dump([], "/nonexistent-dir/cap.sdump")
        self.assertEqual(done.returncode, 1, done.stderr)
        self.assertIn("raw dump: can't open", done.stderr)
        self.assertNotIn(
            "picture port", done.stderr
        )  # it never got as far as the network

    @unittest.skipUnless(
        os.path.exists("/dev/full"), "needs /dev/full to simulate a full disk"
    )
    def test_dump_that_fails_on_the_first_write_is_an_error(self) -> None:
        """A dump on a full disk fails writing its header and the run exits nonzero."""
        done = self.run_failing_dump([], "/dev/full")
        self.assertEqual(done.returncode, 1, done.stderr)
        self.assertIn("raw dump: write failed", done.stderr)

    @unittest.skipUnless(shutil.which("sh"), "needs sh to set a file size limit")
    def test_dump_that_fails_mid_run_is_an_error(self) -> None:
        """A write that fails after the capture started stops the run and the exit status is nonzero."""
        # ulimit -f 100 caps files at 51200 bytes, room for a couple of frames
        # first; SIGXFSZ is ignored so write() returns EFBIG instead.
        wrapper = ["sh", "-c", 'trap "" XFSZ; ulimit -f 100; exec "$@"', "sh"]
        with tempfile.TemporaryDirectory() as d:
            started = time.monotonic()
            done = self.run_failing_dump(wrapper, str(Path(d) / "cap.sdump"))
            elapsed = time.monotonic() - started
            size = (Path(d) / "cap.sdump").stat().st_size
            # Cut back to its last whole record, so the dump still parses.
            records = sd.read_dump(Path(d) / "cap.sdump")
        self.assertEqual(done.returncode, 1, done.stderr)
        self.assertIn("raw dump: write failed: File too large", done.stderr)
        self.assertLess(size, 51200)
        self.assertGreater(len(records), 10)
        self.assertLess(elapsed, 2.5)  # stopped on the failure, not at -t 3

    def test_progress_interval_must_be_positive(self) -> None:
        """-P with zero or a non-number is a usage error, not a progress line every loop."""
        for value in ("0", "-3", "soon"):
            with self.subTest(value):
                done = subprocess.run(
                    [self.client, "-i", "127.0.0.1", "-P", value],
                    check=False,
                    capture_output=True,
                    text=True,
                    timeout=10,
                )
                self.assertEqual(done.returncode, 2, done.stderr)
                self.assertIn("-P needs a positive number", done.stderr)

    def dump_complete_frames(self) -> int:
        """Complete frames in the dump the client is still writing, counting only its whole records."""
        records: list[sd.Record] = []
        try:
            data = (Path(self.tmp.name) / "cap.sdump").read_bytes()
            records.extend(sd.iter_records(data))
        except (FileNotFoundError, sd.DumpError):
            pass  # not created yet, or a record is still being written: count what came before it
        return len(sd.summarize(records).complete_frames)

    def test_stop_signals_end_the_run_with_a_complete_dump(self) -> None:
        """SIGINT, SIGTERM and SIGHUP stop the client cleanly (exit 0) with a dump that parses whole."""
        for sig in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
            with self.subTest(signal=sig.name):
                camera = mc.MockCamera(fps=30)
                code, stderr, records = self.run_client(
                    camera, lambda _: self.dump_complete_frames() >= 5, stop_signal=sig
                )
                self.assertEqual(code, 0, stderr)
                self.assertIn("stopped by signal", stderr)
                s = sd.summarize(records)
                self.assertGreaterEqual(len(s.complete_frames), 5)
                self.assertEqual(len(s.dropped_frames), 0)


if __name__ == "__main__":
    unittest.main()
