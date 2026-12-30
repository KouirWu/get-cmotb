# CMOTB Capture APP 使用说明

> 版本：0.1.0-debug（科研采集工具原型）
> 包名：`org.cmotb.capture`
> 适用：Android 8.0（API 26）及以上；目标 API 35。
>
> **先看真实性边界**
> - 当前 F012 版本已通过本地构建与 **230 项 JVM 单测**，并在 **realme RMX3560（Android 14 真机）** 上用 F012 + 合成 mock RTSP + `TEST ONLY` 完成安装、竖屏/短横屏预览、录制 18.67 s、停止保存与 `validate/verify` 校验（**不是相机验收**，见 `docs/real-device-test-report.md` §1.5、`evidence/tests/real-phone/`）。**尚未在真实 Android 手机 + CS-C6CN + USB 以太网组合上完成端到端验收**；真实以太网绑定、真实 401 Digest、1920×1080 手机端码流等仍需按 A–J 逐项实测。
> - 当前对 CS-C6CN-3B2WFR **没有已证实的程序化 IR-CUT / 模态切换通道**。预览页的 RGB / NIR / AUTO 按钮只记录 `NOT_SENT_UNSUPPORTED` 的请求事件，不会向相机发送命令，实际模态保持“未确认”，但**不会中断正在进行的录像**。“自动切换”页只做计划校验与预览，“启动 AUTO 录像”禁用。
> - 本指南描述的是本版本的实际行为与预期操作流程；任何“连接成功/录像正常/切换成功”的结论都必须以真实设备测试记录为准，不能用 mock 结果替代。真机 mock 联调只能证明 App 层链路，不能证明本相机在手机上可用。

## 1. 文件与安装

- APK（若已构建）：`CMOTB-Capture/dist/CMOTB-Capture-v0.1.0-debug.apk`；校验值见同目录 `SHA256SUMS.txt` / `dist/README.md`。
- 也可从 `CMOTB-Capture/android/app/build/outputs/apk/debug/app-debug.apk` 获取构建产物（debug 签名，仅调试/实验使用，不是发布签名）。
- 安装方式（手机开启 USB 调试后）：

  ```powershell
  adb install -r CMOTB-Capture\dist\CMOTB-Capture-v0.1.0-debug.apk
  ```

  也可以把 APK 传到手机后通过文件管理器安装（需允许“安装未知应用”）。不需要 Root、不需要 Google Play 服务、不需要联网。
- 首次启动会请求通知权限（Android 13+）。请允许：前台录制服务会使用通知提示正在采集。拒绝通知权限不会让 App 直接崩溃，但通知可能不可见；建议在系统设置中为 CMOTB Capture 打开通知。
- 录制期间 App 会申请保持屏幕常亮；请勿手动关闭屏幕或强制停止 App。停止录像后屏幕常亮标志会清除。

## 2. 采集前：有线网络与相机准备

正式采集只允许：摄像头、充电宝、手机、网线、Type-C 转 RJ45 转换器；不能依赖路由器、Wi-Fi 热点、电脑、互联网。

1. 按 `docs/networking-guide.md` 给摄像头供电并把网线接到手机以太网适配器。
2. 在手机系统设置中为以太网接口配置静态 IPv4。示例（仅设计示例，需按实际链路调整）：
   - 摄像头 `192.168.10.10`，手机 `192.168.10.20/24`
   - 直连默认链路本地时，常见相机地址为 `169.254.x.x`；本轮真实设备观察到 `169.254.31.179/16`。
3. 关闭手机 Wi-Fi 与移动数据，在系统“网络和互联网/以太网”中确认有线接口已获得 IPv4 且有路由。
4. 手机首次连接相机时，请使用你本人设备的**合法本地用户名或设备密码/验证码**。不要使用他人凭据，不要尝试暴力破解，不要修改设备序列号。

