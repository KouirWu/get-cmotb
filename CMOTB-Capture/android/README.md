# CMOTB Capture — Android 采集端

`org.cmotb.capture` · 应用名 **CMOTB Capture** · v0.1.0 · Kotlin + Jetpack Compose + Coroutines/StateFlow · minSdk 26 / targetSdk 35。

> **验证边界（请先读）**
>
> - 已通过：`gradlew` 构建 `assembleDebug`、JVM 单测 **230 项 / 18 个 suite 全绿**（2026-12-30 00:19 重跑，含 schema 修复新增的 `SchemaFixesTest` 11 例）。当前 APK = `F0129923…`（§11 最新修订）。
> - 已通过（**仅冒烟**）：MuMu Android 12 (API 31, x86_64) 模拟器 + `tools/mock_rtsp_server.py` **合成 H.264 流** 的 debug 联调运行（预览、录像、未验证模态请求均走通；首次运行暴露并修复了 `RateWindow` 并发崩溃）。真机 **realme RMX3560 (Android 14)** 上由 lead 发现 2 个 **P1 布局缺陷** → 已修复；android-dev 用 4F0A/F012 在真机复测布局（竖屏+旋转横屏截图/UI 树），并用 F012 录了 mock 短序列 `CM_000002`（**validate PASS / verify PASS**，见 §11）。**真机 + mock 流仍是冒烟，不是真实相机验收**。
> - **未做**：目标手机 + 真实 CS-C6CN-3B2WFR 相机的安装与验收（无相机凭据）。模拟器/真机 + 合成流的结果**不是**相机真机验收，也不能替代验收。
> - 本相机目前**没有已验证的程序化 IR-CUT / 日夜切换通道**。App 的 RGB/NIR/AUTO 按钮只记录“请求”事件（`response_status=NOT_SENT_UNSUPPORTED`），**不改变实际模态、不中断录像**；AUTO 录像按钮被禁用。详见 §5。
> - 设计、取舍、已知限制、逐项完成度与构建/测试原始证据见 `../docs/android-implementation-notes.md`。

---

## 1. 目录与产物

```
CMOTB-Capture/android/
├─ gradlew / gradlew.bat / gradle/wrapper/…      Gradle 8.9 wrapper（官方 distributionUrl）
├─ scripts/run-gradle.cmd / run-gradle.ps1       Windows 构建助手（见 §2 的路径说明）
├─ keystore/debug.keystore                       仅 debug 签名用的临时密钥（标准 debug 口令）
├─ app/build.gradle.kts                          模块配置（AGP 8.7.3、Kotlin 2.0.21、Compose BOM 2024.12.01）
├─ app/src/main/java/org/cmotb/capture/           应用源码（见 §8）
├─ app/src/debug|release/java/…/BuildConfig.kt    手写 BuildConfig（debug 才有 ALLOW_TEST_TRANSPORT）
├─ app/src/test/java/org/cmotb/capture/           18 个 JVM 单测文件（230 个用例）
└─ README.md                                      本文件
```

| 产物 | 路径 |
|---|---|
| Debug APK | `app/build/outputs/apk/debug/app-debug.apk`（**10,563,414 bytes**；SHA-256 **`F01299235BE1A11BFE88C0E6385769384BB632DFA9C1BDFEEA1A2AF1924D8721`**，mtime 2026-12-30 00:18:35） |
| 单测报告 | `app/build/reports/tests/testDebugUnitTest/index.html`；XML 在 `app/build/test-results/testDebugUnitTest/TEST-*.xml` |
| 最近一次构建原始日志 | `.toolchain/android-dev/schema-fix-build.log`（工作区根下，`BUILD SUCCESSFUL in 38s`）；汇总/校验见 `CMOTB-Capture/evidence/android-build/`（含 `phone-F012/`：真机 F012 截图 + validate/verify 输出） |
| 联调冒烟证据（lead 执行） | `CMOTB-Capture/evidence/tests/emulator/{pre-fix,post-fix}/`、`.toolchain/emu-*.png` |

> 历史包 `52D19A…`（并发修复前）、`40AE0569…`（并发修复、无布局修复）、`4F0AF8D3…`（布局修复、schema 修复前）均已过时。**当前唯一有效包是上面 `F0129923…`**。lead 曾有 `dist/CMOTB-Capture-v0.1.0-debug.apk` = `40AE…` 与 `evidence/android-build/sha256.txt` 同步，需要重新归档为 `F012…`（未由我改 dist）。

签名：调试环境无法写系统 `~/.android`，所以 `app/build.gradle.kts` 用 `keystore/debug.keystore`（alias `androiddebugkey`，调试用途，**不是 release 密钥**）。`release` buildType 没有配置签名；本项目只交付 debug APK。

---

## 2. 环境与构建

依赖：JDK 17+（本工作区用 `D:\pycharm\PyCharm 2025.1\jbr`，OpenJDK 21）、Android SDK Platform 35、Build-Tools 35.0.0、`platform-tools`（adb）。Gradle 8.9 由 wrapper 管理。其余依赖只有 AndroidX（core-ktx / activity-compose / Compose BOM / lifecycle）、coroutines、kotlinx-serialization、JUnit 4；**没有**第三方 RTSP/媒体/图标/网络库，没有 native 依赖。

### 2.1 推荐：Windows 助手脚本（非 ASCII 路径必用）

