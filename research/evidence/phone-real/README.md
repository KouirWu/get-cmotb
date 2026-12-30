# Real-phone end-to-end evidence — realme RMX3560 (Android 14) + Type-C to RJ45 + Ethernet tethering + CS-C6CN-3B2WFR

This is the **target phone** and **final hardware chain** (except camera power was not audited as power-bank-only; see Limitations).

## Setup

- Phone: realme RMX3560, Android 14, arm64-v8a, 1080x2412; padded via **wireless ADB** over Wi-Fi (`10.19.105.130:5555`) so the single Type-C port is free for the Ethernet adapter.
- App: `PocketStream-EZVIZ-1.5-arm64-debug.apk` (v2 signed, 51,288,432 B). RTSP username/password and EZVIZ verification code were entered through the app Settings drawer (EncryptedSharedPreferences); non-sensitive prefs: RTSP 554, path `/h264_stream`, EZVIZ port 8000.
- Adapter/cable: Type-C to RJ45 adapter with Ethernet cable to the camera. Android recognized `eth0` (MAC ec:1a:c3:5f:77:0e) but no IPv4 until **Settings → 网络共享 → 以太网网络共享** was enabled.
- After Ethernet tethering ON: phone `eth0 = 192.168.127.59/24`; camera obtained DHCP `192.168.127.203` (MAC 44:47:cc:1e:ac:aa, same camera as 169.254.31.179 before).

## App flow (no PC/relay in the data path; PC only observed over Wi-Fi ADB)

1. App status card showed **"Ethernet tethering active"**.
2. Tap **CONNECT**: scan found 2 hosts; target `192.168.127.203`; UI showed `Device connected`; RTSP source `rtsp://192.168.127.203:554/h264_stream` (scan took ~11 s: 254-address subnet scan).
3. Tap **STREAM** → live 1080p preview of the real camera (`phone_fs.png`).
4. Tap **Record** (13:45:51.484, `PS_Recording_20261230_134551.mp4`), then while recording:
   - 13:45:55.560 request **RGB** → 13:45:56.203 read-back verified `mode=0` (`phone_after_rgb.png`)
   - 13:46:01.963 request **NIR** → 13:46:02.639 read-back verified `mode=1`; screenshot `phone_after_nir.png` shows real monochrome preview, timer 00:17, Stop active, status `EZVIZ mode: NIR (readback 1)`
   - 13:46:10.056 request **AUTO** → 13:46:10.704 read-back verified `mode=2` (`phone_after_auto.png`, timer 00:25; picture stays monochrome in room light because AUTO hysteresis)
5. Tap **Stop**: saved 13:46:18.763, 3,028,004 B, at `/sdcard/Pictures/PocketStream/PS_Recording_20261230_134551.mp4`. Recording spans all switches; the player was not restarted until Stop (the "stream ready" log at 13:46:18.610 is the normal post-stop preview restart).
6. Restored camera to colour: tap RGB (13:47:11.024 read-back 0) then AUTO (13:47:20.130 read-back 2); `phone_restore_auto.png` shows colour preview and `EZVIZ mode: AUTO (readback 2)`.

## Recording analysis (`video_analysis.json`)

- 387 frames, 387 unique decoded frames; 25.794 s; median PTS delta 0.0667 s (~15 fps); H.264 1920x1080 + AAC audio.
- Colour run frames 0–163 (0.000–10.860 s, chroma 16.78–40.58).
- Transition: frame 164 at **10.926 s** chroma **2.36** (partial transition frame), frame 165 at 10.993 s chroma 0.454, then monochrome through frame 386 (25.794 s, 223 frames). The NIR command completed at 13:46:02.639, i.e. ~11.1 s after recording start — matches the recorded transition time.
- Single continuous MP4 across RGB, NIR and AUTO commands; real transition frames are present.
- PTS irregularities (LibVLC sout pipeline), 9 events >1.8x median or zero delta: 0.235 s @3.643 (near RGB command), 0 @4.212, 0 @4.368, 0.216 s @10.026, 0 @10.643, 0 @10.803, 0.133 s @11.252 (near NIR), 0.196 s @18.050 (near AUTO), 0 @18.647. Not a frame-perfect timestamps stream; no frames were fabricated by the app.
- Note: MP4 declares r_frame_rate 60000/1001 while avg is ~14.9 fps; always decode with passthrough timing (analysis script uses `-fps_mode passthrough`).

## Limitations

- Camera power source during this run was not independently audited as power-bank-only (user's power bank/camera supply).
- IR-CUT mechanical motion / NIR spectrum / IR LED were not physically/spectrally measured; evidence is the camera's own real colour↔monochrome imaging switch and transition frames.
- AUTO in current room lighting keeps the monochrome picture after a forced NIR; use RGB → AUTO to end in colour.
- PTS duplicates/gaps in the LibVLC MP4 (see above).