> 本 App 不需要也不依赖旧萤石云账号或互联网。相机默认 DHCP 状态、直连时自动分配的 169.254 地址、以及设置静态 IP 的能力已在第一阶段报告与网络教程中说明；如手机无法设置静态 IP，请按教程使用 USB 以太网适配器厂商工具或系统 Ethernet 设置完成，本 App 不会伪造网络配置成功。

## 3. 首次配置（设置页）

底部五个页签：**预览 · 自动切换 · 历史 · 设置 · 诊断**。首次使用请进入“设置”：

### 3.1 RTSP 连接（手动）

按顺序填写并点“保存设置”：

| 字段 | 说明 | 本设备参考 |
|---|---|---|
| 摄像机 IP | 直连相机地址，不带端口/路径 | 例如 `169.254.31.179` |
| RTSP 端口 | 1–65535 | 554（已实测开放） |
| 用户名 | 相机本地用户名 | 实际合法用户名；第一阶段使用过 `admin` 作为候选 |
| RTSP 密码（不回显） | 输入后只经 Android Keystore AES-GCM 加密存入应用私有存储；不回显、不写入日志、metadata 或 URL | 使用设备真实本地密码 |
| 流地址 / 路径 | 路径或完整 RTSP URL | `/h264_stream`（第一阶段实测可用） |
| 流类型 | 主码流 `MAIN` / 子码流 `SUB` | 本设备验证使用主码流；子码流路径未验证 |
| 期望分辨率 | UI 预期的对照值，不改变码流 | `1920x1080` |
| 目标帧率 | 仅用于时间戳/质量判定，不改变相机码流 | 15.0 fps（本设备实测约 14.99 fps） |
| 编码偏好 | AUTO / H.264 / H.265，只影响 SETUP 的 SDP 选择；录制永远直通原始码流，不重编码 | AUTO |

说明：

- “流地址 / 路径”若填写完整 `rtsp://user:pass@host:port/path`，凭据只用于本次解析，保存后不回显、不写入日志。若改用 IP/用户名/密码字段，请把流地址填成 `/h264_stream` 这类路径。
- 已保存密码不会回显；留空表示保留原密码；需要更换时输入新密码并保存；也可点“清除已保存密码”。
- 第一阶段观察到的相机固件为 V5.2.7 build 200109（型号 CS-C6CN-3B2WFR）；请在“固件版本（手工填写）”中据实填写，留空时 metadata 中该字段为 `null`，不会猜测。
- 采集上下文（摄像机型号、固件版本、目标类别、场景类型、采集人员编号、光照环境）会写入 `metadata.json`，请按实际实验填写。目标类别/场景标签也可在保存后于“历史”页修改。
- 保存路径固定为 app-specific external files 目录：`/sdcard/Android/data/org.cmotb.capture/files/CMOTB-Capture/dataset`（实际路径显示在“设置→存储与保存路径”和预览页底部）。不需要存储权限，不申请 `MANAGE_EXTERNAL_STORAGE`。Android 11+ 的文件管理器可能无法直接浏览 `Android/data`，请用“历史”页导出 zip，或通过 `adb pull` 取回。
- Debug 构建另有“联调测试通道（TEST ONLY）”：默认关闭，仅在未检测到以太网时允许回退系统默认网络连接 mock RTSP。**不得用于真实采集**；开启后界面和 metadata 都会标记 `TEST_ONLY_DEFAULT_NETWORK`。正式采集请保持关闭并连接以太网。Release 构建不包含该开关。

### 3.2 自动发现（实验性）

“设置”顶部的“自动发现设备”或预览页“自动发现”可进入发现页：

- 绑定以太网路由，对本地 `/24` 的 `554/TCP` 发 RTSP `OPTIONS` 探测；
- 同时尽力发送 SADP（UDP 37020）与 WS-Discovery（UDP 3702）探测；
- 发现结果可点“用此 IP 填入设置”。

