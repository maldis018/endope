"""Tests for suear_dump.py, using synthetic dumps built here.

Run from the repository root: ``python3 -m unittest discover -s tools``.
"""

from __future__ import annotations

import contextlib
import io
import struct
import tempfile
import unittest
from pathlib import Path

import suear_dump as sd

JPEG_HEAD = b"\xff\xd8\xff\xe0"
CMD_MAGIC = bytes.fromhex("eeffeeff")


def file_header(
    magic: bytes = b"SUEARDMP", version: int = 1, reserved: int = 0
) -> bytes:
    return struct.pack("<8sII", magic, version, reserved)


def record(ts_us: int, channel: int, direction: int, payload: bytes) -> bytes:
    return struct.pack("<QBBH", ts_us, channel, direction, len(payload)) + payload


def fragment(
    seq: int,
    frame_id: int,
    last: int = 0,
    byte4: int = 0,
    flags: int = 1,
    data: bytes = b"\x00" * 10,
    ptype: int = 1,
) -> bytes:
    """A picture datagram: type, seq, frame id, last, byte 4, flags, then filler."""
    header = bytes([ptype, seq, frame_id, last, byte4, flags])
    header += b"\x00" * ({1: 16, 6: 28}[ptype] - len(header))
    return header + data


def status(
    value: int = 0x0116, subtype: int = 1, cmd: int = 9, magic: bytes = CMD_MAGIC
) -> bytes:
    """A status push: command header, subtype byte, u16 battery word, padding."""
    payload = bytes([subtype]) + struct.pack("<H", value) + b"\x00" * 14
    return magic + struct.pack("<HHBBH", 0, cmd, 0, 0, len(payload)) + payload


def picture(ts_us: int, payload: bytes) -> bytes:
    return record(ts_us, sd.CH_PICTURE, sd.DIR_RECEIVED, payload)


def frame_dump(frames: list[list[bytes]], step_us: int = 1000) -> bytes:
    """A dump of picture datagrams, one list of datagrams per frame."""
    out, ts = file_header(), 0
    for datagrams in frames:
        for datagram in datagrams:
            out += picture(ts, datagram)
            ts += step_us
    return out


def analyze(data: bytes) -> sd.Summary:
    return sd.summarize(list(sd.iter_records(data)))


class ParseTests(unittest.TestCase):
    def test_reads_little_endian_fields(self) -> None:
        """Timestamp, channel, direction and payload come out of the right bytes."""
        data = (
            file_header()
            + record(0x0102030405, sd.CH_INFO, sd.DIR_SENT, b"abc")
            + record(7, sd.CH_STATUS, sd.DIR_RECEIVED, b"")
        )
        first, second = sd.iter_records(data)
        self.assertEqual(first.ts_us, 0x0102030405)
        self.assertEqual((first.channel, first.direction), (sd.CH_INFO, sd.DIR_SENT))
        self.assertEqual(bytes(first.payload), b"abc")
        self.assertEqual(second.ts_us, 7)
        self.assertEqual(bytes(second.payload), b"")

    def test_header_only_dump_has_no_records(self) -> None:
        """A capture that recorded nothing is valid and empty."""
        self.assertEqual(list(sd.iter_records(file_header())), [])

    def test_reserved_field_is_ignored(self) -> None:
        """Readers ignore the reserved word so a later writer can use it."""
        self.assertEqual(list(sd.iter_records(file_header(reserved=5))), [])

    def assert_error(self, data: bytes, text: str, records_read: int) -> None:
        with self.assertRaises(sd.DumpError) as ctx:
            list(sd.iter_records(data))
        self.assertIn(text, str(ctx.exception))
        self.assertEqual(ctx.exception.records_read, records_read)

    def test_file_shorter_than_header(self) -> None:
        """A file too short for the 16 byte header is rejected."""
        self.assert_error(file_header()[:15], "shorter than the 16 byte header", 0)

    def test_bad_magic(self) -> None:
        """Another file type is rejected by its magic."""
        self.assert_error(file_header(magic=b"NOTADUMP"), "bad magic", 0)

    def test_unsupported_version(self) -> None:
        """A dump from a different format version is refused, older or newer."""
        for version in (0, 2):
            with self.subTest(version=version):
                self.assert_error(
                    file_header(version=version), "unsupported dump format version", 0
                )

    def test_record_header_cut_short(self) -> None:
        """Bytes left over that cannot hold a record header are an error."""
        data = file_header() + record(1, 0, 0, b"x") + b"\x00" * 5
        self.assert_error(data, "record 2 is cut short in its header", 1)

    def test_record_payload_cut_short(self) -> None:
        """A payload shorter than its length field reports the whole records before it."""
        full = record(2, 0, 0, b"abcdef")
        data = file_header() + record(1, 0, 0, b"x") + full[:-1]
        self.assert_error(data, "record 2 is cut short in its payload", 1)

    def test_unknown_channel(self) -> None:
        """A channel number outside 0 to 3 is rejected."""
        data = file_header() + record(1, 4, 0, b"")
        self.assert_error(data, "unknown channel 4", 0)

    def test_unknown_direction(self) -> None:
        """A direction other than received or sent is rejected."""
        data = file_header() + record(1, 0, 0, b"") + record(2, 0, 2, b"")
        self.assert_error(data, "unknown direction 2", 1)


