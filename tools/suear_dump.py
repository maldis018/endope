#!/usr/bin/env -S uv run --script
# /// script
# requires-python = ">=3.12"
# dependencies = []
# ///
"""Read raw dumps written by ``suear_snap -R`` and summarize them.

``suear_snap -R <path>`` (see client/suear_snap.c) records every UDP datagram
the client sends or receives. The file format is described under "Raw dump
format" in docs/protocol.md. This script answers the Phase 0 protocol
questions from such a file.

Usage:
    ./tools/suear_dump.py summary cap.sdump
    ./tools/suear_dump.py summary cap.sdump --all-status
    ./tools/suear_dump.py fragments cap.sdump --limit 60

``summary`` prints the duration, datagram counts per channel and direction,
complete and dropped frames, status packets with decoded battery, and any gap
in picture traffic over one second. ``fragments`` prints one line per picture
fragment so the meaning of header byte 4 can be read off directly.

A truncated or malformed file is an error: the message says how many whole
records were read before the problem, and the exit status is 1.

Disclaimer: provided as is, with no warranty of correct function.

Last modified: 2026-12-19

Platforms: Python 3.12+, standard library only. Tested on Linux.

Naming conventions: snake_case for functions/variables, PascalCase for
classes, UPPER_CASE for constants.

Non-standard-library imports: none. The inline script metadata above lets
``uv`` run it directly: ``./tools/suear_dump.py`` or
``uv run tools/suear_dump.py``.
"""

from __future__ import annotations

import argparse
import itertools
import struct
import sys
from collections import Counter
from collections.abc import Iterator
from dataclasses import dataclass, field
from pathlib import Path
from typing import Final

DUMP_MAGIC: Final[bytes] = b"SUEARDMP"
DUMP_VERSION: Final[int] = 1
FILE_HEADER: Final[struct.Struct] = struct.Struct("<8sII")
RECORD_HEADER: Final[struct.Struct] = struct.Struct("<QBBH")

CH_PICTURE: Final[int] = 0
CH_STATUS: Final[int] = 1
CH_INFO: Final[int] = 2
CH_VIDEO: Final[int] = 3
CHANNEL_NAMES: Final[dict[int, str]] = {
    CH_PICTURE: "picture",
    CH_STATUS: "status",
    CH_INFO: "info",
    CH_VIDEO: "video",
}
DIR_RECEIVED: Final[int] = 0
DIR_SENT: Final[int] = 1

CMD_MAGIC: Final[bytes] = bytes.fromhex("eeffeeff")
CMD_STATUS: Final[int] = 0x0009
COMMAND_HEADER_LEN: Final[int] = 12

# Picture fragment header length per type byte (docs/protocol.md).
FRAGMENT_HEADER_LEN: Final[dict[int, int]] = {1: 16, 6: 28}
JPEG_START: Final[bytes] = b"\xff\xd8"

PICTURE_GAP_S: Final[float] = 1.0
ALL_STATUS_LIMIT: Final[int] = 20


class DumpError(Exception):
    """A dump file is truncated or malformed.

    ``records_read`` is the number of whole records parsed before the problem.
    """

    def __init__(self, message: str, records_read: int) -> None:
        super().__init__(message)
        self.message = message
        self.records_read = records_read

    def __str__(self) -> str:
        noun = "record" if self.records_read == 1 else "records"
        return f"{self.message} (read {self.records_read} whole {noun} before this)"


@dataclass(frozen=True, slots=True)
class Record:
    """One datagram from a dump."""

    ts_us: int
    channel: int
    direction: int
    payload: memoryview


