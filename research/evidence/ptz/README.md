# PTZ（上下左右云台角度控制）实测结论 — CS-C6CN-3B2WFR（V5.2.7）

**结论：支持纯本地 8000 端口 PTZ 控制，四个方向均真实转动且停止指令一次生效，不依赖云端/互联网。** 与日夜切换、水印开关完全独立，不影响正在进行的 RTSP 预览/录像会话。

## 已验证的线上报文格式（与 Kotlin 集成直接对应）

- **命令 ID**：`0x030203`（SDK `NET_DVR_PTZControlWithSpeed_Other` 对应的 8000 端口命令）。
- **Frame header**：
  - `total` = 44（16 字节头 + 28 字节 body）
  - `family` = **`0x63000000`**（注意：配置类命令用 `0x63000002`，PTZ 用 `0x63000000`）
  - `field8` = `authWord(sessionId, authSeed, 0x030203, challenge, addendDelta = 0, maskSeed = 6 个零字节)`（即 pyEzvizApi `mask_seed=00*6`、`addend=session_word`）
  - `field12` = `0x030203`
- **Body（28 字节）**：`ipWord(localIp)`（4B，倒序 IP）+ `sessionId`（4B）+ **8 个零字节** + `u32be(channel=1)` + `i32be(signedCmd)` + `u32be(speed)`（共 12B tail）。
- **方向码与停止码**：
  - 上 `TILT_UP` = 21，下 `TILT_DOWN` = 22，左 `PAN_LEFT` = 23，右 `PAN_RIGHT` = 24（HCNetSDK.h 宏定义 + 实测确认）。
  - 速度 `speed`：1–7（实测用 4 合适）。
  - **START**：`stop=false`，`signedCmd = cmd`（如左转 `00000017`）。
  - **STOP**：`signedCmd = -(cmd + 1)`（左转停 `-24` = `0xFFFFFFE8`，右转停 `-25`，上仰停 `-22`，下俯停 `-21`）。
- **ACK**：开始和停止均返回 16 字节头 `Hdr(total=16, field4=1, field8=1, field12=0)`（Java 实测四方向 START/STOP 各一次全部 `(16,1,1,0)` 通过）。
- **会话复用**：单次登录得到的 `session` 可在多条独立的控制 TCP 连接上连续使用（Java 测试中同一 session 跨约 20 秒、十几次 START/STOP 全部成功），与 App 内水印/日夜控制一样按「新 socket 写一帧读应答后关闭」即可。

## 测试方法与踩坑

1. `sdk_win_logo_probe.py` 式 `adb shell nc` 管道中继对二进制持久流不稳定（登录偶发超时/RSA 解密失败、空闲断流）。直接用 `app_process` 在手机本机跑 Java + 原生 `java.net.Socket` 最稳：首登一次成功，`authWord` 自检向量 `f9bdf25b` 与 Kotlin 单测向量一致。
2. 官方 SDK 抓包：`sdk_ptz_bridge_probe.py` + `sdk_ptz_trace.jsonl`，确认 `0x63000000` family、44 字节帧长、8 零字节 body 前缀、`-(cmd+1)` 停止编码。SDK 测试中 DOWN 一次 err=9 是中继桥 15 秒空闲超时误关连接所致，非相机不支持。
3. 最终干净验证：`tools/java_ptz/PtzTestMain.java` 经 `tools/run_java_ptz_test.py` 编译成 DEX 推送到手机执行，四方向 1.5s 运动后截图、反向回位，运动截图都在电机仍在转动时抓取。

## 物理位移证据（水壶盖位置跟踪）

水壶黄绿盖质心坐标（x, y，画面 2608×1200）：
- 起点 `jptz_base.png`：`(1220, 637)`
- 左转 cmd=23 `jptz_left_moving.png`：`(1776, 594)`（瓶盖右移约 556px → 镜头左转）
- 左转停止后 `jptz_left_stopped.png`：`(2220, 530)`
- 右转 cmd=24 `jptz_right_moving.png`：`(1745, 636)`（瓶盖左移 → 镜头右转）
- 右转停止后 `jptz_right_stopped.png`：`(1191, 692)`（x 回到与起点仅差 ~29px，证明左右往返可控且回程接近原点）
- 上仰 cmd=21 `jptz_up_moving.png`：瓶盖 y 中心 `858`（相比右转后 `692` 下移，随后 `up_stopped` 完全移出下缘 → 镜头上仰）
- 下俯 cmd=22 `jptz_down_stopped.png`：瓶盖从画面下缘重新回到 `(1166, 802)`（物体上移 → 镜头下俯）

之后再做了一次 0.5s 上仰微调，最终取景 `jptz_final_check.png` 已回到桌面正常视野（时间/Logo 水印仍关闭）。

