# CMOTB Capture 数据质量工具（quality tools）

本文档说明 `CMOTB-Capture/tools/` 下的离线数据质量工具、`tests/tools/` 下的测试与 mock
RTSP 源，以及它们的实际测量方法、退出码和已知限制。**字段、状态和空值语义以
`docs/data-format.md`（schema 1.0）为准**；本工具集不重新定义数据契约。

> **证据边界（必须保留）**：这些工具只读取/校验序列，`verify_dataset.py --write` 会备份并
> 生成 `verification_level=decode_verified` 的派生报告；它们**不会**让一条合成序列变成真机
> 证据。`mock_rtsp_server.py` 是本地合成 H.264 回放源，**TEST ONLY**，不是摄像头，也不能被
> 引用为真机证据。`tests/tools/` 的 fixture、`tests/tools/_results/` 的日志全部是合成测试
> 产物（`evidence/` 由 lead 统一管理，本工具集不写入 `evidence/`）。

## 1. 文件清单

| 文件 | 用途 |
|---|---|
| `tools/validate_dataset.py` | schema 1.0 结构 + 逻辑校验（不解码），结构化 error/warning，`--json`，退出码 0/1 |
| `tools/verify_dataset.py` | 解码级核验：ffprobe + ffmpeg `framemd5`，逐帧 PTS/哈希、冻结/重复帧、PTS gap、解码错误、交叉一致性；可选 `--write` |
| `tools/export_dataset.py` | 一个/多个序列无损导出为 zip（保留 `CM_XXXXXX/...` 层级）或复制到目标目录，`--verify` 逐文件 sha256 回读校验 |
| `tools/build_dataset_index.py` | 由 metadata 重建或 `--check` 校验 `dataset_index.csv`（与 APP 的索引列/格式一致） |
| `tools/mock_rtsp_server.py` | **仅测试用**本地 RTSP over TCP 源：H.264 Annex-B → RTP（STAP-A/FU-A/单 NAL）、Digest/Basic、TCP interleaved、marker 丢包/跳包注入 |
| `tools/cmotb_common.py` | 共享常量/解析函数（`INDEX_COLUMNS`、`analyze_pts`、秘密扫描、索引重建等），无独立 CLI |
| `tests/tools/helpers.py` | 合成 fixture 生成器（ffmpeg lavfi 生成 H.264/H.265）、克隆/篡改/运行工具的小工具 |
| `tests/tools/rtsp_test_client.py` | 纯 socket 的 RTSP/RTP 测试客户端，可把收到的 AU 与 `.h264` 源逐 NAL 比对 |
| `tests/tools/test_validate.py` | 30 项校验器单测（含多个负例） |
| `tests/tools/test_verify.py` | 18 项 verify 单测（冻结、PTS gap、H.265、switch、`--write`、`--write` 拒绝、严格模式、工具路径等） |
| `tests/tools/test_export_index.py` | 10 项导出/索引单测 |
| `tests/tools/test_mock_rtsp.py` | 13 项 mock RTSP 单测（含 ffmpeg 真实拉流解码） |
| `tests/tools/e2e_smoke.py` | 合成数据集端到端冒烟（validate → verify → `--write` → 负例 → index → zip → 解压再校验） |
| `tests/tools/_results/` | 上述测试的真实输出与 e2e 日志（合成产物，不是真机证据） |

## 2. 安装与运行环境

- **Python 3.9+（仅标准库）**，无需 pip 安装。本仓库实测 Python 3.9.13（Windows）。
  `tests/tools` 同样只依赖标准库 + ffmpeg。
- **ffmpeg / ffprobe**：只有 `verify_dataset.py` 和需要生成/解码视频的测试会用到。
  本仓库的可用路径：
  - ffmpeg：`E:\RGBT摄像\tools\ffmpeg.exe`（9.0.2）
  - ffprobe：`E:\RGBT摄像\vendor\ffmpeg\verified-extracted\ffmpeg-9.0.2-essentials_build\bin\ffprobe.exe`
- 解析顺序（`cmotb_common.resolve_tool`）：
  1. 显式 `--ffmpeg` / `--ffprobe`；
  2. 环境变量 `FFMPEG` / `FFPROBE`；
  3. 仓库内已知路径（`tools/ffmpeg.exe`、上述 vendor ffprobe）；
  4. `PATH`。
  显式值或环境变量给了但不存在的可执行文件会报错而不是静默回退。
- 所有命令在 `CMOTB-Capture/` 目录下运行（下面示例同）。Windows PowerShell 下建议
  `$env:PYTHONIOENCODING='utf-8'`，避免中文输出乱码。
- **不联网**、不改源文件（`verify --write` 是唯一显式写入数据目录的开关）。

```powershell
cd CMOTB-Capture
$env:PYTHONIOENCODING = 'utf-8'
python tools\validate_dataset.py  <target> --json
python tools\verify_dataset.py    <target> --format json
python tests\tools\e2e_smoke.py
python -m unittest discover -s tests/tools -t tests/tools -p "test_*.py" -v
```

## 3. `validate_dataset.py` — schema 1.0 校验（不解码）

```
python tools\validate_dataset.py TARGET [--json] [--strict] [--version]
```

