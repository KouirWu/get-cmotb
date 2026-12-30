# 真实设备测试报告（阶段一实测汇总与验收状态）

**结论先行：最终验收未通过。** 已用真实摄像头完成 Windows 有线直连、RTSP 取流和萤石工作室界面日夜切换。Android 侧已在 **realme RMX3560 / Android 14 真机**上安装、启动 F012 APK，并用合成 mock RTSP（`adb reverse` + `TEST ONLY`）完成预览、录制、保存与质量校验（§1.5）；但**尚未在目标 Android 手机 + CS-C6CN + USB-C 转 RJ45 的组合上运行**，也没有实现经过验证的程序化 IR-CUT 控制。本文不把模拟器、mock RTSP 或合成视频当作相机验收。

- 测试日期：2026-12-29 至 2026-12-30 00:23（Asia/Shanghai）；本轮只读复测见各节时间戳。
- 设备：萤石 EZVIZ CS-C6CN-3B2WFR，固件 `V5.2.7 build 200109`（标签读取）。
- 测试环境：Windows 电脑 + USB-C 转 RJ45 网卡 + 网线直连 + 摄像头原装供电；未经过路由器、Wi-Fi 或互联网。
- 本报告中的阶段一原始记录已归档到 [evidence/stage1/](../evidence/stage1/phase1-report.md)；本轮只读探测、Android 构建与真机 mock 联调分别见 [兼容性报告](compatibility-report.md)、[Android 实现说明](android-implementation-notes.md)、[真机 mock 证据](../evidence/tests/real-phone/README.md)。

## 1. 已实测结果

### 1.1 有线直连与只读端口（Windows）

| 检查 | 实测 | 证据 |
| --- | --- | --- |
| 有线链路 | 100 Mbps；电脑原地址 `192.168.1.100/24`；临时副地址 `169.254.31.178/16` 后同网段可达 | [stage1 报告](../evidence/stage1/phase1-report.md)；[network-before](../evidence/network/network-before.json) |
| 摄像机地址 | `169.254.31.179/16`；SADP 报告 DHCP 开启、激活状态 | [stage1 报告](../evidence/stage1/phase1-report.md) |
| TCP 554 | 可连接；RTSP `OPTIONS` 200 | [本轮 RTSP 只读探测](../evidence/network/rtsp_probes.json) |
| TCP 8000 | 可连接；SADP 命令端口；未认证 ONVIF/ISAPI 请求被重置 | [direct-inquiry](../evidence/stage1/results/direct-inquiry.json) |
| TCP 80 / 443 / 8899 | 超时（未提供网页管理页） | [stage1 报告](../evidence/stage1/phase1-report.md) |
| RTSP 认证 | `/h264_stream` 未认证 `DESCRIBE` 返回 401，通告 Digest 与 Basic；用户在电脑窗口输入凭据后成功 | [stage1 报告](../evidence/stage1/phase1-report.md) |
| 关闭 Wi-Fi/移动数据后的 Android 验证 | **未执行**（真机已接入 USB 调试，但未接 OTG/RJ45 网卡，mock 联调走默认 WiFi 回退，不是有线验收） | — |

端口探测只针对本人所有、明确授权的一台设备。详细信息见 [兼容性报告](compatibility-report.md) 与 [evidence/network](../evidence/network/)。

### 1.2 原始 RTSP 码流（Windows，使用真实设备凭据）

