# OSD 水印关闭实测（2026-12-30）

- 右下日期时间：8000 端口 `NET_DVR_PICCFG` GET `0x110010` / SET `0x110011`（payload=4B channel BE + 1968B 记录），字段 0x78c `dwShowOsd` 1→0，回读一致。`piccfg_before.bin` / `piccfg_after.bin`。
- 左上 EZVIZ logo：官方 Win64 HCNetSDK `NET_DVR_LOGO_OVERLAYCFG`(3234/3235) 经中继+帧代理实测；线上命令 GET `0x113023` / SET `0x113024`。读值：byEnable=1，坐标(16,24)，160x60（`sdk_logo_3234_read.bin`）；写 byEnable=0 后回读为 0（`sdk_logo_3234_readback_off.bin`）。
- 预览截图：`preview_logo_after.png`（左上 logo、右下时间均已消失）。
- 恢复：按 `sdk_logo_3234_read.bin` 用 SET(3235 / 0x113024) 写回 byEnable=1 的 36 字节结构。
- 工具：`research/tools/piccfg_probe.py`、`piccfg_set_osd.py`、`sdk_win_logo_probe.py`（`sdk_logo_trace.jsonl` 为帧级抓包）。

## App 内开关集成（v1.6.2-wm，versionCode 8）

- `EzvizLegacyProtocol` 新增 `WatermarkState`、`readWatermarks`、`read/setTimestampWatermark`、`read/setLogoWatermark`，全部走 `control()` 常规 `LEGACY_CTRL_MASK` 前缀、单次登录会话内完成读-改-写-回读（先在本机用 `legacy_client` 同格式实测 logo 开→关回读通过）。
- 设置抽屉新增「显示时间水印（右下角）」「显示 Logo 水印（左上角）」（开=显示）、相机 IP 输入与「读取状态」按钮。失败自动回滚并提示，打开抽屉自动从相机同步。
- 主力机 App UI 实测闭环：
  1. 初始读取：两开关 enabled=true、checked=false，状态「已与相机同步」（`app_drawer_read` 阶段）。
  2. App 开启时间水印：checked=true 回读确认，预览右下出现时间、左上无 logo（`preview_ts_on_logo_off.png`）。
  3. App 再开启 Logo 水印：两开关 checked=true，预览左上 logo + 右下时间同时出现（`preview_both_on.png`）。
  4. App 依次关闭两项：开关均回读 false（`app_switches_both_off.png`），重新进入预览画面无任何水印（`preview_both_off_final.png`）。最终相机保持两项关闭。
- 单测：95 通过 / 0 失败（`EzvizLegacyProtocolTest` 新增 3 项偏移、回写与 ACK 头测试）。
- APK：`PocketStream-EZVIZ/dist/PocketStream-EZVIZ-1.6.2-wm-zh-arm64-debug.apk`，SHA-256 `9477c803cadc0cefa9171bdcb07e6785c7a461c375dc8548937edb72312a5b80`（对应 `.sha256.txt`）。
- UI 验证脚本：`research/tools/verify_watermark_switches.py`（按 resource-id 定位开关，不硬编码控件坐标）。
