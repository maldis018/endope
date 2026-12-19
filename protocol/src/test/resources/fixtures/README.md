# Test fixtures

## p0_fixture.sdump

A raw dump (format version 1, see "Raw dump format" in `docs/protocol.md`) of one real run against a Suear scope (SSID `Suear-1b0b`). It is the input for the Phase 2 `:protocol` tests: the frame assembler, the packet decoders and the status decoder can all be tested against it, and a session test can replay it.

- Size: 3,031,895 bytes. SHA-256 `331ff72bf5093472b6acd5d47ceb55347b521c33b16440852f09aab9f36a3f80`.
- Captured on 2026-12-19, about 14:03, on the phone over USB adb with the `suear_snap` client from the `p0/raw-dump` layer, using the 10 second command the layer prescribes: `suear_snap -R p0_fixture.sdump -S -t 10 > /dev/null 2> p0_fixture.log` (the exact command line that was typed is not recorded; the numbers below are what the file contains).
- Conditions: scope LED off, scope battery reading 0% (it kept streaming), probe at rest, phone on the scope's open AP at 192.168.1.100. The first picture datagram arrives mid-frame because the client joined a stream already running, and the run was stopped by the timeout between fragments, so the last frame is cut off. Both are real and deliberate parts of the fixture.
- The expected values below were generated with `tools/suear_dump.py summary` and `fragments` and small throwaway scripts over this file, not copied from the camera, and checked against each other. If the file is ever replaced, regenerate them.

### Expected values

Duration and datagram counts (`suear_dump.py summary`):

| Item | Value |
|---|---|
| Duration (last record timestamp) | 9.698 s |
| Datagrams | 2132 |
| Picture channel (0) | 2121 received, 0 sent |
| Status channel (1) | 7 received, 0 sent (byte 8 was 0, so the client sent no acks) |
| Info channel (2) | 1 received, 1 sent |
| Video command channel (3) | 1 received, 1 sent |
| Picture datagrams that are not type 1 or 6 fragments | 0 |

Picture fragments: all 2121 are type 1 with flags 0x01 and a 16-byte header, 640 x 480 in the header (the JPEGs are 480 x 480). Byte 4 is 0 on all 1928 non-last fragments and 11 on all 193 last fragments. Every non-last fragment carries 1456 payload bytes. The accelerometer word at +6 is `0x00605e44` in every fragment (x=6, y=23, z=-68).

Frames: 194 frame runs (frame ids 189 to 255 and 0 to 126, each id once, in order), 188 complete and 6 dropped, 19.59 complete frames per second. Every complete frame has 11 fragments and between 15,260 and 15,548 data bytes. A complete frame starts `FF D8`, ends `FF D9` plus a 5-byte trailer (a zero byte, then the JPEG length as a little-endian u32), and decodes to 480 x 480. One frame, id 56, decodes with libjpeg-turbo's warning "Corrupt JPEG data: 1 extraneous bytes before marker 0xd9" (checked with `djpeg` on the data minus the trailer; it still decodes, and its trailer length matches). A test that decodes assembled frames should be lenient, not assert a warning-free decode of every frame.

| Frame id | First fragment at | Fragments received | Why it is not complete |
|---|---|---|---|
| 189 | 0.044 s | 9 of 11 (last flag seen, byte 4 = 11) | joined mid-frame: the first two fragments came before the capture, no JPEG start |
| 194 | 0.284 s | 10 of 11 | one middle fragment lost |
| 21 | 4.458 s | 10 of 11 | one middle fragment lost |
| 48 | 5.787 s | 10 of 11 | one middle fragment lost |
| 122 | 9.499 s | 10 of 11 | one middle fragment lost |
| 126 | 9.691 s | 4 | the capture ended before the last fragment (no last flag) |

The first complete frame is id 190 (first fragment at 0.086 s) and the last complete frame is id 125 (last fragment at 9.683 s). A correct assembler emits exactly the 188 complete frames, never stitches a dropped frame to its neighbor, and drops the six above for the listed reasons. The four lost middle fragments are the only gaps in the packet sequence after the first datagram.

Status (channel 1, all received): 7 packets at 0.079, 1.576, 3.044, 4.545, 6.044, 7.545 and 9.045 s (interval min 1.468 s, mean 1.494 s, max 1.501 s). Each is 29 bytes: command header with cmd `0x09`, payload length 17, payload `01 00 01 01 00 ...`, so subtype 1 and u16 `0x0100`: battery 0%, not charging, sensor ok, low-power-off 0. The command sequence numbers run 0x056e upward by one.

Commands:

- Devinfo request (channel 2, sent at 0.000494 s): 12 bytes, `ee ff ee ff a9 db 01 00 01 00 00 00` (sequence 0xdba9). Reply (received at 0.027598 s): 140 bytes, same sequence, status 0, payload length 0x80. The payload is `01`, then `YPC\0`, `BK7231U-XRH-X6\0`, `wifi disconne` (cut short), `BK7231U-XRH-X6\0`, `wifi disconnected` (no terminator), `V10\0`, `BK7231U-XRH-Suear-1b0b\0`, zero padding, then the MAC `44 73 07 27 a1 9f` at payload offsets +0x71 to +0x76, then the 9 bytes `01 00 12 01 00 00 00 00 00` (+0x77 to +0x7f). Within those, +0x78 is 0x00 (it looks like the battery byte, 0x00 at 0%) and the flags byte at +0x7c is 0x00.
- Open video request (channel 3, sent at 0.028960 s): 16 bytes, `ee ff ee ff aa db 04 00 01 00 02 00 25 d4 00 00` (sequence 0xdbaa, picture port 0xd425 = 54309). Reply (received at 0.038763 s): 12 bytes, `ee ff ee ff aa db 04 00 01 00 00 00`, status 0.
- The first picture datagram arrives at 0.044172 s; the last record in the file is a picture datagram at 9.697904 s.