工作区路径 `E:\RGBT摄像\…` 含中文。Gradle 8.9 在 Windows 上遇到非 ASCII 的工程路径 / `GRADLE_USER_HOME` 时，测试 worker 会以
`java.lang.ClassNotFoundException: worker.org.gradle.process.internal.worker.GradleWorkerMain`
失败（Gradle issue #30304）。`scripts/run-gradle.ps1` 会：

1. 在 `%TEMP%` 建一个 ASCII 目录 junction `cmotb-android-dev-link` → 工作区根；
2. 从 junction 路径运行 `gradlew.bat`；
3. 未设置环境变量时自动回退到本工作区的 `.toolchain/android-sdk`、`.toolchain/gradle-home`、`D:\pycharm\PyCharm 2025.1\jbr`；
4. 若 wrapper 缓存里没有完整的 `gradle-8.9-bin.zip`，用 `.toolchain/android-dev/gradle-8.9-bin.zip` 预置（本环境 wrapper 的 Java 下载器访问官方地址会超时，镜像又会返回反爬 HTML）。

```
cd /d E:\RGBT摄像\CMOTB-Capture\android
scripts\run-gradle.cmd                                            :: 默认：:app:testDebugUnitTest :app:assembleDebug
scripts\run-gradle.cmd :app:assembleDebug                         :: 只构建 APK
scripts\run-gradle.cmd :app:testDebugUnitTest --rerun-tasks       :: 只跑单测并强制重跑
```

PowerShell 里请用 `cmd /c "scripts\run-gradle.cmd …"`（直接 `.\scripts\run-gradle.ps1` 可能被执行策略拦截）。助手脚本不修改系统设置；`-ExecutionPolicy Bypass` 只作用于该子进程。

### 2.2 等价的标准命令（工程在纯 ASCII 路径时）

```
set "ANDROID_HOME=E:\RGBT摄像\.toolchain\android-sdk"
set "GRADLE_USER_HOME=E:\RGBT摄像\.toolchain\gradle-home"
set "JAVA_HOME=D:\pycharm\PyCharm 2025.1\jbr"
cd /d E:\RGBT摄像\CMOTB-Capture\android
gradlew.bat --no-daemon --console=plain :app:assembleDebug :app:testDebugUnitTest --rerun-tasks
```

`gradlew`（bash）同样可用。若把工程拷到 `C:\…` 这类纯 ASCII 路径，`gradlew.bat` 可直接跑，无需 junction 助手。

### 2.3 本次真实结果（2026-12-29 23:55，修复 `RateWindow` 并发后）

命令（工作目录 `CMOTB-Capture\android`）：

```
scripts\run-gradle.cmd --no-daemon --console=plain :app:assembleDebug :app:testDebugUnitTest --rerun-tasks
```

- `BUILD SUCCESSFUL in 1m`；41 actionable tasks；`EXIT=0`。
- 单测 **211 tests / 0 failures / 0 errors / 0 skipped / 16 suites**。
- APK 重新生成：`app/build/outputs/apk/debug/app-debug.apk`，10,242,819 bytes，SHA-256 `40AE0569EC1E159E5DA8EBFF1A999BE20EFF507C29F10BCBF57A8C48A541626C`。

---

## 3. 安装与首次使用

```
adb install -r E:\RGBT摄像\CMOTB-Capture\android\app\build\outputs\apk\debug\app-debug.apk
adb shell am start -n org.cmotb.capture/.MainActivity
```

