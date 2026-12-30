# CMOTB Capture —— 便携式 RGB–NIR 跨模态目标跟踪数据采集系统

面向科研数据采集的 Android + Windows 最小可行工程与真实设备试验记录。目标是在**无电脑、无路由器、无 Wi‑Fi、无互联网、无原萤石云账号**的条件下，用 Android 手机通过 USB‑C 转 RJ45 直连 EZVIZ CS‑C6CN‑3B2WFR，实时预览、保存原始码流，并如实记录模态切换。

> **先读结论（2026‑12‑30 00:2x 更新）**
>
> - **已真机验证（Windows 侧）**：有线直连、本地 RTSP 认证、1920×1080 H.264 约 15 fps 原始码流、单会话连续录制、萤石工作室 GUI 的 Day/Night 真实成像切换；白天→夜晚→白天录像保留了过渡帧。
> - **Android APP**：工程、预览页/设置/历史/自动切换页与质量工具已实现并构建；**最终 F012 debug APK 已在 realme RMX3560（Android 14 真机）安装运行**，通过 `adb reverse` + 合成 mock RTSP + `TEST ONLY` 完成竖屏/短横屏预览、录制 18.67 s、停止保存与质量校验（`validate --strict` VALID、`verify` PASS；18 suites / 230 JVM tests）。**尚未在目标 Android 手机 + CS‑C6CN 真实以太网组合上运行**（未接 OTG 网卡），因此用户验收 A–J **仍未通过**，不能声称“手机已真机可用”；mock 联调不是相机验收。详见 [`docs/real-device-test-report.md`](docs/real-device-test-report.md) §1.5 与 [`evidence/tests/real-phone/`](evidence/tests/real-phone/README.md)。
> - **程序化真实 RGB/NIR 切换：当前未实现、未验证可用**。没有找到并验证任何可用的 ONVIF/ISAPI/HCNetSDK/厂商本地编程控制通道。APP 的 RGB/NIR/AUTO 按钮**不会发送命令**，只记录 `NOT_SENT_UNSUPPORTED` 事件且**不会中断录像**；AUTO 执行被禁用。禁止把“黑白/彩色”或 API 成功当作机械 IR‑CUT 与近红外光谱切换的证明。
> - **25/30 fps 不可用**：真机只有约 15 fps；固定 20 s 的自动切换时序未在真机执行。
>
> 详细边界见 [兼容性报告](docs/compatibility-report.md)、[真机测试报告](docs/real-device-test-report.md)、[控制可行性报告](docs/research/programmatic-control-feasibility.md)。

## 1. 交付物导航

| 交付 | 位置 |
| --- | --- |
| 完整 Android 工程（Kotlin + Jetpack Compose） | [`android/`](android/) |
| 可安装 debug APK（F012） | [`dist/CMOTB-Capture-v0.1.0-debug.apk`](dist/CMOTB-Capture-v0.1.0-debug.apk)（见 [dist/README.md](dist/README.md)、[dist/SHA256SUMS.txt](dist/SHA256SUMS.txt)；SHA-256 `f0129923…`） |
| 设备通信/协议测试脚本 | [`tests/device/rtsp_probe.py`](tests/device/rtsp_probe.py)；网络取证脚本 [`evidence/network/scripts/`](evidence/network/scripts/) |
| 摄像头兼容性报告 | [`docs/compatibility-report.md`](docs/compatibility-report.md) |
| 真实设备测试报告（含 A–J 验收状态） | [`docs/real-device-test-report.md`](docs/real-device-test-report.md) |
| APP 使用说明 / Android 实现说明 | [`docs/app-usage-guide.md`](docs/app-usage-guide.md) / [`docs/android-implementation-notes.md`](docs/android-implementation-notes.md) |
| 有线网络配置教程 | [`docs/networking-guide.md`](docs/networking-guide.md) |
| 数据集保存格式 | [`docs/data-format.md`](docs/data-format.md) |
| 视频质量检测工具 | [`tools/`](tools/) + [`docs/quality-tools.md`](docs/quality-tools.md) |
| 后续适配其他摄像头 | [`docs/adaptation-guide.md`](docs/adaptation-guide.md) |
| 研究与可行性报告 | [`docs/research/web-protocol-research.md`](docs/research/web-protocol-research.md)、[`docs/research/programmatic-control-feasibility.md`](docs/research/programmatic-control-feasibility.md) |
| 原始/派生证据 | [`evidence/`](evidence/)、[`evidence/README.md`](evidence/README.md)、真机 mock 联调 [`evidence/tests/real-phone/`](evidence/tests/real-phone/README.md) |