| 测试 | 实测 | 证据 |
| --- | --- | --- |
| 60.032 s 接收/解码 | 921 帧，约 15.3 帧/秒；0 解码错误、0 标坏帧、1 帧缺 PTS、0 非递增 PTS；最大相邻 PTS 间隔 133.51 ms | [preview 统计](../evidence/stage1/results/preview-1798540582842934200.json) |
| 150.015 s 连续接收 | 1920×1080、H.264、约 15 fps；2249 帧；独立 ffprobe 复解 2249 帧；未见坏帧/解码错误/时间戳断档；中位间隔 66.71 ms、最大 67.84 ms | [stage1 报告](../evidence/stage1/phase1-report.md)；[150s 录像](../evidence/stage1/results/transition-20261229-185541-729117/stream.mkv) |
| 80 余秒切换联合录像 | 接收 83.828 s；同一 RTSP 会话、无重连；完整复解 1252 帧，PyAV 与 FFprobe 一致；0 解码错误、0 坏帧、0 缺失 PTS；正常帧间隔中位 66.711 ms，最大 133.511 ms；5 处约双倍间隔；相邻帧亮度平面完全相同 0 对 | [切换实测记录](../evidence/stage1/results/transition-20261229-221951-391267/readme.md)；[analysis.json](../evidence/stage1/results/transition-20261229-221951-391267/analysis.json) |
| 容器重封装 | 原压缩码流重新封装为 MKV；相对 PTS 最大偏差 ≤0.623 ms | 同上 |
| 25 / 30 fps | 1080p Full Frame、720p Full Frame、1080p 强制 Day 三种条件均约 14.99 fps；设置菜单没有 25/30 选项；原 1080p/15 fps/Auto 已恢复 | [fps 调查](../evidence/stage1/fps-investigation.md) |

这说明在 Windows 上摄像头通过 RTSP over TCP 可以提供可解码的 1080p/约 15 fps 原始码流。它**不**证明 Android 端实现正确，也不证明 25 fps 可用。5 处双倍 PTS 间隔不能确定发生在相机编码还是传输环节，未宣称绝对零丢帧。

### 1.3 真实日夜成像切换（萤石工作室界面，Windows）

- 通过萤石工作室 2.25.0.0 局域网高级配置的 `CCD → Day Night Switch` 操作，同一段 RTSP 会话从白天进入夜晚再回到白天；界面分别回读验证 `Day`、`Night`、`Day`，结束后恢复原 `Auto` 并回读。
- 第 622 帧（1 基）首次变为黑白，第 1199 帧恢复彩色；同一文件中保留曝光变化、黑白过渡和回切过渡帧。界面标记至画面变色约 1.915 s（切夜）和 21.104 s（回日）；含界面、设备处理与缓冲，不是精确控制延迟。
- 该录像期间没有重连或解码错误；存在 5 处双倍帧间隔（第 4、594、745、904、964 帧，1 基）。
- **未独立验证机械 IR-CUT 位移、近红外光谱响应或补光状态**：现场没有滤片位置传感器/受控红外发射源，操作者未留意机械声。“黑白/彩色变化”只是成像状态的证据，不能单独替代机械/光谱验证。

证据：[切换实测记录及九帧对照图](../evidence/stage1/results/transition-20261229-221951-391267/readme.md)。

### 1.4 程序化控制尝试

- 独立调用 Studio 随附 32 位设备库，两次在登录阶段返回错误 41，未进入参数读取/写入阶段（[阶段一报告](../evidence/stage1/phase1-report.md)）。
- 8000 端口上的匿名 ONVIF/ISAPI 请求被重置；未取得 `GetCapabilities`、`GetImagingSettings`、`GetOptions` 等响应（[direct-inquiry](../evidence/stage1/results/direct-inquiry.json)）。
- 本轮全端口只读扫描、RTSP/8000 原始响应、SDK/Studio 静态取证和公开资料调研的结论，统一写入 [兼容性报告](compatibility-report.md) 与 [programmatic-control-feasibility.md](research/programmatic-control-feasibility.md)。**没有任何一次设备写入**属于本轮程序化测试。

### 1.5 Android 真机联调（合成 mock + TEST ONLY；不是相机验收）

2026-12-30 00:07–00:23 首次把手机接入本会话：**realme RMX3560（真我 GT NEO 3，Android 14 / SDK 34，arm64-v8a，1080×2412@480dpi）**，仅用 USB 连接电脑调试，**未接 OTG 网卡/网线**。完整材料、命令与边界见 [evidence/tests/real-phone/README.md](../evidence/tests/real-phone/README.md)。

