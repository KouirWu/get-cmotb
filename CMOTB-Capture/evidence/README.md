# 证据索引（evidence/）

本目录保存本项目**实际执行**所得的原始输出、脚本与视频审计材料，供复核报告结论。摄像头侧真机数据来自本项目所有者明确授权的 CS-C6CN-3B2WFR（2026-12-29，Windows 直连/同链路环境）；Android 侧真机数据来自 realme RMX3560（Android 14）+ 合成 mock RTSP（`TEST ONLY`），**不是真实相机/以太网验收**。没有使用模拟视频冒充真实设备结果。

> 真实性规则：`evidence/tests/rtsp-probe/`、`tests/tools/` 与 `tests/real-phone/mock-run-F012/` 中由 `mock_rtsp_server.py` 产生的结果均为**合成流测试**。`tests/real-phone/` 证明了 Android 14 真机上的安装、UI、预览/录制/请求记录链路，但使用合成流且走 `TEST ONLY` 默认网络回退，仍**不能**作为相机或 A–J 验收证据。报告和 README 已分别标注。
>
> 安全：未记录或归档设备密码、Authorization 头、带凭据的 URL。阶段一脚本通过本机隐藏输入或进程环境读取凭据，日志/结果只保留脱敏字段。端口与协议探测为只读；本轮未向相机写入任何配置，也没有使用任何软件模拟 IR-CUT 的替代路径。

## 目录总览

| 目录 | 内容 | 证据级别 |
|---|---|---|
| `stage1/` | 第一阶段在 Windows 上对本相机所做真实测试的归档：端口/RTSP/ONVIF/ISAPI 探测、60s 与 150s 预览统计、15fps 专项、萤石工作室手动日夜切换录像、C# 读取 Studio 本地日夜配置的另一路探测、原始 JSON、视频样本与逐帧审计输入。主要叙述见 `stage1/phase1-report.md`。 | 真实设备（Windows） |
| `network/` | 本轮对同一相机重新进行的有界网络探针：全 TCP 端口扫描、8000/8200/9010/9020 与 HTTP/RTSP 应用层探测、UDP 37020/3702、mDNS、RTSP OPTIONS、SADP、海康本地 SDK（x86/x64）调用结果、临时地址变更前后的网卡快照。说明见 `network/README.md`。 | 真实设备（只读） |
| `transition-audit/` | 对阶段一已录制的 84 秒 Studio 手动切换录像（`transition-20261229-221951-391267`）逐帧审计的摘要 JSON：帧数/时长/重复帧/PTS 间隔/场景切换观察。说明与边界见 `docs/wired-transition-audit.md`。 | 真实录像的离线分析 |
| `tests/rtsp-probe/` | `tests/device/rtsp_probe.py` 对本地 mock RTSP 服务器的 Digest/Basic/无鉴权/错误密码矩阵结果与 README；统一格式，含 **mock only** 标签。 | 合成，仅工具验证 |
| `tests/tools/` | 质量工具测试输出的归档副本（源目录 `tests/tools/_results/`）：71 项 unittest、e2e 16/16、e2e verify JSON。全部为强制合成样例，不是相机/手机证据。 | 合成/工具单测 |
| `tests/real-phone/` | **realme RMX3560（Android 14 真机）** + `adb reverse` + 合成 mock RTSP + `TEST ONLY`：F012 竖屏/短横屏布局截图、历史/录制/保存截图、`CM_000002` 完整序列及 validate/verify 原始输出；`ui/` 为 4F0A 布局修复截图；`pre-fix/` 保留 40AE 的横屏缺预览与 schema 报错；另有 F012 UI/复测在 `android-build/phone-F012/`。**真机 + 合成流，不是真实摄像头/以太网验收。** | 真机 + 合成流（TEST ONLY） |
| `tests/emulator/` | MuMu Android 12 (API 31, x86_64) 模拟器**仅 `pre-fix/`**：e01e 首次运行的 `RateWindow` 并发闪退 logcat、截图与未完成 CM_000001。并发修复后未重跑模拟器；修复效果由真机 40AE/4F0A/F012 复测覆盖。**Android 模拟器 ≠ 真机；使用合成流且未验证真实 IR-CUT。** | 模拟器（仅崩溃历史）+ 合成流 |
| `android-build/` | 最终 F012 debug APK 的构建日志/单测、`aapt2` badging、`apksigner` 验证与 SHA-256，以及真机 F012 复测材料 `phone-F012/`。构建/单测是静态/JVM 证据；`phone-F012/` 是真机 + mock 流证据；均不代表 A–J 验收。 | 构建/静态 + 真机 UI/录制联调 |
| `SHA256SUMS.txt` | 本目录文件的 SHA-256 清单（不含本文件自身；如存在），用于检查归档完整性。 | 完整性记录 |

