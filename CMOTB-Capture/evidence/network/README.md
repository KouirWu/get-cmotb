# 只读网络与 SDK 取证证据索引（2026-12-29）

本目录是 [`docs/research/programmatic-control-feasibility.md`](../../docs/research/programmatic-control-feasibility.md) 的原始/派生证据。全部访问针对授权设备 `169.254.31.179`，源地址为本机临时添加的 `169.254.31.178/16`；PC 同时保留原 `192.168.1.100/24`。

## 只读边界

- 只做了：TCP connect；未认证 RTSP `OPTIONS`/`DESCRIBE`；8000 上未认证 HTTP GET / ISAPI deviceInfo / ONVIF `GetSystemDateAndTime`、`GetServices`；8200/9010/9020/50100 上 connect、HTTP GET、RTSP OPTIONS、TLS ClientHello；SADP inquiry、SSDP M-SEARCH、mDNS PTR/SRV/TXT/A、WS-Discovery Probe。
- **没有**发送：任何凭据或登录头、密码猜测、激活/重置、配置写、`SET_PARAMETER`、`PLAY`/`SETUP`、PTZ、云请求或任何设备设置修改。没有进行抓包。没有在 Android 上做任何操作。
- 所有探测在 2026-12-29 23:11–23:28（Asia/Shanghai）。`network-active.json` 拍摄于 23:27:21；当时临时 IP 仍存在。lead 于 23:31 执行 `Remove-NetIPAddress -IPAddress 169.254.31.178 -InterfaceIndex 8 -Confirm:$false` 并复核，23:33:34 的 `network-after.json` 显示只剩原 `192.168.1.100/24`。
- 运行环境：Windows 10/11 PowerShell；系统 Python 3.9.13（仅标准库）；32 位 .NET Framework `csc` 编译 `sdk_probe.exe`。无 nmap/nc/scapy 依赖。

## 脱敏与限制

- 设备序列号、相机 MAC 在 `discovery_probes.json` 中以 `<redacted len=NN>` 占位；RTSP challenge 的 `realm`/`nonce` 以 `<redacted>` 占位（`auth_schemes` 仅保留 `Digest`/`Basic` 名称）；mDNS `_smart` 实例里的短序列号 token 以 `<redacted>` 占位；`network-before.json` 中本机网卡 MAC 也已去除。
- 当前目录做过的检索：`CS-C6CN-3B2WFR` 开头序列号、该设备短 token、相机 MAC 均无命中；全部 `.json` 可解析。
- `mdns_smart_followup.json` 初版曾把短 token 写进 stdout 与 JSON；已修正 `mdns_followup.py` 的脱敏（令牌级 + 实例名正则）并**重跑覆盖**。当前文件为修复后的版本。原始临时 stdout 未保存，重跑后的结果中没有该 token。
- **不能**从脱敏文件恢复序列号/MAC/鉴权挑战；完整原始包未留存（只保存了发送/接收的文本或 hex 摘要）。
- 全端口扫描的 0.45 s 超时/256 并发会使部分未开放端口落入 `timeout`；详见报告 §2.1。`80/443` 的「拒绝」结论来自顺序直连复测，不依赖扫描的 timeout。
- mDNS 使用 QU 位单播、临时端口；SSDP/WS-D 只发一轮；「0 回复」仅表示本轮未观察到。

## 文件清单与 SHA-256