| 项目 | 实测 | 证据 |
| --- | --- | --- |
| APK 安装与启动 | F012 debug APK（10,563,414 B，SHA-256 `f0129923…`）实机安装成功；需经 realme “继续安装 → 未验证应用提醒 → 指纹验证”，并授予通知权限。portrait/短横屏均可显示预览与控件；短横屏首屏“开始录像”可见 | [构建/单测](../evidence/android-build/README.md)、[F012 真机证据](../evidence/android-build/phone-F012/README.md)、[布局截图](../evidence/tests/real-phone/ui/) |
| 真机 mock 预览 | 通过 `adb reverse tcp:55485` + 主机 `tools/mock_rtsp_server.py`（合成 320×180 H.264 @15、无鉴权、loop）与 `TEST ONLY` 默认网络回退，App 设置 `127.0.0.1:55485/h264_stream` 后显示彩条并持续出帧（SurfaceView fps≈15.0） | [F012 证据](../evidence/android-build/phone-F012/README.md) |
| 真机录制与保存 | `CM_000002`：280 帧 / 18.666667 s / 15.0 fps / 320×180；录中点击 NIR、RGB 两次（`NOT_SENT_UNSUPPORTED`、`unverified`，未中断录像），停止后 `complete / ok` | [CM_000002 序列](../evidence/tests/real-phone/mock-run-F012/CM_000002/metadata.json) |
| 质量工具复核 | `validate_dataset.py --strict` → **VALID**（0 error/0 warning）；`verify_dataset.py --strict` → **PASS**（decoded 280、decode_errors 0、frozen 0、pts_gaps 0） | [validate](../evidence/tests/real-phone/mock-run-F012/validate-CM_000002.txt)、[verify](../evidence/tests/real-phone/mock-run-F012/verify-CM_000002.txt) |
| 发现并修复的问题 | ① 首次 MuMu 模拟器（e01e）录制约 18 s 时 `RateWindow` 并发 CME 崩溃 → 40AE 加锁修复（`RateWindowTest` 10 例；真机后续无 FATAL/CME）；② 真机短横屏预览被挤为 0 高 → 4F0A 响应式修复；③ 40AE 真机数据的 `validate` 5 errors（空标注 null、事件相对时间差 3.33 ms）→ F012 修 app 不改 validator，复测通过 | [pre-fix 证据](../evidence/tests/real-phone/pre-fix/)、[修复链](../evidence/tests/real-phone/README.md) |
| 构建与 JVM 测试 | F012 `assembleDebug + testDebugUnitTest` BUILD SUCCESSFUL；**18 suites / 230 tests / 0 fail/error/skip**（JVM 测试不是设备测试） | [evidence/android-build](../evidence/android-build/README.md) |

**这份真机证据的边界**：流来自电脑上的 `mock_rtsp_server.py`，不是摄像头；网络是 `TEST_ONLY_DEFAULT_NETWORK`（WiFi 回退）+ USB adb reverse，不是 `TRANSPORT_ETHERNET`；没有测试真实 401 Digest、1920×1080@15、H.265、真实机械 IR-CUT/IR 补光；CM_000002 的 `raw_stream.h264.tmp` 拉取时被误删（非 schema 必需，`video.mp4` 校验通过，已披露）。因此它只证明 **Android 真机上的 UI、取流客户端、MediaMuxer 直通录制与质量校验链路可用**，不能替代 A–J，也不能证明“手机已通过真实相机验收”。

## 2. 用户验收 A–J 的当前状态

“通过”只填写满足用户定义的真实设备验收。A–J 均未在 **目标 Android 手机 + CS-C6CN 真实以太网直连** 上执行；Windows 阶段的等价证据、2026-12-30 的真机 mock 联调（§1.5）单列，**都不能替代表格中的 Android 验收**。

