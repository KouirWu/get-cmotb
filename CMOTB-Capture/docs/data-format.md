# CMOTB Capture 数据集保存规范（schema 1.0）

本文件是 Android APP、桌面质量检测工具和后续标注工具之间的**数据契约**。字段名、单位、空值语义以本文件为准。`null` 表示“未测量/无法确定”，不得用 `0` 或猜测值代替。

## 1. 目录与文件

默认数据根目录（Android 应用专属外部存储，无需存储权限）：

```text
/storage/emulated/0/Android/data/org.cmotb.capture/files/CMOTB-Capture/dataset/
```

每条序列独立目录，目录名即序列编号：

```text
dataset/
  CM_000001/
    video.mp4
    metadata.json
    switch_events.json
    timestamps.csv
    quality_report.json
    capture.log
    annotations.json          # 可选；人工标注，不由 APP 伪造
  CM_000002/
  dataset_index.csv
```

- 序列编号由 APP 分配，格式 `CM_%06d`，同一 dataset 内不复用已存在目录的编号。
- 录像中先写入 `CM_XXXXXX/`，成功结束后原子发布 `video.mp4` 并更新 `dataset_index.csv`。异常中断的目录保留（用于抢救/审查），绝不标为正常完成。
- `dataset_index.csv` 由 APP 和桌面工具根据各序列 `metadata.json` 重建；每次保存/编辑/删除后更新，不能作为唯一真相来源。
- 所有文本文件 UTF-8（无 BOM）。CSV 使用逗号分隔、RFC 4180 引号转义、首行为列名。
- 公开文件（以上全部）**不得**包含本地设备密码、RTSP URL 的 userinfo、Authorization 头。`capture.log` 只出现脱敏后的 `rtsp://host:port/path`。

## 2. `metadata.json`

```json
{
  "schema_version": "1.0",
  "sequence_id": "CM_000001",
  "application_version": "0.1.0",
  "camera_model": "CS-C6CN-3B2WFR",
  "firmware_version": "V5.2.7 build 200109",
  "firmware_source": "operator_provided",
  "captured_at_utc": "2026-12-30T01:02:03Z",
  "captured_at_local": "2026-12-30T09:02:03+08:00",
  "capture_date": "2026-12-30",
  "timezone": "Asia/Shanghai",
  "operator_id": "OP01",
  "camera_ip": "169.254.31.179",
  "rtsp_port": 554,
  "stream_profile": "MAIN",
  "stream_path": "/h264_stream",
  "device_connection": "USB_ETHERNET_DIRECT",
  "operator_network": {
    "interface": "eth0",
    "local_ipv4": "169.254.31.178",
    "prefix_length": 16
  },
  "video_file": "video.mp4",
  "width": 1920,
  "height": 1080,
  "resolution": "1920x1080",
  "video_codec": "H.264",
  "video_codec_mime": "video/avc",
  "time_base": "1/90000",
  "target_fps": 15,
  "actual_average_fps": 14.99,
  "total_frames": 900,
  "duration_s": 60.03,
  "frame_interval_median_ms": 66.71,
  "record_start_requested_at_utc": "2026-12-30T01:02:03.100Z",
  "first_frame_received_at_utc": "2026-12-30T01:02:07.000Z",
  "recording_stop_requested_at_utc": "2026-12-30T01:03:07.000Z",
  "initial_modality": null,
  "initial_modality_source": "unconfirmed",
  "last_requested_modality": "AUTO",
  "switch_count": 0,
  "verified_switch_count": 0,
  "modality_verification_status": "unverified",
  "target_category": "car",
  "scene_type": "outdoor_road",
  "lighting_environment": "night_ir",
  "capture_method": "MANUAL",
  "switching_mode": "MANUAL",
  "auto_plan": null,
  "storage_free_bytes_at_start": 10000000000,
  "storage_free_bytes_at_end": 9980000000,
  "video_size_bytes": 2700000,
  "data_quality_status": "ok",
  "recording_integrity": "complete",
  "quality_report_file": "quality_report.json",
  "switch_events_file": "switch_events.json",
  "timestamps_file": "timestamps.csv",
  "capture_log_file": "capture.log",
  "notes": []
}
```

字段语义（未列出的类型为字符串）：

