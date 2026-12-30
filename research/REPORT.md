# 萤石 CS-C6CN-3B2WFR 本地日夜切换与 PocketStream Android 移植报告

日期：2026-12-30　设备：CS-C6CN-3B2WFR，固件 V5.2.7 build 200109，SADP 序列号 `CS-C6CN-3B2WFR0120190222CCCHC69634868`，直连地址 `169.254.31.179/16`。本报告只记录实测结果与限制；所有写入均为相机本地日夜模式字节，测试结束已恢复初始配置（AUTO）且整条 152 字节配置记录与初始一致。

## 1. 五个仓库审查结论（源码、许可证、实际功能）

仓库已浅克隆于 `research/repos/`（保留 upstream 未改动）。

| 仓库（commit） | 许可证 | 实际能力 | 对本项目的价值 / 不采用原因 |
|---|---|---|---|
| **RustRunner/PocketStream** (`e693bb9`) | **GPL-3.0** | Android 8+ Kotlin + LibVLC 3.5.1；USB/以太网 tethering 发现、RTSP/UDP 实时预览、截图、`sout=duplicate{display,std{mux=mp4}}` 本地录制、RTSP 重推流、VPN 地址选择；~3.5k 行，单元测试齐备 | **选为 Android 底座**：已有真实 RTSP 预览与“同流录制”能力；改动集中在 `FullscreenVideoActivity` 与设置抽屉，无需重写取流/录像 |
| solvaris-studio/camora (`03bb3a1`) | Apache-2.0 | Android 8+ Compose + Media3/ExoPlayer；多摄像头、RTSP/ONVIF、UVC 采集卡、MediaMuxer 录制、移动侦测、HLS/DLNA/Chromecast 输出，体量大 | 功能强但更重、无本地萤石日夜控制；若需 ExoPlayer 精确时间戳/多路采集可作后续参考 |
| **RenierM26/pyEzvizApi** (`d21d7f6`, v3.1.0) | **Apache-2.0** | Python 云端 API + **纯 Python HCNetSDK 8000 端口客户端**：`HcNetSdkPurePythonClient.camera_param_config()`、`set_camera_day_night_mode()`（1067/1068，字节 72）、能力集、RTSP 服务开关、回放/告警等 | **协议参考与 PC 验证工具**；但其 `login()` 强制要求“128 字节 RSA 挑战 + 64 字节 password_seed”的新固件格式，本机 V5.2.7 只返回 128 字节挑战，直接调用报 `login challenge response is truncated`，需补充旧固件分支 |
| JurajNyiri/pytapo (`a303bd4`) | MIT | TP-Link Tapo 摄像头本地 API（加密 JSON、PTZ、录像下载、SPAKE2+ 登录） | 仅 Tapo，协议与萤石不兼容，不适用 |
| OpenIPC/majestic-webui (`d034c26`) | MIT | OpenIPC/Majestic 固件的 Web 管理界面（预览、ISP、IRCUT、PTZ 等），运行在已刷 OpenIPC 的网络上 | 面向 OpenIPC 固件，不适用于原厂萤石；仅作 IRCUT/图像参数概念参考 |

## 2. 兼容性验证：旧固件的 8000 端口登录与日夜控制

### 2.1 发现过程（全部使用自有设备与合法设备验证码）

1. PC 加临时副地址 `169.254.31.178/16` 后，相机 554/8000/9010/9020 可达；SADP 读到型号与序列号。
2. 直接用 pyEzvizApi 3.1.0 纯 Python 客户端：相机对登录首帧返回 144 字节（16 字节头 + **128 字节 RSA 挑战**，无 64 字节 seed），pyEzvizApi 抛 “login challenge response is truncated”。
3. 为取得旧固件真实认证格式，用官方 **HCNetSDK Win64**（`research/repos/extra/ch-hcnetsdk` 的厂商原版 DLL，V5.3.1.22）经本机 TCP 代理登录相机，并用“替换 RSA 公钥中转挑战”的方式记录 SDK 自己的第二帧证明与后续命令帧（`evidence/legacy_login_capture*.json`、`evidence/sdk_win_mitm*_frames.jsonl`）。**未反编译任何厂商二进制**，只观察本机自有流量。
4. 由实测向量还原旧固件协议（挑战 `f6c009b0…`、`0d3299d8…`、`e5202114…` 三次登录交叉验证）：
   - 第二帧证明：`primary = HMAC-MD5(challenge_ascii, username)`（零填充到 32 字节，16 字节值），`secondary = HMAC-MD5(challenge_ascii, password)[0:16]`。**旧固件不哈希密码，也不带 seed**。这解释了我第一次用 `sha256(user+password)` 猜测失败（仅 1 次失败尝试）。
   - 登录首/次帧 20 字节前缀：`05013d4b00000001` + 反向 IPv4 + `183d2dd1cc020f00`。
   - 控制帧：每命令新建 TCP；`body = 反向 IPv4(4) + session_id(4) + 183d2dd1 + cc02 + channel(2, BE) + payload`；`family=0x63000002`；auth word = 4 轮 AES 折叠 + `(session_word - 0x4CD)`，其中信道掩码种子 6 字节 `183d2dd1cc02`（与 pyEzvizApi 的零掩码不同）。读出命令 ID `0x111096`，写入 `0x111095`。
   - 以上在 `tools/legacy_client.py` 实现为纯 Python 客户端，无厂商 DLL、无云端；`1067` 读取结果与厂商 SDK 读出并回写的 152 字节负载逐字节一致（`evidence/legacy_login_capture3.json` 期间抓到的 SET 负载 == 本客户端读出的记录）。
