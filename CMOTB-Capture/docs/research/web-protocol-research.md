# CMOTB Capture：协议、SDK 与替代设备调研

- **任务**：CS-C6CN-3B2WFR 的官方规格、EZVIZ 局域网控制通道与公开 SDK、HCNetSDK 错误 41 与 Android 版、ONVIF Imaging IrCutFilter、可替代设备、Android 有线直连事实。
- **撰写**：web-research（Agent Teams 子代理），只做 Web/文档调研，不接触相机与凭据，不写程序。
- **访问日期**：**2026-12-29（Asia/Shanghai）**。本文所有 URL 均于该日访问/检索；若为搜索索引摘要而非页面正文，会注明“搜索快照”。部分官方页因导航过长或为 SPA，正文抓取不完整，相应结论按证据强弱降级标注。
- **证据分级**：
  - `[已证实文档]`：官方页面、官方规范/标准或官方域名的搜索索引；若来自第三方会注明“第三方”。
  - `[推测]`：由已证实事实推断，未直接获证。
  - `[未验证]`：只有线索、说法或待测项，尚无可靠公开来源/实机验证。
- **实机背景（引自 [阶段一报告（证据归档）](../../evidence/stage1/phase1-report.md) 与 [stage1 证据说明](../../evidence/stage1/README.md)，未重新验证）**：CS-C6CN-3B2WFR，固件 V5.2.7 build 200109；直连 169.254.31.179/16；TCP 554 的 `/h264_stream` 可解码 1080p H.264 @ ~15 fps（Digest+Basic）；8000 开放；80/443/8899 超时/拒绝；8000 上发 ONVIF/ISAPI 请求被 reset；萤石工作室 2.25.0.0 自带 32 位 HCNetSDK 的 `NET_DVR_Login_V30` 返回 41；工作室 CCD → Day Night Switch 的 Day/Night/Auto/Schedule 可在同一 RTSP 会话中真实切换并有录像。

---

## 0. 结论速览