## App 内集成（v1.6.3-ptz / v1.6.4-ptz，已装主力机）

- `EzvizLegacyProtocol.kt`：新增 `PtzDirection`（UP 21 / DOWN 22 / LEFT 23 / RIGHT 24）、`EzvizPtzSession`、`openPtzSession`、`CMD_PTZ_CONTROL = 0x030203`、`PTZ_FRAME_FAMILY = 0x63000000`、`buildPtzBody`、`ptzSignedCommand`（STOP = `-(cmd+1)`），鉴权 `authWord(..., addendDelta = 0, maskSeed = ByteArray(6))`。离线单测 97 项通过（新增 PTZ 28 字节 body、停止码、鉴权向量 `0xa0b461ba`）。
- `HardwareFullscreenActivity.kt`：新增十字方向键 + 中间速度键（`速1`–`速7`，`PreferencesManager.getPtzSpeed()/savePtzSpeed()`，默认 4）。**按住转、松开停**：每次按下由后台 IO 协程顺序执行「取登录会话 → START（校验 ACK）→ 等待松开信号或 5 秒超时 → STOP（校验 ACK，最多 3 次重试）」；UI 松手只发非阻塞信号，不会与 START 交错；`ACTION_CANCEL`（手指滑出）、`onStop`、`onDestroy` 都会停止，START 失败会立即补发 STOP；`onStop` 额外用进程级 `saveScope` 兜底 `stopAllBestEffort` 防止进程退出遗留转动。
- **布局（v1.6.4-ptz，versionCode 10）**：方向键在**右下角**；其上方竖排「录制」，再上方「截图」（截图在上、录制在下、两按钮都在方向键上方），均靠右（`marginEnd=24dp`）；底部居中 RGB/NIR/AUTO 不受影响。截图见 `app_ui/ptz_pad_layout_strip.png`。
- **主力机 UI 实测（v1.6.4-ptz）**：初始状态「云台：按住转动」、速度键 `速4`；点速度键 `速4→速5→速4` 正常；按住左方向键 1.5 秒画面 MAD 52.19（确实转动）→ 松开后状态「云台已停止（松开）」，随后 1.5 秒间隔两帧 MAD 3.01（已停稳；右方向测试期间画面内有人手移动导致 MAD 偏高，背景货架位置未变，状态同样为已停止）；上/下/右按键均正常触发并停止。
- **v1.6.5-ptz 布局调整（versionCode 11）**：方向键保持右下角；截图（上）/录制（下）移到方向键左侧竖排；AUTO/RGB/NIR 移到原截图录制所在右侧列，竖排从上到下 AUTO → RGB → NIR（各 110dp 宽）。同时修复方向键容器被长状态文字撑宽的漂移问题：`ptzPadContainer` 固定宽度 146dp（438px，density 3.0），状态栏单行限宽，错误状态文案缩为「云台异常，请重试」（详情仍走 Toast）。实测相对位置：`fullscreenPlayerView` x=238..2371；pad [1861,643..2299,1158]；截图 [1501,846..1831,990]；录制 [1501,1014..1831,1158]；模态列 [1969,145..2299,613]（AUTO/RGB/NIR 依次）；全部校验通过。截图 `app_ui/ptz_pad_layout_v165.png`。
- 说明：曾出现 `header=(16,14,14,0)` 的启动失败，是手机 `eth0` 暂时无 IP/相机暂未就绪期间（随后网络恢复，App 与原生 Java 测试均恢复 `(16,1,1,0)`，按住左转 MAD 54.89、松开即停、AUTO 回读 2 成功）。另外新增 `app/src/debug/AndroidManifest.xml` 仅 debug 构建导出预览页，方便 `am start` 直接做 UI 布局验证（release 仍 `exported=false`）。
- APK（v1.6.5-ptz）：`PocketStream-EZVIZ/dist/PocketStream-EZVIZ-1.6.5-ptz-zh-arm64-debug.apk`，SHA-256 `1ecfd14812f7912edd720b10f2ef4575ab38a28c6f60a838824506c6626c2f9e`（`97` 单测通过）。
- 自动化验证脚本：`research/tools/verify_ptz_buttons.py`（按 resource-id 定位方向键，`input swipe x y x y ms` 模拟按住/松开，帧差判断停止）。

## 集成到 App 的建议

在 `EzvizLegacyProtocol` 增加 `ptzControl(host, localIp, code, direction, start/stop, speed, ...)`（复用单次 login 的 session、上述 `0x63000000` body/auth 规则），全屏预览页加十字方向键：**按住开始转、松开立即 STOP**；触摸取消（ACTION_CANCEL）/`onPause` 也必须发 STOP，并加单次按压最大时长保护（如 5 秒自动 STOP），防止按键松开丢失导致电机持续旋转。