5. 以 `tools/test_noop_write.py` 做同值 1068 写入验证：相机应答 `(16,1,1,0)`，回读一致（0.59 s）。

### 2.2 主动日夜切换实测（纯 Python 协议客户端 + 连续 RTSP 录像）

相机支持主动切换。模式字节 72：`0=Day(彩色)`、`1=Night(黑白)`、`2=Auto`。两次测试均在同一 RTSP 会话内、单文件连续录制，测试后恢复 AUTO。

| 测试 | 录像 | 帧数/时长 | 命令与回读 | 画面结果 |
|---|---|---|---|---|
| 测试 1 `evidence/daynight_switch/` | `recording.mkv` | 799 帧 / 53.4 s | AUTO(2) → DAY(0)→0 → NIGHT(1)→1 → AUTO(2)→2，全部回读成功 | DAY（原本就是彩色）无可见变化；NIGHT 在帧 362（24.15 s）由彩色转黑白（chroma 12.9→1.83→0.44→0.04，过渡帧保留）；恢复 AUTO 后 13 s 内仍黑白 |
| 测试 2 `evidence/daynight_switch2/` | `recording.mkv` | 747 帧 / 50.2 s | 起始画面黑白/AUTO → DAY(0) 帧 106（7.14 s）转彩色（chroma 6.59→7.54→…→13.48）→ NIGHT(1) 帧 330（22.21 s）转黑白 → DAY(0) 帧 528（35.49 s）转彩色（chroma 5.44→…）→ AUTO(2) 回读 2，画面保持彩色至结束 | **双向真实过渡帧均保留在同一录像中**；无重连/中断，切换附近出现少量 ~0.133 s（约 2 倍帧间隔）的 PTS 间隔，属相机切换时的真实时间戳特征 |

- 机械 IR-CUT 位移、近红外光谱响应与红外补光状态**未做独立物理/光谱验证**；这里证明的是相机在 Day/Night 模式下输出的真实彩色/单色成像切换（非软件滤镜）。
- Auto 行为：在本房间光照下，强制 NIGHT 后切回 AUTO 会长时间保持黑白（Auto 回升阈值/滞回）；`DAY → AUTO` 可恢复“配置 AUTO 且画面彩色”的初始状态，测试结束时已用该方法恢复并核对整条配置记录 == 初始基线。
- 工程实现见 `research/tools/legacy_client.py`、`ezviz_legacy_patch.py`、`daynight_switch_test*.py`、`analyze_switch_video.py`。

## 3. Android 端移植（PocketStream-EZVIZ）

工程：`PocketStream-EZVIZ/`（从 PocketStream 复制，保留 GPL-3.0 与 LICENSE；upstream 仓库未改动）。

### 3.1 代码改动

- 新增 `app/src/main/kotlin/com/pocketstream/app/ezviz/EzvizLegacyProtocol.kt`：纯 Kotlin/JVM 实现上述旧固件协议（RSA-1024 生成与 PKCS#1 DER、PKCS#1 v1.5 解密、HMAC-MD5、4 轮 AES auth word、登录、1067 读、1068 整记录写、`setDayNightMode` 写后回读校验），无 Android 依赖、无厂商 `.so`、无云端。
- `FullscreenVideoActivity.kt` + `res/layout/activity_fullscreen_video.xml`：预览页底部中间新增 **RGB / NIR / AUTO** 三个按钮与状态文字（如 `EZVIZ mode: NIR (readback 1)`）。点击后：
  - 校验设置中是否有设备验证码；在 `Dispatchers.IO` 经 `resolveLocalIp()` 取本机出接口地址 → 登录 → 读 152 字节 → 改写字节 72 → 写回 → 再读并逐字节比对；仅当回读匹配才显示成功，否则显示失败原因。
  - **完全不触碰 `mediaPlayer`/LibVLC**（不 stop/pause/重设 media），因此录像期间切换不会中断 RTSP 流，录像继续写入并保留相机输出的真实过渡帧。
