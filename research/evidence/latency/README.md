# End-to-end preview latency measurement (phone + camera, 2026-12-30)

## Method (single device, no external clock)

A hidden millisecond clock HUD is shown on top of the live preview (long-press the
"EZVIZ mode" status line to toggle; see `FullscreenVideoActivity.toggleLatencyHud`).
The phone is held facing the camera, so the camera image contains the phone screen
with an earlier copy of the same HUD (recursive "picture-in-picture"). In one
`adb exec-out screencap`:

- top HUD = phone wall clock now (t_now),
- HUD visible inside the camera preview = phone clock at the moment the camera
  captured that image (t_seen).

End-to-end latency = t_now - t_seen. It includes display refresh/scanout, camera
sensor/ISP/encoder pipeline, network + RTSP, VLC buffering, decode and display.
Resolution is limited by the camera frame interval (15 fps, 66.7 ms) and the HUD
update/refresh period; treat values as ~±70 ms. Values read from the screenshots:

| Build | Frames (t_now - t_seen) | Median |
|---|---|---|
| Previous default: network-caching 1000 ms, live-caching 500 ms, default clock jitter/sync, LibVLC 3.5.1, TCP | 1.492, 1.507, 1.414, 1.422 s | **1.46 s** |
| Final: caching 150/150 ms, clock-jitter 0, clock-synchro 0, drop-late-frames, LibVLC 3.5.1, TCP, audio on | 0.827, 0.813, 0.759, 0.792 s | **0.80 s** |
| Same 150/150 build, earlier hold (different framing) | 0.929, 0.978, 0.961, 0.933 s | 0.95 s |

Screenshots: `cache1000b_1..4.png` (old default), `final_0..3.png` (final build),
`calib_1..5.png` (first 150/150 run), `th1_*`, `udp_*`, `cache60_*`, `noaudio_*`.

## Variants tested (not adopted)

- `network-caching`/`live-caching` 60/60 ms: 1.063, 0.970, 1.081 s — no gain over 150 ms, less jitter margin.
- RTSP over UDP (no `--rtsp-tcp`): 0.994, 1.004, 1.004 s — slightly slower than TCP here; kept TCP.
- `--no-audio`: 1.057, 1.052, 1.043 s — slower; audio kept.
- `--avcodec-threads=1`: 1.129, 0.901, 0.862 s — mixed, not consistently better; reverted.
- LibVLC 3.6.5 and 3.7.8 (3.7.8 needs compileSdk 36 + Kotlin stdlib exclusion): MediaCodec
  (`c2.mtk.avc.decoder`) still closes and VLC falls back to ffmpeg avcodec on this phone
  (ColorOS / Android 14, realme RMX3560), so no hardware-decode gain; reverted to 3.5.1.
- `--android-opaque`: crashed/unsupported in this setup; reverted.

## Remaining latency

Even with near-zero VLC cache the measured latency stays around 0.8-1.0 s. Logcat shows
VLC using software ffmpeg decoding (frame-threaded, 6 threads) because its MediaCodec
path fails on this device, and the camera itself is 1080p15 H.264 baseline. The rest is
camera sensor/encoder/network pipeline. Going lower would require a hardware-decode
player path (e.g. Media3/ExoPlayer) or changing the camera's stream profile/encoder
settings.

Recording regression on the 150/150 build: `../phone-real/PS_Recording_20261230_135633_lowlat.mp4`
(315 frames, 21.08 s, color→B/W transition at 8.872 s with partial transition frame,
2 single-frame PTS gaps at 9.07 s and 10.54 s; earlier default build had 9 PTS events).