## 2. 项目结构

```text
CMOTB-Capture/
├─ android/                  # 完整 Gradle 工程；app/src/main/java/org/cmotb/capture/{connection,protocol,camera,streaming,recording,modality,dataset,diagnostics,ui,settings,core,service}
├─ dist/                     # 可安装 APK（F012）、SHA256SUMS、APK 发布说明
├─ docs/                     # 兼容性、真机报告、使用/网络/数据格式/质量工具/适配指南
├─ tools/                    # verify_dataset.py、validate_dataset.py、mock_rtsp_server.py、export/index 工具
├─ tests/
│  ├─ device/rtsp_probe.py   # 只读 RTSP 诊断（真实/合成均可；不修改设备）
│  └─ tools/                 # 质量工具/RTSP 测试源单测与端到端测试
└─ evidence/                 # stage1 原证据、本轮只读网络证据、tests 结果、审计结果（不含凭据）
```

## 3. 快速开始

所有命令在 `E:\RGBT摄像`（仓库上级目录）或 `CMOTB-Capture` 内执行；路径按本机情况替换。**不要把摄像头密码写入命令行历史、源码、README、日志或数据集中**：测试脚本默认交互式隐藏输入或从环境变量读取。

### 3.1 复跑 Windows 只读 RTSP 测试（真实相机）

前提：摄像头与电脑经网线直连；电脑网卡有与摄像头同网段地址。本轮实测配置为电脑 `192.168.1.100/24` + 临时副地址 `169.254.31.178/16`，相机 `169.254.31.179/16`；**临时地址已在 23:31 移除**，复跑前须按 [networking-guide.md](docs/networking-guide.md) 重新获得许可并添加，结束后再移除。不要依赖 Ping 判断设备可用。

```powershell
# 只做未认证能力探测（OPTIONS/DESCRIBE；不发送凭据，不会 SETUP/PLAY）
python CMOTB-Capture\tests\device\rtsp_probe.py --host 169.254.31.179 --port 554 --path /h264_stream --no-prompt --sample-seconds 0

# 读取 3 秒真实码流（只读 VIDEO：SETUP/PLAY/TEARDOWN，不写设备；默认交互式提示隐藏输入密码）
python CMOTB-Capture\tests\device\rtsp_probe.py --host 169.254.31.179 --port 554 --path /h264_stream --user <本地用户名> --sample-seconds 3 --json-out evidence\rtsp-authenticated-check.json
```

合成（非真机）端到端自测见 [`tests/device/README.md`](tests/device/README.md) 与 [`evidence/tests/rtsp-probe/README.md`](evidence/tests/rtsp-probe/README.md)：`mock_rtsp_server.py` 只用于测试探针/客户端，不得作为真机证据。

### 3.2 Android 构建与安装

本机离线工具链（不属于交付压缩包）：`E:\RGBT摄像\.toolchain\android-sdk`、`.toolchain\gradle-8.9`、JDK 17+（本机用 PyCharm JBR）。标准构建：

```powershell
$env:JAVA_HOME = '<JDK 17+>'
$env:ANDROID_HOME = '<Android SDK (platform 35, build-tools 35.0.0, platform-tools)>'
& '<gradle-8.9>\bin\gradle.bat' -p CMOTB-Capture\android assembleDebug
```

APK 输出：`android/app/build/outputs/apk/debug/app-debug.apk`；本交付副本在 `dist/CMOTB-Capture-v0.1.0-debug.apk`（F012，10,563,414 B，SHA-256 `f01299235be1a11bfe88c0e6385769384bb632dfa9c1bdfeea1a2af1924d8721`）。安装（本轮已在 realme RMX3560 / Android 14 真机实测；首次安装可能需在手机上确认“继续安装 / 未验证应用提醒 / 指纹验证”，并授予通知权限）：

```powershell
& '<Android SDK>\platform-tools\adb.exe' install -r CMOTB-Capture\dist\CMOTB-Capture-v0.1.0-debug.apk
```

使用步骤、界面说明、允许/禁止的操作与已知限制见 [`docs/app-usage-guide.md`](docs/app-usage-guide.md) 与 [`android/README.md`](android/README.md)。**debug 构建**允许在未检测到以太网时显式回退“系统默认网络”做本机 mock 联调；**release 构建禁止该回退**。正式采集必须在以太网连接上，且数据会标记 `TEST_ONLY_DEFAULT_NETWORK`（如使用回退）。本机工程路径含中文，若 `gradlew.bat` 失败请按 `android/README.md` 使用 `android\scripts\run-gradle.cmd`（ASCII junction）。详见 Android 实现说明。