权限只申请 6 个：`INTERNET`、`ACCESS_NETWORK_STATE`、`POST_NOTIFICATIONS`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC`、`WAKE_LOCK`。**不申请**存储 / 位置 / 相机 / `MANAGE_EXTERNAL_STORAGE`。Android 13+ 首次启动会请求通知权限（用于录像前台服务通知）；拒绝不影响预览/录像，只是看不到通知。

### 3.1 真机（目标）场景

1. 手机通过 USB-OTG 接**以太网适配器**，网线直连相机（真机勘测：相机 `169.254.31.179/16`，电脑侧 `169.254.31.178`；手机侧需拿到同网段地址）。App **只**使用 `TRANSPORT_ETHERNET` 的 `Network` 绑定 socket，release 构建不会回退到 WiFi/移动数据。预览页/诊断页会显示以太网接口、IPv4、绑定结果；未接以太网时“连接”会被拒绝并给出原因。
2. **设置** 页填写并“保存设置”：摄像机 IP、RTSP 端口（默认 554）、用户名、密码（**不回显**，留空表示保持旧密码；新输入才覆盖；存 Android Keystore AES-GCM）、流地址/路径（默认 `/h264_stream`，也可粘贴完整 `rtsp://user:pass@host:port/path` —— 若含凭据，只把 path 持久化，凭据进 Keystore）、流类型 MAIN/SUB、期望分辨率、目标帧率、编码偏好（AUTO / H.264 / H.265）、摄像机型号、固件版本（手工）、目标类别、场景类型、采集人员编号、光照环境，以及自动切换预设（A–E）/初始模态/单模态时长/总时长/切换次数。可点“自动发现设备”进入发现页。
3. **预览** 页点 **连接**。连接流程为 TCP → OPTIONS → DESCRIBE（带 Digest/Basic）→ SETUP（`RTP/AVP/TCP;unicast;interleaved=0-1`）→ PLAY；随后等待首个 keyframe。顶部显示型号 / IP / 以太网 / **实际**分辨率（解码器输出或 SPS） / **接收 FPS**（手机端 2 秒滚动窗口实测） / 当前码率 / 剩余存储；连接卡片显示端点、编解码、传输路径、鉴权方案、GET_PARAMETER 保活成功/失败计数。失败时显示原因（无以太网 / TCP 失败 / 401 鉴权失败 / 404 / 不支持流 / 超时等），并写入脱敏日志。
4. **开始录像**。录像只从**下一个 IDR** 开始，等待上限 15 秒（`WAIT_FOR_IDR_TIMEOUT_MS`）；超时/提前停止→`incomplete`，不会假装成功。录像中显示 REC + 计时 + 已写帧数。**停止并保存** 会 finalize MediaMuxer、写出 `metadata.json` / `quality_report.json` / `switch_events.json` / `timestamps.csv`、更新 `dataset_index.csv`，并显示结果卡片（`ok`/`needs_check`/`incomplete`）。录像期间保持屏幕常亮（`FLAG_KEEP_SCREEN_ON`）并启动 `dataSync` 前台服务 + 通知（含“停止录像”“断开”动作）。
5. 模态按钮 **RGB / NIR / AUTO**：见 §5。**录像不会因点击而停止或重连**。
6. **自动切换** 页：可编辑 A–E 预设、初始模态、单模态时长、总时长（30–120 s）并实时校验/预览时间轴；“启动 AUTO 录像”**禁用**并解释原因（当前 controller=`UNAVAILABLE`）。
7. **历史** 页：扫描 `dataset/` 下的序列；播放本地 `video.mp4`（`VideoView`）；显示时长/实际 FPS/切换数/质量状态；编辑 `target_category` / `scene_type`（写回 `metadata.json` 并重建 `dataset_index.csv`）；删除（确认）；单条“导出”或勾选多条“导出所选” → SAF `CreateDocument` 选目标位置，生成 zip（保留 `CM_xxxxxx/…` 层级，批量在 zip 根加 `dataset_index.csv`）。
8. **诊断** 页：以太网 / Network 绑定信息、RTSP 连接真实结果与失败原因、当前 controller 能力（`UNAVAILABLE` + 原因）、App 版本、最近脱敏日志；可运行**只读** RTSP 握手探测（OPTIONS + DESCRIBE，带鉴权，不发 SETUP/PLAY），显示逐步结果。预览页 / 设置页的“自动发现”进入发现页：本机 `/24` 网段 TCP 554 精确探测（真实 connect + RTSP OPTIONS 确认）+ 尽力而为的 SADP（UDP 37020）与 WS-Discovery（UDP 3702）真实 UDP 探测/解析，结果只列真实响应，并标注未针对本相机验证。

### 3.2 退出 / 异常 / 恢复

- 正常“停止并保存”或“断开”（录像中会先停止并保存再断开）是正常路径。
- 拔网线/断流（10 s 无完整 AU）→ 保存已收帧、finalize 为 `incomplete`、UI 明确提示（不谎报正常）；不会自动重连（重新点“连接”）。存储不足/IO 错误/muxer 错误同样保存能保存的帧并标 `incomplete`/`needs_check`。
- 进程被杀/崩溃：目录里留有 `recording.work.json`（journal）+ `raw_stream.h264.tmp` / `raw_stream.h265.tmp` + 已写 `timestamps.csv`。下次启动 `RecoveryManager` 扫描：能重封装就**无损**（不重编码）从 raw + timestamps 重建 `video.mp4`，`recording_integrity=incomplete`、`data_quality_status=incomplete`、`recovered_from_partial=true`；不能恢复则保留原始文件、`video_file=null`、同样标 `incomplete` 并在 `notes` 说明。孤儿目录 / 元数据称 complete 但没有 `video.mp4` 的目录也一律降级为 `incomplete`。启动后自动重建 `dataset_index.csv`。
- 恢复是**尽力而为**：`captured_at_utc` 用第一帧 `receive_utc` 近似（精确写入时间已丢）；操作者上下文（型号、类别、目标帧率等）可能丢失；`stream_interruptions` 可能少报；`quality_report.notes` 里会写明。

---

## 4. 数据落盘

默认根目录：`getExternalFilesDir(null)/CMOTB-Capture/dataset`，即通常
`/storage/emulated/0/Android/data/org.cmotb.capture/files/CMOTB-Capture/dataset/`（App 私有外部存储，**不需要存储权限**；卸载即删）。App 内“历史”页顶部与预览页“剩余存储”显示实际路径。导出到公共位置一律通过 SAF（用户选目标）。

序列目录 `CM_000001` 起递增（高水位保存在 prefs，不复用已存在的编号；崩溃后也不复用）。