`TARGET` 可以是：单个序列目录（`CM_XXXXXX/`）、dataset 根目录（含多个 `CM_XXXXXX/`）、
`metadata.json`、`dataset_index.csv`。

**退出码**：`0` 通过；`1` 有 error，或 `--strict` 下任意 warning。非法目标（不存在、不是序列）
也以 `1` 返回 error（`E_TARGET_NOT_FOUND` / `E_TARGET_NOT_SEQUENCE`），不抛异常。
`--strict` 把 warning 也视为失败（`valid` 不变，`passed` 为 false）。`--json` 输出结构化
JSON（stdout 仅 JSON），否则输出人类可读文本（含逐条 error/warning 及其字段路径）。

**JSON 顶层字段**：`tool, tool_version, schema_version, target, strict, valid, passed, kind,
errors[], warnings[], sequences[], dataset_index, summary`。`errors[]/warnings[]` 每项含
`code, message` 及 `sequence_id`/`path` 等定位字段；`sequences[]` 含
`sequence_id, path, valid, passed, errors, warnings, facts, counts`。
`summary` 含 `sequences, valid_sequences, errors, warnings`。

**校验内容（按 `data-format.md` 逐条实现，共约 180 个 error/warning code）**：

- 目录与文件：`CM_XXXXXX` 目录名、`metadata.json`、`timestamps.csv`、`switch_events.json`、
  `quality_report.json`、`capture.log`、视频文件、可选 `annotations.json` 是否存在且可读；
  路径逃逸检查（`E_PATH_ESCAPE`）。
- JSON 必填字段/类型/取值域/枚举/范围（`E_FIELD_MISSING`, `E_FIELD_TYPE`, `E_FIELD_RANGE`,
  `E_UNKNOWN_ENUM`, `E_SCHEMA_VERSION_INVALID` 等）；未知字段只给 warning（`W_UNKNOWN_FIELD`）。
- 序列号：目录名、metadata、timestamps、switch_events、quality_report、dataset_index 的
  `sequence_id` 必须一致（`E_SEQUENCE_ID_*`, `E_SEQUENCE_ID_MISMATCH`, `E_SEQUENCE_DIR_NAME`）。
- `timestamps.csv`：表头列顺序、每行列数、`frame_index` 连续、时间戳格式/UTC、`relative_timestamp`
  首行 0 且与 `pts`/`frame_index` 一致、`relative_timestamp` 单调、`keyframe`/`payload_hash` 格式等
  （`E_TIMESTAMP_*`, `E_CSV_*`, `E_FRAME_INDEX_MISMATCH`, `E_RELATIVE_*`, `E_KEYFRAME_INVALID`,
  `E_PAYLOAD_HASH_INVALID`）；与 metadata 的 `total_frames/duration_s/actual_average_fps/
  frame_interval_median_ms/target_fps` 交叉一致（`E_CSV_FRAME_COUNT_MISMATCH`,
  `E_DURATION_INCONSISTENT`, `E_FPS_DURATION_INCONSISTENT` 等）。
- `switch_events.json` 五类时间逻辑：
  - 未发送（`UNSENT`/`FAILED` 等无 command）不能有 `command_*`/`response_*`
    （`E_EVENT_UNSENT_HAS_COMMAND`, `E_EVENT_UNSENT_HAS_RESPONSE`, `E_EVENT_UNSENT_VERIFIED`,
    `E_EVENT_UNSENT_TRANSITION_FRAMES`）；
  - `SENT` 必须有 command；`OK` 必须有 response；`response_status` 非 OK 时的语义规则；
    延迟必须等于 response-command（`E_EVENT_LATENCY_MISMATCH` 等）；
  - 没有 `actual_transition_start_frame` **和** `actual_transition_end_frame` 时
    `verification_status` 不得为 `verified`（`E_EVENT_VERIFIED_WITHOUT_FRAMES`,
    `E_EVENT_TRANSITION_PARTIAL`）；`actual_*` 范围必须合法、`end>=start`
    （`E_EVENT_TRANSITION_FRAME_RANGE`）；`estimated_transition_*` 只作为估计，不得与
    command/估计时间混作 real frames；
  - 事件顺序、`event_id` 唯一/格式、`event_id` 与 `switch_count`、`verified_switch_count`、
    `modality_verification_status`、`last_requested_modality` 一致（`E_EVENT_*`,
    `E_SWITCH_COUNT_MISMATCH`, `E_VERIFIED_SWITCH_COUNT_MISMATCH`,
    `E_MODALITY_VERIFICATION_CONFLICT`, `E_LAST_REQUESTED_*`）；MANUAL/AUTO 规则
    （`E_EVENT_AUTO_HAS_CLICK`, `E_EVENT_AUTO_IN_MANUAL_MODE`, `E_EVENT_MANUAL_MISSING_CLICK`,
    `E_MANUAL_HAS_AUTO_PLAN` 等）。
- 秘密泄露扫描：`metadata.json`/`switch_events.json`/`quality_report.json`/`capture.log`/`notes`
  不得含 `rtsp://user:pass@`、`Authorization:`、`password=`、`--password` 明文凭据等
  （`E_SECRET_LEAK`）；仅扫描序列目录内文件，不联网。