class FragmentTests(unittest.TestCase):
    def parse(self, payload: bytes, **kw: int) -> sd.Fragment | None:
        rec = sd.Record(
            kw.get("ts_us", 5),
            kw.get("channel", sd.CH_PICTURE),
            kw.get("direction", sd.DIR_RECEIVED),
            memoryview(payload),
        )
        return sd.parse_fragment(rec)

    def test_header_fields(self) -> None:
        """Each header byte lands in its own field, and data starts after 16 bytes."""
        frag = self.parse(
            fragment(seq=7, frame_id=9, last=1, byte4=13, flags=0x01, data=JPEG_HEAD)
        )
        assert frag is not None
        self.assertEqual(
            (frag.ptype, frag.seq, frag.frame_id, frag.last, frag.byte4, frag.flags),
            (1, 7, 9, 1, 13, 1),
        )
        self.assertEqual(frag.data_len, 4)
        self.assertTrue(frag.starts_jpeg)

    def test_type_6_header_is_28_bytes(self) -> None:
        """Type 6 fragments carry 12 extra header bytes before the data."""
        frag = self.parse(fragment(1, 1, data=JPEG_HEAD, ptype=6))
        assert frag is not None
        self.assertEqual(frag.data_len, 4)
        self.assertTrue(frag.starts_jpeg)

    def test_data_without_jpeg_start(self) -> None:
        """Data that does not begin FF D8 is flagged, as for a frame joined mid-way."""
        frag = self.parse(fragment(1, 1, data=b"\x12\x34\xff\xd8"))
        assert frag is not None
        self.assertFalse(frag.starts_jpeg)

    def test_not_a_fragment(self) -> None:
        """Audio, empty, header-short and non-received datagrams are not fragments."""
        cases = {
            "audio type 5": self.parse(bytes([5]) + b"\x00" * 20),
            "empty": self.parse(b""),
            "shorter than header": self.parse(fragment(1, 1)[:12]),
            "type 6 shorter than header": self.parse(fragment(1, 1, ptype=6)[:20]),
            "sent": self.parse(fragment(1, 1), direction=sd.DIR_SENT),
            "status channel": self.parse(fragment(1, 1), channel=sd.CH_STATUS),
        }
        for name, parsed in cases.items():
            with self.subTest(name):
                self.assertIsNone(parsed)

    def test_fragments_table_lists_each_datagram(self) -> None:
        """The table has one line per picture datagram and honors the limit."""
        data = frame_dump(
            [[fragment(0, 5), fragment(1, 5, last=1, byte4=2, data=JPEG_HEAD)]]
        ) + picture(9000, bytes([5, 0, 0]))
        records = list(sd.iter_records(data))
        full = sd.format_fragments(records, None).splitlines()
        self.assertEqual(len(full), 4)  # header, two fragments, one audio datagram
        self.assertEqual(
            full[2].split(), ["0.001", "1", "1", "5", "1", "2", "0x01", "4"]
        )
        self.assertEqual(full[3].split(), ["0.009", "5", "-", "-", "-", "-", "-", "3"])
        self.assertEqual(len(sd.format_fragments(records, 1).splitlines()), 2)
        self.assertEqual(len(sd.format_fragments(records, 0).splitlines()), 1)


class OtherPictureDatagramTests(unittest.TestCase):
    def test_empty_picture_datagram_is_listed_and_counted(self) -> None:
        """A zero-length picture datagram prints as a dash line and counts as not a fragment."""
        data = (
            file_header()
            + picture(1000, b"")
            + picture(2000, fragment(0, 1, last=1, data=JPEG_HEAD))
        )
        records = list(sd.iter_records(data))
        lines = sd.format_fragments(records, None).splitlines()
        self.assertEqual(len(lines), 3)
        self.assertEqual(lines[1].split(), ["0.001", "-", "-", "-", "-", "-", "-", "0"])
        text = sd.format_summary("x", sd.summarize(records))
        self.assertIn("(1 picture datagrams are not type 1 or 6 fragments)", text)