- `PreferencesManager.kt` + `SettingsDrawerFragment.kt` + `nav_drawer_settings.xml` + `strings.xml`：设置抽屉新增 "EZVIZ LOCAL DAY/NIGHT CONTROL"：设备验证码（仅存 `EncryptedSharedPreferences`，不打印、不上传）、本地 SDK 端口（默认 8000）。RTSP 路径选 `Custom…` 填 `/h264_stream`。
- `app/build.gradle.kts`：`buildConfig = false`，手写 `src/debug|release/kotlin/.../BuildConfig.kt`（本机 PyCharm JBR 缺 jlink，替换为 OpenJDK 21 后其实也可改回；保持与现有工作区一致的 jlink-free 方式）。
- 新增 `app/src/test/kotlin/com/pocketstream/app/ezviz/EzvizLegacyProtocolTest.kt`（7 个测试）：SADP 抓包得到的 3 组登录/命令向量（auth word 逐位匹配）、HMAC-MD5 证明、RFC 2202 向量、PKCS#1 DER 长度/结构、登录帧布局、模式常量。

### 3.2 构建与测试

- 环境：OpenJDK 21（`C:/RGBT/jdk/jdk-21`，AGP `JdkImageTransform` 需要 jlink）、Android SDK platform 35/build-tools 35.0.0、Gradle 8.9、AGP 8.7.3、Kotlin 1.9.20；通过 ASCII junction `C:/RGBT/link` 运行以避免非 ASCII 路径的 Gradle worker 问题。
- 命令：`gradlew.bat --no-daemon :app:testDebugUnitTest :app:assembleDebug -PsplitByAbi=true`
- 结果：**BUILD SUCCESSFUL**；**92 个单元测试全部通过（0 失败，0 跳过）**，其中 7 个为本次新增协议向量测试（日志：`PocketStream-EZVIZ/evidence/gradle-test-build.log`、`gradle-split-build.log`）。
- 产物：`PocketStream-EZVIZ/dist/PocketStream-EZVIZ-1.5-arm64-debug.apk`（51,288,432 B，SHA-256 `03d3c2341b565f4310aafdeb38e7eeb8f88c88e5cc7428c241506900e2c489ab`，v2 签名验证通过；debug 签名，x86_64/armeabi-v7a 版本在 `app/build/outputs/apk/debug/`）。

### 3.3 模拟器 + 真实相机端到端验证（非最终真机/OTG 验收）

条件：MuMu Player 12（Android 12，x86_64，1280×720），模拟器经主机 NAT 可直接访问 `169.254.31.179`（模拟器内 ping 与 8000/554 端口均通）；安装 debug APK，在 App 设置抽屉里输入 RTSP 用户名/密码与设备验证码（加密存储），直接启动 FullscreenVideoActivity 播放真实 `/h264_stream`。证据在 `research/evidence/android-emulator/`。

- 预览：真实 1080p 彩色画面正常（LibVLC）。
- 录像中依次点击按钮，logcat 记录：
  - 13:02:02.726 开始录制 `PS_Recording_20261230_130202.mp4`；13:02:03.106 流就绪；
  - 13:02:06.231 请求 RGB → 13:02:07.079 回读验证 `mode=0`；
  - 13:02:11.713 请求 NIR → 13:02:12.271 回读验证 `mode=1`（截图 `emu_after_nir.png` 显示真实黑白画面、状态 `NIR (readback 1)`、计时 00:16、Stop 可见）；
  - 13:02:28.890 请求 AUTO → 13:02:29.434 回读验证 `mode=2`；
  - 13:02:36.377 停止并保存（2,039,558 B）。
- 录像分析（`video_analysis.json`）：492 帧 / 32.841 s / 中位帧间隔 66.7 ms；0–9.325 s 彩色（chroma 12.49–12.85），帧 140（9.380 s）chroma 1.667 为过渡帧、帧 141 起为黑白（0.027）并持续到结束；切换期间录像为同一连续 MP4，未中断。
- 如实记录的问题：该 LibVLC `sout` 录制存在 7 处 PTS 异常（2.807 s +0.131、3.139 s +0.462、4.201 s 0、7.988 s +0.126、8.564 s +0.214、9.178 s 0、11.435 s +0.134），不是无丢帧/无重复时间戳的科研级码流；真实过渡帧存在，但时间戳不完美。PC 端 ffmpeg 流复制录制的 PTS 质量更好（仅切换附近 2–7 处 ~0.13 s 间隔）。
- 测试后相机配置已恢复 AUTO 且画面恢复彩色（用 DAY→AUTO 恢复，记录与基线逐字节一致）。


### 3.4 目标真机 + Type-C 转 RJ45 + 以太网共享实测（2026-12-30 13:45–13:47）

条件：realme RMX3560（Android 14，arm64-v8a，1080×2412），单 Type-C 口先用 USB 完成安装/配置，再切到**无线 ADB（Wi‑Fi `i-Star`，10.19.105.130:5555）**腾出 Type‑C 插转网口；相机网线接 Type‑C 转 RJ45 转换器。数据链路不经过电脑/服务器/云端（电脑只通过 Wi‑Fi ADB 观察与拉取文件）。