- `firmware_version` / `firmware_source`：APP 未从此型号发现可用的固件读取接口时，只能由操作者在设置中填写；此时 `firmware_source="operator_provided"`，否则 `null`。不得凭标签臆测。
- `captured_at_utc`：**录像开始写入第一帧**的手机墙上时钟（UTC，毫秒精度亦可），不是摄像头曝光时间，不是点击时间。点击／首帧／首帧接收时间单列。
- `width` / `height` / `video_codec`：来自解码器输出或 SPS 的实际值；连接失败则为 `null`。`video_codec` 为 `"H.264"` 或 `"H.265"`。
- `target_fps`：操作者设定值（仅用于目标说明与异常阈值），不是声称的实测值。`actual_average_fps = total_frames / duration_s`。
- `duration_s = (last_source_pts - first_source_pts) / 90000 + 中位帧间隔`，即覆盖第一帧到最后帧显示结束的时长；仅一帧时等于中位/标称帧间隔，无帧时为 `null`。
- `initial_modality`：`"RGB" | "NIR" | "AUTO" | null`。**仅表示有证据的实际初始模态**；程序控制通道未经验证且操作者未人工确认时必须为 `null`，`initial_modality_source="unconfirmed"`。操作者人工确认时 `"operator_confirmed"`；由已验证的切换事件推出时 `"verified_event"`。
- `last_requested_modality`：最后一次用户/计划请求的模态；未请求过可为 `null`。
- `switch_count`：`switch_events.json` 中事件总数（包括失败的请求）；`verified_switch_count`：`verification_status == "verified"` 的事件数。**UI 的“已发生模态切换次数”显示 `verified_switch_count`**，请求失败不计入。
- `modality_verification_status`：`"unverified" | "partially_verified" | "verified"`，只根据实际过渡帧/人工标注证据，不能因为命令返回 OK 就设成 verified。
- `target_category` / `scene_type` / `lighting_environment` / `operator_id`：设置或历史页编辑后写入；允许空字符串，不编造。
- `capture_method` = `"MANUAL" | "AUTO"`（本次采集模式）；`switching_mode` = `"MANUAL" | "AUTO"`（切换驱动方式）。手动模式下可记录请求但不得自动切换。
- `auto_plan`：AUTO 模式时记录完整计划（schema 见 §7），MANUAL 为 `null`。
- `recording_integrity`：`"complete"`（操作者正常停止、封装成功、无未恢复中断）、`"incomplete"`（断流/网络断开/存储错误/异常停止，已尽量保存有效数据）、`"corrupt"`（无法恢复）。**只有 `complete` 才可视为正常完成。**
- `data_quality_status`：`"ok"`（完整、无已知时间戳/重复异常）、`"needs_check"`（有告警或完整性不足，需人工审查）、`"incomplete"`（未正常完成）。不完整录像一律不得为 `"ok"`。
- `notes`：对象或字符串数组，记录限制/异常；例如控制不可用、控制请求从未发送。

## 3. `switch_events.json`

```json
{
  "schema_version": "1.0",
  "sequence_id": "CM_000001",
  "events": [
    {
      "event_id": "SW_0001",
      "source": "MANUAL",
      "from_modality": null,
      "requested_modality": "NIR",
      "user_click_timestamp": "2026-12-30T01:02:28.000Z",
      "user_click_monotonic_ms": 123456,
      "command_timestamp": null,
      "command_monotonic_ms": null,
      "response_timestamp": null,
      "response_monotonic_ms": null,
      "response_status": "NOT_SENT_UNSUPPORTED",
      "response_latency_ms": null,
      "video_frame_at_command": 341,
      "video_relative_command_s": 22.69,
      "estimated_transition_start": null,
      "estimated_transition_end": null,
      "actual_transition_start_frame": null,
      "actual_transition_end_frame": null,
      "verification_status": "unverified",
      "notes": "No verified programmatic modality-control channel for this camera; request was recorded as failed and no command was sent."
    }
  ]
}
```

- 区分五类时间：
  1. `user_click_timestamp`（及 `user_click_monotonic_ms`）：用户点击按钮的时刻；AUTO 计划事件为 `null`。
  2. `command_timestamp`（及 `command_monotonic_ms`）：控制指令**实际写入控制通道**的时刻；未发送必须为 `null`。
  3. `response_timestamp`（及 `response_monotonic_ms`）：收到摄像头/驱动响应的时刻；`response_latency_ms = response - command`（毫秒）。
  4. `estimated_transition_start/end`：视频内估计的真实模态开始/结束变化的**相对秒**（相对第一帧 PTS 的 `relative_timestamp`）；无法可靠估计必须为 `null`。不得等于命令时间。
  5. `actual_transition_start_frame` / `actual_transition_end_frame`：人工/高可信分析确认的 `timestamps.csv` 中 0 基 `frame_index`；未确认必须为 `null`。
