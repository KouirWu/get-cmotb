# RTSP 探针本地自测（合成流，不是摄像头证据）

日期：2026-12-29。测试对象是 `tools/mock_rtsp_server.py` 生成的 **测试专用合成 H.264 流**（`testsrc` 编码，640×360，15 fps，6 s 循环、90 个访问单元）；它**不代表** C6CN 的视频、认证或性能。测试凭据仅存在于已删除的测试临时环境中，本目录 JSON 已确认不含密码。

## 发现并修复的问题

首轮 Digest 测试中 OPTIONS 200、DESCRIBE 200，但 SETUP 返回 401。原因是探针把为 DESCRIBE 生成的 Digest `Authorization` 复用于 SETUP：

1. Digest 的 `uri`/`method` 参与 `HA2`，SETUP 的 URI 是 `trackID=0`，不能复用 DESCRIBE 的 header；
2. `qop=auth` 时每次请求应递增 `nc`；
3. 旧代码未在 401 后采用新挑战并重试。

已修复为：每次请求按当前 method + URI 生成对应 Digest/Basic header、递增 `nc`、遇到新的 `WWW-Authenticate` challenge 仅重试**一次**（不循环、不猜密码）；TEARDOWN 也带对应凭据。真实相机是否接受某种 Digest 变体仍须真机验证。

## 复测结果（最终代码）

命令模板（测试口令只放临时环境变量）：

```powershell
$env:CMOTB_RTSP_PASSWORD = '<mock 测试口令>'
python tests\device\rtsp_probe.py --host 127.0.0.1 --port 18554 --path /h264_stream `
  --user testuser --no-prompt --sample-seconds 1.2 --json-out mock-digest-ok.json
```

每个 case 启动一个独立的 `mock_rtsp_server.py --loop --fps 15 --auth <模式>` 实例，探针收集约 1.2 s 的 interleaved RTP 后发 TEARDOWN。

| 文件 | mock 认证 | 探针输入 | 退出码 | 结果 |
| --- | --- | --- | --- | --- |
| `mock-digest-ok.json` | Digest | 正确测试口令 | 0 | OPTIONS 200、DESCRIBE 200、SETUP 200、PLAY 200、TEARDOWN 200；1.2 s 收到 28 个 RTP 包，0 错误 |
| `mock-basic-ok.json` | Basic | 正确测试口令 | 0 | 同上（28 个 RTP 包） |
| `mock-none-ok.json` | 无 | 无凭据 | 0 | 同上（28 个 RTP 包） |
| `mock-digest-bad.json` | Digest | 错误口令 | 1 | DESCRIBE 401，步骤停在认证失败；未 SETUP/PLAY，无凭据泄露 |

更长的 3.0 s Digest 冒烟（未单独归档 JSON）得到 60 个 RTP 包、40 291 字节、payload type 96、首包 0.0 s、末包 2.937 s、0 错误、TEARDOWN 200。

## 与真实相机的关系

- 本轮另对真实相机做了**未认证**的只读 RTSP 探测（`evidence/network/rtsp_probes.json`）：仅验证 554 可连接、OPTIONS 200、未认证 DESCRIBE 401；因为无设备本地密码，**从未在本项目中对真机跑过带认证的 SETUP/PLAY**（阶段一的带认证取流由 ffmpeg 完成，证据在 `evidence/stage1/`）。
- 合成流自测只证明**探针自身**的握手/凭据/解复用逻辑可用；不证明 C6CN 支持该 Digest 参数组合或 Android 客户端可用。
