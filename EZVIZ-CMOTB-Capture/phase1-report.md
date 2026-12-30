# CS-C6CN-3B2WFR 阶段一兼容性报告

**已通过萤石工作室完成电脑端日夜切换与连续录像联合测试。** 实机型号为 CS-C6CN-3B2WFR，固件 V5.2.7 build 200109。同一段约 84 秒的 RTSP 录像保留了白天→夜晚→白天的成像变化及过渡帧。滤片机械位移和光谱响应仍缺独立现场验证。 [完整实测记录](results/transition-20261229-221951-391267/readme.md)

**帧率提升测试已完成。** 1080p Full Frame、720p Full Frame、1080p Full Frame 强制白天三种条件均实测约 14.99 fps。当前配置没有实现 25/30 fps，原参数已恢复。 [帧率调查](fps-investigation.md)

## 有线实测

- 电脑有线网卡以 100 Mbps 建立链路，静态 IPv4 为 192.168.1.100/24。相机通过 SADP 回报激活状态、DHCP 开启，直连地址为 169.254.31.179/16。这个地址可能在重启或换网后变化。
- 临时在电脑有线网卡添加 169.254.31.178，使 Windows 能连接相机。网段匹配后，显式绑定副地址测试，TCP 554、8000 可连接，80、443、8899 被拒绝。测试结束移除副地址，有线接口恢复到 192.168.1.100。下次直连取流需要电脑和相机地址匹配。
- TCP 554 上的 RTSP OPTIONS 返回 200，/h264_stream 的未认证 DESCRIBE 返回 401，并通告 Digest 和 Basic。用户在本机窗口输入凭据后，成功从 `rtsp://169.254.31.179:554/h264_stream` 解码 1920×1080 H.264 视频。在一个持续 60.032 秒的接收会话中解码 921 帧，按接收用时估计约 15.3 帧/秒。
- 预览记录为 0 个解码错误、0 个标坏帧、1 帧缺少 PTS、0 个检测到的非递增 PTS，最大检测到的相邻 PTS 间隔为 133.51 毫秒。此次只预览并保存统计，录像文件完整性与实际切换瞬间的帧连续性留待下一阶段。 [60 秒预览统计](results/preview-1798540582842934200.json)
- TCP 8000 上的 ONVIF 和 ISAPI 请求被重置。SADP 将 8000 报告为命令端口。后续在工作室的局域网高级配置中成功读取并设置了日夜模式。
- [无认证诊断结果](results/direct-inquiry.json)中的部分端口状态由未显式绑定源地址的测试记录为超时。以上逐端口结果采用显式绑定后的直接响应。

## 日夜控制与连续录像复测