- metadata ↔ `quality_report.json` 一致性：`total_frames, actual_average_fps, duration_s,
  frozen_frames, decode_errors, timestamp_anomalies, suspected_duplicate_frames,
  video_timestamp_gaps, modality_switch_details/rate, phase fps, recording_integrity,
  data_quality_status` 等（`E_REPORT_*`, `E_STATUS_*`, `E_INTEGRITY_DETAIL_CONFLICT` 等）。
- `dataset_index.csv`（若存在）：表头必须等于 `INDEX_COLUMNS`、行序按 `sequence_id`、
  行集合与目录一致（缺行/多行/重复）、每格值与由 metadata 重算的值语义一致
  （`E_INDEX_HEADER`, `E_INDEX_ORDER`, `E_INDEX_ROW_MISSING/EXTRA/DUPLICATE`,
  `E_INDEX_ROW_VALUE`, `E_INDEX_ROW_COLUMNS`, `E_INDEX_ROW_COUNT` 等）。
  dataset 根目录没有 index 时按契约给 warning（`E_INDEX_MISSING` 见代码）或按 target
  的预期处理；`--json` 的 `dataset_index` 给出比对明细。
- 可选 `annotations.json`：框架/事件引用/重复等（`E_ANNOTATION_*`, `W_ANNOTATION_*`）。

**限制**：纯结构/逻辑校验，**不解码视频**，不验证 `payload_hash` 是否与真实 H.264 载荷相符；
warning 只是提示（例如未知字段、AUTO 无 auto_plan），是否 fail 由 `--strict` 决定；
`capture.log` 只做格式/关键词层面的弱检查。

## 4. `verify_dataset.py` — 解码级核验

```
python tools\verify_dataset.py TARGET [--all] [--write] [--output FILE]
       [--format text|json] [--json] [--strict]
       [--ffmpeg PATH] [--ffprobe PATH]
       [--freeze-min-frames 2] [--gap-factor 1.5] [--pts-tolerance-ms 2.0] [--timeout 300]
```

- `TARGET`：序列目录或 dataset 根目录；`--all` 强制把 TARGET 当 dataset 根（无 TARGET 时用
  `CMOTB-Capture/datasets`，若不存在则报错）。普通目录若含 `CM_XXXXXX/` 子目录自动批量。
- 单序列输出：顶层即单项结果（含 `sequence_id, status, passed, strict_passed, errors,
  warnings, measured, probe, decode, comparisons, modality_evidence, write, ...`）。
  dataset 输出：`scope=dataset, dataset, generated_at_utc, sequences[], summary{sequences,
  ok, needs_check, inconsistent, corrupt, failed, errors, warnings, written}, overall_passed,
  overall_strict_passed`。
- `--output FILE` 另写一份 JSON（文本模式也会写）；`--json` 等价 `--format json`。
- **退出码**：默认只按 error 判失败：`0` 全部 `passed`（`ok` 或 `needs_check` 均可），`1`
  任一 `inconsistent`/`corrupt`/`failed`（或目标不存在），`2` 参数错误（如
  `--freeze-min-frames<2`、`--gap-factor<=1`、没给 target 又没 `--all`）。
  `--strict` 时任何 warning 也 exit 1。`--all` 且 ffmpeg/ffprobe 缺失 → exit 1。
- 异常安全：损坏文件、缺 `video.mp4`、ffmpeg 非零/超时、framemd5 解析失败都返回
  `status` 非 ok 的 JSON/文本，不 traceback。缺视频是 `status=failed`、`E_VIDEO_MISSING`；
  解码器报错误行或 0 帧是 `status=corrupt`。

### 4.1 实际测量方法

1. **ffprobe**：取 `streams`（codec_name/codec_type/width/height/avg_frame_rate/r_frame_rate/
   nb_frames/duration）与 `format`（duration/size）；`-count_frames` 得到实际可读帧
   `nb_read_frames`；`-show_packets` 取 packet 的 keyframe flag。结果在 `probe` 中。
2. **ffmpeg 解码**：对视频解码并输出逐帧 MD5 与 PTS。实际命令记录在
   `decode.command` 与报告 `decode_verification.method`，核心是
   `ffmpeg -v error -i video.mp4 -map 0:v:0 -an -sn -dn -enc_time_base 1/90000
   -fps_mode passthrough -f framemd5 -`（`framemd5` 输出 `stream,dts,pts,duration,size,hash`）。
   `decode.frames[]` 每帧含 `frame_index, pts_ticks(1/90000), pts_s, md5`。
3. **decode_errors**：ffmpeg 以 `-v error` 解码期间 **stderr 的非空诊断行数**
   （`decode.decode_error_lines` 为前 20 行）；`0` 表示 ffmpeg 未报任何 error 级诊断。
   这是"解码器报告的 error 行数"，不是对每一帧的独立误码检测。
4. **frozen_frames / 重复帧**：对**解码后**的逐帧 MD5 扫描：连续帧 MD5 相同且 PTS
   **严格递增**的 run，长度 `>= --freeze-min-frames`（默认 2）计为冻结 run；
   `frozen_frames = Σ(run.length - 1)`，`frozen_runs[]` 记录 `start_frame,end_frame,length,
   frozen_frames,start_pts_s,end_pts_s,duration_ms,md5`。PTS 不推进的相同帧不当作冻结
   （另由重复/非单调 PTS warning 处理）。默认阈值下：4 帧完全相同（PTS 递增）→
   `frozen_frames=3`。该指标是**解码后像素完全相同的帧**；真实静态场景（对着白墙）也会
   触发，所以 `needs_check` 是提示而非造假结论。
