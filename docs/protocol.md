# Suear camera protocol (first pass)

Source: `com.i4season.bkCamera` 1.1.132 ("Suear"), pulled from the phone. The Java layer (`com.jni.WifiCamera`) is a thin JNI wrapper; the protocol lives in `lib/arm64-v8a/libWifiCamera.so` (symbols not stripped). Decompiled with REA (Ghidra 12.2 provider). Addresses below are in that `.so`, SHA-256 `2b724473...ab8c`.

Status: confirmed against a real scope on 2026-12-09 (SSID `Suear-1b0b`). `client/suear_snap` ran on the phone, did devinfo then open video, and saved 640x480 JPEG frames without the license exchange. See "Observed" below.

## Network

- The scope runs its own access point, SSID `Suear-XXXX` (string in the app's resources).
- Device IP is hard-coded to `192.168.1.1` in `newcamera_start` (0x126478).
- All traffic is UDP.

## Command packets

Sent with `sendudpmsg` (0x12f2a4): send, wait up to 100 ms for a reply, retry (20 tries for most commands). A reply is accepted only if its magic and seq match the request.

All fields little-endian:

| Offset | Size | Field |
|---|---|---|
| 0 | 4 | magic `0xFFEEFFEE` (bytes `EE FF EE FF`) |
| 4 | 2 | sequence number, incremented per command |
| 6 | 2 | command id |
| 8 | 1 | `0x01` in requests |
| 9 | 1 | status; nonzero in a reply means error ("send error3,flag") |
| 10 | 2 | payload length (requests); reply payload length |
| 12 | n | payload |

Known commands:

| Cmd | Port | Function | Request payload | Notes |
|---|---|---|---|---|
| 0x01 | 10005 | `proDevinfoGet` (0x12eb38) | none | Reply payload must be 0x80 bytes. u32 at +0 is a protocol version (branches on 1, <4, <5). Byte +0x7c holds capability bits (bit 3 "isusedbyother", bit 4 timeset, bit 5 extra port, bit 6 recordStatusSync). |
| 0x02 | 10005 | `proLicGet` (0x130dd4) | none | License blob; checked client-side by the app. Probably not needed for video. |
| 0x04 | 10006 | `proOpenVideo` (0x13118c) | u16 picture port, u16 extra port (if devinfo bit 5), then u32 `time()` only when the device IP is not 192.168.1.1 | Length field is 2, 4 or 8. Total packet is 16 bytes at 192.168.1.1. |
| 0x0d | 10005 | `proCameraConfGet` (0x1308f8) | none | |
| 0x0f | 10005 | `proSetNotifyport` | u32 notify port | Only for one vendor/product combination. |
| 0x14 | 10006 | `proChangePort` (0x131448) | u16 port | Sent after open video when the "havechangeport" bit is set. |
| 0x15 | 10006 | `proLowPowerMode` | u8 | |
| 0x16 | 10006 | `proOpenVideoForce` (0x125fa0) | u16 picture port | |
| 0x1a | 10005 | `proDevinfoTimeset` | u16 year, u8 month, day, hour, min, sec | Only if devinfo "timeset" bit is set. |
| 0x1b | 10005 | `proRecordStatusSync` (0x130bfc) | u8 | |

Connect sequence in `pro_handle` (thread at 0x128bd4): devinfo, optional timeset, optional camera config, license get and local check, open video, optional change port, then a 1-second housekeeping loop.

## Video packets

The app binds an ephemeral UDP port (`pic_handle`, thread at 0x127790), tells the camera about it in open video, then receives datagrams of up to 4096 bytes there. Byte 0 selects the packet type: 1 and 6 are picture fragments, 5 is PCM audio, 2 is also queued (unknown).

Picture fragment header (`pic_handle_V1` / `pic_handle_V6`, both inside 0x126998):

| Offset | Size | Field |
|---|---|---|
| 0 | 1 | type: 1 (16-byte header) or 6 (28-byte header) |
| 1 | 1 | packet sequence, increments across fragments; a gap drops the frame |
| 2 | 1 | frame id |
| 3 | 1 | 1 on the last fragment of a frame |
| 4 | 1 | fragment count for the frame |
| 5 | 1 | flags (bit 0, bits 1-2, bit 3 = a u32 at +6 is valid) |
| 6 | 4 | u32, probably a timestamp |
| 10 | 2 | 2 bytes of the device MAC ("gMac") |
| 12 | 2 | width (i16) |
| 14 | 2 | height (i16) |
| 16 | 12 | type 6 only: extra 12 bytes (likely sensor/orientation data) |

Payload after the header is a slice of a JPEG. Concatenate the slices; on the last fragment, if the fragment count matches and the data starts with `FF D8`, it is one complete JPEG frame.

## Status push (battery)

The camera pushes status to UDP port 10007 on the client, handled by `pro_recv_handle3` (thread at 0x127d08). No request is needed; it arrives about every 4 seconds while video is open. It uses the command header with cmd `0x09`. If request byte 8 is nonzero, the app echoes the 12-byte header back with byte 8 and the length cleared (an ack); in practice byte 8 was 0.

Payload byte 0 is a subtype:

- 1: status (`pro_recv_handle2_V1`, 0x12f9c0)
- 2: status plus button events (`pro_recv_handle2_V2`, 0x12fb48: picture/video button counters, zoom up/down, frozen, mirror)
- 3: device discovery ("Found device at ...")

For subtypes 1 and 2, payload bytes 1-2 are a u16:

| Bits | Field |
|---|---|
| 0 | charging |
| 1-7 | battery, 0 to 100 (the app's `CameraShowActivity` buckets it into 0/20/40/60/80/100 icons) |
| 8 | sensor ok |
| 9-15 | low-power-off |

Observed: `ee ff ee ff 86 00 09 00 00 00 11 00 | 01 16 01 01 00 ...`, so subtype 1, u16 `0x0116`: battery 11%, not charging, sensor ok.

## LED, exposure, image parameters

All on port 10005.

- LED, cmd `0x0a` (`cProLedSet` 0x12ce80, wrapped by `LedStatusSet`/`LedStatusGet`). 3-byte payload, length field 3: byte 0 low nibble = LED id (1 = camera LED), high nibble = op (0 get, 1 set); byte 1 = status (0 off, 1 on, 2 blink, 3 breathe, per `WifiCameraLedStatus`); byte 2 = brightness. The reply has the same layout. The Suear app only ever sends on/100 or off/0.
  - Observed: get returns `status=1 value=100`. Set accepts any value and echoes it back, but frames at 100, 50, 20 and 5 had the same mean brightness (about 36/255) and looked identical; off dropped to about 20. So this scope's LED is on/off only. Blink/breathe untested.
- Exposure get `0x10` / set `0x11`: 12 bytes, i32 `exposure_auto`, i32 unknown, i32 `exposure_absolute`.
- Image parameters get `0x12` / set `0x13`: 40 bytes, ten i32 in this order: brightness, contrast, hue, saturation, sharpness, gamma, auto_white_balance, white_balance_temperature, backlight_compensation, gain.
- Observed: both gets return status 2 (error) with no payload. That fits the app, which only issues them when devinfo flags bit 0 ("havecamera_control") is set; this scope's flags byte is 0. The Suear app never calls them.

### Auto-exposure (observed)

The sensor has fast auto-exposure with limited range. Test on 2026-12-09: frames recorded continuously while the LED was switched off for about 4 seconds, then on. Mean frame brightness (0 to 255):

- LED off: 24.5 → 15.3 for 3 frames, then stepped up to 18.7 within about 0.2 s and stayed there. It compensated partly, probably hitting maximum exposure.
- LED on: 18.9 → 28.5 (overshoot) → 26.9 → 24.8 within about 0.3 s.

There is no exposure control on this scope (see above), so auto-exposure is all there is.

## Hardware button

The app supports a photo button (and video, zoom, freeze, mirror buttons) through status subtype 2: `pro_recv_handle2_V2` keeps 4-bit counters in payload bytes 5-6 and bumps `picnum` when the counter advances; `newcamera_wait` then sets `WifiCameraPic.picbutton`, and `I4seasonCameraNew` calls `takePhoto` when it is 1.

Observed (2026-12-09, 40 s with several presses and a long hold): every status packet was subtype 1 with an unchanged payload, and the video flags byte stayed `0x01`. Partway through, video stopped for about 8 seconds and the camera restarted (status seq and frame ids reset to 0); the client recovered by re-sending open video. So this scope's button does not report presses over Wi-Fi; it is probably power only (inference, not yet checked against the Suear app).

## Accelerometer ("gyroscope")

The app calls it a gyroscope, but on this scope it is a 3-axis accelerometer carried in every type-1 video header. When fragment flags (byte 5) bit 0 is set, the u32 at +6 packs it (decoded in `getangleyz`, inside `newcamera_wait` 0x12a9ac):

| Bits | Field |
|---|---|
| 0-8 | z magnitude |
| 9 | z sign (1 = negative) |
| 10-18 | y magnitude |
| 19 | y sign |
| 20-28 | x magnitude |
| 29 | x sign |

Observed at rest: x=-4, y=58, z=-31, magnitude about 66, steady across frames, so about 64 counts per g.

Rotation test (2026-12-09, 30 s): during a full twist around the probe, x stayed between 7 and 12 while (y, z) went all the way round, and `atan2(y, z)` swept smoothly through 360 degrees. So **x runs along the probe**, `atan2(y, z)` is the roll angle to counter-rotate the image by, and x shows the tip tilting up or down (it ranged from -40 to +60 when tilted). The smooth sweep through every sign change confirms the sign bits mean negative. Magnitude stayed 55 to 80 while moving. The app (`I4seasonCameraNew`) turns this into an angle and rotates the frame with `rotateBitmap2(frame, angle)` when `hasg == 1`. Type-6 packets instead carry 12 bytes of 6-axis IMU data (`hasgyroscope_6axis`); this scope doesn't send type 6.

## Circular view

Software only. The app crops each JPEG square, optionally rotates it by the accelerometer angle, then applies `ImgUtil.toRoundBitmapMask` (`I4seasonCameraNew`, around the `showBitmap` call). The camera sends a plain rectangular JPEG.

## Observed (2026-12-09)

- Devinfo reply payload (0x80 bytes) starts with `01`, then null-terminated strings: `YPC`, `BK7231U-XRH-X6` (a Beken BK7231U Wi-Fi SoC), `wifi disconnected`, `V10`, `BK7231U-XRH-Suear-1b0b`, then the MAC `44:73:07:27:a1:9f` near the end. Byte +0x7c bit 5 was not set, so open video carried only the picture port.
- Open video reply: `ee ff ee ff <seq> 04 00 01 00 00 00`, status 0.
- Video arrives as type-1 fragments, 13 per frame, about 18 KB per frame. Example header: `01 0f 48 00 00 01 02 fc 50 00 a1 9f 80 02 e0 01`: seq 0x0f, frame 0x48, not last, flags 0x01, u32 0x0050fc02, MAC tail `a1 9f`, width 640, height 480.
- The decoded JPEG is 480x480, although the header says 640x480.
- In a 5-frame run, 2 frames were dropped: the first because the client joined mid-frame, the other with 5 of 13 fragments, which looks like packet loss.

## Open questions

- Why the JPEG is 480x480 while the header says 640x480.
- Client bug: one frame was dropped as "14/13 fragments" starting `ff d8`, so a fragment was counted twice or carried over from a neighbouring frame. The viewer should key fragments by (frame id, index) instead of counting.
- Battery jumped from 11% to 36% to 52% within minutes of plugging in, so the reading is probably voltage-based and unreliable while charging (inference).
- Whether open video must be repeated as a keepalive. A 12-second run streamed about 17 fps without re-sending it; longer runs are untested.
- About 6% of frames are dropped to missing fragments (11 of roughly 170 in 10 seconds), which looks like Wi-Fi loss.
- The meaning of type-6 extra bytes (the app has gyro/angle "rotation" features).
- Whether the license exchange matters to the camera (it looks client-side only).

## Raw dump format

`suear_snap -R <path>` records every UDP datagram the client sends or receives, in the order they happen, so a run can be analyzed or replayed later (`tools/suear_dump.py`, `tools/mock_cam.py --replay`). The Kotlin `:protocol` tests will parse the same files, so this format is a contract. All integers are little-endian.

File header, 16 bytes:

| Offset | Size | Field |
|---|---|---|
| 0 | 8 | magic `SUEARDMP` (ASCII) |
| 8 | 4 | u32 format version, currently 1 |
| 12 | 4 | u32 reserved, written as 0; readers ignore it |

Then any number of records, each a 12-byte record header followed by the datagram:

| Offset | Size | Field |
|---|---|---|
| 0 | 8 | u64 timestamp in microseconds from `CLOCK_MONOTONIC`, relative to the client's start |
| 8 | 1 | u8 channel: 0 = picture socket, 1 = status socket (10007), 2 = info port (10005), 3 = video command port (10006) |
| 9 | 1 | u8 direction: 0 = received by the client, 1 = sent by the client |
| 10 | 2 | u16 payload length n |
| 12 | n | the UDP payload, exactly as on the wire |

Notes:

- Channels 2 and 3 hold the command requests the client sends (including each retry) and every datagram that comes back on the same socket, matching or not. Channel 1 holds status pushes and the 12-byte acks the client sends for them. Channel 0 holds every datagram on the picture socket, including types other than 1 and 6.
- Each record is written with a single `write()`, and the client stops cleanly on SIGINT, SIGTERM and SIGHUP, so a capture stopped over `adb shell` is complete up to its last whole record. A reader treats bytes that do not make a whole record as an error.
- A dump of a 10 minute run is large (about 18 KB per frame at 17 fps, roughly 180 MB).