- **网络**：插上转接器后 Android 识别 `eth0`（MAC ec:1a:c3:5f:77:0e），最初只有 IPv6 link-local、无 IPv4；在手机 **设置 → 网络共享 → 以太网网络共享** 打开开关后，手机 `eth0 = 192.168.127.59/24`，相机通过 Android DHCP 获得 `192.168.127.203`（MAC 44:47:cc:1e:ac:aa，同一台相机）。手机内 ping 与 TCP 554/8000 均可达。
- **App 流程**：主界面显示 `Ethernet tethering active` → 点 **CONNECT**，约 11 s 扫完 192.168.127.0/24，`Device connected`、Camera IP `192.168.127.203`、源 `rtsp://192.168.127.203:554/h264_stream` → 点 **STREAM** 进入全屏真实预览（`research/evidence/phone-real/phone_fs.png`）。
- **录像中切换**：13:45:51.484 开始录制 → 13:45:55.560 RGB 请求、13:45:56.203 回读 `mode=0` → 13:46:01.963 NIR 请求、13:46:02.639 回读 `mode=1`（截图 `phone_after_nir.png`：真实黑白画面、计时 00:17、Stop 可见、状态 `EZVIZ mode: NIR (readback 1)`）→ 13:46:10.056 AUTO 请求、13:46:10.704 回读 `mode=2`（截图 `phone_after_auto.png`，计时 00:25，室内光下画面保持黑白）→ 13:46:18.763 停止并保存 `PS_Recording_20261230_134551.mp4`（3,028,004 B，`/sdcard/Pictures/PocketStream/`）。Stop 后播放器才正常重启预览（日志 13:46:18.610 `stream ready`），切换期间无重启/中断。
- **录像分析**（`research/evidence/phone-real/video_analysis.json`，`-fps_mode passthrough` 对齐）：**387 帧 / 25.794 s / 中位帧间隔 66.7 ms（~15 fps），H.264 1920×1080 + AAC**；帧 0–163（0–10.860 s）彩色；**帧 164（10.926 s）chroma 2.36 为过渡帧**，帧 165（10.993 s）0.454，其后至帧 386 为黑白（共 223 帧）。NIR 命令完成于录制开始后约 11.1 s，与视频过渡时间一致；同一 MP4 覆盖 RGB/NIR/AUTO 三次切换。
- **PTS 质量（如实）**：LibVLC `sout` 封装在切换/命令附近存在 9 处 PTS 重复或间隙：0.235 s@3.643、0@4.212、0@4.368、0.216 s@10.026、0@10.643、0@10.803、0.133 s@11.252、0.196 s@18.050、0@18.647；MP4 声明 r_frame_rate 60000/1001 而实际约 14.9 fps。真实过渡帧在，但不是每帧时间戳都完美。
- **恢复**：预览态下点 RGB（13:47:11.024 回读 0）→ AUTO（13:47:20.130 回读 2），`phone_restore_auto.png` 显示彩色画面与 `EZVIZ mode: AUTO (readback 2)`，相机恢复初始状态（AUTO+彩色）。
- 证据：`research/evidence/phone-real/`（录像、日志、截图、分析 JSON、README）。

### 3.5 预览延迟专项（v1.6，2026-12-30 14:09–14:33）

- **现象**：用户反馈预览比真实动作慢约 1–2 s。原因：PocketStream 默认 VLC `network-caching=1000 ms`、`live-caching=500 ms`，且时钟抖动/同步平滑开启；另 VLC 日志显示本机 MediaCodec（`c2.mtk.avc.decoder`）打开后立即关闭，回退到 **ffmpeg 软解（6 帧线程）**。
- **改动**：缓存降为 150/150 ms，`clock-jitter=0`、`clock-synchro=0`、`drop-late-frames`，所有预览/录像/重连路径统一走 `VlcOptions.Media.addLowLatency`；并在预览页加入隐藏毫秒时钟 HUD（长按 “EZVIZ mode” 状态行开关）用于客观测量。
- **实测方法**（`research/evidence/latency/README.md`）：手机屏幕正对相机，预览中嵌套前一刻的 HUD，同一截图读取 `NOW 当前` 与 `嵌套 HUD` 差值；分辨率受 15 fps 帧间隔限制（±70 ms）。
- **结果（同一方法，各 4 帧）**：
  - 旧默认缓存 1000/500：1.492 / 1.507 / 1.414 / 1.422 s，中位 **1.46 s**；
  - 最终 v1.6（150/150 + 时钟关闭 + TCP + 音频）：0.827 / 0.813 / 0.759 / 0.792 s，中位 **0.80 s**（另一组保持姿态 0.93–0.98 s）。
  - 其余测试均未优于最终方案：缓存 60 ms（0.97–1.08 s）、UDP（1.00 s）、`--no-audio`（1.04–1.06 s）、单解码线程（0.86–1.13 s 波动）、LibVLC 3.6.5/3.7.8（MediaCodec 仍回退 ffmpeg 软解）。
