# 真机联调证据：realme RMX3560 + mock RTSP（TEST ONLY，不是相机验收）

> **边界（先读）**：这里证明的是 **Android 14 真机能够安装/启动 F012 debug APK，并在
> `TEST ONLY`（调试专用、默认网络）通道下通过 `adb reverse` 连接主机上的
> `tools/mock_rtsp_server.py` 合成 H.264 流，完成竖屏/横屏预览、MediaMuxer 原始码流录制、
> 停止保存与质量校验**。它**不是**目标手机 + 真实 CS-C6CN-3B2WFR 的以太网直连验收：
> 本会话没有在手机上接 USB-C 转 RJ45 网卡/网线，`127.0.0.1:55485` 是经 USB/adb 的合成流。
> 因此用户验收 **A–J 仍未通过**；真实以太网绑定、真实 RTSP 401 Digest 往返、1920×1080
> H.265、真实 IR-CUT 切换、夜视/补光均未由本证据验证。

## 设备与最终 APK

- 设备：realme RMX3560（真我 GT NEO 3；`device=RE5489`），Android 14 / SDK 34，arm64-v8a，
  1080×2412 @480dpi（360×804dp），指纹与 adb 序列见 [`phone-info.txt`](phone-info.txt)。
- 最终 APK：`dist/CMOTB-Capture-v0.1.0-debug.apk`，10,563,414 B，
  SHA-256 `f01299235be1a11bfe88c0e6385769384bb632dfa9c1bdfeea1a2af1924d8721`（F012）。
  构建/单测与静态核验见 [`../../android-build/README.md`](../../android-build/README.md)
  和 [`../../android-build/phone-F012/README.md`](../../android-build/phone-F012/README.md)。
  18 suites / 230 JVM tests 通过（非设备测试）；APK 为工程内 debug key 签名、仅 v2。
- 联网方式：`adb reverse tcp:55485 tcp:55485`（USB 通道）→ 主机
  `tools/mock_rtsp_server.py --port 55485 --auth none --loop --fps 15`
  → 手机 App 设置 `127.0.0.1:55485/h264_stream`、`TEST ONLY` 开关开。
- 测试日期：2026-12-30 00:07–00:23（Asia/Shanghai）。手机仅接 PC USB；**未连接 OTG 网卡**。

## 关键结果（F012 + mock）

- 录像 `CM_000002`：**280 帧 / 18.666667 s / 15.0 fps / 320×180 / H.264**，设备端结果
  `complete / ok`；`switch_count=2`、`verified_switch_count=0`。
- `validate_dataset.py --strict`：**VALID，0 error，0 warning**；
  `verify_dataset.py --strict`：**PASS**，decoded frames=280、avg_fps=15.0、decode_errors=0、
  frozen_frames=0、pts_gaps=0，container 280 / ffprobe 280。
- 两次模态请求为 `NIR`、`RGB`：`command_timestamp=null`、`response_status=NOT_SENT_UNSUPPORTED`、
  `verification_status=unverified`；录制期间未中断录像。**这不是真实模态切换**，只是
  “请求未发送”事件在真机录制中的持久化证据；`actual_transition_start/end_frame` 为 null。
- 数据文件：`mock-run-F012/CM_000002/` 的 `video.mp4`、`metadata.json`、`switch_events.json`、
  `timestamps.csv`、`quality_report.json`、`capture.log`。
  **CM_000002 的 `raw_stream.h264.tmp` 未保留**：android-dev 拉取时遇 adb 目录名异常，
  清理过程中误删了该附加恢复备份；它不是 manifest schema 的必需文件，`video.mp4` 及
  以上校验不受影响；该事故已写入 `phone-F012/README.md` 与本目录。设备上 CM_000001 的
  `raw_stream.h264.tmp` 仍在，但其 metadata 来自 40AE 的旧 null 标注，不纳入通过数据。
- 历史页能同时列出 CM_000001（40AE 旧标注，兼容读取）与 CM_000002（F012 新数据）。

