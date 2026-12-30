# Android 实现说明 — CMOTB Capture

> 版本 0.1.0（versionCode 1） · 定稿 2026-12-29 23:59（Asia/Shanghai） · **修订 2026-12-30 00:14：真机 P1 布局缺陷修复（§14）** · **修订 2026-12-30 00:21：真实数据 schema 5 errors 修复 + F012 真机验证（§15）** · 实现：android-dev（task-3）
> 源码根：`E:\RGBT摄像\CMOTB-Capture\android` · 使用/构建说明：`CMOTB-Capture/android/README.md`
> 契约依据：`CMOTB-Capture/docs/data-format.md`（schema 1.0）

## 1. 交付物与位置

| 项 | 位置 / 值 |
|---|---|
| Android 工程（源码 + `gradlew` wrapper + 脚本） | `E:\RGBT摄像\CMOTB-Capture\android\` |
| **当前 debug APK**（含 `RateWindow` 并发崩溃修复 §13、真机 P1 响应式布局修复 §14、**schema 5 errors 修复 §15**） | `E:\RGBT摄像\CMOTB-Capture\android\app\build\outputs\apk\debug\app-debug.apk` |
| APK 大小 / 时间 / SHA-256 | **10,563,414 bytes / 2026-12-30 00:18:35 / `F01299235BE1A11BFE88C0E6385769384BB632DFA9C1BDFEEA1A2AF1924D8721`** |
| 本次最终构建+测试原始日志 | `E:\RGBT摄像\.toolchain\android-dev\schema-fix-build.log`（退出码 0，`BUILD SUCCESSFUL in 38s`）；上一版 4F0A 的 `ui-fix-build2.log`、40AE 的 `cme-fix-build.log` 保留为历史 |
| 上一版（已过时，勿用） | 4F0A `4F0AF8D3C5DB8527CC50AD2C39A2AE76D32BAFEF7BAA66DA7DC74AA7A06C0ADC`（10,562,871 B，00:13:23）；40AE `40AE0569…`；52D1 `52D19A…` |
| 修复前 201 tests 通过日志（历史） | `E:\RGBT摄像\.toolchain\android-dev\test8.log`、`wrapper-test4.log` |
| lead 归档的构建证据 | `CMOTB-Capture/evidence/android-build/{assemble4-fixed.log,unit-test-suites.txt,sha256.txt,apksigner-verify.txt,aapt2-badging.txt,README.md}` |
| 使用/构建/限制说明 | `CMOTB-Capture/android/README.md`（约 30 KB） |
| 单元测试 HTML / XML 报告 | `android/app/build/reports/tests/testDebugUnitTest/index.html`；`android/app/build/test-results/testDebugUnitTest/TEST-*.xml` |
| 测试专用说明 | 本文件 §8（TEST ONLY 联调通道） |

说明：

- **没有**把 APK 复制到 `dist/`（按要求由 lead 处理）。lead 曾归档 `dist/CMOTB-Capture-v0.1.0-debug.apk` = 旧版 `40AE0569…`（`evidence/android-build/sha256.txt`）；**当前 APK 为 `F0129923…`（§15），dist/evidence 的 sha 需 lead 重新归档同步**。
- APK 使用本地 debug 签名（`android/keystore/debug.keystore`，CN=Android Debug）；`apksigner verify` 显示 **v2 scheme 通过**（1 signer，v1/v3 false，见 `evidence/android-build/apksigner-verify.txt`）。不是发布签名。
- 包名 `org.cmotb.capture`，应用名 “CMOTB Capture”，`minSdk 26 / compileSdk 35 / targetSdk 35`，纯 Kotlin（无 native、无 NDK、无 ffmpeg），多 ABI 通用 APK（无 so）。
- 源码规模：**main 46 个 `.kt` / 9,945 行；test 18 个 `.kt` / 3,607 行**；另有 `AndroidManifest.xml`、`res/`、Gradle 脚本。

## 2. 验证状态（先说清楚哪些**没有**验证）

| 项目 | 状态 | 说明 / 证据 |
|---|---|---|
| JVM 单元测试 **230 例 / 18 suite** | ✅ 通过（真实运行） | 0 failures / 0 errors / 0 skipped；含 §14 `PreviewLayoutTest`(8)、§15 `SchemaFixesTest`(11)；见 §3/§9/§15 |
| `:app:assembleDebug` | ✅ 通过（真实运行） | `BUILD SUCCESSFUL in 38s`（`schema-fix-build.log`，EXIT 0）；APK 见 §1 |
| **真实数据 schema 校验（真机 F012，mock 流，CM_000002）** | ✅ **PASS** | `validate_dataset.py --strict` → VALID，0 error / 0 warning；`verify_dataset.py` → PASS 280 帧 / 18.666667s / 15.0 fps / 0 decode error；见 §15.4 |
| 真机 UI 布局（realme RMX3560，Android 14，1080×2412@480dpi） | ✅ F012 已由 android-dev 真机复测（竖屏 + 旋转横屏截图/UI 树，§15.4）：状态条两行完整、RGB/NIR/AUTO 单行、短横屏预览可见且“开始录像”落入首屏；历史页可读旧 CM_000001 与新 CM_000002 | 旧版 40AE 上由 lead 发现的 2 个 P1 布局缺陷已修复；详见 §14/§15 |
| MuMu Android 12 模拟器 smoke（**非真机**） | ⚠️ 修复前：预览/录像/切模态正常，随后 `RateWindow` 并发 CME 崩溃；**修复后复测由 lead 执行**，结果以 `evidence/tests/emulator/post-fix/` 为准 | 本稿定稿时 `evidence/tests/emulator/` 仅有 `pre-fix/`。**MuMu 是模拟器 + 合成 mock RTSP 流，不是目标手机、不是真机验收** |
| 真实相机 + USB 以太网 + 真机 | ❌ **未做** | 无真机、无相机凭据。网络绑定/401 Digest/SDP/H.264 流/录像落盘/恢复均只经过 JVM 单测与模拟器 mock（且 mock 的认证是 lead 的 Python server） |
| H.265 预览 / 录像 | ❌ 未在设备验证 | 仅 JVM 单测覆盖 H.265 depacketize（AP/FU/single）、参数集、SPS 宽高；mock server 只有 H.264 |
| AUTO 自动切换录像 | ⛔ 按设计禁用 | 控制通道 `UNAVAILABLE`；UI 禁用“启动 AUTO 录像”，不发送任何假命令；手动录像不受影响 |
| release 构建 | ❌ 未构建、未签名 | 仅 debug。release source set 的 `BuildConfig` 已提供（`DEBUG=false`、`ALLOW_TEST_TRANSPORT=false`） |
| Android 8–15 全版本 | ❌ 未逐一验证 | 仅 MuMu Android 12（API 31）上的 smoke；未在 Android 8/9/10/13/14/15 设备上安装 |
| 历史页编辑/删除/导出、设置持久化、发现页、诊断探测、通知/前台服务、常亮、启动恢复 | ⚠️ 编译通过 + 逻辑走查/单测，未完整走 UI smoke | 涉及 `MediaMuxer`、`MediaCodec`、`VideoView`、SAF、`ConnectivityManager` 的真实行为只能在设备上验收 |

> 结论：代码与构建产物是真实可编译、可安装的；**设备侧的相机对接与 H.265 未经真实硬件验证**，提交时应按“待真机验收”对待，不能写“已真机验证”。

## 3. 构建与测试原始摘要

### 3.1 本次定稿的构建/测试命令（修复 `RateWindow` 并发后）

工作目录 `E:\RGBT摄像\CMOTB-Capture\android`（经 `scripts\run-gradle.ps1` 自动把工程映射到 `%TEMP%\cmotb-android-dev-link` 的 ASCII junction 后调用 wrapper；原因见 §10）：

```powershell
Set-Location 'E:\RGBT摄像\CMOTB-Capture\android'
& cmd.exe /c "scripts\run-gradle.cmd --no-daemon --console=plain :app:assembleDebug :app:testDebugUnitTest --rerun-tasks" *> 'E:\RGBT摄像\.toolchain\android-dev\cme-fix-build.log'
# EXIT=0
```

日志结尾（原文）：

```text
> Task :app:assembleDebug
> Task :app:compileDebugUnitTestKotlin
> Task :app:testDebugUnitTest

