  <div align="center">                                                                                                                                                        
    <img src="https://github.com/user-attachments/assets/23005a47-d69c-4d61-b01a-1a88268bfaee" width="200" />
    <h1>PocketStream</h1>                                                                                                                                                     
    <p>UDP/RTSP video streaming for Android</p>             
  </div>

PocketStream is a professional-grade Android video utility for direct IP camera monitoring and relay. It transforms your
  phone into a portable control center, offering low-latency UDP/RTSP playback, high-quality media capture, and a
  token-protected RTSP re-streaming server for sharing local camera feeds over WiFi or Cellular.

## Features

- **USB and Ethernet tethering** — Finds the camera on a direct network connection to your phone without a router.
- **Live View** — Real-time video streaming powered by LibVLC with fullscreen landscape mode.
- **Screenshots & Recording** — Capture stills or record video directly from the live stream.
- **Camera Config** — Launch the camera's web interface for settings from within the app.
- **RTSP Re-streaming** — Re-broadcast the camera feed as a token-protected RTSP stream, accessible to other devices over WiFi or cellular.
- **VPN Support (Tailscale, ZeroTier, WireGuard, …)** — When any VPN is active on the phone, the app automatically shares the stream on the VPN address (and shows which network it picked), providing an additional layer of security. With no VPN, it falls back to the Wi-Fi address for LAN viewing.
- **Bandwidth & Uptime Monitoring** — Real-time tracking of server uptime and outbound bandwidth (kbps/Mbps), providing instant feedback on stream health and network performance.
  
## Prerequisites