class FrameTests(unittest.TestCase):
    def frames(self, frames: list[list[bytes]]) -> list[sd.Frame]:
        return analyze(frame_dump(frames)).frames

    def test_complete_frame(self) -> None:
        """Contiguous fragments that start with FF D8 and end with the last flag are one frame."""
        (frame,) = self.frames(
            [[fragment(0, 1, data=JPEG_HEAD), fragment(1, 1), fragment(2, 1, last=1)]]
        )
        self.assertTrue(frame.complete)
        self.assertEqual(frame.fragments, 3)

    def test_missing_middle_fragment_is_dropped(self) -> None:
        """A hole in the packet sequence drops the frame."""
        (frame,) = self.frames(
            [[fragment(0, 1, data=JPEG_HEAD), fragment(2, 1, last=1)]]
        )
        self.assertFalse(frame.complete)
        self.assertIn("fragment missing", frame.reason)

    def test_missing_last_fragment_is_not_stitched_to_next_frame(self) -> None:
        """Fragments of frame ids 1 and 2 stay separate even with contiguous sequence numbers."""
        first, second = self.frames(
            [
                [fragment(0, 1, data=JPEG_HEAD), fragment(1, 1)],
                [fragment(2, 2, data=JPEG_HEAD), fragment(3, 2, last=1)],
            ]
        )
        self.assertFalse(first.complete)
        self.assertIn("no last fragment", first.reason)
        self.assertEqual(first.fragments, 2)
        self.assertTrue(second.complete)
        self.assertEqual(second.fragments, 2)

    def test_lost_first_fragment_is_dropped(self) -> None:
        """A frame whose first fragment is missing does not start with FF D8."""
        (frame,) = self.frames([[fragment(1, 1), fragment(2, 1, last=1)]])
        self.assertFalse(frame.complete)
        self.assertIn("no JPEG start", frame.reason)

    def test_same_frame_id_twice_in_a_row_is_two_frames(self) -> None:
        """After a last fragment the next datagram starts a new frame, even with the same id."""
        frames = self.frames(
            [
                [fragment(0, 7, data=JPEG_HEAD), fragment(1, 7, last=1)],
                [fragment(2, 7, data=JPEG_HEAD), fragment(3, 7, last=1)],
            ]
        )
        self.assertEqual([f.complete for f in frames], [True, True])

    def test_sequence_wraps_at_256(self) -> None:
        """Packet sequence 255 followed by 0 is contiguous."""
        (frame,) = self.frames(
            [
                [
                    fragment(254, 1, data=JPEG_HEAD),
                    fragment(255, 1),
                    fragment(0, 1, last=1),
                ]
            ]
        )
        self.assertTrue(frame.complete)


class StatusTests(unittest.TestCase):
    def decode(self, payload: bytes, **kw: int) -> sd.Status | None:
        return sd.decode_status(
            sd.Record(
                1,
                kw.get("channel", sd.CH_STATUS),
                kw.get("direction", sd.DIR_RECEIVED),
                memoryview(payload),
            )
        )

    def test_decodes_the_observed_packet(self) -> None:
        """The packet observed on the real scope (0x0116) is 11% battery, not charging."""
        st = self.decode(status(0x0116))
        assert st is not None
        self.assertEqual((st.battery, st.charging, st.sensor_ok), (11, False, True))
        self.assertEqual(st.subtype, 1)

    def test_decodes_charging_and_low_power_bits(self) -> None:
        """Bit 0 is charging, bits 1 to 7 the level, bit 8 the sensor, bits 9 up low-power-off."""
        st = self.decode(status(0b0000_0110_0100_1011, subtype=2))
        assert st is not None
        self.assertEqual((st.battery, st.charging, st.sensor_ok), (37, True, False))
        self.assertEqual((st.low_power_off, st.subtype), (3, 2))

    def test_ignores_what_the_client_ignores(self) -> None:
        """Wrong magic, wrong command, a discovery subtype, a short packet and a sent one decode to nothing."""
        cases = {
            "magic": self.decode(status(magic=b"\x00\x00\x00\x00")),
            "command": self.decode(status(cmd=0x0A)),
            "subtype 3": self.decode(status(subtype=3)),
            "short": self.decode(status()[:14]),
            "sent": self.decode(status(), direction=sd.DIR_SENT),
            "wrong channel": self.decode(status(), channel=sd.CH_INFO),
        }
        for name, decoded in cases.items():
            with self.subTest(name):
                self.assertIsNone(decoded)


