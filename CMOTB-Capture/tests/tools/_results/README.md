# tests/tools/_results — 合成样例测试输出（不是真机证据）

这些文件是 `CMOTB-Capture/tests/tools` 数据质量工具测试的**真实原始输出**，用于复核。
全部输入是 `helpers.py` 用 ffmpeg lavfi `testsrc2` 生成的**合成序列**（160x120，H.264/H.265），
**没有任何真机/模拟器采集内容**，也**未写入 `evidence/`**。lead 可自行复制到
`evidence/tests/tools/` 作为测试记录；本目录本身不是证据树的一部分。

## 环境与时间

- 运行时间：2026-12-29 23:40–23:47（Asia/Shanghai，本机时钟）
- OS：Windows；Python 3.9.13（系统 `python`）
- ffmpeg：`E:\RGBT摄像\tools\ffmpeg.exe`（9.0.2）
- ffprobe：`E:\RGBT摄像\vendor\ffmpeg\verified-extracted\ffmpeg-9.0.2-essentials_build\bin\ffprobe.exe`
  （verify 自动探测；环境变量 `FFMPEG`/`FFPROBE` 未设置）
- 依赖：Python 3.9 标准库 + ffmpeg/ffprobe；无 pip 安装、无网络。
- 临时 fixture 在 `%TEMP%\cmotb_e2e_*` / `%TEMP%\cmotb_*`，运行结束时已清理（日志里的
  tmp 路径已不存在）。

## 全量单元测试

```powershell
cd E:\RGBT摄像\CMOTB-Capture
$env:PYTHONIOENCODING = 'utf-8'
python -m unittest discover -s tests/tools -t tests/tools -p "test_*.py" -v *> tests\tools\_results\unittest_all.txt
```

结果（`unittest_all.txt` 末尾）：

```
Ran 71 tests in 29.895s

OK
```

分解：`test_validate` 30 项 + `test_verify` 18 项 + `test_export_index` 10 项 +
`test_mock_rtsp` 13 项 = 71。退出码 0。

备注：`python -m unittest discover -s tests/tools -t .` 会因 `tests/tools` 无 `__init__.py`
报 `Start directory is not importable`；请按上面的 `-t tests/tools` 或用
`python -m unittest tests.tools.test_validate -v` 等逐模块运行。

## 端到端冒烟

```powershell
cd E:\RGBT摄像\CMOTB-Capture
$env:PYTHONIOENCODING = 'utf-8'
python tests\tools\e2e_smoke.py
```

结果：`checks: 16/16 passed`，退出码 0；完整输出见 `e2e_smoke.txt`，verify 的 JSON 见
`e2e_verify_dataset.json`。流程：生成 5 个合成序列（normal / frozen / pts_gap / switch /
h265）→ validate → verify → 对 switch 序列 `--write` → 缺 `video.mp4` 负例 → 伪造
`verified`（无 actual frames）负例 → build_dataset_index `--check` → zip 导出 `--verify`
→ 解压 → validate → verify。

实测（合成）：

| 序列 | 帧数 | 实际 fps | 时长 s | frozen | decode_errors | PTS gap | status |
|---|---|---|---|---|---|---|---|
| CM_000001 normal | 30 | 15.0 | 2.0 | 0 | 0 | 0 | ok |
| CM_000002 frozen | 30 | 15.0 | 2.0 | 3 | 0 | 0 | needs_check |
| CM_000003 pts_gap | 30 | 12.1622 | 2.466667 | 0 | 0 | 1（14→15，533.333 ms） | needs_check |
| CM_000004 switch | 60 | 15.0 | 4.0 | 0 | 0 | 0 | ok |
| CM_000005 h265 (hevc) | 30 | 15.0 | 2.0 | 0 | 0 | 0 | ok |

负例结果：缺 `video.mp4` → validate exit 1（`E_FILE_MISSING`）；verify exit 1、
`status=failed`、`E_VIDEO_MISSING`；伪造 verified 事件 → validate exit 1
（`E_EVENT_VERIFIED_WITHOUT_FRAMES`）。zip：32 entries、`verified.ok=true`、
32 个 sha256 校验、解压后 validate 通过、verify 状态与源一致。

## 文件

| 文件 | 内容 |
|---|---|
| `unittest_all.txt` | `-v` 全量单测输出（71 项，29.895s，OK） |
| `e2e_smoke.txt` | e2e 冒烟完整 stdout（16/16） |
| `e2e_verify_dataset.json` | e2e 中 verify 5 序列的 JSON 结果 |

## 未验证 / 不做声明

- 本工具作者没有真机数据集；未运行 Android 模拟器、未连接 MuMu、未执行 adb、未安装/启动
  APK，**没有**对真实摄像头数据运行 verify/validate。
- 交付前 lead 用 F012 APK 在 realme RMX3560 真机 + 合成 mock 流（`TEST ONLY`）录得
  `CM_000002`，本工具 validate/verify 通过；证据见 `evidence/tests/real-phone/`。这仍是
  真机 UI/录制联调，不是真实相机/以太网验收。来源不明的 `tools/wired-probe/` 等临时
  产物已移到 `.toolchain/quarantine/`，不属于交付。
- mock RTSP 的拉流测试仅用本机回环合成 H.264：ffmpeg 9.0.2（TCP 拉流、解码得到
  h264/160x120/≥8 帧）与自带纯 socket 客户端（逐 NAL 与源比对一致）。mock 只支持
  H.264 + RTP over TCP interleaved。
- Android 12 模拟器 ≠ 真机；A–J 的通过结论不由本目录决定。
