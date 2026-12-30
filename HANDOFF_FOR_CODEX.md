# HANDOFF FOR CODEX — CMOTB Capture

**时间**：2026-12-30 00:32 Asia/Shanghai  
**工作区**：`E:\RGBT摄像`；本项目目录：`E:\RGBT摄像\CMOTB-Capture`（下称 `CMOTB-Capture/`）。  
**原始需求**：用户（研究生）要一个便携式 RGB‑NIR 跨模态单目标跟踪数据采集系统：Android 手机经 USB‑C 转 RJ45 网线直连 EZVIZ CS‑C6CN‑3B2WFR，离线实时预览、保存原始码流、真实主动 RGB/NIR 切换、自动切换、研究级日志与视频质量校验。**禁止软件灰度伪装 NIR、仅开关补光灯冒充、拼接独立录像、补帧/删过渡帧、用模拟视频冒充真机验收。**

## 1. 先读结论（最重要的交接事实）

**已交付一个真实可构建、可在真机运行的原型系统；但用户定义的最终验收没有通过。**

1. **CS‑C6CN‑3B2WFR 的 RTSP 原始码流、本地认证、萤石工作室 GUI 日夜切换都真实可用；但没有任何已验证的程序化 IR‑CUT/日夜切换通道。**
   - ONVIF / ISAPI 未取得可用响应或支持证据；
   - 海康 HCNetSDK 本地登录返回 **error 41**；SDK 只有 Windows x86/x64，未发现 Android arm64‑v8a 版本；
   - 只有 **萤石工作室 2.25.0.0 GUI** 的「图像 → CCD/日夜转换 → 白天/夜晚/自动」可切换；这不能当作公开 API；
   - 所以 APP 的 RGB/NIR/AUTO 按钮只记录 `NOT_SENT_UNSUPPORTED` 的请求事件，**不向相机发命令、不改变真实模态、不停止录像**；AUTO 执行被禁用。**当前 APP 不能完成真实程序化模态切换，这是未通过的核心原因。**
   - 未向相机写入任何配置（所有本机探针只读）。继续做任何设备写入前必须获得用户明确许可并备份初始配置。
2. **Android 侧只在 realme RMX3560（Android 14 真机）+ 合成 mock RTSP + debug‑only `TEST ONLY` 下验证通过**（预览、录制、保存、质量校验）。**没有在“手机 + CS‑C6CN + 真实以太网/USB‑C 转 RJ45”组合上运行**；用户目前只让手机接了电脑 USB，没接 OTG 网卡。因此用户验收 A–J **全部未通过**。
3. 物理层面的机械 IR‑CUT 位移、近红外光谱响应、红外补光状态 **没有被独立验证**（无拆机、光谱仪或受控照明实验）；目前只有 Studio GUI 操作前后的彩色/黑白画面变化证据。不能仅凭画面对比断言机械切换成功。
4. 25/30 fps 不可用：真实相机主码流约 **15 fps**。如果用户必须 25 fps，只能换设备或接受 15 fps；不可补帧。

## 2. 当前交付物