## 关键事实与对应材料

- **真实设备 RTSP 可用**：554 开放；`/h264_stream` 需要 Digest 鉴权；主码流 1920×1080、H.264、约 15fps（60 秒样本 921 帧 / 921 个 PTS、15.3 fps、38 个 PTS 间隔约 1s 处轻微回退；150 秒样本约 14.99fps；流声明约 15fps，不支持 25/30fps）。详见 `stage1/phase1-report.md`、`stage1/fps-investigation.md`、`stage1/results/` 中 JSON、`docs/compatibility-report.md`。
- **开放服务边界**：全 TCP 扫描（1–65535，117.28s）恰好 6 个开放端口：554、8000、8200、9010、9020、50100；其余端口均超时（0 refused，0 other）。明确探测的 80/443、8150、8899 等也超时，不能描述为“连接被拒绝”；各项应用层回应见 `network/extra_ports_probes.json` 与 `network/README.md`。8000 的 TCP 建连后约 2.5 秒 0 字节、非 HTTP/RTSP；ONVIF/ISAPI 无支持证据。不要凭“端口开放”推断协议可用。
- **HCNetSDK 不能认证本机**：本轮只读重试得到 SDK error 41（`NET_DVR_Login_V40` 之前的初始化/能力校验或设备拒绝，详见 `network/sdk_probe_local_result.txt` 与 `docs/research/programmatic-control-feasibility.md`）；Windows 版 SDK DLL 只有 x86/x64，无 Android arm64-v8a 版本。
- **Studio 手动日夜切换可用**：萤石工作室 2.25.0.0 的局域网高级配置 → 图像 → CCD/日夜转换可设置 白天/夜晚/自动；阶段一录到同一条 RTSP 流中实际发生 白→黑 与 黑→白，视频连续、无解码错误。录像与日志中的“标记/实际切换帧”须区分；逐帧审计结论见 `docs/wired-transition-audit.md`。**该 UI 操作只证明 Studio 可用，不代表公开可编程接口。**
- **机械 IR-CUT / 光谱变化未独立测量**：没有拆机、光谱仪、近红外基准目标或受控照明实验，不能仅凭图像彩色/黑白和像素变化断言“机械滤光片确实移动”或“近红外响应已改变”。相关验证仍待受控实验与用户许可。
- **未进行相机配置写入**：所有本轮网络/SDK 探针只读；没有修改 IP、日夜、图像参数、固件或序列号。
- **Android 真机已做 mock 联调，但 A–J 未通过**：realme RMX3560 / Android 14 已安装并运行最终 F012 APK；在 `adb reverse` + 合成 320×180 H.264 流 + `TEST ONLY` 下，完成竖屏/短横屏预览、录制、两次“未发送”的模态请求与停止保存。`CM_000002`（280 帧、18.67 s、15.0 fps）经 `validate --strict` 为 VALID、`verify` 为 PASS。**没有**接入 OTG 网卡/真实摄像头，因此真实以太网绑定、真实 401 Digest、1920×1080 码流与任何真实模态切换都不在本证据范围内。细节与边界见 `tests/real-phone/README.md`、`docs/real-device-test-report.md` §1.5/§2。
- **首次模拟器运行实际暴露并记录了 `RateWindow` 并发崩溃**（e01e，`tests/emulator/pre-fix/`）；40AE 修复后真机复测无 FATAL/CME。真机还发现并修复了短横屏预览缺失（4F0A）与 schema 5 errors（F012，validator 未改），完整证据链见 `tests/real-phone/README.md`。

## 可复现与安全

- 网络脚本位于 `network/scripts/`，需从 `evidence/network/README.md` 读取只读运行方法与临时副地址的添加/删除记录；直接连相机需要临时设置同一链路地址（本轮在 23:31 已移除，不残留）。
- 阶段一脚本与说明位于 `stage1/`；原工作目录的 `.venv` 不在本仓库中。脚本读取凭据只在运行时输入/环境变量，结果不保存凭据。
- 若需重新运行任何设备写入测试（例如设置静态 IP 或自动切换），必须取得设备所有者明确许可并先备份当前配置；本仓库不提供一键写设备配置的脚本。
- 本目录中的原始 JSON/日志可由 `Get-FileHash` 与 `SHA256SUMS.txt` 对照；任何人工编辑或补录应在报告中注明，不能把补录当作原始输出。
