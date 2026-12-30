# 适配其他摄像头与扩展开发接口

目标：把“网络绑定、RTSP 取流、原始码流录制、数据留存”与“相机型号、认证方式、模态控制”解耦。当前实现只对 EZVIZ CS-C6CN-3B2WFR 做了真机取流验证；**模态控制层是诚实不可用占位**，没有可工作的 ONVIF/ISAPI/海康驱动。新增相机时不得通过改 UI 或伪造 `OK` 来“让按钮工作”。

## 1. 分层与入口

Android 源码在 `android/app/src/main/java/org/cmotb/capture/`：

| 包 | 责任 | 关键文件 |
| --- | --- | --- |
| `connection` | 识别 `TRANSPORT_ETHERNET`；只绑定以太网 `Network` 建 TCP socket；非以太网仅 debug 构建可显式回退 | `EthernetMonitor.kt`、`Transport.kt` |
| `protocol` | RTSP 1.0 握手、Digest/Basic、RTP 解包、H.264/H.265 参数集与 access unit 组装 | `RtspClient.kt`、`RtspAuth.kt`、`Rtp.kt`、`AccessUnitAssembler.kt`、`SpsParser.kt` |
| `streaming` | 单一 RTSP 会话；预览解码与录制共享同一路已接收 access unit；状态与指标 | `CaptureEngine.kt`、`CaptureState.kt`、`PreviewDecoder.kt` |
| `recording` | MP4 封装、时间戳/异常、停止与异常收尾 | `RecordingSession.kt`、`FrameAnomalyTracker.kt`、`Recovery.kt` |
| `dataset` | 序列目录、metadata/switch/quality 写入、编号、历史与导出 | `DatasetStore.kt`、`Models.kt`、`SequenceCounter.kt` |
| `modality` | 模态枚举、AUTO 规则与预设 | `AutoSwitchPlan.kt` |
| `camera` | 统一控制接口与当前设备占位实现 | `CameraController.kt` |
| `settings` | IP、端口、路径、标签、AUTO 规则；口令用 Android Keystore 加密 | `AppSettings.kt`、`SecretStore.kt`、`SettingsRepository.kt` |
| `diagnostics` | 连接诊断（非 Ping 判活） | `RtspProbe.kt` |
| `ui` / 根包 | Compose 界面与依赖组装（以实际源码为准） | `MainActivity.kt`、`CmotbApp.kt` |

录制引擎**只依赖** `CameraController` 接口，不依赖协议实现；模态按钮在 `CaptureEngine.onModalityButton()` 中调用 `controller.requestModality()`，并且**不会**停止录像、重连 RTSP 或写假状态。

## 2. 统一控制契约

`camera/CameraController.kt` 定义：

```kotlin
interface CameraController {
    val id: String
    val displayName: String
    fun capability(): ModalityCapabilityInfo
    suspend fun requestModality(requested: Modality): ModalityRequestOutcome
    suspend fun verifyModality(): Boolean? = null
}
```

- `capability()`：`AVAILABLE` 仅在**真机已验证**控制通道后返回；`mechanism` 写 `"ONVIF"`、`"ISAPI"`、`"HCNetSDK"` 等；带 `verified`、`connected`、中文 `reason`。当前 `UnavailableModalityController` 固定返回 `UNAVAILABLE`、`mechanism="NONE"`、`verified=false`，不会发送任何命令。
- `requestModality()`：返回 `responseStatus`（`OK | ERROR | TIMEOUT | NOT_SENT_UNSUPPORTED | NOT_SENT_NOT_CONNECTED | NOT_SENT_NOT_RECORDING | NOT_SENT_BUSY` 或明确的扩展状态）、点击→命令→响应的墙钟与单调时钟及延迟、`notes`。**只有控制请求确实写到控制通道并收到响应才可 `OK`**；`OK` 也仅代表设备接受请求，不代表图像已切换。
- `verifyModality()`：返回视频/人工核验结果；默认 `null`，表示未确认。没有可靠自动算法前保持 `null`，交付人工帧级标注。
- 当前 UI 的“已切换次数”只显示 `verified_switch_count`，不能把请求次数当成功次数。`switch_events.json` 中 `from_modality`、真实过渡起止帧必须保持 `null`，直到人/经验证的分析确认（见 [data-format.md](data-format.md) §3）。

## 3. 新增一个带真实模态控制的相机：实施顺序

以 ONVIF Imaging 相机为例（**仅为设计路径，当前未实现、未对 C6CN 验证**）：