def iter_records(data: bytes | memoryview) -> Iterator[Record]:
    """Yield the records of a dump held in memory, validating as it goes."""
    view = memoryview(data)
    if len(view) < FILE_HEADER.size:
        raise DumpError(
            f"file is {len(view)} bytes, shorter than the {FILE_HEADER.size} byte header",
            0,
        )
    magic, version, _reserved = FILE_HEADER.unpack_from(view)
    if magic != DUMP_MAGIC:
        raise DumpError(f"bad magic {bytes(magic)!r}, expected {DUMP_MAGIC!r}", 0)
    if version != DUMP_VERSION:
        raise DumpError(
            f"unsupported dump format version {version}, this tool reads version {DUMP_VERSION}",
            0,
        )
    pos = FILE_HEADER.size
    count = 0
    while pos < len(view):
        if len(view) - pos < RECORD_HEADER.size:
            raise DumpError(
                f"record {count + 1} is cut short in its header "
                f"({len(view) - pos} of {RECORD_HEADER.size} bytes)",
                count,
            )
        ts_us, channel, direction, length = RECORD_HEADER.unpack_from(view, pos)
        if channel not in CHANNEL_NAMES:
            raise DumpError(f"record {count + 1} has unknown channel {channel}", count)
        if direction not in (DIR_RECEIVED, DIR_SENT):
            raise DumpError(
                f"record {count + 1} has unknown direction {direction}", count
            )
        start = pos + RECORD_HEADER.size
        if len(view) - start < length:
            raise DumpError(
                f"record {count + 1} is cut short in its payload "
                f"({len(view) - start} of {length} bytes)",
                count,
            )
        yield Record(ts_us, channel, direction, view[start : start + length])
        pos = start + length
        count += 1


def read_dump(path: Path) -> list[Record]:
    """Parse a whole dump file. Raises DumpError or OSError."""
    return list(iter_records(path.read_bytes()))


@dataclass(frozen=True, slots=True)
class Fragment:
    """A picture fragment header, fields as in docs/protocol.md."""

    ts_us: int
    ptype: int
    seq: int
    frame_id: int
    last: int
    byte4: int
    flags: int
    data_len: int
    starts_jpeg: bool


def parse_fragment(record: Record) -> Fragment | None:
    """Parse a received picture datagram, or None if it is not a fragment."""
    if record.channel != CH_PICTURE or record.direction != DIR_RECEIVED:
        return None
    p = record.payload
    header_len = FRAGMENT_HEADER_LEN.get(p[0]) if len(p) else None
    if header_len is None or len(p) < header_len:
        return None
    return Fragment(
        ts_us=record.ts_us,
        ptype=p[0],
        seq=p[1],
        frame_id=p[2],
        last=p[3],
        byte4=p[4],
        flags=p[5],
        data_len=len(p) - header_len,
        starts_jpeg=bytes(p[header_len : header_len + 2]) == JPEG_START,
    )


@dataclass(slots=True)
class Frame:
    """A run of fragments with one frame id, and whether it is a whole JPEG."""

    frame_id: int
    first_ts_us: int
    last_ts_us: int
    fragments: int = 0
    saw_last: bool = False
    seq_gap: bool = False
    starts_jpeg: bool = False
    last_seq: int = -1

    @property
    def complete(self) -> bool:
        return self.saw_last and not self.seq_gap and self.starts_jpeg

    @property
    def reason(self) -> str:
        """Why the frame is not complete; empty if it is."""
        if self.complete:
            return ""
        reasons = []
        if self.seq_gap:
            reasons.append("fragment missing")
        if not self.saw_last:
            reasons.append("no last fragment")
        if not self.starts_jpeg:
            reasons.append("no JPEG start")
        return ", ".join(reasons)


def assemble_frames(fragments: list[Fragment]) -> list[Frame]:
    """Group fragments into frames, never joining different frame ids.

    A frame ends at its last-flag fragment or when the frame id changes. It is
    complete only if it saw its last fragment, its packet sequence numbers are
    contiguous, and its first fragment's data starts with FF D8.
    """
    frames: list[Frame] = []
    current: Frame | None = None
    for f in fragments:
        if current is None or current.saw_last or f.frame_id != current.frame_id:
            current = Frame(f.frame_id, f.ts_us, f.ts_us)
            current.starts_jpeg = f.starts_jpeg
            frames.append(current)
        elif f.seq != (current.last_seq + 1) & 0xFF:
            current.seq_gap = True
        current.fragments += 1
        current.last_seq = f.seq
        current.last_ts_us = f.ts_us
        if f.last:
            current.saw_last = True
    return frames


@dataclass(frozen=True, slots=True)
class Status:
    """Decoded status push, as suear_snap.c handle_status() decodes it."""

    ts_us: int
    subtype: int
    battery: int
    charging: bool
    sensor_ok: bool
    low_power_off: int


