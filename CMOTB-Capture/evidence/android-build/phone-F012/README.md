# F012 真机 + mock 流复测与 schema 修复证据（2026-12-30 00:15–00:21，android-dev）

> **边界：realme RMX3560（真我 GT NEO 3，Android 14 / SDK 34，1080×2412 @480dpi = 360×804dp）+ `tools/mock_rtsp_server.py` 合成 H.264 320×180@15 流（主机 `127.0.0.1:55485`，经 `adb reverse`）+ debug-only TEST ONLY 通道。**
> **不是目标手机 + 真实 CS-C6CN-3B2WFR 相机验收；真实以太网绑定 / 真实 401 Digest / H.265 未验证。**

- APK：`F01299235BE1A11BFE88C0E6385769384BB632DFA9C1BDFEEA1A2AF1924D8721`，10,563,414 B，2026-12-30 00:18:35（`schema-fix-build.log`：`BUILD SUCCESSFUL in 38s`，18 suites / 230 tests / 0 fail）。
- 设备：`adb -s I7QCTSTWI7YTRGJF`；`adb install -r` → Success（保留 app data）。
- 数据集：设备 `CM_000002`，拉回 `.toolchain/android-dev/phone-run2/CM_000002`（`video.mp4`/CSV/JSON 共 6 文件；**`raw_stream.h264.tmp` 在 pull 处理时被误删**——成功录像的附加恢复备份，非 schema 必需；校验不受影响，如实记录）。

## 真实校验输出

- `validate-CM_000002.txt`：`validate_dataset.py --strict` → **VALID**（1 valid；0 error(s), 0 warning(s)）。
- `verify-CM_000002.txt`：`verify_dataset.py` → **PASS**：decoded frames=280、duration=18.666667s、avg_fps=15.0、decode_errors=0、frozen_frames=0、pts_gaps=0；container_frames=280、ffprobe_read_frames=280。
- 修复点核对：
  - metadata：`target_category=""`、`scene_type=""`、`lighting_environment=""`、`operator_id=""`（空串，不再是 null）；`initial_modality=null`、`initial_modality_source="unconfirmed"`、`switch_count=2`、`verified_switch_count=0`、`capture_method="MANUAL"`、`data_quality_status="ok"`、`recording_integrity="complete"`。
  - switch_events：`SW_0001` NIR → `video_frame_at_command=100`、`video_relative_command_s=6.666667`（CSV frame 100 同值）；`SW_0002` RGB → frame 141、`9.4`（CSV `9.400000`）；均 `command_timestamp=null`、`response_status=NOT_SENT_UNSUPPORTED`、`verification_status=unverified`。`E_EVENT_COMMAND_FRAME_MISMATCH` 消除。
  - 旧 `CM_000001`（40AE 的 null 标注）在 F012 历史页显示 `complete / ok`（399 帧 / 3 次）→ `coerceInputValues` 兼容读取成功。

## 截图 / UI 树（均为真机 + mock 流，非真实相机）

| 文件 | 内容 |
|---|---|
| `schema-portrait.png` | F012 竖屏刚启动（未连接）：两行状态条完整、RGB/NIR/AUTO 单行 |
| `schema-connected.png` | 点“连接相机”后：预览彩条、320×180、15.0 FPS、161.3 kbps、TEST ONLY（默认网络），下一序列 CM_000002 |
| `schema-recording.png` | 录像中：`REC 00:05 · CM_000002`、停止并保存；之后点 NIR/RGB（未验证请求 2 次 / verified 0） |
| `schema-saved.png` | 保存结果：`CM_000002 · 280 帧 · 18.7s · 录像已保存并正常完成（complete）` |
| `schema-history.png` + `hist1-nodes.txt` | 历史页：CM_000001（旧 null 标注兼容）、CM_000002 两条都列出 |
| `schema-landscape-F012.png` + `land1-nodes.txt` | 旋转横屏（短横屏）：左列两行状态条+预览可见；右列首屏=模态卡+`开始录像 [1829,729][1988,768]` 可见 |
| `ui-fix-*.png` | 上一版 4F0A 的竖屏/横屏布局证据（同一布局；F012 仅再加 `tight` 首屏微调） |
| `schema-fix-build.log` | 本次 `assembleDebug + testDebugUnitTest` 原始 Gradle 输出 |

logcat：无 FATAL EXCEPTION / ConcurrentModificationException。

## 仍未验证（不得由本证据推断）

- 真实 CS-C6CN-3B2WFR：真实以太网 `bindSocket`、401 Digest 往返、1920×1080@15 流、H.265、真实切换通道（仍 `UNAVAILABLE`）。
- 历史页编辑/删除/zip 导出、SAF、恢复 remux、通知/前台服务、常亮等 UI 全流程（仅历史页列表与预览/录像主链路被本次真机点过）。