class SummaryTests(unittest.TestCase):
    def test_counts_per_channel_and_direction(self) -> None:
        """Datagrams are counted per (channel, direction) and the duration is the last timestamp."""
        data = file_header() + b"".join(
            record(ts, ch, d, b"x")
            for ts, ch, d in [
                (0, sd.CH_INFO, sd.DIR_SENT),
                (1000, sd.CH_INFO, sd.DIR_RECEIVED),
                (2000, sd.CH_VIDEO, sd.DIR_SENT),
                (2500000, sd.CH_STATUS, sd.DIR_SENT),
            ]
        )
        s = analyze(data)
        self.assertEqual(s.records, 4)
        self.assertEqual(s.duration_s, 2.5)
        self.assertEqual(s.counts[(sd.CH_INFO, sd.DIR_SENT)], 1)
        self.assertEqual(s.counts[(sd.CH_INFO, sd.DIR_RECEIVED)], 1)
        self.assertEqual(s.counts[(sd.CH_VIDEO, sd.DIR_SENT)], 1)
        self.assertEqual(s.counts[(sd.CH_STATUS, sd.DIR_SENT)], 1)

    def test_frames_dropped_and_fps(self) -> None:
        """Five frames 0.1 s apart with one lost fragment: four complete, one dropped, 10 fps."""
        data = file_header()
        seq = 0
        for n in range(5):
            ts = n * 100_000
            data += picture(ts, fragment(seq, n, data=JPEG_HEAD))
            seq += 1
            if n != 2:  # frame 2 loses its middle fragment
                data += picture(ts + 1, fragment(seq, n))
            seq += 1
            data += picture(ts + 2, fragment(seq, n, last=1, byte4=3))
            seq += 1
        s = analyze(data)
        self.assertEqual(len(s.complete_frames), 4)
        self.assertEqual([f.frame_id for f in s.dropped_frames], [2])
        self.assertAlmostEqual(s.fps or 0, 7.5)  # 3 intervals over 0.4 s
        self.assertEqual(s.byte4_last, {3: 5})
        self.assertEqual(s.byte4_other, {0: 9})

    def test_header_only_dump_summarizes_to_nothing(self) -> None:
        """A dump with no records gives an empty summary and exit 0, not an IndexError."""
        s = analyze(file_header())
        self.assertEqual((s.records, s.duration_s, s.frames, s.gaps), (0, 0.0, [], []))
        text = sd.format_summary("x", s)
        self.assertIn("duration: 0.000 s, 0 datagrams", text)
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / "empty.sdump"
            path.write_bytes(file_header())
            with contextlib.redirect_stdout(io.StringIO()):
                code = sd.main(["summary", str(path)])
            self.assertEqual(code, 0)

    def test_frames_completing_at_the_same_instant_have_no_rate(self) -> None:
        """Two complete frames with equal timestamps give no fps instead of dividing by zero."""
        data = frame_dump(
            [
                [fragment(0, 1, last=1, data=JPEG_HEAD)],
                [fragment(1, 2, last=1, data=JPEG_HEAD)],
            ],
            step_us=0,
        )
        s = analyze(data)
        self.assertEqual(len(s.complete_frames), 2)
        self.assertIsNone(s.fps)

    def test_fps_needs_two_complete_frames(self) -> None:
        """With fewer than two complete frames there is no rate to report."""
        s = analyze(
            frame_dump([[fragment(0, 1, data=JPEG_HEAD), fragment(1, 1, last=1)]])
        )
        self.assertIsNone(s.fps)

    def test_status_count_intervals_and_battery(self) -> None:
        """Status datagrams are counted, spaced, and decoded; an undecodable one still counts."""
        data = file_header() + b"".join(
            record(ts, sd.CH_STATUS, sd.DIR_RECEIVED, payload)
            for ts, payload in [
                (1_000_000, status(0x0116)),
                (5_000_000, status(0x0117)),
                (9_500_000, status(subtype=3)),
            ]
        )
        s = analyze(data)
        self.assertEqual(len(s.status_times_s), 3)
        self.assertEqual(
            [(x.battery, x.charging) for x in s.statuses], [(11, False), (11, True)]
        )
        text = sd.format_summary("x", s)
        self.assertIn("status packets: 3, 2 with battery", text)
        self.assertIn("intervals: min 4.000 s, mean 4.250 s, max 4.500 s", text)
        self.assertIn("battery 11%, charging", text)

    def test_long_status_list_shows_only_changes_unless_asked(self) -> None:
        """Past 20 packets only battery changes are listed; --all-status lists every one."""
        data = file_header() + b"".join(
            record(
                i * 1000,
                sd.CH_STATUS,
                sd.DIR_RECEIVED,
                status(0x0116 if i < 24 else 0x0118),
            )
            for i in range(25)
        )
        s = analyze(data)

        def listed(text: str) -> int:
            return sum(1 for line in text.splitlines() if ", sensor " in line)

        self.assertEqual(listed(sd.format_summary("x", s)), 2)
        self.assertIn("only changes shown", sd.format_summary("x", s))
        self.assertEqual(listed(sd.format_summary("x", s, all_status=True)), 25)

    def test_picture_gaps_over_one_second(self) -> None:
        """Gaps over 1 s between picture datagrams are listed; 1 s or less is not."""
        data = (
            file_header()
            + picture(0, fragment(0, 1))
            + picture(900_000, fragment(1, 1))  # 0.9 s: not a gap
            + picture(2_400_000, fragment(2, 1))  # 1.5 s: a gap
            + picture(3_400_000, fragment(3, 1))  # exactly 1.0 s: not a gap
        )
        s = analyze(data)
        self.assertEqual(s.gaps, [(0.9, 1.5)])

    def test_silence_after_the_last_picture_counts_as_a_gap(self) -> None:
        """If the dump goes on after the last picture datagram, that silence is a gap too."""
        data = (
            file_header()
            + picture(100, fragment(0, 1))
            + record(4_000_100, sd.CH_VIDEO, sd.DIR_SENT, b"re-sent")
        )
        self.assertEqual(analyze(data).gaps, [(0.0001, 4.0)])

    def test_no_picture_datagrams(self) -> None:
        """A dump with no pictures reports zero frames and its whole length as a gap."""
        data = (
            file_header()
            + record(0, sd.CH_INFO, sd.DIR_SENT, b"x")
            + record(3_000_000, sd.CH_INFO, sd.DIR_SENT, b"x")
        )
        s = analyze(data)
        self.assertEqual(s.frames, [])
        self.assertEqual(s.gaps, [(0.0, 3.0)])
        self.assertIn(
            "frames: 0 complete, 0 dropped, fps n/a", sd.format_summary("x", s)
        )

    def test_text_names_dropped_frames(self) -> None:
        """The printed summary says which frame was dropped and why."""
        text = sd.format_summary(
            "x",
            analyze(
                frame_dump([[fragment(0, 9, data=JPEG_HEAD), fragment(2, 9, last=1)]])
            ),
        )
        self.assertIn("frames: 0 complete, 1 dropped", text)
        self.assertIn("frame id 9", text)
        self.assertIn("fragment missing", text)