- **录像回归**（150/150 版本，`research/evidence/phone-real/PS_Recording_20261230_135633_lowlat.mp4`）：315 帧 / 21.08 s；彩色→黑白切换于 8.872 s，保留过渡帧（chroma 2.415）；仅 2 处单帧 PTS 间隙（9.07 s、10.54 s），较旧版 9 处异常改善；RGB/NIR/AUTO 均回读验证。
- **结论与边界**：1–2 s 延迟降到约 0.8–1.0 s（实测降低约 0.65 s，约 44%）。剩余延迟主要来自相机 15 fps/1080p H.264 采集编码管线与 VLC 在本机只能软解；若需进一步压到 <0.5 s，需要换硬件解码播放器路径（Media3/ExoPlayer 或修复 VLC MediaCodec）或调整相机码流参数，不是当前缓存参数能解决。
- 交付 APK：`PocketStream-EZVIZ/dist/PocketStream-EZVIZ-1.6-arm64-debug.apk`（v1.6-ezviz，92 项单测全过）；证据：`research/evidence/latency/`、`research/evidence/phone-real/`。

### 3.6 界面汉化与主力机实测（2026-12-30 14:39–14:54）

- **汉化**：新增 `app/src/main/res/values-zh-rCN/strings.xml`（全部主界面/设置/错误/关于字符串），全屏预览页硬编码提示、HUD 前缀与状态文本改为中文；应用名“PocketStream 采集”。构建为 `PocketStream-EZVIZ-1.6-zh-arm64-debug.apk`（SHA-256 `4a24bff6...d0f2`，92 单测通过，versionCode 6 / versionName 1.6-ezviz）。
- **主力机**：REDMI K100 Pro Max（M098FE，Android 17，arm64-v8a，1200×2608）。小米需在开发者选项开启“USB 安装”“USB 调试（安全设置）”后 APK 才能安装；装好后切无线 ADB（`192.168.137.43:5555`，PC 热点）腾出唯一 Type-C 口；插 Type-C 转 RJ45 后在“个人热点 → 以太网络共享”开启共享，`eth0=10.136.48.83/24`，相机 DHCP 到 `10.136.48.203`（MAC 44:47:cc:1e:ac:aa），ping 1.075 ms，TCP 554/8000 通。
- **实测**：App 中文界面正常，扫描到相机，预览真实 1080p 画面正常；录像中 RGB→NIR→AUTO 回读 0/1/2 全部成功；`PS_Recording_20261230_145229.mp4` 为 266 帧 / 17.778 s，彩色→黑白于 8.171 s，仅 2 处单帧 PTS 间隙（0.133 s）；之后 RGB→AUTO 恢复彩色与 AUTO 回读 2。本次切换未采到部分混合过渡帧（chroma 13.46→0.00 直接跳变），但同一条流未中断且切换真实生效。
- 证据：`research/evidence/phone-main/`（预览与恢复截图、录像、logcat、分析 JSON、README）。

### 3.7 硬件解码预览原型（Media3/ExoPlayer，2026-12-30 15:00–15:10）

- **动机**：LibVLC 在主力机（SM8850）与旧机（天玑）上尝试 MediaCodec 后立即关闭并回退 ffmpeg 软解 6 线程。
- **原型**：新增 `HardwarePreviewActivity` + `androidx.media3:media3-exoplayer(-rtsp):1.6.1`。相机 SDP 的 `sprop-parameter-sets=` 为空导致 Media3 报 `empty sprop value`；加入回环代理 `RtspSdpProxy`：在 DESCRIBE 的 SDP 中注入从录像 avcC 提取的真实 SPS/PPS（`Z00AKpWoHgCJ+WbgICAgQA==,aO48gA==`）、把 `profile-level-id` 改为实际 `4d002a`、重写 control 地址为 `127.0.0.1`，RTP/TCP 原样转发；音频轨道关闭。`DefaultLoadControl(200,1000,100,100)`。
- **结果**：日志确认 `video decoder initialized: c2.qti.avc.decoder`、`first frame rendered`，真实 1080p 预览正常（`research/evidence/hardware-decode/preview_hardware.png`）。同一递归时钟法 3 帧延迟：0.422 / 0.400 / 0.384 s，中位 **0.400 s**，较 VLC 软解版 0.80 s 再降约 0.4 s（相比原始默认版 1.46 s 降约 1.06 s）。
- **限制**：仅预览原型，录像仍走原 VLC sout 链路；`HardwarePreviewActivity` 为 `exported=true` 仅用于实验；未集成到正式预览 UI/模式按钮；低缓存下有周期性“缓冲中/播放中”状态切换（画面连续）；未做硬解版录像与双路并发验证。
- APK：`PocketStream-EZVIZ/dist/PocketStream-EZVIZ-1.6-zh-hardware-prototype.apk`（SHA-256 `6ba480c8...e1c2`）；源码：`HardwarePreviewActivity.kt`、`RtspSdpProxy.kt`。