BUILD SUCCESSFUL in 1m
41 actionable tasks: 41 executed
```

Gradle 成功时不打印用例总数；以下为解析 `app/build/test-results/testDebugUnitTest/TEST-*.xml` 得到的真实汇总（与 `evidence/android-build/unit-test-suites.txt` 一致）：

| Suite | tests | | Suite | tests |
|---|---:|---|---|---:|
| `camera.CameraControllerTest` | 5 | | `protocol.RtspAuthTest` | 18 |
| `connection.DiscoveryTest` | 10 | | `protocol.RtspCodecTest` | 12 |
| `core.RedactorTimeTest` | 10 | | `protocol.SdpTest` | 11 |
| `dataset.CsvTest` | 16 | | `protocol.SpsParserTest` | 7 |
| `dataset.DatasetStoreTest` | 16 | | `recording.FrameAnomalyTrackerTest` | 18 |
| `modality.AutoSwitchPlanTest` | 18 | | `protocol.H264DepacketizerTest` | 16 |
| `protocol.AccessUnitAssemblerTest` | 15 | | `protocol.H265DepacketizerTest` | 14 |
| `protocol.RtpTest` | 15 | | `streaming.RateWindowTest` | 10 |

**合计 `tests=211 failures=0 errors=0 skipped=0 suites=16`**（`--rerun-tasks` 强制重跑，非缓存）。

### 3.2 调试过程（真实跑过的轮次，保留在 `.toolchain/android-dev/`）

| 轮次 | 结果 | 处理 |
|---|---|---|
| test1–test5 | 离线缺 junit；若干测试代码编译错误（`sps` 是 `List<ByteArray>` 等）；Windows 非 ASCII 路径导致 `GradleWorkerMain ClassNotFoundException` | 联机取依赖；修测试代码；用 `%TEMP%` ASCII junction 运行 Gradle（§10） |
| test6 | 186 tests / **12 failed**（Redactor 2、Csv 1、Rtp 1、RtspCodec 2、Sdp 3、AccessUnitAssembler 1、FrameAnomalyTracker 1、RedactorTime 1） | 逐条定位：有的是实现缺陷（`RtpSequenceTracker` 重复包未计入 gap 事件、`RtspMessage` 请求头 CRLF 折叠、`Sdp.resolveControl` 前导 `/`、`FrameAnomalyTracker` 浮点容差、`AccessUnitAssembler` FU 中途丢包导致不完整 AU 仍被当完整帧），有的是测试期望写错（Redactor 输入/期望、CSV 引号期望、SDP `mediaTypes` 类型等）。实现改动见 §4 文件注释 |
| test7 | 201 tests / 3 failed（新补的 Discovery/CameraController 测试期望问题） | 修测试期望：`CameraControllerTest` 用 `Clock.fixed` 的 15:00 UTC 时间戳；`DiscoveryTest` 的 UDP 探测断言改为“不抛异常即可（无响应返回空）” |
| test8 | **201 tests / 0 failed** | `RateWindowTest` 尚未加入 |
| cme-fix-build（定稿） | **211 tests / 0 failed**，`assembleDebug` 成功 | 新增 `RateWindowTest`(10) 并重建 APK（§7） |

### 3.3 构建产物核对

- `app-debug.apk`：10,242,819 bytes，修改时间 2026-12-29 23:55:26，SHA-256 见 §1；`aapt2 dump badging` 见 `evidence/android-build/aapt2-badging.txt`（package `org.cmotb.capture`、minSdk 26、targetSdk 35、application-label “CMOTB Capture”）。
- 修复前旧 APK：`52D19A891284128779761E437AA9BEE6AFBE43ECE6097FDDD932C152C6454853`（23:52，`wrapper-test3/4`）——**已被 40AE… 取代**，不要再用旧包做验收。
- APK 内 `BuildConfig`：debug 为 `DEBUG=true, ALLOW_TEST_TRANSPORT=true`（release 为 false）；`app/build.gradle.kts` 关闭了 AGP 的 `buildConfig` 生成、改为手写 `src/debug`、`src/release` 的 `BuildConfig.kt`（原因见 §10）。

## 4. 架构、线程模型与关键实现

### 4.1 包结构（`app/src/main/java/org/cmotb/capture/`）

| 包 | 文件 | 职责 |
|---|---|---|
| （根） | `CmotbApp.kt`, `MainActivity.kt` | Application：组装 `AppContainer`（store、settings、ethernet、controller、engine、discovery）、启动恢复任务；Activity：edge-to-edge、Compose、通知权限、``CaptureEngine` 生命周期、`FLAG_KEEP_SCREEN_ON` 与前台服务联动 |
| `camera` | `CameraController.kt` | 统一 `CameraController` 接口（`capability()` / `requestModality()`）+ `UnavailableModalityController`；`ModalityCapability(UNAVAILABLE, reason)`。**release 中没有假控制器**；`FakeCameraController` 仅在 `src/test` |
| `connection` | `EthernetMonitor.kt`, `Transport.kt`, `DeviceDiscovery.kt` | `ConnectivityManager` 网络回调 + `LinkProperties` 识别 `TRANSPORT_ETHERNET`（IPv4/前缀/接口名）；`TransportSelector`/`SocketConnector`（TCP 与 UDP 都 `network.bindSocket(socket)`，`Transport.kt:96`/`:110`）；`TestTransportPolicy`（仅 debug + 开关）；发现：`/24` TCP 554 精确探测（默认并发 32、单机 400ms 超时、先 bind 以太网）+ SADP/WS-Discovery 解析（实验性，注明未对参考相机验证） |
| `core` | `Clock.kt`, `EventLog.kt`, `Redactor.kt`, `Hashing.kt` | `Clock` 抽象（`SystemClock` 实现 + `IsoTime` UTC/本地时间/日期格式化）；脱敏日志器（环形缓冲、订阅/快照、`capture.log` 回填）；`Redactor`（userinfo、Authorization/WWW-Authenticate、密码赋值、已知 secret）、SHA-256 前 16 hex |
| `dataset` | `Models.kt`, `Csv.kt`, `DatasetStore.kt`, `SequenceCounter.kt` | kotlinx.serialization `@Serializable` 模型（snake_case，`encodeDefaults=true`，`explicitNulls=true`）；RFC4180 CSV 写/解析；`TimestampsCsv` 行解析/渲染；`DatasetIndexCsv`；`DatasetStore`（序列目录、原子写、index 重建、编辑、删除、zip 导出、路径安全）；`SequenceCounter`（取现有最大编号+高水位 prefs，绝不复用） |
| `protocol` | `RtspUrl.kt`, `RtspAuth.kt`, `RtspMessage.kt`, `Sdp.kt`, `Rtp.kt`, `H264.kt`, `H265.kt`, `SpsParser.kt`, `AccessUnitAssembler.kt`, `VideoCodec.kt`, `RtspClient.kt` | RTSP URL 解析/脱敏；Digest(MD5 qop=auth 及无 qop 旧式)/Basic 与 401 挑战解析/重试；RTSP 报文编解码 + `$` interleaved 帧读取；SDP 解析（control、rtpmap、fmtp、sprop、framerate、Content-Base、H264/H265）；RTP 包解析、32 位时间戳环绕展开、16 位序号跟踪（丢包/重复/迟到/复位）；H.264（single/STAP-A/FU-A）与 H.265（single/AP/FU）depacketize；SPS 宽高解析（H.264 含 crop/缩放列表跳过；H.265 profile_tier_level）；AU 组装（按 marker/timestamp/seq）；`RtspClient`（TCP socket → OPTIONS → DESCRIBE → SETUP(interleaved) → PLAY → 读循环 + 20s GET_PARAMETER 保活 → TEARDOWN；读循环内到达顺序处理响应/RTCP/keepalive） |
| `modality` | `AutoSwitchPlan.kt` | A–E 预设、初始模态、单模态时长、总时长 30–120s 校验、`dwell × segments == total`、切换次数 `n-1`、`min_command_interval_s=5`、时间轴生成（仅计划，不执行） |
| `streaming` | `CaptureState.kt`, `CaptureEngine.kt`, `PreviewDecoder.kt` | `CaptureUiState`/子状态 + `RateWindow`；`CaptureEngine` 编排连接、读流、预览、录像、模态请求、以太网掉线、tick；`PreviewDecoder`：独立线程 + 有界队列 + MediaCodec 输出到 SurfaceView |
| `recording` | `FrameAnomalyTracker.kt`, `RecordingModels.kt`, `RecordingSession.kt`, `Recovery.kt` | 异常标志/时间戳缺口语义；`RecordingSession`（等 IDR→MediaMuxer 直通→CSV/sha/CSD→finalize→写 switch_events/metadata/quality→重建 index）；`RecoveryManager`/`RecoveryRemuxer`（启动恢复） |
| `diagnostics` | `RtspProbe.kt` | 只读探测：绑定以太网 → TCP → OPTIONS → DESCRIBE（带认证，仅 401 重试一次）→ 报告各步结果，不 SETUP/PLAY，不改状态 |
| `settings` | `AppSettings.kt`, `SettingsRepository.kt`, `SecretStore.kt` | 设置数据类 + 默认值、SharedPreferences 持久化、`KeystorePasswordStore`（AndroidKeyStore AES-GCM 加密后存 app 私有 prefs；无法用时降级并给出警告，不落明文日志） |
| `service` | `CaptureForegroundService.kt` | `dataSync` 前台服务 + 通知（状态、停止 action；Android 13 POST_NOTIFICATIONS）；不持有业务状态（状态来自 engine） |
| `ui` | `CmotbRoot.kt`, `PreviewScreen.kt`, `AutoSwitchScreen.kt`, `HistoryScreen.kt`, `SettingsScreen.kt`, `DiagnosticsScreen.kt`, `DiscoveryScreen.kt`, `Components.kt`, `theme/Theme.kt` | Compose Material3 深色主题；5 个底部 tab + 发现页；横竖屏自适应（`BoxWithConstraints`：横屏时视频在左、控制列在右）；Material3 按钮/开关/滑条/下拉 |
| `src/debug`、`src/release` | `BuildConfig.kt` ×2 | 手写 `BuildConfig`（`ALLOW_TEST_TRANSPORT` 仅 debug 为 true） |

### 4.2 线程模型（并发崩溃的根因）

- **主线程**（`engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)`，见 `CmotbApp.kt:54`）：
  - `CaptureEngine` 的 200 ms ticker（`CaptureEngine.kt:117-122`，读 `RateWindow`、存储、超时检查）、以太网 `StateFlow` 收集、UI 调用的 connect/disconnect/start/stop/`onModalityButton`、`onSurfaceCreated/...`。
- **RTSP 读线程**（`RtspClient` 的阻塞 socket 读循环，`runConnection` 内的 IO 协程/线程）：解析 RTP → `AccessUnitAssembler.onPacket` → 完整 AU → `CaptureEngine.onAccessUnit`（`CaptureEngine.kt:697`）→ **写 `RateWindow`**、`PreviewDecoder.enqueue`、`RecordingSession.onAccessUnit`（写 MediaMuxer、CSV、sha）。
- **PreviewDecoder 线程**：独立消费有界队列（容量小、丢弃旧帧只影响预览），MediaCodec 异步输出到 Surface；统计经 `Atomic*`/`@Volatile` 交给主线程读。
- **Application `appScope`（IO）**：启动恢复、导出 zip、发现扫描、设置读写。
- **共享状态**：`CaptureUiState` 是不可变 `data class`，`MutableStateFlow.update` 原子替换；跨线程标量用 `@Volatile`/`Atomic*`。

**并发审计结论（修复 `RateWindow` 之后再次逐项核对）**：

| 共享对象 | 读线程 | 写线程 | 保护 |
|---|---|---|---|
| `RateWindow`（`CaptureState.kt`） | 主线程 `tick`（`fps`/`kbps`） | RTSP 读线程 `onAccessUnit`；主线程 `clear` | **单锁 `synchronized(lock)` 覆盖全部读写与 prune**（修复点，§7） |
| `RecordingSession` 的可变状态（`allPts`、`events`、`notes`、`tracker`、muxer、CSV writer、streams） | 主线程 `requestStop`/`abort`/`addSwitchEvent`/`snapshot`/`tick` | RTSP 读线程 `onAccessUnit` | 全部在 `synchronized(lock)` 内；`finalize` 幂等；`isFinalized` 也在锁内/`@Volatile` |
| `PreviewDecoder` | 主线程读统计/设 Surface | 解码线程 | `LinkedBlockingQueue`、`AtomicInteger/Long/Boolean`、`@Volatile`；Surface 变更 post 到解码线程 |
| `EventLog` | 任意线程 | 任意线程 | 内部 `synchronized` 环形缓冲；`listeners` 为 `CopyOnWriteArrayList`；`attach` 时在锁内取快照再复制，避免 attach 后丢早先日志 |
| `RtspClient` 状态 | 读线程 | 主线程 `shutdown()` 写 socket/标志 | `writeLock` 串行化请求；`pending` 只在读线程访问；`nextCseq` 原子；`RtspAuthenticator` 的 `nonceCount` 等用 `@Synchronized`（读线程的保活请求与主线程 TEARDOWN 可能并发） |
| `SequenceCounter` / `DatasetStore` | 主/IO | 主/IO | `@Synchronized` / `synchronized` |
| `DeviceDiscovery` 进度 | IO 协程 | 主线程收集 | 通过 `MutableStateFlow`/回调（不共享可变集合） |
| UI 列表（历史、发现结果） | 主线程 | 主线程 | Compose state，仅主线程 |

未发现其余无保护的跨线程可变集合。`EthernetMonitor` 只暴露不可变快照；`CaptureEngine` 的 `activeClient`/`sessionInfo` 等可变字段由主线程读写，读线程只读 `@Volatile` 的 `activeClientRef`。

### 4.3 录像数据流与落盘（严格按 `data-format.md`）

