# 动捕采集 Android

基于 [SlimeVR-Server](https://github.com/SlimeVR/SlimeVR-Server/tree/83941fd38e91cc91ca6b360deab5c2ae986dd1b6) 的 Android 版，应用包名 `io.github.xukaisheng.motionrecorder`。使用官方设备配对、身体部位、重置、姿态解算和串口页面。构建物为本地调试签名，手机和局域网内请只使用可信设备。

## 配网与录制

1. 手机开启 2.4 GHz 热点，允许的客户端数量至少覆盖全部追踪器。关闭同一局域网上会抢先回应发现包的其他 SlimeVR 或调试服务器。
2. 手机支持 USB Host 时，用 OTG 数据线接一台追踪器，允许应用访问 USB。在向导里填写热点信息，或打开设置里的串口终端，选端口。ESP 使用 115200 8N1。发送 `GET INFO` 可核对固件、联网和传感器状态。配网时可以使用向导或 `SET WIFI "热点名" "密码"`。避免把密码或配网日志发给他人。配置完成后可断开 USB，追踪器需独立供电。
3. 官方设备走 UDP 6969。TCP 版 ESP 协议 22 先发 UDP 发现，再主动连手机 TCP 6970。首次识别要在 App 确认配对，后续按 MAC 恢复。已连热点再开 App 也可自动发现。若手机弹出 USB 模式选择，使用 OTG 主机模式。部分机型需要单独在系统设置中开启 OTG。
4. 在官方界面按实际穿戴分配身体部位并完成重置和校准。未分配部位仍会保留传感器数据，骨架只能反映解算器当时能获得的约束。单个未分配的设备无法重建全身姿态。
5. 底栏点“开始录制”，点“动捕记录”或录制计数展开明细。录制时计数表示近 2 秒有原始 IMU 或旋转的设备数和本段累计设备数。确认每台原始值及旋转值都在增加。丢弃数只统计应用采集队列，不涵盖固件未上报和网络损失。允许在连接前开始录制，此时会记录空载骨架帧。
6. 点“停止录制”，等待收尾，从本机录制列表点“导出 CSV”或“原始文件”，建议选下载目录。应用私有目录中的原始文件会随卸载或清除数据丢失。开始长录前请检查空间，录制中保留约 128 MiB 余量，系统省电策略仍可能杀进程。录制期间有前台服务、CPU 唤醒锁和定期刷盘。意外中断时转换器可保留完整记录，务必检查 summary.json 的 complete。

## 管理本机录制

向左滑动要删除的录制，右侧会显示红色“删除”。点按后核对编号与文件大小，确认后才删除本机原始记录。右滑可收起。已导出到其他目录的文件会保留。

## 时间与导出

录制时只写入 HGC。选择“导出 CSV”并指定目标后，手机按录制时间每 10 分钟转换为一份 CSV，可更改时长或选择不分段。分段只需选择一次文件夹，若系统限制下载根目录，可新建子目录。每份首行是字段名，接着的 `mapping` 行列出安装部位以及更改时间。不同数据按 `record_type` 区分。

如需在电脑分表，选择“原始文件”导出 HGC，用 Python 3.10 或更高版本运行下列命令，无需第三方库。

```powershell
python tools/export_capture.py "D:\Data\Motion_示例.hgc" --estimate-rotation-time
```

详见 [文件格式和时钟检查](tools/CAPTURE.md)。保留原始 HGC 用于重算。多台设备按 MAC 和传感器号区分，不按行号对齐。

- 原始包的 `device_us` 是本地 ESP 读取和处理 FIFO 批次后的时刻。成功 NTP 同步时通常为 Unix 微秒，未同步可能为开机时长。120 Hz 的 LSM6DSV 在该固件中约 50 Hz 上报最新值。未发送的样本无法由手机恢复。
- 四元数包没有独立设备采样时间。选项 `--estimate-rotation-time` 仅在符合条件时给出关联估值，保留原始接收时间。不能将估值作为精确硬件采样时间。
- `elapsed_ns` 是同一手机的单调时钟，网络包、HID 和约 60 Hz 的骨架快照分别对应应用接收、处理和解算后取样。网络延迟和设备时钟偏移不可从单向流完全分离。检查每台设备的 `device_timing` 和时间跳变，跨机精确同步需要固件采样时间戳及双向对时。

## 本机验证

- 电脑 COM5 的真实 LSM6DSV 追踪器通过手机热点接入。单台 42.774 秒录制从 Android 文件选择器导出，解析出原始 IMU 2138 条、旋转 2139 条、骨架 2567 帧，队列丢弃 0。首次冷启动重连测试中设备先连热点，App 启动后约 1 秒恢复。
- 1 台真实设备持续上报，另 9 台由 [模拟器](tools/simulate_trackers.py) 经 ADB 转发同时发送 30 秒。每路模拟设备 50 Hz，3 类数据各 1500 条，导出逐台吻合。全文件约 125.86 秒，原始和旋转各 19793 条，骨架 7552 帧，队列丢弃 0。54 根骨骼的变换均有变化。未实测 10 台物理设备共享无线信道、长时间锁屏、手机 OTG 直连串口。
- 模拟设备仅在测试期间临时配对。连接负载复现见模拟器头部说明，勿将模拟设备加入正式采集配置。

## 构建

需要 Android SDK 36、JDK 17、Node.js 22 或 24、pnpm 10。以下命令以 Windows PowerShell 和 JDK 21 为例，使用 JDK 17 时省略 `-I jdk21.gradle` 并填写相应路径。Linux 和 macOS 可改用 `./gradlew`。

```powershell
git clone https://github.com/Xu-Kaisheng/Motion-Recorder-Android.git
Set-Location Motion-Recorder-Android

$env:JAVA_TOOL_OPTIONS = "-XX:ActiveProcessorCount=4"
$env:GOMAXPROCS = "3"
$env:ANDROID_HOME = "$env:LOCALAPPDATA/Android/Sdk"
$env:JAVA_HOME = "C:/Program Files/Java/jdk-21"
git submodule update --init --depth 1 solarxr-protocol
pnpm install --frozen-lockfile --ignore-scripts
pnpm run update-solarxr
pnpm run build
.\gradlew.bat --no-daemon --max-workers=3 "-Pandroid.builder.sdkDownload=false" -I jdk21.gradle :server:android:assembleDebug :server:core:test
python -m unittest discover -s tools
```

调试 APK 位于 `server/android/build/outputs/apk/debug/android-debug.apk`。打开手机 USB 调试并授权电脑后，可用 `adb install -r server/android/build/outputs/apk/debug/android-debug.apk` 安装。