def decode_status(record: Record) -> Status | None:
    """Decode a received status datagram, or None if it carries no battery."""
    p = record.payload
    if record.channel != CH_STATUS or record.direction != DIR_RECEIVED:
        return None
    if len(p) < 15 or bytes(p[:4]) != CMD_MAGIC:
        return None
    if int.from_bytes(p[6:8], "little") != CMD_STATUS:
        return None
    subtype = p[12]
    if subtype not in (1, 2):
        return None
    v = int.from_bytes(p[13:15], "little")
    return Status(
        ts_us=record.ts_us,
        subtype=subtype,
        battery=(v >> 1) & 0x7F,
        charging=bool(v & 1),
        sensor_ok=bool(v >> 8 & 1),
        low_power_off=v >> 9,
    )


@dataclass(slots=True)
class Summary:
    """Everything the ``summary`` subcommand prints."""

    records: int = 0
    duration_s: float = 0.0
    counts: dict[tuple[int, int], int] = field(default_factory=dict)
    frames: list[Frame] = field(default_factory=list)
    fragments: list[Fragment] = field(default_factory=list)
    other_picture_datagrams: int = 0
    status_times_s: list[float] = field(default_factory=list)
    statuses: list[Status] = field(default_factory=list)
    gaps: list[tuple[float, float]] = field(default_factory=list)
    byte4_last: Counter[int] = field(default_factory=Counter)
    byte4_other: Counter[int] = field(default_factory=Counter)

    @property
    def complete_frames(self) -> list[Frame]:
        return [fr for fr in self.frames if fr.complete]

    @property
    def dropped_frames(self) -> list[Frame]:
        return [fr for fr in self.frames if not fr.complete]

    @property
    def fps(self) -> float | None:
        """Complete frames per second between the first and last one."""
        done = self.complete_frames
        if len(done) < 2:
            return None
        span = (done[-1].last_ts_us - done[0].last_ts_us) / 1e6
        return (len(done) - 1) / span if span > 0 else None


def summarize(records: list[Record]) -> Summary:
    """Analyze a parsed dump."""
    s = Summary(records=len(records))
    if not records:
        return s
    s.duration_s = records[-1].ts_us / 1e6
    picture_times_us: list[int] = []
    for rec in records:
        key = (rec.channel, rec.direction)
        s.counts[key] = s.counts.get(key, 0) + 1
        if rec.channel == CH_STATUS and rec.direction == DIR_RECEIVED:
            s.status_times_s.append(rec.ts_us / 1e6)
            if (status := decode_status(rec)) is not None:
                s.statuses.append(status)
        if rec.channel == CH_PICTURE and rec.direction == DIR_RECEIVED:
            picture_times_us.append(rec.ts_us)
            if (frag := parse_fragment(rec)) is None:
                s.other_picture_datagrams += 1
            else:
                s.fragments.append(frag)
                (s.byte4_last if frag.last else s.byte4_other)[frag.byte4] += 1
    s.frames = assemble_frames(s.fragments)

    # Picture traffic gaps, including silence before the first and after the
    # last picture datagram, measured against the dump's own first and last record.
    edges = [records[0].ts_us, *picture_times_us, records[-1].ts_us]
    for before, after in itertools.pairwise(edges):
        if (after - before) / 1e6 > PICTURE_GAP_S:
            s.gaps.append((before / 1e6, (after - before) / 1e6))
    return s


