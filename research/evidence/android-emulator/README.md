# Android emulator end-to-end evidence (real camera, NOT final phone/OTG acceptance)

- Target: **MuMu Player 12 (Android 12, x86_64, 1280x720)** — an emulator, not the target phone.
- APK: `PocketStream-EZVIZ-1.5-arm64-debug.apk` universal build (app-debug.apk, 188,771,574 B; emulator used x86_64 slice). Final phone build: `PocketStream-EZVIZ/dist/PocketStream-EZVIZ-1.5-arm64-debug.apk`.
- Camera: CS-C6CN-3B2WFR at 169.254.31.179 (V5.2.7 build 200109), reachable directly from the emulator via host NAT (ping + TCP 8000/554 tested from the emulator shell).
- Configuration: non-sensitive prefs written directly (RTSP 554, path `/h264_stream`, EZVIZ command port 8000); username/password/verification code entered through the app's own Settings drawer UI (stored in EncryptedSharedPreferences).
- Flow: launch `FullscreenVideoActivity` with camera RTSP URL → real preview (LibVLC) → tap **Record** → tap **RGB** → tap **NIR** → tap **AUTO** → tap **Stop**.

## Observed (real camera)

Logcat (`logcat_fullscreen.txt`):
- Recording started 13:02:02.726; LibVLC stream ready 13:02:03.106.
- RGB request 13:02:06.231 → read-back verified `mode=0`.
- NIR request 13:02:11.713 → read-back verified `mode=1`.
- AUTO request 13:02:28.890 → read-back verified `mode=2`.
- Recording saved 13:02:36.377 (`PS_Recording_20261230_130202.mp4`, 2,039,558 B).

Screenshots: `emu_after_rgb.png` (colour, status "RGB (readback 0)", timer 00:08, Stop visible), `emu_after_nir.png` (real monochrome preview, status "NIR (readback 1)", timer 00:16, same recording), `emu_after_auto.png`.

## Recording analysis (`video_analysis.json`)

- 492 frames (passthrough timing); 32.841 s, median PTS delta 0.0667 s (~15 fps).
- Colour run: frames 0–138 (0.000–9.275 s), chroma 12.44–12.85.
- Transition to B/W: frame 139 at 9.325 s (chroma 1.667 — partial transition frame), frame 140 at 9.380 s chroma 0.027; then monochrome through end (353 frames).
- The NIR command completed at 13:02:12.271, ~9.5 s after recording start, matching the video transition time.
- Recording is one continuous MP4 spanning all three switch commands; player/stream was never stopped by the buttons.
- PTS irregularities in this LibVLC sout recording: 7 events >1.8x median or non-positive: delta 0.1309 @2.807 s, 0.4616 @3.139 s, 0.0 @4.201 s, 0.126 @7.988 s, 0.2137 @8.564 s, 0.0 @9.178 s, 0.134 @11.435 s. Real transition frames are present, but this is not a frame-perfect/packet-loss-free recording pipeline.
- Camera final state after test: config mode 2 (AUTO); picture remained B/W in room light (AUTO hysteresis). Restored to colour afterwards via DAY then AUTO; final record equals baseline.

**Not covered here:** target phone (realme RMX3560) + USB-C-to-RJ45 + Ethernet cable + power bank; Android Ethernet tethering/DHCP/static IP behavior; OTG NIC compatibility; IR LED/mechanical filter/optical NIR verification.