| 文件 | 说明 |
|---|---|
| `video.mp4` | 正常 finalize 后才原子出现。仅封装摄像头原始压缩码流（H.264/H.265 Annex-B → MediaMuxer 直通），**不重编码**、无音轨；从 IDR 起。 |
| `timestamps.csv` | 固定表头 + 每帧一行（MP4 sample 顺序，0 基）。`source_pts` 为 90 kHz 环绕展开后的 64 位值；`relative_timestamp` 相对首帧 6 位小数；`receive_monotonic_timestamp` 为该 AU 最后 RTP 包到达时的 `elapsedRealtimeNanos()/1e6` ms；`anomaly_flag` 空或 `;` 连接（`pts_gap;pts_duplicate;…`）。不完整帧不写。 |
| `switch_events.json` | 模态请求事件；本设备只有 `command_timestamp=null`、`response_status=NOT_SENT_UNSUPPORTED`、`verification_status=unverified` 的事件（录像中点击时）；空为 `[]`。 |
| `metadata.json` | schema 1.0 全字段；`initial_modality=null`、`initial_modality_source="unconfirmed"`、`modality_verification_status="unverified"`、`verified_switch_count=0`、`capture_method="MANUAL"`、`switching_mode="MANUAL"`、`auto_plan=null`。`device_connection`：真机以太网=`USB_ETHERNET_DIRECT`，TEST ONLY 联调=`TEST_ONLY_DEFAULT_NETWORK`（notes 同时标记）。 |
| `quality_report.json` | `generator="cmotb-capture-android"`、`generator_version="0.1.0"`、`verification_level="on_device_stream_metrics"`；时间戳异常计数/明细、`video_timestamp_gaps`、`recording_integrity` 及明细、模态统计（`modality_switch_command_success_rate=null` 当 `commands_sent=0`）。`frozen_frames` 恒 `null`；`decode_errors` 在预览解码器从未配置时为 `null`，否则为预览解码器不可恢复错误计数。`rgb/nir/transition_phase_fps` 恒 `null`（没有已验证的模态相位）。 |
| `capture.log` | `<ISO-8601 UTC> LEVEL component message`，脱敏；记录连接/断开、鉴权结果、SPS 宽高、RTSP 状态、录像开始/停止、异常、NOT_SENT_* 原因、网络丢失、存储不足、封装结果。**不含**密码/Authorization/WWW-Authenticate 值/带 userinfo 的 URL。 |
| `dataset_index.csv` | 根目录；每次保存/编辑/删除/恢复后由 metadata 重建（临时文件 + 原子重命名），`sequence_id` 排序；RFC 4180 转义。 |
| 临时：`recording.work.json`、`video.mp4.part`、`raw_stream.h264.tmp` / `raw_stream.h265.tmp` | 录像中存在的 journal / muxer 半成品 / 原始 Annex-B 日志（异常恢复用）。正常 finalize 后删除；异常/崩溃后保留直至恢复流程处理（无法恢复的原始文件会保留供检查）。 |

字段语义严格遵循 `../docs/data-format.md`（schema 1.0）。数据集校验可用 `CMOTB-Capture/tools/` 下的质量工具（见 `../docs/quality-tools.md`）。

---

## 5. 模态控制诚实性（关键）

- `camera/CameraController`：统一接口（`capability()` + `requestModality(...)`），便于替换其他相机。
- `UnavailableModalityController`：`capability = UNAVAILABLE`，原因“该相机目前没有已验证的程序化 IR-CUT 控制通道（仅萤石工作室 GUI 可切换日夜；ONVIF/ISAPI/SDK 均未验证可用）”。`requestModality` **不发送任何东西**，返回 `NOT_SENT_UNSUPPORTED`。
- 预览页始终显示醒目提示 **“⚠ 程序化模态控制未验证/不可用（当前设备）”**，并与“**实际确认模态：未确认**”并排；按钮为 RGB / NIR / AUTO。
- 录像中点击：追加一条 `switch_events.json` 事件并立即原子写盘；`source="MANUAL"`、`from_modality=null`、`user_click_timestamp`/`user_click_monotonic_ms` 有值、`command_timestamp=null`、`response_status="NOT_SENT_UNSUPPORTED"`、`verification_status="unverified"`、`video_frame_at_command` 为最近已写入帧、`video_relative_command_s` 对应相对秒；`last_requested_modality` 更新；**实际模态不变，录像继续**。`switch_count` 计事件总数，`verified_switch_count` 只数 `verified` → 恒 0；UI 的“已确认切换”只显示 verified（0）。
- 未在录像时点击：不写事件（无序列可归属），只更新 `last_requested_modality`、UI 提示并记 `NOT_SENT_NOT_RECORDING`。
- 自动切换页“启动 AUTO 录像”**禁用**并解释 controller 不可用；手动录像不受影响。`FakeCameraController` 只在 `src/test`（单测验证非阻塞语义），**不会进入 APK**。
- 未证实能力均未实现为“可用”：没有 ONVIF/SDK 控制通道，没有 mock 切换成功路径。

---

## 6. TEST ONLY 联调通道（仅 debug）

目的：在**无真实以太网**的模拟器（MuMu Android 12）上，用 `tools/mock_rtsp_server.py` 的**合成 H.264 流**做 UI/录像冒烟。**仅 debug 构建、默认关闭、显式开启、全程标记**；release 构建编译期不存在该路径（`BuildConfig.ALLOW_TEST_TRANSPORT=false`）。

