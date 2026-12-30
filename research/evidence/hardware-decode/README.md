# 硬件解码预览原型（Media3/ExoPlayer）— REDMI K100 Pro Max

日期：2026-12-30 15:00–15:10
APK：`PocketStream-EZVIZ/dist/PocketStream-EZVIZ-1.6-zh-hardware-prototype.apk`（实验性，含导出 Activity `HardwarePreviewActivity`）

## 背景
LibVLC 3.5.1/3.6.5/3.7.8 在本机尝试 `c2.qti.avc.decoder` 后立即 `MediaCodec via NDK closed`，回退 ffmpeg 软解（6 线程）。改用 Media3 1.6.1 的 RTSP 播放器走系统 MediaCodec。

## 相机限制与绕行
相机 SDP 的 `a=fmtp:96 ... sprop-parameter-sets=` 为空（SPS/PPS 仅随流内发送），Media3 1.5.1/1.6.1 的 `RtspMediaTrack` 直接抛 `IllegalArgumentException: empty sprop value`。
原型加入回环 RTSP 代理 `RtspSdpProxy`：
- 仅监听 `127.0.0.1` 随机端口，连到 `10.136.48.203:554`；
- 收到 DESCRIBE 的 SDP 后，将空 `sprop-parameter-sets=` 注入真实 SPS/PPS（从录像 avcC 提取：`Z00AKpWoHgCJ+WbgICAgQA==`、`aO48gA==`），把 `profile-level-id=420029` 改为实际的 `4d002a`（SPS 实为 Main@4.2），并把 `Content-Base`/`a=control` 地址改写为回环代理；
- RTP over TCP（interleaved）原样转发；媒体轨道仅启用视频，关闭音频。

## 结果
- 日志：`video decoder initialized: c2.qti.avc.decoder` → **系统硬解生效**；`first frame rendered`，画面正常（`preview_hardware.png`）。
- 延迟（同一“手机对相机”递归时钟法，3 帧）：0.422 / 0.400 / 0.384 s，**中位 0.400 s**；对比 VLC 软解版约 0.80 s（更早默认缓存版 1.46 s）。截图 `hwlat_1..3.png`（相机对焦偏软但嵌套时钟可读）。
- 说明：为压低延迟使用 `DefaultLoadControl(200,1000,100,100)`，日志出现周期性“缓冲中…/播放中”状态切换（画面仍连续）；原型的 `HardwarePreviewActivity` 为 `exported=true`，仅用于实验，正式集成时需移除或改为应用内入口并处理鉴权/端口生命周期。

## 尚未做
- 正式替换 App 的 LibVLC 预览并接入 UI（`RGB/NIR/AUTO` 按钮、录像流程）。
- 录像链路仍为 VLC sout；若要边录像边保持硬解预览，需要验证相机是否允许两路 RTSP 同时取流，或改用 MediaCodec+MediaMuxer 录像。

---

## 正式集成（v1.6.1-hw，2026-12-30 15:11–15:36）

APK：`PocketStream-EZVIZ/dist/PocketStream-EZVIZ-1.6.1-hw-zh-arm64-debug.apk`
SHA-256：`dda347ad4f823651aa559053c32220750d6169aa11251e020d8b81d5fecdc052`
（versionCode 7 / versionName 1.6.1-hw，92 单测通过）

### 改动
- 新 `HardwareFullscreenActivity`（主界面「进入预览」进入）：Media3 硬解预览 + 回环 `RtspSdpProxy`；全屏按钮、截图、HUD、萤石 RGB/NIR/AUTO 全部保留。
- 默认录像引擎 **硬解直录**：`H264RtpRecorder` 从代理的同一路 RTP 取流，H.264 RTP（RFC 6184，FU-A/STAP-A/单 NAL）解包 → 原始访问单元（不重新编码）→ `MediaMuxer` 写 MP4。**单路 RTSP、不经过 LibVLC、录像期间预览继续硬解**。注意：`MediaMuxer` 的 AVC 输入需要 Annex B（起始码）样本，由它生成 AVCC/avcC。
- 备用路线 **VLC 兼容录像**：设置页新增开关「使用 VLC 兼容录像（备用）」，默认关闭。开启后 `VlcStreamRecorder` 用独立的无界面 LibVLC 实例、`sout=#std{...mux=mp4}` 流拷贝录像（相机第二路 RTSP）；预览仍为 Media3 硬解。
- 正式构建已移除实验性 `HardwarePreviewActivity`（不再导出）。