注意：这些探测逻辑**未在真实手机/相机上验证**；SADP 报文按公开资料构造，不能保证本固件响应。若自动发现失败，请手工填写 IP（第一阶段已确认直连地址 169.254.31.179 可访问 554）。不要把“发现列表为空”当作相机一定不在线，也不要把“能 ping 通”当作 RTSP 可连接。

## 4. 连接与实时预览

1. 回到“预览”页。顶栏应显示：摄像机型号、IP、以太网状态（接口名/IP/前缀）、实际协商分辨率、接收 FPS、码率、手机剩余存储。
2. 点“连接相机”。App 只使用 `TRANSPORT_ETHERNET` 网络（不会把相机请求偷偷发到 Wi-Fi/移动数据）；若没有以太网网络，连接会报错并提示原因。调试时可在设置打开 TEST ONLY 联调用途，但正式采集禁止。
3. 连接过程：RTSP `OPTIONS → DESCRIBE → SETUP → PLAY`，RTSP over TCP 交织传输；支持 Digest（MD5、qop=auth 或兼容无 qop）与 Basic 挑战。DESCRIBE 后显示 H.264/H.265、分辨率与 SDP 信息。
4. 成功连接后可在预览区看到解码画面；顶栏 FPS/码率来自手机端最近 2 秒完整访问单元（access unit）的实测，不是相机标注或承诺值。分辨率取 SDP/码流实际值；若与“期望分辨率”不一致，请查看诊断/质量信息，不要强行当作 1080p。
5. 连接状态、错误、最近一次连接尝试的步骤和日志在“诊断”页；“断开”会停止连接并结束当前流；录像过程中不能重新连接（需先停止并保存）。
6. 如果预览解码失败，预览区会提示；**直通录像不依赖预览解码**，可在连接与码流正常时继续开始录像；请以保存结果与质量工具为准。

## 5. 开始、停止与保存

1. 连接成功并收到视频后，“开始录像”才可用。点击后进入录制状态：先等下一个 IDR 关键帧（最多约 15 秒）再开始写入；期间显示 `WAIT IDR`。若 15 秒内无 IDR 或没有有效帧，本次不会假装成功保存，而会按异常/不完整处理并给出提示。
2. 录制中预览区显示 `REC mm:ss` 与序列号；顶栏/控制区显示已写帧数。录制使用 `MediaCodec` 仅做预览、`MediaMuxer` 直通封装相机原始压缩码流（不二次编码、不加水印、不插帧、不删过渡帧、不屏幕录制）。
3. 点击“停止并保存”：App 结束录制并完成当前序列的 `video.mp4`、`metadata.json`、`switch_events.json`、`timestamps.csv`、`quality_report.json`、`capture.log` 写入，并重建 `dataset_index.csv`。完成后在“上次保存结果”卡显示序列号、帧数、时长、`integrity` 与 `data_quality_status`。
4. 正常序列编号从 `CM_000001` 递增；不得手工重命名/移动已有序列目录；如需重复使用编号，务必先通过“历史”页删除或完整备份。
5. 若网线断开、相机重启、码流超时/断流、存储不足或解码出现无法恢复的错误：App 应提示、尽量完成已接收有效数据的保存、记录异常并标记 `incomplete` / `needs_check`。**不完整的录像不会标为 normal/ok**。不过，这些异常路径尚未在真机验收，请保留 `capture.log` 并运行质量工具核验。
6. 录制期间建议：保持前台、不要旋转或切换系统页面之外的操作（应用内部旋转由 Activity 处理，引擎由 Application 持有）；保持屏幕常亮；确保手机剩余存储足够（开始前会检查）。App 不申请后台无约束自启；锁屏/系统杀进程等影响未验证。

### 5.1 序列目录与文件

固定保存到 `.../CMOTB-Capture/dataset/`：

```
CM_000001/
  video.mp4
  metadata.json
  switch_events.json
  timestamps.csv
  quality_report.json
  capture.log
dataset_index.csv
```