5. **PTS 非单调 / 重复 / 缺口**（`cmotb_common.analyze_pts`，单位 1/90000s）：
   - `interval_ms = (pts[i]-pts[i-1])/90`；`non_monotonic_frames` = `pts[i] <= pts[i-1]` 的帧
     下标；`duplicate_pts_frames` = 相等下标；各给 warning（`W_PTS_NON_MONOTONIC`,
     `W_PTS_DUPLICATE`）。
   - **gap**：`interval > gap_factor × baseline`（默认 1.5）。`baseline =
     max(nominal_interval=1000/target_fps, running_median)`，其中 running median 用**此前
     正间隔**，至少 3 个正间隔后才启用；不足 3 个时只用 nominal。`baseline_source` 记录
     `nominal`/`running_median`。输出 `from_frame,to_frame,gap_ms,expected_ms,threshold_ms,
     baseline_source`。例：15fps（66.667ms）序列在 14→15 帧出现 533.333ms 间隔 →
     `gap_ms=533.333, expected_ms=66.667, threshold_ms=100.0, baseline_source=nominal`。
6. **时长 / 实际平均 FPS / 帧数**：`duration_s = (last_pts - first_pts)/90000 +
   median(相邻间隔)`（单帧用 nominal；与 `data-format.md §2` 一致）；
   `actual_average_fps = frame_count / duration_s`；`frame_count = framemd5 帧数`。
   `frame_interval_median_ms` = 相邻间隔中位数；`span_s` = last-first。
7. **与 `timestamps.csv` 的 PTS 交叉核对**：把解码 PTS 归一到首帧 = 0，与 CSV 的
   `relative_timestamp` 比较，逐帧差 `> --pts-tolerance-ms`（默认 2.0ms）即 error
   （`E_CSV_PTS_MISMATCH`），并核对 `pts` 列（`E_CSV_PTS_MISMATCH`）与 gap 帧对集合
   （`E_CSV_GAP_SET_MISMATCH`）。`comparisons.pts_csv` 给出逐帧差异/首个 mismatch；
   `comparisons.pts_gap_sets` 比对解码 gap 集合与 CSV `timestamp_anomaly` 标记的 gap 集合。
8. **其他交叉一致性**（`comparisons` 每项有 `ok`）：
   - 解码帧数 vs metadata `total_frames` vs CSV 行数 vs ffprobe 容器 `nb_frames` vs
     ffprobe `-count_frames` 的 `nb_read_frames`；不一致 → `E_*_FRAME_COUNT_MISMATCH`
     （容器 `nb_frames` 缺失/null 时仅 warning）。
   - `codec`（ffprobe `codec_name` 与 metadata `video_codec`/mime 推导）、`resolution`（宽高）、
     `container`（mp4 容器）、`duration_fps`（metadata `duration_s`/`actual_average_fps`、
     实测时长/FPS 在容差内）、`file_size`（video 文件字节数 vs metadata `video_size_bytes`）、
     `keyframe`（CSV keyframe 列 vs ffprobe packet flag，warning 级）。
   - 旧 `quality_report.json` 的 `frozen_frames/decode_errors/video_timestamp_gaps` 与本次
     实测不一致只给 warning（`W_REPORT_*_DIFF`，`--write` 会以实测为准）。

### 4.2 模态切换证据（不把命令时间当真实切换帧）

`modality_evidence` 的方法固定在 `method`/`ignored_as_transition_boundaries` 中：

- 只采用 `switch_events.json` 中 `verification_status == "verified"` **且**
  `actual_transition_start_frame/end_frame` 均有效（`0<=start<=end<n`）的事件；
  `annotations.json.transitions[event_id]` 的有效帧范围优先（`boundary_source =
  "annotations.json"` 或 `"switch_events"`）。
- **绝不**把 `command_timestamp`、`response_timestamp`、`video_frame_at_command`、
  `estimated_transition_start/end`、`user_click_timestamp` 当作转换边界；这些列在
  `ignored_as_transition_boundaries` 中明示。
- 由 verified 事件构造 phases（RGB/NIR 阶段 + `TRANSITION` 区间），phase FPS 用**解码 PTS**
  按同一 duration 公式逐段计算再按总帧数/总时长汇总；`usable=false` 时 `phases=null`。
  旧报告有 phase FPS 但没有可用证据时 warning `W_PHASE_FPS_UNVERIFIED`；事件自称
  verified 却没有有效帧 → warning `W_EVENT_VERIFIED_WITHOUT_FRAMES_IGNORED`，且不参与计算。

### 4.3 状态与通过规则

| status | 条件 |
|---|---|
| `failed` | 解码未完成（缺视频/ffprobe 或 ffmpeg 缺失/超时等），`decode` 为 null 或 `ran=false` |
| `corrupt` | ffmpeg 返回码非 0、`decode_errors>0`、0 帧、或 framemd5 解析错误 |
| `inconsistent` | 有 error（交叉一致性失败等） |
| `needs_check` | 无 error 但有 warning（冻结帧、PTS gap、旧报告不一致等） |
| `ok` | 无 error 无 warning |