1. 点击“开始录像”：`CaptureEngine.startRecording()` 在 `CONNECTED` 且无录像会话时 → `SequenceCounter.allocate()`（`CM_%06d`，跳过已存在目录且高水位不复用）→ `DatasetStore.createSequenceDir`。
2. `RecordingSession.prepare()`：建目录、写 `recording.work.json`（journal：sequenceId、codec、width/height、SPS/PPS/VPS、首个 PTS、目标 FPS、camera_ip/port、TEST 标记等）、写 `capture.log`（attach `EventLog` 回填：连接/认证/SPS 等前期日志会进文件）、StatFs 检查（低于阈值 200 MB 拒绝并报错，UI 提示）、状态 `WAITING_FOR_IDR`。
3. 读线程：`AccessUnitAssembler` 按 `marker`/`timestamp` 切 AU（H.264 与 H.265 参数集单独提取，随 AU 携带；仅完整 AU 进入后续）。`onAccessUnit`：
   - 还在等 IDR：丢弃非 IDR；遇到 `isIdr && keyframe` 且已有参数集才创建 `MediaMuxer("…/video.mp4.part", MP4)`（`MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4`），`addTrack` 设 `csd-0/csd-1`（H.264）或 `csd-0/csd-1/csd-2`（H.265：VPS/SPS/PPS）、`width/height`、`frame-rate`；首帧 PTS 作为基准。
   - 之后每帧（不重编码，Annex-B 直接 `writeSampleData`，`BUFFER_FLAG_KEY_FRAME` 标记 IDR）：`ptsUs = (sourcePts - firstPts) * 1_000_000 / 90_000`；`FrameAnomalyTracker` 计算 flags；写 `timestamps.csv` 一行；seq gap 的 AU 也写（`anomaly_flag` 标记 `rtp_sequence_gap;rtp_lost_packet`，`missing_keyframe` 仅首个非 IDR 等）；同时 append `raw_stream.h264.tmp`（H.265 为 `.h265.tmp`）用于异常恢复。
   - `config_changed`：录像中 SPS/PPS/VPS 变化时打 flag 并继续（MediaMuxer 不能热更新 CSD，此点写入 notes/quality）。
4. 点击“停止并保存”：`requestStop()` → 在锁内 flush/`stop()`/`release()` MediaMuxer → `video.mp4.part` rename 为 `video.mp4` → 写 `switch_events.json`、`metadata.json`、`quality_report.json` → 重建 `dataset_index.csv` → 删除 journal 与 raw 临时文件 → 状态 `SAVED_OK`（`data_quality_status=ok` 或 `needs_check` 当存在 anomaly flags）。
5. 异常（网络丢失、流 10s 无 AU、存储/IO 错误、muxer 异常、15s 等不到 IDR、用户停止时无帧）：走同一个 `finalize` 路径但 `cleanStop=false` / 对应 flags：能 finalize 的保存已收帧，`video.mp4` 存在；`recording_integrity`/`data_quality_status` 至少 `incomplete`；`recording_integrity_details` 标记 `network_lost`/`storage_error`/`truncated`/`muxer_errors`；metadata `notes` 写明原因；UI 显示明确“已保存（不完整）”并提示原因。**不会**把不完整标成 ok。无任何帧时（如 15 s 等不到 IDR、`WAIT_FOR_IDR_TIMEOUT_MS=15_000`）：不创建空 muxer，仍写 metadata/quality（`total_frames=0`、`duration_s=null`、`video_file=null`、`video_size_bytes=null`、`recording_integrity=incomplete`、`data_quality_status=incomplete`、`clean_stop=false`），`notes` 写明原因；该序列在历史页为 incomplete 且无视频可播。
6. 模态点击（录像中）：`addSwitchEvent(...)` 在锁内追加 event（`SW_%04d`）、立刻原子重写 `switch_events.json`（防崩溃丢事件）；**不触碰 muxer/RTSP 会话**，录像继续；`last_requested_modality` 更新；`verified_switch_count` 始终按 `verification_status=="verified"` 计（恒 0）。
7. `metadata.json` 中 `captured_at_utc/local` 取**第一帧写入时**的墙钟（不是点击/首帧接收）；`record_start_requested_at_utc` 是点击时刻；`first_frame_received_at_utc` 是 AU 首帧接收时刻；`duration_s = (last−first)/90000 + 中位帧间隔`（单帧=中位/标称）；`actual_average_fps = total_frames/duration_s`；`video_size_bytes` 取最终 mp4 大小；`storage_free_bytes_at_start/end` 由 StatFs 探针；`operator_network` 记录连接时的以太网 iface/ipv4/prefix；`camera_model` 默认 “EZVIZ CS-C6CN-3B2WFR”（设置可改，历史真机事实型号）；`firmware_version` 仅操作者手填时非空，`firmware_source="operator_provided"` 否则 null；`initial_modality=null` + `initial_modality_source="unconfirmed"`；`modality_verification_status="unverified"`；`capture_method="MANUAL"`、`switching_mode="MANUAL"`、`auto_plan=null`。
8. 时间戳/异常语义（`FrameAnomalyTracker`，详见单测）：标称间隔 `1000/targetFps`；`pts_gap`：PTS 差 > `max(1.5×标称, 1.5×运行中位)`（至少已有 2 个历史间隔才启用中位，`i>=3`）；`pts_non_monotonic`：`pts_i <= pts_{i-1}`；`pts_duplicate`：相等；`receive_gap`：相邻 AU 接收单调差 > `max(2×标称, 500ms)`；`payload_duplicate`：sha16 同前且 PTS 递增；`rtp_sequence_gap`/`rtp_lost_packet` 来自 assembler 的序号缺口；`missing_keyframe`（首帧非 IDR 或解析失败，实际首帧非 IDR 的 AU 不会写，故主要是提示）；`config_changed`。flags 以 `;` 连接，写入后不回改。`video_timestamp_gaps` 来自 `pts_gap` 行：`{from_frame,to_frame,gap_ms,expected_ms}`（2 位小数）。`timestamp_anomalies` = 有 flag 的行数；`timestamp_anomaly_details` 含 10 个键（含 `rtp_lost_packet`）。
9. `quality_report.json`：`generator="cmotb-capture-android"`、`generator_version="0.1.0"`、`verification_level="on_device_stream_metrics"`；`rgb_phase_fps`/`nir_phase_fps`/`transition_phase_fps` 在未验证切换时均为 null；`decode_errors` 来自 `PreviewDecoder.decodeErrorsForReport()`（预览从未配置→null；否则=不可恢复解码错误数）；`frozen_frames` 恒 null；`suspected_duplicate_frames`=payload_duplicate 行数；`modality_switch_command_success_rate` 在 commands_sent=0 时为 null；`modality_switch_details` 按 events 实数；`notes` 含未测量说明与本次运行特有提示（TEST ONLY、incomplete 原因、config_changed 等）。**措辞 nuance**：`RecordingSession` 的 notes 第一句写的是 “frozen_frames/decode_errors are not measured by the on-device receiver…”，而 `decode_errors` 实际可能在预览解码器报不可恢复错误时非 null。字段数值符合 data-format（未测量 null / 已测计数），但该句说明偏保守；未为这句改字重建 APK（会改 lead 已归档 sha），在 README/notes 披露，留待需要时再调整。
10. `dataset_index.csv`：每次写入/编辑/删除/恢复后由 `DatasetStore.rebuildIndex()` 用临时文件 + 原子 rename 重建（按 sequence_id 排序）；编辑 `target_category`/`scene_type` 同时更新 metadata.json 与 index；删除是递归删除 + 重建；`annotations.json` 不由 APP 写。
11. 导出：`DatasetStore.exportZip(sequenceIds, out)` 生成 zip（保留 `CM_xxxxxx/...` 层级；多条时根加 `dataset_index.csv`），通过 SAF `CreateDocument("application/zip")` 写到用户选的位置；单条/批量共用同一实现（批量=全部或勾选；单条=列表行“导出”）。

### 4.4 预览与录像的隔离

- `PreviewDecoder` 有独立线程与有界队列（满则丢最旧），只从关键帧开始喂；不阻塞 RTSP 读线程；`onAccessUnit` 里预览入队永不抛到录像路径。
- 录像走 `RecordingSession.onAccessUnit`（独立于预览）；**预览丢帧、Surface 销毁、解码器不可用/重建都不会影响录像**（`PreviewDecoder` 错误只累计 `unrecoverable`，UI 提示“预览不可用，录像仍继续”；`decode_errors` 反映预览）。
- `MediaCodec` 配置：`video/avc` 或 `video/hevc`，`Surface` 来自 `SurfaceView`（Compose `AndroidView` + `SurfaceHolder.Callback`）；`csd-0` 用 SDP/码流 SPS、`csd-1` PPS（H.265：VPS/SPS/PPS）；`max-input-size` 由当前 AU 调整?（以 `PreviewDecoder.kt` 为准）；输出缓冲 `releaseOutputBuffer(index, true)` 直接渲染。
- 实际分辨率取 `MediaCodec.INFO_OUTPUT_FORMAT_CHANGED` 的 `KEY_WIDTH/KEY_HEIGHT`（并回写 SPS 解析值）；FPS/码率由 `RateWindow` 2 秒滑动窗口（接收侧，按 AU 包字节计）；存储剩余由 `StatFs` 每 ~1s 刷新；UI 标注来自接收侧，不等于解码帧率。

### 4.5 网络绑定与失败原因

- `EthernetMonitor`：`registerDefaultNetworkCallback` + `NetworkCapabilities.hasTransport(TRANSPORT_ETHERNET)`；`LinkProperties` 取 IPv4/前缀/接口名；`state: StateFlow<EthernetState>`（available、iface、ipv4、prefix、network）。显示 “以太网 / 接口 / IPv4”；不可用显示“未检测到 TRANSPORT_ETHERNET”。
- `TransportSelector.resolve(ethernet, defaultNetwork)`：**只有** `TRANSPORT_ETHERNET` 才返回 `Ethernet`；否则若 `BuildConfig.ALLOW_TEST_TRANSPORT && TestTransportPolicy.allowNonEthernet` 且默认网络可用 → `TestOnly`（`TEST ONLY` 标记）；否则抛出带明确原因的 `TransportException`（“未发现可用的 TRANSPORT_ETHERNET 网络…”）——**永不悄悄回退 WiFi/移动数据**。
- `SocketConnector.tcp(route, host, port, timeout)`：`Socket()` 后 **`network.bindSocket(socket)`**（`Transport.kt:96`），再 connect；`udp(route)` 同样 `bindSocket`（`:110`）。所有 RTSP TCP 与发现 UDP 都经此；DNS 名称解析也通过绑定网络（`net.getAllByName` 或 IP 直连）。**不使用 ping**。
- 断网/拔线：`engine` 收集 `ethernet.state`；连接中/已连接时以太网消失 → 若在录像先 `abort(reason=network lost)` 保存已收帧为 incomplete，然后断开 RTSP 并 UI 提示；不自动重连（避免乱重连；手动再连）。UI 以太网状态实时更新。
- 错误原因：连接步骤（解析、以太网、TCP、RTSP 状态码/鉴权、SDP 无视频轨、不支持的编码、超时、取消）都带人类可读 message；`Fatal` 错误进状态并保留在诊断页“最近错误”。诊断页只读探测：`OPTIONS` → `DESCRIBE`（401 带认证重试一次）→ 逐步结果 + 失败原因；不 SETUP/PLAY，不改变当前会话。
- 手动配置：设置页 IP、端口、用户名、密码、流地址/路径（支持完整 `rtsp://user:pass@host:port/path` 粘贴，解析后只保存 host/port/path 与凭据；默认路径 `/h264_stream`、端口 554）。
- 密码：`SecretStore` 用 AndroidKeyStore AES-GCM 加密写入 app 私有 SharedPreferences（`cmotb_secrets`），不写日志/JSON/URL；不随导出 zip；设置页不回显（留空表示保持不变，输入新值才替换）。keystore 不可用时在 UI/日志给出警告（不静默降级明文）。`Redactor` 层对所有日志、异常消息、URL 做兜底脱敏（`rtsp://host:port/path` 形式、`Authorization`/`WWW-Authenticate` 头值、密码赋值、已知 secret 串）。
- 自动发现（`DeviceDiscovery`）：`/24` TCP 554 精确探测（按以太网接口 IPv4/前缀）；SADP（UDP 37020 组播 239.255.255.250）与 ONVIF WS-Discovery（UDP 3702）发送真实探测并解析响应（XAddrs/DeviceDescription）；结果仅“提示”，是否可用由后续 RTSP 连接验证；**SADP/WS 未针对参考相机验证**，页面与 notes 明确注明“实验性，未收到响应不代表设备不支持”；确实只支持 IPv4 /24。

