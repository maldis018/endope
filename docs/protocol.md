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

## Observed (2026-12-09)

- Devinfo reply payload (0x80 bytes) starts with `01`, then null-terminated strings: `YPC`, `BK7231U-XRH-X6` (a Beken BK7231U Wi-Fi SoC), `wifi disconnected`, `V10`, `BK7231U-XRH-Suear-1b0b`, then the MAC `44:73:07:27:a1:9f` near the end. Byte +0x7c bit 5 was not set, so open video carried only the picture port.
- Open video reply: `ee ff ee ff <seq> 04 00 01 00 00 00`, status 0.
- Video arrives as type-1 fragments, 13 per frame, about 18 KB per frame. Example header: `01 0f 48 00 00 01 02 fc 50 00 a1 9f 80 02 e0 01`: seq 0x0f, frame 0x48, not last, flags 0x01, u32 0x0050fc02, MAC tail `a1 9f`, width 640, height 480.
- The decoded JPEG is 480x480, although the header says 640x480.
- In a 5-frame run, 2 frames were dropped: the first because the client joined mid-frame, the other with 5 of 13 fragments, which looks like packet loss.

## Open questions

- Why the JPEG is 480x480 while the header says 640x480.
- Whether open video must be repeated as a keepalive (a 5-frame run didn't need it).
- The meaning of type-6 extra bytes (the app has gyro/angle "rotation" features).
- Whether the license exchange matters to the camera (it looks client-side only).