- `source`：`"MANUAL" | "AUTO"`。
- `from_modality`：仅填写有证据的当前实际模态；未确认时 `null`。不得拿上一次“请求”当已确认状态。
- `requested_modality`：`"RGB" | "NIR" | "AUTO"`。
- `response_status`：`"OK" | "ERROR" | "TIMEOUT" | "NOT_SENT_UNSUPPORTED" | "NOT_SENT_NOT_CONNECTED" | "NOT_SENT_NOT_RECORDING" | "NOT_SENT_BUSY"`；可用其他明确状态但必须在 `capture.log` 说明。
  - 本项目中当前萤石设备不存在已验证的程序化控制接口，因此 **不得出现伪造的 `command_timestamp` 或 `OK`**。若用户点击，只能记录 `command_timestamp=null` 与 `NOT_SENT_UNSUPPORTED`（或未连接等真实原因）。
- `verification_status`：`"unverified" | "verified" | "failed"`。只有 `actual_transition_start_frame/end_frame` 经人工标注或经过验证的视频分析确认，才可 `"verified"`。命令响应 OK 不等于 verified。
- `video_frame_at_command`：用户点击/命令发出时，最近一个已完整接收帧的 `frame_index`（若尚无帧为 `null`）；`video_relative_command_s` 同一帧相对时间。**这是接收侧参考，不是真实切换帧。**
- 没有事件时 `events` 为 `[]`。
- 后续人工标注允许修改 `actual_transition_*` 与 `verification_status`，不得改写命令/响应时间。

## 4. `timestamps.csv`

表头固定为：

```csv
frame_index,source_pts,source_dts,time_base,relative_timestamp,receive_monotonic_timestamp,receive_utc,keyframe,au_size,payload_sha256_16,anomaly_flag
```

- `frame_index`：0 基、等于 MP4 中视频 sample 顺序号。人工标注使用同一编号。
- `source_pts`：RTP 90 kHz 时间戳展开后的 64 位整数（按 2^32 环绕展开），不是手机时间。`time_base` 固定 `1/90000`。摄像头曝光时刻无法从 RTSP 获得，本字段只是源流呈现时间戳。
- `source_dts`：空字符串（RTP 不提供可验证 DTS；本项目假定无 B 帧，不伪造 DTS）。后续若从码流可靠得到 DTS，再按同单位填写。
- `relative_timestamp`：`(source_pts - first_source_pts)/90000` 秒，6 位小数；第一帧为 `0.000000`。
- `receive_monotonic_timestamp`：该 access unit 最后一个 RTP 包到达时手机 `SystemClock.elapsedRealtimeNanos()/1_000_000` 的毫秒整数（开机单调时钟），不可与墙上时间混用。
- `receive_utc`：同一到达时刻的 ISO-8601 UTC 墙钟（仅供人看，非曝光时间）；校时跳变用 `receive_gap` 或说明处理，不反推拍摄时间。
- `keyframe`：`true`/`false`；录像第一帧必须为 IDR keyframe。
- `au_size`：该 access unit 的 Annex-B 字节数。
- `payload_sha256_16`：Annex-B access unit 的 SHA-256 前 16 个十六进制字符，用于疑似重复帧检测，不泄露凭据。
- `anomaly_flag`：无异常为空；多个以 `;` 连接。词汇：
  - `pts_gap`：与前一帧 PTS 差 > `max(1.5 × 标称帧间隔, 1.5 × 运行中位帧间隔)`（至少连续 3 帧后启用中位数）；
  - `pts_non_monotonic`：PTS 小于等于前一帧；
  - `pts_duplicate`：PTS 等于前一帧；
  - `receive_gap`：相邻 AU 接收单调时间差 > `max(2 × 标称帧间隔, 500 ms)`；
  - `payload_duplicate`：与前一帧 payload hash 相同且 PTS 递增（疑似重复帧，不是确认的冻结）；
  - `rtp_sequence_gap` / `rtp_lost_packet`：RTP 序号不连续；
  - `stream_discontinuity`：RTSP 断流/超时后仍尝试继续；
  - `missing_keyframe`：录像首帧非 IDR 或解析失败；
  - `config_changed`：SPS/PPS/VPS 在录像中变化（参数集变更，需要审查）。
