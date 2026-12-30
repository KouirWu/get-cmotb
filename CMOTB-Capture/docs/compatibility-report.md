# 摄像头兼容性报告：EZVIZ CS-C6CN-3B2WFR

**版本**：2026-12-29（Asia/Shanghai）  
**设备**：萤石 EZVIZ CS-C6CN-3B2WFR，实机固件 `V5.2.7 build 200109`，设备类型 `140004`  
**结论等级**：`[实测]` = 本项目真机验证；`[官方资料]` = 厂商/标准文档；`[第三方]` = 公开社区资料；`[未验证]` = 只能列为待测假设。

## 0. 结论摘要

| 问题 | 结论 | 状态 / 证据 |
| --- | --- | --- |
| 不依赖原萤石云账号直连 | **可以**：直连 `169.254.31.179/16`，RTSP 本地 Digest/Basic 认证即可取流；无需 EZVIZ 云登录 | `[实测]`（Windows），Android 真机未测 |
| 获取原始实时视频流 | **可以**：`rtsp://<本地用户名>:<本地密码>@169.254.31.179:554/h264_stream`；1920×1080、H.264、约 15 fps；RTSP over TCP 可解码 | `[实测]`（Windows/ffmpeg/PyAV） |
| 通过合法接口程序化控制 IR-CUT | **当前未实现，也无已验证通道**：ONVIF/ISAPI 无响应；独立 HCNetSDK 登录返回 41；Studio 仅确认 GUI 可切换 | `[实测]` + `[官方资料]`，失败证据见下 |
| 切换期间保持同一录像会话 | **兼容性成立，但仅用 Studio GUI 验证**：83.828 s 同一 RTSP 会话保留日→夜→日全部帧，无重连/解码错误 | `[实测]`，不是程序化、不是 Android |
| 能否移植到 Android | RTSP 客户端、MediaCodec 预览、原始码流直存路线**已在 Android 14 真机 + 合成 mock 流验证（F012，非真实相机/以太网）**；HCNetSDK/ONVIF 控制无可用 PC 路径，**目前没有可移植的已验证控制接口** | 见 §5、§7；真实手机 + 相机以太网未测；mock 联调见测试报告 §1.5 |
| 是否满足科研真 RGB/NIR 自动切换要求 | **目前不满足自动切换验收**：机械 IR-CUT 位移、近红外光谱与补光未独立验证；只有 Studio 人工操作 + 画面彩色/黑白变化证据 | 最终验收未通过，见 [测试报告](real-device-test-report.md) |

> 一句话：**这台相机目前可作为“Windows/Android 直连 RTSP 原始码流源 + Studio 手工日夜切换”的采集对象，但不能宣称支持离线程序化 IR-CUT。** 没有证据时不得用软件灰度或补光灯冒充真实 NIR，也不应把 Studio 的界面成功当成 API 成功。
>
> **2026-12-30 更新**：Android 侧已在 realme RMX3560（Android 14）上以 F012 + 合成 mock RTSP + `TEST ONLY` 完成预览/录制/`validate`+`verify`（见[测试报告](real-device-test-report.md) §1.5）；**真实手机 + 本相机 + USB 以太网组合仍未测试**，因此下面任何“Android 真机未测/未验证”均指该真实组合，A–J 仍未通过。

## 1. 设备身份与网络服务

### 1.1 身份（SADP 实机应答，敏感字段已移除）

来源：[discovery_probes.json](../evidence/network/discovery_probes.json)、[wired 复测](../evidence/network/wired-20261229-232538-497111.json)；阶段一标签见 [phase1-report.md](../evidence/stage1/phase1-report.md)。