| 交付 | 位置 / 值 |
|---|---|
| 完整交付包 | `E:\RGBT摄像\CMOTB-Capture-v0.1.0-delivery.zip`，37,152,333 B，SHA‑256 `6f093c31ef49ab55a94e665da64f71223bd2b6d7fdf2b9c74b772b193e4324c3`；校验文件 `...zip.sha256.txt`。308 项，不含 Android build 缓存与 `.toolchain`。 |
| 最终 APK | `CMOTB-Capture\dist\CMOTB-Capture-v0.1.0-debug.apk`，10,563,414 B，SHA‑256 `f01299235be1a11bfe88c0e6385769384bb632dfa9c1bdfeea1a2af1924d8721`；APK 版本名 F012。 |
| 工程总览 | `CMOTB-Capture\README.md`（先读“先读结论”、§4 A–J 状态、§6 下一步）。 |
| 真实测试报告 | `CMOTB-Capture\docs\real-device-test-report.md`：§1.5 为 2026‑12‑30 真机 mock 联调，§2 为 A–J 未通过表，§4 为继续验收所需条件。 |
| 兼容性/控制可行性 | `CMOTB-Capture\docs\compatibility-report.md`；`CMOTB-Capture\docs\research\programmatic-control-feasibility.md`；`CMOTB-Capture\docs\research\web-protocol-research.md`。 |
| 使用/网络/格式/工具/适配 | `docs/app-usage-guide.md`、`docs/networking-guide.md`、`docs/data-format.md`、`docs/quality-tools.md`、`docs/adaptation-guide.md`、`docs/android-implementation-notes.md`、`android/README.md`。 |
| 质量工具 | `CMOTB-Capture\tools\validate_dataset.py`、`verify_dataset.py`、`build_dataset_index.py`、`export_dataset.py`、`mock_rtsp_server.py`；单测在 `CMOTB-Capture\tests\tools\`。 |
| 证据 | `CMOTB-Capture\evidence\README.md`、`evidence\SHA256SUMS.txt`（166 项）、`evidence\tests\real-phone\`、`evidence\android-build\`、`evidence\stage1\`、`evidence\network\`。 |

### Android 版本历史（避免再看旧 hash）

- **e01e**：首次成功构建；MuMu Android 12 模拟器录制约 18 s 时暴露 `RateWindow` 跨线程 `ConcurrentModificationException`；旧。
- **40AE**：`RateWindow` 全读写加锁修复；首次真机安装；发现短横屏预览高度 0 和 5 个 validator errors（`CM_000001`，旧，不纳入通过数据）；旧。
- **4F0A**：布局修复，真机竖屏/旋转横屏验证；schema 未修；旧。
- **F012（当前）**：布局 tight 微调 + schema 修复；**18 suites / 230 tests / 0 fail**；真机 `CM_000002` `validate --strict` VALID、`verify` PASS。构建日志在 `evidence\android-build\phone-F012\schema-fix-build.log`。

## 3. 已验证的真实相机事实（Windows 侧；全部只读，无写入）

- 型号 CS‑C6CN‑3B2WFR；固件 `V5.2.7 build 200109`；设备类型 140004。
- 直连时相机 `169.254.31.179/16`（DHCP=true）；Windows 网卡 `192.168.1.100/24` + 临时副地址 `169.254.31.178/16`；**临时副地址已移除**（`evidence/network/network-after.json`）。不要把它当成常驻配置。
- 全 TCP 扫描 1–65535 发现 6 个开放端口：**554、8000、8200、9010、9020、50100**；80/443/8899 等超时（不是 refused）；8000 TCP 建连后约 2.5 s 0 字节，非 HTTP/RTSP；不要凭端口开放推断协议。
- RTSP：`rtsp://<本地用户名>:<本地密码>@169.254.31.179:554/h264_stream`（凭据不入库/日志）；OPTIONS 200，DESCRIBE 401 Digest（也支持 Basic）；**主码流 1920×1080、H.264、约 15 fps**；60 s 样本 921 帧（15.3 fps，有少量 PTS 轻微回退），150 s 样本约 14.99 fps；**不支持 25/30 fps**。RTSP over TCP 可解码。
- Studio GUI 日夜切换：阶段一 84 s 同会话录像（1252 帧）中，夜晚模式约在 frame 622、回到白天约 frame 1199；视频连续，无重连、无解码错误。只证明 GUI 可切换，不证明 API；受“10 分钟超过 3 次锁 1 小时”限制。
- Windows HCNetSDK：登录/能力检查返回 error 41；DLL 仅 x86/x64，无 Android arm64；ONVIF/ISAPI 无支持证据。公开资料调研与设备实测均写入报告。
- 设备时间是假的（RTSP Date 为 1970 等）——**不要拿设备墙钟当曝光时间**。

## 4. Android 已完成与真机 mock 证据