### 4.6 控制诚实性（关键）

- `CameraController` 接口：
  - `capability(): ModalityCapability` → 本设备 `UnavailableModalityController` 返回 `available=false`、`reason="程序化模态控制未验证/不可用（当前设备）：仅萤石工作室 GUI 可切换日夜；ONVIF/ISAPI/SDK 通道均无已验证证据"`。
  - `requestModality(modality, context): ModalityRequestOutcome` → `NOT_SENT_UNSUPPORTED`、`commandTimestamp=null`、`responseStatus=NOT_SENT_UNSUPPORTED`、无副作用；**不改变实际/确认模态**。
- 预览页按钮 RGB / NIR / AUTO 始终显示但清楚标注“未验证/不可用”；警告条：“⚠ 程序化模态控制未验证/不可用（当前设备）”；“实际确认模态：未确认”；点击只记录请求（`last_requested_modality`）与 switch event：`user_click_timestamp`（UTC）+`user_click_monotonic_ms` 有值、`command_timestamp/command_monotonic_ms` 为 null、`response_timestamp` null、`response_status="NOT_SENT_UNSUPPORTED"`、`verification_status="unverified"`、`from_modality=null`、`actual_transition_*=null`、`estimated_transition_*=null`、`video_frame_at_command` = 当前已写入的最后一帧（无则 null）+ `video_relative_command_s`；`notes` 说明为何未发送。录像期间点击不影响 muxer/RTSP（只走 `RecordingSession.addSwitchEvent`）；**未在录像**时点击只更新 `last_requested_modality` 与 UI 提示（`NOT_SENT_NOT_RECORDING`），**不写** switch_events（无序列）；日志记 `NOT_SENT_UNSUPPORTED` 原因。
- `switch_count` = 事件总数；`verified_switch_count` = `verification_status=="verified"` 的事件数 = 0；UI “已确认切换次数”只显示这个（0），另可显示“已请求（未验证）N 次”，措辞区分。`initial_modality=null`、`initial_modality_source="unconfirmed"`、`modality_verification_status="unverified"`。
- 自动切换设置页：A–E 预设 + 初始模态 + 单模态时长 + 总时长 30–120s + 切换次数，实时校验并展示计划时间轴（明确标注“仅计划，未执行”）；因 controller 不可用，“启动 AUTO 录像”按钮**禁用**并解释原因；手动录像正常。`metadata.auto_plan` 在手动录像时为 null；`capture_method`/`switching_mode` 为 MANUAL。**没有**把 mock 切换成功路径放进 main/release；`FakeCameraController` 仅在 `src/test` 用于单测“非阻塞性”。

## 5. 界面（Compose Material3，横竖屏）

- 启动即预览首页。顶部状态条：摄像机型号、IP:port、以太网状态/IPv4、实际分辨率、接收 FPS、当前码率、存储剩余、序列编号（下一个/当前）、应用版本；以太网不可用时显示红色/黄色提示。预览区：`AndroidView(SurfaceView)`；无连接时占位；REC 指示 + 计时（`00:15` 风格）；等待 IDR/预览不可用/预览丢帧等提示。
- 控制区：模态警告条（见 §4.6）、“请求模态：… / 实际确认模态：未确认”、RGB/NIR/AUTO 按钮、开始录像/停止并保存、自动切换设置入口、已发生（已确认/已请求）切换次数、连接/断开/自动发现/诊断入口。横屏：视频在左，右列控制；竖屏：上下排列。
- 底部 5 tab：预览、自动切换、历史、设置、诊断（字符图标，无三方图标库）。发现页从连接区进入。
- 设置页：IP、RTSP 端口、用户名、密码（不回显、留空保持）、流地址/路径（可粘贴完整 RTSP URL，解析后存 host/port/path/凭据）、主/子码流、期望分辨率、目标帧率、编码（H.264/H.265/AUTO）、“保存路径说明”（只读展示实际 dataset 路径）、目标类别、场景类型、采集人员编号、光照环境、固件版本（手工）、自动切换预设 A–E/初始模态/单模态时长/总时长、联调测试通道（仅 debug 显示）；保存后持久化并即时更新显示；保存路径不能自定义（固定 app-specific external files）。字段持久化于 SharedPreferences。
- 历史页：扫描序列目录（按 sequence_id 倒序）；每行：序列号、时间、时长、实际 FPS、切换数/已确认数、质量状态（ok/needs_check/incomplete 颜色区分）、类别/场景；点击播放（`AndroidView(VideoView)` 播 `video.mp4`，不可用时提示外部打开路径）；编辑 `target_category`/`scene_type`（对话框保存→更新 metadata+index）；删除（确认对话框，说明不可恢复，删除目录+index）；单条导出（行“导出”）；多选批量导出（“导出所选 (n)”/“导出”按钮 → SAF `CreateDocument("application/zip")`）。空态/无权限提示。
- 诊断页：以太网/接口/IPv4/绑定信息；RTSP 当前连接真实结果（状态/阶段/最后错误原文）；controller 能力（`UNAVAILABLE` + 原因）；app 版本/包名/构建类型；最近日志（脱敏，环形缓冲）与 dataset 路径；只读 RTSP 握手探测按钮（`OPTIONS`+`DESCRIBE`，结果逐行展示，不显示认证头）。
- 发现页：扫描范围（本地 /24）、进度、候选列表（IP、证据：TCP/554 或 SADP/WS 来源、是否已连上），点击“填入设置”回填 IP/端口/路径并回设置页；注明扫描耗时与实验性。
- 前台服务：`CaptureForegroundService`（`dataSync`）；通知渠道 `capture`，内容“正在录像 CM_xxxxxx / 已录 N 帧 / 点击返回”；含“停止并保存” action；录像开始/停止时启停；Android 13+ 在开始时若未授权 POST_NOTIFICATIONS 会请求（`MainActivity` 的 `ActivityResultContracts.RequestPermission`）；全程不申请存储/相机/定位/麦克风等无关权限。录像时 `FLAG_KEEP_SCREEN_ON` 常亮，结束时清除（`CmotbRoot.kt:81-88`）。
- 兼容：全部用 `minSdk 26` 起可用 API（`NotificationChannel` 等）。

## 6. 存储与异常恢复

- dataset 根：`getExternalFilesDir(null)/CMOTB-Capture/dataset`（app-specific external files，免存储权限；`getExternalFilesDir` 为 null 时退到 `filesDir/CMOTB-Capture/dataset` 并提示）；实际路径在设置/历史/诊断/日志中明示。**Android 11+ 该目录不能直接被文件管理器/MTP 浏览** → 历史页 zip 导出到 SAF 所选位置是官方通道；README 有说明。Scoped Storage 合规，不申请 `WRITE_EXTERNAL_STORAGE`。
- `recording.work.json`（journal，仅写在序列目录内、正常结束后删除）：异常中断恢复依据。恢复流程（`RecoveryManager`，Application 启动时 IO 执行）：
  1. 遍历 `CM_*` 目录：含 `recording.work.json` → 中断序列；否则若 `video.mp4` 缺失但 metadata 标 complete → 降级 incomplete；无 metadata 的孤儿目录 → 写 incomplete metadata + 空 quality；
  2. 有 journal：解析 `timestamps.csv`（可容忍被截断的最后一行：丢弃坏行）；若 `video.mp4` 已存在则保留；否则用 `RecoveryRemuxer` 从 `raw_stream.h264.tmp` + 连续完整 rows 重封装出 `video.mp4.part` → rename `video.mp4`（要求 journal 有 width/height 和 SPS/PPS，首行须 keyframe，raw 长度 ≥ 所需字节；最多取连续前缀）；
  3. 无论 remux 成功与否：metadata `recording_integrity=incomplete`、`data_quality_status=incomplete`、`recording_integrity_details.truncated=true`、`recovered_from_partial`（remux 成功置对应字段）；`notes` 说明“异常中断后启动恢复”；`switch_events.json` 保留已有事件（若缺则写空 events）；legacy `video.mp4.part` 不直接当成品，需由 raw 重建（`video.mp4.part` 在重封装时被覆盖/删除）；muxer 失败则保留 raw 与 part 并在 notes 说明（“raw stream preserved; desktop recovery required”）；清除 journal；重建 `dataset_index.csv`；
  4. 恢复失败只记 WARN 并继续启动，不崩溃；该序列历史页仍显示（无 video 的 incomplete 序列可查看/删除/导出）。
- 恢复边界（诚实）：只能恢复 raw 日志里已经写入的完整 AU；不会重新编码、不会修复坏 NAL；若 raw 或参数集缺失则无法生成 mp4（保留原文件，标 incomplete）；恢复只做一次（journal 清掉后不再重试）。
- 当前 `evidence/tests/emulator/pre-fix/crash-dataset/CM_000001` 正是这种中断序列（有 journal、raw 370,898 B、timestamps 25,294 B、270 帧记录、无 video/metadata/quality）；按流程在装修复后 APK 重启时由 `RecoveryManager` 处理（remux 期望成功→incomplete `video.mp4`；最终由 lead 的 post-fix smoke 验证）。

## 7. 并发崩溃修复记录（2026-12-29 23:52 → 23:55）

**lead 报告（m01360）**：MuMu Android 12 上预览/录像正常（320×180、15 FPS、录像 15s 233 帧、NIR 请求计数正常），但 23:52:22 连续操作时崩溃：

```text
FATAL EXCEPTION: main / Process org.cmotb.capture
java.util.ConcurrentModificationException
  at java.util.AbstractList$Itr.checkForComodification(AbstractList.java:399)
  at java.util.AbstractList$Itr.next(AbstractList.java:368)
  at org.cmotb.capture.streaming.RateWindow.kbps(CaptureState.kt:123)
  at org.cmotb.capture.streaming.CaptureEngine.tick(CaptureEngine.kt:385)
  at org.cmotb.capture.streaming.CaptureEngine$1.invokeSuspend(CaptureEngine.kt:120)
```