1. **只读能力发现**：在以太网 `Network` 上调用 `GetServices` → `GetCapabilities` → `GetVideoSources` → `GetImagingSettings` → `GetOptions`；确认是否暴露 `IrCutFilter` 及其可选值。保留原始 XML 响应到本机诊断/证据（先脱敏），不要猜路径或结构。
2. **映射语义**：通常 `IrCutFilter=ON` 预期 RGB，`OFF` 预期 NIR，`AUTO` 自动；这**不是**已验证事实。红外补光/ISP 状态需实测；不要只用饱和度/颜色判断 NIR，不要用灰度软件模拟。
3. **实现驱动**：新类实现 `CameraController`；用独立、短超时的控制连接（绑定 `Network.socketFactory`），不占 RTSP 读线程、不暂停录像、不重建 RTSP。所有控制调用在 `Dispatchers.IO` 或专用串行队列，超时/错误转为 `TIMEOUT`/`ERROR`，只有实际写出 HTTP/SOAP 请求时才记 `commandTimestamp`。
4. **防抖与限流**：同一时刻只允许一个控制请求；对同一目标模态的重复请求合并/拒绝为 `NOT_SENT_BUSY`；不要无条件重试；记录失败与告警。摄像机有最短切换间隔、机械稳定时间时，在能力/配置里给出保守上限并在事件中如实留空/说明。
5. **接入组合根**：在 `CmotbApp` 创建引擎的位置用新 controller 替换 `UnavailableModalityController`（目前只有这一处需要换实现；`CaptureEngine`、录制与数据模型不变）。若要支持多相机选择，应新增设置项与工厂，不要在 `CameraController` 中硬编码当前 IP/口令。
6. **真实模态验收**：在受控照明下同时记录 (a) 控制通道原始响应，(b) 同一 RTSP 会话连续视频，(c) 机械 IR-CUT 可听/可观察证据或近红外响应目标证据，(d) IR 补光/ISP 状态。从视频中标注真实变化起止帧，写入 `actual_transition_start_frame/end_frame`（0 基 `frame_index`），并设 `verification_status="verified"`；自动检测不可靠时保持 `unverified`。
7. **测试门槛**：先 mock 控制端（成功/超时/401/500/重复/慢响应）证明不阻塞 RTSP 与录制；再在真机走测试 D/E/F/G（RGB→NIR、NIR→RGB、双向、≥10 次切换），最后才把 `capability` 改为 `AVAILABLE` 并在 README/报告中写“已验证”。

若相机只支持厂商 SDK：先确认 SDK 有 **arm64-v8a Android** 库、许可允许研究使用、且真机登录/控制成功；Windows DLL 不能直接移植。若只支持私有局域网 Web 控制：先记录可复现的请求/响应并有真实切换证据，再实现为独立驱动；不要把 GUI 自动化当作稳定 API。

## 4. 新 RTSP 相机或新传输

- 新 RTSP 相机：在设置中填 IP/端口/用户名/口令/流路径（或 `rtsp://` 地址）；`RtspUrl` 会处理 userinfo 并避免日志泄露。先用 `tests/device/rtsp_probe.py` 做只读 OPTIONS/DESCRIBE/短时 SETUP/PLAY 验证，再 App 连接。不同相机的认证方式、H.264/H.265、B 帧、RTP over TCP 的互操作需分别验证。
- 当前 `RtspClient` 假设 RTP over TCP interleaved、无 B 帧、每帧一个 access unit；遇到 H.265 参数集、多 slice、AAC 等要扩展 `AccessUnitAssembler`/`SpsParser` 并补单元测试。若新相机不用 RTSP，应为 `CaptureEngine` 抽一个 `VideoSource` 接口，保持 `RecordingSession` 输入（Annex-B access unit + 90kHz PTS + 到达时刻）与数据契约不变。
- 视频真实性的底线不变：保存摄像头原始压缩码流（MP4 直封或中间容器无损重封）；不补帧/不删过渡帧/不叠骨架或文字；不用手机录屏。

## 5. 适配验收与已知缺口

- 本仓库当前**没有**任何已实现的 ONVIF/ISAPI/HCNetSDK 驱动；`UnavailableModalityController` 是唯一实现。新增相机的首个通过条件应是“真机主动切换 + 同会话连续录像 + 帧级过渡证据”，不是代码编译。
- 当前真实设备试验见 [real-device-test-report.md](real-device-test-report.md)；兼容性边界见 [compatibility-report.md](compatibility-report.md)；数据格式见 [data-format.md](data-format.md)。
- 新相机跑通后更新：`docs/compatibility-report.md` 的机型表、`docs/real-device-test-report.md` 的 A–J 记录、`metadata.json` 中 `control_channel`/`modality_control` 相关字段（如 schema 有）以及 UI 能力文案；不要覆盖旧设备的失败证据。