- 再次测试有线端口时，554 和 8000 可连接，ONVIF 常见的 2020 端口未响应。萤石工作室 2.25.0.0 已通过发布者签名校验并安装到项目的测试目录。已在实机确认本地高级配置的 CCD → Day Night Switch 页面，提供 Day、Night、Auto、Schedule。 [萤石高级配置说明](https://support.ezviz.com/faq/article/How-to-visit-the-Advanced-Settings-of-EZVIZ-Studio) · [萤石日夜转换说明](https://service.ezviz.com/mobile/questions/answer?id=617980)
- 独立调用工作室随附的 32 位设备库，两次在登录阶段返回错误 41。第二次指定厂商文档说明的组件库路径，SDK 接受该路径，但登录仍返回 41。两次均未进入读取或设置相机参数的阶段。该错误表示 SDK 资源分配错误。 [厂商错误码](https://open.hikvision.com/hardware/definitions/NET_DVR_GetLastError.html)
- 保存并复解码了一段 150.015 秒的有线 RTSP 视频。H.264、1920×1080，2249 帧，约 15 帧/秒。未见坏帧、解码错误或时间戳断档。相邻时间戳间隔中位数约 66.71 毫秒，最大约 67.84 毫秒。会话起始先等到可用关键帧，之后持续保存同一会话。 [录像](results/transition-20261229-185541-729117/stream.mkv) · [录像统计](results/transition-20261229-185541-729117/report.json) · [逐帧数据](results/transition-20261229-185541-729117/frames.csv)
- 上述 150 秒视频是早期稳定取流对照。之后的工作室实测已完成模式回读和切换，结果见下。
- FFprobe 独立复查同样解出 2249 帧。MKV 保留视频的起始时间戳 4.002 秒，容器结束时间 154.024 秒，有效视频跨度约 150.02 秒。
- 最新的切换录像接收 83.828 秒，共 1252 帧，约 15 fps。在同一个 RTSP 会话中从电脑应用 Night、Day，分别回读成功。第 622 帧转为黑白，第 1199 帧恢复彩色。界面标记至画面变色分别约 1.915 秒和 21.104 秒，延迟包含界面与缓冲环节。切换期间无重连和解码错误，5 处相邻 PTS 间隔约为正常值的两倍。原模式 Auto 已恢复并回读，电脑临时副地址已清理。 [切换实测报告](results/transition-20261229-221951-391267/readme.md)

## 资料证据与现场验收

| 项目 | 已查到的资料 | 这台相机的实测状态 |
| --- | --- | --- |
| 硬件规格 | C6CN 系列官方列出 1080p、H.264、ICR 日夜转换、2.4 GHz Wi-Fi、RJ45、DC 5V/1A。完整型号的第三方规格也列出 RJ45、5V/1A 和日夜转换。 [系列官方规格](https://www.ys7.com/item/9079.html) · [完整型号规格](https://detail.zol.com.cn/1254/1253159/param.shtml) | 实测 V5.2.7 build 200109、1080p H.264、约 15 fps |
| 萤石局域网控制 | 官方给出手机局域网预览和萤石工作室高级配置的日夜切换步骤。官方还描述了自动红外切换的限频行为，不能据此推断本机主动切换的阈值。 [萤石日夜模式说明](https://service.ezviz.com/mobile/questions/answer?id=617980) | 工作室界面控制、Day/Night 回读与连续录像已通过。Auto 已恢复 |
| RTSP | GitHub 的 WebRTC 摄像机项目及 Agent DVR 的公开兼容资料记录了 C6CN 系列的 `/h264_stream` 候选路径。 [WebRTC 社区项目](https://github.com/truth/AlexxIT_WebRTC) · [Agent DVR 路径列表](https://www.ispyconnect.com/camera/ezviz) | 554 可连接，已认证解码 1080p H.264，约 15.3 帧/秒。子码流待测 |
| ONVIF | 萤石公布的型号和固件支持列表未列出 `CS-C6CN-3B2WFR`。ONVIF Imaging 规范定义 `IrCutFilter` 的 `ON/OFF/AUTO`，日间通常为 `ON`，夜间通常为 `OFF`。 [萤石 ONVIF 清单](https://support.ezviz.com/faq/article/Whether-EZVIZ-devices-support-ONVIF-protocol) · [ONVIF Imaging](https://www.onvif.org/specs/srv/img/ONVIF-Imaging-Service-Spec.pdf) | 未取得 `GetServices`、`GetImagingSettings` 或 `GetOptions` 响应 |
| ISAPI | 海康公开资料有设备信息、视频和图像能力查询。萤石 C6CN 官方规格列的是萤石私有协议，当前缺少该型号实现 ISAPI 的证据。 [海康 ISAPI 开发指南入口](https://tpp.hikvision.com/download/) · [设备信息查询示例](https://www.hikvision.com/content/dam/hikvision/vn/webinar/Thang3_Hikvision_Tich_Hop_He_Thong_Overview-of-3rd-Party-Integration.pdf) | 只读请求已实现；等实机返回 XML 再决定可用字段 |
| 海康 HCNetSDK | `NET_DVR_DAYNIGHT` 定义了日夜转换字段。 [海康 SDK 结构体](https://open.hikvision.com/hardware/structures/NET_DVR_DAYNIGHT.html) | 独立调用工作室 DLL 登录返回错误 41，工作室本身可成功操作 |
| 萤石 OpenSDK | Windows OpenSDK 有授权预览和回放文档，所述取流流程涉及萤石开放平台 `AccessToken`。本次未查到该型号的离线日夜控制接口。 [萤石 OpenSDK 文档](https://open.ys7.com/help/47) | 留作标准本地接口无法取流时的合法备选 |

## 本地验证

- Python 3.12.4 x64 独立虚拟环境已创建。PyAV 19.0.2 可导入，FFmpeg 与 ffprobe 9.0.2 可运行。
- 模拟响应验证了 ONVIF SOAP 鉴权错误和读取流程、媒体与成像配置解析、ISAPI 字段、非目标地址过滤及超时状态处理。
- 本地合成 H.264 短视频解出 20 帧，分辨率 160×96，PTS 计算帧率 10 fps，未发现缺失或逆序 PTS。该测试只验证程序的解码统计逻辑。

依据见 [本地验证日志](local-verification.log)。真实设备结果将由检测器输出到 `results/`。

## 实机验收顺序

1. 接入局域网并取得相机 IPv4 后，运行无认证检测，记录实际开放的 TCP 端口和协议响应。需要鉴权的读取通过本机输入相机凭据。
2. 确认可解码的原始码流及主/子码流参数后，录一段至少 60 秒的原始码流，核查时间戳、异常帧、断流和文件完整性。
3. 有可读取的日夜模式配置后，保存初始状态。每次设备配置写入前获取明确许可，再验证机械滤光片、近红外反射和补光。设备反馈时间与真实画面变化分别测量，无法确认的起止帧留空。
4. 最后在一个持续录像会话内验证 RGB→NIR 和 NIR→RGB，核查帧连续性并在测试结束时按许可恢复原始设置。以实机证据决定 Windows 原型的控制与取流实现。