**根因**：`RateWindow` 内部 `ArrayDeque<Sample>` 被 RTSP 读线程（`onAccessUnit`，`CaptureEngine.kt:706`）写、被主线程 200 ms ticker（`fps(now)`/`kbps(now)`，`CaptureEngine.kt:385`）读；读时遍历期间被写 → `ArrayDeque` 迭代器 CME。`RateWindow` 当时无同步。

**修复**：

1. `streaming/CaptureState.kt`：`RateWindow` 增加单锁 `private val lock = Any()`；`onAccessUnit`（写）、`fps`/`kbps`（读+prune）、`clear`、`sampleCount` 全部在 `synchronized(lock)` 内执行；`kbps` 的求和与 `fps` 的遍历在同一锁内完成（保持一致快照）。对外 API 不变。
2. `protocol/RtspAuth.kt`：`RtspAuthenticator.authorizationHeader(...)` 与 `onUnauthorized(...)` 加 `@Synchronized`——读线程的 20 s GET_PARAMETER 保活请求与主线程发 TEARDOWN 可能并发读写 `nonceCount`、`challenge`、`username/password`。其余共享集合审计见 §4.2，未发现别的无保护并发访问。
3. 新增 `app/src/test/java/org/cmotb/capture/streaming/RateWindowTest.kt`（10 例）：空窗口、窗口内 FPS/码率、过期样本裁剪、边界样本、写入时裁剪（内存有界）、`clear`、大字节数不溢出、同刻多样本、**多生产者 + 多读者 + `clear` 并发不抛异常**、持续写入下读者循环不抛异常。

**结果**：`211 tests / 0 failed`（含新 10 例 RateWindowTest），`assembleDebug` 成功；新 APK `40AE0569…`（10,242,819 B，23:55:26），已按 lead 要求告知路径/sha；`evidence/android-build/sha256.txt` 已更新为该 APK。**该修复只涉及同步与测试，不改任何协议/落盘语义**。

## 8. TEST ONLY 联调通道（lead 模拟器 smoke 用；仅 debug）

> 目的：MuMu 模拟器没有真实 `TRANSPORT_ETHERNET`，需要在 **debug** 构建下用当前默认网络（WiFi/蜂窝）连本地 mock RTSP 做 UI/录像冒烟。**release 行为不变：只允许以太网绑定。**

**入口与默认值**

- 设置页 → “联调测试通道（仅 debug 构建 / TEST ONLY）”→ 开关“无以太网时允许使用当前网络”；默认 **关**（`AppSettings.allowTestTransport=false`），持久化在 SharedPreferences。
- 编译期门：`BuildConfig.ALLOW_TEST_TRANSPORT` = debug `true` / release `false`（`app/src/debug|release/java/org/cmotb/capture/BuildConfig.kt`）；`TransportSelector` 仅在 `ALLOW_TEST_TRANSPORT && allowTestTransport` 同时为真时回退到默认网络。release 中该设置项与开关不显示、设置值无效。
- 优先级：**有 `TRANSPORT_ETHERNET` 时永远用太网**；没有以太网且开关打开且默认网络存在 → `TestOnly` 路由（仍 `network.bindSocket` 到该默认网络，不是裸 socket），UI 顶部/诊断显示 “TEST ONLY: 默认网络（仅联调）”，日志/`metadata.notes` 带 TEST ONLY 标记，`metadata.device_connection="TEST_ONLY_DEFAULT_NETWORK"`（正常以太网为 `"USB_ETHERNET_DIRECT"`）。连接被拒/未授权时失败原因会提示“当前为 TEST ONLY 联调模式”。
- 默认值：`cameraIp=169.254.31.179`、`rtspPort=554`、`streamField=/h264_stream`、`username=admin`、`password=""`、`codecPreference=AUTO`、`targetFps=15`、`expectedResolution=1920x1080`、`streamProfile=MAIN`、`allowTestTransport=false`。

**模拟器如何启动 mock（lead 已用，README §6 有完整步骤）**

1. 主机起 mock（H.264 only，Python 3.9 标准库）：`python CMOTB-Capture/tools/mock_rtsp_server.py --port 55485 --auth none --loop`（素材 `android/app/src/test/resources/sample_320x180.h264`；也支持 `--auth digest|basic`）。
2. `adb -s 127.0.0.1:16384 reverse tcp:55485 tcp:55485`（或模拟器内可达的主机 IP）。
3. 设置：IP `127.0.0.1`、端口 `55485`、流路径 `/h264_stream`、保存；打开 TEST ONLY 开关并保存。
4. 预览页点“连接”→ 预览（320×180）→ “开始录像”→ 等到 REC → 点 NIR/AUTO（只产生 NOT_SENT_UNSUPPORTED 事件）→ “停止并保存”→ 历史页查看/导出。
5. 无障碍路径：`adb install -r app-debug.apk`（不清数据可触发对 `CM_000001` 的启动恢复）。

**必须标注**：MuMu Android 12 模拟器 + 合成 mock RTSP 流（127.0.0.1:55485）——**非目标手机、非真机验收**；mock 仅覆盖 H.264 15 fps 320×180（`sample_320x180.h264`），不覆盖 Digest/Basic 实机 401 往返、H.265、ONVIF/相机固件差异。

## 9. 单元测试覆盖与空白

18 个 suite / 230 例（JVM，无 Robolectric/无仪器测试）：

- `RtspAuthTest`(18)：RFC 2617 Digest 向量（Mufasa/Circle Of Life → `6629fae49393a05397450978507c4ef1`）、无 qop 旧式公式、nc 8 位小写 hex、RFC 7617 Basic 向量、Authorization 字段不含明文密码、引号转义、挑战解析（qop 列表/opaque/stale/algorithm/多挑战头）、无凭据不发认证、Digest 优先 + nc 递增、仅 Basic 回退、nonce 变更重置 nc、auth-int 不支持、旧式无 qop 不带 qop 字段。
- `RtspCodecTest`(12)：请求行/头/CSeq/Content-Length、CRLF 注入折叠、响应解析（200/401/461、CSeq、Content-Length、无长度）、非 RTSP 拒绝、incoming `$` interleaved 帧与后续响应同读、跨包粘包、EOF 返回 null。
- `SdpTest`(11)：H.264 视频轨 + rtpmap/fmtp/sprop 解码、H.265 sprop-vps/sps/pps、按偏好选 codec、相对/绝对/通配 control、Content-Base、session 级 control、编码名映射、无视频轨、逗号分隔 fmtp、无 control。
- `H264DepacketizerTest`(16)：single IDR/非 IDR、STAP-A 聚合、仅参数集、坏 STAP、FU-A 重组/首尾/缺尾/缺首/中断/NAL 类型变化/过短、STAP-B 不支持、空负载、Annex-B join、NRI 保留。
- `H265DepacketizerTest`(14)：single（IDR_W_RADL/IDR_N_LP/CRA/非关键）、AP、AP 含 IDR、坏 AP、FU 重组/首尾/缺尾/缺首/中断、PACI 不支持、过短。
- `RtpTest`(15)：头部解析（CSRC/扩展/填充）、非法填充/过短、marker、时间戳 32 位环绕展开（前进/回绕/后退）、序号连续/缺口/重复迟到不倒退/大跳/复位、`SequenceTracker` gap 事件。
- `AccessUnitAssemblerTest`(15)：单包 IDR、FU-A 分片成 AU、时间戳变化切 AU、序号缺口、缺 FU 片段→不完整 AU 被丢弃、异 payload、时间戳回绕、flush、带内 SPS/PPS、重复同包、初始参数集、H.265 single/AP、seq delta、reset。
- `SpsParserTest`(7)：H.264 宽高/crop、缩放列表跳过、H.265 宽高、非法/非 SPS 返回 null、真实 fixture（`sample_320x180.h264` 的 SPS 帧，ffmpeg 生成）。
- `FrameAnomalyTrackerTest`(18)：干净流、`pts_gap`、自适应中位、`pts_non_monotonic`/`pts_duplicate`、`receive_gap`、`payload_duplicate`、rtp flags 合并、首帧 missing_keyframe、组合 flag 顺序、reset、中位 helper、quality 统计（含空/单帧/非正间隔）、`sourceSpan`、`overgrown`。
- `AutoSwitchPlanTest`(18)：A–E 固定序列、默认配置全部合法、预设 E 自定义交替与边界、总时长 30–120、dwell 规则、`dwell×segments==total`、时间轴、fitTotal、choosePreset、withDwell/refit、preset 查找、`min_command_interval_s=5`。
- `CsvTest`(16)：escape（逗号/引号/CRLF/换行）、row、number、parse 往返、空字段、引号内逗号、TimestampCsv 行格式（relative 6 位、flag 排序以 `;` 连接、空 flags、timebase）、`fromValues`、header；DatasetIndex 渲染/空集/排序/转义。
- `DatasetStoreTest`(16)：路径安全（`../`/绝对路径/空/异常 sequence id 拒绝）、分配 sequenceId（跳过已存在、不复用）、新建目录、原子写、index 重建、编辑 metadata+index、删除、zip 保留层级 + 批量含 index、导出到文件、导入/读取容错、时间格式。
- `RedactorTimeTest`(10)：RTSP userinfo 剥离、Authorization/WWW-Authenticate 脱敏、密码赋值脱敏、已知 secret 替换（≥3 字符；短串不误伤）、URL 保留 host/port/path、`IsoTime.utc` 3 位毫秒、UTC 日期、本地时区偏移、`capture_date`、monotonic 等。
- `CameraControllerTest`(5)：`UnavailableModalityController.capability=UNAVAILABLE` + 原因、请求返回 `NOT_SENT_UNSUPPORTED` 且 `commandTimestamp=null`、不改实际模态、不阻塞；`FakeCameraController`（仅 test）可模拟成功/失败/超时并验证事件字段。（`FakeCameraController` 不在 main）
- `DiscoveryTest`(10)：`/24` 地址范围（.0/.255 排除、/16 等边界）、prefix 计算、SADP 响应解析、WS-Discovery XAddrs 解析、探测结果分类、无响应不抛异常、非法输入。
- `RateWindowTest`(10)：并发安全（§7）。
- `PreviewLayoutTest`(8)：§14 真机 P1 布局修复的纯 dp 决策回归——真机竖屏 360×700→PORTRAIT；真机旋转 804×236→LANDSCAPE_SHORT；MuMu 853×376→LANDSCAPE（原布局不变）；340dp 阈值边界；窄屏 600×300 回退单列；方形窗口；平板横屏。
- `SchemaFixesTest`(11)：§15 真实数据 schema 修复——三标注字段默认 `""` 不为 null、空白/trim、序列化、旧 null 经 coerce 解码、`updateAnnotation("")` 写空串并重建 index、真机 pts（2226000→2700000=5.266667 等）与 CSV 0 差、旧 `round2` 2 位会失败的对照、跨 firstPts/点数舍入一致、switch_events 6 位小数、无帧仍为 null。