`passed = (len(errors)==0)`；`strict_passed = passed and len(warnings)==0`。

### 4.4 `--write` 的写入与 provenance

**默认不写**；不加 `--write` 只读。加 `--write` 时：

1. 先把原报告备份到 `quality_report.on_device.json`（**仅当该备份尚不存在**时从原始报告写入；
   已存在则保留旧备份，`write.backup_preexisting=true`；`on_device_report` 优先取原报告里
   已有的 `on_device_report` 对象，其次才是原报告对象）。
2. 新 `quality_report.json` 顶层：
   - `generator="cmotb-capture-tools"`, `generator_version`, `verification_level=
     "decode_verified"`, `generated_at_utc`（UTC ISO8601）；
   - 以实测替换：`total_frames`, `actual_average_fps`, `duration_s`, `frozen_frames`,
     `decode_errors`, `video_timestamp_gaps`（仅 `from_frame,to_frame,gap_ms,expected_ms`），
     `timestamp_anomalies/timestamp_anomaly_details/suspected_duplicate_frames`（CSV 可解析时），
     `decode_verification`（方法、阈值、measured、probe、modality_evidence、checks）；
   - `on_device_report`：原报告的完整对象（保留在派生报告中，`verification_level` 变
     `decode_verified` 后仍能追溯设备原始值）；`notes` 追加解码说明（保留旧 note，替换旧的
     同名解码 note）；phase FPS 仅在 `modality_evidence.usable` 时用实测推导，否则保留旧值；
   - `rgb_phase_fps/nir_phase_fps/transition_phase_fps`、`modality_switch_*` 等字段按
     verified 事件与 metadata 重算/保留，缺失的契约必填键补 `null`。
   旧报告的其余键原样保留；`decode_verification.checks` 记录本次 error/warning code。
3. **拒绝写入**：解码未完成（`E_WRITE_NOT_ATTEMPTED`）、无 `quality_report.json`
   （`E_WRITE_NO_REPORT`，不会凭空创建）、原报告不是合法 JSON 对象
   （`E_WRITE_INVALID_REPORT`）、写失败（`E_WRITE_FAILED`）时 `write.written=false`。
   只要解码完成且原报告可解析，即使交叉检查有 error 也会写入实测派生报告（`checks` 里保留
   这些 error）；因此 `--write` 成功 ≠ 数据一致，仍要看 `status/passed/errors`。
4. 写入是原子（临时文件 + replace）；`write` 结果含 `written,path,backup_path,
   backup_preexisting,on_device_report_preserved,verification_level,generator`。
5. `validate_dataset.py` 会反向校验 provenance：`decode_verified` 必须 generator 为
   `cmotb-capture-tools`、必须有 `on_device_report`、冻结/错误计数必须与数值/方法自洽等
   （`E_DECODE_VERIFIED_*`, `E_FROZEN_FRAMES_UNVERIFIED`, `E_ZERO_FRAMES_METRICS_NOT_NULL`）。

### 4.5 合成 fixture 的实测结果（来自 `tests/tools/_results/e2e_smoke.txt`）

| 序列 (合成) | 解码帧 | 实际 fps | 时长 s | frozen | decode_errors | PTS gap | status |
|---|---|---|---|---|---|---|---|
| `CM_000001` normal（H.264 160x120@15） | 30 | 15.0 | 2.0 | 0 | 0 | 0 | ok |
| `CM_000002` frozen（4 帧相同） | 30 | 15.0 | 2.0 | **3** | 0 | 0 | needs_check |
| `CM_000003` pts_gap | 30 | 12.1622 | 2.466667 | 0 | 0 | **1**（14→15，533.333ms） | needs_check |
| `CM_000004` switch（60 帧，verified 20..24） | 60 | 15.0 | 4.0 | 0 | 0 | 0 | ok |
| `CM_000005` h265（ffprobe codec=hevc） | 30 | 15.0 | 2.0 | 0 | 0 | 0 | ok |

这些数字是 `ffmpeg framemd5` 实测；`--write` 后报告 `generator=cmotb-capture-tools`、
`verification_level=decode_verified`、`on_device_report` 为原对象，且 validate 仍通过。
它们**只证明工具对合成数据的测量正确**，不是真机数据质量结论。

### 4.6 verify 的限制

- 只核验视频流；音频/字幕（若有）记 warning `W_EXTRA_AUDIO_STREAMS` 不深入检查。
- `decode_errors` 是 ffmpeg `-v error` 的诊断行数；ffmpeg 能静默容忍的轻微损坏、像素层面的
  花屏不一定检出；`framemd5` 是解码后原始帧 MD5，与容器/码流层面的 `payload_hash` 不是同一
  概念。冻结检测会把真实静止场景标 `needs_check`；`--freeze-min-frames`/`--gap-factor`
  可调。PTS gap 检测依赖 `metadata.target_fps`（或首段实测中位数）作为 nominal。
- 时长公式按契约 `(last-first)+median`，不是 ffprobe container duration（二者可能舍入不同，
  比较有容差；container 差异给 `W_PROBE_DURATION_DIFF`）。