- 所有行的 PTS 异常、接收 gap、重复 payload 等在写 CSV 时即时计算；写入后不悔改。后续桌面工具可在 `quality_report.json` 中追加独立结论，但不能改 `timestamps.csv` 原始时间。
- 若因网络异常导致某帧不完整，不写入伪造帧；在 `quality_report.json` 的 `video_timestamp_gaps` 和 `stream_interruptions` 中记录，并在 `capture.log` 标注。断流期间的帧数无法知道，不得估算成 0。

## 5. `quality_report.json`

APP 在停止录像时生成基于**接收侧可测量信息**的报告；桌面 `verify_dataset.py --write` 可覆盖为解码级核验报告（`generator` 改变，保留 `on_device_report` 副本或明显标注）。不管谁生成，以下顶层字段必须存在，未知用 `null`：

```json
{
  "schema_version": "1.0",
  "sequence_id": "CM_000001",
  "generated_at_utc": "2026-12-30T01:03:10Z",
  "generator": "cmotb-capture-android",
  "generator_version": "0.1.0",
  "verification_level": "on_device_stream_metrics",
  "total_frames": 900,
  "actual_average_fps": 14.99,
  "duration_s": 60.03,
  "rgb_phase_fps": null,
  "nir_phase_fps": null,
  "transition_phase_fps": null,
  "timestamp_anomalies": 2,
  "timestamp_anomaly_details": {
    "pts_gap": 2,
    "pts_non_monotonic": 0,
    "pts_duplicate": 0,
    "receive_gap": 0,
    "payload_duplicate": 0,
    "rtp_sequence_gap": 0,
    "stream_discontinuity": 0,
    "missing_keyframe": 0,
    "config_changed": 0
  },
  "decode_errors": null,
  "frozen_frames": null,
  "suspected_duplicate_frames": 0,
  "stream_interruptions": 0,
  "video_timestamp_gaps": [
    {"from_frame": 4, "to_frame": 5, "gap_ms": 133.50, "expected_ms": 66.71}
  ],
  "recording_integrity": "complete",
  "recording_integrity_details": {
    "clean_stop": true,
    "muxer_errors": 0,
    "network_lost": false,
    "storage_error": false,
    "truncated": false,
    "recovered_from_partial": false
  },
  "modality_switch_command_success_rate": null,
  "modality_switch_verification": "unverified",
  "modality_switch_details": {
    "events": 0,
    "commands_sent": 0,
    "commands_ok": 0,
    "verified_switches": 0,
    "failed_or_unsent": 0
  },
  "notes": [
    "frozen_frames/decode_errors are not measured by the on-device receiver; run desktop verifier for decoded-frame analysis."
  ]
}
```

- `timestamp_anomalies`：`timestamps.csv` 中 `anomaly_flag` 非空的行数（int）；明细见 `timestamp_anomaly_details`。
- `video_timestamp_gaps`：仅 PTS gap 事件；`expected_ms` 取标称/运行中位间隔，`gap_ms` 是实际相邻 PTS 差。
- `decode_errors`：手机预览 MediaCodec 报告的不可恢复解码错误数；未运行/未测量为 `null`。不得把解码器丢帧写成 0 而声称无错。
- `frozen_frames`：冻结帧数量需要解码帧哈希/`freezedetect` 等分析；APP 接收侧未测时 **必须 `null`**，不得填 0 冒充已测。桌面工具以解码后的连续相同帧哈希与 PTS 判定，填实际计数并注明阈值。
- `suspected_duplicate_frames`：APP 可测，等于 `payload_duplicate` 行数；桌面可独立复核。
- `stream_interruptions`：录像开始后到停止前发生的网络/RTSP 流异常中断次数（0 表示未观察到）。
- `recording_integrity` 与 metadata 一致：`complete` / `incomplete` / `corrupt`。
- `modality_switch_command_success_rate`：`commands_sent == 0` 时为 `null`，否则 `commands_ok / commands_sent`（0–1 小数）；未发送的失败请求不计入分母。
- `modality_switch_verification`：`"unverified" | "partially_verified" | "verified"`，按实际过渡帧证据，不由响应 OK 决定。
- `rgb_phase_fps` / `nir_phase_fps` / `transition_phase_fps`：只有存在**已确认**的模态阶段及帧区间时才可计算（帧数/阶段时长）；否则 `null`。不得用请求时间当真实阶段边界。
- `verify_dataset.py` 的桌面核验报告会填入 `verification_level:"decode_verified"`, `generator:"cmotb-capture-tools"`，可填 `decode_errors`、`frozen_frames`；并保留 `on_device_report` 字段。它不修改视频或原始时间。