- **开关**：设置页最底部“联调测试通道（仅 debug 构建 / TEST ONLY）” → “无以太网时允许使用当前网络” 打开 → **保存设置**。当前值会显示“已启用（TEST ONLY）”或“关闭（严格以太网绑定）”。
- **默认**：关闭（严格以太网绑定）。
- **生效表现**：无 `TRANSPORT_ETHERNET` 且开关开启时，RTSP/探测/发现使用系统默认网络（`ConnectivityManager.activeNetwork`）。传输标签显示 `TEST ONLY · 当前默认网络 …`；预览页顶部有橙色“TEST ONLY 联调通道已启用（仅 debug 构建）”横幅；`metadata.device_connection="TEST_ONLY_DEFAULT_NETWORK"`，`metadata.notes` 追加“TEST ONLY: connection used the debug-only non-Ethernet fallback; not a validated Ethernet capture.”；`capture.log`/诊断页同步标记。`release` 没有此开关、没有该分支。
- **如何联调**（主机 Windows，模拟器 MuMu）：
  1. 启动合成流（永远循环）：
     ```
     python E:\RGBT摄像\CMOTB-Capture\tools\mock_rtsp_server.py ^
       E:\RGBT摄像\CMOTB-Capture\android\app\src\test\resources\sample_320x180.h264 ^
       --port 8554 --auth none --loop
     ```
     （也支持 `--auth digest --username mockuser --password <testpw>` / `--auth basic`；默认绑定 127.0.0.1；可选 `--marker-loss-every`、`--drop-packet-every` 注入异常。**合成流，不是相机证据**。）
  2. 让模拟器能访问主机：`adb reverse tcp:8554 tcp:8554`（或模拟器内的 `10.0.2.2:8554`）。
  3. 打开 App → 设置：IP `127.0.0.1`、端口 `8554`、用户名/密码留空（`--auth none` 时；digest 模式填 mockuser/测试密码）、流路径 `/live` → 打开 TEST ONLY 开关 → 保存设置。
  4. 预览 → 连接 → 预览应显示 320x180 / 约 15 FPS。开始录像 → REC；点 NIR/RGB/AUTO 验证仅记录未验证事件且录像继续；停止并保存。
  5. 拉数据：`adb shell run-as org.cmotb.capture ls -R files/CMOTB-Capture/dataset`（debug 包可用 run-as），或直接用 App 历史页导出。

> lead 的 MuMu 冒烟：pre-fix 崩溃与 pre-fix 数据集在 `CMOTB-Capture/evidence/tests/emulator/pre-fix/`；post-fix 复测结果见 `post-fix/`（由 lead 归档）。**均为 MuMu Android 12 模拟器 + 合成流，非目标手机、非真机验收。**

---

## 7. 测试

```
scripts\run-gradle.cmd :app:testDebugUnitTest --rerun-tasks
```

最近一次：**230 tests / 0 failures / 0 errors / 0 skipped / 18 suites**（2026-12-30 00:19，日志 `.toolchain/android-dev/schema-fix-build.log`）。单测是纯 JVM（`unitTests.isReturnDefaultValues = true`；无 Robolectric、无真机依赖）。

| Suite | 数量 | 覆盖点 |
|---|---:|---|
| `protocol.RtspAuthTest` | 18 | RFC 2617 MD5 向量、无 qop 的 RFC 2069 公式、nc 8 位十六进制、Basic RFC 7617、Digest 字段/引号转义、Challenge 解析（qop 列表/opaque/stale/多挑战/非法）、Authenticator 先 Digest 后 Basic、stale/nonce 轮换与 nc 重置、无凭据/不支持算法/仅 auth-int 时拒绝 |
| `protocol.RtspCodecTest` | 12 | 请求行/头/CSeq/Content-Length、清理嵌入 CRLF、响应解析、`$` interleaved 帧与粘包/拆包/跨包、RTSP 响应无 Content-Length、EOF |
| `protocol.SdpTest` | 11 | H.264/H.265 SDP、`rtpmap`/`fmtp`/`sprop-parameter-sets`（含逗号多值）、control 相对/绝对/通配解析、Content-Base、会话级属性、codec 选择 |
| `protocol.H264DepacketizerTest` | 16 | single NAL、STAP-A 合并、FU-A 重组（起/中/尾、缺尾、重复起、中断、类型变化、非法）、STAP-B 不支持、空负载 |
| `protocol.H265DepacketizerTest` | 14 | single（IDR_W_RADL/IDR_N_LP/CRA/非关键）、AP、FU 重组/异常、PACI 不支持 |
| `protocol.RtpTest` | 15 | RTP 头解析（CSRC/扩展/padding/marker）、32 位时间戳环绕展开（正/负/回退）、16 位 seq 顺序/丢包/重复/迟到/大跳变/重置 |
| `protocol.SpsParserTest` | 7 | SPS 宽高（去防竞争字节、crop）、Profile、H.265 宽高、非法输入 |
| `protocol.AccessUnitAssemblerTest` | 15 | 按 marker/timestamp 组 AU、FU-A 组帧、ts 变化/seq gap 的 AU 边界、时间戳环绕、flush、带内 SPS/PPS、重复 SPS 去重、H.265、reset |
| `recording.FrameAnomalyTrackerTest` | 18 | `pts_gap`（含自适应中位阈值）、`pts_non_monotonic`/`pts_duplicate`、`receive_gap`、`payload_duplicate`、`rtp_sequence_gap`/`rtp_lost_packet`、首帧非关键帧、组合、统计/跨度/复位 |
| `dataset.CsvTest` | 16 | RFC 4180 转义/引号/逗号/换行/解析、空值、`timestamps.csv` 行格式与 flag 词表、`dataset_index.csv` 行与排序、CSV 注入安全读取 |
| `dataset.DatasetStoreTest` | 16 | 序列目录/编号分配、原子写、metadata 往返、index 重建、分类编辑回写、删除、zip 目录层级/批量 index、路径穿越防护、switch events 序列化 |
| `modality.AutoSwitchPlanTest` | 18 | 预设 A–E、默认配置、E 自定义、总时长 30–120 边界、dwell 整除/取整、时间轴、切换次数校验 |
| `core.RedactorTimeTest` | 10 | URL userinfo 去除、密码/secret 替换、Authorization 头脱敏、时间格式（UTC/local/date）、secret 长度阈值 |
| `connection.DiscoveryTest` | 10 | /24 主机枚举（排除本机）、IP 合法性、SADP/WS-Discovery 探针与解析、前缀提取 |
| `camera.CameraControllerTest` | 5 | `UnavailableModalityController` capability=UNAVAILABLE、请求返回 NOT_SENT_UNSUPPORTED 且无副作用；`FakeCameraController`（仅 test）非阻塞语义 |
| `streaming.RateWindowTest` | 10 | 2 秒窗口 fps/kbps/边界/裁剪/clear/大字节；**并发**：3 写 + 3 读 + clear 紧循环 & 单写 + 读紧循环，断言无异常、结束后窗口一致（`RateWindow` 并发崩溃回归） |
| `ui.PreviewLayoutTest` | 8 | 真机竖屏 360×700→单列；真机旋转 804×236→短横屏；MuMu 853×376→长横屏（原布局）；340dp 阈值；窄屏 600×300 回退；方形；平板（§11 真机 P1 布局回归） |
| `dataset.SchemaFixesTest` | 11 | 三标注字段默认 `""` 不为 null、空白/trim、JSON 非 null、旧 null 经 coerce 解码、`updateAnnotation("")` 写空串并重建 index、真机 pts→CSV 6 位值 0 差（5.266667/7.933333）、旧 round2 对照、跨 firstPts 舍入一致、switch_events 6 位、无帧 null（§11 schema 修复） |