| 文件 | 内容 | SHA-256 |
| --- | --- | --- |
| `tcp_full_scan.json` | 1–65535 TCP connect 扫描；6 开放端口 | `df0a666d1d3a06ff4b59ef9ff47436c074ddb7f8ed8601a42775eaafa5364f97` |
| `rtsp_probes.json` | 554 上 2 次 OPTIONS、8 个路径 DESCRIBE；401 原始（已脱敏） | `c167a4cea53bcdb0f3b439698d23593db9a39befa741ad0d94611370bf6ccaa2` |
| `port8000_probes.json` | 8000 上 connect/read、HTTP、ISAPI、ONVIF 共 5 个探针 | `60c8ad5c27c4771b864f3ae0e34ebc24acfa02c008c06a4eaeb019c1698d2eb5` |
| `extra_ports_probes.json` | 8200/9010/9020/50100 四类探针 + 80/443 顺序直连 | `9e368fbf9083cc67d3c6e048103cf63b96de08204bbb2bfdc479e47f3ae897a3` |
| `discovery_probes.json` | SADP 应答、SSDP、mDNS 首轮、WS-Discovery | `247250aadae62c969f746c61fb3f25d10785c23f203b414bc8fbe9ccd34a3fc3` |
| `mdns_smart_followup.json` | `_smart` PTR→SRV(50100)→TXT/A；另查 ezviz/easylink | `b5e547d2a4388b134e357032374e7c4fa3ce39da1197e7e5ee2031f18ed03086` |
| `network-before.json` | 添加临时 IP 前的本机地址/网卡快照（本机 MAC 已脱敏） | `f775a30d29098d88b97786323999a393d118a54204d6091f0800edd41e088ca0` |
| `network-active.json` | 探测期间本机地址与路由（2026-12-29T23:27:21+08:00） | `d245acb2641846c048b5c5351ca75df95ee164b762cb309c779a1b2f516e1c7a` |
| `network-after.json` | 移除临时 IP 后快照（2026-12-29T23:33:34+08:00）；仅余原 `192.168.1.100/24` | `188cbcbadd186c8f70d4d915afee6cd19ada242580fc47bd7136b222f8b9c768` |
| `sdk_probe_local_result.txt` | 纯本地 HCNetSDK 初始化/回环登录对照（不接触相机） | `76a1d061f1ce78999a12ec85ab441fffdacf30c6847e0fde166443ff0426bbb4` |
| `wired-20261229-232538-497111.json` | 同目录独立有线复测（非本轮 5 个主脚本产物）：80/443/8899/2020 refused、554 DESCRIBE 401 | `71986828a855e1b46f2f62336c801571a77dd7704fa514253e29a1a5a5c8ca74` |
| `static/showremconfig_hcnetsdk_imports.txt` | `ShowRemConfig.dll` 导入表核对（有 Login/Get/SetDVRConfig；无 Init/Cleanup/SetSDKInitCfg） | — |
| `scripts/*` | 可复跑脚本；`sdk_probe.exe` 为本轮编译产物 | — |

`wired-…json` 写入时间为 23:25:38，非本报告所列脚本的输出；其 554 401 / 80,443,8899,2020 refused 与本轮独立复测一致，仅作旁证。

## 复跑方式（仅在同一授权网络下；当前临时 IP 已由 lead 移除，须先重新授权加 IP）

在仓库根目录或任意目录执行（脚本使用 `__file__` 定位输出）：

```powershell
python CMOTB-Capture\evidence\network\scripts\tcp_scan.py         # -> tcp_full_scan.json（约 117 s）
python CMOTB-Capture\evidence\network\scripts\service_probe.py    # -> rtsp_probes.json + port8000_probes.json
python CMOTB-Capture\evidence\network\scripts\discovery_probe.py  # -> discovery_probes.json
python CMOTB-Capture\evidence\network\scripts\mdns_followup.py    # -> mdns_smart_followup.json（依赖 discovery_probe 模块）
python CMOTB-Capture\evidence\network\scripts\extra_ports_probe.py # -> extra_ports_probes.json
```

本地 SDK 对照（不接触相机；从 Studio 目录运行，参数：mode、Studio 路径、日志目录）：

```powershell
$studio = 'E:\RGBT摄像\EZVIZ-CMOTB-Capture\results\sdk\Studio'
$probe  = 'E:\RGBT摄像\CMOTB-Capture\evidence\network\scripts\sdk_probe.exe'
Push-Location $studio
foreach ($m in 'none','path_studio','path_com','cwd_studio','cwd_studio_path2') {
  & $probe $m $studio 'E:\RGBT摄像\CMOTB-Capture\evidence\network\sdkprobe_logs'
}
Pop-Location
```

- `sdk_probe.exe` 由同目录 `sdk_probe.cs` 以 32 位 `csc /platform:x86` 编译；登录目标固定为 `127.0.0.1:8000`，凭据是故意无效的占位字符串；`SetLogToFile` 返回 False，未生成日志。
- 重跑会覆盖对应 JSON；如要保留原证据，请先复制整个目录。
- 看门狗/临时 IP：`Get-NetIPAddress -InterfaceAlias '以太网' -AddressFamily IPv4`。证据采集结束后已执行 `Remove-NetIPAddress` 并复核（见 `network-after.json`）；要复跑，需先重新获得许可并添加临时地址。

## 关键结果速查

- 开放 TCP 端口（6）：`554, 8000, 8200, 9010, 9020, 50100`；`80,443` 顺序直连 refused。
- RTSP：OPTIONS 200（`Public: OPTIONS, DESCRIBE, PLAY, PAUSE, SETUP, TEARDOWN, SET_PARAMETER, GET_PARAMETER`）；8 路径 DESCRIBE 全 401，Digest+Basic。
- 8000：无 banner；HTTP GET / ISAPI deviceInfo / ONVIF GetSystemDateAndTime / GetServices 均 0 B + `ConnectionResetError`。
- 50100：来自 mDNS `_smart._tcp.local` 的 `ALARMREPORT` SRV。
- SADP：`CommandPort=8000`、`HttpPort=80`（但 80 实测 refused）、固件 `V5.2.7build 200109`。
- 本地 SDK：`init_result=True`（5 种路径模式）；`login_localhost_err=17`（非 41），不能复现或解释真机 41。
