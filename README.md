# get-cmotb — EZVIZ CS-C6CN-3B2WFR 本地采集工具与协议研究（Android）

便携式 RGB–NIR 跨模态单目标跟踪（CMOTB）数据采集工程：Android 手机通过 USB‑C 转 RJ45 网口直连萤石 CS‑C6CN‑3B2WFR，**完全离线**完成硬解预览、原始码流录像、真实日夜模态切换、OSD 水印开关与云台（PTZ）控制，并附带完整的本地 8000 端口协议研究、验证脚本与历史原型。

> 所有协议均在这台自有相机（固件 **V5.2.7 build 200109**）上实测得到，仅依赖相机本地协议，**不需要电脑、路由器、互联网或萤石云账号**。本文档与仓库不包含任何设备验证码、密码、流令牌或云 API 凭据；请使用自己相机标签上的设备验证码。
>
> 仓库中不包含个人室内画面/录像（已剔除所有测试截图、录像等含隐私的媒体文件，仅保留文本/JSON/CSV 级协议证据）。

## 下载 / Release

- **GitHub Release**：[`v1.6.5-ptz`](https://github.com/KouirWu/get-cmotb/releases/tag/v1.6.5-ptz)
- **完整打包 zip**（65.13 MiB，含本仓库全部内容与 APK）：[`get-cmotb-release-20261230.zip`](https://github.com/KouirWu/get-cmotb/releases/download/v1.6.5-ptz/get-cmotb-release-20261230.zip)
  - SHA‑256：`33e6186d006ae5ad1337d0571c8192ab7732e391f305f8ff0cbeb0f0fb581356`

## 目录一览

| 目录 | 内容 |
|---|---|
| [`PocketStream-EZVIZ/`](PocketStream-EZVIZ/) | **最终可用 Android App**（基于 PocketStream 的 GPL‑3.0 衍生版）：Media3 硬解预览 + 硬解直录（H.264 码流直拷贝到 MP4）/ VLC 备用录像、真实本地 RGB/NIR/AUTO 日夜切换、时间/Logo 水印开关、右下角十字云台方向键。源码 + 最新 APK。详见其 [README](PocketStream-EZVIZ/README.md)。 |
| [`CMOTB-Capture/`](CMOTB-Capture/) | 早期原型（Kotlin + Jetpack Compose Android 采集 App + 质量校验工具 + 文档/测试）。保留作为设计演进与数据格式/测试参考；功能以 `PocketStream-EZVIZ` 为准。详见其 [README](CMOTB-Capture/README.md)。 |
| [`EZVIZ-CMOTB-Capture/`](EZVIZ-CMOTB-Capture/) | 早期 Python 探针、FPS/日夜切换/过渡帧试验脚本与阶段报告（文本记录与 CSV）。 |
| [`research/`](research/) | 本地协议研究报告 [`REPORT.md`](research/REPORT.md)、`tools/` 可复用验证脚本（Python / Java）与 `evidence/` 文本级抓包/JSON/日志证据。 |
| [`HANDOFF_FOR_CODEX.md`](HANDOFF_FOR_CODEX.md) | 早期原型阶段的工程交接记录（历史背景，部分结论已被 `PocketStream-EZVIZ` 的后续工作推进）。 |

## 最新安装包

- **APK**：[`PocketStream-EZVIZ/dist/PocketStream-EZVIZ-1.6.5-ptz-zh-arm64-debug.apk`](PocketStream-EZVIZ/dist/PocketStream-EZVIZ-1.6.5-ptz-zh-arm64-debug.apk)
- 版本：`versionCode 11` / `1.6.5-ptz`，`arm64-v8a`，`minSdk 26`（Android 8.0+），中文界面
- SHA‑256：`1ecfd14812f7912edd720b10f2ef4575ab38a28c6f60a838824506c6626c2f9e`
- 已在 REDMI K100 Pro Max（Android 17，arm64‑v8a）真机验证：硬解预览 0.40 s 级延迟、硬解直录、RGB/NIR/AUTO 真实切换、时间/Logo 水印开关、PTZ 按住转动/松开停止。
- 安装：`adb install -r PocketStream-EZVIZ/dist/PocketStream-EZVIZ-1.6.5-ptz-zh-arm64-debug.apk`
- 使用前在手机设置中开启「个人热点 → 以太网络共享」，让手机 `eth0` 获得 `10.136.48.x/24`，相机通过网线接入同一网段；在 App 设置页填写**设备验证码**（仅保存在本机加密存储，不上传）。

## 本地 8000 端口协议要点（CS‑C6CN‑3B2WFR / V5.2.7）

旧版固件在 8000 端口使用无密码种子的 128 字节 RSA 挑战登录（`primary=HMAC‑MD5(challenge, "admin")`，`secondary=HMAC‑MD5(challenge, 验证码)[:16]`）。控制帧为 16 字节头 + body，鉴权字为四轮 AES‑128 折叠 + session 相关加数。已验证能力：

| 能力 | 命令 | 说明 |
|---|---|---|
| 日夜/成像模态 | `GET 0x111096` / `SET 0x111095` | 142/152 字节相机参数记录，模态字节偏移 72：`0=RGB(白天)`、`1=NIR(夜晚)`、`2=AUTO`。每次读‑改‑写‑回读校验。 |
| 时间水印（右下角） | `GET 0x110010` / `SET 0x110011` | `NET_DVR_PICCFG` 1968 字节记录，大端 u32 `dwShowOsd` 位于 `0x78C`。 |
| Logo 水印（左上角） | `GET 0x113023` / `SET 0x113024` | 36 字节 `NET_DVR_LOGO_OVERLAYCFG`，`byEnable` 位于 byte 4。 |
| 云台 PTZ | `0x030203`（family `0x63000000`） | body=`ipWord+sessionId+8×00+u32(channel)+i32(signedCmd)+u32(speed)`；方向码 上21/下22/左23/右24，速度 1–7；停止码 `-(cmd+1)`（如左转 23 停止为 -24）；鉴权零掩码 + addend=session word。 |

详细推导、抓包证据与踩坑记录见 [`research/REPORT.md`](research/REPORT.md) 与 [`research/evidence/`](research/evidence/README.md)（若存在）。脚本位于 [`research/tools/`](research/tools/)，例如：

- `legacy_client.py`：纯 Python 协议客户端（登录、1067/1068、OSD/PICCFG/LOGO）。
- `sdk_win_logo_probe.py` / `sdk_ptz_bridge_probe.py`：用官方 Win64 HCNetSDK 经手机中继抓包验证线上命令号。
- `java_ptz/PtzTestMain.java` + `run_java_ptz_test.py`：手机本机 `app_process` 原生 Socket 验证 PTZ 四方向与运动截图。
- `verify_watermark_switches.py` / `verify_ptz_buttons.py` / `verify_layout_v165.py`：基于 `uiautomator` 的 App 界面自动化回归。
- `png_shift.py` / `analyze_mp4_switch.py`：依赖无关的 PNG 轮廓位移测量与录像帧分析。

## 软件许可与声明

- `PocketStream-EZVIZ/` 是 RustRunner/PocketStream 的 **GPL‑3.0** 衍生版，遵循其 `LICENSE`；其余原型/脚本为同项目原创代码。
- 本项目为非官方研究工具，与萤石/海康威视无关；协议细节基于自有设备与合法凭据的互操作研究，可能随固件升级变化，换型号/固件需重新验证。
- **研究诚信**：不支持也不提供软件灰度伪装 NIR、补帧/删帧、用模拟画面冒充真机等做法；所有模态切换/云台/水印操作均由相机本地执行，并在 App 中回读确认。