def format_summary(name: str, s: Summary, all_status: bool = False) -> str:
    """Render a Summary as the text ``summary`` prints."""
    out = [f"file: {name}", f"duration: {s.duration_s:.3f} s, {s.records} datagrams"]
    out.append("datagrams:")
    out.append(f"  {'channel':<10}{'received':>9}{'sent':>8}")
    for channel, label in CHANNEL_NAMES.items():
        received = s.counts.get((channel, DIR_RECEIVED), 0)
        sent = s.counts.get((channel, DIR_SENT), 0)
        out.append(f"  {label:<10}{received:>9}{sent:>8}")
    if s.other_picture_datagrams:
        out.append(
            f"  ({s.other_picture_datagrams} picture datagrams are not type 1 or 6 fragments)"
        )

    complete, dropped = s.complete_frames, s.dropped_frames
    fps = f"{s.fps:.2f} fps" if s.fps is not None else "fps n/a"
    out.append(
        f"frames: {len(complete)} complete, {len(dropped)} dropped, {fps} over complete frames"
    )
    for frame in dropped[:10]:
        out.append(
            f"  dropped: frame id {frame.frame_id} at {frame.first_ts_us / 1e6:.3f} s, "
            f"{frame.fragments} fragments ({frame.reason})"
        )
    if len(dropped) > 10:
        out.append(f"  ... and {len(dropped) - 10} more dropped frames")
    out.append(f"byte 4 on last fragments: {_counter_text(s.byte4_last)}")
    out.append(f"byte 4 on other fragments: {_counter_text(s.byte4_other)}")

    times = s.status_times_s
    out.append(f"status packets: {len(times)}, {len(s.statuses)} with battery")
    if len(times) > 1:
        intervals = [b - a for a, b in itertools.pairwise(times)]
        out.append(
            f"  intervals: min {min(intervals):.3f} s, "
            f"mean {sum(intervals) / len(intervals):.3f} s, max {max(intervals):.3f} s"
        )
    last_state: tuple[int, bool] | None = None
    shown = 0
    for st in s.statuses:
        state = (st.battery, st.charging)
        if all_status or len(s.statuses) <= ALL_STATUS_LIMIT or state != last_state:
            sensor = "ok" if st.sensor_ok else "not ok"
            charging = "charging" if st.charging else "not charging"
            out.append(
                f"  {st.ts_us / 1e6:9.3f} s  battery {st.battery}%, {charging}, "
                f"sensor {sensor}, subtype {st.subtype}"
            )
            shown += 1
        last_state = state
    if shown < len(s.statuses):
        out.append(f"  (only changes shown; --all-status lists all {len(s.statuses)})")

    if s.gaps:
        out.append(f"picture traffic gaps over {PICTURE_GAP_S:g} s:")
        out.extend(
            f"  from {start:.3f} s for {length:.3f} s" for start, length in s.gaps
        )
    else:
        out.append(f"picture traffic gaps over {PICTURE_GAP_S:g} s: none")
    return "\n".join(out)


def _counter_text(counter: Counter[int]) -> str:
    """Render the most common values of a counter as ``value x count``."""
    if not counter:
        return "none"
    return ", ".join(f"{value} x{count}" for value, count in counter.most_common(6))


def format_fragments(records: list[Record], limit: int | None) -> str:
    """One line per picture datagram: the table that answers the byte 4 question."""
    out = [
        f"{'time_s':>9} {'type':>4} {'seq':>3} {'frame':>5} {'last':>4} {'byte4':>5} {'flags':>5} {'payload':>7}"
    ]
    shown = 0
    for rec in records:
        if rec.channel != CH_PICTURE or rec.direction != DIR_RECEIVED:
            continue
        if limit is not None and shown >= limit:
            break
        shown += 1
        t = f"{rec.ts_us / 1e6:9.3f}"
        frag = parse_fragment(rec)
        if frag is None:
            first = rec.payload[0] if len(rec.payload) else None
            kind = "-" if first is None else str(first)
            out.append(
                f"{t} {kind:>4} {'-':>3} {'-':>5} {'-':>4} {'-':>5} {'-':>5} {len(rec.payload):>7}"
            )
        else:
            out.append(
                f"{t} {frag.ptype:>4} {frag.seq:>3} {frag.frame_id:>5} {frag.last:>4} "
                f"{frag.byte4:>5} {f'0x{frag.flags:02x}':>5} {frag.data_len:>7}"
            )
    return "\n".join(out)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Read raw dumps from suear_snap -R.")
    sub = parser.add_subparsers(dest="command", required=True)
    p_sum = sub.add_parser("summary", help="durations, counts, frames, status, gaps")
    p_sum.add_argument("dump", type=Path)
    p_sum.add_argument(
        "--all-status", action="store_true", help="list every status packet"
    )
    p_frag = sub.add_parser("fragments", help="one line per picture fragment")
    p_frag.add_argument("dump", type=Path)
    p_frag.add_argument(
        "--limit", type=int, metavar="N", help="stop after N picture datagrams"
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    if args.command == "fragments" and args.limit is not None and args.limit < 0:
        print("error: --limit must not be negative", file=sys.stderr)
        return 2
    try:
        records = read_dump(args.dump)
    except OSError as exc:
        print(f"error: can't read {args.dump}: {exc.strerror or exc}", file=sys.stderr)
        return 1
    except DumpError as exc:
        print(f"error: {args.dump}: {exc}", file=sys.stderr)
        return 1
    if args.command == "summary":
        print(format_summary(str(args.dump), summarize(records), args.all_status))
    else:
        print(format_fragments(records, args.limit))
    return 0


if __name__ == "__main__":
    sys.exit(main())