1. **本机没有查到任何官方公开的程序化日夜切换接口。** 官方参数表把 C6CN 的“支持协议/接口协议”写作“萤石云私有协议”；官方 ONVIF 兼容清单（第三方转录的 30 款）未列 CS-C6CN-3B2WFR，列的是后一代 CS-C6N-D0-8B4WF 等。官方成文的日夜切换只有两条人工路径：萤石 App 的“局域网设备预览”和萤石工作室的“高级配置 → 前端参数 → 日夜转换”。[已证实文档]（官方）[日夜模式说明](https://service.ezviz.com/mobile/questions/answer?id=617980) · [ONVIF 清单（第三方转录）](https://cctvplanner.io/rtsp-url/ezviz)
2. **官方的“程序化日夜切换”API 在云端，不在局域网：** EZVIZ Open Platform 的 `device_ICR_DSS`（GET/PUT `https://open.ezviz.com/api/v3/keyValue/{deviceSerial}/{channelNo}/op`，mode 0 自动 / 1 强制白天 / 2 强制晚上），需要 `accessToken`，不能离线用。[已证实文档]（官方，2025-12-31 发布）[查询](https://open.ezviz.com/help/5028) · [设置](https://open.ezviz.com/help/5029)
3. **工作室“前端参数”背后的本地通道没有官方公开协议。** 第三方反向工程库 pyEzvizApi 在 LC1C 等新型号上确认：8000 端口是 HCNetSDK/设备网络 SDK 兼容的命令通道（不是 HTTP/ISAPI），可用 `NET_DVR_GetDVRConfig` 的 1067 CCD 记录读写日夜；另有 9010 端口为 EZVIZ direct-local SDK。**但没有 C6CN/V5.2.7 的验证记录**，不能直接套用。[已证实文档]（第三方）[pyEzvizApi LC1C 命令](https://github.com/RenierM26/pyEzvizApi/blob/main/docs/lc1c-lan-commands.md) · [图像控制契约](https://github.com/RenierM26/pyEzvizApi/blob/main/docs/image-controls.md)
4. **EZVIZ 官方 SDK 有局域网能力，但没有公开的“局域网日夜参数设置”API。** 旧 Android/iOS 的 `EZHCNetDeviceSDK` 有 LAN 搜索、激活、登录、预览、PTZ、AP 配网；当前 EZOpenSDK 发布日志出现“内网直连”相关修复/开关；但官方 FAQ 又说“二次开发不支持局域网操作”。两套公开说法互相矛盾；能确认的 LAN 能力只有搜索/登录/预览/回放/PTZ 一类，未见图像/日夜配置。[已证实文档]（官方）[Android API 包](https://icnopen.ezviz.com/doc/zh/android/com/videogo/openapi/package-summary.html) · [发布日志](https://icnopen.ezviz.com/help/33) · [FAQ](https://open.sq.ys7.com/help/22)
5. **HCNetSDK 错误 41 的官方定义只有“SDK资源分配错误”**（`NET_DVR_ALLOC_RESOURCE_ERROR = 41`）。官方登录接口页把它列为“可能返回的错误值”，没有给出“不支持此设备/密码错误”的归类，也没有公开排查专页。社区线索指向 SDK 自带库不匹配、本地资源初始化失败（报错时 Wireshark 未见发出登录数据）。**不能仅凭 41 断言 C6CN 不支持 HCNetSDK。**[已证实文档]（官方）[错误码表](https://open.hikvision.com/hardware/definitions/NET_DVR_GetLastError.html) · [NET_DVR_Login_V30](https://open.hikvision.com/hardware/definitions/NET_DVR_Login_V30.html) · [第三方线索](https://ipcamtalk.com/threads/hcnet-developers-out-there-im-trying-to-remotely-config-my-camera-but.60079/)
6. **HCNetSDK 存在 Android 版（含 arm64-v8a 集成实例）**：海康旗下 HIKMICRO 官方下载中心可检索到 `HCNetSDKV6.1.9.5_build20220614_android_EN.zip`；第三方集成文章使用 `HCNetSDK.jar` + `libs/arm64-v8a`、`armeabi-v7a`。但**未找到官方公开的授权价目/流程页**（二手说法：测试可申请临时授权，正式需购买并绑定设备序列号）；也**未找到任何官方兼容清单把 CS-C6CN-3B2WFR 列入**。第三方有成功用 HCNetSDK 登录新款 EZVIZ C8C、TY1 并 PTZ 的案例，但那是新机型，不能外推到 C6CN。[已证实文档]（官方搜索索引）[HIKMICRO 下载中心](https://www.hikmicrotech.com/en_us/support/download-center/tool/) · [第三方集成示例](https://blog.csdn.net/man2017/article/details/141566396) · [C8C/TY1 实测](https://github.com/mabbas007/ezviz-ptz)
7. **ONVIF Imaging 的 `IrCutFilter` 是标准字段（ON/OFF/AUTO）。** `GetOptions` 必须返回全部可设参数——响应里没有 `IrCutFilter` 就不支持；`SetImagingSettings` 返回成功只代表协议接受，必须再做“读回 + 帧画面 + IR 灯 + 持久性”验证。已知有相机 API 返回 OK 但 IR LED 不响应（HAL 故障）的反例。[已证实文档]（标准）[ONVIF Imaging Service Spec](https://onvif.github.io/specs/doc/Imaging.xml) · [反例](https://ipcamtalk.com/threads/taylor-v-22-killed-ir-leds-api-returns-ok-leds-stay-dead-103-days-zero-fix.85135/)
8. **替代设备（文档层面，未实机验证）**：首选 **TP-Link VIGI C440I**（PoE/12V 有线，IR Cut Filter，4MP，固件 2.2.0/250926 起支持官方 **VIGI OpenAPI**；HTTPS 20443，`setDayNightMode` 的 mode 为 auto/day/night，另有 RTSP+Digest）；其次 **Hikvision DS-2CD1023G0E-I**（官方列 IR cut filter、Day/Night Switch Day/Night/Auto/Schedule、ONVIF+ISAPI；ISAPI `ircutFilter` 端点由第三方实现互证）；**Dahua** 可作为第三候选（官方列 Auto ICR、ONVIF Profile S、CGI；`DayNightColor` 数值各社区文档冲突）。**Reolink** 的 PoE 机型有自动 IR-cut 和 RTSP，但程序化强制 IR-cut 缺少官方依据，优先度低。[已证实文档]（官方规格/接口）[VIGI C440I](https://www.vigi.com/en/business-networking/vigi-network-camera/vigi-c440i/) · [VIGI OpenAPI FAQ](https://www.vigi.com/us/support/faq/5198/) · [DS-2CD1023G0E-I](https://www.hikvision.com/africa/products/IP-Products/Network-Cameras/value-series/ds-2cd1023g0e-i/)
9. **Android 有线直连可行，但 IP 配置不能由普通 App 代劳。** RTSP 用 Media3 ExoPlayer，`setForceUseRtpTcp(true)` 强制 RTP/TCP，支持 Basic 与 Digest 认证；手机同时有蜂窝/Wi-Fi 时，需把 RTSP/控制 socket 绑定到以太网 `Network`（`requestNetwork(TRANSPORT_ETHERNET)` + `bindSocket`/`bindProcessToNetwork`）。`EthernetManager` 是 `@SystemApi`，普通 App 不能设静态 IP，需在系统以太网设置里手动配置。直连相机（169.254.31.179/16）时把手机以太网设为 `169.254.31.180/16`（掩码 255.255.0.0，网关/DNS 可空）是 [推测]，需真机确认；若系统不接受 link-local 静态地址，用带 DHCP 的小路由器最稳。[已证实文档]（官方/标准）[Media3 RTSP](https://developer.android.com/media/media3/exoplayer/rtsp) · [VIGI 手机直连 FAQ](https://www.vigi.com/en/support/faq/4694/) · [RFC 3927](https://datatracker.ietf.org/doc/html/rfc3927)
10. **手机号注销前的最佳合法顺序**：先“改绑手机号/邮箱”（需要旧号码能收验证码），或先解绑/移除全部设备再注销账号（官方要求：删号前所有设备必须移除）。注销后云功能与云 API 都失效；局域网预览按官方说明可凭“设备验证码（默认用户名 admin）”在同一局域网使用，走的是本地验证码，**注销后是否仍可用没有官方明确说明**，须实测。[已证实文档]（官方）[删除账号](https://support.ezviz.com/faq/article/How-to-delete-my-EZVIZ-account-permanently) · [改绑](https://support.ezviz.com/faq/article/How-can-I-change-mobile-number-or-email-address-in-EZVIZ-account) · [LAN Live View](https://support.ezviz.com/faq/article/How-to-use-LAN-Live-View)

**对当前项目的直接含义**：如果要求“不换机 + 离线 + 程序化”，公开资料里没有现成路径。可做的下一步是：(a) 只读验证 C6CN 的 8000 是否实现了 pyEzvizApi 所用的 HikSDK 命令（若实现，可能能读写 CCD 日夜；未知）；(b) 用与 Studio 同套的 32 位库/环境复测 HCNetSDK 登录，看 41 是否可消除；(c) 接受人工 GUI（Studio）；(d) 换到公开 API 更确定的机型（VIGI C440I / Hikvision DS-2CD 系列）。详见 §8、§9。

---

## 1. Q1：CS-C6CN-3B2WFR 的官方规格、固件与官方公开说明

### 1.1 官方规格（存在多个 C6CN 硬件版本，勿混用）

C6CN 系列有多个型号：本站实机 **CS-C6CN-3B2WFR**（中文商城条目，1/2.7" CMOS、3.6mm@F2.2），另有 CS-C6CN-A0-3H2WFR（1/3" CMOS、4mm F1.6、25 ips、340°）与 CS-CV246-A0-1C2WFR（1/2.9" CMOS、4mm F2.2、最高 15 fps）等。不同页面/版本会写 1/2.7" 或 1/2.9"、3.6 mm 或 4 mm、H.264 或 H.265，**不能把其他 SKU 的参数当本机规格**。[已证实文档]（官方）[萤石商城 C6CN](https://www.ys7.com/item/9079.html) · [萤石国际 C6CN](https://www.ezviz.com/product/c6cn/1423) · [萤石法国 C6CN](https://www.ezviz.com/fr/product/C6CN/22021)

| 项目 | 公开资料中的 CS-C6CN-3B2WFR 参数 |
| --- | --- |
| 名称/像素 | 200 万 1/2.7" Progressive Scan CMOS 互联网云台摄像机 |
| 镜头 | 3.6mm@F2.2，对角 100°、水平 85°（另有转载写 4mm，属版本差异） |
| 云台 | 水平 0–340°，垂直向上 105°、向下 15°；镜头接口 M12 |
| 日夜 | **ICR 红外滤片式**；红外照射距离 10 m；3D 数字降噪、数字宽动态；快门自适应 |
| 编码/码流 | H.264 Main Profile，1920×1080，**双码流**，帧率自适应；不同商城条目有 H.265/H.264 两种写法，应按本机实测（实机为 H.264、约 15 fps） |
| 存储/接口 | Micro SD 卡最大 128 GB；1 个 RJ45 10M/100M 自适应网口；Micro USB 供电；2.4 GHz 802.11b/g/n Wi‑Fi |
| 电源/尺寸 | DC 5V/1A，5.5 W MAX；87.7 × 87.7 × 112.7 mm；约 256 g；-10～45 ℃ |
| 协议 | **“支持协议/接口协议：萤石云私有协议”**（未列 ONVIF / ISAPI / HCNetSDK / RTSP） |
| 图像设置 | 亮度、对比度、饱和度等“通过萤石工作室客户端调节设置” |
| 固件 | 实机 V5.2.7 build 200109；未找到官方 changelog；第三方固件站只见到更旧的 V5.2 build 190330 等 |

来源：萤石商城条目与经销商 2021-12-15 转载的完整参数 [afzhan CS-C6CN-3B2WFR](https://www.afzhan.com/chanpin/12563977.html)（[同经销商另一条](https://www.afzhan.com/chanpin/12563874.html)）；第三方数据库 [cctv-database C6CN](https://www.cctv-database.com/camera/ezviz-c6cn/)（2026-09-22 校验，注明官方只列 “EZVIZ Cloud Proprietary Protocol”，且其规格写 1/2.9"、4mm、microSD 256GB——再次说明版本/资料差异）。官方商城页抓取时只返回搜索摘要，未能逐行核对。**evidence caveat**：以上为公开页面（官方 + 第三方转载），非海康/EZVIZ 的正式 PDF datasheet。

**不要误读的 ZOL 对比页**：部分聚合页把 DS-2DC7220IW-A 的“ONVIF、PSIA、CGI、海康 SDK、GB/T28181”串到了 C6CN 行附近；那是海康球机的字段，不是 C6CN 的能力。[第三方页面串行，勿采信](https://wap.zol.com.cn/pk/1146959_1253159.html)（[已证实文档]（第三方），仅作反例）。

### 1.2 固件（V5.2.7 build 200109）与功能

- 未找到 EZVIZ 官方对 V5.2.7 build 200109 的发布说明/更新日志；也没有官方固件下载页给出该机型的版本历史。第三方固件站列过更旧的 V5.2 build 190330 升级包（[xiagujian](http://www.xiagujian.com/haikanggujian/3026.html)、[cmd8](http://www.cmd8.com/post/611.html)），仅作存在性线索，**不建议从第三方刷机**（[未验证]）。
- 该机型的固件功能只能以官方规格 + 实机为准：1080p H.264 主码流 RTSP、约 15 fps、双码流（规格）、ICR 日夜、PTZ、microSD 录像、本地高级配置（Studio）与 App 局域网预览。**未找到官方固件层面的新 API 列表**。
- 实机 8000、554 开放而 80/443/8899 超时/拒绝（phase‑1）。这与“官方只承诺私有云协议 + 无 ONVIF Web 服务”一致。

### 1.3 逐项回答“是否支持”

| 能力 | 官方公开说明 | 其他证据 | 判断 |
| --- | --- | --- | --- |
| RTSP 主码流 | 官方参数表未列 RTSP；第三方 RTSP 数据库记录 `/h264_stream` 等路径 | phase‑1 实机以 `rtsp://…:554/h264_stream` 成功（Digest+Basic） | **本机可用**（实机），但非官方主推能力 |
| RTSP 子码流 | 官方写“支持双码流” | 未找到 C6CN 子码流 URL 的公开确证；phase‑1 未测 | **[未验证]** 双码流存在，但子码流路径/参数无公开答案 |
| ONVIF | 官方 ONVIF FAQ 清单未列 C6CN；官方参数写“萤石云私有协议” | 本机 80/443 不通；8000 上发 ONVIF 被 reset | **[推测] 不支持**（缺官方承诺 + 实机无响应） |
| ISAPI | 官方无 ISAPI 说明；参数写私有协议 | 8000 上发 ISAPI 被 reset；80 端口关闭 | **[推测] 不支持** |
| HCNetSDK | 官方无 C6CN 兼容性说明；SDK 文档面向海康设备 | Studio 登录报 41（非“不支持”的官方码）；新版 EZVIZ 有第三方 HCNetSDK 登录案例 | **[未验证]**，无公开支持证据 |
| 官方云 API | Open Platform 有 `device_ICR_DSS` 日夜键值（需 accessToken） | — | **[已证实文档]**，但云端非离线 |

RTSP 路径来源：[CCTV Planner EZVIZ](https://cctvplanner.io/rtsp-url/ezviz)、[Agent DVR EZVIZ 路径列表](https://www.ispyconnect.com/camera/ezviz)、[AlexxIT WebRTC 项目](https://github.com/truth/AlexxIT_WebRTC)（[已证实文档]（第三方））；本机可用性见 phase‑1。

### 1.4 官方 ONVIF 兼容清单的关键事实

- 官方 FAQ 《Whether EZVIZ devices support ONVIF protocol》：[链接](https://support.ezviz.com/faq/article/Whether-EZVIZ-devices-support-ONVIF-protocol)。抓取时正文被导航截断；CCTV Planner 转录了清单并注明 “last updated 23 April 2024”：[EZVIZ RTSP URL 页](https://cctvplanner.io/rtsp-url/ezviz)。搜索快照显示该 FAQ 的 es‑CO 版本写“Última actualización 10/03/2026”、tr 版本写“23/04/2024”，说明清单可能有后续更新——**截至访问日，可读到的 30 款转录清单中没有 CS-C6CN-3B2WFR**。
- 清单列的是**更新的机型**，如 CS-C6N-D0-8B4WF（固件 V5.3.2 build 231228 起）、CS-H6c-R105 系列、CS-C8W、CS-H3c、CS-C3TN、CS-H4、CS-H6、CS-CP1、CS-TY1、CS-E6 等；记录仪 X5S/X5C 以及最新固件的 X4 也支持。**CS-C6N-D0-8B4WF 是后一代 C6N，不是本机 CS-C6CN-3B2WFR**；不能用它的 ONVIF 支持推断本机。[已证实文档]（第三方转录）
- 结论：C6CN-3B2WFR 既不在官方清单中，官方参数也只写私有协议，本机又没有可用的 ONVIF/HTTP 服务，因此按“**不支持 ONVIF/ISAPI**”工程处理是合理的；若要对官方清单的完整性提出反证，需 EZVIZ 书面确认（[未验证]）。

---

## 2. Q2：EZVIZ 的本地控制通道、公开 SDK 与离线/注销方案

### 2.1 官方承认的局域网使用方式（全部是 GUI）

官方《日夜模式说明》完整写明了手动切换路径与自动档保护（[service.ezviz.com … id=617980](https://service.ezviz.com/mobile/questions/answer?id=617980)，2026-12-29 抓取）：

- **模式**：白天＝红外灯一直关、全天彩色；夜晚＝红外灯一直开、全天黑白；自动＝按环境（“黑夜→白天”灵敏度默认 4，范围 0–7；过滤时间默认 3 s，范围 0–120 s）；定时＝按设定时间。默认自动。
- **防抖/限频**：“10 分钟内红外切换超过 3 次”会保持最后状态 1 小时，断电重启恢复。做自动化或测试时必须考虑这个状态机，**不能在自动档下高频来回切**。
- **手动入口**：① EZVIZ App → 我的 → 工具 → **局域网设备预览** → 开始扫描 → 选设备 → 输入验证码 → 设置 → 日夜切换；② **萤石工作室** → 设备管理 → 高级配置 → 前端参数 > 日夜转换 → 日夜模式 → 保存。前提：手机/电脑与相机在同一网络。
- 部分双摄型号（C3X/CX/C5X 等）不支持手动切换；本文的 C6CN 单摄不受此限。

其它官方 LAN 文档：
- 《How to use LAN Live View》（更新时间 03/09/2024）：手机与相机同一局域网，扫描设备，输入**设备验证码**（标签贴纸）作为密码、用户名默认 `admin`；无需互联网。[support.ezviz.com](https://support.ezviz.com/faq/article/How-to-use-LAN-Live-View) · [中文镜像](https://m-support.ezviz.com/zh-cn/faq/article/How-to-use-LAN-Live-View)
- 《How to visit the Advanced Settings of EZVIZ Studio》：官方对“高级配置”的说明入口（phase‑1 引用）。[support.ezviz.com](https://support.ezviz.com/faq/article/How-to-visit-the-Advanced-Settings-of-EZVIZ-Studio)
- “萤石工作室是本地应用、无需登录即可局域网预览/回放/高级配置”只见于第三方下载站（如 onlinedown），官方 FAQ 只给操作步骤，不直接这样写。[第三方/推测]
- **官方从未公开 LAN 报文、命令号或 API**；也未见 EZVIZ 对“Studio 的 CCD 页面”作协议层说明。

### 2.2 第三方反向工程揭示的本地通道（均非官方，验证机型 ≠ C6CN）

**pyEzvizApi**（RenierM26，Apache‑2.0；非官方）：[仓库](https://github.com/RenierM26/pyEzvizApi) · [LC1C LAN 命令](https://github.com/RenierM26/pyEzvizApi/blob/main/docs/lc1c-lan-commands.md) · [图像控制契约](https://github.com/RenierM26/pyEzvizApi/blob/main/docs/image-controls.md) · [CLI](https://github.com/RenierM26/pyEzvizApi/blob/main/docs/cli.md)[已证实文档]（第三方）。

- **8000 端口 = HikSDK 兼容的设备网络 SDK 命令通道**（其 `HcNetSdkPurePythonClient` 以纯 Python 实现），用设备本地密码/验证码，不走云。LC1C（CS-LC1C-A0-1F2WPFRL，V5.3.4 build 240524）实测：`GET /ISAPI/EZVIZ/IPC/capabilities?format=json`（经 `NET_DVR_STDXMLConfig` 发送）返回的服务开关能力含 RTSP 与 HikSDK=1、UPnP/WEB=0；`NET_DVR_GetDVRConfig` 读取 1067 basic CCD（152 字节）与 3368 extended CCD（492 字节）。
- **日夜写接口**：`set_camera_day_night_mode(mode)` 写 152 字节 CCD；文档明确“自动成像用 2”、“定时用 3，并可用 `set_camera_day_night_schedule(begin=(h,m,s), end=(h,m,s))`”；另有 `set_camera_day_to_night_threshold`、`set_camera_night_to_day_threshold`、`set_camera_day_night_filter_time`。**文档没有给出 mode 0/1 的语义，本报告不臆测。**
- 该库的 LAN 能力还包括 `lan rtsp status/enable/disable`、`lan ptz`（0x00030203 帧在 CS-C6N-R101-1G2WF 上观测）、`lan wdr`（写验证 H9c）、`lan service hiksdk|web`。**所有验证都在 LC1C / CS‑CV310 / CS‑C6N‑R101 / H9c 等较新机型上，没有 CS‑C6CN‑3B2WFR / V5.2.7 的实测。**
- **9010 端口 = EZVIZ direct‑local SDK**（CAS 凭据）：0x3003/0x3004 基本信息、0x2011/0x2012 预览、0x3105/0x3106 流设置、0x2013/0x2014 会话控制；**未见日夜命令**。
- 该库自己强调：“a parser, a socket accepting a connection or a command listed in a multi-model SDK is not evidence that a particular camera implements it.”（有解析器/端口能连/多机型 SDK 里有命令，不代表某台相机实现了它）。因此 **C6CN 是否支持 8000 HikSDK 及 CCD 日夜写 = [未验证]**。
- pyEzvizApi 文档提到 Windows 版 Studio 的插件路径下存在 `hplugin/netstream/libCASClient.dll`，暗示 Studio 的预览链使用 CAS/EZVIZ 本地组件；但这只是线索（该文档主要来自 Android/固件逆向）。**“Studio 的 CCD 页面就是写 1067 CCD 记录”是 [推测]**，没有抓到 Studio 与相机间的报文/命令说明。

**mabbas007/ezviz-ptz**（第三方，Python + Linux x86‑64 HCNetSDK）：[仓库](https://github.com/mabbas007/ezviz-ptz)。实测 EZVIZ **C8C、TY1** 两台：用 HCNetSDK 成功登录、连续 PTZ、定时相对移动；zoom/presets 被拒（`NET_DVR_NETWORK_ERRORDATA`）。这两台全端口扫描只有 RTSP 554、厂商 SDK 8000、EZVIZ 9010/9020（另有 8443 完成 TLS 不回 HTTP），**无任何 HTTP/ONVIF/ISAPI**。→ 说明“EZVIZ 一律不支持 HCNetSDK”不成立；同时说明“新机型 8000 可能说 HikSDK 命令”有旁证。[已证实文档]（第三方）

**结论（Q2 第 1 问）**：EZVIZ Studio 的“局域网设备预览/前端参数/日夜转换”**没有公开 SDK 或官方接口文档**；从第三方证据看，其本地控制通道很可能就是 8000 端口的 SDK 风格命令（HikSDK 兼容，或 EZVIZ 自家旧版命令），9010 用于预览/流。C6CN 走哪一套、是否支持 CCD 读写，公开资料无法回答。

### 2.3 官方 SDK / Open Platform 是否提供“不用云”的 LAN 设备控制

**(a) EZVIZ Open Platform 云 API（不是 LAN）**：[已证实文档]（官方）

- 日夜键值 `device_ICR_DSS`：GET `https://open.ezviz.com/api/v3/keyValue/{deviceSerial}/{channelNo}/op`，需 accessToken + key；返回 `mode`：**0 自动、1 强制白天、2 强制晚上**；PUT 同 URL 设置。文档：[5028 查询日夜切换配置](https://open.ezviz.com/help/5028)、[5029 设置日夜切换配置](https://open.ezviz.com/help/5029)、[2289 设备键值对查询](https://open.ezviz.com/help/2289)、[2290 统一设置键值对](https://open.ezviz.com/help/2290)。`help/5028`、`help/5029` 标注“最新更新时间 2025.12.31”；均需先取得 `accessToken`，是云到设备的下行，**不是局域网直连**。
- 另见 NightVision_Model（暖光调节，[5062](https://open.ezviz.com/help/5062)，2026-01-13），非核心。

**(b) EZOpenSDK（Android/iOS）的 LAN 能力 — 有，但只到“搜到/登录/预览/PTZ”**

- 旧 Android javadoc 包 `com.videogo.openapi` 含 `EZHCNetDeviceSDK`、`EZOpenSDK`、`EZGlobalSDK`、`EZPlayer`、`EZSADPDeviceInfo`、`EZHCNetDeviceSDK.PTZAction` 等；`EZPlayer` 有 `startLocalRealPlay` 一类 LAN 播放器。[官方旧 javadoc](https://icnopen.ezviz.com/doc/zh/android/com/videogo/openapi/package-summary.html)（[已证实文档]（官方））
- 同一 SDK 的 iOS 2018 头文件（npm 包 react-native-ezvizview@0.2.8 内的官方 Framework 头）[EZHCNetDeviceSDK.h](https://cdn.jsdelivr.net/npm/react-native-ezvizview@0.2.8/Frameworks/EZOpenSDKFramework.framework/Headers/EZHCNetDeviceSDK.h) 列出：`initSDK`、`startLocalSearch:`、`stopLocalSearch`、`research`、`activeDeviceWithSerial:pwd:`（激活）、`loginDeviceWithUerName:pwd:ipAddr:port:`（返回 `EZHCNetDeviceInfo`）、`logoutDeviceWithUserId:`、`ptzControlWithUserId:channelNo:command:action:`、`setEncryptType:`、`startAPConfigWifiWithSsid:…` / `stopAPConfigWifi`。**没有日夜、图像、曝光、OSD 配置方法。**（[已证实文档]（第三方转载的官方头文件，2018，EZOpenSDK 1.8.7））
- 当前官方发布日志（2026-12-21 更新）出现 LAN 相关：“EZOpenSDK V5.21（2025‑05‑23）支持禁用内网直连、修复局域网登录部分设备失败”；“V5.7（2023‑12‑21）局域网登录部分设备失败 bug 修复”；“V5.4（2023‑08‑25）内网直连下是否支持倍数回放 API 开放”。→ 现代 EZOpenSDK 确实有“内网直连”能力，用于登录/预览/回放。[发布日志](https://icnopen.ezviz.com/help/33)（[已证实文档]（官方））
- 官方《EZOpenSDK 常见问题》[help/22](https://open.sq.ys7.com/help/22)（更新 2023‑05‑24）却写：“开放平台可以在局域网下对接开发吗——萤石云都是基于公网下操作的，二次开发不支持局域网操作”“SDK 暂不支持局域网操作，萤石工作室可实现局域网操作”。**与发布日志/旧 SDK 文档矛盾**——只能说明 LAN 能力未作为稳定公开承诺。
- 官方《音视频 SDK 概述》[help/4366](https://open.ezviz.com/help/4366)（2025‑06‑04）功能表：模块“局域网设备能力” iOS √ / Android √，细分只列“局域网设备搜索”“局域网设备预览”。（[已证实文档]（官方搜索快照））
- **HTTP 侧没有找到任何“局域网设置日夜模式”的官方 API**。

**(c) 海康云眸（Hikvision 云眸，非 EZVIZ Open Platform）的 LAN 示例里出现了 C6CN**：[局域网设备预览文档](https://pic.hik-cloud.com/opencustom/apidoc/online/open/0487db180b9a4cabb442ee2a2ba5e3b0.html)（搜索快照）演示 `EZHCNetDeviceSDK.getInstance().startLocalSearch()` → `SadpDeviceFoundListener.onDeviceFound(EZSADPDeviceInfo)` → 激活判断 → `loginDeviceWithUerName(userName,pwd,deviceip,port)` → LAN 预览，示例序列号前缀正是 `CS-C6CN-3B2WFR…`。→ 至少说明海康系 LAN SDK 把 C6CN‑3B2WFR 当可搜索/登录的示例设备；**只证明“搜索/登录/预览”路径，不证明 V5.2.7 上可用，更不证明它能设日夜**。[已证实文档]（海康云眸，第三方平台文档）

**(d) 结论**：Open Platform 只给云 API；EZVIZ Android SDK 的 LAN 能力（旧版 `EZHCNetDeviceSDK`、新版内网直连）可做搜索/登录/预览/回放/PTZ，但公开文档**没有**本地日夜/图像设置接口；官方 FAQ 还说不支持 LAN 二次开发。因此“靠官方 SDK 实现离线日夜控制”无公开依据。

### 2.4 手机号注销：最佳合法离线方案（按官方文档能确认的步骤）

官方依据：[How to delete my EZVIZ account permanently?](https://support.ezviz.com/faq/article/How-to-delete-my-EZVIZ-account-permanently)（更新 03/01/2026）：App 右下 Account → 头像 My Profile → Login Settings → Delete Account；并明确 “Please make sure that all the devices under this account have been removed before you delete your account.”（删号前必须移除账号下全部设备；删除不可逆）。[How can I change mobile number or email address in EZVIZ account?](https://support.ezviz.com/faq/article/How-can-I-change-mobile-number-or-email-address-in-EZVIZ-account)：Account → 头像 → 点要改的 email/phone（向旧联系方式发验证码）→ 输入新 email/phone → 再输新联系方式收到的验证码 → 更新。账号 FAQ 分类：[support.ezviz.com/faq/category/account](https://support.ezviz.com/faq/category/account)。[已证实文档]（官方）

建议顺序（结合 [推测]/[未验证]）：

1. **若只是要脱离旧手机号**：先改绑新手机号/邮箱（旧号需能收码）。这样不删账号、云功能与设备绑定都保留——这是最稳妥的合法路径。
2. **若必须注销账号**：先记录设备序列号、设备验证码（机身标签）、本地管理员密码、固件版本；在 App 内**先移除/解绑全部设备**（官方要求）→ 再走删除账号。删除前备份云端录像与配置。
3. **注销后的离线用法**：官方《LAN Live View》说明在同一局域网可用“设备验证码”作为密码（用户名 `admin`）扫描并预览，不依赖互联网 → 预计仍可用（**注销后是否依然可用无官方明文，[推测]，需实测**）。Studio 的“高级配置 → 前端参数”本来就是 LAN 操作，预计也不依赖云（[推测]；phase‑1 已在有账号状态下验证控制本身）。手机 App 的“局域网设备预览→日夜切换”同理 [推测]。
4. **旧号已丢失**：官方 FAQ 只描述了“向旧联系方式发验证码”的改绑流程，**没有公开的不依赖旧号路径**；只能联系官方客服/申诉（[未验证/无公开答案]）。
5. 合规边界：全程用官方 App/Studio 和自有设备验证码；本调研不涉及绕过鉴权、改固件或抓包重放。

---

## 3. Q3：HCNetSDK 错误 41、Android 版与 C6CN 支持性

### 3.1 错误码 41 的官方定义

- 官方接口 `NET_DVR_Login_V30` 的“可能返回的错误值”列：`NET_DVR_ALLOC_RESOURCE_ERROR | 41 | SDK资源分配错误。` [官方页](https://open.hikvision.com/hardware/definitions/NET_DVR_Login_V30.html)；[`NET_DVR_GetLastError` 错误码表](https://open.hikvision.com/hardware/definitions/NET_DVR_GetLastError.html)；`NET_DVR_Init` 等接口页也列 41。→ 官方能确认的只有**“SDK资源分配错误”**。[已证实文档]（官方搜索快照；页面 HTML 无法直接转换）
- 官方登录页**没有**把 41 列为“设备不支持”“设备不兼容”“用户名密码错”等；也没有找到官方“41 原因/排查”专页。所以**不能用 41 推断 C6CN 不属于 HCNetSDK**。[已证实文档]（官方范围）+ [推测]
- 二手原因线索（不能当定论）：
  - [ipcamtalk: HCNet developers…](https://ipcamtalk.com/threads/hcnet-developers-out-there-im-trying-to-remotely-config-my-camera-but.60079/)：在 Linux 报 41、Windows 报 29/41；报 41 时 Wireshark 显示**登录阶段没有数据发出**；建议使用与海康 SDK 同包的 dll/libs/headers，不要混用来源。
  - [ipcamtalk: DS-K2600 NET_DVR_Login_V40 error 41](https://www.ipcamtalk.com/threads/hikvision-ds-k2600-device-net_drv_login_v40-return-error-code-41-net_dvr_allocresource_error.49523/)：官方 SDK 自带库在 Windows 正常，换库/环境后报 41。
  - 与 libtorch/CUDA 同进程冲突的个案（[CSDN](https://blog.csdn.net/weixin_52515821/article/details/149608211)，仅个案）。
  - 综合：[推测] 41 更像**客户端 SDK 组件/库版本不匹配、资源初始化失败、运行环境冲突**，而不是认证或设备兼容性失败信号。对 phase‑1 的两次登录失败，建议：用 Studio 安装目录自带的**全部**同版本库（不要只拷一个 DLL）、保持 32 位进程、隔离其他 SDK/线程池，并在干净机器复测；先不把它作为“C6CN 不支持”的证据。
- 注：Studio 能成功读取/设置 CCD，说明 Studio 自身那条本地通道是通的；它内嵌的 HCNetSDK 登录 41 只说明“独立调用的方式还没打通”。

### 3.2 HCNetSDK 的 Android 版与 arm64‑v8a

- **存在 Android 版**：海康旗下 HIKMICRO 官方下载中心（官方域）搜索索引列有 `HCNetSDKV6.1.9.5_build20220614_android_EN.zip`（2022‑09‑29）及 iOS 对应包；另见 `NetSDKV6.1.9.5_build20220614_android.zip`（波兰站）。[HIKMICRO 下载中心](https://www.hikmicrotech.com/en_us/support/download-center/tool/)（[已证实文档]（官方搜索索引））
- **ABI**：第三方集成文章显示 Android SDK 由 `HCNetSDK.jar` + `libs/arm64-v8a`、`libs/armeabi-v7a`（`libhcnetsdk.so`、`libHCPreview.so`、`libHCPlayBack.so` 等）组成，并给出 `abiFilters "armeabi-v7a","arm64-v8a"` 的配置。[CSDN 集成示例](https://blog.csdn.net/man2017/article/details/141566396)、[另一个示例](http://www.chinadongda.com/j/?m0_49009178/article/details/135237071)、[GitHub 示例](https://github.com/DeedeeMaa/Hikvision-thermal-camera-on-Handy)。→ **arm64‑v8a 有集成实例**；具体包内 ABI 以下载包为准。[已证实文档]（第三方）
- 海康欧洲 HPP 资料把 Android 列入 HCNetSDK 支持的操作系统之一，并称 SDK 从海康官网下载、包含 `.h/.lib/demo/手册`；ISAPI 材料需联系区域技术支持并签 MLA（2019 年资料）。[People Counting 集成 PPT](https://www.hikvisioneurope.com/eu/portal/portal/Technology%20Partner%20Program/02-Solutioins%20of%20Hikvision%20product%20integration/Parking%20slot%20status%20detection%20integration%20by%20HcNetSDK.pdf) · [People Counting 方案 PDF](https://www.hikvisioneurope.com/eu//portal/portal/Technology%20Partner%20Program/02-Solutioins%20of%20Hikvision%20product%20integration/People%20Counting%20Integration%20Solution-20190308.pdf)（[已证实文档]（官方））
- 官方 SDK 下载入口：[hikvision.com/en/support/download/sdk](https://www.hikvision.com/en/support/download/sdk/)、[tools/hitools?type=IP](https://www.hikvision.com/en/support/tools/hitools/?type=IP)、[open.hikvision.com 下载页](https://open.hikvision.com/download/5cda567cf47ae80dd41a54b3?type=10)（SPA/需登录，未能列举版本）。[已证实文档]（官方）

### 3.3 许可/申请方式

- **没有找到官方公开的授权说明/价目页**。二手资料称：“海康 SDK 需绑定设备序列号使用，测试阶段可申请临时授权（https://open.hikvision.com/auth），正式发布需购买授权”；并称开放平台需注册、企业开发者实名、创建应用/备案后才能下载（[CSDN](https://blog.csdn.net/man2017/article/details/141566396)、[CSDN 问答类文章](http://www.chinadongda.com/j/?m0_49009178/article/details/135237071)、[GitHub issue 讨论](https://github.com/MissiaL/hikvision-client/issues/43)）。**以上均为第三方口径，[未验证]**；是否适用于“个人自用的 C6CN”没有任何官方说明。签 MLA 通常针对 ISAPI 文档与合作伙伴集成（见上），不是消费级用户路径。
- 所以：即使 Android 版可用，**许可/授权是否覆盖 C6CN、个人非商业使用是否可行，公开资料无法回答**。

### 3.4 C6CN 是否属于 HCNetSDK 支持设备

- 官方 SDK 文档面向海康网络摄像机/NVR/DVR 等；**没有找到任何官方兼容列表包含 CS‑C6CN‑3B2WFR**（[未验证]）。
- 反例（不能一概而论）：第三方用 Linux HCNetSDK 成功登录 **EZVIZ C8C、TY1** 并做 PTZ（前面已引 [ezviz-ptz](https://github.com/mabbas007/ezviz-ptz)）；pyEzvizApi 的 HikSDK 兼容实现验证于 LC1C 等。说明“消费级 EZVIZ 完全不可能被 HCNetSDK 登录”不对，**但这些是较新机型**。
- 对 C6CN（2019–2020 年固件）：官方无爱，第三方无公开成功记录；Studio 自带 SDK 登录 41 也尚未排除环境原因。→ **目前只能判定 [未验证]，不要把 HCNetSDK 作为 C6CN 的既定方案**。

---

## 4. Q4：ONVIF Imaging IrCutFilter 标准、真实生效验证与 C6CN 的 ONVIF 现状

### 4.1 标准规定的对象、操作与语义

规范：[ONVIF Imaging Service Specification（release 26.12, December 2026）](https://onvif.github.io/specs/doc/Imaging.xml)（[PDF](https://www.onvif.org/specs/srv/img/ONVIF-Imaging-Service-Spec.pdf)）；WSDL `http://www.onvif.org/ver20/imaging/wsdl/imaging.wsdl`，命名空间 `http://www.onvif.org/ver20/imaging/wsdl`。[已证实文档]（标准原文）

- **Imaging 服务不是强制必选**：“A device that has one or more video sources **should** support the imaging service …”（SHOULD）。没有 Imaging 服务的设备，`GetServices`/`GetCapabilities` 里没有它很正常。
- **`IrCutFilter`**：在 `ON` / `OFF` / `AUTO` 间切换。On = 启用 IR cut filter（通常白天，彩色）；Off = 禁用（通常夜晚，黑白，红外补光）；Auto = 由设备曝光算法/环境自动切换。`IrCutFilterAutoAdjustment`（可选，主要给 AUTO）：`BoundaryType`（Common/ToOn/ToOff）、`BoundaryOffset`（-1.0…+1.0）、`ResponseTime` 等。
- **`GetImagingSettings`**：实现 Imaging 的设备 shall 支持；请求 `VideoSourceToken`，返回 `ImagingSettings20`；fault 含 `ter:NoImagingForSource` / `ter:NoSource`。原文：若视频源支持任一 imaging 设置，应能通过它取回。
- **`SetImagingSettings`**：实现 Imaging 的设备 shall 支持；请求 `VideoSourceToken` + `ImagingSettings20`（可选已弃用的 `ForcePersistence`），空响应；fault 还含 `ter:SettingsInvalid`；访问权限 **ACTUATE**。→ 需要带认证且账号有写权限。
- **`GetOptions`**：实现 Imaging 的设备 **shall** 支持；原文“shall return all supported parameters and their ranges such that these can be applied to the SetImagingSettings command”。只读参数返回单值/相同 min=max。→ **判据：`GetOptions` 响应中若没有 `IrCutFilter`（schema 中 minOccurs=0），说明该视频源不支持通过 ONVIF 设 IR‑CUT；出现且列有 ON/OFF/AUTO 才可尝试。**
- `GetServiceCapabilities`（PRE_AUTH）只列 ImageStabilization/ImagingPresets 等，**不能**用来判断 IrCutFilter。`GetOptions` 返回 `ter:NoImagingForSource` = 无 Imaging 服务/该源不支持。
- ONVIF《Device Feature Discovery Specification 21.12》的片段指出：IrCutFilterConfiguration 是否支持由 Imaging 服务 + `GetOptions` 响应（或 `ActionNotSupported/NoImagingForSource` fault）判定。[PDF](https://www.onvif.org/wp-content/uploads/2022/07/ONVIF_Device_Feature_Discovery_Specification_21.12.pdf)
- ONVIF Imaging 设备测试规范 17.01 第 203–204 步：用 `SetImagingSettings` 把 IrCutFilter 设为非当前值（若支持优先设 OFF），并 “Verify that IrCutFilter setting was applied”。[PDF](http://staging.onvif.org/wp-content/uploads/2017/02/ONVIF_Imaging_Test_Specification_17.01.pdf)
- Profile 层面：Profile S 等主要保证流媒体/PTZ 等能力，**不保证 Imaging 的 IrCutFilter 可写**；必须实际 `GetOptions`/`Set`。[推测]（规范只把 Imaging 作为 should）

### 4.2 如何验证“真实生效”（不只看 API 返回 200）

建议按 6 步，工具/代码由后续任务实现；这里给验收判据：

1. **发现服务**：`GetServices`（带 Capabilities）确认 Imaging 服务地址并读取 `ImagingSettings` 当前值；保存初始 `IrCutFilter`。
2. **能力**：`GetOptions(VideoSourceToken)`；记录 `IrCutFilter` 是否出现及可选值（ON/OFF/AUTO）；若只有 AUTO/没有该项 → 不支持手动强制。
3. **设置**：`SetImagingSettings` 只带 `VideoSourceToken` + `IrCutFilter`（避免误带其他图像参数；也可同时带 `ForcePersistence`，若设备接受）；分别试 `ON`、`OFF`。**记录 SOAP 响应、HTTP 状态、时间戳与返回时间**。
4. **读回**：再 `GetImagingSettings`，确认 `IrCutFilter` 与设置值一致；同时读 `GetOptions` 看支持列表是否变化。
5. **画面/物理验证**（关键）：
   - 保持同一 RTSP 会话连续录像（如 60–120 s），覆盖设定前后；
   - **ON（白天模式）**：红外灯应熄灭，可见光下画面彩色（饱和度/色度可测）；暗场下应明显变暗（只有可见光）。
   - **OFF（黑夜模式）**：红外灯亮（850 nm，暗处可见微弱红光），画面转黑白并受红外补光；暗场下亮度明显回升。
   - 用帧差/饱和度/RGB 均值量化切换；同时记录 IR LED 的实际状态（人眼/手机摄像头可见 850 nm 微光，或仪器）；记录画面由彩色转黑白的时间。
   - 在**可控光照**下做：全暗 + 仅红外相机视角；切换 LED 电源可控；避免环境光/自动曝光混淆。
6. **持久性与边界**：隔 1–5 分钟再读回；重启后再读；重复切换看是否触发相机的自动档保护/限频（EZVIZ 官方说有“10 分钟内 >3 次切换锁 1 小时”，其它厂商也可能有）。如果只读回变化而视频/IR 灯无变化 → **判未生效**。

**反例**：ipcamtalk 报告 Taylor V.22 固件 `V2.840.0000000.22.R` 下，ONVIF `SetImagingSettings IrCutFilter=OFF` 返回 OK、`GetOptions` 有 IrCutFilterModes，CGI 和 ONVIF 都“接受命令”，但 IR LED 从来不亮（HAL 级故障，103 天零修复）。→ 协议可写 ≠ 物理生效。[第三方](https://ipcamtalk.com/threads/taylor-v-22-killed-ir-leds-api-returns-ok-leds-stay-dead-103-days-zero-fix.85135/)

### 4.3 C6CN 的 ONVIF 支持现状（区分版本）

- CS‑C6CN‑3B2WFR / V5.2.7：不在官方 ONVIF 清单、官方参数只写私有协议、实机 80/443/8899 不通、8000 上报文被 reset → **按不支持处理**（[推测]，无官方逐型号“不支持”声明）。
- 官方清单中的 CS‑C6N‑D0‑8B4WF 是**后一代 C6N**，固件 V5.3.2 build 231228 起；与 C6CN‑3B2WFR 不是同一型号/代际。聊“C6N 支持 ONVIF”时极易混淆，本报告明确区分。
- 普通 Hikvision 摄像机（DS‑2CD 等）：官方明确列 ONVIF（部分型号列 Profile S/G/T）与 ISAPI；但是否能经 ONVIF 写 IR‑CUT 仍取决于固件/权限，需按 §4.2 实测。ISAPI 是更确定的路径（见 §4.4）。
- 社区对 C6CN 的 ONVIF 讨论：本次检索未找到可靠成功案例；[cctv-database](https://www.cctv-database.com/camera/ezviz-c6cn/) 也注明官方仅列私有协议。→ 无公开证据表明 C6CN 可开 ONVIF（[未验证]/[推测]）。

### 4.4 旁证：Hikvision 的 ISAPI 日夜端点（普通海康机型，非 C6CN）

- 官方产品规格明确列出 Day/Night（IR cut filter）、Day/Night Switch（Day, Night, Auto, Schedule）、API（Open Network Video Interface, ISAPI）的型号如 **DS‑2CD1023G0E‑I**：[非洲站](https://www.hikvision.com/africa/products/IP-Products/Network-Cameras/value-series/ds-2cd1023g0e-i/)、[港澳站](https://www.hikvision.com/hk-mo/products/IP-Products/Network-Cameras/value-series/ds-2cd1023g0e-i/)；半球 **DS‑2CD1323G0E‑I**：[马来站](https://www.hikvision.com/my/products/IP-Products/Network-Cameras/value-series/ds-2cd1323g0e-i/)。[已证实文档]（官方）
- ISAPI 日夜端点（**第三方实现互证，非海康官方公开网页**）：`GET/PUT /ISAPI/Image/channels/{channel_id}/ircutFilter`，XML 形如
  `<IrcutFilter version="2.0" xmlns="http://www.hikvision.com/ver20/XMLSchema"><IrcutFilterType>auto|day|night|schedule</IrcutFilterType><nightToDayFilterLevel>0..7</nightToDayFilterLevel><nightToDayFilterTime>5..120</nightToDayFilterTime></IrcutFilter>`。[Terraform provider 实现文档](https://registry.terraform.io/providers/TwelveNights/hikvision/latest/docs/resources/ircut_filter)（mode auto/day/night/schedule；level 0–7；filter time 5–120）· [heldar-kernel DayNightConfig](https://docs.rs/heldar-kernel/latest/heldar_kernel/services/camera_config/types/struct.DayNightConfig.html) 及 [源码 XML 示例](https://docs.rs/heldar-kernel/latest/src/heldar_kernel/services/camera_config/hikvision.rs.html) · [ipcamtalk “Hikvision Separate Day/Night settings”](https://www.ipcamtalk.net/threads/hikvision-separate-day-night-settings.22443/)（`IrcutFilterType=night`）。[已证实文档]（第三方）
- **权限坑**：有用户“能读 Setting、被阻止修改”，答复要加“Remote Parameter Settings（远程参数设置）”权限；写 IR‑CUT 的账号（如 admin）需有该权限。[JoshADC/hikvision_isapi issue #2](https://github.com/JoshADC/hikvision_isapi/issues/2)。ISAPI 使用 Digest 认证。
- 另外海康部分旧接口用 XML `<IrcutFilter><IrcutFilterType>night</...>` 或 `day`/`night`/`auto`，不同固件字段可能有差异；**以目标固件实测为准**。

---

## 5. Q5：可替代设备评估（仅文档层面；未实机验证，不引用价格）

> 先说限制：以下所有“程序化”结论来自公开产品页/官方接口文档；**任何型号都没在本项目实机验证**。ONVIF 的 IrCutFilter 是否真的可写，务必按 §4.2 验收。价格不在本调研范围，避免编造。

### 5.1 对比表

| 候选（具体可查型号） | 日夜/IR‑CUT 公开规格 | 有线 & RTSP | 公开程序化路径 | 证据与优先级 |
| --- | --- | --- | --- | --- |
| **TP-Link VIGI C440I**（4MP IR Turret，PoE/12V） | **IR Cut Filter**；Day/Night Switch: Unified/Scheduled/Auto；1 颗 IR LED，30 m，850 nm；Color 0.01 Lux，0 Lux with IR | 1×RJ45 10/100M，PoE 802.3af/at + 12V DC；官方 OpenAPI 含 RTSP（默认 554，Digest，RTP over TCP） | **VIGI OpenAPI**：HTTPS 20443，SA‑256 两步 doAuth 得 stok，`setDayNightMode` / `getDayNightMode`，mode ∈ `auto|day|night`；需固件 V1.20 2.2.0 Build 250926 起（更新 2.2.1 Build 260605） | [官方产品页](https://www.vigi.com/en/business-networking/vigi-network-camera/vigi-c440i/) · [OpenAPI FAQ](https://www.vigi.com/us/support/faq/5198/) · [OpenAPI 文档 V1.3](https://static.tp-link.com/upload/manual/2026/202607/20260715/VIGI%20IPC%20Open%20API%20DocumentV1.3.pdf) · [固件](https://www.vigi.com/en/support/download/vigi-c440i/) · [设备清单](https://www.tp-link.com/en/vigi-open-api/product-list/)。**首选**（待核对清单/固件/实拍） |
| **Hikvision DS‑2CD1023G0E‑I**（2MP 固定枪机，Value 系列；另有 DS‑2CD1323G0E‑I 半球） | **IR cut filter**；Day/Night Switch: Day, Night, Auto, Schedule；IR 30 m / 850 nm；0 Lux with IR | 以太网（PoE 视子型号）；官方 Protocols 含 RTSP/RTCP/RTP 等 | **ISAPI** `PUT /ISAPI/Image/channels/1/ircutFilter`（`IrcutFilterType`: auto/day/night/schedule + 灵敏度/过滤时间）；同时官方列 **ONVIF**（读取 Open Network Video Interface）与 ISAPI；写需远程参数设置权限 | [官方规格](https://www.hikvision.com/africa/products/IP-Products/Network-Cameras/value-series/ds-2cd1023g0e-i/) · [ISAPI 实现证据](https://registry.terraform.io/providers/TwelveNights/hikvision/latest/docs/resources/ircut_filter) · [权限 issue](https://github.com/JoshADC/hikvision_isapi/issues/2)。**次选/经典海康路线** |
| **Dahua IPC‑HFW1230S1‑A‑S5**（Lite 2MP 枪机） | Day/Night: **Auto (ICR)/Color/B/W** | 官方互操作：**ONVIF (Profile S); CGI; P2P**（RTSP 属 Profile S） | Dahua HTTP CGI：`GET /cgi-bin/configManager.cgi?action=getConfig&name=VideoInOptions` 读 `DayNightColor`；`setConfig` 写 `VideoInOptions[0].DayNightColor=<n>`；**枚举值社区文档冲突**（见 §5.3） | [官方产品页](https://www.dahuasecurity.com/id/products/All-Products/Network-Cameras/Lite-Series/2-MP/IPC-HFW1230S1-A-S5=S5) · [Amcrest HTTP API PDF（第三方镜像）](https://github.com/rroller/dahua/files/6724391/Amcrest%2BHTTP%2BAPI%2B9.2020.pdf) · [rroller/dahua #687](https://github.com/rroller/dahua/issues/687) · [PR #1203](https://github.com/rroller/dahua/pull/1203)。**第三候选** |
| **Reolink RLC‑820A**（4K PoE） | Lens with **IR‑cut filter**；Day/Night: IR‑cut filter with auto‑switching；30 m IR 850 nm | 官方支持 RTSP/ONVIF 的 PoE 机型（型号各异；电池机不支持 RTSP/ONVIF）；RTSP `…/h264Preview_01_main`、`…_sub` | 官方没有“设置 IR‑cut/日夜”的 API 承诺；社区反向工程 Baichuan（TCP 9000）里有 `InputAdvanceCfg.DayNight`（mode auto/color/blackAndWhite，IrcutMode auto/ir），**非官方**且不是明确强制开关 | [RLC‑820A](https://business.reolink.com/product/rlc-820a/) · [官方 CGI/RTSP/ONVIF 支持表](https://support.reolink.com/articles/900000617826-Which-Reolink-Products-Support-CGI-RTSP-ONVIF/) · [RTSP 路径](https://support.reolink.com/de/articles/360004122453-So-f%C3%BCgen-Sie-Reolink-Kameras-zum-Geovision-VMS-hinzu/) · [Baichuan 类型定义](https://jsr.io/@hertzg/reolink-api/doc/protocol/params/~/InputAdvanceCfg.DayNight)。**仅候选，程序化证据弱** |

### 5.2 首选详情：TP‑Link VIGI C440I + 官方 OpenAPI

**为什么它排在首位**：这是目前找到的**官方公开、局域网本地、HTTP(S)、无需云、方法名直指 day/night** 的相机 API，而且有具体型号与固件版本可查，不是社区逆向。

- 官方产品页（2026-12-29 抓取）：[VIGI C440I](https://www.vigi.com/en/business-networking/vigi-network-camera/vigi-c440i/)：4MP IR Turret；Day/Night Mechanism **IR Cut Filter**；Day/Night Switch **Unified/Scheduled/Auto**；IR LED 1 颗 30 m 850 nm；Network Interface **1×RJ45 10/100M Self-Adaptive Ethernet Port, PoE**；Power 12V DC ±5% Max 5W 或 PoE 802.3af/at class 0。[已证实文档]（官方）
- 固件下载页（[VIGI C440I download](https://www.vigi.com/en/support/download/vigi-c440i/)）：**VIGI C440I(UN)_V1.20_2.2.0 Build 250926**（发布 2025‑11‑04）更新说明含 “Added support for VIGI OpenAPI”；另见 V1.20 2.2.1 Build 260605。→ **固件必须 ≥ 2.2.0**；购买前确认实物硬件版本与区域 SKU。[已证实文档]（官方）
- VIGI OpenAPI 使用方式（[官方 FAQ 5198](https://www.vigi.com/us/support/faq/5198/)，Last updated 2026‑07‑20，已读全文）：
  - 相机 Web → Settings → Network Settings → OpenAPI → 打开开关 → Apply；
  - Control Interface 走 **HTTPS，默认端口 20443**；两步 `doAuth`（先取 realm/nonce/algorithm；SHA‑256 时 A1=SHA256(admin:<realm>:<password>)，A2=SHA256(<method>:<uri>)，response=SHA256(A1:<nonce>:A2)；再带 nonce/response 取 `stok`）；之后 `POST https://<Camera_IP>:20443/stok=<stok>`，JSON `{"method":"...","params":{...}}`；每个请求新建连接（subscribeMsg 除外）；
  - Stream Interface 走 RTSP+Digest，默认 554，RTP over TCP。
- 具体方法（[VIGI IPC Open API Document V1.3 PDF](https://static.tp-link.com/upload/manual/2026/202607/20260715/VIGI%20IPC%20Open%20API%20DocumentV1.3.pdf)，日期 2026‑07‑15；PDF 无法直接抓，以下来自搜索索引页段）：
  - **4.6.1 `setDayNightMode`**：`{"method":"setDayNightMode","params":{"mode":"auto"}}`；Request `mode`: String，`{"auto","day","night"}`；Response NULL。
  - **4.6.2 `getDayNightMode`**：无参数；Response `mode`: String，`{"auto";"day";"night"}`。
  - 另有 `getImageSwitch` / `setImageSwitch`（`night_vision_mode`：`inf_night_vision` / `md_night_vision` / `wtl_night_vision`）。
- **需要核实/门槛**：
  1) 核对目标 SKU 在 [Devices Supported by VIGI Open API](https://www.tp-link.com/en/vigi-open-api/product-list/) 清单中（抓取只拿到导航，**未能读表**；购买前必须自查）。官方 FAQ 说“列表中的型号及更高硬件版本”；固件需最新。
  2) 同系列 Wi‑Fi 型号（如 C440‑W）规格只写 ONVIF Profile S 与 Day/Night Switch，**未确认 OpenAPI**；建议认准 C440I（PoE 有线）而不是想当然。
  3) 文档只定义 `mode=night`，**未逐字承诺**它同时驱动 IR‑CUT 与 IR LED；按 §4.2 方式实拍验证。若发现 night 只切彩色/黑白而不动滤片，则仍不满足“机械 IR‑CUT”的要求。
  4) 本地 HTTPS 的证书可能是自签/设备证书，客户端要按实际验证策略处理（未验证）。
- 结论：**若可以换机，这是当前最优的“公开可编程日夜 + 有线 PoE + RTSP”候选**，但必须先用 §4.2 的验收方法在目标设备上确认“真实生效”。

### 5.3 次选详情

**Hikvision DS‑2CD1023G0E‑I（及同系列）**

- 官方规格（多区域一致）：Day & Night: IR cut filter；Illuminator: IR；Supplement Light Range up to 30 m；IR Wavelength 850 nm；Day/Night Switch: Day, Night, Auto, Schedule；API: Open Network Video Interface, ISAPI；Protocols 含 TCP/IP、HTTP/HTTPS、RTP、RTSP、RTCP 等。[非洲站](https://www.hikvision.com/africa/products/IP-Products/Network-Cameras/value-series/ds-2cd1023g0e-i/) · [港澳站](https://www.hikvision.com/hk-mo/products/IP-Products/Network-Cameras/value-series/ds-2cd1023g0e-i/)。同系列半球 DS‑2CD1323G0E‑I 官方页同样列 ONVIF+ISAPI；更高端 DS‑2CD3763G1‑IZ(S) 官方列 ONVIF（Profile S/G/T）、ISAPI、SDK、EHome。[已证实文档]（官方）
- 程序化：首选 ISAPI `ircutFilter`（见 §4.4）；ONVIF 仅作发现/备选，是否可写 IrCutFilter 须实测。ISAPI 需“远程参数设置”权限，可能需 admin。**ISAPI 端点的公开证据来自第三方实现而非海康公开页**；官方文档需在开放平台/签 MLA 获取。
- 条件：确认具体区域 SKU（带 IR/带 PoE/镜头版本）、固件、账号权限；不接受内部/半公开协议时可先只依赖 ONVIF（但需 GetOptions 验证）。价格未调研。

**Dahua（Lite 系列，例 IPC‑HFW1230S1‑A‑S5）**

- 官方产品页写 Day/Night Auto (ICR)/Color/B/W，互操作 ONVIF (Profile S)、CGI、P2P；高一级型号列 ONVIF Profile S/G/T。→ 有 RTSP 与 HTTP CGI 的公开口径。[官方页](https://www.dahuasecurity.com/id/products/All-Products/Network-Cameras/Lite-Series/2-MP/IPC-HFW1230S1-A-S5=S5)[已证实文档]（官方）
- 视频输入配置：`GET /cgi-bin/configManager.cgi?action=getConfig&name=VideoInOptions` 读 `DayNightColor`；`setConfig` 写 `VideoInOptions[0].DayNightColor=<n>`（[Amcrest HTTP API 9.2020 PDF](https://github.com/rroller/dahua/files/6724391/Amcrest%2BHTTP%2BAPI%2B9.2020.pdf) §4.5.20，第三方镜像）。[已证实文档]（第三方）
- **枚举值有冲突**：rroller/dahua 的实测 issue #687 说 1=Auto（0/2 也工作），PR #1203 与 PR #691 说 0=Color、1=Auto、2=B/W；而 Firindil/dahua-focus-manager 写 0=Auto、1=Day、2=Night。→ 不要硬编码；先 `getConfig` 读当前值、小步写入、读回并看画面/IR 灯验证。另 issue #687 提到相机按 profile 分别保存（general/night/day，`config_type`），写 day/night 可能“被接受但无效”，需注意写哪一份配置。**CGI 文档来自第三方 Amcrest 版本，是否等同大华官方授权文档 [未验证]**。
- 条件：确认具体型号/固件支持 CGI 的 `VideoInOptions` 与 IR 硬件；如只按官方承诺，ONVIF Profile S 不保证 IrCutFilter 可写。

**Reolink（PoE 系列，例 RLC‑820A）**

- 官方 RLC‑820A 页：4K PoE；Day/Night “IR‑cut filter with auto‑switching”；30 m IR 850 nm；RTSP 等。官方支持表按机型列 CGI/RTSP/ONVIF 支持（电池机不支持 ONVIF/RTSP/第三方软件）。[RLC‑820A](https://business.reolink.com/product/rlc-820a/) · [支持表](https://support.reolink.com/articles/900000617826-Which-Reolink-Products-Support-CGI-RTSP-ONVIF/) · [电池机 FAQ](https://support.reolink.com/articles/9555544069273-FAQs-Reolink-Duo/)
- 程序化：官方没有日夜设置 API 承诺；仅有社区对 Baichuan（TCP 9000）的逆向类型定义（`InputAdvanceCfg.DayNight`：`mode` auto/color/blackAndWhite，`IrcutMode` auto/ir，`Threshold` low/medium/high），既非官方，`ir` 也不等价于明确的 ON/OFF 强制日夜。[jsr 文档](https://jsr.io/@hertzg/reolink-api/doc/protocol/params/~/InputAdvanceCfg.DayNight)
- 结论：Reolink 可作普通 RTSP 相机候选，但**不建议作为需要程序化强制 IR‑CUT 的首选**；如果非它不可，购前确认同型号官方是否开放 ONVIF Imaging（或仅靠自动 IR‑cut 是否足够）。[未验证]

### 5.4 购买/验收清单（任何候选都适用）

1. 规格有 **IR cut filter / ICR** 且是 **有线以太网（RJ45/PoE）**，不是只用 Wi‑Fi/电池；固件满足 API 最低版本。
2. 官方文档明确写了“程序化接口”的具体端点/方法（VIGI OpenAPI、Hikvision ISAPI、Dahua CGI）；仅写“ONVIF”不足以证明 IrCutFilter 可写。
3. 在目标设备上按 §4.2 实测：`GetOptions` 有 IrCutFilter → `Set` → 读回 → 同 RTSP 会话录像 + IR 灯/彩色黑白 → 重启持久性。**验收不过就退货/换型**。
4. 账号权限（Hikvision 的“远程参数设置”）；是否允许 app 长期绑定；是否接受本地 HTTPS 证书/自签。
5. 价格、供货、区域型号：本报告未调研，不下结论。

---

## 6. Q6：Android 有线直连所需事实

### 6.1 RTSP over TCP 与鉴权

- Media3/ExoPlayer 官方 RTSP 文档（Last updated 2026‑10‑01）：支持 live 与 VOD；支持 “Interleaved RTSP, RTP over RTSP using TCP” 网络类型；**默认 RTP 走 UDP**，要强制 TCP 用 `RtspMediaSource.Factory.setForceUseRtpTcp(true)`；也可让它在 UDP 一段时间无数据后回退 TCP，等待时间由 `setTimeoutMs()` 配置（文档示例 4 秒）。[官方文档](https://developer.android.com/media/media3/exoplayer/rtsp) · [RtspMediaSource.Factory API](https://developer.android.com/reference/androidx/media3/exoplayer/rtsp/RtspMediaSource.Factory)[已证实文档]（官方）
- 鉴权：同一文档 “ExoPlayer supports playback with RTSP BASIC and DIGEST authentication”；`MediaItem` 的 URI 形如 `rtsp://<username>:<password>@<host address>`。C6CN 的 DESCRIBE 通告 Digest 与 Basic（phase‑1 实测），Media3 二者都支持。[已证实文档]（官方）+ phase‑1
- 建议：不要依赖系统 `MediaPlayer` 的默认（RTP/UDP 与厂商差异）；用 Media3，显式 `setForceUseRtpTcp(true)`，并考虑 `setTimeoutMs(4000)` 作为回退超时。H.264 1080p15 与 Media3 的 RTSP 支持范围一致（[第三方使用经验]；本机未在 Android 上实测）。

### 6.2 Android 的 USB 以太网与“把流量绑到有线网卡”

- `NetworkCapabilities.TRANSPORT_ETHERNET`（值为 3）用于识别以太网。[官方 API](https://developer.android.com/reference/android/net/NetworkCapabilities#TRANSPORT_ETHERNET)
- 申请以太网 `Network`：`ConnectivityManager.requestNetwork(new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET).build(), callback)`；在 `onAvailable(Network)` 回调里拿到 `Network`。[ConnectivityManager](https://developer.android.com/reference/android/net/ConnectivityManager)
- 把 RTSP/HTTP 的 socket 绑到该网络：`network.bindSocket(Socket)`；或临时 `ConnectivityManager.bindProcessToNetwork(network)`（进程级，退出时要恢复 `null`/默认）。否则手机同时有蜂窝/Wi‑Fi 时，默认路由可能把流量走到蜂窝，连不上 169.254.31.179。[Network.bindSocket](https://developer.android.com/reference/android/net/Network#bindSocket(java.net.Socket)) · [bindProcessToNetwork](https://developer.android.com/reference/android/net/ConnectivityManager#bindProcessToNetwork(android.net.Network))[已证实文档]（官方）
- `NetworkCapabilities.TRANSPORT_USB` 是 API 31 才加入（值 8），指 USB 网络共享/USB 以太网类接口；多数 USB‑C 转 RJ45 网卡走的是 `TRANSPORT_ETHERNET`。检查时应同时接受两种或直接按 `TRANSPORT_ETHERNET` 申请（[Android 文档]，未对具体机型验证）。[已证实文档]（官方）/ [未验证]（机型）
- App 没有权限改手机的以太网 IP（见 6.3）；手机端要在系统设置里配好静态 IP，App 只负责申请/绑定网络并连接相机。
- 无线/有线提示：TP‑Link VIGI 的官方手机直连 FAQ 要求**关闭蜂窝数据与 Wi‑Fi**，插 USB‑C（带 RJ45）扩展坞，待 “Ethernet cable connected”，在以太网设置中启用并选 **Static IP**。说明消费级手机厂商确实提供了这种流程（示例为 Samsung），但依赖 OEM 的系统设置页。[VIGI FAQ 4694](https://www.vigi.com/en/support/faq/4694/)（Last updated 2026‑09‑11）[已证实文档]（官方 TP‑Link）
- 兼容性风险：不是所有手机 + 任意 Type‑C 网卡都即插即用。社区有 Samsung One UI（Android 11–13）USB‑C 以太网驱动问题的 Magisk 修复模块，列 Realtek RTL8153/RTL8156、ASIX 等芯片。[模块仓库](https://github.com/vishalhoc/magisk-samsung-usb-ethernet)（[第三方]）；建议选常见芯片（RTL8153/RTL8156）、带供电的扩展坞，先在目标手机确认系统出现“以太网”设置项。

### 6.3 普通 App 能不能设静态 IP？——不能（官方 API 层面）

- AOSP 的 `EthernetManager` 标注 `@SystemApi`（`public class EthernetManager`，`setConfiguration` 等），普通第三方 App 不可调用。[AOSP EthernetManager.java](https://android.googlesource.com/platform/frameworks/base/+/240fe528117c4a07399baa8010d0f98807b62782/core/java/android/net/EthernetManager.java)[已证实文档]（AOSP 源码）
- 第三方开源工具 ethcfg 的实践结论（[github.com/rambo7750973/ethcfg](https://github.com/rambo7750973/ethcfg)，README 已读）：非 root 手机改有线网卡 IP “没有一条 100% 通用的路径”；通道优先级大致是 系统以太网设置页 → `cmd ethernet`（Shizuku）→ 隐藏 EthernetManager（Shizuku）→ `ip` 命令兜底；Android 10+ 隐藏 API 常被拦截；`cmd ethernet` 是否存在取决于厂商是否保留了 `EthernetShellCommand`；Shizuku 是 shell（UID 2000）无 CAP_NET_ADMIN，多数机型 `ip addr add` 被拒；且 DHCP 客户端可能覆盖。→ 结论：**App 自己设静态 IP 是不可靠/不可依赖的**；让用户在系统“以太网”设置里手工设，或换用 DHCP。[已证实文档]（第三方实践）
- 因此应用设计：进入前做“以太网已连接 → 显示/引导用户到系统以太网设置（或给出静态参数）→ 校验 ip route/绑定网络 → 连接 RTSP”。不要假设普通 App 能程序化改 IP。

### 6.4 直连时的地址配置（169.254.31.179/16）

- 169.254.0.0/16 是 RFC 3927 IPv4 link‑local（自动私有地址，无 DHCP 时使用）。实机相机直连（电脑无 DHCP）得到 169.254.31.179/16，符合“无 DHCP → 自选 link‑local”的行为。[RFC 3927](https://datatracker.ietf.org/doc/html/rfc3927)[已证实文档]（标准）+ [推测]（相机行为）；phase‑1 实测该地址与电脑副地址 169.254.31.178 同网段即可通信。
- **Android 直连（无 DHCP）方案 A（推测，需真机验证）**：在系统以太网设置里给手机设静态 IP `169.254.31.180`、掩码 `255.255.0.0`（/16）、网关留空、DNS 留空（或任意），然后访问 `rtsp://169.254.31.179:554/h264_stream`。不要设 `255.255.255.0`（那是 /24；169.254.31.0/24 也可以吗？两端都在 169.254.31.x，/24 其实也能通；但按 RFC 3927 通常用 /16；按相机报告的 /16 匹配最稳）。**Android 系统是否接受 link‑local 地址作为静态配置因厂商而异，未验证**；若不接受，走方案 B/C。
- **方案 B（更稳）**：加一台有 DHCP 的小路由器/AP：手机接其 Wi‑Fi 或 USB 网卡，相机接 LAN 口，两端自动获同网段 IP（相机 DHCP 开启，phase‑1 显示 DHCP enabled）。此时不需要 Android 设静态 IP，也避开 `EthernetManager` 限制。缺点是多了设备。
- **方案 C**：用电脑/Studio 把相机改到常用私网段（如 192.168.1.0/24，视固件是否支持），手机静态设 `192.168.1.2/24` 同网段；或使用带 DHCP 的 USB‑C 网卡/扩展坞。注意相机原直连地址可能变化。
- **方案 D（无静态 IP 权限时）**：在原电脑上设 169.254.31.178/16 + 端口转发/热点共享给手机；或先用电脑采集，再用 Android 播放本地/局域网另一地址（不叫直连，只是绕路）。
- 若 Android 使用 `Network.bindSocket`/`bindProcessToNetwork`，绑定应在 IP 配置完成、`onAvailable` 之后；`bindProcessToNetwork(null)` 恢复。使用 Media3 时可能需在请求 RTSP 前切换到该网络（Media3 无逐 DataSource 绑定网络的公开简易 API；进程绑定是最直接路径，注意只影响本 App 的连接）。[推测/工程建议]

**最短路径（Android 原型）**：系统以太网设置里给手机静态 `169.254.31.180/16`（或接 DHCP 路由器）→ 打开 App → 申请 `TRANSPORT_ETHERNET` 并 `bindProcessToNetwork` → Media3 `RtspMediaSource.Factory().setForceUseRtpTcp(true)` → `rtsp://admin:<验证码>@169.254.31.179:554/h264_stream` → 播放。**其中“169.254 静态地址被 Android 接受”为 [推测]，是唯一未经实机验证的关键点。**

---

## 7. 仍无公开答案 / 需要实测的问题

1. **C6CN‑3B2WFR（V5.2.7）的 8000 端口到底实现哪套命令**：是否支持 pyEzvizApi 的 HikSDK 兼容客户端与 1067 CCD 读取/写入？是否和 LC1C 一样有 1067/3368？[未验证]
2. **Studio 的 CCD → Day Night Switch 实际发的命令/字段与 mode 数值**（0/1 语义、Day/Night 的数值），以及 Studio 是否也走 1067 CCD？[推测/未验证]
3. **HCNetSDK 错误 41 在 Studio 环境下的根因**（官方无排查页）；用同包 32 位库能否登录？C6CN 是否在 HCNetSDK 官方支持范围？[未验证]
4. **C6CN 的 RTSP 子码流 URL/参数**（官方只写“双码流”）；是否可独立于主码流设置分辨率/帧率。[未验证]
5. **C6CN 官方 ONVIF 清单的完整性与版本**：官方 FAQ 抓取不完整；C6CN 是否有某个固件曾支持 ONVIF、是否可经客服开通？[未验证]
6. **EZVIZ 官方是否隐藏了 LAN 日夜 API**（EZOpenSDK / EZHCNetDeviceSDK 未见公开文档；SDK 二进制里的未公开方法需授权与合规评估）。[未验证]
7. **账号注销后 LAN Live View / Studio 高级配置是否仍可独立工作**；设备解绑/移除的官方步骤。[推测]
8. **旧手机号已不可用时的账号改绑/找回官方路径**（FAQ 只写向旧联系方式发验证码）。[无公开答案]
9. **Android 手机（目标机型）是否接受 169.254.31.180/16 静态 IP**；哪些 USB‑C 网卡/扩展坞即插即用；`TRANSPORT_ETHERNET` 是否被系统正确上报。[未验证]
10. **VIGI C440I**：是否在目标区域“OpenAPI 支持清单”；`setDayNightMode("night")` 是否真正驱动 IR‑CUT 与 IR LED；是否需要特定硬件版本；HTTPS 证书形态。[未验证]
11. **VIGI C420I/C430I/C440I 之外还有哪些 VIGI 型号在清单里**（清单页只抓到导航）；VIGI C440‑W 等 Wi‑Fi 型号是否也有 OpenAPI。[未验证]
12. **Hikvision ISAPI `ircutFilter` 在目标固件/区域 SKU 上是否可用及字段差异**；ONVIF Imaging 是否可写；所需权限。[未验证]
13. **Dahua `DayNightColor` 的正确枚举与 profile 选择**（社区文档冲突）。[未验证]
14. **HCNetSDK Android 的正式授权价格/流程、个人自用是否被许可**；arm64‑v8a 包是否包含全部所需 so。[未验证]
15. **Reolink 是否有官方或可依赖的强制 IR‑CUT API**；Baichuan 的 `IrcutMode: ir` 实际语义。[未验证]

---

## 8. 给项目的建议（按成本/风险排序）

1. **短期（不换机、不承诺自动化）**：保留 phase‑1 路线——Studio 手工 Day/Night/Auto/Schedule + RTSP 取流；把“日夜切换”视为人工操作，记录为产品限制。不要对外宣称 C6CN 支持 ONVIF/ISAPI。
2. **低成本技术验证（下一步可做，只读优先）**：用 pyEzvizApi 的纯 Python HikSDK 客户端对 C6CN 的 8000 做**只读**探测（或先发 `NET_DVR_GetDVRConfig` 1067 读取），看是否存在 HikSDK 响应与 CCD 记录。若可读，再评估写（必须设备所有者许可并记录初始值）。同时用 Studio 自带全套 32 位库在隔离环境复测 `NET_DVR_Login_V30`，确认 41 是否只是库/环境问题。→ 若其中任一路打通，可考虑沿用 C6CN；否则不要继续投入。
3. **换机（如果必须“程序化强制 IR‑CUT + 离线 + 有线”）**：优先验证 **VIGI C440I（固件 ≥2.2.0，OpenAPI 开启）**，按 §4.2 验 `setDayNightMode` 的实际画面/IR 灯效果；其次选 **Hikvision DS‑2CD1023G0E‑I**（ISAPI，实测 ONVIF 作备选）。购买前核对支持清单/区域 SKU/权限，验收不过则换。Dahua 作为第三；Reolink 不优先。
4. **Android**：Media3 + `setForceUseRtpTcp(true)` + Digest；以太网 `Network` 显式绑定；IP 配置交给系统设置或 DHCP 路由器；`169.254.31.180/16` 作为首选直连配置，先在一台真机上验证。App 不要尝试申请改 IP 的权限或依赖隐藏 API。

---

## 9. 关键来源索引（全部访问于 2026-12-29）

- 官方规格/FAQ：萤石商城 C6CN（[9079](https://www.ys7.com/item/9079.html)）、[EZVIZ C6CN 国际页](https://www.ezviz.com/product/c6cn/1423)、[C6CN 法国页](https://www.ezviz.com/fr/product/C6CN/22021)、[日夜模式说明](https://service.ezviz.com/mobile/questions/answer?id=617980)、[ONVIF 支持 FAQ](https://support.ezviz.com/faq/article/Whether-EZVIZ-devices-support-ONVIF-protocol)、[LAN Live View](https://support.ezviz.com/faq/article/How-to-use-LAN-Live-View)、[Studio 高级配置](https://support.ezviz.com/faq/article/How-to-visit-the-Advanced-Settings-of-EZVIZ-Studio)、[删除账号](https://support.ezviz.com/faq/article/How-to-delete-my-EZVIZ-account-permanently)、[改绑手机/邮箱](https://support.ezviz.com/faq/article/How-can-I-change-mobile-number-or-email-address-in-EZVIZ-account)
- 开放平台：`device_ICR_DSS`（[GET](https://open.ezviz.com/help/5028) / [PUT](https://open.ezviz.com/help/5029)）、[键值对查询](https://open.ezviz.com/help/2289)、[统一设置](https://open.ezviz.com/help/2290)、[SDK 概述](https://open.ezviz.com/help/4366)、[Android 发布日志](https://icnopen.ezviz.com/help/33)、[常见问题](https://open.sq.ys7.com/help/22)、[旧 Android API 包](https://icnopen.ezviz.com/doc/zh/android/com/videogo/openapi/package-summary.html)
- 第三方反向工程：[pyEzvizApi](https://github.com/RenierM26/pyEzvizApi)、[ezviz-ptz](https://github.com/mabbas007/ezviz-ptz)、[Hik‑Cloud LAN 文档](https://pic.hik-cloud.com/opencustom/apidoc/online/open/0487db180b9a4cabb442ee2a2ba5e3b0.html)、[cctv-database C6CN](https://www.cctv-database.com/camera/ezviz-c6cn/)、[CCTV Planner EZVIZ](https://cctvplanner.io/rtsp-url/ezviz)
- HCNetSDK：[NET_DVR_Login_V30](https://open.hikvision.com/hardware/definitions/NET_DVR_Login_V30.html)、[NET_DVR_GetLastError](https://open.hikvision.com/hardware/definitions/NET_DVR_GetLastError.html)、[HIKMICRO 下载中心](https://www.hikmicrotech.com/en_us/support/download-center/tool/)、[ipcamtalk 41 线程](https://ipcamtalk.com/threads/hcnet-developers-out-there-im-trying-to-remotely-config-my-camera-but.60079/)、[另一 41 线程](https://www.ipcamtalk.com/threads/hikvision-ds-k2600-device-net_drv_login_v40-return-error-code-41-net_dvr_allocresource_error.49523/)
- ONVIF/Hikvision ISAPI：[ONVIF Imaging Service Spec](https://onvif.github.io/specs/doc/Imaging.xml)、[PDF](https://www.onvif.org/specs/srv/img/ONVIF-Imaging-Service-Spec.pdf)、[Feature Discovery 21.12](https://www.onvif.org/wp-content/uploads/2022/07/ONVIF_Device_Feature_Discovery_Specification_21.12.pdf)、[Imaging Test Spec 17.01](http://staging.onvif.org/wp-content/uploads/2017/02/ONVIF_Imaging_Test_Specification_17.01.pdf)、[DS‑2CD1023G0E‑I](https://www.hikvision.com/africa/products/IP-Products/Network-Cameras/value-series/ds-2cd1023g0e-i/)、[Terraform ircut_filter](https://registry.terraform.io/providers/TwelveNights/hikvision/latest/docs/resources/ircut_filter)、[heldar-kernel DayNightConfig](https://docs.rs/heldar-kernel/latest/heldar_kernel/services/camera_config/types/struct.DayNightConfig.html)、[hikvision_isapi issue #2](https://github.com/JoshADC/hikvision_isapi/issues/2)
- 替代：[VIGI C440I](https://www.vigi.com/en/business-networking/vigi-network-camera/vigi-c440i/)、[VIGI OpenAPI FAQ](https://www.vigi.com/us/support/faq/5198/)、[VIGI OpenAPI 文档 V1.3](https://static.tp-link.com/upload/manual/2026/202607/20260715/VIGI%20IPC%20Open%20API%20DocumentV1.3.pdf)、[VIGI 支持清单](https://www.tp-link.com/en/vigi-open-api/product-list/)、[VIGI C440I 固件](https://www.vigi.com/en/support/download/vigi-c440i/)、[Dahua IPC‑HFW1230S1‑A‑S5](https://www.dahuasecurity.com/id/products/All-Products/Network-Cameras/Lite-Series/2-MP/IPC-HFW1230S1-A-S5=S5)、[Amcrest HTTP API PDF](https://github.com/rroller/dahua/files/6724391/Amcrest%2BHTTP%2BAPI%2B9.2020.pdf)、[rroller/dahua #687](https://github.com/rroller/dahua/issues/687)、[RLC‑820A](https://business.reolink.com/product/rlc-820a/)、[Reolink 支持表](https://support.reolink.com/articles/900000617826-Which-Reolink-Products-Support-CGI-RTSP-ONVIF/)
- Android：[Media3 RTSP](https://developer.android.com/media/media3/exoplayer/rtsp)、[NetworkCapabilities](https://developer.android.com/reference/android/net/NetworkCapabilities#TRANSPORT_ETHERNET)、[Network.bindSocket](https://developer.android.com/reference/android/net/Network#bindSocket(java.net.Socket))、[ConnectivityManager](https://developer.android.com/reference/android/net/ConnectivityManager)、[VIGI 手机直连 FAQ 4694](https://www.vigi.com/en/support/faq/4694/)、[ethcfg](https://github.com/rambo7750973/ethcfg)、[AOSP EthernetManager](https://android.googlesource.com/platform/frameworks/base/+/240fe528117c4a07399baa8010d0f98807b62782/core/java/android/net/EthernetManager.java)、[RFC 3927](https://datatracker.ietf.org/doc/html/rfc3927)
