# Android 构建、单测、静态校验与真机 mock 复测证据

> **当前最终交付：F012**（2026-12-30 00:18:35 构建；10,563,414 B；SHA-256 `f01299235be1a11bfe88c0e6385769384bb632dfa9c1bdfeea1a2af1924d8721`；`dist/CMOTB-Capture-v0.1.0-debug.apk` 已同步）。
>
> **证据边界：** 本目录证明 APK 在当前 Windows 开发环境成功构建、JVM 单测通过、Android 官方工具静态校验通过；`phone-F012/` 是 **realme RMX3560（Android 14 真机）+ `adb reverse` + 合成 mock RTSP + debug-only `TEST ONLY`** 的 UI/录制/数据质量联调证据，**不是真实 CS-C6CN 相机、真实以太网或程序化 IR-CUT 验收**。用户验收 A–J 仍未通过（见 [真实设备测试报告](../../docs/real-device-test-report.md) §1.5、§2）。

## 最终 F012 产物与原始证据

| 文件 | 说明 |
|---|---|
| `phone-F012/schema-fix-build.log` | F012 最终一次 `assembleDebug + testDebugUnitTest` 的 Gradle 原始输出：BUILD SUCCESSFUL in 38s。 |
| `unit-test-suites.txt` | 按 F012 测试结果目录汇总：**18 suites / 230 tests / 0 failures / 0 errors / 0 skipped**（含 `RateWindowTest` 10、`SchemaFixesTest` 11、`PreviewLayoutTest` 8 等）。 |
| `sha256.txt` | F012 构建产物 `app-debug.apk` 的 SHA-256；与 `dist/` 交付副本一致（见 `dist/SHA256SUMS.txt`）。 |
| `aapt2-badging.txt` | Android SDK build-tools 35.0.0 `aapt2 dump badging` 对 F012 的原始输出。 |
| `apksigner-verify.txt` | `apksigner verify --verbose --print-certs` 对 F012 的原始输出（apksigner 需要 `JAVA_HOME`）。 |
| `phone-F012/README.md` | F012 真机 + mock 复测的完整说明：设备、修复点、CM_000002 结果、截图/UI 树索引、raw 丢失披露、未验证项。 |
| `phone-F012/schema-*.png`、`ui-fix-*.png`、`*-nodes.txt` | 真机截图与 UI 树：F012 竖屏/短横屏/已连接/录制/已保存/历史页；4F0A 布局修复前后。 |
| `phone-F012/validate-CM_000002.txt`、`verify-CM_000002.txt` | 真机 F012 的 `CM_000002` 由 `validate_dataset.py --strict`（VALID，0 error/0 warning）和 `verify_dataset.py`（PASS；280 帧、18.666667 s、15.0 fps、decode_errors=0、frozen=0、pts_gaps=0）产生的原始输出。 |
| `assemble4-fixed.log` | 历史：40AE（并发修复）构建 + 单测成功日志；已被 F012 取代。 |
| `pre-fix/sha256.txt`、`pre-fix/assemble3.log`、`pre-fix/aapt2-badging.txt`、`pre-fix/apksigner-verify.txt` | 历史：e01e 首次成功 APK 的哈希、构建日志与静态校验输出。 |
| `../../tests/emulator/pre-fix/` | 历史：e01e 在 MuMu 模拟器录制时触发 `RateWindow` 并发 CME 的 logcat、截图与未完成数据集。 |
| `../../tests/real-phone/pre-fix/`、`../../tests/real-phone/` | 真机 40AE 的 5 个 validator 错误/缺预览证据，以及 4F0A UI 修复截图与 F012 真机数据独立复核副本。 |

## 静态检查结论（F012）