- 逐帧 PTS↔CSV 比较只使用首帧归一后的相对时间；B 帧（有 `W_BFRAMES_DETECTED` warning）时
  以解码输出 PTS 为准，不假定显示顺序与 CSV 一致；`--pts-tolerance-ms` 默认 2.0。
- 视频文件名按 `metadata.video_file` 解析（缺省 `video.mp4`）；只允许位于序列目录内的相对
  路径，绝对路径/`..` 越界会被拒绝（`E_VIDEO_MISSING`），不会读取序列目录外的文件。
- ffprobe `nb_frames` 对部分容器可能缺失（null）→ 仅 warning，不会误判。
- 超时（默认 300s/子进程）后该序列为 `failed`，不会写 `decode_verified`。
- 不修改 `timestamps.csv`/`switch_events.json`/`metadata.json`；`--write` 只写
  `quality_report.json` + 一次性备份 `quality_report.on_device.json`。
- 无真机数据集可用于本次验证：本仓库此时代码树内没有真实 `CM_XXXXXX` 采集序列；所有 e2e
  都用合成 fixture。

## 5. `build_dataset_index.py` — 重建/检查索引

```
python tools\build_dataset_index.py TARGET [--output FILE] [--check] [--json]
```

- 只从每个 `CM_XXXXXX/metadata.json` 推导，不读视频。列与 APP 的 `dataset_index.csv` 一致：
  `sequence_id, captured_at_utc, camera_model, resolution, video_codec, duration_s,
  actual_average_fps, total_frames, switch_count, verified_switch_count, target_category,
  scene_type, capture_method, data_quality_status`。行按 `sequence_id` 升序；`None` 写空串，
  `float` 整数值写 `2.0` 形式，`bool` 写 `true/false`（`format_index_value`）。
- `--check`：只比较不写；`status=up_to_date` → exit 0；`stale`（缺索引/内容不同/行序或行集
  不同）→ exit 1，`diffs[]` 给出 `kind`（如 `value`/`missing_row`/`extra_row`/`order`）与
  明细。`--json` 结果键：`root,index_path,status,ok,sequence_count,written,changed,errors,
  warnings,diffs`。
- 不带 `--check`：写 `<TARGET>/dataset_index.csv`（或 `--output` 指定副本，不动原索引）；
  `status=rebuilt`（或 `up_to_date`），`changed` 表示内容是否变化。写是原子写。
- 退出码：`0` ok；`1` 错误或 `--check` 过期；`2` TARGET 不是 dataset 根（例如单序列目录，
  或不存在）。单序列目录在 `--json` 下也输出合法 JSON 错误结果（exit 2）。
- 限制：只校验/重建索引这一派生文件，不做 schema 级校验（那是 validate 的事）；不联网。

## 6. `export_dataset.py` — 无损打包/复制

```
python tools\export_dataset.py TARGET [TARGET ...] -o OUTPUT
       [--format auto|zip|copy] [--force] [--verify] [--no-index] [--json]
```

- `TARGET`：dataset 根目录或一个/多个序列目录；`--format auto`：`-o` 以 `.zip` 结尾→zip，
  否则 copy。
- **zip**：条目为 `CM_XXXXXX/<相对路径>`（保留目录层级），dataset 根目录目标附带
  `dataset_index.csv`（除非 `--no-index`；单序列目标不附）。含
  `quality_report.on_device.json` 等所有序列文件，**不重编码、不改字节**。
- **copy**：复制到目标目录；目标非空时必须 `--force`；`--force` 时覆盖同名文件，但**不会
  删除目标中多余旧文件**（已知限制）。zip 已存在时无 `--force` 拒绝覆盖。
- `--verify`：zip 用 `zipfile` 逐条重读并比对源 sha256；copy 重读目标文件比对 sha256。
  `verified={ok,checked_entries,mismatches}`。
- 保护：输出路径不能位于源序列/dataset 内部（避免自包含/破坏源）；源文件只读不修改。
- JSON 结果：`ok, output, format, sequence_ids, files, bytes, verified, errors, warnings`。
  退出码：`0` 成功；`1` 失败（目标不存在、输出已存在且无 `--force`、校验不一致等）。
- 限制：zip 不加密；不清理输出目录里的旧杂项文件；不验证数据 schema（请先 validate）。

## 7. `mock_rtsp_server.py` — TEST ONLY 本地 RTSP 源

> **TEST ONLY — SYNTHETIC STREAM — NOT REAL CAMERA EVIDENCE**
> 它回放本地 `.h264`（建议用 ffmpeg lavfi 生成），不连接任何摄像头、不录制、不能作为真机
> 证据。启动 banner 会打印 TEST ONLY 标识；`--quiet` 只关闭逐请求日志，不隐藏 banner。

```
python tools\mock_rtsp_server.py STREAM.h264 [--host 127.0.0.1] [--port 8554]
       [--fps 15] [--auth none|basic|digest] [--username U] [--password P]
       [--realm R] [--mtu 1400] [--no-stap-a] [--loop]
       [--marker-loss-every N] [--drop-packet-every N] [--quiet]
```

生成合成 H.264 源（ffmpeg one-liner，测试 helper 也这么做）：

