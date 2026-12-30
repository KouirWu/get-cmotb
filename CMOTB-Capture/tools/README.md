# CMOTB Capture — data quality tools

离线数据质量工具（schema 1.0）与 **TEST ONLY** 的本地 mock RTSP 源。字段/状态语义以
[`../docs/data-format.md`](../docs/data-format.md) 为准；完整用法、指标定义、实测结果与限制见
[`../docs/quality-tools.md`](../docs/quality-tools.md)。

> 这些工具不会把合成数据变成真机证据。mock 源是本地合成 H.264 回放，**不是摄像头**；
> `tests/tools/_results/` 里的日志全部是合成测试产物，**不是** `evidence/` 真机证据。

## 快速上手

```powershell
cd CMOTB-Capture
$env:PYTHONIOENCODING = 'utf-8'

# 1) schema 1.0 结构/逻辑校验（不解码）—— exit 0/1
python tools\validate_dataset.py <dataset-or-CM_XXXXXX> --json

# 2) 解码级核验（ffprobe + ffmpeg framemd5）—— exit 0/1
python tools\verify_dataset.py   <dataset-or-CM_XXXXXX> --format text
python tools\verify_dataset.py   <dataset> --format json --output verify_result.json
python tools\verify_dataset.py   <sequence> --write      # 备份原报告并写 decode_verified 派生报告
python tools\verify_dataset.py   <dataset> --all --strict

# 3) 索引重建 / 过期检查
python tools\build_dataset_index.py <dataset> --check --json
python tools\build_dataset_index.py <dataset>

# 4) 无损导出（zip 保留 CM_XXXXXX/... 层级）并回读校验
python tools\export_dataset.py <dataset> -o dataset.zip --verify --json
python tools\export_dataset.py <CM_XXXXXX> [<CM_YYYYYY> ...] -o out_dir --format copy --verify

# 5) TEST ONLY 本地 mock RTSP（H.264 over TCP）—— 仅集成测试用
python tools\mock_rtsp_server.py tests\tools\_results\sample.h264 --port 8554
```

ffmpeg / ffprobe 会自动探测（`E:\RGBT摄像\tools\ffmpeg.exe` 与 vendor 下的 `ffprobe.exe`），
也可用 `--ffmpeg`/`--ffprobe` 或环境变量 `FFMPEG`/`FFPROBE` 指定。只需要 Python 3.9+ 标准库。

## 文件

| 文件 | 作用 |
|---|---|
| `validate_dataset.py` | schema 1.0 校验，error/warning 结构化输出；`--json`、`--strict` |
| `verify_dataset.py` | 解码级核验：帧数/FPS/时长、冻结帧、PTS gap/重复/非单调、解码错误、CSV/metadata/report 交叉一致、verified 事件 phase FPS；`--write` 保留 provenance |
| `build_dataset_index.py` | 从 metadata 重建/检查 `dataset_index.csv` |
| `export_dataset.py` | 无损 zip/copy 导出，`--verify` 逐文件 sha256 回读 |
| `mock_rtsp_server.py` | **TEST ONLY** RTSP/TCP H.264 源：OPTIONS/DESCRIBE/SETUP/PLAY/GET_PARAMETER/TEARDOWN、Basic/Digest、STAP-A/FU-A、marker 丢包/跳包 |
| `cmotb_common.py` | 共享常量与函数（`INDEX_COLUMNS`、`analyze_pts`、索引/秘密扫描工具等） |

测试与测试客户端在 `../tests/tools/`：

```powershell
python -m unittest discover -s tests/tools -t tests/tools -p "test_*.py" -v
python tests\tools\e2e_smoke.py
python tests\tools\rtsp_test_client.py --url rtsp://127.0.0.1:8554/live --source tests\tools\_results\sample.h264
```

实测（2026-12-29，Python 3.9.13，合成样例）：`Ran 71 tests in 29.895s — OK`；e2e 16/16。
输出在 `tests/tools/_results/`（`unittest_all.txt`、`e2e_smoke.txt`、`e2e_verify_dataset.json`）。

## 退出码速查

| 工具 | 0 | 1 | 2 |
|---|---|---|---|
| `validate_dataset.py` | 通过（`--strict` 下还要求无 warning） | 有 error / `--strict` warning / 目标非法 | — |
| `verify_dataset.py` | 所有序列 `passed`（`ok` 或 `needs_check`；`--strict` 要求无 warning） | 任一 `inconsistent`/`corrupt`/`failed` / 目标不存在 | 参数错误 |
| `build_dataset_index.py` | ok / up_to_date | `--check` 过期 或错误 | target 不是 dataset 根（含单序列目录） |
| `export_dataset.py` | 导出成功（`--verify` 时校验也通过） | 任意失败（目标不存在、输出已存在无 `--force`、校验不符等） | — |

`verify_dataset.py --write` 只在解码完成且存在可解析的 `quality_report.json` 时写入：先把原报告
备份到 `quality_report.on_device.json`（已存在则不覆盖），新报告带
`generator=cmotb-capture-tools`、`verification_level=decode_verified`、`on_device_report=<原对象>`。
`--write` 写成功不代表交叉校验通过——仍以 `status`/`errors` 为准。

## 已知限制（摘要）

- `mock_rtsp_server.py` 只支持 H.264（**不支持 H.265**）、仅 RTP over TCP interleaved（无 UDP/RTCP/
  多 track）；单遍发完不发 EOS/不关连接，ffmpeg 拉流请用比源更短的 `-t`（如 2s 源 `-t 1.5`）。
- 冻结帧 = 解码后 MD5 相同的连续帧（PTS 严格递增），真实静止场景也会触发 `needs_check`；
  `decode_errors` = ffmpeg `-v error` 的诊断行数，不是完整误码检测。
- validate 不解码视频；verify 不改 CSV/metadata；`export --force` 不清理输出目录中的旧杂项文件。
- 本工具集的 e2e 全部是合成样例；A–J 真机验收结论不由本工具集给出。交付前 lead 在
  realme RMX3560 真机 + 合成 mock 流上录得 `CM_000002` 并跑通 validate/verify，证据在
  `evidence/tests/real-phone/`——这是真机 UI/录制联调，**不是**真实相机/以太网验收。
- 来源不明、不属于本工具集的 `tools/wired-probe/` 与临时 APK 已移到
  `.toolchain/quarantine/`，不在交付目录可执行物中。