### 实测 1：硬解直录（默认，同一路 RTSP）
- 文件：`PS_Recording_20261230_153016_hw.mp4`（`research/evidence/hardware-decode/`）
- ffprobe：H.264 Main@4.2，1920x1080，15 fps，`has_b_frames=0`，328 帧，21.946 s，无音频（视频专用）。
- 解码：328 帧全部可解码（ffmpeg 无错误）；中位帧间隔 66.7 ms；仅 2 处单帧 PTS 间隙（0.134 s，位于 10.27 s 与 14.14 s）。
- 切换：RGB 请求 15:30:20.974→回读 0；NIR 15:30:26.294→回读 1；AUTO 15:30:32.647→回读 2。录像内 0–10.073 s 彩色，帧 152（10.139 s）为过渡帧（chroma 1.273），其后至结束黑白。
- 开始录像时会等到下一个 IDR 才落盘（本次丢弃 6 帧，约 0.45 s）；之后正常连续。
- 日志：`H264RtpRecorder: muxer started ... samples=328, droppedBeforeKey=6, ok=true`。

### 实测 2：VLC 兼容录像（备用，第二路 RTSP）
- 文件：`PS_Recording_20261230_153238_vlc_route1.mp4`
- 预览始终是 `c2.qti.avc.decoder` 硬解；VLC 在后台同时取第二路 RTSP 成功（相机允许两路并发）。
- ffprobe：H.264 Main@4.2 + AAC-LC，1920x1080，403 帧，视频 27.08 s；4 处单帧 PTS 间隙（0.134 s）；画面在 10.67 s 由黑白切到彩色（RGB 生效），后续 NIR/AUTO 均生效，切换帧保留。
- 与旧链路一致，VLC 路线包含相机音频；硬解直录路线目前仅视频。

### 当前手机状态
- 已恢复彩色 + 萤石模式 AUTO（回读 2），默认录像引擎为硬解直录，硬件预览已打开。

### 已知边界
- 硬解直录录像无音频（后续可按需加 AAC RTP 解包）。
- 硬解直录从下一 IDR 起录（未做预录制 GOP 缓存）；VLC 备用路线可立即起录。
- 硬解预览低缓存下日志会短暂出现「缓冲中/播放中」状态；界面只在首帧前显示加载提示。
- 旧 `FullscreenVideoActivity.kt`（LibVLC 预览+录像）仍在源码中但已不被主界面调用。


### 【已回档】GOP 预缓存：零等待起录（2026-12-30 15:38–15:43）

- `H264RtpRecorder` 现在始终解析 RTP 并按 AU 维护“当前 GOP”预缓存（从最近一个 IDR 起，最多 300 帧 / 24 MB）；预览运行期间缓存即保持热状态。
- 点「录制」时先把缓存 GOP 立即写为 pre-roll，再无缝接入实时帧；无需等下一个 IDR（`droppedBeforeKey=0`）。
- 实测 `PS_Recording_20261230_154142_preroll_hw.mp4`：
  - 日志：`zero-wait start: wrote 48 cached GOP pre-roll frames`，`recording stopped: samples=147, preRoll=48, droppedBeforeKey=0`。
  - ffprobe/ffmpeg：147 帧全部可解码，Main@4.2 1920x1080，9.806 s；仅 1 处单帧 PTS 间隙（0.134 s，位于 6.337 s）；录像内 6.27 s 处真实彩色→黑白过渡帧（chroma 1.015）。
  - 本次相机 GOP 约 48 帧（约 3.2 s），所以文件会从按下录制前最近一个 IDR 开始（最多约 3.2 s 预录），**录像时长 = 计时器时长 + 预录时长**。
- 仍未做：AAC 音频；硬件直录为视频专用。
- 当时构建（已被下方回档构建覆盖）：SHA-256 `1960229cfde073c9a9407f0d1021ace145ebd7e9ea06e7683e76dd3b755e79cb`。


---

## 回档记录（2026-12-30 15:44–15:47）

- 按用户要求回档到**不加 GOP 预缓存**的版本：`H264RtpRecorder` 恢复为按下录制后等待下一个 IDR 再开始写文件；不存在 pre-roll 缓存。
- 回档后 APK 已重新构建并安装到主力机（同一路径，versionCode 7 / 1.6.1-hw，92 单测通过）：
  - SHA-256：`dda347ad4f823651aa559053c32220750d6169aa11251e020d8b81d5fecdc052`
- 回档验证（`PS_Recording_20261230_154725.mp4`）：无 "pre-roll" 日志，`muxer started` 比 `recording armed` 晚约 1.4 s，`recording stopped: samples=60, droppedBeforeKey=20, ok=true, size=179296`，符合旧行为。
- 手机当前停在硬解预览页，默认引擎硬解直录（无预缓存），相机保持彩色 + AUTO。