**没有**被 JVM 单测覆盖的（Android framework / 真机部分）：MediaCodec 解码渲染、MediaMuxer 实际封装与可播性、Keystore AES-GCM（真机）、以太网绑定/ConnectivityManager、SAF 导出、前台服务、通知、MediaExtractor/播放、`RecoveryRemuxer`。这些只经过代码审查 + 模拟器 smoke（见 evidence）；真机仍待验收。

---

## 8. 工程结构

```
app/src/main/java/org/cmotb/capture/
├─ CmotbApp.kt / MainActivity.kt        Application（AppContainer 组装、启动恢复）、单 Activity
├─ core/          Clock（可注入时间/时区）、IsoTime、EventLog（脱敏快照/订阅）、Redactor、Hashing
├─ settings/      AppSettings（全部可编辑字段与默认值）、SettingsRepository（SharedPreferences+StateFlow）、SecretStore（Android Keystore AES-GCM、AES-GCM 编解码）
├─ connection/    EthernetMonitor（NetworkCallback+LinkProperties→EthernetSnapshot）、Transport（SocketConnector/TransportSelector/TestTransportPolicy）、DeviceDiscovery（/24 TCP 554、SADP、WS-Discovery）
├─ protocol/      RtspUrl、RtspAuth（Digest/Basic）、RtspMessage（请求/响应/`$` 帧的读写）、RtspClient（OPTIONS/DESCRIBE/SETUP/PLAY/GET_PARAMETER/TEARDOWN、重连的 auth、保活、RTP 分发）、Sdp、SpsParser、Rtp（头解析、SequenceTracker、TimestampUnwrapper）、H264/H265 depacketizer、AccessUnitAssembler、VideoCodec
├─ camera/        CameraController 接口 + UnavailableModalityController
├─ modality/      Modality、AutoPreset、AutoPlanConfig/AutoPlanner（A–E、30–120 s 校验、时间轴）
├─ streaming/     CaptureState（UI state + RateWindow）、PreviewDecoder（MediaCodec→Surface，独立有界队列，丢预览帧不影响录像）、CaptureEngine（连接/保活/组帧/录像/预览/通知状态/统计一体化编排）
├─ recording/     RecordingSession（MediaMuxer 直通、timestamps、quality/metadata/switch events、journal、raw 日志、finalize/abort）、FrameAnomalyTracker、RecoveryManager/RecoveryRemuxer、RecordingModels（stats/RecordingMath）
├─ dataset/       Models（schema 1.0 @Serializable）、Csv/TimestampCsv/DatasetIndexCsv、DatasetStore（原子写、scan、edit、delete、exportZip、index 重建）、SequenceCounter
├─ diagnostics/   RtspProbe（只读 OPTIONS+DESCRIBE 探测）
├─ service/       CaptureForegroundService（dataSync FGS、通知与停止/断开动作）
└─ ui/            theme、CmotbRoot（底部 5 tab、FGS/常亮/通知权限）、PreviewScreen、AutoSwitchScreen、HistoryScreen、SettingsScreen、DiagnosticsScreen、DiscoveryScreen、Components
```

线程模型（关键）：RTSP 读取循环（单线程）→ `AccessUnitAssembler` →（a）`RecordingSession.onAccessUnit` 在 session 的 `synchronized(lock)` 内写 muxer/CSV/raw；（b）`PreviewDecoder.enqueue` 入有界队列（最多 3 帧，丢旧帧），预览解码线程独立消费——**预览丢帧/解码错误不阻塞、不影响录像**。主线程只读 `CaptureEngine.state`（`StateFlow`）并调用 `tick()`；`RateWindow` 等共享统计已加锁（见 §9）。所有 muxer/write 都在单线程或锁内，日志 `EventLog` 持锁并脱敏。