- Android 8.0+ (API 26)
- For USB tethering, use a USB data cable and a video source that can act as a USB host and use the phone as a network adapter. A USB webcam alone does not provide an IP stream.
- For Ethernet tethering, use a USB-to-Ethernet adapter and an Ethernet cable.
- **IP Camera Setup:** Ensure the camera is set to **DHCP** (so the phone can assign it an IP).
- **VLC Media Player:** Recommended for remote viewing on other devices.
- A VPN such as [Tailscale](https://tailscale.com/) or [ZeroTier](https://www.zerotier.com/) (optional, for remote RTSP access over VPN)

## Build

> **Note:** This app was originally developed on an NVIDIA DGX Spark running ARM64 (aarch64) Linux, using a custom ARM64-native AAPT2 binary. The build has since been refactored to be portable: `./gradlew assembleDebug` works out of the box on standard x86_64 machines, and no machine-specific paths are committed. If you're building on an ARM64 host, set `android.aapt2FromMavenOverride=/path/to/arm64/aapt2` in your untracked `~/.gradle/gradle.properties` to restore the custom-toolchain setup.

```bash
./gradlew assembleDebug
```

The APK will be at `app/build/outputs/apk/debug/app-debug.apk`.

For a signed release build, create a `keystore.properties` file in the project root:

```properties
storeFile=path/to/keystore.jks
storePassword=your_store_password
keyAlias=your_key_alias
keyPassword=your_key_password
```

Then run:

```bash
./gradlew assembleRelease
```

### Smaller APKs for direct download

The default build still produces one universal APK. To build smaller downloads for each processor type and a compressed universal APK, run

```bash
./gradlew assembleRelease -PsplitByAbi=true -PcompressNativeLibs=true
```

Choose **one** APK from `app/build/outputs/apk/release/`. Match its CPU architecture (ABI) to the output of `adb shell getprop ro.product.cpu.abi`, or use `app-universal-release.apk` if unsure. Each APK includes the full set of LibVLC codecs for the processors it supports. Use `assembleDebug` with the same flags for test builds.

- For the smallest installed footprint, use `-PsplitByAbi=true` alone. Android loads the native libraries directly from the matching APK.
- For a smaller single download that supports all four architectures, use `-PcompressNativeLibs=true` alone. Android extracts the device's libraries during installation, so allow extra storage for the extracted files.

## General Setup (Common to all modes)
1. Connect the phone to the video source with the USB data cable or Ethernet adapter.
2. In Android **Settings > Network & Internet > Hotspot & tethering**, turn on **USB tethering** for a direct USB cable or **Ethernet tethering** for the adapter.
3. Open PocketStream and check the **Tethering** card. If needed, tap **Refresh** after the phone assigns an IPv4 address. If both links are ready, PocketStream uses Ethernet first.
4. Tap **Connect** to find the camera. Tap **Browser** to open its web interface if needed.

After switching cables or tethering modes, refresh and tap **Connect** again. For UDP input, check the new **Phone IP** before sending video.
   
---

## <img src="https://github.com/user-attachments/assets/8496f45e-fc56-437f-8c12-5d708c0bcb44" height="28" style="vertical-align: middle;" alt="RTSP Icon"> Mode A: RTSP Input (Standard)

*Best for modern cameras (Amcrest, Hikvision, Dahua, etc.)*

1. **Set Credentials:** Open the **Settings Drawer** and enter the camera’s RTSP Port, Path (e.g., `/live/ch0`), and login credentials.
2. **Start Stream:** Tap **Launch Stream** to pull the video from the camera.
   
## <img src="https://github.com/user-attachments/assets/b939923f-f954-452d-969d-fe60e0993f68" height="28" style="vertical-align: middle;" alt="UDP Icon"> Mode B: Raw UDP Input (Legacy/Fallback)

*Best for specialized hardware or cameras that "Push" video.*

1. Note the **Phone IP** displayed in the **Video Stream** section of the app.
2. **Configure Camera:** In the camera’s web interface, set the **UDP Destination IP** to your phone’s IP and port `8600`.
3. **Start Stream:** Tap **Launch Stream** to listen for incoming video.

---

## Remote Viewing & Re-streaming
PocketStream can act as a secure gateway to share your local camera with the world.

1. **Enable Server:** In Settings, toggle **RTSP Server** to ON.
2. **Security:** A unique **Stream Token** is generated automatically. Use the "Regenerate" button to cycle this token at any time.

   > **What the token does (and doesn't do):** the token keeps the stream path secret, but RTSP itself is cleartext and unauthenticated — anyone who can observe traffic on the network can recover the URL. The server advertises and binds the selected address (the active VPN when one is up, otherwise Wi-Fi — never cellular). For viewing across untrusted networks, share the stream over a VPN so the transport is encrypted end-to-end.
3. **VPN (Tailscale, ZeroTier, WireGuard, …):**
    - Install and sign into your VPN app on the phone; connect the same VPN on the viewing device.
    - PocketStream detects the active VPN automatically and shows it under the URL (e.g. "Sharing via Tailscale (VPN)"). Keep only one VPN active at a time — Android enforces this anyway.
    - Share the **RTSP URL** (found in the RTSP Server card, or via the QR button) with anyone on your VPN network.
    - They can paste that URL into VLC — or scan the QR code — to watch the live stream remotely.
    - If you toggle the VPN while the server is running, the card shows a "Network changed" warning: restart the server to get a URL on the new network.
    - **Troubleshooting — connects but no video:** if the viewer's VLC opens the URL but shows no picture, enable **RTP over RTSP (TCP)** in the viewer's VLC settings (Settings → Advanced on Android). This carries the video inside the RTSP TCP connection, which survives any tunnel MTU.

---

  ## Plug and play

<img width="1524" height="1137" alt="Screenshot from 2026-02-17 23-37-24" src="https://github.com/user-attachments/assets/6c5833ee-c03f-4433-8839-d8171b220cd0" />

  ## Screenshots

  ### Initial Connection
  <table>
    <tr>
      <td><img src="https://github.com/user-attachments/assets/d00af848-cafd-4c48-8478-1a52484ebf99" width="320" /></td>
      <td><img src="https://github.com/user-attachments/assets/3e72269d-9ac7-48a4-b016-b10fdd6d9817" width="320" /></td>
      <td><img src="https://github.com/user-attachments/assets/f694df60-229d-440d-8e11-35a425136273" width="320" /></td>
    </tr>
  </table>

  ### Fullscreen Player
  <table>
    <tr>    
      <td><img src="https://github.com/user-attachments/assets/8ff1794f-3b1b-4c20-a3f1-2ba4d064fa4e" width="500" /></td>
      <td><img src="https://github.com/user-attachments/assets/05fc2f76-1fda-4e43-85a5-ac33644fce55" width="500" /></td>                                                  
    <tr>
      <td><img src="https://github.com/user-attachments/assets/4426c37d-f102-4fd6-9371-6cc46af01377" width="500" /></td>
      <td><img src="https://github.com/user-attachments/assets/82a8ac4a-9516-40bf-865a-850cb3a96ffc" width="500" /></td>  
  </table>

### Re-streaming
  <table>                                                                                                                                                                   
    <tr>                                                                                                                                                                      
      <td><img src="https://github.com/user-attachments/assets/34a4a3d4-096b-4081-bfb8-3cca79ecd8d3" width="320" /></td>
      <td><img src="https://github.com/user-attachments/assets/1d4adfec-c394-4260-bc37-254aa26dfe94" width="320" /></td>                                                  
    </tr> 
  </table>

### Receiving in VLC
  <table>    
    <tr>
      <td><img src="https://github.com/user-attachments/assets/fa127fff-a8c0-46c6-a2b4-292b904327cc" width="320" /></td>
      <td><img src="https://github.com/user-attachments/assets/d8c809a7-2bad-4543-9ffb-bb911ca5fc9d" width="320" /></td>
    </tr>
  </table>
  
### Receiving in ATAK
  <table>                                                                                                                                                                     
    <tr>                                                                                                                                                                      
      <td><img src="https://github.com/user-attachments/assets/34d89e12-6f0c-44c4-ad5e-9314781276b2" width="500" /></td>
      <td><img src="https://github.com/user-attachments/assets/607d292d-f7ce-46d9-bb68-dad769a75252" width="500" /></td>                                                      
    </tr>                                                                                                                                                                     
  </table>


## License


This project is licensed under the [GNU General Public License v3.0](LICENSE).

### Third-Party Libraries

| Library | License |
|---|---|
| [LibVLC](https://www.videolan.org/vlc/libvlc.html) | LGPL-2.1+ |
| AndroidX | Apache 2.0 |
| Material Components | Apache 2.0 |
| Kotlin Coroutines | Apache 2.0 |
| [ZXing Core](https://github.com/zxing/zxing) | Apache 2.0 |

---

## EZVIZ CS-C6CN-3B2WFR fork notes (PocketStream-EZVIZ)

This tree is a **GPL-3.0 derivative of RustRunner/PocketStream** (commit `e693bb9de09f3be701b69091c62379680c654c03`). It adds local, offline day/night imaging control for an EZVIZ CS-C6CN-3B2WFR (firmware V5.2.7 build 200109) on top of PocketStream's existing Ethernet/RTSP preview and recording.

### What was added

- **Settings → Camera Input → EZVIZ LOCAL DAY/NIGHT CONTROL**: device verification code (stored in `EncryptedSharedPreferences`, never logged, never sent to any cloud) and local SDK port (default 8000). RTSP path for this camera is `/h264_stream` (choose Custom…).
- **Full-screen live preview**: three buttons **RGB / NIR / AUTO** and a status line showing the value read back from the camera.
  - `RGB` = day/night record byte 72 → `0` (forced day, colour, IR-cut in)
  - `NIR` = byte 72 → `1` (forced night, monochrome, IR-cut out)
  - `AUTO` = byte 72 → `2` (camera automatic)
- **Protocol** (`app/src/main/kotlin/com/pocketstream/app/ezviz/EzvizLegacyProtocol.kt`): pure Kotlin/JVM, no vendor SDK binary, no cloud:
  - port 8000 legacy RSA-1024/PKCS#1 v1.5 challenge login (32 ASCII-hex challenge, no password seed),
    `primary = HMAC-MD5(challenge, username)`, `secondary = HMAC-MD5(challenge, verificationCode)[0:16]`;
  - command frames with four-round AES auth word (SDK-observed mask seed `183d2dd1cc02`, channel word in the body);
  - `0x111096` read of the 152-byte `NET_DVR_CAMERAPARAMCFG` record and `0x111095` whole-record write;
  - every switch is **read → modify byte 72 → write → read back**; the UI only reports success after read-back matches.
- Switching opens separate TCP connections on port 8000 and **never touches the LibVLC player**: a recording in progress keeps the same RTSP session and retains the camera's real transition frames.
- No software colour-to-gray conversion, no lamp switching, no simulated frames.

### Build

Workspace build (Windows, non-ASCII path): run Gradle through an ASCII junction with a full JDK 21 (jlink required by AGP). BuildConfig generation is disabled and replaced by `app/src/{debug,release}/kotlin/.../BuildConfig.kt` because the workspace JBR lacks jlink.

```
gradlew.bat --no-daemon :app:testDebugUnitTest :app:assembleDebug -PsplitByAbi=true
```

Outputs: `app/build/outputs/apk/debug/app-<abi>-debug.apk` (arm64-v8a: ~51 MB). Unit tests: 92 total, 7 new protocol vector tests.

### Third-party / license notes

- Forked from **RustRunner/PocketStream** — GPL-3.0; this fork remains GPL-3.0 (see `LICENSE`).
- Command-port protocol constants and the auth-word construction were informed by **RenierM26/pyEzvizApi** (Apache-2.0); the legacy seedless login and legacy control wrapper were established on the owned camera from the vendor SDK's own traffic (see `../research/evidence/`). No pyEzvizApi code is bundled.
- Title: PocketStream; version name bumped to `1.6-ezviz` in the hand-written BuildConfig.


### Low-latency follow-up (v1.6)

- Preview/recording VLC options are now **network-caching 150 ms, live-caching 150 ms,
  clock-jitter 0, clock-synchro 0, drop-late-frames** (previously 1000/500 ms).
  Applied through `VlcOptions.forPlayer` and `VlcOptions.Media.addLowLatency` for all
  playback/recording/reconnect paths.
- Hidden latency HUD: **long-press the "EZVIZ mode" status line** in full-screen preview
  to toggle a millisecond clock overlay (`NOW HH:mm:ss.SSS`). Used to measure real
  end-to-end latency by holding the phone facing the camera (recursive picture).
- Measured on realme RMX3560 + Type-C RJ45 + CS-C6CN-3B2WFR: **~1.46 s -> ~0.80 s**
  (4 frames each; see `../research/evidence/latency/README.md`). Variants tested and
  rejected: cache 60 ms, UDP RTP, `--no-audio`, single ffmpeg thread, LibVLC 3.6.5/3.7.8
  (MediaCodec still falls back to software ffmpeg). Remaining delay is dominated by the
  camera pipeline (1080p15 baseline H.264) and VLC's software decoder on this phone.
- Recording still works during switching: 315 frames / 21.08 s, real color→B/W
  transition frame retained, only 2 single-frame PTS gaps.
- 92 unit tests pass (`VlcOptionsTest` updated for the new cache/clock options).


### Chinese localization and main-phone verification (v1.6-zh)

- `app/src/main/res/values-zh-rCN/strings.xml` localizes all main/settings/error/about
  strings; full-screen loading/toast/status strings and the HUD prefix are Chinese in
  `FullscreenVideoActivity`/`activity_fullscreen_video.xml`; launcher label is
  "PocketStream 采集". Technical buttons remain `RGB / NIR / AUTO`.
- Verified on REDMI K100 Pro Max (M098FE, Android 17, arm64-v8a): install requires
  Xiaomi "USB 安装" + "USB 调试（安全设置）"; Ethernet tethering on `eth0` gave
  `10.136.48.83/24` and camera DHCP `10.136.48.203`; Chinese scan/preview worked; one
  continuous recording captured a real day→night switch with RGB/NIR/AUTO read-backs
  0/1/2; 266 frames / 17.78 s with 2 single-frame PTS gaps. See
  `../research/evidence/phone-main/`.


### Experimental hardware-decoded preview (Media3) — prototype only

- `HardwarePreviewActivity` (exported, experimental) uses Media3 1.6.1 with
  `RtspMediaCodec` hardware decode. Verified on REDMI K100 Pro Max:
  `c2.qti.avc.decoder` initialized, first frame rendered.
- Camera SDP advertises an empty `sprop-parameter-sets=`; `RtspSdpProxy` (loopback)
  injects the real SPS/PPS, fixes `profile-level-id` to `4d002a`, and rewrites
  control URLs to localhost so Media3 can parse the stream (RTP/TCP passthrough).
- Recursive-clock latency: **0.40 s** (3 frames: 0.422/0.400/0.384) vs 0.80 s with
  LibVLC software decode. Evidence: `../research/evidence/hardware-decode/`.
- Not integrated into the production preview/recording flow yet; recording still uses
  VLC sout. Prototype APK: `dist/PocketStream-EZVIZ-1.6-zh-hardware-prototype.apk`.


### v1.6.1-hw: hardware preview + recording integrated

- Main "进入预览/STREAM" now opens `HardwareFullscreenActivity`: Media3 1.6.1
  hardware decode (`c2.qti.avc.decoder`) through `RtspSdpProxy`; all overlay
  controls (RGB/NIR/AUTO, readback status, screenshot, latency HUD) are preserved.
- Default recording engine: `H264RtpRecorder` taps the same proxy RTP stream,
  depacketizes H.264 (single NAL/STAP-A/FU-A) and writes Annex B access units
  through `MediaMuxer` — no re-encode, one RTSP session, preview stays hardware
  decoded during recording. Video-only (no audio); starts at the next IDR.
- Fallback setting: "使用 VLC 兼容录像（备用）" (default off) uses
  `VlcStreamRecorder`, a headless LibVLC stream copy on a second RTSP connection;
  audio included, starts immediately. Verified camera supports two concurrent RTSP sessions.
- Final build: versionCode 7 / versionName 1.6.1-hw, 92 unit tests pass.
  Evidence: `../research/evidence/hardware-decode/`.


### 【已回档 / Rolled back】GOP pre-roll (zero-wait record start)

- `H264RtpRecorder` maintains a rolling cache of the current GOP (from the latest
  IDR, capped at 300 frames / 24 MB) while the preview runs. Pressing Record
  immediately writes that GOP as pre-roll and continues with live frames, so
  recording starts at the last IDR without waiting for the next one
  (`droppedBeforeKey=0`). The file can therefore begin up to one GOP (≈3.2 s on
  this camera, 48 frames) before the Record tap.
- Verified: `../../../research/evidence/hardware-decode/PS_Recording_20261230_154142_preroll_hw.mp4`
  (147 frames / 9.806 s, all decodable, real color→B/W transition at 6.27 s,
  one 0.134 s PTS gap).


> Rollback note (2026-12-30 15:44): the GOP pre-roll cache was removed at the user's request.
> `H264RtpRecorder` again starts at the next IDR after Record is pressed; APK
> `dist/PocketStream-EZVIZ-1.6.1-hw-zh-arm64-debug.apk` has SHA-256
> `dda347ad4f823651aa559053c32220750d6169aa11251e020d8b81d5fecdc052`.

### v1.6.2-wm: in-app camera watermark switches (local port 8000)

- The bottom-right timestamp and top-left "萤石云 EZVIZ" logo are burned into H.264 by the
  camera itself (OSD), so removing them from recordings requires camera-side OSD settings.
- Added to `EzvizLegacyProtocol`:
  - Timestamp OSD (`NET_DVR_PICCFG`): GET `0x110010` / SET `0x110011`, 1968-byte record,
    big-endian u32 `dwShowOsd` at `0x78C` (payload `u32be(1)` for GET, `u32be(1)+record` for SET).
  - Logo overlay (`NET_DVR_LOGO_OVERLAYCFG`): GET `0x113023` / SET `0x113024`, 36-byte struct,
    `byEnable` at byte 4 (same payload prefixing as above).
  - Each set does read-modify-write on the full record under a single login session, then a
    fresh GET verifies byte-for-byte equality (switches only report success after read-back).
- Settings drawer (萤石本地日夜控制 section) now has "显示时间水印（右下角）" and
  "显示 Logo 水印（左上角）" switches (**on = watermark visible**), a camera IP field, and a
  "读取状态" button. Switch positions sync from the camera; failures roll back and toast.
- Build: versionCode 8 / versionName `1.6.2-wm`, 95 unit tests pass.
  APK: `dist/PocketStream-EZVIZ-1.6.2-wm-zh-arm64-debug.apk`
  (SHA-256 `9477c803cadc0cefa9171bdcb07e6785c7a461c375dc8548937edb72312a5b80`).
  Verified on the main phone via UI taps; evidence in `../research/evidence/osd/`.

### v1.6.3-ptz / v1.6.4-ptz: local PTZ cross pad and bottom-right layout

- Local port-8000 PTZ (`NET_DVR_PTZControlWithSpeed_Other`): command `0x030203`,
  frame family `0x63000000`, 28-byte body = `ipWord + sessionId + 8 zero bytes +
  u32(channel) + i32(signedCmd) + u32(speed)`; direction codes UP=21, DOWN=22,
  LEFT=23, RIGHT=24; STOP uses `-(cmd+1)` (e.g. LEFT stop = -24); auth uses zero
  6-byte mask seed and addend = session word (`addendDelta = 0`). Implemented as
  `PtzDirection`, `EzvizPtzSession`, `openPtzSession`, `buildPtzBody`,
  `ptzSignedCommand` in `EzvizLegacyProtocol.kt`.
- Fullscreen preview (`HardwareFullscreenActivity`) now shows a cross pad in the
  **bottom-right corner** with a center speed button (`速1`–`速7`, default 4).
  Press-and-hold rotates, release stops; each press runs one sequential IO
  coroutine (START with ACK check → wait for release signal or 5 s timeout → STOP
  with ACK check and 3 retries). `ACTION_CANCEL`, `onStop` and `onDestroy` also
  stop; a failed START immediately sends STOP; `onStop` falls back to a
  process-level `stopAllBestEffort` so the motor cannot be left turning.
- **v1.6.4-ptz layout**: Screenshot button on top, Record button below it, both
  stacked right-aligned directly above the PTZ pad in the bottom-right corner
  (left side of the bottom bar is now free; RGB/NIR/AUTO stay centered).
- **v1.6.5-ptz layout**: the PTZ pad stays bottom-right with a fixed 146dp width
  (prevents long status text from stretching the container); Screenshot (top) and
  Record (bottom) are stacked to the **left** of the pad; AUTO / RGB / NIR move to
  the right-side vertical column above the pad, ordered AUTO → RGB → NIR from top
  to bottom. Status text is single-line/ellipsized inside the pad width; detailed
  PTZ errors go to Toast while the inline label shows a short retry hint.
  A debug-only `app/src/debug/AndroidManifest.xml` exports `HardwareFullscreenActivity`
  for `am start` UI verification; release remains `exported="false"`.
- Build: versionCode 11 / versionName `1.6.5-ptz`, 97 unit tests pass.
  APK: `dist/PocketStream-EZVIZ-1.6.5-ptz-zh-arm64-debug.apk`
  (SHA-256 `1ecfd14812f7912edd720b10f2ef4575ab38a28c6f60a838824506c6626c2f9e`).
  Evidence: `../research/evidence/ptz/`.