- 工程：Kotlin + Jetpack Compose；包 `org.cmotb.capture`，`versionName 0.1.0`，`versionCode 1`，minSdk 26，target/compileSdk 35；debug 签名（工程内一次性 keystore，v2 通过）；release 未签名、未验证。
- 代码：`CMOTB-Capture\android\app\src\main\java\org\cmotb\capture\`（46 个 `.kt`，约 9.9k 行）分层 `connection/protocol/camera/streaming/recording/modality/dataset/settings/core/diagnostics/ui/service`；`src/test` 18 套测试、230 例。
- 功能：RTSP over TCP（Digest/Basic、SDP、H.264/H.265 depacketize）、MediaCodec 预览、MediaMuxer 原码流直通录制（不重编码、不补帧）、自动切换计划（A–E/自定义，但当前控制不可用时禁用执行）、前台服务、存储检查、序列目录（`video.mp4` / `metadata.json` / `switch_events.json` / `timestamps.csv` / `quality_report.json` / `capture.log`）、历史列表、zip 导出、设置、诊断、`TEST ONLY`（仅 debug）。
- 真机：**realme RMX3560（真我 GT NEO 3，Android 14 / SDK 34，1080×2412@480dpi，360×804dp）**，USB 调试。用 `adb reverse tcp:55485 tcp:55485` 回连 PC 的 `tools/mock_rtsp_server.py`（合成 320×180 H.264 @15，无鉴权，loop），App 设为 `127.0.0.1:55485/h264_stream` 并开 `TEST ONLY`。
  - 录制 `CM_000002`：**280 帧 / 18.666667 s / 15.0 fps / 320×180**；`validate_dataset.py --strict` → **VALID（0 error / 0 warning）**；`verify_dataset.py --strict` → **PASS**（decoded 280、decode_errors 0、frozen 0、pts_gaps 0）。证据：`evidence\tests\real-phone\mock-run-F012\CM_000002\` 与 `evidence\android-build\phone-F012\`。
  - 录中点击 NIR、RGB：2 条 `NOT_SENT_UNSUPPORTED` / `unverified` 事件，`command_timestamp=null`、`actual_transition_start/end_frame=null`、`verified_switch_count=0`，录像未中断。**这不是切换成功证据。**
  - `CM_000002` 的 `raw_stream.h264.tmp` 在拉取时被 android-dev 误删（非 schema 必需，`video.mp4` 及校验不受影响；已在 `phone-F012/README.md` 与 `real-phone/README.md` 如实披露）。设备上 `CM_000001` 的 raw 还在，但 `CM_000001` 是 40AE 旧 null 标注数据；F012 历史页可兼容读取。
- 发现的真实缺陷与修复（后续不要重复排查）：
  - `RateWindow` 的 `ArrayDeque` 在接收线程 `onAccessUnit` 与主线程 `tick` 的 `fps()/kbps()` 间无同步 → 记录约 18 s 时主线程 CME；修复为加锁；真机 40AE/4F0A/F012 均无 FATAL/CME。模拟器仅保留 pre-fix 证据，无 post-fix 重跑。
  - 1080×2412 手机旋转为短横屏时，旧布局左列权重把预览压到 0 高；4F0A 改成短横屏左列状态条 + 预览（约 150dp 高）、右侧滚动区首屏模态卡，F012 再 `tight` 使“开始录像”首屏可见。固定竖屏/横屏都可看；短横屏“开始录像”第一屏仍可能需下滑？F012 声称首屏可见，但 `docs/real-device-test-report.md` 已如实写“首屏可见”按截图。以 `phone-F012/README.md` 为准。
  - 40AE 真机数据 `CM_000001` 的 validator 5 errors：空标注三字段写 null 而 validator 要 str；`video_relative_command_s` 用 `round2` 与 CSV 6 位小数差 3.33 ms，超过 0.002 s 容差。F012 修 APP（空字段写 `""`，事件相对时间与 CSV 同源），**没有放宽 validator**。
- 真机 mock 后设备状态（收尾时）：F012 已安装，app 数据保留（含 `CM_000001`、`CM_000002`、设置 `127.0.0.1:55485`/`TEST ONLY`）；已 `force-stop`、移除 `adb reverse`、停止 mock 与 adb daemon；未卸载 app、未清数据。**接真实相机前在 App 设置改回相机 IP 并关 `TEST ONLY` 保存。** 手机上可能还停在开发者设置页（force-stop 后的栈顶），无影响。

## 5. 工具与测试已完成的量级（别重复跑错当新证据）

- `tests/tools`：71 项 unittest 全过（29.895 s）；`e2e_smoke.py` 16/16；全部合成样例。日志在 `tests\tools\_results\` 与 `evidence\tests\tools\`。
  - `validate_dataset.py` — schema/字段/类型/序列号/CSV 单调/事件时间逻辑/凭据泄露/索引可重建/报告一致性；`--strict --json`，exit 0/1。
  - `verify_dataset.py` — ffprobe + ffmpeg framemd5 解码级核验：帧数、FPS、PTS gap/重复/非单调、decode errors、frozen/疑似重复、宽高编码、CSV-meta-report 一致性；`--write` 写 provenance 并备份 on-device 报告；`--all --strict --format text|json --output`。
  - `mock_rtsp_server.py` — **TEST ONLY** 本地 RTSP/TCP H.264；不支持 H.265/UDP/RTCP/EOS；没有真机证据资格。
  - `build_dataset_index.py` / `export_dataset.py` / `cmotb_common.py` 也完成。
- 原生真实数据：`evidence\stage1\`（阶段一真实 Windows 设备取证、FPS 专项、Studio 切换录像与逐帧审计输入，约 22 MB）+ `evidence\network\`（本轮全端口/RTSP/8000/UDP/SADP/SDK 只读探针）+ `evidence\transition-audit\` + `evidence\studio-control\`。
- 本轮 `tests/device/rtsp_probe.py` 已在真实相机上跑过未认证 OPTIONS/DESCRIBE（凭据未提供；401 原样保存）以及本地 mock 的 Digest/Basic/none/bad 矩阵；完整 RTSP 认证用阶段一 ffmpeg 记录与 Android 自研客户端 mock 测试佐证，未在手机对真实相机跑认证流。
- 重新校验：
  - `cd CMOTB-Capture; $env:PYTHONIOENCODING='utf-8'; python tools\validate_dataset.py evidence\tests\real-phone\mock-run-F012\CM_000002 --strict`
  - `python tools\verify_dataset.py evidence\tests\real-phone\mock-run-F012\CM_000002 --strict`（本机 ffmpeg/ffprobe 路径见 `docs\quality-tools.md`；`E:\RGBT摄像\tools\ffmpeg.exe` 与 `E:\RGBT摄像\vendor\ffmpeg\verified-extracted\ffmpeg-9.0.2-essentials_build\bin\ffprobe.exe`）
  - JVM 测试：`cd CMOTB-Capture\android; cmd /c "scripts\run-gradle.cmd :app:testDebugUnitTest --rerun-tasks"`；**不要在含中文的工程根直接跑 `gradlew.bat test`**（Gradle 测试 worker 会因非 ASCII 路径报 `GradleWorkerMain ClassNotFoundException`；`android\scripts\run-gradle.cmd` 会建立 ASCII junction）。
  - App 构建：`cd android; scripts\run-gradle.cmd :app:assembleDebug :app:testDebugUnitTest`（本机环境变量 `JAVA_HOME=D:\pycharm\PyCharm 2025.1\jbr`，`ANDROID_HOME=E:\RGBT摄像\.toolchain\android-sdk`，`GRADLE_USER_HOME=E:\RGBT摄像\.toolchain\gradle-home`；详见 README / evidence）。

## 6. 尚未完成 / 推荐 Codex 下一步（按优先级）

### P0 — 决定项目命运的真实验收（需用户物理配合）

1. 找用户确认并接入 **USB‑C 转 RJ45 网卡 + 网线** 到手机；关闭 Wi‑Fi/移动数据；Android 系统以太网静态 IP 需用户手动配置（APP 无权限改系统 IP，不 Root）。
   - 真实相机直连地址为 `169.254.31.179/16`（不是示例 `192.168.10.x`；192.168.10.x 仅是设计示例）。可模拟 Windows 给手机设 `169.254.31.180/16`，但 Android 厂商是否接受 link‑local/静态地址及 OTG 兼容性未测，必须实测。
   - 手机已确认型号：realme RMX3560 / Android 14 / arm64‑v8a；OTG 兼容与网卡芯片/驱动未知。
2. 在真实以太网下执行用户 `docs/real-device-test-report.md` §2 的 **A–J**：
   - A 离线预览+录制；B RGB 60 s；C NIR 60 s；D RGB→NIR；E NIR→RGB；F 双向 20+20+20；G ≥10 次切换；H 30 分钟；I 拔网线；J 相机断电重启。
   - 先确认 App 顶栏“以太网”状态来自 `TRANSPORT_ETHERNET` 且真的绑定；不能靠 Wi‑Fi/默认网络回退。`TEST ONLY` 仅 debug，数据会标 `TEST_ONLY_DEFAULT_NETWORK`，不能作为验收数据。
   - 每次失败保留 logcat、capture.log、序列目录；不完整录像不得手改 `ok`。目前没有一条 A–J 通过，先不要填“通过”。

### P1 — 唯一可能解锁核心目标的方向（需要用户许可）

3. 若用户坚持要本机实现**程序化真实 RGB/NIR**：
   - 读 `docs/research/programmatic-control-feasibility.md` 的“下一步/未验证假设”；
   - 现有已验证路径只到“Studio GUI 手工切 + 同会话录像”，不是 API。若继续，需要在用户明确许可 + 本地凭据下，先做受控只读探针（例如 Studio 同包 32 位库/本地 CCD 1067 读），成功后再单独获得一次写测试授权并备份原配置；不要撞库、不要绕过认证、不要刷机，不要盲试未知写接口。
   - 或评估替代设备：报告列出 VIGI C440I、Hikvision DS‑2CD 系列、Dahua 等候选，均**未真机验证**；采购前必须验证 ONVIF Imaging/ISAPI 对 IR‑CUT、IR LED、ISP 真实联动，不能只看 API 返回或彩色/黑白。
   - 若用户接受“人工 Studio 切换 + APP 原始码流采集/日志”：把这一定义为 scope 变更并写清楚 A–J 只能部分支持；APP 的切换按钮仍应保持 `NOT_SENT_UNSUPPORTED`，不可假装自动。
4. 机械 IR‑CUT/近红外光谱/补光验证：需受控照明 + 近红外响应明显目标（或拆机/光谱仪）；仅用“画面变黑白/彩色”不足以证明，不要替用户下结论。

### P2 — APP 可继续改进但不应伪称验收

5. 未充分真机验证的路径（`docs/android-implementation-notes.md`/`android/README.md` §限制）：真实 401 Digest、1920×1080 手机端码流、H.265 真机解码、历史编辑/删除/zip 导出、SAF、恢复 remux、通知/前台服务/常亮完整流程、自动发现/SADP/WS‑Discovery、自动切换（禁用中）、GC/异常/长时间稳定性、release 签名构建。
6. 若修 bug：改 `android/` 后重新 `assembleDebug` + `testDebugUnitTest`，更新 `dist/CMOTB-Capture-v0.1.0-debug.apk`（版本号/hash）、`dist/SHA256SUMS.txt`、`evidence/android-build/*` 和全部带旧 hash 的文档，再跑真机 mock 回归（最好由 lead 独立 validate/verify）。不要修改 `tools/validate_dataset.py` 来隐藏 APP 的 schema 缺陷（本次 F012 未改 validator）。

## 7. 环境与构建注意事项（本机）

- 工作区含中文：**不要**在 `E:\RGBT摄像\...` 直接 `gradlew.bat test`；用 `CMOTB-Capture\android\scripts\run-gradle.cmd`（ASCII junction）。
- 工具链不在交付压缩包、不在项目内：`E:\RGBT摄像\.toolchain\`：
  - JDK 17：`D:\pycharm\PyCharm 2025.1\jbr`
  - Android SDK：`.toolchain\android-sdk`（platform 35、build-tools 35.0.0、platform-tools → `adb.exe`）
  - Gradle 8.9：`.toolchain\gradle-8.9`；`GRADLE_USER_HOME=.toolchain\gradle-home`
  - Gradle 构建临时日志/旧手机数据：`.toolchain\android-dev`、`.toolchain\phone-run1`、`.toolchain\phone-run2`、`.toolchain\phone-F012-dataset`（非交付证据；正式证据在 `evidence/`）
  - `E:\RGBT摄像\tools\ffmpeg.exe`、`E:\RGBT摄像\vendor\ffmpeg\verified-extracted\ffmpeg-9.0.2-essentials_build\bin\ffprobe.exe`（质量工具用；`CMOTB-Capture\tools\` 下没有二进制）
- APK 是工程内 debug key 签名，仅调试/科研实验，不是发布签名；release 未签名未验证。
- MuMu Android 12 模拟器曾可用但 e01e 上触发 CME；现仅保留 `evidence\tests\emulator\pre-fix\`，不要再用模拟器结果补 A–J。
- 其他 `E:\RGBT摄像\` 根目录旧文件和 `EZVIZ-CMOTB-Capture` 等不是本交付；不要改动；`CMOTB-Capture\tools\wired-probe` 等来源不明调试物已移到 `.toolchain\quarantine\`，不属于工具集。
- 交付物/证据中的 `SHA256SUMS` 目前校验通过；改任何文件后需重生成 `evidence\SHA256SUMS.txt`、`dist\SHA256SUMS.txt`、zip 及其 sidecar（若继续交付 zip）。`CMOTB-Capture` 内无 `.git`。
- 当前无运行中的 mock/adb 后台 job（收尾已停止）；手机上的 F012 已 force-stop，已移除 `adb reverse`，未卸载/未清数据。

## 8. 其他关键限制 / 不要再踩的坑

- **不要**把 mock RTSP / MuMu / Windows ffmpeg 结果说成“手机真机验收”或“相机验收”；`TEST ONLY` 数据必须保留标记。
- APP 自动发现是 UDP SADP/WS 发现 + 有界 /24 扫描；未在真机/真实相机上验证；IP 仍可手输；`TEST ONLY` 仅 debug。
- 历史 `CM_000001` 来自 40AE：399 帧 / 26.6 s，verify PASS 但 validate INVALID 5 errors，仍留在设备 app 数据与 emulator pre-fix 证据中，**不纳入通过数据**；`CM_000002` 才是 F012 通过样例。
- 没有为 CM_000002 保留 raw_stream.h264.tmp；不要伪造恢复文件。
- 质量工具冻结指标按解码 MD5，静止场景可能报 frozen/needs_check；`verify` 的 decode_errors 是 ffmpeg `-v error` 行数；`export --force` 不清理输出旧杂项；`mock_rtsp_server` 不支持 H.265/UDP/RTCP/EOS。
- 摄像头侧的“自动/白天/夜晚”枚举、Studio 的本地 CCD 配置、SDK error 41 等细节在 `docs/research/programmatic-control-feasibility.md` 与 `docs/compatibility-report.md`；不要凭印象编 API 路径或 XML。
- 所有未来对设备的写入都需要用户明确同意并先备份；不要把凭据写入代码/日志/证据/压缩包。

## 9. 推荐阅读顺序（省时间）

1. `CMOTB-Capture\README.md`（5 分钟）
2. `CMOTB-Capture\docs\real-device-test-report.md` §1.5、§2、§4（当前状态、A–J、所需条件）
3. `CMOTB-Capture\docs\compatibility-report.md` §0、§7、§8；`docs\research\programmatic-control-feasibility.md` 摘要/下一步
4. `CMOTB-Capture\docs\android-implementation-notes.md` 摘要 §1、§2、§14–§15；`android\README.md` §2 构建与 §11 状态
5. 需要跑时再读 `docs\quality-tools.md`、`docs\data-format.md`、`docs\adaptation-guide.md`
6. 真机证据：`evidence\tests\real-phone\README.md`、`evidence\android-build\phone-F012\README.md`、`evidence\README.md`

**交接状态：** 交付物与可复现证据齐全；真实手机 + 真实相机 + USB 以太网的 A–J、程序化 IR‑CUT、机械/光谱验证仍是未完成项，且当前 CS‑C6CN 未发现可用程序化切换通道。下一步不应在未获用户许可的情况下写相机，也不应把 mock 联调称为验收通过。