| 编号 | 验收内容 | 本轮状态 | 已有证据 / 缺口 |
| --- | --- | --- | --- |
| A | 关闭 Wi-Fi/移动数据的 Android 有线直连、预览、录像 | **未执行** | Windows 已完成同网段直连/RTSP；真机已接入 USB 并完成 mock 联调，但未接 OTG 网卡、未做以太网绑定/断网采集 |
| B | RGB 连续录像 60 s，检查帧率/分辨率/完整性 | **未通过（未在 Android 验证）** | Windows 有 60.032 s 预览统计和 150.015 s 连续录像；不是 Android 正式采集，亦未固定 RGB 60 s |
| C | NIR 连续录像 60 s | **未通过（未在 Android 验证）** | 夜晚黑白阶段在联合录像中出现；未做 Android NIR 60 s 专项验收，夜视阶段 FPS 未单列 |
| D | RGB 稳定约 25 s → NIR，继续录到 60 s | **部分证据 / 未通过** | Studio 界面切夜与同一会话录像成立（约 41.5 s 首黑白帧）；不是程序化切换，也不是 Android |
| E | NIR 约 25 s → RGB，继续录到 60 s | **部分证据 / 未通过** | 同一录像中第 1199 帧回彩；不是程序化切换，也不是 Android |
| F | RGB 20 s → NIR 20 s → RGB 20 s | **未执行规定时序** | 录像覆盖 日→夜→日，但时长和触发方式不同 |
| G | 设备允许频率内累计至少 10 次真实切换 | **未执行** | 仅完成一次往返（2 次方向切换），未测反复切换/防抖 |
| H | 连续 30 分钟采集稳定性 | **未执行** | 最长连续实测约 150 s |
| I | 模拟网线断开后保存已有录像并记录异常 | **未执行** | 需 Android 实现与真机；可用模拟器/mock 先做除拔线外的逻辑测试，不替代 I |
| J | 摄像头断电重启后重新连接 | **未执行** | 需 Android 真机；无自动发现/重连真机验证 |

## 3. 判定与未完成项

**阶段一通过项（Windows）**：本地有线直连、无云账号的 RTSP 认证取流、约 15 fps 1080p 原始连续录像、Studio 界面日夜切换与同会话过渡帧保存、原配置恢复、帧率上限调查。

**已完成但不属于 A–J 验收的 Android 联调**：realme RMX3560 / Android 14 真机 + F012 APK + 合成 mock RTSP + `TEST ONLY`：安装/启动、竖屏/短横屏布局、预览、录制 18.67 s、停止保存、历史页列表、2 次未发送模态请求记录、validate VALID/verify PASS（§1.5）。

**尚未通过的关键验收**：

1. 真实 CS-C6CN 输入下的 Android 有线网络绑定、401 Digest、1920×1080 原始码流预览/保存与异常恢复；真机 mock 联调不能替代；
2. 程序化控制真实 RGB/NIR（本轮无可用控制通道证据，详见兼容性报告）；
3. 机械 IR-CUT 位移与近红外光谱/补光的独立物理验证；
4. 验收 G（至少 10 次）、H（30 分钟）、I（拔线）、J（重启重连），以及规定的 A–F 时长脚本。

## 4. 继续验收所需条件

- 已确认手机为 realme RMX3560 / Android 14 / arm64-v8a；仍需接 **USB‑C 转 RJ45 网卡**并确认 OTG 供电兼容性、网卡芯片/驱动与手机的系统以太网设置能力（无需 Root；APP 不能代替系统改 IP）；
- 本人设备的本地 RTSP 用户名与密码（只在手机/本机输入，不写入仓库或交付包）；
- 对程序化 IR-CUT 写入测试的**单独明确许可**及初始配置快照；如公开接口不可行，对“评估替代设备”或“接受 Studio 界面辅助操作”的方向选择；
- 真机采集/断电/拔线测试的现场配合。
- 把手机接入 OTG 网卡/网线并关闭 Wi‑Fi/移动数据后，才能开始 A–J；当前 mock 联调只是为这一步排除 App 层问题。

在取得这些条件前，不得宣称最终验收通过或“APP 已真机可用”。
