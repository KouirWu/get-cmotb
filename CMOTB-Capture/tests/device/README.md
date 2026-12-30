# `tests/device/rtsp_probe.py` —— 只读 RTSP 诊断探针

适用：Windows 电脑（仅标准库 Python 3.9+）或任何可运行 Python 的测试机；用于在不使用 ffmpeg 的情况下验证局域网 RTSP 的连通/认证/码流基本状态。对本人拥有且授权的设备使用。

## 边界

- `--sample-seconds 0`：只发送 `OPTIONS`、`DESCRIBE`（未认证或认证），**不** SETUP/PLAY，不读视频。
- `--sample-seconds >0`（上限 10 s）：发送 `SETUP`、`PLAY`，接收 interleaved RTP（RTSP over TCP），然后 `TEARDOWN`。只读视频，不做任何 `SET_PARAMETER`、PTZ、配置写入或重连循环。
- 不进行密码猜测/暴力破解，不修改设备；默认交互式提示隐藏输入密码；可用 `CMOTB_RTSP_PASSWORD` 或 `--password-env` 从环境变量读。密码、Authorization、带 userinfo 的 URL 不写入 stdout/JSON。
- 认证支持 Digest（MD5，`qop=auth` 或旧无 qop）与 Basic。每请求按 method + URI 重新计算 Digest，递增 `nc`；遇到 401 新挑战只重试一次。真实设备是否接受某个 Digest 变体，需以真机测试为准。

## 命令

```powershell
# 1. 未认证只读（不会发 SETUP/PLAY；对相机预期为 401 challenge）
python tests\device\rtsp_probe.py --host 169.254.31.179 --port 554 --path /h264_stream --no-prompt --sample-seconds 0

# 2. 带本地认证读 3 秒原始码流（交互式隐藏输入密码）
python tests\device\rtsp_probe.py --host 169.254.31.179 --port 554 --path /h264_stream --user <本地用户名> --sample-seconds 3 --json-out evidence\rtsp-authenticated-check.json

# 3. 密码从临时环境变量读取（避免交互；不要把真实密码写入脚本/仓库/命令历史）
$env:CMOTB_RTSP_PASSWORD = Read-Host -AsSecureString | ConvertFrom-SecureString -AsPlainText
python tests\device\rtsp_probe.py --host <IP> --user <user> --sample-seconds 3
Remove-Item Env:\CMOTB_RTSP_PASSWORD
```

退出码：`0` 成功；`1` 失败（如 401/超时/连接失败；stderr/stdout 为脱敏 JSON）。输出字段包括各 RTSP 状态码、challenge 方案、RTP 包数/字节数、payload type、首末包相对时间、解析错误、TEARDOWN 状态等。

## 本仓库已有验证

- **真实 C6CN 未认证只读**：`evidence/rtsp-probe-unauthenticated-20261229.json`（OPTIONS 200、DESCRIBE 401）。
- **真实 C6CN 带认证取流**：阶段一用 ffmpeg 完成；本项目未对真机运行带认证的探针 SETUP/PLAY（无密码进入本轮会话）。
- **合成 H.264 mock 端到端**：见 [evidence/tests/rtsp-probe/README.md](../../evidence/tests/rtsp-probe/README.md)。首轮发现并修复“复用 DESCRIBE 的 Digest 到 SETUP 导致 401”；修复后 Digest/Basic/无认证均成功，错误口令停在 401，不泄露凭据。**合成流只证明探针自身逻辑，不是相机兼容性证据。**

## 与 Android 的关系

Android 的 `RtspClient`/`RtspAuth.kt` 实现同样的“每请求独立 Digest、递增 nc”规则；这里的 mock 矩阵只能证明测试源与 Windows 探针，Android 真机认证/取流仍未验收。