字段与空值语义以 `docs/data-format.md` 为准：无法自动确认的切换起止帧为 `null`，不得用命令时间冒充真实切换帧；`timestamps.csv` 区分源 PTS/DTS、相对时间、接收单调时钟；矩阵中源时间与手机接收时间不得混为相机曝光时间。若 `video.mp4` 异常、APP 崩溃或参数变化，`integrity`/`data_quality_status` 会反映；不要为了得到“ok”而手工修改质量字段。

## 6. 模态按钮与自动切换（当前设备的真实行为）

### 6.1 预览页的 RGB / NIR / AUTO

- 三个按钮始终位于实时预览页，录像期间也可点击，**不会主动停止当前录像、不会重连 RTSP、不会修改时间戳/删帧**。
- 当前设备 `CameraController.capability() = UNAVAILABLE`：按钮只生成一条“未发送”的模态请求事件，`response_status = NOT_SENT_UNSUPPORTED`，请求模态会显示为“请求模态”，而“实际确认模态”保持“未确认”，`verified_switch_count = 0`。界面有明确警告横幅，不会显示“切换成功”。
- 这是诚实的能力边界，不是软件模拟：App 不会用灰度转换假装 NIR，不会用开关补光灯冒充 IR-CUT，不会拼接视频，也不会伪造切换事件/真实切换帧。
- 只有当后续接入并实测验证了真正的 IR-CUT 控制通道与切换确认逻辑后，才会在这一位置发送真实命令并记录 `verified` 事件；见 `docs/adaptation-guide.md`。

### 6.2 自动切换页

- 可编辑 A–E 预设、初始模态（仅 E 可改）、单模态时长、总时长、切换次数（E：1–8）。
  - A `RGB → NIR`；B `NIR → RGB`；C `RGB → NIR → RGB`；D `NIR → RGB → NIR`；E 从选定初始模态开始交替，切换次数 1–8。
  - 规则：总时长 30–120 秒；单模态时长 ≥ 5 秒（最小指令间隔）；`单模态时长 × 段数 = 总时长`（非法时会提示）。默认 C：20s×3=60s。
- 计划可保存并实时校验/显示时间轴；**当前设备不会执行自动切换**：“启动 AUTO 录像”按钮禁用。计划仅作为配置预览；手动录像仍从预览页启动。
- 不要用修改系统时间/断网/改文件名等方式制造“自动切换成功”。自动切换的真实验收属于 A–J 中尚未执行的测试项。

## 7. 历史记录、标注与导出

“历史”页扫描数据集目录，显示每个序列的编号、时间、型号、分辨率、编码、时长、平均帧率、总帧数、切换计数、`integrity/data_quality_status`、目标和场景标签及 notes。

- **播放**：点“播放”在页内用系统 `VideoView` 循环播放 `video.mp4`（本地预览，不改动文件）；无有效 `video.mp4` 的异常序列会提示，播放按钮禁用。
- **编辑标注**：修改目标类别 `target_category`、场景类型 `scene_type`、光照环境 `lighting_environment` 等允许的标注字段，并同步更新 `metadata.json` 与 `dataset_index.csv`；不会改写切换事件或质量结论。
- **删除**：需在确认框中确认，删除对应序列目录并重建索引；删除不可撤销（除非你已导出备份）。
- **单条导出**：每个序列“导出”按钮 → 系统文件选择器（SAF `CreateDocument`）→ 保存为 `CMOTB-Capture_export_1.zip`（实际文件名可改）。
- **批量导出**：勾选多条（顶部“导出所选 (n)”）→ 生成一个 zip，内部保留 `CM_xxxxxx/` 层级并在根加入最新 `dataset_index.csv`。导出位置由系统文件选择器决定，App 不申请广泛存储权限。
- 数据集/质量工具（`tools/`）可用于导出后的离线核验；`--write` 会改写质量报告，属于研究处理步骤，请保留原始记录副本并如实注明。详见 `docs/quality-tools.md`。

## 8. 诊断与异常排查