```powershell
& 'E:\RGBT摄像\tools\ffmpeg.exe' -y -hide_banner -loglevel error -f lavfi `
  -i "testsrc2=size=160x120:rate=15:duration=2" -c:v libx264 -preset veryfast -pix_fmt yuv420p `
  -g 15 -keyint_min 15 -sc_threshold 0 -bf 0 -f h264 tests\tools\_results\sample.h264
python tools\mock_rtsp_server.py tests\tools\_results\sample.h264 --port 8554
```

- 协议：RTSP/1.0 over TCP，单 track H.264；方法 `OPTIONS / DESCRIBE / SETUP / PLAY /
  GET_PARAMETER / TEARDOWN`；不支持的 method → 405；`SETUP` 必须请求
  `RTP/AVP/TCP` + interleaved（UDP 传输 → 461 Unsupported Transport）。
- SDP：`m=video 0 RTP/AVP 96`、`a=rtpmap:96 H264/90000`、`a=control:trackID=0`、
  `a=fmtp:96 packetization-mode=1;profile-level-id=...;sprop-parameter-sets=<SPS b64>,<PPS b64>`、
  `a=range:npt=0-<duration>`（若时长已知）。
- 认证：`--auth none`（默认）或 `basic`/`digest`（MD5，支持 `qop=auth` 或无 qop，nonce/realm
  由服务端生成；`--password` 省略时随机生成并打印在 banner）。凭据只用于本地测试，仓库里
  不写真实凭据。
- RTP：over RTSP TCP interleaved（`$` 帧，channel 0）；payload type 96；单 NAL、
  STAP-A（聚合小 NAL；`--no-stap-a` 关闭）、FU-A（拆分大 NAL）；按 `--fps` 节拍发送，RTP
  timestamp 步进 `90000/fps`；每 AU 末包置 marker（除非故障注入）。SSRC 固定随机。
- `--loop` 循环；默认只发一遍：**发完不会发送 RTSP EOS，也不会主动关连接**（见限制）。
- 故障注入：`--marker-loss-every N` 清除每第 N 帧的 marker（AU 数仍完整）；
  `--drop-packet-every N` 跳过每第 N 个 RTP 包（序列号仍递增，用于测 gap 计数）。
- 测试客户端（`tests/tools/rtsp_test_client.py`）：
  `python tests\tools\rtsp_test_client.py --url rtsp://127.0.0.1:8554/live --frames 99
  --source tests\tools\_results\sample.h264 --json`，会用纯 socket 走 OPTIONS→DESCRIBE→
  SETUP→PLAY→(GET_PARAMETER)→TEARDOWN，重组 STAP-A/FU-A 并逐 NAL 与源比对
  （结果含 `matched_source`, `source_complete`, `sprop_matches`, `seq_gaps`,
  `missing_markers`, `rtp_packets` 等）。
- **ffmpeg 拉流注意**：mock 单遍发完不关连接，因此 `ffmpeg -t` 必须**小于源时长**且源足够长
  （例如 30 帧 2s 源用 `-t 1.5`）；对 12 帧 0.8s 源用 `-t 1.0` 会等到超时（无 stderr）。
  单测用 30 帧源 + `-t 1.5` 验证 ffprobe 得到 h264 160x120 且可读帧数 >= 8。
- 限制：**H.265 未实现**（仅 H.264；verify/validate 对 H.265 序列仍可工作）；只支持 RTP over
  TCP interleaved，不支持 UDP、RTCP、多 track、RECORD、SET_PARAMETER、PAUSE；单个 TCP
  连接一次会话，无并发压力测试；认证是简化实现（单 nonce、不强制 nonce 失效），不可作
  安全实现参考；非线程安全要求高负载；不保证与任意 Android/ffmpeg 版本完全互操作，已实测
  ffmpeg 9.0.2 可拉流并解码。

## 8. 测试

```powershell
cd CMOTB-Capture
$env:PYTHONIOENCODING = 'utf-8'
python -m unittest discover -s tests/tools -t tests/tools -p "test_*.py" -v
python tests\tools\e2e_smoke.py
```

注意 `-t tests/tools`（`tests/tools` 无 `__init__.py`，`-t .` 会报 Start directory is not
importable）；也可以直接 `python -m unittest tests.tools.test_validate -v` 等。

- **实测**：`Ran 71 tests in 29.895s` → `OK`（Python 3.9.13，ffmpeg/ffprobe 自动探测）。
  分解：test_validate 30、test_verify 18、test_export_index 10、test_mock_rtsp 13。
  完整 verbose 输出：`tests/tools/_results/unittest_all.txt`。
- **e2e**：`e2e_smoke.py` 16/16 checks 通过；输出 `tests/tools/_results/e2e_smoke.txt` 与
  `e2e_verify_dataset.json`。覆盖：合成 5 变体数据集 validate → verify → switch `--write`
  → 缺视频负例 → 伪造 verified 事件负例 → index check → zip `--verify` → 解压 → validate
  → verify。