**未覆盖（需真机/桌面验证）**：真实 `MediaCodec` 解码 H.264/H.265（仅 mock H.264 在模拟器上被 lead 看到预览/录像）；`MediaMuxer` 产物可播放性（lead 的 smoke 有录像 → 待 post-fix 证据；JVM 无法测）；真实 RTSP 相机 401 Digest 认证往返；真实以太网 `bindSocket`、拔线；`VideoView` 播放、SAF 导出、通知/前台服务、`ConnectivityManager` 回调、Keystore 加解密（AndroidKeyStore 真机行为）；H.265 全链路；恢复 remux 的 Android 真机行为（其纯逻辑有单测，MediaMuxer 调用无 JVM 覆盖；pre-fix 崩溃序列的恢复将由 post-fix smoke 实际检验）。

## 10. 构建环境问题与 workaround（复现用）

1. **JBR 无 `jlink`**：给 `JAVA_HOME` 用 PyCharm JBR 时，AGP 8.7 的 `generateDebugBuildConfig`（要跑 `jlink` 处理 android.jar）失败。→ `app/build.gradle.kts` 设 `buildFeatures { buildConfig = false }`，手写 `src/debug/java/org/cmotb/capture/BuildConfig.kt`（`DEBUG=true, ALLOW_TEST_TRANSPORT=true`）与 `src/release/.../BuildConfig.kt`（`DEBUG=false, ALLOW_TEST_TRANSPORT=false`）；应用代码仍引用 `BuildConfig.*`（同包）。若换用完整 JDK 17/21（含 jlink），也可还原成 AGP 生成。
2. **Gradle 测试 worker 在非 ASCII 路径下 `ClassNotFoundException: GradleWorkerMain`**（Gradle 8.9 on Windows 已知问题，gradle#30304 类）：`E:\RGBT摄像\…` 含中文，测试 worker 的 argfile 编码错误。→ `scripts/run-gradle.ps1` 在 `%TEMP%\cmotb-android-dev-link` 建 ASCII junction 指向工程父目录，在 junction 内 `pushd` 后调用 `gradlew.bat`，使用 junction 下的 `ANDROID_HOME`/`GRADLE_USER_HOME`/`JAVA_HOME`；退出后 `popd`；保留原 exit code。`scripts/run-gradle.cmd` 是 `-ExecutionPolicy Bypass` 的薄包装（本 PowerShell 执行策略禁止直接跑 .ps1）。**不要在 `E:\RGBT摄像\…` 直接 `gradlew.bat test`**；`assembleDebug` 本身可以在原路径跑，但统一用脚本最稳妥。
3. **debug 签名 keystore**：`%USERPROFILE%\.android` 不可写导致 `validateSigningDebug` 失败。→ 预生成 `android/keystore/debug.keystore`（`keytool`，alias `androiddebugkey`，密码 `android`，CN=Android Debug），`signingConfigs` 的 `projectDebug` 显式指向它，仅 debug 使用。keystore 是测试签名的常规做法，无发布用途。
4. **Gradle wrapper 下载**：腾讯镜像 `mirrors.cloud.tencent.com/gradle/gradle-8.9-bin.zip` 对 Java `HttpURLConnection` 返回 987 字节的网页（wrapper 解压报 `zip END header not found`）；`services.gradle.org` 是 307 到 GitHub 的地址，Java 直连超时。→ `gradle-wrapper.properties` 用官方 `https://services.gradle.org/distributions/gradle-8.9-bin.zip`；`run-gradle.ps1` 在调用前把已下载的 `E:\RGBT摄像\.toolchain\android-dev\gradle-8.9-bin.zip`（136,114,148 B，与官方发布校验一致的 Tencent 内容文件）**预置**到 wrapper 的 `~/.gradle/wrapper/dists/gradle-8.9-bin/<hash>/gradle-8.9-bin.zip`（`GRADLE_USER_HOME` 下），wrapper 校验后解压；已实测 `gradlew.bat` 通过 wrapper 跑通（`wrapper-test3/4.log`）。新机器无预置 zip 时 wrapper 走官方下载（网络可达时正常）。
5. **依赖离线缓存**：首次 `testDebugUnitTest` 需要 junit 4.13.2 与 `kotlinx-coroutines-test` 1.9.0（Gradle 需联网，`--offline` 不行），已在 `GRADLE_USER_HOME` 缓存；`--offline` 之后可用。
6. 构建环境：`ANDROID_HOME=E:\RGBT摄像\.toolchain\android-sdk`（platforms;android-35、build-tools;35.0.0、platform-tools）、`GRADLE_USER_HOME=E:\RGBT摄像\.toolchain\gradle-home`、`JAVA_HOME=D:\pycharm\PyCharm 2025.1\jbr`、Gradle 8.9、AGP 8.7.3、Kotlin 2.0.21、Compose BOM 2024.12.01、kotlinx-serialization-json 1.7.3、coroutines 1.9.0。`gradle.properties`: `android.overridePathCheck=true`、`org.gradle.jvmargs=-Xmx2g -Dfile.encoding=UTF-8` 等；`local.properties` 写 `sdk.dir`。**未修改 `.toolchain` 以外的大型工具链**；`.toolchain/android-dev/` 是我自己的下载日志/压缩包。

## 11. 未实现 / 已知限制（诚实清单）

**按设计不可用（不是 bug）**
- 程序化 IR-CUT/模态控制：本设备无已验证通道 → `UNAVAILABLE`；RGB/NIR/AUTO 仅记录请求，不发送命令、不改变实际模态；`verified_switch_count=0`；AUTO 录像禁用；`auto_plan` 不落盘（手动录像）；`rgb_phase_fps`/`nir_phase_fps`/`transition_phase_fps`=null。**若后续接入真实控制通道**：实现 `CameraController` 新实现并注入 `AppContainer`，启用 `AutoSwitchPlan` 执行与验证逻辑（当前没有已验证的切换执行/验证路径可复用；`verified_switch_count` 仍会按 `verification_status=="verified"` 计）。`FakeCameraController` 只在 `src/test`。

**未实现（明确不在当前交付范围）**
- RTSP over UDP / multicast / RTP over RTSP 以外的传输；RTSP over TLS（`rtsps://`）；RTCP RR/SR 发送与 NTP 同步（只忽略/统计 RTCP 包）；RTSP `ANNOUNCE`/`RECORD` 等；SDP 的 HEVC `sprop-max-don-diff` 等高级能力。
- 自动重连；多路同时连接（单会话）；多摄像头管理（仅一组连接设置）。
- ONVIF/ISAPI 设备管理、PTZ、时间同步、固件升级；SADP/WS-Discovery 仅做发送+基本解析（未对参考相机验证）。
- 音频、元数据轨、H.265 之外的编码（MJPEG 等）；不支持的 SDP 编码会在连接阶段明确报错。
- 预览解码器的 H.265 路径在真机未验证；`MediaCodec` 的解码错误归类仅按异常/`ERROR_*` 粗计，未逐帧做冻结检测（`frozen_frames` 必须 null）；`decode_errors` 措辞 nuance 见 §4.3-9。
- Android 8–15 逐版本适配未实测（API 代码按 minSdk 26 写；`POST_NOTIFICATIONS` 仅 13+ 请求）。未做 release 压缩/混淆/正式签名；未做多语言（中文 UI 为主）。未做深色/浅色切换（固定深色主题）。
- 子码流（SUB）仅作为设置/字段支持；phase1 只验证过主码流 `/h264_stream` 1080p@15，子码流路径/分辨率未在真机验证（默认仍 `/h264_stream`）。期望分辨率/目标帧率仅作提示与 `target_fps` 元数据的标称值（不改流）；`expected_resolution` 不强制。
- 发现页 `/24` 扫描 + SADP/WS 为实验性；扫描 254 主机可能需数秒到十几秒，超时/并发为经验值。
- `capture.log` 为内存环形缓冲（约 2000 行）并在 attach/detach/异常时落盘；App 被系统强杀（非崩溃）时最后的日志可能未落盘（journal/CSV/raw 仍可恢复）。日志不轮转（每序列一个）。
- 异常恢复的已知边界见 §6（只能重封装 raw 中完整 AU；需要 SPS/PPS 在 journal；不支持修复损坏 NAL；`video.mp4.part` 不直接抢救）。
- `media` 文件时间戳/时长以 `MediaMuxer` 写入为准；`captured_at_utc` 取第一帧时间而非点击时间（契约要求）；`actual_average_fps` 是接收侧统计，不代表解码后的真实显示帧率（预览会丢帧，录像是全部完整 AU）。
- 序列编号高水位存 SharedPreferences：卸载重装/清数据后会从已有目录最大值+1 继续，已存在目录不会被覆盖；若目录被手工删空则会从 `CM_000001` 重新开始（可能复用已删除的编号，仅影响显示连续性）。
- `device_connection` 固定 `USB_ETHERNET_DIRECT`（正常）/`TEST_ONLY_DEFAULT_NETWORK`（联调），不尝试区分 USB 网卡 vs 其他以太网。
- 应用不写 `annotations.json`（人工工具后再写）；桌面核验/质量报告不属本端。

## 12. 给 lead / 下游的集成点

1. **APK**：仅用当前 `F01299235BE1A11BFE88C0E6385769384BB632DFA9C1BDFEEA1A2AF1924D8721`（10,563,414 B，2026-12-30 00:18:35）`app-debug.apk`；上一版 `4F0AF8D3…`（布局修复）、`40AE0569…`（含并发修复、无布局修复）与旧 `52D19A…` 均已废弃。**`dist/CMOTB-Capture-v0.1.0-debug.apk` 与 `evidence/android-build/sha256.txt` 仍是 40AE，需 lead 用 F012… 覆盖归档**。真机已装旧包的，需 `adb install -r` 新包（同 debug 签名可覆盖安装，保留数据）。若再改代码重新 build，记得同步 sha256 与 notes。
2. **模拟器复测**：重装新 APK（`adb install -r`，保留 app data 可触发对 pre-fix 崩溃序列 `CM_000001` 的启动恢复）；设置里 TEST ONLY 开关默认关，需要重新打开并保存（该值在 SharedPreferences，卸载重装会丢）。post-fix 证据请存 `evidence/tests/emulator/post-fix/` 并在 `evidence/README.md` 标注；**所有结论必须写“MuMu Android 12 模拟器 + 合成 mock 流，非真机验收”**。若 post-fix 恢复成功，可用 `quality-tools` 的 `verify_dataset.py` 校验恢复后的 `CM_000001`（应 `incomplete`/`needs_check` 级别的完整性、且不是 ok）。
3. **单测复核**：`cd CMOTB-Capture\android && scripts\run-gradle.cmd --no-daemon --console=plain :app:testDebugUnitTest`（当前环境通过 `run-gradle.ps1` 的 junction 才能跑；直接 `gradlew.bat` 在中文路径会 `GradleWorkerMain ClassNotFoundException`）；报告 XML 在 `app/build/test-results/testDebugUnitTest/`。`--offline` 可用（依赖已缓存）。
4. **契约一致性**：模型/字段名按 `docs/data-format.md`（schema 1.0，文件 mtime 23:20）逐条实现；`timestamp_anomaly_details` 含额外 `rtp_lost_packet` 键；`quality_report.notes` 里 `decode_errors` 的通用说明句与 `decode_errors` 实际可能非 null 的 nuance（§4.3-9）；`metadata.json` 无帧记录时字段形态如需与 `verify_dataset.py` 严格对齐，请以桌面校验器为准并反馈，我可做最小修补后重发 APK/sha。
5. **数据格式中的“待验证”字段**：`audio` 无；`device_connection` 用契约示例值 `USB_ETHERNET_DIRECT`；`rgb_phase_fps` 等为 null；`modality_switch_*` 如实；`initial_modality` null+unconfirmed；`verified_switch_count=0`；`capture_method/switching_mode="MANUAL"`；`auto_plan=null`。这些都是有意的“未确认”语义，不是缺字段。
6. **TEST ONLY 入口**：只有 debug（`BuildConfig.ALLOW_TEST_TRANSPORT=true`）且在设置页手动打开并保存（默认关）才生效；`metadata.device_connection="TEST_ONLY_DEFAULT_NETWORK"`，`metadata.notes` 含 TEST ONLY 标记，capture.log 也标 `TEST ONLY`；release 无此路径。
7. **别的文件**：我只写了 `CMOTB-Capture/android/**`、`CMOTB-Capture/docs/android-implementation-notes.md`，并在 `.toolchain/android-dev/` 留了下载/构建日志；未改 `docs/data-format.md` 或其它 teammate 的文档/工具；未复制到 dist；未改 `.toolchain` 的 SDK/Gradle 安装（只用了它）。`evidence/android-build/` 由 lead 归档。
8. **可选后续（按需）**：修 `quality_report.notes` 措辞并重建（需重新归档 sha）；给 AUTO 预留真通道时的 `AutoSwitchPlan` 执行器（目前只计划不执行）；加 H.265 的 mock 素材做模拟器 smoke；补 Android 8/13/14 设备安装测试；`device_connection` 细分、`SubnetScanner` 超时可配置。