### 3.3 质量工具

```powershell
# 结构/字段/索引/逻辑校验（不依赖 ffmpeg）
python CMOTB-Capture\tools\validate_dataset.py <序列目录或 dataset 根>

# 解码级核验（ffprobe + ffmpeg），可写回 quality_report.json（保留 on-device 报告）
python CMOTB-Capture\tools\verify_dataset.py --write <序列目录>

# 运行工具单测（合成样例；见 docs/quality-tools.md）
python -m unittest discover -s CMOTB-Capture\tests\tools -p 'test_*.py' -v
```

可用 `--ffmpeg`/`--ffprobe` 或环境变量指定 ffmpeg；本轮本机工具见 `tools/ffmpeg.exe` 与 `vendor/ffmpeg/.../ffprobe.exe`。完整参数、退出码与“能测/不能测”的边界见 [quality-tools.md](docs/quality-tools.md)。

## 4. 真机验收 A–J 的当前状态

**最终验收未通过。** 逐项依据见 [real-device-test-report.md](docs/real-device-test-report.md) §2：A–J 均未在目标 Android 手机 + CS‑C6CN 真实以太网直连上执行；Windows 侧仅有部分等价证据（直连、RTSP 原始流、Studio 人工同会话切换），2026-12-30 的 Android 14 真机 mock 联调（F012 + 合成流 + TEST ONLY）也不属于 A–J 验收。尤其：

- **真机已做但不等于验收**：realme RMX3560 真机 + `adb reverse` + `tools/mock_rtsp_server.py` + `TEST ONLY` 的预览/录制/`CM_000002` 校验与两次未发送模态请求，证明 App 层链路可用；但未接 OTG 网卡/以太网、无真实相机输入、无真实 401 Digest、无 1920×1080 码流、无真实模态切换。详见 [real-device-test-report.md](docs/real-device-test-report.md) §1.5。
- **程序化 IR‑CUT 控制**：无已确认通道；不能把 Studio 图形界面手动动作当作 API；需要用户许可 + 安全凭据做受控带认证只读/写入验证，或评估替代设备（见兼容性报告 §7–§8）。
- **机械 IR‑CUT 位移/近红外光谱/补光状态**：未独立物理验证；现有证据仅为成像黑白/彩色变化。
- **G（≥10 次切换）、H（30 分钟）、I（拔线）、J（断电重启）**：未执行。不能把 mock/单元测试当真实验收。

## 5. 真实性与安全约束

- 不软件灰度伪造 NIR、不拼接独立 RGB/NIR、不重编码、不补帧/删过渡帧、不暂停或重连录像、不在原始视频上叠加文字/框/水印。
- 当前设备控制不可用，APP 记录 `NOT_SENT_UNSUPPORTED`、无 `command_timestamp`、`actual_transition_start/end_frame` 保持 `null`，等待人工标注；详见 [data-format.md](docs/data-format.md)。
- 设备密码使用 Android Keystore 加密保存于本机；不写入仓库、数据集、日志或发布包。交付前已扫描证据/源码，移除序列号、MAC、nonce、token 等敏感项（见 [evidence/README.md](evidence/README.md)）。
- 本仓库所有网络访问仅针对用户本人拥有并授权的这一台相机；未进行写配置、暴力破解、刷机或固件修改。

## 6. 下一步需要用户提供/确认

1. 目标手机已确认：realme RMX3560 / Android 14 / arm64-v8a。仍需接入 **USB‑C 转 RJ45 网卡**（OTG 供电、芯片/驱动兼容性未测），并在手机系统设置中配置以太网静态地址（非 Root，APP 不能代替系统改 IP）；当前只接了手机到电脑 USB。
2. 手机现场配合完成 A–J（含关闭 Wi‑Fi/移动数据、拔线、相机断电）；真机失败时保留日志与不完整视频，不能强行标为通过。当前真机 mock 联调未覆盖这些项目。
3. 若继续攻程序化切模：明确许可 + 相机本地凭据用于受控只读 CCD 测试（1067），成功后再单独授权一次写测试并记录恢复；或选择替代 ONVIF/成像设备（报告列出的均未真机验证）。
4. 若要 25 fps 数据集：本机 CS‑C6CN 不提供 25/30 fps；需要更换设备或接受 15 fps（不得补帧）。

---

*本项目的“通过”只指有真实设备证据的项；未做、失败和无法测量的内容均明确写出，不伪造响应或验收。*
