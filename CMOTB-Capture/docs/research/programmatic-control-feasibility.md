# CS-C6CN-3B2WFR 程序化 RGB/NIR（IR-CUT）切换可行性：协议与设备取证报告

- 调查人：protocol-investigator（task-2）；日期：2026-12-29 23:10–23:30（Asia/Shanghai）
- 设备：EZVIZ CS-C6CN-3B2WFR，固件 `V5.2.7build 200109`，有线直连地址 `169.254.31.179/16`
- 本轮 PC 地址：`169.254.31.178/16`（由 lead 会话临时添加）+ 原 `192.168.1.100/24`
- 范围：**只读、未认证**。没有输入/猜测任何密码，没有调用激活、密码重置、配置写入、PTZ 或流控制命令；没有修改相机设置。新增的确定性证据均在 [`evidence/network/`](../../evidence/network/README.md)。

标签约定：`[已实测]`＝本轮亲自发出的只读探测或本地实验；`[已实测·既有]`＝此前阶段已有记录、本轮未复跑；`[静态证据]`＝本轮/既有文件、二进制、日志、文档内容；`[假设]`＝推断或尚无证据的路线；`[需用户许可]`＝尚未做、必须另行获得用户明确授权。

## 0. 结论速览

1. `[已实测]` 本轮无认证探测**没有找到任何可确认的程序化日夜控制通道**。全端口 TCP 仅见 6 个监听端口：`554、8000、8200、9010、9020、50100`；`80/443` 逐连均为 `ConnectionRefused`。554 只给未认证 RTSP 服务（DESCRIBE 对 8 个候选路径全部 401）；8000 上标准 HTTP/ISAPI/ONVIF 请求均被 TCP RST，且无 banner；其余 4 个私有端口只表现为「连接被接受、无标准应用层响应」。
2. `[静态证据]` **最可信但仍未验证的候选通道**是 Studio 内部的 32 位 HCNetSDK → 8000 → `NET_DVR_GetDVRConfig(1067)` / `NET_DVR_SetDVRConfig(1068)`。依据：`ShowRemConfig.dll`（Studio 的高级配置/日夜 UI）导入 `NET_DVR_Login_V30 / NET_DVR_GetDVRConfig / NET_DVR_SetDVRConfig`，并有大量日夜 UI 符号；`CHCNetSDK.reference.txt` 定义 `NET_DVR_GET_CCDPARAMCFG = 1067`、`NET_DVR_SET_CCDPARAMCFG = 1068` 及 `NET_DVR_DAYNIGHT` 结构。**但本轮未发过 1067/1068 请求，也没有凭据或抓包证明 Studio 走哪条网络命令。**
3. `[已实测·既有]` Studio 2.25.0.0 的 GUI 确能读/写并回读日夜模式，真机也出现了黑白↔彩色切换；这证明**设备可切、Studio 能控**，不等于存在可编程接口。`[静态证据]` Studio 没有 Android/ARM 库；它的独立 HCNetSDK 调用曾两次在登录阶段报 41，41 的官方定义仅为「SDK 资源分配错误」，**根因未查明，不能解释为「设备不支持 HCNetSDK」或「密码错误」**。
4. **Android 结论**：`[已实测]` RTSP 收流本身可移植；`[假设]` **主动 IR-CUT 目前没有可交付的 Android 方案**。公开存在 HCNetSDK Android 版（arm64-v8a 有第三方集成实例），但 Studio 未携带，许可与 C6CN 兼容性未证实；在 PC 上连 1067 读取都没打通前，不应把它列为可行方案。无新证据前，Android 端应按 [`data-format.md`](../data-format.md#3-switch_eventsjson) 把用户请求记为 `NOT_SENT_UNSUPPORTED`，不得伪造「已发送/已切换」。
5. **最小下一步**：`[需用户许可]` 需要 (a) 相机本地凭据，仅通过本机安全提示输入、不落盘不外传；(b) 允许一次带认证的**只读** 1067 尝试；(c) 若读成功，再另行批准**一次**写测试（夜间/白天→读回→同会话 RTSP 验证→恢复 Auto）；(d) 允许在 PC 上抓 Studio 点击日夜时的包（或提供等价的配对抓包）。没有 (a)(b) 时，41 与候选通道都只能停在「未验证」。

## 1. 证据边界、网络状态与清理

- `[已实测]` 本轮开始时有线网卡只有 `192.168.1.100/24`，无法直连相机；本会话普通权限执行 `New-NetIPAddress` 被「拒绝访问」，且子会话不能提升权限、未绕过。之后由 **lead 的 root 会话**添加 `169.254.31.178/16`。本报告所有探测都在该临时地址有效期间进行。
- `[已实测]` 添加后的状态见 [`network-active.json`](../../evidence/network/network-active.json)：接口「以太网」同时有 `192.168.1.100/24` 与 `169.254.31.178/16`（Preferred）；此前基线见 [`network-before.json`](../../evidence/network/network-before.json)。ARP 邻居可达（`Test-Connection` 对 ICMP 为 false，但 TCP 554/8000 可连，二者不矛盾）。
- **到报告交付时，临时地址仍挂着**；`[需用户许可]`/由 lead 在本子任务返回后执行 `Remove-NetIPAddress` 并复核网络还原。本子任务没有执行删除，因为该地址由 lead 创建、且不得与 lead 并发的清理操作抢跑。
- `[已实测]` 全程使用的探测：TCP connect、RTSP `OPTIONS`/`DESCRIBE`（无 Authorization）、8000 上只读 HTTP GET / ISAPI deviceInfo / ONVIF `GetSystemDateAndTime`、`GetServices`；8200/9010/9020/50100 上 connect、HTTP GET、RTSP OPTIONS、TLS ClientHello；SADP XML inquiry、SSDP M-SEARCH、mDNS PTR/SRV/TXT/A、WS-Discovery Probe。**没有发送任何写方法、登录头、凭据、激活、重置、SET_PARAMETER、PLAY、SETUP 或 PTZ 请求。**
- 本轮**没有**抓包（pcap）、没有重放 Studio GUI、没有测试相机在断网/离线状态下的 Studio 行为。
- 数据脱敏：证据 JSON 中设备序列号、相机 MAC、RTSP 鉴权 challenge 的 realm/nonce、mDNS 实例里的短序列号 token、本机网卡 MAC 均已去除或替换为 `<redacted>`；原始挑战与序列号不在文件里。已执行 JSON 解析与泄漏检索：序列号、设备 MAC 与短序列号 token 均无命中。证据索引： [`evidence/network/README.md`](../../evidence/network/README.md)。

## 2. 网络与端口实测

### 2.1 全端口 TCP 扫描

`[已实测]` 命令：`python evidence/network/scripts/tcp_scan.py`（脚本内固定目标 `169.254.31.179`）。结果：[`tcp_full_scan.json`](../../evidence/network/tcp_full_scan.json)。

| 项目 | 结果 |
| --- | --- |
| 端口范围 | 1–65535（含两端），TCP connect-only，不发应用层字节 |
| 参数 | 256 并发，单端口超时 0.45 s |
| 用时 | 117.28 s（23:21:07–23:23:05 UTC+8） |
| 计数 | open=6，refused=0，timeout=65529，other=0 |
| 开放端口 | 554（0 ms）、8000（16）、8200（16）、9010（15）、9020（16）、50100（0） |

**限制（必须一起引用）**：0.45 s 超时、256 并发下，`timeout` 不等于端口关闭；`refused` 计数为 0 说明大多数端口既不接受也不回 RST（典型过滤/无监听+丢包）。因此只能确认「**扫到 6 个接受 TCP 连接的端口**」，不能形式上证明其余 65529 个端口永远无服务。正因如此，对最关键的 `80/443` 做了顺序直连复核：**[已实测]** 两者均 `ConnectionRefusedError(10061)`（`extra_ports_probes.json`）；同目录 [`wired-20261229-232538-497111.json`](../../evidence/network/wired-20261229-232538-497111.json) 也记录 80/443/8899/2020 refused、554 未认证 DESCRIBE 401，与本轮独立结果一致。后文以「拒绝」为 80/443 的最终判断。扫描期间/之后的 RTSP、8000 等探测仍正常响应，没有观察到设备异常。

### 2.2 各端口结论（`[已实测]`，未认证）

| 端口 | 本轮只读探测 | 结果 | 能说明什么 / 不能说明什么 |
| --- | --- | --- | --- |
| **554** | RTSP OPTIONS `/`、`/h264_stream`；DESCRIBE 8 个路径 | OPTIONS→`200 OK`，`Public: OPTIONS, DESCRIBE, PLAY, PAUSE, SETUP, TEARDOWN, SET_PARAMETER, GET_PARAMETER`；DESCRIBE 全部 `401 Unauthorized`，同时给 Digest 与 Basic 两个 `WWW-Authenticate`；无匿名 SDP | 仅确认 RTSP 服务及鉴权存在，**没有未认证取流或控制证据**；`SET_PARAMETER` 在 Public 列表里≠未认证可调用。未发送 PLAY/SETUP/SET_PARAMETER。`Date` 为 1970 年，设备时钟未校，仅记录。详见 [`rtsp_probes.json`](../../evidence/network/rtsp_probes.json) |
| **8000** | 先只连接读 2.5 s；再发 `GET /`、`GET /ISAPI/System/deviceInfo`、ONVIF `GetSystemDateAndTime`、`GetServices`（SOAP POST `/onvif/device_service`） | 只读连接 2.5 s **0 字节**；四种应用层探针均为 **0 字节后 `ConnectionResetError`**（约 0.5 s）；无 HTTP、无 ONVIF、无 ISAPI 响应 | 排除「8000 上标准 HTTP/ISAPI/ONVIF 未认证访问」；**不能**因此断言私有协议不支持。SADP 报 `CommandPort=8000`，而 Studio 的 SDK 插件也指向它是第一候选。详见 [`port8000_probes.json`](../../evidence/network/port8000_probes.json) |
| **8200** | connect+读 1 s；HTTP GET、RTSP OPTIONS、TLS ClientHello | 连接被接受，但 1 s 无 banner；HTTP/RTSP 探针后仍 0 字节、连接保持到超时（无 RST）；TLS 握手超时 | 是某种接受连接但不回 HTTP/RTSP/TLS 的应用；协议未识别、未验证。外部资料把 8200 归为海康私有/远程访问，[假设] 不适用于 C6CN |
| **9010、9020** | 同上 | 连接被接受、无 banner；发 HTTP/RTSP/TLS 后约 0.36–0.38 s 被对端 RST（0 字节） | 私有二进制服务；无协议证据、未验证。外部第三方 Hik‑Connect 对讲项目称 9010/9020 为 CPD7（INIT/INVITE/PLAY）；**该资料针对对讲机，不能外推到 C6CN**，仅作线索 |
| **50100** | 同上 | 同 9010/9020（连接被接受、无 banner、HTTP/RTSP/TLS 被 RST） | mDNS 已把 `_smart._tcp.local` 的 SRV 指到 50100，服务名为 `ALARMREPORT`（见 2.4）→ 最可能是报警上报通道，**无任何日夜控制证据**。未尝试私有握手 |
| **80、443** | 顺序直连（3 s 超时） | 均 `ConnectionRefusedError(10061)`（积极拒绝） | 实际未监听/关闭；SADP 的 `HttpPort=80` 字段≠80 在监听。同目录 wired JSON 记录 8899/2020 也 refused |
| 其余 | 全端口 connect | 未接受连接 | 仅能说「本轮未扫到开放」；高并发超时的限制见 2.1 |

补充：`[已实测·既有]` 更早的 `direct-inquiry.json` 在未显式绑定源地址时把 80/443/8899/2020 记为超时；本轮绑定 `169.254.31.178` 后直连，80/443 明确 refused。应以本轮结果为准。

### 2.3 TCP 之外的服务发现（UDP，`[已实测]`）

结果文件：[`discovery_probes.json`](../../evidence/network/discovery_probes.json)、[`mdns_smart_followup.json`](../../evidence/network/mdns_smart_followup.json)。

| 协议 | 发送 | 回复 | 读出 |
| --- | --- | --- | --- |
| SADP（XML inquiry，UDP 37020） | 组播 `239.255.255.250:37020`、广播 `169.254.31.255:37020`、单播 `.179:37020` | **1** 条，来自 `169.254.31.179:37020`，948 B | 型号 `CS-C6CN-3B2WFR`、`DeviceType=140004`、`CommandPort=8000`、`HttpPort=80`、`SoftwareVersion=V5.2.7build 200109`、`DSPVersion=V7.0 build 190321`、`IPv4Address=169.254.31.179`、`Mask=255.255.0.0`、`Gateway=0.0.0.0`、`DHCP=true`、`Activated=true`、`AnalogChannelNum=0`、`DigitalChannelNum=1`、`EZVIZCode=true`、`ResetAbility=false`、`PasswordResetAbility=true`。序列号、MAC 已脱敏（原始字段长度 37/17） |
| SSDP / UPnP M‑SEARCH（UDP 1900） | 组播+单播 | **0** | 未发现 UPnP 描述入口；单次探测，不能证明设备永远不响应 |
| mDNS（UDP 5353，QU 位单播，临时端口） | `_services._dns-sd._udp.local`、`_rtsp._tcp.local`、`_onvif._tcp.local`、`_http._tcp.local` PTR | 1 条 72 B，来自 `.179:5353`：`_services._dns-sd._udp.local PTR _smart._tcp.local` | 唯一被宣布的服务是 `_smart`；没有 RTSP/ONVIF/HTTP 的 DNS‑SD 声明。限制：QU 单播、临时端口，纯组播应答可能收不到；未做主动组播监听 |
| mDNS 跟进 `_smart._tcp.local` | PTR→SRV/TXT/A；另查 `_ezviz._tcp.local`、`_easylink._tcp.local` | PTR 实例 `HIKVISION&CS-C6CN-3B2WFR&<redacted>&ALARMREPORT._smart._tcp.local`；SRV **port 50100**、target `(none).local`、优先级/权重 0、TTL 10；TXT 为空串；A 无应答；ezviz/easylink 无应答 | 50100 对应 `ALARMREPORT` 的 EZVIZ smart 服务（短序列号 token 已脱敏）；**不是日夜控制服务** |
| WS‑Discovery（UDP 3702） | 组播+单播 SOAP Probe（NetworkVideoTransmitter） | **0** | 未发现 WS‑Discovery/ONVIF 发现入口；单次探测 |

> 方法上的缺口：mDNS/SSDP/WS‑D 各只发了一轮，没有监听组播应答、没有重试；只能写成「本轮未观察到」，不能写成「协议不存在」。SADP 只做 inquiry，**没有**发 activation、reset、password reset、set 等任何命令。

## 3. Studio、HCNetSDK 与错误 41

### 3.1 安装与架构（`[静态证据]`）

- `EZVIZ-CMOTB-Capture\results\sdk\Studio`：EZVIZ Studio `2.25.0.0`（`2.25.0.3055502`，Build `2026/12/24`）；`HCNetSDK.dll` 文件/产品版本 `6.1.9.47`，FileDescription `build 20221111`，PE32 x86；`HCCore.dll` 同版本；`ShowRemConfig.dll` `3.3.17.51`（2015），PE32 x86，23,777,392 B。`HCNetSDKCom` 组件也都是 x86。
- 本轮直接复核 Studio 下 231 个 `.exe/.dll` 的 PE Machine：**158 个 x86（0x14C）+ 73 个 x64（0x8664），0 个 ARM/ARM64**。x64 主要来自 CEF 与 `EzvizPlayctrlProcess\win64`；Studio 的 SDK/配置插件栈为 x86。另在 `EZVIZ-CMOTB-Capture` 目录树检索未发现 `.so/.aar/.apk/.jar`。→ **不能从 Studio 安装包「移植」Android 库**。
- `sdk-source-comparison.zip`（`EZVIZ-CMOTB-Capture\results\sdk\`，1,348,044 B）**不是合法 zip**：有本地文件头，但无中央目录/EOCD，在第 24 个条目 `Hikvision-Set-main/bin/HCNetSDK.dll` 中部截断；23 个可解条目中含 `CHCNetSDK.cs`（与 `CHCNetSDK.reference.txt` 相同）、README、Form1.cs、HCCore.dll。它是第三方 Windows .NET「Hikvision‑Set」仓库的快照（README 称基于 SDK 6.1.6.3），**不是官方 SDK 源码、不是 Android 库、不是 SDK 对比结论**。其完整 DLL 无法从该 zip 恢复。

### 3.2 Studio 的日夜 GUI 实际走什么（静态证据 + 限定）

- `[静态证据]` `ShowRemConfig.dll`（位于 `Studio\RemConfig\`，即「高级配置」模块）导出 38 个符号，含 `NET_DVR_ShowRemConfigWnd`、`NET_DVR_SetRemConfigNode`、`NET_DVR_ShowArrayCfgWnd`、`_AB_REM_ShowSerialConfig`、`_AB_REM_GetLastErrorInfo` 等；导入 `hpr`/Qt/`qwt`/`HCNetSDK.dll`/`SerialSDK`/`PlayCtrl`。`HCNetSDK.dll` 导入表见 [`showremconfig_hcnetsdk_imports.txt`](../../evidence/network/static/showremconfig_hcnetsdk_imports.txt)：**有** `NET_DVR_Login_V30`、`NET_DVR_GetDVRConfig`、`NET_DVR_SetDVRConfig`、`NET_DVR_GetLastError`；**没有** `NET_DVR_Init`、`NET_DVR_Cleanup`、`NET_DVR_SetSDKInitCfg`。→ 合理推断：SDK 初始化和登录会话由宿主 Studio 建立，`ShowRemConfig` 只调用读取/设置配置 API `[假设]`。
- `[静态证据]` 同一 DLL 的字符串含 `DayNightFilterType`、`DayNightFilterLevel`、`DayNightFilterTime`、`switchDayNightSet`、`supportCCDFunc`、`1OnSwitchDayNightSet(int)`、`1OnSwitchDayNight_Video`、`m_pBtnApplyDayNight`、`m_pPageDayNight`、`NET_DVR_GetDVRConfig failed! Errorcode is %d`、`NET_DVR_SetDVRConfig failed! Errorcode is %d` 等。Studio 的设备能力缓存 `Abilities\<序列号>\IPCFrontParameter.xml` 中有 `DayNightFilter`、`DayNightFilterType Range 0,1,2,3 Default 2`、`SwitchSchedule`；`TreeView.XML` 有 `CCD` → `Day Night Filter` 节点。以上证明**日夜配置 UI 与 SDK 配置读写 API 的代码路径存在**；缓存 XML 只是能力/界面模板，**不能证明当前生效值，也不是网络抓包**。
- `[已实测]` 本轮检查时没有 Studio/EZVIZ 进程在运行，也未发现 Studio 的本地监听端口。`Studio\log\PLUG.log`（53 KB，解码 379 行）含 IP 的 55 行**全部**是约每 60 秒一次的 SADP `DeviceChangeCallBack`（status 1/2），不含 `8200/9010/9020/50100/connect/login/_smart/ALARMREPORT`；`default.log` 只有插件加载/路径行。`PLUG.log` 引用的 `C:\Users\<用户>\Shipin7Config\localconfigV17.xml` 已不存在。→ 日志**没有**告诉我们 Studio 读/写日夜时发往哪个端口，也没有证据证明它脱网可用。
- `[已实测·既有]` Studio GUI 的 `CCD → Day Night Switch`（Day / Night / Auto / Schedule）在真机成功读取并设置；同一段 RTSP 会话中切 Night 后第 622 帧转黑白（标记后约 1.915 s），切 Day 后第 1199 帧恢复彩色（标记后约 21.104 s），无重连/解码错误，Auto 已恢复。详见归档的 [`phase1-report.md`](../../evidence/stage1/phase1-report.md) 与 [`transition readme`](../../evidence/stage1/results/transition-20261229-221951-391267/readme.md)。
- **对「Studio 能否离线本地控制」的回答**：现有记录只证明「在局域网+安装 Studio 的 PC 上，GUI 可读写日夜」；`[假设]` 可能不依赖公网，但**没有做断网测试**，不能声称「完全离线可用」。也**没有发现**本地 HTTP/SDK 服务或可脚本化 API；`ShowRemConfig.dll` 的 `NET_DVR_ShowRemConfigWnd` 等是进程内 Qt 窗口入口，不是稳定的外部接口。`EzvizStudio.exe` 还被看到导入 `EzvizCfgManager`（含 `ConfigMgr_GetDevicePassWord` 等）、`LocalDB`、`NetworkApi`、`WININET`、`libcurl` 等，主程序不是纯 HCNetSDK 示例。**「本地 GUI 可操作」≠「有可调用的本地 API」**。

### 3.3 错误 41：目前能确认到哪一步

`[静态证据]` `CHCNetSDK.reference.txt:267`：`NET_DVR_ALLOC_RESOURCE_ERROR = 41`（GBK 原文为「资源分配错误」）；官方错误码表与 `NET_DVR_Login_V30` 的「可能返回错误值」只给这一含义，**没有**把它归类为「不支持该设备」「用户名/密码错误」。社区常见解释是 SDK 组件/库版本不匹配、初始化失败或运行环境冲突（详见 [`web-protocol-research.md`](web-protocol-research.md) §3.1 及所引来源）；这些是第三方经验，不是官方诊断。

`[已实测·既有]` 两次独立调用 SDK 的结果只在归档的 [`phase1-report.md`](../../evidence/stage1/phase1-report.md) 中记录为「登录阶段返回 41」，两次均未进入读取/设置。现行文件能核对的是调用方式：

| 文件 | 调用特征 | 本轮能核对的事实 |
| --- | --- | --- |
| [`sdk_read_daynight.ps1`](../../evidence/stage1/sdk_read_daynight.ps1) | 32 位 PowerShell P/Invoke；L52 仅 `SetDllDirectory($studioDirectory)`，**没有** `NET_DVR_SetSDKInitCfg`；L53–54 从控制台读 user/password；L60 `NET_DVR_Login_V30('169.254.31.179', 8000, ...)`；L63 打印 `login_failed` + `GetLastError`；拿到 session 后才 L46 调 `NET_DVR_GetDVRConfig(1067, ...)` | 源码与「第一次只设 DLL 目录，尚未按文档设置组件路径」一致 |
| [`ReadLocalDayNight.cs`](../../evidence/stage1/sdk-source/ReadLocalDayNight.cs)（原 exe 未复制；此为本轮归档的源码，SHA-256 `BE5ADBBF…F0FDAF9C2`） | L32–43 `PrepareSdk()`：在 `NET_DVR_Init` 前 `NET_DVR_SetSDKInitCfg(2, p)`，传入 384 B（`sPath=".\"` + 128 B 保留）；L63 `NET_DVR_Login_V30("169.254.31.179", 8000, ...)`；L66 打印 `login_error=`；L72 才读 1067 | 第二次确实尝试了官方 `NET_DVR_SetSDKInitCfg`（`NET_SDK_INIT_CFG_SDK_PATH`）；但**没有保存 stdout/日志**，无法核对 `component_path=`、`init_error=` 或 41 的原始打印 |

- `[已实测]` 本轮在工作区、PowerShell 历史与常见输出位置未找到这两次调用保存的 stdout/日志；`local-verification.log` 只是本地 mock。**「两次 41」目前是既有报告记录，非本轮可独立复现的原始输出**。另外，第二次的 `sPath=".\"` 是相对路径，未看到该 exe 启动时的 CWD；若 CWD 不是 Studio 目录，相对路径仍可能定位不到 `HCNetSDKCom`（`[假设]`）。
- `[已实测]` 本轮新做的**纯本地对照**（`evidence/network/scripts/sdk_probe.cs`，32 位 exe；只登录 `127.0.0.1:8000`，用故意无效的凭据，不接触相机）：从 Studio 目录运行 5 种模式（`none`、`path_studio`、`path_com`、`cwd_studio`、`cwd_studio_path2`），结果见 [`sdk_probe_local_result.txt`](../../evidence/network/sdk_probe_local_result.txt)：`NET_DVR_Init()` 全部返回 True（init_err=0）；`NET_DVR_GetSDKVersion()`=393217（`0x00060001`）；`NET_DVR_SetSDKInitCfg` 被调用时返回 True（err=0）；但 `NET_DVR_Login_V30("127.0.0.1", 8000, ...)` 均为 `-1`，最后错误 **17**（不是 41）。→ 该实验只说明：**这 5 种路径设置下初始化都正常；本地回环登录被参数/地址校验挡在 17，未复现 41，不能用来判定真机 41 的根因**（也可能与 127.0.0.1 特殊处理、P/Invoke 结构细节有关）。
- 综合：`[假设]` 41 更像是**客户端 SDK 的组件/运行环境问题**（首脚本未设组件路径；第二脚本的路径解析和完整 `HCNetSDKCom` 加载未证实），但**没有证据排除**设备/协议/账号因素。**不把 41 当作「C6CN 不支持 HCNetSDK」的证据，也不据此断言密码错误。** 要在不写相机的前提下缩小范围，需要：保留完整 stdout；用正确 CWD/绝对 ASCII 路径 + 全套 Studio 库重试登录；抓取登录时 8000 的包（看是否发出认证包）；这些都属于后续验证，本轮未完成。

### 3.4 公开 SDK 的日夜字段（`[静态证据]`）

`CHCNetSDK.reference.txt`（与 `sdk-source-comparison.zip` 内 `CHCNetSDK.cs` 哈希相同）给出：

- L8963 `struct NET_DVR_DAYNIGHT`；L8965 `byDayNightFilterType`：「日夜切换：0-白天，1-夜晚，2-自动，3-定时，4-报警输入触发」；同结构还有 `bySwitchScheduleEnabled`、`byBeginTime`/`byEndTime`、`byDayToNightFilterLevel`/`byNightToDayFilterLevel`（0–7）、`byDayNightFilterTime`（60 秒）、`byBeginTimeMin/Sec`、`byEndTimeMin/Sec`、`byAlarmTrigState`。
- L9039 `struct NET_DVR_CAMERAPARAMCFG`，L9048 `NET_DVR_DAYNIGHT struDayNight`；L9143 `NET_DVR_CAMERAPARAMCFG_EX`，L9152 同样含 `struDayNight`。
- L14920 `NET_DVR_GET_CCDPARAMCFG = 1067`（IPC 获取 CCD 参数配置）；L14921 `NET_DVR_SET_CCDPARAMCFG = 1068`（IPC 设置 CCD 参数配置）；L14375 `NET_DVR_GetDVRConfig(...)`、L14378 `NET_DVR_SetDVRConfig(...)`。
- `[假设]` 因此，若 Studio 的「Day Night Switch」保存按钮最终落到 `NET_DVR_SetDVRConfig(1068, NET_DVR_CAMERAPARAMCFG)`，它很可能就是本项目要的程序化接口；**但「SDK 头文件有定义」≠「C6CN 接受/返回成功」**，必须用已认证读取确认。**本轮未向相机发送任何 1067/1068，也未声称它可用。**

## 4. Android 可行性判断

- `[已实测·既有]` RTSP 主码流 `rtsp://169.254.31.179:554/h264_stream` 可被 PC 解码（1920×1080 H.264，约 15 fps）；`[已实测]` RTSP OPTIONS/DESCRIBE 表明 554 上有标准 RTSP 与 Digest/Basic 鉴权。→ **Android 取流路线（Media3/ExoPlayer 等）与现有 PC 证据不冲突，是独立的可行部分**；本轮未在 Android 上实测 USB 以太网/Media3（见 [`web-protocol-research.md`](web-protocol-research.md) §6）。
- `[已实测]` Studio 中没有 Android/ARM 库（见 3.1），`sdk-source-comparison.zip` 也只是截断的第三方 Windows .NET 源码 → **无法直接移植 Studio 的 GUI/配置实现**。
- `[静态证据 + 假设]` 海康公开提供 HCNetSDK Android 版：HIKMICRO/Hikvision 下载索引出现 `HCNetSDKV6.1.9.5_build20220614_android_EN.zip`；第三方示例包含 `HCNetSDK.jar` + `arm64-v8a`/`armeabi-v7a` 的 `libhcnetsdk.so` 等（[`web-protocol-research.md`](web-protocol-research.md) §3.2 有来源）。但**这不是 Studio 自带**，也没有找到 HCNetSDK 官方支持列表包含 CS-C6CN-3B2WFR，亦无 C6CN 的成功登录记录；海康/萤石的 SDK 许可、绑定与商业使用条件没有公开明示（第三方说法不可作为依据）。
  - 若（且仅若）PC 端用 Studio 全套 x86 库能登录并读到 1067，Android 才可以进入「申请/获取 Android HCNetSDK → 同账号登录 → 读/写 1067/1068 → 实拍验证」的可行性验证；仍需逐项确认许可、ABI、权限与真机兼容性。当前**没有任何一环被验证**。
- `[假设]` 其他「社区逆向」路线（pyEzvizApi、第三方 CPD7、直接重放 Studio 私有不公开协议等）没有 C6CN 证据，且涉及逆向/认证/维护风险，不建议作为立项依赖。
- **结论（当前证据）**：不能宣称 Android 已具备或即将具备程序化主动 IR‑CUT。可交付的只有 RTSP 查看/录像与「手动/自动模式记录」；主动切换需先过 PC 侧验证门槛。若用户不接受先验证，优先选择有**官方公开日夜 API** 的替代设备（[`web-protocol-research.md`](web-protocol-research.md) §5：首选 TP‑Link VIGI C440I + VIGI OpenAPI `setDayNightMode/getDayNightMode`；次选 Hikvision DS‑2CD1023G0E‑I 的 ISAPI `ircutFilter`；Dahua CGI 需先解决枚举/schema 不明）。这些均未在本项目真机验收，购买前须按该文 §5.4 验收「命令→读回→实际画面/IR 灯→重启保持」。

## 5. 已排除 / 未验证 / 未做的分界

| 项目 | 状态 | 依据 |
| --- | --- | --- |
| 80/443 上的 HTTP/ISAPI/ONVIF | **已实测排除**（端口积极拒绝） | 2.1；`extra_ports_probes.json`；`wired-…json` |
| 8000 上未认证的标准 HTTP/ISAPI/ONVIF | **已实测无响应**（RST），按标准协议排除；不能排除私有协议 | 2.2；`port8000_probes.json` |
| 未认证 RTSP 取流/控制 | **已实测排除**（8 路径 DESCRIBE 全 401） | 2.2；`rtsp_probes.json` |
| SSDP/UPnP、WS‑Discovery、mDNS 宣布的 RTSP/ONVIF/HTTP | **本轮未发现**（单轮探测；非绝对排除） | 2.3；`discovery_probes.json`、`mdns_smart_followup.json` |
| 50100 的 `_smart` / ALARMREPORT | 已定位为报警服务；**无控制证据** | 2.3；`mdns_smart_followup.json` |
| HCNetSDK → 8000 → 1067/1068 | **未验证（最强候选）**；无凭据、无抓包、无认证请求 | 3.2–3.4；`showremconfig_hcnetsdk_imports.txt` |
| 8200 / 9010 / 9020 私有协议 | **未验证**；只有端口开放与协议指纹 | 2.2；`extra_ports_probes.json` |
| 已认证 RTSP、ONVIF 其他端口（如 2020）、云端/开放平台 | **未做/未验证**（无凭据；本轮不碰云） | — |
| Studio 是否可断网/离线控制 | **未验证**（无断网测试，日志无线索） | 3.2；`PLUG.log` |
| 41 的根因 | **未验证**；官方仅「SDK资源分配错误」，本地对照未复现 | 3.3；`sdk_probe_local_result.txt` |
| 任何写测试（设置日夜、改参数、重启、恢复） | **未做；[需用户许可]** | 本轮无写请求 |
| Android 上的主动切换 | **未验证，现行证据下不可行** | 4 |

## 6. 下一步最小验证（均未执行，需用户许可与凭据）

排序按「最小代价、先读后写」：

1. **`[需用户许可]` 提供本地相机凭据并做只读登录/读取**：用户在**本机**通过安全提示输入（不写入命令历史、不贴到聊天/文件、不记录到报告）；优先在 Studio 目录用 32 位进程运行现有 `ReadLocalDayNight.exe`（或等价审计脚本），捕获完整 stdout。成功判据：`NET_DVR_Login_V30` 返回有效 session，`GetDVRConfig(1067)` 返回 `error=0`，`layout/received` 合理、`mode ∈ {0..5}`。若登录仍 41：先保留错误/日志并在**不改相机**的前提下做客户端侧排查（绝对 ASCII 路径 + 完整 `HCNetSDKCom`、正确 CWD、避免其它 SDK 冲突、查看登录时是否有 8000 出网），或者跳到第 3 步抓包；**不要**用猜密码/暴力尝试。
2. **`[需用户许可]` 一次可控写测试（仅在第 1 步成功且用户另行明确批准后）**：先保存 Auto 基线；在同一 RTSP 会话中读 1067 确认；只写一次 Night（或 Day）；读回并检查 8000 返回；观察 RTSP 画面/IR 灯是否变化；再恢复原 Auto 并读回。记录任何失败，失败即停。**这是一次真实设备写入，本轮明确没有做，不能把「用户授权只读」当成写授权。**
3. **`[需用户许可]` PC 抓包 / 网络旁证**：Studio GUI 点击日夜时在 PC 上抓 8000（及可能的其它端口）的包，确认「Studio 是否直连相机 8000」「是否 1067/1068」「鉴权与消息格式」。需要用户同意安装/使用抓包工具或在管理层启动一次 Windows `netsh trace`（需管理员）；pcap 可能含有认证摘要/凭据派生值，**不得直接提交仓库**，只保留脱敏后的结论。抓包也能反过来验证 Studio 的 GUI 操作是否经过 8000，而不只是猜测。
4. **`[需用户许可]` Android 侧**：若第 1–2 步走通，再获取官方 Android HCNetSDK（确认许可、包内 ABI、最小权限）并在目标 Android 设备上重做「登录→只读 1067→（如允许）写 1068→实拍验证/恢复」；同时复测 USB 以太网静态地址与 Media3 RTSP。若第 1 步都登录不了，不建议继续 Android 投入。
5. **`[需用户许可]` 无写授权的备选**：继续只用 Studio GUI 操作（人工确认切换时刻，Android 端只记录手动/未发送）；或者更换/增购有明确官方局域网日夜 API 的相机（见 §4 末与 web-research §5），按验收清单逐项实测后替换。换机属于产品/采购决策，需用户确认。

### 尚未完成项（如实记录）

- 没有抓包；没有做任何设备写测试；没有做已认证读取；没有验证 8000 私有 SDK 协议；没有识别 8200/9010/9020 协议；只对 554/8000 做了未认证应用层探测。
- 没有重跑 Studio GUI；没有做断网测试；没有保存早先两次 41 的原始 stdout（只有既有报告与脚本源码）。
- Android 侧没有安装/下载 SDK、没有实机 USB 以太网或 RTSP 测试。
- 本轮在 23:30 左右收尾；lead 将移除临时 IP 并复核网络。

## 7. 主要证据文件

全部在 [`CMOTB-Capture/evidence/network/`](../../evidence/network/README.md)，含 SHA‑256 索引与复现说明：

- [`tcp_full_scan.json`](../../evidence/network/tcp_full_scan.json) — 全端口 connect 结果（6 端口）
- [`rtsp_probes.json`](../../evidence/network/rtsp_probes.json) — OPTIONS、8 个 DESCRIBE 401 与脱敏 headers
- [`port8000_probes.json`](../../evidence/network/port8000_probes.json) — 8000 五种未认证探测
- [`extra_ports_probes.json`](../../evidence/network/extra_ports_probes.json) — 8200/9010/9020/50100、80/443 复核
- [`discovery_probes.json`](../../evidence/network/discovery_probes.json)、[`mdns_smart_followup.json`](../../evidence/network/mdns_smart_followup.json) — SADP/SSDP/mDNS/WS-D、`_smart`→50100
- [`network-before.json`](../../evidence/network/network-before.json)、[`network-active.json`](../../evidence/network/network-active.json) — 探测前后本机地址
- [`sdk_probe_local_result.txt`](../../evidence/network/sdk_probe_local_result.txt) — 纯本地 HCNetSDK 初始化/回环登录对照
- [`showremconfig_hcnetsdk_imports.txt`](../../evidence/network/static/showremconfig_hcnetsdk_imports.txt) — ShowRemConfig 的 HCNetSDK 导入/缺失项
- `evidence/network/scripts/` — 本轮探测/PE 解析/本地 SDK 探针脚本；`evidence/network/README.md` — 目录、命令与脱敏说明
