# 交付 APK：CMOTB Capture v0.1.0（debug）

| 项目 | 值 |
|---|---|
| 文件 | `CMOTB-Capture-v0.1.0-debug.apk` |
| 包名 / version | `org.cmotb.capture` / `0.1.0`（versionCode 1） |
| 大小 | 10,563,414 bytes |
| SHA-256 | `f01299235be1a11bfe88c0e6385769384bb632dfa9c1bdfeea1a2af1924d8721` |
| 构建 | 2026-12-30 00:18:35；`assembleDebug + testDebugUnitTest`，18 suites / 230 tests 全过；见 [`../evidence/android-build/`](../evidence/android-build/README.md) |
| 签名 | debug 签名（工程内一次性 keystore），`apksigner` v2 校验通过；**不是发布签名** |
| 支持 | Android 8.0+（minSdk 26），arm64-v8a 及 APK 其它 ABI；目标 SDK 35 |

## 安装

手机开启 USB 调试并授权本机后：

```powershell
adb install -r CMOTB-Capture-v0.1.0-debug.apk
```

本轮在 **realme RMX3560（Android 14）** 实测安装时，系统依次要求“继续安装 → 未验证应用提醒（勾选/确认）→ 指纹验证”；首次启动还需允许通知权限。其它厂商系统可能提示“未知来源/开发者身份未验证”，请按手机实际提示确认。若手机已装旧版本且签名不同，需先卸载旧包（数据会丢失，先导出/备份）。

> 建议校验：`Get-FileHash -Algorithm SHA256 .\CMOTB-Capture-v0.1.0-debug.apk` 应等于上方哈希；同目录 `SHA256SUMS.txt` 可用 `sha256sum -c SHA256SUMS.txt`（Linux/macOS）。

## 这个 APK 能做什么、不能做什么

**已实现：** Android 应用（Kotlin/Compose）含预览、手动/自动切换设置、历史、设置、诊断；RTSP over TCP 原始码流接收与 H.264/H.265 解封装/RTP 重组；SPS 解析、MediaCodec 预览；MediaMuxer 直通原始码流录音（不重编码、不补帧、不删除过渡帧、不叠加水印）；按序列目录保存 `video.mp4`/`metadata.json`/`switch_events.json`/`timestamps.csv`/`quality_report.json`/`capture.log`；自动切换计划（A–E 预设与自定义）；序列恢复与完整性标记；debug-only `TEST ONLY` 默认网络回退用于本机 mock 联调。

**本轮已实测（Android 14 真机 + 合成 mock 流 + TEST ONLY）：** 安装/启动、竖屏与短横屏布局、约 15fps 合成 320×180 H.264 预览、录制 280 帧 / 18.666667 s、停止保存、历史列表、两次 `NOT_SENT_UNSUPPORTED`/`unverified` 的模态请求记录不中断录像、`validate_dataset.py --strict` VALID 与 `verify_dataset.py` PASS。详见 [`../evidence/tests/real-phone/README.md`](../evidence/tests/real-phone/README.md) 与 [`../evidence/android-build/phone-F012/README.md`](../evidence/android-build/phone-F012/README.md)。

**不能做 / 未验证：**

- **不能完成真实 RGB/NIR 程序化切换。** 对 CS-C6CN-3B2WFR 没有已验证可用的程序化 IR-CUT 控制通道（ONVIF/ISAPI/SDK 无可用响应；仅萤石工作室 GUI 手动的日夜开关可用）。APP 的 RGB/NIR/AUTO 按钮只记录“未发送”的请求（`NOT_SENT_UNSUPPORTED`），不改变相机、不停止录像；AUTO 采集在此能力下禁用。它**不是**一个能自动切换真实模态的成品，不能据此声称达到项目核心目标。
- **未在真实 CS-C6CN + 手机 USB-C 以太网组合上运行。** 真机联调用 `adb reverse` + 电脑 mock RTSP + 默认 WiFi 回退（`TEST_ONLY_DEFAULT_NETWORK`），没有接 OTG 网卡，没有真实以太网 `bindSocket`、真实 401 Digest、1920×1080 手机端码流、H.265 或真实相机输入。
- 用户验收 A–J **未通过**。机械 IR-CUT/近红外光谱响应未独立测量，未做受控照明/光谱验证；相机端任何写入都需用户事先明确许可并备份。
- 历史页编辑/删除/zip 导出、SAF、恢复 remux、前台服务/通知、常亮等 UI 全流程未逐一真机验证；自动切换、多次切换与 30 分钟稳定性未在真机验证。
- `release` 构建未签名、未验证；仅 debug APK 可安装。

## 边界与文档

请先读 [`../README.md`](../README.md) 的“先读结论”，再按任务查看：

- [真实设备测试报告](../docs/real-device-test-report.md)：阶段一真实相机结果、F012 真机 mock 联调（§1.5）、A–J 未通过表（§2）
- [摄像头兼容性报告](../docs/compatibility-report.md) 与 [程序化控制可行性](../docs/research/programmatic-control-feasibility.md)
- [APP 使用说明](../docs/app-usage-guide.md)、[Android 工程 README](../android/README.md)
- [有线网络配置教程](../docs/networking-guide.md)、[数据集格式](../docs/data-format.md)、[质量工具](../docs/quality-tools.md)、[适配指南](../docs/adaptation-guide.md)

## 安全提示

- 设备的本地用户名/密码不写入 APK、Git、日志或公开数据集；设置中仅加密保存于本机 Keystore。正式采集前请自行在手机设置页录入，导出数据集前检查公开文件不含凭据。
- 本 APK 含 `INTERNET`、`ACCESS_NETWORK_STATE`、`POST_NOTIFICATIONS`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC`、`WAKE_LOCK` 权限；无存储/位置/相机/麦克风权限。
- 当前 `TEST ONLY` 仅用于本机 mock 联调，正式采集不要开启；采集数据如含 `TEST_ONLY_DEFAULT_NETWORK` 不得当作验收数据。