- 合成 fixture（`helpers.make_sequence`，全部 ffmpeg lavfi testsrc2，160x120，无真机内容）：
  - `normal`：30 帧 15fps H.264，无异常；
  - `frozen`：在中间把 4 帧替换为同一帧（PTS 仍递增）→ 3 个冻结帧；
    （实现用 concat/`-vf` 调整时间戳，测试事实：`frozen_frames=3`, `frozen_runs[0]` 帧 11–14）
  - `pts_gap`：用拼接/滤镜造成 PTS gap（14→15，533.333ms），CSV 标 anomaly；
  - `switch`：60 帧，verified 事件 `SW_0001` actual 20..24，phases RGB 0–19 / TRANSITION
    20–24 / NIR 25–59；
  - `h265`：H.265（hevc）30 帧 15fps，用于确认 codec 推断与解码测量对 H.265 成立。
  - 负例（validate/verify 单测）：缺文件、缺 video、伪造 verified、未发送却有 command/
    response、密码/`rtsp://user:pass@`/Authorization 泄露、时间矛盾（command 晚于
    response、latency 不符、命令帧越界）、CSV 与 metadata 不一致、索引过期/行缺失/值篡改、
    损坏视频（截断/非视频字节）、`--write` 拒绝（无报告/解码失败）、`--strict`、`--output`
    等。测试覆盖至少 12 个 validate 负例、verify 的 corrupt/inconsistent/failed 分支。
- mock 单测覆盖：包化/重组（STAP-A、FU-A、单 NAL、`--no-stap-a`）、SDP sprop、无认证/
  Basic/Digest 拉流、错误/缺失凭据拒绝、`--marker-loss-every`、`--drop-packet-every`、
  ffmpeg 真实拉流并解码（h264/160x120/可读帧数）、CLI banner（TEST ONLY）与 Digest 握手。
- **所有测试数据是合成样例**，位于临时目录/`tests/tools/_results`；**没有**写入 `evidence/`，
  也**没有**冒充真机采集。日志文件中的 tmp 路径在 `%TEMP%`，运行后清理。

## 9. 已知限制与未实现

1. **没有真机数据验收**：本工具作者没有连接摄像头/模拟器，未跑过 Android 客户端；
   "真机/模拟器"证据由其他角色负责。本工具集只证明合成样例上的行为。
2. `verify_dataset.py` 不做 payload hash / H.264 码流级逐 NAL 校验；它核验的是解码后帧
   PTS/MD5 与元数据/CSV 的一致性。
3. `mock_rtsp_server.py` 不支持 H.265、UDP、RTCP、多 track、PAUSE/RECORD；认证为简化
   实现；单遍发完不发送 EOS/不关连接（ffmpeg 需 `-t` 小于源时长）。
4. 冻结帧算法基于解码 MD5 完全相同；真实静止场景会触发 warning（不自动判造假）；
   PTS gap 阈值是启发式（1.5×max(nominal, running median)），对低帧率/变速流需调参。
5. `decode_errors` 仅是 ffmpeg error 级诊断行数，不是完整误码检测。
6. `--write` 的前提是原报告存在且可解析；不会从零创建报告；已存在的
   `quality_report.on_device.json` 永不覆盖（保留首次备份）；`--write` 即使存在一致性
   error 也会写实测派生报告（务必看 `status`/`errors`）。
7. `export --force` 不清理输出目录中旧的无关文件；zip 不加密。
8. `build_dataset_index` 只从 metadata 派生，不读视频；索引过期是 `--check` 退出 1 的
   预期行为。
9. 环境：只在 Windows + Python 3.9.13 实测；路径分隔符/编码在其它平台未测（代码用
   pathlib、UTF-8 打开，预期可用但未验证）。
10. 交付前（lead）已将来源不明、不属于本工具集的 `tools/wired-probe/`、临时 APK 与
    `mumu-wired.png` 移到 `.toolchain/quarantine/`（不在交付目录内）；本工具集测试不覆盖它们。
11. 交付前（lead）用 F012 APK 在 realme RMX3560 真机 + 合成 mock 流（`TEST ONLY`）产生
    `CM_000002`，`validate --strict` 与 `verify` 均通过；见 `evidence/tests/real-phone/`。
    这是真机 UI/录制链路联调，**不是真实摄像头/以太网绑定验收**，不改变 A–J 未通过的结论。

## 10. 结果与可复现命令

| 内容 | 路径 |
|---|---|
| 全量单测（71 项，29.895s，OK） | `tests/tools/_results/unittest_all.txt` |
| 端到端冒烟（16/16） | `tests/tools/_results/e2e_smoke.txt` |
| e2e 的 verify JSON（合成 5 序列） | `tests/tools/_results/e2e_verify_dataset.json` |

```powershell
cd CMOTB-Capture
$env:PYTHONIOENCODING = 'utf-8'
python -m unittest discover -s tests/tools -t tests/tools -p "test_*.py" -v *> tests\tools\_results\unittest_all.txt
python tests\tools\e2e_smoke.py
```

复跑单个工具：

```powershell
python tools\validate_dataset.py tests\tools\_results\...  # 任意 CM_XXXXXX 序列或 dataset
python tools\verify_dataset.py <dataset> --format json --output verify.json
python tools\verify_dataset.py <sequence> --write --format json
python tools\build_dataset_index.py <dataset> --check --json
python tools\export_dataset.py <dataset> -o out.zip --verify --json
```
