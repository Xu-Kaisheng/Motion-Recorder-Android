# Motion Recorder for Android

在 Android 上运行 SlimeVR，通过手机热点连接追踪器，实时记录多台设备的 IMU、四元数和解算后的全身骨架。手机负责接收、解算和写盘，可在手机直接导出 CSV。

本项目基于 [SlimeVR Server](https://github.com/SlimeVR/SlimeVR-Server/tree/83941fd38e91cc91ca6b360deab5c2ae986dd1b6)，是独立维护的兼容版本。应用名为 **动捕采集**，包名 `io.github.xukaisheng.motionrecorder`，可以与官方 Android 应用分别安装。

[构建和使用](GUIDE.md) · [数据字典](tools/CAPTURE.md) · [模拟设备](tools/simulate_trackers.py) · [参与开发](CONTRIBUTING.md) · [安全与隐私](SECURITY.md)

## 快速开始

1. 使用 Android 8.0 及以上设备，[从源码构建并安装](GUIDE.md#构建)。开启手机的 2.4 GHz 热点，确认可接入设备数。已有配网的追踪器可以先连热点再启动 App。
2. 首次配网时通过 USB OTG 接入追踪器，在 SlimeVR 向导里填写网络信息。设置中的串口终端支持查看设备日志和发送命令。首次发现设备后确认配对。
3. 在 **追踪器分配** 中选身体部位，再选追踪器。也可以点设备卡片的 **编辑分配**。在 **佩戴校准** 中设置佩戴方向，按提示完成 **完整重置** 和 **重置佩戴**。
4. 点底部 **开始录制**，展开 **动捕记录** 核对计数。录制时只写入一份 HGC。停止录制后点 **导出 CSV** 并选择输出目录，默认按录制时间每 10 分钟一份。可改为 1、2、5、30 分钟或不分段。
5. 打开 CSV。首行为列名，随后是各设备的安装位置和生效时刻，接着是采集数据。按 `record_type` 筛选 `mapping`、`raw_imu`、`rotation` 或 `skeleton`。

### 可选的分表导出

如果需要将不同类型数据分成多张表，在手机选择 **原始文件**，将 `.hgc` 传到电脑。在仓库根目录用 Python 3.10 及以上版本运行下列命令。转换工具只依赖标准库。

```sh
python tools/export_capture.py capture.hgc -o session_csv
```

## 电脑分表内容

| 导出文件 | 内容 |
| --- | --- |
| `raw_imu.csv` | 固件实际发送的陀螺仪、加速度、磁场、精度和可用的设备时间戳 |
| `rotations.csv` | 追踪器上报的四元数，顺序为 x、y、z、w |
| `linear_acceleration.csv`、`magnetic_field.csv`、`other.csv` | 线加速度、磁场、温度等可用数据 |
| `trackers.csv`、`mapping.csv` | 与骨架帧同步的追踪器旋转，以及设备、部位和连接状态变更 |
| `skeleton.csv` | SlimeVR 解算后的骨骼头尾世界坐标和全局旋转，目标约 60 Hz |
| `summary.json` | 完整性、计数、异常包、队列丢弃和每台设备的时钟统计 |

**安装位置** 由 SlimeVR 的身体部位分配决定。每条传感器数据都带 `device`、`sensor`、`tracker_id` 和 `body_part`，可按 `LEFT_UPPER_LEG` 等名称筛选。录制中更改分配会按时间生效。未分配为 `UNASSIGNED`，尚无可用映射为 `UNKNOWN`。佩戴方向校准会影响骨架解算，设备原始四元数保持不变。

**时间戳** 使用手机单调时钟 `elapsed_ns` 对齐各表。部分固件另提供 `device_us`。本项目测试的 ESP 固件在批读 FIFO 后打时间戳，未上报的硬件采样点无法恢复。四元数可用 `--estimate-rotation-time` 关联设备时刻，准确性和限制见[时间说明](tools/CAPTURE.md#设备时间与对齐)。

## 兼容性与验证

- 保留 SlimeVR 的 UDP 6969 通道，另支持 TCP 版 ESP 协议 22 通过 UDP 发现、TCP 6970 传输。原始 IMU 需要固件发送 Inspection 数据。仅收到四元数时，应用不会生成虚构的原始值。
- 录制使用有界队列和后台批量写盘。已在手机上用 1 台真实 LSM6DSV 加 9 路模拟设备并发验证 30 秒。每路模拟设备以 50 Hz 发送 1,500 组数据，逐路导出计数一致，应用队列丢弃为 0。
- 该测试覆盖手机处理与写盘。10 台实体追踪器在同一热点上的无线表现、长时间锁屏和手机 OTG 直连仍需实测。更多细节见[验证记录](GUIDE.md#本机验证)。

## 许可与来源

延续上游的 [MIT](LICENSE-MIT) 或 [Apache-2.0](LICENSE-APACHE) 双许可。SlimeVR 商标属于原权利人，详见[商标说明](TRADEMARK.md)。本仓库与官方发行版独立维护。

## License clarification
**SlimeVR software** (including server, firmware, drivers, installer, documents, and others - see
licence for each case specifically) **is distributed under a dual MIT/Apache 2.0 License
([LICENSE-MIT] and [LICENSE-APACHE]). The software is the copyright of the SlimeVR
contributors.**

**However, these licenses have some limits, and if you wish to distribute software based
on SlimeVR, you need to be aware of them:**

* When distributing any software that uses or is based on SlimeVR, you have to provide
  to the end-user at least one of the original, unmodified [LICENSE-MIT] or
  [LICENSE-APACHE] files from SlimeVR. This includes the `Copyright (c) 2020 Eiren Rain
  and SlimeVR Contributors` part of the license. It is insufficient to use a generic MIT
  or Apache-2.0 License, **it must be the original license file**.
* This applies even if you distribute software without the source code. In this case,
  one way to provide it to the end-user is to have a menu in your application that lists
  all the open source licenses used, including SlimeVR's.

Please refer to the [LICENSE-MIT] and [LICENSE-APACHE] files if you are at any point
uncertain what the exact requirements are.

## Trademark and Logo use
**SlimeVR is a trademark or a registered trademark of SlimeVR B.V. Usage of SlimeVR software, hardware, or other intellectual property in this or other repositories does not grant you the right to use SlimeVR trademark as your own.**

For more information, please refer to the [TRADEMARK].

## Contributions
Any contributions submitted for inclusion in this repository will be dual-licensed under
either:

- MIT License ([LICENSE-MIT])
- Apache License, Version 2.0 ([LICENSE-APACHE])

Unless you explicitly state otherwise, any contribution intentionally submitted for
inclusion in the work by you, as defined in the Apache-2.0 license, shall be dual
licensed as above, without any additional terms or conditions.

You also certify that the code you have used is compatible with those licenses or is
authored by you. If you're doing so on your work time, you certify that your employer is
okay with this and that you are authorized to provide the above licenses.

[LICENSE-MIT]: LICENSE-MIT
[LICENSE-APACHE]: LICENSE-APACHE
[TRADEMARK]: TRADEMARK.md


*if you read this, u cute*