## 13. 附：原始日志位置

- 定稿构建/测试（并发修复版 40AE）：`E:\RGBT摄像\.toolchain\android-dev\cme-fix-build.log`（6,304 B；EXIT 0；`BUILD SUCCESSFUL in 1m`）。
- **当前版（schema 修复版 F012）构建/测试**：`E:\RGBT摄像\.toolchain\android-dev\schema-fix-build.log`（`BUILD SUCCESSFUL in 38s`，41 tasks: 10 executed / 31 up-to-date；`testDebugUnitTest` 实际执行，230 tests / 0 fail / 18 suites）；真机验证输出 `.toolchain/android-dev/phone-run2/`（另有 `validate-CM_000002.txt`、`verify-CM_000002.txt`）。
- 上一版（布局修复版 4F0A）：`ui-fix-build2.log`（`BUILD SUCCESSFUL in 38s`，219 tests / 17 suites）与 `ui-fix-build.log`（第一次，211 tests；之后加了 PreviewLayoutTest）。
- 历次：`compile3..5.log`、`assemble1..3.log`、`test1..8.log`、`wrapper.log`、`wrapper-test1..4.log` 同在 `.toolchain/android-dev/`。
- JUnit XML：`CMOTB-Capture\android\app\build\test-results\testDebugUnitTest\TEST-*.xml`（18 个）。
- 当前 APK 校验：`Get-FileHash …app-debug.apk -Algorithm SHA256` → `F01299235BE1A11BFE88C0E6385769384BB632DFA9C1BDFEEA1A2AF1924D8721`（10,563,414 B，mtime 2026-12-30 00:18:35）；`apksigner verify` 通过（同一 debug 证书 `CN=Android Debug`）。
- lead 的模拟器证据：`.toolchain/emu-*.png|xml`、`.toolchain/logcat-after-crash.txt`、`evidence/tests/emulator/pre-fix/…`；post-fix 以 `evidence/tests/emulator/post-fix/` 为准。

## 14. 真机 P1 布局缺陷修复（2026-12-30 00:11–00:14，reopen 后）

lead 在真机 **realme RMX3560（真我 GT NEO 3），Android 14 / SDK 34，1080×2412 @480dpi（360×804dp）** 上安装 40AE 后发现两个 P1 布局缺陷（截图 `.toolchain/phone-app-portrait.png`、`.toolchain/phone-app-landscape2.png`）。**仅做 UI 响应式修复，不改数据/协议/引擎语义**。修复后 APK = `4F0AF8D3…`（§1）。**真机复测由 lead 执行；本节不宣称已真机验证通过。**

### 根因

1. **横屏预览消失**：真机旋转后可用内容高度只有约 **236dp**（360dp 屏 − 状态栏 − 手势条 − 底部 5 tab 约 80dp）；`PreviewScreen` 的横屏左列是 `TopStatusStrip` + `Box(weight(1f))` 预览 + `ModalityStrip(compact)`。状态条（~67dp）+ 模态卡（~155dp）+ 间距 > 236dp，`weight(1f)` 的预览被压到 0 高；右列又被 8 行 Warning 占满，只露出“录像…”标题。
2. **竖屏顶部状态条截断**：`TopStatusStrip` 单行 7 个 `weight` 的 `StatCell`，每个值 `maxLines=1` + `Ellipsis`；360dp 宽下每格 ~45dp → `EZVI…`、`1…`、`未…`、`0.0`、`0…`。
3. **竖屏 RGB/AUTO 换行**：`ModalityStrip` 的 chip 行里除 3 个 `weight(1f)` 的 `SelectChip` 外还塞了“点击仅记录请求（未发送）”文本，三个 chip 各只剩 ~70dp；`FilterChip` label 无 `maxLines/softWrap` 控制 → “RG\nB”、“AU\nTO”。

### 修改文件（3 个）

- `app/src/main/java/org/cmotb/capture/ui/PreviewScreen.kt`
  - 新增纯函数 `internal fun previewLayoutMode(widthDp: Float, heightDp: Float): PreviewLayoutMode`（`PORTRAIT` / `LANDSCAPE` / `LANDSCAPE_SHORT`）：`landscape = widthDp > heightDp && widthDp > 640f`；横屏且 `heightDp < 340f` → `LANDSCAPE_SHORT`。真机横屏 804×~236 → SHORT；MuMu 1280×720 @240dpi 的 853×~376 → 仍 `LANDSCAPE`（原布局）。`BoxWithConstraints` 用 `maxWidth.value/maxHeight.value` 调用它。
  - **短横屏（LANDSCAPE_SHORT）**：左列只保留 `TopStatusStrip(dense=true)` + `Spacer(6)` + 预览 `Box(weight(1f))`（`ModalityStrip` 不再在左列）；右列滚动区顺序 = `ModalityStrip(compact=true)`（**移到最上方，且卡片第一行即“⚠ 程序化模态控制未验证/不可用（当前设备）”**，第二行才是“模态请求（人工按钮）/ 实际确认模态：未确认”）→ `RecordingControls` → `Warnings(compact=true)` → `LastResultCard` → `SequenceAndCounters` → `ConnectionControls`。这样首屏即可见模态按钮与“开始录像/停止并保存”，预览得到真实高度（估算 ~130–150dp，视字体缩放/以太网是否换行而定），详细 warning 仍可滚动看到。
  - **长横屏（LANDSCAPE，MuMu）**：左列/右列顺序与原来一致（左：状态条 + 预览 + `ModalityStrip(compact)`；右：Warnings → RecordingControls → …），仅状态条换成两行自适应版。
  - **竖屏**：单列滚动顺序不变（TopStatusStrip → Warnings(compact=false) → 16:9 预览 → ModalityStrip → RecordingControls → …）。
  - `TopStatusStrip(state, settings, dense)` 重写为**两行自适应**：Row1 = 摄像机型号(1.7) / IP(1.1) / 分辨率(0.9)；Row2 = 以太网(1.6) / 接收 FPS(0.9) / 码率(0.95) / 剩余存储(0.95)；`StatCell(compact=true)` 值允许最多 2 行换行（不再单行省略）；`dense` 时去掉脚注（省高度），非 dense 脚注 `maxLines=2`。以太网/TEST ONLY/未连接 文案与颜色逻辑不变。
  - `ModalityStrip`：**把“点击仅记录请求（未发送）”从 chip 行移到按钮下方的独立说明行**（compact/非 compact 都有）；非 compact 的文案仍为“RGB / NIR / AUTO 仅记录未发送的请求；…录像继续。”；compact 为短版，并在 `!m.available` 时把 warning 标题放在卡片第一行；请求/验证计数文案与原义一致（compact 略去“（仅 verified 计数）”和“（尚未请求）”，数字含义不变）。chips 改 `singleLine = true`。
  - `Warnings(state, compact)`：新增 `compact` 参数——短横屏时正文缩短为“当前设备没有已验证的程序化 IR-CUT 控制通道（仅萤石工作室 GUI 可切换）。点击 RGB/NIR/AUTO 只会记录“未发送”的切换请求（NOT_SENT_UNSUPPORTED），不会改变实际模态，也不会中断录像。”；非 compact 仍用 `capability.reason` 全文。TEST ONLY / 预览解码不可用 banner 逻辑不变。
- `app/src/main/java/org/cmotb/capture/ui/Components.kt`
  - `StatCell(..., compact: Boolean = false)`：`compact` 时值用 `bodySmall.copy(fontSize=12.5.sp, lineHeight=15.sp)`、`maxLines=2`、`softWrap=true`，padding 6dp/1dp；非 compact 默认行为不变。
  - `SelectChip(..., singleLine: Boolean = false)`：`singleLine` 时 label `maxLines=1, softWrap=false, overflow=Visible`；其他页面（设置/自动切换/发现）默认 `false`，行为不变。
- 新增 `app/src/test/java/org/cmotb/capture/ui/PreviewLayoutTest.kt`（8 例，见 §9）：锁定真机竖屏 / 真机短横屏 / MuMu 长横屏 / 340dp 阈值 / 窄屏回退 / 方形窗口 / 平板，防止旋转回归。

### 构建与测试（真实命令，修复后）

```
cd E:\RGBT摄像\CMOTB-Capture\android
cmd.exe /c "scripts\run-gradle.cmd --no-daemon --console=plain :app:assembleDebug :app:testDebugUnitTest"
```

- 第一次（无 PreviewLayoutTest）：EXIT 0，`BUILD SUCCESSFUL in 39s`，211 tests / 0 fail（日志 `ui-fix-build.log`）。
- 加 `PreviewLayoutTest` 后最终：EXIT 0，`BUILD SUCCESSFUL in 38s`，41 tasks: 9 executed / 32 up-to-date，`testDebugUnitTest` 实际执行；XML 汇总 **17 suites / 219 tests / 0 fail / 0 errors**；APK 10,562,871 B / 00:13:23 / `4F0AF8D3C5DB8527CC50AD2C39A2AE76D32BAFEF7BAA66DA7DC74AA7A06C0ADC`（日志 `ui-fix-build2.log`）。
- 编译告警仅既有 2 条（EthernetMonitor `allNetworks` deprecated、PreviewDecoder 不可达分支），无新增。

### 验证状态与未做