`app/src/debug/java/.../BuildConfig.kt`：`DEBUG=true, ALLOW_TEST_TRANSPORT=true`；`app/src/release/.../BuildConfig.kt`：`DEBUG=false, ALLOW_TEST_TRANSPORT=false`（手写对象，不走 Java 生成，见 notes 的构建取舍）。
`app/src/test/java/...`：18 个测试文件；`FakeCameraController` 仅 test。

### 响应式布局（真机 P1 修复，2026-12-30 00:14）

- 布局决策是纯函数 `ui/PreviewScreen.kt` 的 `previewLayoutMode(widthDp, heightDp)`：竖屏/窄屏（宽≤640dp 或高≥宽）→ 单列滚动；**横屏且内容高 < 340dp**（realme RMX3560 旋转后约 804×236dp）→ **短横屏**；其余横屏（MuMu 1280×720 → 853×~376dp）→ 原长横屏布局。
- **短横屏**：左列只保留两行自适应状态条 + 预览（`weight(1f)`，真机高约 130–150dp，不再被压成 0）；`ModalityStrip` 移到右列滚动区最上方，卡片第一行即“⚠ 程序化模态控制未验证/不可用（当前设备）”，随后是 `RecordingControls`（首屏可见开始/停止按钮）→ `Warnings(compact)` → `LastResultCard` → `SequenceAndCounters` → `ConnectionControls`。
- **顶部状态条**（所有方向）：手机宽度下改为两行自适应（Row1 型号/IP/分辨率；Row2 以太网/接收FPS/码率/剩余存储），值最多 2 行换行（`StatCell(compact=true)` 12.5sp/15sp），不再出现 `EZVI…`、`1…`、`未…` 截断；短横屏省略脚注。
- **模态按钮**：原先挤在 chip 行里的“点击仅记录请求（未发送）”文本移到按钮下方独立行；`SelectChip(singleLine=true)` 的 RGB/NIR/AUTO 不再换行（竖屏仍 3 个等宽可点）。只改呈现，事件语义不变（仍 `NOT_SENT_UNSUPPORTED` / `unverified` / 录像继续）。
- 代码：`ui/PreviewScreen.kt`、`ui/Components.kt`（`StatCell(compact)`、`SelectChip(singleLine)`，默认值保持其他页面行为不变）、新增 `ui/PreviewLayoutTest.kt`。**真机复测由 lead 执行**；MuMu 回归未在修复后重跑（当时已离线）。
- F012 追加：短横屏 `tight=true` 把模态 karten padding/提示文案压紧，并缩短录像标题，使 **“开始录像”按钮落入旋转后首屏**（uiautomator：`开始录像 [1829,729][1988,768]`；见 §11）。

---

## 9. 已知限制（诚实清单，详版见 notes）

- **真机未验收**；仅有 MuMu Android 12 模拟器 + 合成 H.264 流的 smoke。H.265 解码/封装、1920×1080@15fps 真机、Digest 真机认证、Keystore 真机、以太网绑定真机、SAF 导出、Android 8–11/13–15 真机均未验证。
- **模态控制不可用**：`UnavailableModalityController`，AUTO 录像禁用；`verified_switch_count` 恒 0。
- **仅 RTSP over TCP（interleaved）**：不支持 RTP over UDP；不发送 RTCP RR/PLI；无自动重连；无 ONVIF/ISAPI/SDK 控制或拉流。
- **SADP / WS-Discovery** 为尽力而为的真实 UDP 探测，未对参考相机验证；可能被系统/网络丢弃；以结果页说明为准。
- **恢复/异常**：尽力而为；`captured_at_utc` 近似、操作者上下文可能丢失、`stream_interruptions` 可能少报；恢复后的 `video.mp4` 可播性由 MediaMuxer 重封装决定（模拟器 pre-fix 崩溃目录将验证此路径，结果见 evidence）。
- **`decode_errors` 语义**：预览解码器从未配置时为 null；否则为预览不可恢复错误计数（不是完整解码帧分析；`frozen_frames` 始终 null）。`quality_report.notes` 里保留了“不是完整解码帧分析”的提示（原文把 `frozen_frames` 与 `decode_errors` 合述，逐字段语义以 notes 与 schema 为准）。
- **H.264/H.265 packetization**：标准 single/STAP-A/FU-A 与 single/AP/FU；不支持的 RTP 负载类型（如 STAP-B、PACI）标 incomplete 并丢弃该 AU，不写假行。
- **H.265**：SPS 解析支持常见 VUI 结构，未在真机/真实 H.265 流上验证；模拟器 mock 仅 H.264。
- **编码偏好 AUTO**：DESCRIBE 后进行 SDP 选择（按偏好/首个受支持视频轨）；只有 H.264/H.265。`expectedResolution`/`targetFps` 只是操作者期望值；实际以流的 SDP/SPS/解码输出为准（不强行改相机）。
- **自动切换**：只做计划校验与预览，从不执行；`auto_plan` 在 metadata 中恒 null（MANUAL 录像）。
- **后台限制**：dataSync FGS + 通知 + 部分 wake lock 保活；OEM 省电策略仍可能杀进程（恢复流程兜底）。Android 14+ 的 FGS 类型/权限按要求声明；Android 15 未真机验证。
- **JSON 版本**：schema 1.0；`dataset_index.csv` 与 `metadata.json` 的字段/类型已完成 JVM 往返测试；与质量工具 validator 的交叉校验由 lead/quality-tools 执行（证据见 `evidence/tests/`）。
- **构建**：仅 debug buildType 可安装（debug 签名）；release 未签名、未验证；构建需带 `scripts/run-gradle.cmd`（非 ASCII 路径）或 ASCII-only 工程路径。