## 6. `capture.log`

逐行 UTF-8 文本：`<ISO-8601 UTC> <LEVEL> <component> <message>`，如：

```text
2026-12-30T01:02:03.000Z INFO  rtsp        CONNECT eth0 -> 169.254.31.179:554
2026-12-30T01:02:03.500Z ERROR rtsp        DESCRIBE failed: HTTP 401 (authentication required)
2026-12-30T01:02:04.000Z INFO  recording   START wait_for_idr requested
```

禁止记录：密码、Authorization / WWW-Authenticate 响应值、带 userinfo 的 URL、设备验证码。必须记录：连接/断开、认证结果（成功/失败）、SPS 宽高、RTSP 状态、录像开始/停止、切帧异常、控制请求的 `NOT_SENT_*` 原因、网络丢失、存储不足、封装结果。日志用于科研追溯，不应被截断到无信息。

## 7. AUTO 切换计划（`auto_plan`）

```json
{
  "preset": "C",
  "sequence": ["RGB", "NIR", "RGB"],
  "initial_modality": "RGB",
  "modality_duration_s": 20,
  "total_duration_s": 60,
  "switch_count": 2,
  "dwell_s": 20,
  "min_command_interval_s": 5
}
```

- 预设 A: RGB→NIR；B: NIR→RGB；C: RGB→NIR→RGB；D: NIR→RGB→NIR；E: 用户自定义多次交替。`total_duration_s` 30–120（默认 60），`modality_duration_s` 为正且各段总和等于总时长。`switch_count = sequence.length - 1`。
- 实际自动切换必须经已就绪的 `CameraController` 执行；当前设备控制不可用时，**AUTO 计划不能假装执行**：UI 明确提示不可用并禁止启动 AUTO 采集，或记录 `NOT_SENT_UNSUPPORTED` 失败且不产生“已切换”状态。禁止无条件重复发送同一指令；驱动忙/防抖/超时必须记录并告警。

## 8. `dataset_index.csv`

```csv
sequence_id,captured_at_utc,camera_model,resolution,video_codec,duration_s,actual_average_fps,total_frames,switch_count,verified_switch_count,target_category,scene_type,capture_method,data_quality_status
```

- 每行来自序列 metadata；`sequence_id` 排序。`target_category`/`scene_type` 若含逗号必须 RFC 4180 转义。
- 编辑历史标签或删除序列后立即重建整个索引，使用临时文件 + 原子重命名。

## 9. 人工标注（可选 `annotations.json`）

```json
{
  "schema_version": "1.0",
  "sequence_id": "CM_000001",
  "annotator_id": "A01",
  "annotated_at_utc": "2026-12-30T02:00:00Z",
  "transitions": [
    {"event_id": "SW_0001", "actual_transition_start_frame": 120, "actual_transition_end_frame": 134, "verification_status": "verified", "notes": "IR-CUT switch audible; monochrome settles"}
  ]
}
```

`annotations.json` 只能由人工标注工具写入；离线质量工具可读取并据此计算阶段 FPS。APP/工具不得自动把未经核验的标注写为 verified。

## 10. 兼容与限制

- 本 schema 不规定 `source_dts` 的猜测值；若摄像机支持 B 帧或后续驱动能提供 DTS，应扩展新版本并声明。
- 容器优先 MP4（H.264/H.265 直通，不重编码）。若实现使用中间容器，最终 `video.mp4` 必须是原始码流无损重封装；中间文件与异常恢复过程必须在 `capture.log` / quality report 中说明。
- 任何“实际模态”结论都必须有视频过渡帧或受控光谱验证支持。命令发送时间、响应时间和真实过渡时间（帧）严格分离。