### 3.8 正式集成：硬解预览 + 硬解直录（默认）/ VLC 备用录像（2026-12-30 15:11–15:36）

- **正式 APK**：`PocketStream-EZVIZ/dist/PocketStream-EZVIZ-1.6.1-hw-zh-arm64-debug.apk`（SHA-256 `8c0df051...078c`，versionCode 7 / 1.6.1-hw，92 单测通过）。
- **预览**：主界面「进入预览」改为 `HardwareFullscreenActivity`（Media3 1.6.1 硬解 `c2.qti.avc.decoder` + 回环 SDP 代理）；中文界面、RGB/NIR/AUTO 按钮、回读状态、截图、延迟 HUD 均保留。实验性 `HardwarePreviewActivity` 已移除。
- **路线 2（默认，全线替换）**：`H264RtpRecorder` 从代理同一路 RTP 取流，RFC 6184 解包（单 NAL / STAP-A / FU-A）→ Annex B 访问单元 → `MediaMuxer`（**不重新编码**）。录像期间预览不中断、无需第二路 RTSP、不经过 LibVLC。实测 `PS_Recording_20261230_153016_hw.mp4`：H.264 Main@4.2 1920x1080 15fps，328 帧 / 21.946 s，328 帧全部可解码，仅 2 处单帧 PTS 间隙（0.134 s）；录像内 10.139 s 真实彩色→黑白过渡帧（chroma 1.273）；开始录像等待下一 IDR 约 0.45 s（丢弃 6 帧）。**录像无音频**（仅视频）。
- **路线 1（备用）**：设置新增「使用 VLC 兼容录像（备用）」开关（默认关闭）。开启后 `VlcStreamRecorder` 用独立无界面 LibVLC 流拷贝到 MP4，相机第二路 RTSP（实测相机支持两路并发），预览仍为硬解。实测 `PS_Recording_20261230_153238_vlc_route1.mp4`：H.264+AAC，403 帧 / 27.08 s，4 处单帧 PTS 间隙，切换画面真实生效（10.67 s 黑白→彩色等）。
- 证据：`research/evidence/hardware-decode/`（含 README、两段录像、分析 JSON、硬件预览截图）。手机已恢复彩色 + AUTO（回读 2），默认引擎=硬解直录，预览已打开。

### 3.9 【已回档】GOP 预缓存（零等待起录，2026-12-30 15:38–15:43）

- `H264RtpRecorder` 在非录像/录像期间都维护最近一个 GOP 的 AU 缓存（从最近 IDR 起，上限 300 帧 / 24 MB）。
- 按下「录制」时立即将缓存 GOP 写成 pre-roll 并继续写实时帧，**不再等待下一个 IDR**（本次 `droppedBeforeKey=0`，pre-roll=48 帧）。
- 实测 `PS_Recording_20261230_154142_preroll_hw.mp4`：147 帧 / 9.806 s，全部可解码，Main@4.2，1 处单帧 PTS 间隙，6.27 s 处真实彩色→黑白过渡帧。该相机 GOP≈48 帧（约 3.2 s），故文件从录制键前最近 IDR 开始，录像时长 = 界面计时 + 预录（≤1 个 GOP）。
- **已回档**：15:44 按用户要求移除预缓存，恢复为按下录制后等下一个 IDR 起录；回档后实测 `droppedBeforeKey=20`、无 pre-roll 日志。当前 APK（同一路径）：SHA-256 `dda347ad4f823651aa559053c32220750d6169aa11251e020d8b81d5fecdc052`。

### 3.10 画面水印（右下时间 / 左上 Logo）关闭与 App 内开关（v1.6.2-wm，2026-12-30 15:58–16:38）

- **水印来源**：左上角「萤石云 EZVIZ」与右下角日期时间均由相机在编码 H.264 前烧录进码流（OSD），不是 App 叠加。硬解直录为码流透传，因此必须在相机端关闭 OSD 才能让预览与录像同时不带水印。
- **时间 OSD（PICCFG dwShowOsd）**：8000 端口 GET `0x110010` / SET `0x110011`（`control()` 常规 `183d2dd1cc02` 掩码前缀，payload 分别为 `u32be(1)` 与 `u32be(1)+1968B` 整条记录）。记录长 `0x7B0`=1968 B，首 4 字节为大端长度 `0x7B0`，`dwShowOsd` 为大端 u32 位于偏移 `0x78C`（值 0/1）；SET 应答头 `(16,1,1,0)`。真机写入 `dwShowOsd=0` 后仅第 1935 字节由 1 变 0，整条回读一致。
- **Logo 叠加（NET_DVR_LOGO_OVERLAYCFG）**：先用官方 Win64 HCNetSDK（3234/3235）经「PC 代理改声明 IP→adb 中继（手机 `nc`）→相机」抓到线上命令号 **GET `0x113023` / SET `0x113024`**。再用自有 `legacy_client`（`LEGACY_CTRL_MASK` 前缀）实测：GET payload `u32be(1)` 返回 36 B 大端结构（`00000024` 长度，`byte[4]=byEnable` 为开关，坐标 x=16/y=24，尺寸 160×60），SET payload `u32be(1)+36B` 应答头同为 `(16,1,1,0)`。写入 `byEnable=1→0` 与 `0→1` 回读全部一致。
- **已移植进 App（纯本地，无需电脑/云端）**：
  - `EzvizLegacyProtocol.kt` 新增 `readWatermarks`（单次登录读两项，返回 `WatermarkState`）、`read/setTimestampWatermark`、`read/setLogoWatermark`。每次写操作复用同一次登录会话完成读-改-写-回读，并校验整条记录逐字节一致（登录带 3 次重试，规避相机 8000 偶发 TCP 重置）。
  - 设置抽屉萤石分区新增「显示时间水印（右下角）」「显示 Logo 水印（左上角）」两个开关（**开=显示水印**），相机 IP 输入框（默认取首页扫描到的 IP 或上次保存 IP）与「读取状态」按钮；开关状态从相机回读同步，写入失败自动回滚并提示，打开抽屉自动同步。相机 IP 仅存于普通偏好 `ezviz_last_host`，验证码仍只存加密偏好。