“诊断”页显示：当前以太网/连接/码流/录像状态、最近连接步骤、解码/时间戳告警、内存环形日志（4000 条）。每个序列另有完整 `capture.log`；密码、Authorization、带 userinfo 的 URL 在写入前会由 Redactor 清除。

常见处理：

| 现象 | 处理 |
|---|---|
| 顶栏“以太网：未连接” | 检查 Type-C 转换器、网线、手机以太网接口是否有 IPv4/路由；关闭 Wi-Fi/移动数据；重新插拔并查看系统网络状态。不要靠 ping 单项判断可用性。 |
| 连接失败（超时/401/无路由） | 核对 IP/端口/路径/用户名/密码；确认 554 开放且手机有以太网路由；查诊断页最后一步与错误码。第一阶段已确认本机 RTSP 需要 Digest 鉴权；凭据错误请联系设备所有者用合法方式确认，不要反复撞库。 |
| 已连接但无预览 | 看是否收到 SDP/IDR；查看诊断中的解码器错误；预览失败不一定影响直通录像（若连接与码流正常）。 |
| 点“开始录像”无反应/禁用 | 需先连接成功且收到可识别编码；录制中不能再次开始；只剩存储空间不足时会拒绝并提示。 |
| 停止后 `incomplete`/`needs_check` | 查看“上次保存结果”的 notes 与序列 `quality_report.json`/`capture.log`；保留原始文件并运行 `tools/verify_dataset.py`，不得直接改为正常。 |
| 需要取回数据 | 用“历史”页导出 zip 到手机存储/外置存储，或开发调试时 `adb pull /sdcard/Android/data/org.cmotb.capture/files/CMOTB-Capture/dataset`。 |

## 9. 已知限制（本版本）

- 已做 realme RMX3560 / Android 14 真机 + 合成 mock RTSP + `TEST ONLY` 的初步联调（F012；安装、竖屏/短横屏布局、预览、录制 280 帧/18.67 s、停止保存、历史列表、`validate/verify` 通过）。**没有在真实 CS-C6CN + 手机 USB 以太网组合上测试**；Android 各厂商对 USB 以太网、后台前台服务、通知权限、MediaCodec/MediaMuxer 行为有差异，必须逐台验收，mock 结果不能替代 A–J。
- 没有已验证的程序化 IR-CUT/RGB-NIR 控制；因此不能声称完成“真实模态切换”或自动切换。
- 自动发现、SADP、WS-Discovery 未在真机验证；主码流 `/h264_stream` 是第一阶段已实测的流地址，其他路径/子码流未验证。
- 自动切换计划保存与校验已实现，但执行禁用；没有自动切换的切换事件/真实切换帧。
- 录制服务、断网/重启恢复、30 分钟稳定性、50 次以上切换等均未实测；请不要伪造相应报告。
- Debug 构建使用 Android debug 签名，不能作为生产分发；正式实验前建议按 `docs/android-implementation-notes.md` 生成 release 构建（需自行配置签名，且 release 不含 TEST ONLY 通道）。

## 10. 相关文档

- `README.md`：项目总览与交付导航
- `docs/networking-guide.md`：有线网络配置、临时 IP 步骤与恢复
- `docs/data-format.md`：序列文件、字段、空值/时间语义
- `docs/compatibility-report.md`：设备协议与兼容性结论
- `docs/real-device-test-report.md`：已做真实测试、失败证据、A–J 验收清单与当前结论
- `docs/wired-transition-audit.md`：既有白天/夜视切换录像的逐帧审计（观察事实，不等于程序化控制）
- `docs/research/web-protocol-research.md`、`docs/research/programmatic-control-feasibility.md`：公开资料与实测可行性研究
- `docs/adaptation-guide.md`：接入真实模态控制、其他相机/协议的开发接口
- `docs/quality-tools.md`：质量核验工具与 mock RTSP 使用
- `docs/android-implementation-notes.md`：Android 工程结构与构建说明