class CommandLineTests(unittest.TestCase):
    def run_main(self, argv: list[str]) -> tuple[int, str, str]:
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = sd.main(argv)
        return code, out.getvalue(), err.getvalue()

    def write(self, directory: str, data: bytes) -> str:
        path = Path(directory) / "cap.sdump"
        path.write_bytes(data)
        return str(path)

    def test_summary_of_a_good_dump(self) -> None:
        """A valid dump exits 0 and prints the summary."""
        with tempfile.TemporaryDirectory() as d:
            path = self.write(
                d,
                frame_dump([[fragment(0, 1, data=JPEG_HEAD), fragment(1, 1, last=1)]]),
            )
            code, out, _ = self.run_main(["summary", path])
        self.assertEqual(code, 0)
        self.assertIn("1 complete, 0 dropped", out)

    def test_truncated_dump_is_a_clear_error(self) -> None:
        """A cut-off file exits 1 and says how many whole records it read."""
        data = file_header() + record(1, 0, 0, b"abc") + record(2, 0, 0, b"defg")[:-2]
        with tempfile.TemporaryDirectory() as d:
            for command in ("summary", "fragments"):
                with self.subTest(command):
                    code, out, err = self.run_main([command, self.write(d, data)])
                    self.assertEqual(code, 1)
                    self.assertEqual(out, "")
                    self.assertIn("cut short in its payload", err)
                    self.assertIn("read 1 whole record before this", err)

    def test_missing_file_is_a_clear_error(self) -> None:
        """A path that does not exist exits 1 with a message, not a traceback."""
        code, _, err = self.run_main(["summary", "/nonexistent/cap.sdump"])
        self.assertEqual(code, 1)
        self.assertIn("can't read", err)

    def test_negative_limit_is_a_usage_error(self) -> None:
        """--limit below zero exits 2 instead of slicing from the end."""
        with tempfile.TemporaryDirectory() as d:
            code, _, err = self.run_main(
                ["fragments", self.write(d, file_header()), "--limit", "-1"]
            )
        self.assertEqual(code, 2)
        self.assertIn("--limit", err)


if __name__ == "__main__":
    unittest.main()