- **主力机实测（REDMI K100 Pro Max，App UI 操作）**：
  - 初始两项均为关闭 → 开启时间水印 → 开关回读 true，预览右下出现 `2026-12-30 16:33:26`（`preview_ts_on_logo_off.png`）。
  - 开启 Logo 水印 → 两开关回读均 true，预览左上出现萤石云 EZVIZ、右下时间同时在（`preview_both_on.png`）。
  - 再用 App 依次关闭两项 → 开关回读均 false 并提示「已写入相机并回读确认」（`app_switches_both_off.png`），重新进入预览截图确认**左上 logo 与右下时间均消失**（`preview_both_off_final.png`）。当前相机保持在两项关闭状态。
- **构建与交付**：versionCode 8 / `1.6.2-wm`，95 个单元测试通过（新增 PICCFG/logo 偏移与回写纯函数测试 3 项）。APK：`PocketStream-EZVIZ/dist/PocketStream-EZVIZ-1.6.2-wm-zh-arm64-debug.apk`，SHA-256 `9477c803cadc0cefa9171bdcb07e6785c7a461c375dc8548937edb72312a5b80`，已覆盖安装至主力机（保留加密验证码）。证据目录：`research/evidence/osd/`。

### 3.11 本地 PTZ 云台控制与预览页十字方向键（v1.6.3-ptz / v1.6.4-ptz，2026-12-30 16:45–17:27）

- **能力确认**：CS-C6CN-3B2WFR 支持纯本地 8000 端口 PTZ（上/下/左/右），不影响 RTSP 预览/录像，无云端依赖。手机本机 `app_process` Java 原生 Socket 实测四方向 START/STOP 均一次返回 `(16,1,1,0)`；水壶盖质心跟踪：左转场景右移（瓶盖 x 1220→1776→2220）、右转场景左移回位（→1745→1191，初始 1220）、上仰瓶盖下移出画、下俯回画面（y≈802），确认方向正确、停止生效。
- **协议**：命令 `0x030203`，`family=0x63000000`（不同于配置命令的 `0x63000002`），body 28 字节 = `ipWord(4)+sessionId(4)+8×00+u32be(channel)+i32be(signedCmd)+u32be(speed)`；`authWord(sessionId, authSeed, 0x030203, challenge, addendDelta=0, maskSeed=6×00)`。方向码 上21/下22/左23/右24，速度 1–7；STOP 编码 `-(cmd+1)`（左停 `0xffffffe8`）。同一登录 session 可跨多条独立控制 TCP 连接复用。
- **App 实现**：`EzvizLegacyProtocol` 增 `PtzDirection`、`EzvizPtzSession`、`openPtzSession`、`buildPtzBody`、`ptzSignedCommand` 等；`HardwareFullscreenActivity` 增十字方向键与速度键（`速1`–`速7`，默认 4）。按住转、松开停：每按对应一条后台 IO 协程顺序「START（ACK 校验）→等待松开信号/5 秒超时→STOP（ACK 校验，3 次重试）」；`ACTION_CANCEL`、`onStop`、`onDestroy` 均急停，START 失败立即补发 STOP，`onStop` 另有进程级 `saveScope` 兜底 `stopAllBestEffort`。
- **布局（v1.6.4-ptz，versionCode 10）**：右下角放十字方向键，其上方竖排「录制」，再上方「截图」（截图在上、录制在下、两个按钮都在方向键上方），均靠右；底部居中 RGB/NIR/AUTO 保持不变。
- **真机验证**：97 个单测全部通过（新增 PTZ body 字节、停止码、鉴权向量 `0xa0b461ba` 测试）；主力机 App UI 实测速度切换 `速4→速5→速4`、按住左转 1.5 秒画面 MAD 52.19、松开后状态「云台已停止（松开）」且静止两帧 MAD 3.01（已停稳；另一次右转测试期间画面内有人手移动导致帧差偏高，背景未变），上/下/右按键均正常启动并停止。APK：`PocketStream-EZVIZ/dist/PocketStream-EZVIZ-1.6.4-ptz-zh-arm64-debug.apk`，SHA-256 `b0d07f20c7569b5c27107e9e319d9f83eb36e4aa82afedd2205a2b22abcd6624`。证据：`research/evidence/ptz/`。
- **v1.6.5-ptz 布局调整（versionCode 11）**：方向键保持右下角；截图（上）/录制（下）移至方向键左侧竖排；AUTO/RGB/NIR 移至原截图录制位置右侧竖排（上→下 AUTO、RGB、NIR）。修复状态文字变长撑宽方向键容器导致控件漂移的 bug（容器固定 146dp、状态栏单行限宽、错误状态短文案）。真机坐标验证全部通过（pad [1861,643..2299,1158]、截图 [1501,846..1831,990]、录制 [1501,1014..1831,1158]、模态列 [1969,145..2299,613]），按住左转 MAD 54.89 且松开即停，AUTO 回读 2 正常。新增 debug-only Manifest 导出预览页便于 UI 验证。APK：`PocketStream-EZVIZ/dist/PocketStream-EZVIZ-1.6.5-ptz-zh-arm64-debug.apk`，SHA-256 `1ecfd14812f7912edd720b10f2ef4575ab38a28c6f60a838824506c6626c2f9e`。证据：`research/evidence/ptz/app_ui/ptz_pad_layout_v165.png`。