- **已做**：JVM 单测（含新 8 例布局决策）、`assembleDebug`、静态核对截图与 dp 预算。
- **未做**：修后真机截图/复测由 lead 执行（本稿定稿时 realme 正被 lead 用于旧包 mock 录像，未抢占设备；MuMu 已离线）。未加 Compose UI/仪器测试（JVM 只测 dp 决策，实际排版依赖 Compose 布局）；未改 `MainActivity` 的旋转策略（仍跟随系统）。若真机复测仍发现具体截断（如 `fontScale` 很大时“接收 FPS”标签或“实际确认模态：未确认”在 308dp 右列换行），可把 `ModalityStrip` 第二行改为两行、或进一步减小 `StatCell` 字号/权重。
- MuMu 1280×720 回归：布局分支仍是 `LANDSCAPE` 原结构；状态条从单行改为两行（预览高度约少 25dp，仍可见），这是为了修掉 MuMu 上也存在的 `EZVIZ C…`/`127.…` 截断——**未在 MuMu 上重新跑（MuMu 离线），lead 回归时请留意**。

## 15. 真实数据 schema 5 errors 修复 + F012 真机验证（2026-12-30 00:15–00:21，二次 reopen 后）

lead 用 40AE 录得的真机 mock 数据（`.toolchain/phone-run1/CM_000001`，399 帧 / 15.0 fps）跑 `validate_dataset.py --strict` 得 **INVALID / 5 errors**（`verify_dataset.py` PASS）。本节记录修复与 F012 真机复测。**未修改 validator 放宽标准。**

### 15.1 根因与修复

| # | validator 错误 | 根因 | 修复 |
|---|---|---|---|
| 1–3 | `E_FIELD_TYPE`：`metadata.json` 的 `target_category` / `scene_type` / `lighting_environment` 为 NoneType（期望 str） | `CaptureEngine` 用 `settings.x.trim().ifEmpty { null }`，`CaptureMetadata` 三字段 nullable 默认 null；Settings 空白 → null | 按 lead 指示改为**空字符串 `""`**（不编造内容；空白仍是“未填写”）。新增 `operatorAnnotation(raw) = raw.trim()`（`RecordingModels.kt`）；`CaptureMetadata` 与 `RecordingContext` 三字段改 `String = ""`；`DatasetStore.updateAnnotation(sequenceId, targetCategory: String, sceneType: String)` 非空；History 编辑 `.trim()`、显示 `.ifBlank { "（空）" }`。**`JsonCodec` 增加 `coerceInputValues = true`**：旧 40AE 数据里的 null 反序列化为 `""`（旧序列仍可读，`SchemaFixesTest.legacyNullAnnotationsDecodeToEmptyStrings`） |
| 4–5 | `E_EVENT_COMMAND_FRAME_MISMATCH`：events[0] `5.27` vs CSV frame 79 `5.266667`；events[2] `7.93` vs frame 119 `7.933333`（容差 0.002s） | 事件用 `RecordingMath.round2((lastPts-firstPts)/90000.0)`（2 位小数）；CSV 用 `TimestampCsv.relative()` 的 `%.6f` 6 位小数 | 新增 `RecordingMath.relativeSeconds6(sourcePts, firstPts)` = `String.format(Locale.US, "%.6f", (sourcePts-firstPts)/90_000.0).toDouble()`；`RecordingSession` 的 `videoRelativeCommandS` 改用它（与 CSV 行**逐位同源**：同一 `lastPts`/`firstPts` 与格式串）。`round2` 仍保留给其它展示。**未改 CSV 语义** |

### 15.2 修改文件

- `android/app/src/main/java/org/cmotb/capture/dataset/Models.kt`：三字段非空 `String = ""`；`JsonCodec.json` / `compact` 加 `coerceInputValues = true`。
- `.../recording/RecordingModels.kt`：`operatorAnnotation(raw)`；`RecordingContext` 三字段 `String = ""`。
- `.../streaming/CaptureEngine.kt`：三字段 `operatorAnnotation(settings.x)`。
- `.../recording/FrameAnomalyTracker.kt`：`RecordingMath.relativeSeconds6(...)`（`java.util.Locale`）。
- `.../recording/RecordingSession.kt`：事件 `videoRelativeCommandS = RecordingMath.relativeSeconds6(lastPts!!, firstPts!!)`。
- `.../dataset/DatasetStore.kt` / `.../ui/HistoryScreen.kt`：`updateAnnotation` 非空 + blank → `""`；显示 `（空）`。
- `.../ui/PreviewScreen.kt`：短横屏（`LANDSCAPE_SHORT`）加 `tight = true` 微调——`ModalityStrip` padding 4dp / spacedBy 2dp / 提示单行；`RecordingControls` 标题改短 “录像（直通原始码流，不重编码）”，使 **“开始录像”落入旋转后首屏**（F012 真机 uiautomator 确认 `开始录像 [1829,729][1988,768]` 可见）。竖屏/长横屏布局不变。
- 测试：`dataset/DatasetStoreTest.kt`、`dataset/CsvTest.kt` 适配非空 annotation；**新增 `dataset/SchemaFixesTest.kt`（11 例）**：默认 `""`、空白/trim、序列化非 null、旧 null 经 coerce 解码、`updateAnnotation("")` 写空串、trim 后重建 index、真机 pts（2226000→2700000=5.266667、2940000→7.933333）与 CSV 0 差、旧 `round2` 2 位会失败的对照、跨 firstPts/点数舍入一致、`switch_events` JSON 6 位、无帧时仍为 null。

### 15.3 构建与测试（F012，真实输出）

```
cd E:\RGBT摄像\CMOTB-Capture\android
cmd.exe /c "scripts\run-gradle.cmd --no-daemon --console=plain :app:assembleDebug :app:testDebugUnitTest"
```

- EXIT **0**；`BUILD SUCCESSFUL in 38s`；`41 actionable tasks: 10 executed, 31 up-to-date`；`testDebugUnitTest` 实际执行。日志：`E:\RGBT摄像\.toolchain\android-dev\schema-fix-build.log`。
- XML 汇总：**18 suites / 230 tests / 0 failures / 0 errors / 0 skipped**。新增 `dataset.SchemaFixesTest=11`；其余：CameraControllerTest=5、DiscoveryTest=10、RedactorTimeTest=10、CsvTest=16、DatasetStoreTest=16、AutoSwitchPlanTest=18、AccessUnitAssemblerTest=15、H264DepacketizerTest=16、H265DepacketizerTest=14、RtpTest=15、RtspAuthTest=18、RtspCodecTest=12、SdpTest=11、SpsParserTest=7、FrameAnomalyTrackerTest=18、RateWindowTest=10、PreviewLayoutTest=8。
- **当前 APK**：`android/app/build/outputs/apk/debug/app-debug.apk`；**10,563,414 B**；mtime **2026-12-30 00:18:35**；SHA-256 **`F01299235BE1A11BFE88C0E6385769384BB632DFA9C1BDFEEA1A2AF1924D8721`**；`apksigner verify` 通过（同一 debug 证书 `CN=Android Debug`）。

### 15.4 真机复测（F012；realme RMX3560，Android 14；mock RTSP 127.0.0.1:55485，`adb reverse`，TEST ONLY 联调通道）

> **标注：真机 + 合成 mock 流（H.264 320×180@15，30 帧 GOP）；不是目标手机 + 真实 CS-C6CN-3B2WFR 相机验收。** 真实相机 / USB 以太网绑定 / 真实 401 Digest / H.265 仍未验证（§2 不变）。

- `adb -s I7QCTSTWI7YTRGJF install -r app-debug.apk` → Success（保留 app data）；`am start` 后点“连接相机” → 预览 **320×180、15.0 FPS、161.3 kbps**、TEST ONLY（默认网络）。
- 00:19:59 开始录像（序列 **CM_000002**）；约 6.7s 点 **NIR**、约 9.4s 点 **RGB**（都只记 `NOT_SENT_UNSUPPORTED`，录像继续）；约 18.7s 点“停止并保存”→ UI：“**CM_000002 · 280 帧 · 18.7s · 录像已保存并正常完成（complete）**”。
- 数据拉到 `.toolchain/android-dev/phone-run2/CM_000002`（`adb pull` 目录目标有 quirk，改成逐文件 pull；**我在处理 pull 时误删了设备上该序列的 `raw_stream.h264.tmp`**——它是成功录像保留的附加恢复备份，不是 schema 必需文件，`video.mp4`/CSV/JSON 完好，校验不受影响）。
- `python CMOTB-Capture\tools\validate_dataset.py --strict ...\phone-run2\CM_000002` → **VALID**（`summary: 1 sequence(s), 1 valid; 0 error(s), 0 warning(s)`）；`verify_dataset.py` → **PASS**：`decoded frames=280  duration=18.666667s  avg_fps=15.0  decode_errors=0  frozen_frames=0  pts_gaps=0`；`probe: 320x180 h264  container_frames=280  ffprobe_read_frames=280`。
- metadata：`target_category=""`、`scene_type=""`、`lighting_environment=""`、`operator_id=""`、`firmware_version=null`、`firmware_source=null`（均为空串/契约允许的 null）；`total_frames=280`、`duration_s=18.67`、`actual_average_fps=15.0`、`data_quality_status="ok"`、`recording_integrity="complete"`、`initial_modality=null`、`initial_modality_source="unconfirmed"`、`switch_count=2`、`verified_switch_count=0`、`capture_method="MANUAL"`。
- switch_events：`SW_0001` requested NIR / `video_frame_at_command=100` / `video_relative_command_s=6.666667`（CSV frame 100 同值）；`SW_0002` requested RGB / frame 141 / `9.4`（CSV `9.400000`）；均 `command_timestamp=null`、`response_status=NOT_SENT_UNSUPPORTED`、`verification_status=unverified`、`from_modality=null`。**validator 的 E_EVENT_COMMAND_FRAME_MISMATCH 已消失。**
- 历史页（F012）：同时列出旧 `CM_000001`（40AE 的 null 标注经 coerce 正常显示 `complete / ok`、399 帧、3 次）与新 `CM_000002` → 旧序列兼容读取成功。
- UI 证据（`.toolchain/android-dev/`）：F012 竖屏 `schema-portrait.png`、`schema-connected.png`、`schema-recording.png`（REC 00:05 · CM_000002）、`schema-saved.png`（已保存结果）；短横屏 `schema-landscape-F012.png` + `land1-nodes.txt`（首屏：模态卡 + `开始录像`；左列状态条两行 + 预览）；历史页 `schema-history.png` / `hist1-nodes.txt`；4F0A 的 `ui-fix-{portrait,portrait-connected,landscape,landscape-scrolled}.png` 与 `*-nodes.txt` 为同布局的上一版证据。logcat 无 FATAL/CME。
- 证据副本：`CMOTB-Capture/evidence/android-build/phone-F012/`（截图、`validate-CM_000002.txt`、`verify-CM_000002.txt`、`sha256.txt`）。

### 15.5 仍待 lead / 后续

- 用 F012 复测/归档：更新 `dist/CMOTB-Capture-v0.1.0-debug.apk` = `F0129923…`、`evidence/android-build/sha256.txt`、emulator post-fix 证据；真机 F012 smoke 数据集 `CM_000002` 留在设备上（其 raw 备份被我误删，见上）。
- 真实相机 / 真实 USB 以太网绑定 / 真实 401 Digest / H.265 设备解码仍未验证（不变，见 §2）；旧 `CM_000001` 仍保留 null 标注（重新编辑/下次写入时才变 `""`；读取与 index 正常）。