---

## 10. 故障排查

| 现象 | 处理 |
|---|---|
| `GradleWorkerMain ClassNotFoundException` / 管道被关闭 | 用 `scripts\run-gradle.cmd` 走 ASCII junction；不要直接在 `E:\RGBT摄像\…` 下 `gradlew.bat test`。删掉旧的 `%TEMP%\cmotb-android-dev-link` junction 后重试也可以。 |
| 连接按钮提示“未发现可用的 TRANSPORT_ETHERNET 网络” | 接好 USB 以太网适配器、确认手机侧拿到 IP；真机需与相机同网段。仅联调时可在 debug 设置打开 TEST ONLY 开关。 |
| 401 鉴权失败 | 核对用户名/密码（密码不回显；重新输入新密码并保存）；诊断页“只读握手探测”可看逐步结果（不会显示认证头）。 |
| 录像一直“等待 IDR”直到超时 | 码流无关键帧/SDP 参数集缺失；看 capture.log 与诊断页 SPS 宽高；停止后该序列为 incomplete。 |
| 模拟器/真机崩溃后目录没有 video.mp4 | 重新启动 App 触发启动恢复；若 raw + timestamps 完整则生成 video.mp4（incomplete）；否则保留 raw 并 notes 说明。 |
| 历史页编辑/删除后 index 不一致 | 编辑/删除会立即重建 `dataset_index.csv`；仍异常则看 capture.log（脱敏）。 |

---

## 11. 最新修订：真实数据 schema 5 errors 修复 + F012 真机验证（2026-12-30 00:15–00:21）

lead 用 40AE 的真机 mock 数据（`.toolchain/phone-run1/CM_000001`）跑 `validate_dataset.py --strict` 得 INVALID / 5 errors，已按 lead 要求修复（**未放宽 validator**）：

1. **`metadata.json` 三个标注字段**：`target_category` / `scene_type` / `lighting_environment` 由 nullable null 改为**空字符串 `""`**（Settings 空白即 `""`，不编造值）；`operatorAnnotation(raw) = raw.trim()` 在 `RecordingModels.kt`，`CaptureMetadata` 三字段 `String = ""`，`DatasetStore.updateAnnotation(...)` 参数非空，历史页编辑后空白存 `""` 并显示 `（空）`；`JsonCodec` 开 `coerceInputValues = true`，旧 40AE 的 null 标注仍可解码（旧序列不丢）。
2. **`switch_events.json` 的 `video_relative_command_s`**：改用与 CSV 完全同源的 6 位小数 `RecordingMath.relativeSeconds6(lastPts, firstPts)`（`String.format(Locale.US, "%.6f", Δpts/90000.0).toDouble()`），替换原 `round2`（2 位）。真机 F012 实测：`SW_0001` frame100 → `6.666667`（CSV 同值）、`SW_0002` frame141 → `9.4`（CSV `9.400000`），`E_EVENT_COMMAND_FRAME_MISMATCH` 消失。
3. **新增 `dataset.SchemaFixesTest`（11 例）**；`DatasetStoreTest`/`CsvTest` 适配非空标注。**当前测试：230 tests / 18 suites / 0 failures**；**当前 APK：10,563,414 B，2026-12-30 00:18:35，SHA-256 `F01299235BE1A11BFE88C0E6385769384BB632DFA9C1BDFEEA1A2AF1924D8721`**（日志 `.toolchain/android-dev/schema-fix-build.log`）。
4. **真机 F012 复测（realme RMX3560，Android 14；mock RTSP + `adb reverse`，TEST ONLY；非目标相机验收）**：安装 `-r` 保留数据 → 连接（320×180，15.0 FPS，161.3 kbps）→ 00:19:59 开始录像 `CM_000002` → 点 NIR/RGB（NOT_SENT_UNSUPPORTED，录像继续）→ 18.7s 停止并保存（**280 帧 / 18.7s / complete**）→ `validate_dataset.py --strict` **VALID（0 error, 0 warning）**、`verify_dataset.py` **PASS（280 帧 / 18.666667s / 15.0fps / 0 decode error / 0 pts gap）**。拉回的序列在 `.toolchain/android-dev/phone-run2/CM_000002`，证据副本在 `CMOTB-Capture/evidence/android-build/phone-F012/`。
5. **UI（F012）**：竖屏状态条两行完整、RGB/NIR/AUTO 单行；旋转横屏左列状态条两行 + 预览可见、右列首屏 = 模态卡 + “开始录像”；历史页同时读到旧 `CM_000001`（coerce 后正常）与新 `CM_000002`。截图 `.toolchain/android-dev/schema-{portrait,connected,recording,saved,history,landscape-F012}.png`；UI 树 `land1-nodes.txt`、`hist1-nodes.txt`。logcat 无 FATAL/CME。
6. **说明**：拉取时我误删了设备上 `CM_000002` 的 `raw_stream.h264.tmp`（成功录像保留的附加恢复备份，非 schema 必需；`video.mp4`/CSV/JSON 完好，校验通过）。真实相机/真实以太网绑定/401 Digest/H.265 仍未验证。详见 `../docs/android-implementation-notes.md` §15。