- 型号 `CS-C6CN-3B2WFR`；设备类型 `140004`；固件 `V5.2.7 build 200109`；DSP `V7.0 build 190321`。
- 直连无 DHCP 时地址 `169.254.31.179`，掩码 `255.255.0.0`（/16），网关 `0.0.0.0`；SADP 报 `DHCP=true`、`EZVIZCode=true`、`Activated=true`。
- 设备报告 `CommandPort=8000`、`HttpPort=80`；实测 80 端口并不接受连接（见下）。
- 序列号、MAC、mDNS 实例名中的敏感标识已在本项目证据中脱敏；本报告不复述凭据。
- 设备没有可靠时钟：RTSP `Date` 头为 `Thu, Jan 01 1970 05:05:20 GMT`，SADP `BootTime=1970-01-01 00:30:25`。**不得拿设备墙钟当曝光时间**；时间轴应以 RTP 时间戳/手机单调时钟为准。

### 1.2 端口与服务（只读，对本人授权设备）

2026-12-29 本轮全端口 TCP connect 扫描（1–65535、0.45 s 超时）发现 6 个可连接端口；随后对典型端口与新增端口做了受控的只读应用层探测：

| 端口 | 实测 | 解释与限制 | 证据 |
| --- | --- | --- | --- |
| 554 | 可连接；`OPTIONS` 返回 200；未认证 `DESCRIBE` 返回 401，通告 Digest 与 Basic | **RTSP 视频流入口**。只有 `/h264_stream` 经认证实测成功；其他候选路径的 401 不能证明存在 | [rtsp_probes.json](../evidence/network/rtsp_probes.json)、阶段一 |
| 8000 | 可连接；SADP `CommandPort`；HTTP GET、ISAPI deviceInfo、ONVIF GetSystemDateAndTime/GetServices 均被对端 reset（无应答） | 类 HCNetSDK 设备命令端口；匿名 HTTP/ONVIF 不可用；独立 HCNetSDK 登录错误 41（§4.3） | [port8000_probes.json](../evidence/network/port8000_probes.json)、[direct-inquiry.json](../evidence/stage1/results/direct-inquiry.json) |
| 8200 | 可连接；只读 connect/HTTP/RTSP/TLS 探测无有效应答（超时） | 没有证据表明是控制/视频接口；本轮未写入、未认证 | [extra_ports_probes.json](../evidence/network/extra_ports_probes.json) |
| 9010 | 可连接；HTTP/RTSP/TLS 被 reset；无 banner | 第三方在其它 EZVIZ 型号上称其为 direct-local/SDK 端口；**本机未验证其用途** | 同上；[第三方资料](https://github.com/RenierM26/pyEzvizApi/blob/main/docs/lc1c-lan-commands.md) |
| 9020 | 可连接；HTTP/RTSP/TLS 被 reset；无 banner | 用途未验证 | 同上 |
| 50100 | 可连接；无主动 banner；mDNS 将 `HIKVISION&CS-C6CN-3B2WFR&<redacted>&ALARMREPORT._smart._tcp.local` SRV 指向该端口 | 由 mDNS 命名可知为 **ALARMREPORT**（告警上报）通道，不是已证实的 IR-CUT 控制接口 | [mdns_smart_followup.json](../evidence/network/mdns_smart_followup.json) |
| 80、443、8899、2020 | 追加约 2 s 定向探测为 `ConnectionRefusedError`；0.45 s 全扫时显示 timeout | **没有可用的 HTTP/HTTPS 管理页面**；早先“超时”是扫描超时太短的假象，不能据此称端口 open 或 filtered。SADP 报 `HttpPort=80` 不等于该端口当前可用 | [extra_ports_probes.json](../evidence/network/extra_ports_probes.json)、[wired 复测](../evidence/network/wired-20261229-232538-497111.json) |

**扫描限制**：全端口快速扫描中 65529 个端口记为 timeout、0 refused，这不代表网络过滤或端口关闭；低超时无法区分拒绝与丢弃。只有 6 个“可连接”结果是可靠发现。没有进行任何密码猜测、漏洞利用、固件修改或身份修改。

发现协议：

- **SADP**（UDP 37020）：可发现设备及型号/固件/IP/端口。属于 Hikvision 设备发现，可用于自动找 IP，但不是控制通道。
- **mDNS**：只看到 `...ALARMREPORT._smart._tcp.local` → 50100；`_ezviz._tcp.local`、`_easylink._tcp.local` 无应答。
- **SSDP/UPnP**、**WS-Discovery（ONVIF 标准发现）**：无应答（[discovery_probes.json](../evidence/network/discovery_probes.json)）。

## 2. 官方规格与公开资料

完整 73 KB 调研、逐条来源和证据分级见 [research/web-protocol-research.md](research/web-protocol-research.md)（370 行、官方/标准/第三方链接）；以下只列与兼容性判定直接相关的要点。

- **官方参数**：C6CN 为 200 万像素、1/2.7" CMOS、3.6 mm F2.2、ICR 红外滤片式日夜、红外 10 m、双码流、H.264 Main、RJ45 10/100M、DC 5V/1A，协议栏写 **“萤石云私有协议”**。不同 C6CN SKU 的镜头/分辨率/帧率不同，不能互用；本机以实机为准。来源：[萤石商城 9079](https://www.ys7.com/item/9079.html)、[EZVIZ 国际 C6CN](https://www.ezviz.com/product/c6cn/1423)、[参数转载](https://www.afzhan.com/chanpin/12563977.html)。
- **ONVIF 官方 FAQ 清单**（第三方转录列出 30 款，访问日为 2026-12-29）**未包含 CS-C6CN-3B2WFR**，列的是后一代 `CS-C6N-D0-8B4WF` 等；不能把 `C6N-D0` 的能力当成 `C6CN-3B2WFR` 的。[官方 FAQ](https://support.ezviz.com/faq/article/Whether-EZVIZ-devices-support-ONVIF-protocol)、[清单转录](https://cctvplanner.io/rtsp-url/ezviz)。
- **官方成文的日夜切换是 GUI 路径**：萤石 App“局域网设备预览 → 设置 → 前端参数 → 日夜转换”，或 Studio“高级配置 → 前端参数 → 日夜转换”。官方说明：自动档灵敏度 0–7、过滤时间 0–120 s；**10 分钟内切换 >3 次会锁定最后状态 1 小时**。这直接约束验收 G（至少 10 次切换）和自动切换节流。[日夜模式说明](https://service.ezviz.com/mobile/questions/answer?id=617980)、[Studio 高级配置](https://support.ezviz.com/faq/article/How-to-visit-the-Advanced-Settings-of-EZVIZ-Studio)、[LAN Live View](https://support.ezviz.com/faq/article/How-to-use-LAN-Live-View)。
- **官方有程序化日夜云 API，但不能离线用**：`device_ICR_DSS`（mode 0 自动/1 白天/2 夜晚），需要 `accessToken` 访问 `open.ezviz.com`。本项目测试与目标运行条件均不使用云；旧手机号已注销，不把该路径当作本地方案。[查询](https://open.ezviz.com/help/5028)、[设置](https://open.ezviz.com/help/5029)。
- **EZVIZ 官方 SDK**：旧 Android SDK 的 LAN 能力为搜索/激活/登录/预览/PTZ 等，公开 API 包未见图像/IR-CUT 配置方法；发布日志有“内网直连”修复但 FAQ 又称二次开发不支持 LAN，二者矛盾。没有找到可离线调用、公开且适用于 C6CN 的 `SetImagingSettings`/日夜 SDK。[Android API 包](https://icnopen.ezviz.com/doc/zh/android/com/videogo/openapi/package-summary.html)、[OpenSDK FAQ](https://open.sq.ys7.com/help/22)。

## 3. RTSP 兼容性（已通过部分）

- **已证实的入口**：`rtsp://<user>:<password>@169.254.31.179:554/h264_stream`，本地用户名+密码（设备标签验证码/本地密码；不在仓库中保存）。`OPTIONS` 的 `Public` 为 `OPTIONS, DESCRIBE, PLAY, PAUSE, SETUP, TEARDOWN, SET_PARAMETER, GET_PARAMETER`；`DESCRIBE` 未认证为 401，同时通告 `Digest` 与 `Basic`。
- **主码流实测**：1920×1080、H.264、约 14.99–15.3 fps；RTSP over TCP 可连续接收与解码；60 s/150 s/83.8 s 三次实测见 [测试报告](real-device-test-report.md) 与 [阶段一证据](../evidence/stage1/phase1-report.md)。
- **子码流**：官方只说“双码流”，公开资料未找到可确证的子码流路径；本轮**未测试**，不假定 `/h264_stream` 以外路径。Android 设置页提供“主/子码流”选择项时，子码流是否可用需真机另测。
- **25/30 fps**：在 1080p Full Frame、720p Full Frame、1080p 强制 Day 三种配置下均约 14.99 fps；设置菜单未见 25/30 选项。原 `1080p/15 fps/Auto` 已恢复。[fps-investigation.md](../evidence/stage1/fps-investigation.md)。
- **限制**：RTSP 路径与 RTSP-over-TCP 是该型号实机兼容性，不是官方承诺；公开资料没有该固件的 RTSP 文档。Android 端已用合成 mock 流验证自研 RTSP 客户端/录制链路；真实相机的 401 Digest、1920×1080 流与手机以太网是否同效尚未在目标组合验证。

## 4. 日夜切换兼容性：实测、失败证据与未知

### 4.1 已验证：Studio 人工界面可切换，且画面真实变化

- 在萤石工作室 2.25.0.0 的 `CCD → Day Night Switch` 中依次操作 Day → Night → Day，界面回读一致；结束后恢复 Auto 并回读。
- 同一段 RTSP 会话的 83.828 s 录像中，接收帧 622（1 基）首次黑白，1199 恢复彩色；录像完整保留过渡帧，无重连、无解码错误；相邻帧亮度平面完全相同 0 对。
- **仅证明“Studio 界面操作后成像状态改变了”**。没有传感器/滤片位置读数、无受控红外源、未记录机械声、未测红外补光独立状态，且不是程序化调用。不能将这一结果写成“程序化 IR-CUT 验证成功”，也不能作为近红外光谱变化的物理证据。
- 证据：[transition 分析记录](../evidence/stage1/results/transition-20261229-221951-391267/readme.md)、[analysis.json](../evidence/stage1/results/transition-20261229-221951-391267/analysis.json)。

### 4.2 ONVIF Imaging：当前无可用接口

- 标准（[ONVIF Imaging Service Spec](https://onvif.github.io/specs/doc/Imaging.xml)）里 `IrCutFilter ∈ ON/OFF/AUTO`；实现 Imaging 的设备应支持 `GetOptions`，其响应必须列出全部可设参数，**若 `GetOptions` 响应没有 `IrCutFilter` 即不支持通过 ONVIF 设置**。`SetImagingSettings` 返回 200 不等于生效，须读回、同会话画面、IR 灯/光谱与持久性验证。
- 本机：官方清单未列；SSDP/WS-Discovery 没有 ONVIF 发现响应（SADP 只是 Hikvision 设备发现）；8000 上的匿名 `GetServices`、`GetSystemDateAndTime` 被 reset；80/443 不可连接，8899/2020 等候选也没有接口。**结论：当前没有发现可用的 ONVIF Imaging 通道，按“不支持/不可用”进行工程处理；不能声称已支持。** 未进行带认证的 ONVIF 探测，因为没有可用服务端点，也没有构造虚构 SOAP 端点。

### 4.3 HCNetSDK：PC 调用未成功，兼容性仍未证实

- 阶段一报告记录：调用 Studio 随附的 32 位 `HCNetSDK.dll`，两次在 `NET_DVR_Login_V30` 返回错误码 **41**，未进入参数读取/设置。本轮只找到当时脚本源码，没有找到两次调用的原始 stdout，因此这是“既有报告记录”，本轮没有复现。证据：[phase1-report.md](../evidence/stage1/phase1-report.md)、[programmatic-control-feasibility.md](research/programmatic-control-feasibility.md) §3.3。
- 本轮新增的**纯本地**对照实验（`evidence/network/scripts/sdk_probe.cs`，只向 `127.0.0.1:8000` 用故意无效凭据登录，不接触相机；5 种路径/初始化方式）显示 `NET_DVR_Init()` 成功、SDK 版本 `0x00060001`，回环登录错误为 **17** 而不是 41。它只说明该环境下初始化成功，**不能**判定真机 41 的根因，也不能排除设备/账号/协议因素。[sdk_probe_local_result.txt](../evidence/network/sdk_probe_local_result.txt)。
- 错误 41 的官方定义是 `NET_DVR_ALLOC_RESOURCE_ERROR`（“SDK资源分配错误”），**不是**官方的“设备不支持”或“密码错误”错误码。[官方错误码表](https://open.hikvision.com/hardware/definitions/NET_DVR_GetLastError.html)。社区有“同包库不匹配/资源初始化失败”的线索（报 41 时未见登录数据发出），因此不能凭 41 断言 C6CN 不兼容 HCNetSDK。
- 仍是**未验证**：没有成功登录/读 CCD/写日夜的记录。后续若继续，只能使用与 Studio 同版本的 32 位全套库、隔离环境，在明确授权下先做只读 `NET_DVR_GetDVRConfig`/CCD（如 1067），并记录真实失败。
- **Android 版 HCNetSDK**：公开资料有 Android 包（HIKMICRO 下载中心索引有 `HCNetSDKV6.1.9.5_build20220614_android_EN.zip`），第三方集成有 `arm64-v8a` 实例；但官方无公开许可/价目，且**没有官方兼容清单包含 CS-C6CN-3B2WFR**，第三方成功案例是较新的 C8C/TY1 等型号。**不能把 Windows DLL 当作可移植到 Android；当前不集成、不交付无法验证的 SDK 二进制。**
- 第三方 pyEzvizApi 在 LC1C 等新型号验证过 8000 端口的 HikSDK 兼容命令与 1067 CCD 日夜；**C6CN V5.2.7 没有公开实测**。本轮在 8000 上只做了只读、匿名的 HTTP/ISAPI/ONVIF 探测，均被 reset；未做私有 HikSDK 登录/读取，避免在没有明确单测方案与许可时对设备发不确定写命令。是否值得下一步尝试，见 §8 建议。

### 4.4 ISAPI：当前无可用接口

- 本机 8000 端口 `GET /ISAPI/System/deviceInfo` 被 reset；80/443 无 HTTP 服务；未取得任何 ISAPI XML/能力响应。
- 普通海康 DS-2CD 系列的 ISAPI 日夜路径（如 `/ISAPI/Image/channels/1/ircutFilter`，`IrcutFilterType=auto|day|night|schedule`）是**第三方实现互证**，不是本机能力；不能套用到 C6CN。[普通海康规格](https://www.hikvision.com/africa/products/IP-Products/Network-Cameras/value-series/ds-2cd1023g0e-i/)、[Terraform 实现](https://registry.terraform.io/providers/TwelveNights/hikvision/latest/docs/resources/ircut_filter)。
- 本机没有可用于 ISAPI 的 HTTP/HTTPS 端口；**未编写、未运行任何虚构的 C6CN ISAPI 写请求**。

### 4.5 其他端口/反编译调查的边界

- 8200/9010/9020/50100 对未认证 HTTP/RTSP/TLS 无有效响应；除 mDNS 将 50100 标为 ALARMREPORT 外，用途无实证。它们不是已经证实的控制接口。
- Studio 能通过某条本地通道配置，但这条通道未公开；通过抓包/反编译推断字段与 mode 数值不是已证实 API。没有凭推测对设备发送私有写命令。
- **未验证**：机械 IR-CUT 的实际位移、850 nm 补光灯、光谱响应、切换耐久/防抖阈值、失败重试语义、上电后配置是否持久、Studio 的 UI→设备确切命令。

## 5. Android 可行性

- **网络**：目标场景 = 手机 USB-C 转 RJ45 → 摄像头直连。Android 普通 APP **不能**可靠设置以太网静态 IP；`EthernetManager` 是 `@SystemApi`，非 root 通用办法不存在。由用户在系统以太网设置里配静态地址（例如先用 `169.254.31.180/16`，须真机验证）或使用带 DHCP 的小路由器。APP 负责识别 `TRANSPORT_ETHERNET`、申请该 `Network`、把 socket 绑定到该网络，并显示“已连接/未连接”的真实状态。详见 [networking-guide.md](networking-guide.md)。
- **取流**：本工程用自研 RTSP-over-TCP 客户端（Digest/Basic、SDP、H.264/H.265 RTP 解包）→ MediaCodec 预览 + MediaMuxer 原始码流直通录制，避免二次编码、避免软件模拟模态；另有 Media3 的公开能力作为设计依据。**已在 Android 14 真机 + 合成 mock 流验证（F012）；真实相机 + 手机以太网组合尚未验证**。
- **控制**：当前没有任何已验证可用的程序化 IR-CUT 接口，因此 APP 的 RGB/NIR/AUTO 仅记录为 `NOT_SENT_UNSUPPORTED`，不会伪造成功、不会停止录像；自动切换计划在控制不可用时禁止假执行。统一 `CameraController` 接口为将来接入 ONVIF Imaging / ISAPI 等驱动留出扩展点，见 [adaptation-guide.md](adaptation-guide.md)。
- **真机前置条件**：目标手机型号/Android 版本、USB OTG 与网卡芯片驱动、系统以太网静态 IP 能力、本人设备的本地 RTSP 凭据。以上都未由本会话验证。

## 6. 兼容性判定（按能力）

| 能力 | 判定 |
| --- | --- |
| 有线直连 / 本地认证 / RTSP 主码流 1080p H.264 ~15 fps | **兼容**（Windows 实测） |
| 离线、不依赖旧云账号取流 | **兼容**（本地凭据实测） |
| 同会话连续录像保留日→夜→日过渡帧 | **兼容**（Studio 人工触发实测） |
| 25 fps / 30 fps | **不可用/未观察到**；实机 15 fps 档位 |
| 子码流 | **未验证** |
| ONVIF Imaging IrCutFilter | **当前不可用/无证据** |
| ISAPI 日夜 | **当前不可用/无证据** |
| HCNetSDK（Windows） | **未验证**：独立调用 41，不能判定设备不支持 |
| HCNetSDK Android（arm64-v8a） | **未验证**；有公开 Android 包线索，但无 C6CN 兼容/许可证据；不集成 |
| 离线程序化强制真实 RGB/NIR | **未实现**；没有已验证通道 |
| EZVIZ 云 API `device_ICR_DSS` | 官方存在，但需云/账号，**不属于离线方案** |
| Android 真机端到端 | **未验收**（无目标手机） |

## 7. 替代设备建议（仅文档调研，均未实机验证）

如果“必须离线程序化强制 IR-CUT + 保持原始码流”，当前 C6CN 的证据不足以支撑；建议按以下顺序评估换机，并在购买/换机前按 `GetOptions → Set → 读回 → 连续录像 → IR 灯/光谱/耐久` 验收：

1. **TP-Link VIGI C440I**（首选候选；PoE/12V 有线、IR Cut Filter、官方 VIGI OpenAPI `setDayNightMode`/`getDayNightMode`，`mode∈auto|day|night`，HTTPS 20443 两步 SHA-256 认证 + stok；RTSP Digest、RTP over TCP；需固件 ≥ V1.20 2.2.0 Build 250926 且核对支持清单）。[产品页](https://www.vigi.com/en/business-networking/vigi-network-camera/vigi-c440i/)、[OpenAPI FAQ](https://www.vigi.com/us/support/faq/5198/)、[OpenAPI 文档 V1.3](https://static.tp-link.com/upload/manual/2026/202607/20260715/VIGI%20IPC%20Open%20API%20DocumentV1.3.pdf)。
2. **Hikvision DS-2CD1023G0E-I / DS-2CD1323G0E-I**（官方列 IR cut filter、Day/Night Switch、ONVIF、ISAPI；ISAPI `ircutFilter` 有第三方实现互证，写需“远程参数设置”权限）。[官方规格](https://www.hikvision.com/africa/products/IP-Products/Network-Cameras/value-series/ds-2cd1023g0e-i/)。
3. Dahua IPC-HFW1230S1-A-S5（官方 ONVIF Profile S / CGI；`DayNightColor` 枚举社区冲突，必须实测）；Reolink 优先级较低（无官方强制 IR-CUT API）。

**重要**：`setDayNightMode("night")` 是否同时驱动机械 IR-CUT 与 IR LED、是否真正改变光谱响应，仍需实机物理验证；文档只证明存在公开接口，不证明满足本项目“真实 NIR”验收。价格、HK 授权等未核实，不在此作承诺。

## 8. 下一步建议（需用户决定/配合）

1. **接受人工切换**：保留当前设备，用 Studio GUI 做真实日夜切换，APP 作为离线 RTSP 采集/日志工具。需在真机上跑 A–J，且人工切换受“10 分钟 >3 次锁 1 小时”约束；不能宣称全自动。
2. **继续低成本技术验证（仅只读、需授权）**：尝试用与 Studio 同包 32 位库隔离复测登录，并用抓包/Studio 日志确认实际本地通道；若能登录，先只读 CCD 记录，再评估写入。若 8000 端口不响应 HikSDK，则此路线可判定失败。本次没有做这些写测试。
3. **换机**：按 §7 优先验证 VIGI C440I 或海康 DS-2CD 系列；把机械 IR-CUT/IR 灯/光谱验收作为采购硬门槛。
4. **Android 真机验证**：手机已确认为 realme RMX3560 / Android 14；仍需 USB‑C 转 RJ45 网卡与系统静态 IP 能力。接入后按 [测试报告](real-device-test-report.md) A–J 执行；当前真机仅完成 mock 联调（§1.5），不是相机验收。

## 9. 证据索引

- 网络只读探测：`evidence/network/`（[全端口扫描](../evidence/network/tcp_full_scan.json)、[RTSP](../evidence/network/rtsp_probes.json)、[8000](../evidence/network/port8000_probes.json)、[8200/9010/9020/50100](../evidence/network/extra_ports_probes.json)、[SADP/mDNS/SSDP/WS-Discovery](../evidence/network/discovery_probes.json)、[mDNS follow-up](../evidence/network/mdns_smart_followup.json)）
- 阶段一真机证据：`evidence/stage1/`（报告、FPS、RTSP 预览、150 s 录像、Studio 切换与过渡帧、SDK 只读记录）
- 协议/控制可行性详细报告：`docs/research/programmatic-control-feasibility.md`
- 公开资料调研（370 行，全部来源）：`docs/research/web-protocol-research.md`
- 真机测试与 A–J 验收：`docs/real-device-test-report.md`
- 数据规范：`docs/data-format.md`；Android 实现：`docs/android-implementation-notes.md`；工具：`docs/quality-tools.md`；网络：`docs/networking-guide.md`；适配：`docs/adaptation-guide.md`