## 修复—复测证据链（40AE → 4F0A → F012）

1. **40AE（10,242,819 B，sha `40ae0569…`）首次真机运行**：安装/启动成功，app 能通过
   mock 流预览并录得 `CM_000001`（399 帧 / 26.6 s），record 期间点击 NIR/RGB/AUTO 未中断，
   最终 `complete / ok`，verify 通过。但两处问题：
   - **UI P1**：真机 1080×2412 旋转横屏（内容高约 236dp）时左列 TopStatusStrip+
     ModalityStrip 挤掉预览（权重 0），界面无预览节点；见
     [`pre-fix/landscape-40ae-preview-missing.png`](pre-fix/landscape-40ae-preview-missing.png)。
     4F0A 修复后，真机竖屏与短横屏均可见预览和模态按钮，截图见 [`ui/`](ui/)；
     F012 进一步 `tight` 微调使短横屏首屏即可见“开始录像”，见 `phone-F012/`。
   - **schema 5 errors**：`validate --strict` 报 3 个 metadata 标注字段 `null`（期望 str）和
     2 个 `video_relative_command_s` 与 CSV 同帧值差 3.33 ms（期望 ≤2 ms）；原始输出见
     [`pre-fix/validate-40ae-5-errors.txt`](pre-fix/validate-40ae-5-errors.txt)，
     同数据 verify 通过（[`pre-fix/verify-40ae-pass.txt`](pre-fix/verify-40ae-pass.txt)）。
     **F012 修 app 不改 validator**：空标注写 `""`；事件相对时间与 CSV 同源 6 位小数；
     CM_000002 两个校验均通过。
2. **4F0A**（10,562,871 B，sha `4f0af8d3…`）：仅 UI 响应式修复（短横屏双栏、两行状态条、
   单行 chips），真机截图即在 [`ui/`](ui/)（`portrait*.png`、`landscape-*.png`）。
3. **F012**（最终，sha `f0129923…`）：含 4F0A 的 UI + schema 修复 + `tight`；`schema-*.png`、
   validate/verify 原始输出、构建日志在 `evidence/android-build/phone-F012/`。

> 并发崩溃历史：首次（e01e，23:52，MuMu Android 12 模拟器 + mock）在录制约 18s 时发生
> `RateWindow` 跨线程 `ConcurrentModificationException`；原始 logcat、截图与未完成
> CM_000001 见 [`../emulator/pre-fix/`](../emulator/pre-fix/)。该问题在 40AE 通过加锁修复，
> 40AE/4F0A/F012 的真机录制均未再出现崩溃（logcat 无 FATAL/CME）。之后没有在模拟器重跑
> post-fix；真机证据取代它，但模拟器历史仍保留。没有 `post-fix/` 目录。

## 仍未验证（不能由本目录推断）

- 真实 CS-C6CN-3B2WFR 经 Android USB-C→RJ45 的 `TRANSPORT_ETHERNET` 绑定、同网段直连、
  401 Digest 认证、1920×1080@15 主码流、动态 H.264 参数集、真实码流丢帧/时间戳；
- 真实机械 IR-CUT、ISP 状态、红外补光/近红外响应，以及任何程序化模态切换（仍不可用）；
- H.265 真机解码；A–J 中的 B–J 规定时长/次数/异常注入；30 分钟稳定性；拔线/断电恢复；
- 历史页编辑/删除/批量导出、SAF 导出、异常恢复 remux、通知/前台服务/常亮等未逐项点测。

复跑命令（本机路径按实际替换；ffmpeg/ffprobe 用本机已验证的 9.0.2）：

```powershell
$env:PYTHONIOENCODING='utf-8'
python CMOTB-Capture\tools\validate_dataset.py evidence\tests\real-phone\mock-run-F012\CM_000002 --strict
python CMOTB-Capture\tools\verify_dataset.py evidence\tests\real-phone\mock-run-F012\CM_000002 --strict
```
