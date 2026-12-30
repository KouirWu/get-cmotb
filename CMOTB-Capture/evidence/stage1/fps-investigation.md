# C6CN 帧率提升实测

这台 CS-C6CN-3B2WFR、V5.2.7 build 200109 的可用输出在本次测试中始终约为 15 fps。通过萤石工作室的受支持配置没有获得 25 或 30 fps。相机侧设置与实际 RTSP 时间戳相互对应，前次连续录像没有在电脑端指定降帧。

## 测试结果

| 主码流配置 | 时间戳计算的平均帧率 | 帧间隔中位数 | 结果文件 |
| --- | --- | --- | --- |
| 1080p、Full Frame、Auto | 14.9912 fps | 66.711 ms | [统计](results/fps-full-frame1080.json) |
| 720p、Full Frame、Auto | 14.9911 fps | 66.711 ms | [统计](results/fps-full-frame720.json) |
| 1080p、Full Frame、强制 Day | 14.9912 fps | 66.711 ms | [统计](results/fps-full-frame1080-day.json) |

每次接收约 20 秒，通过有效解码帧的首尾 PTS 跨度计算源帧率。建连时有少量缓冲视频，所以首尾 PTS 的跨度约 21.8 秒。三个样本均有一个起始帧缺少 PTS，其余时间戳递增，没有解码错误或坏帧。统计过程只读取原始时间戳，不补帧或变换播放速度。

## 相机设置

原配置为主码流、1920×1080、H.264、15 fps、Variable、Medium 画质、1024 Kbps 最高码率、I 帧间隔 60，日夜模式 Auto。

[帧率菜单](results/testFpsOptions.png)可选 Full Frame、1、2、4、6、8、10、12、15 fps。测试中应用 Full Frame 并重新进入编码页回读，再用 RTSP 连接检测。降低分辨率至 1280×720 也已回读并从实际解码尺寸确认生效。强制 Day 后又测了一次。

本轮仅检查当前完整型号和固件的可用配置。尚无支持这台实物输出 25/30 fps 的兼容固件或硬件改造依据。

测试结束已恢复并回读 [1080p、15 fps 原编码参数](results/testFpsOriginalRestored.png)与 [Auto 日夜模式](results/testFpsAutoReadback.png)。直连测试副地址已清理。

## 同系列规格的区别

萤石官网的 C6CN 资料存在不同完整型号。例如 CS-CV246-A0-1C2WFR 页面写最高 15 fps，CS-C6CN-A0-3H2WFR 的数据表写最高 25 fps。后者的参数不能作为本机 CS-C6CN-3B2WFR 的能力证明。 [15 fps 型号页面](https://www.ezviz.com/product/c6cn/1423) · [25 fps 型号数据表](https://mfs.ezvizlife.com/C6CN_datasheet.pdf?ver=52475)

## 对数据采集的影响

15 fps 的采样间隔约为 66.7 ms。25 fps 约为 40 ms，30 fps 约为 33.3 ms。本机可以用于日夜模式控制、连续录像和过渡帧的先导验证。若正式采集要求真实 25/30 fps 或更高，需要选择能够在目标分辨率和两种日夜模式下实测达到该帧率的设备。当前结果不足以满足这个帧率要求。
