# 萤石 RGB–NIR 采集项目

当前阶段是 `CS-C6CN-3B2WFR` 的 Windows 局域网通信检测。检测器读取端口、接口能力及短视频样本。设备配置写入、60 秒录像、模态切换和 Android 部署属于后续实机阶段。

## 接入摄像机

1. 用原装适配器给相机供电。将相机 RJ45 口接到路由器 LAN 口，或者通过手机「萤石云视频」把相机连到该路由器的 2.4 GHz Wi-Fi。
2. 让电脑也连接同一台路由器，打开路由器的 DHCP 客户端列表，记下相机的 IPv4 地址。也可用同一局域网的萤石工作室在「设备管理」里发现设备。
3. 将局域网 IP 告知协作者即可开始初查。设备验证码或密码请在本机终端输入。萤石官方的局域网预览说明将默认用户名记为 `admin`，此设备的实际账户以本机配置为准。 [萤石局域网预览说明](https://support.ezviz.com/zh-cn/faq/article/How-to-use-LAN-Live-View)

## 运行检测

在本项目目录打开 PowerShell。把示例 IP 换成相机的真实地址。

```powershell
.\.venv\Scripts\python.exe .\probe_camera.py 192.168.1.50 --output .\results\discovery.json
```

需要鉴权时，在本机 PowerShell 中启用密码隐藏输入。

```powershell
.\.venv\Scripts\python.exe .\probe_camera.py 192.168.1.50 --prompt-auth --output .\results\authenticated.json
```

也可用 `--env-auth` 读取当前进程环境中的 `EZVIZ_CAMERA_USER` 和 `EZVIZ_CAMERA_PASSWORD`。诊断报告只保存筛选后的状态、设备字段和视频统计。RTSP 连接参数保留在 Python 进程内存中，不传给外部命令。

本机 `.venv` 使用 Python 3.12 和工作区已有的 PyAV 19.0.2。转移到另一台电脑时，可重新创建虚拟环境并安装依赖。

```powershell
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install av==19.0.2
```

## 如何读报告

- `tcp_ports` 区分连接建立、拒绝、超时与权限或网络错误。端口开放后还需检查应用层协议。
- `checks` 记录 ONVIF 和 ISAPI 的查询、状态和可见的 HTTP 认证挑战。HTTPS 沿用系统证书校验。ONVIF 首轮测试 Media 1，记录设备是否另行通告 Media 2。
- `onvif` 与 `isapi` 保存可读的型号、固件和码流字段。ONVIF 只在能从同一 IP 的 Media 服务取到视频源令牌时查询 Imaging。若设备通告其他地址，通过 `rtsp_uri_on_target` 等字段判断该地址是否被纳入本次检测。
- `rtsp` 的 `video_decoded` 表示短样本可解码。`declared_fps` 来自流声明，`sample_pts_fps` 根据短样本的帧 PTS 估计，二者都不能替代 60 秒连续录像的验收。
- `advertised_ir_cut_filter_modes` 表示设备通告的 ONVIF 选项。滤光片的真实动作、近红外成像和切换时视频连续性需要结合实机观测验证。

准备结果见 [阶段一兼容性报告](phase1-report.md) 和 [本地验证日志](local-verification.log)。