## 4. 仍未验证 / 最终交付风险（必须如实告知）

1. **最终形态未实测**：未在目标手机（realme RMX3560，Android 14，arm64-v8a）＋ Type-C 转 RJ45 网卡＋网线＋充电宝上安装验证；当前 adb 无真机连接。APK 已带 arm64-v8a 原生库并完成 v2 签名，但 OTG 网卡驱动、Android 以太网静态/link-local 地址配置、手机以太网 tethering 是否给相机分配 DHCP 地址均未知。
2. **网络发现**：PocketStream 的 `CONNECT` 扫描的是手机网卡所在子网；相机默认 `DHCP=true`。若手机以太网 tethering 提供 DHCP（192.168.x.x），相机可被扫描到；若手机只自发 link-local（169.254.x.x），相机也是 169.254.31.179/16，能否扫描/互通取决于手机系统。必要时需在手机 Wi-Fi/以太网设置静态 IP，或让相机接路由器。本次模拟器测试是把真实 URL 直接传给预览页，未验证手机端 `CONNECT` 自动发现路径。
3. **AUTO 行为**：低照/室内环境下强制 NIR 后切 AUTO 不会立刻回到彩色（相机自身滞回），验收时如需“彩色结束”请用 `RGB → AUTO`。
4. **光学/物理验证缺失**：未拆机/光谱仪验证 IR-CUT 机械位移、850 nm 补光与近红外响应；仅以相机自身成像模式的真实彩色↔单色切换和过渡帧为证据。
5. **录像质量**：LibVLC sout MP4 录制有少量 PTS 重复/间隙（见上）；如作为跟踪数据集需进一步改用 MediaMuxer/Ts 精确时间戳管线或后处理校验（不得补帧伪造）。
6. 旧固件协议参数（前缀、掩码种子、addend delta -0x4CD、命令 ID）是针对 V5.2.7 build 200109 实测得到；换固件/型号需重新验证。若相机升级到带 64 字节 seed 的新登录协议，Android 端需补充 pyEzvizApi 风格的新分支（当前实现只走 128 字节旧分支）。

## 5. 证据与文件索引

- 仓库源码克隆：`research/repos/{PocketStream,camora,pyEzvizApi,pytapo,majestic-webui}`；辅助参考 `research/repos/extra/`（ha-ezviz-local、ezviz-lan-capture、ch-hcnetsdk 等）。
- PC 协议与切换证据：`research/evidence/`（`legacy_login_capture*.json`、`sdk_win_mitm*_frames.jsonl`、`sdk_win_cfg_1067_roundtrip.bin`、`daynight_switch/`、`daynight_switch2/`、`video_analysis.json`、`wire_camera_param_before.bin`）。
- 工具脚本：`research/tools/`（`legacy_client.py`、`ezviz_legacy_patch.py`、`sdk_win_mitm*.py`、`lan_read.py`、`daynight_switch_test*.py`、`analyze_switch_video.py`、`analyze_mp4_switch.py` 等）。
- Android 端：`PocketStream-EZVIZ/`（改动与新增见其 README 的 EZVIZ fork notes）；APK 与哈希在 `PocketStream-EZVIZ/dist/`；单测/构建日志在 `PocketStream-EZVIZ/evidence/`；模拟器实测证据在 `research/evidence/android-emulator/`。