- 包名 `org.cmotb.capture`；versionName `0.1.0`、versionCode `1`；`minSdkVersion 26`、`targetSdkVersion 35`、compileSdk 35。
- 应用标签 `CMOTB Capture`；可启动 Activity：`org.cmotb.capture.MainActivity`。
- 明确声明的权限：`INTERNET`、`ACCESS_NETWORK_STATE`、`POST_NOTIFICATIONS`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC`、`WAKE_LOCK`；另有 AndroidX 自动生成的内部签名权限 `org.cmotb.capture.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`。**没有**存储、位置、相机、麦克风或电话权限。数据集写入应用专属外部目录（`Android/data/org.cmotb.capture/files/...`，无需广泛存储权限），导出走系统 SAF。
- APK 大小 10,563,414 bytes；SHA-256 `f01299235be1a11bfe88c0e6385769384bb632dfa9c1bdfeea1a2af1924d8721`。
- 签名：`apksigner` 返回 `Verifies`；APK Signature Scheme v2 = true，v1/v3 = false；1 个签名者，证书 `CN=Android Debug, O=Android, C=US`，证书 SHA-256 `22c50993cc3250f38624c7d65a629bc8fd0d425e092d2b006e9c1a8319d5231a`。这是**工程内一次性 debug key**（`android/keystore/debug.keystore`，alias `androiddebugkey`），不是发布/生产签名；仅用于开发调试与科研实验，不能作为可信分发签名。
- 构建告警（非错误）：`EthernetMonitor.kt` 使用已弃用的 `allNetworks`；`PreviewDecoder.kt:217` 条件恒 false。保留原始输出供代码审查，不隐藏。

## 版本与修复链（历史）

| 版本 | APK SHA-256（短） | 状态/证据 |
|---|---|---|
| e01e | `e01e5567…` | 首次构建成功；MuMu Android 12 模拟器录制中暴露 `RateWindow` ArrayDeque 并发 `ConcurrentModificationException`（→ `tests/emulator/pre-fix/`）。已被取代。 |
| 40AE | `40ae0569…` | 修复 `RateWindow` 会话并发 → 真机首次安装；发现短横屏预览高度 0 与 `validate --strict` 5 errors（真机 `CM_000001`，见 `tests/real-phone/pre-fix/`）。已被取代。 |
| 4F0A | `4f0af8d3…` | 响应式布局修复；真机竖屏/旋转横屏验证通过（`tests/real-phone/ui/`）；正在修 schema 错误，未作为最终交付。 |
| **F012** | `f0129923…` | schema 修复 + 布局 tight 微调；**230 JVM tests 全过**；真机 `CM_000002` 的 validate/verify 通过。**当前交付。** |

历史说明：早期构建还曾遇到 Kotlin 源码编译错误、含中文工程路径导致 Kotlin daemon/测试 worker 失败、默认 `~/.android` 只读导致 debug keystore 写入失败；已分别用 `kotlin.compiler.execution.strategy=in-process`、`android/scripts/run-gradle.cmd`（ASCII junction 构建助手）和工程内 debug keystore 解决。细节见 `docs/android-implementation-notes.md`、`android/README.md`。

## 真机 mock 复测摘要（F012）

- 设备 realme RMX3560（真我 GT NEO 3，Android 14 / SDK 34，1080×2412@480dpi），USB 调试；未接 OTG 网卡。
- 通过 `adb reverse tcp:55485 tcp:55485` 回连主机 `tools/mock_rtsp_server.py`（合成 320×180 H.264 @15、无鉴权、loop），在 App 设置 `127.0.0.1:55485/h264_stream` 并打开 debug-only `TEST ONLY`。
- 录制 `CM_000002`：280 帧 / 18.666667 s / 15.0 fps；期间点击 NIR、RGB，记录 2 次 `NOT_SENT_UNSUPPORTED`、`unverified`，未中断录像；停止后 `complete / ok`。`validate_dataset.py --strict` → VALID（0/0），`verify_dataset.py` → PASS。
- **披露**：拉取时误删设备 `CM_000002` 的 `raw_stream.h264.tmp`（成功录像的附加恢复备份，非 schema 必需，`video.mp4` 校验通过）；`CM_000001` 的 raw 仍在。详见 `phone-F012/README.md`。
- 真机 mock 联调**不覆盖**：真实 CS-C6CN、真实 `TRANSPORT_ETHERNET`/`bindSocket`、真实 401 Digest、1920×1080@15 流、H.265、真实 IR-CUT/补光/机械或光谱切换、历史编辑/删除/zip、SAF、恢复 remux 等。

## 复现构建（本机环境，不是最终用户操作要求）

本机没有全局 JDK/Android SDK/ADB；工具链由项目使用者本轮安装在 `E:\RGBT摄像\.toolchain\`（**不属于交付目录**）：

- JDK 17：PyCharm 自带 JBR（`D:\pycharm\PyCharm 2025.1\jbr`）。
- Android SDK：`.toolchain/android-sdk`（platform 35、build-tools 35.0.0、platform-tools）。
- Gradle 8.9：`.toolchain/gradle-8.9`；`GRADLE_USER_HOME=E:\RGBT摄像\.toolchain\gradle-home`。
- `android/gradle.properties` 已设 `kotlin.compiler.execution.strategy=in-process`、`android.overridePathCheck=true`、`org.gradle.jvmargs=-Xmx3072m -Dfile.encoding=UTF-8`；含中文路径时测试 worker 仍需 `android/scripts/run-gradle.cmd` 创建 ASCII junction。不要直接在该中文路径下跑裸 `gradlew.bat test`。
- `android/app/build.gradle.kts` 的 `signingConfigs.projectDebug` 使用工程内 `keystore/debug.keystore`。

```powershell
$env:JAVA_HOME = '<JDK 17+>'
$env:ANDROID_HOME = '<Android SDK with platform 35 + build-tools 35.0.0>'
$env:GRADLE_USER_HOME = '<writable Gradle home>'

# 在 android\ 目录：
cmd /c "scripts\run-gradle.cmd :app:assembleDebug :app:testDebugUnitTest --rerun-tasks"
# 或等价（ASCII junction 方案）见 android\README.md §2
& '<gradle-8.9>\bin\gradle.bat' -p '<ASCII junction to android>' --no-daemon assembleDebug
```

产物：`android/app/build/outputs/apk/debug/app-debug.apk`；交付副本：`dist/CMOTB-Capture-v0.1.0-debug.apk`。

## 必须随 APK 一起阅读的边界

- 当前相机没有验证可用的程序化 RGB/NIR 切换通道；APK 的 RGB/NIR/AUTO 按钮只记录 `NOT_SENT_UNSUPPORTED`，不发送命令、不改变真实模态、不会停止录像；AUTO 采集在该能力下禁用。**APP 不能完成真实程序化模态切换**。
- debug 构建有“未检测到以太网时允许当前网络（TEST ONLY）”开关；release 构建不包含且默认为 false。正式采集必须用真实以太网，使用回退的数据会标记 `TEST_ONLY_DEFAULT_NETWORK`。
- 用户验收 A–J 未通过：真实 Android 手机 + CS-C6CN 以太网直连、1920×1080 手机端码流、真实 Digest 401、H.265、IR-CUT 机械/光谱验证均未执行；详见 [真实设备测试报告](../../docs/real-device-test-report.md) §2。
