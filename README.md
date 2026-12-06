# OpenHC for Old Nissan

面向老款日产 Android 车机的开源 HiCar 接收端。本仓库的 **`v4` 分支**基于 OpenHC 的 Android 4 适配线，重点解决 HSAE NTDA3 车机的有线连接、旧版 USB 接口和方向盘切歌问题。

应用安装在车机上，手机通过 USB 数据线连接。当前以**有线可用、稳定性优先**为目标，无线方案已搁置。

[源码分支](https://github.com/whuandyx/OpenHC4OldNissan/tree/v4) · [问题反馈](https://github.com/whuandyx/OpenHC4OldNissan/issues) · [后续优化记录](agent.md) · [架构说明](docs/ARCHITECTURE.md)

## 已验证的设备与版本

| 项目 | 当前验证范围 |
| --- | --- |
| 车辆 | 2020 款日产天籁 |
| 车机 | HSAE NTDA3，Android 4.4.3 / API 19，系统版本 NTDA3_P350 |
| 手机 | 华为 nova 14，用户反馈系统为鸿蒙 7.0 |
| 应用 | `0.3.6-android4-nissan-stable1`，versionCode 321 |
| 构建类型 | `nissanRelease`：关闭调试，保留 Root USB 和日产按键辅助程序 |

代码最低支持 Android 4.1 / API 16，但这不代表所有日产车型、ROM 或 Android 4 车机都已验证。`main` 是原有 Android 6 适配线；这台老日产车机请使用 `v4`。

## 日产适配内容

- **受限 ROM 的 USB 访问**：标准 USB 接口不可用时，通过已授权的 SuperSU / `su` 启动辅助程序，补充 USB 权限探测与访问路径。
- **Android 4 的 USB 数据端点**：补充旧版 USB JNI，执行真实的备用接口切换和端点状态清理，解决接口存在但数据无法正常收发的问题。
- **NCM 初始化**：明确协商 NTB16、无 CRC 和包过滤参数，修复该车机初始化后收不到手机数据的问题。
- **用户态网络栈**：没有可用 VPN 授权时，可直接通过 USB 收发网络帧，不要求 ROM 为手机创建可见的系统 USB 网卡。此日产适配的受限 USB 访问仍可能需要 Root。
- **投屏页面恢复**：兼容旧系统 Surface 生命周期；离开投屏后保留必要视频缓存，返回时重建解码器。该测试车已验证返回首页后重新进入投屏。
- **方向盘切歌**：从原厂 HSAE 服务的实时事件中识别上一首、下一首，通过 HiCar 回控发送给手机；已实车验证。不修改原厂按键布局或系统服务。
- **有线首页**：提供有线连接操作与指导，移除首页无线入口。

## 安装与使用

### 首次安装

1. 安装面向本车机的 `nissanRelease` APK。本仓库源码更新不等于已发布新的 Release 安装包，请核对实际 APK 的版本和来源。
2. 对这台受限 ROM，先确认设备已 Root，且 OpenHC 能获得 `su` 授权。**安装 APK 本身不会替车机完成 Root。** 当前测试车使用 SuperSU，授权已单独配置。
3. 使用支持数据传输的 USB 线，插入车机的 USB Host 口。手机关闭 USB 调试。
4. 打开 OpenHC 首页。手机插着时会自动尝试连接，也可以手动点“连接／开始”。按手机提示确认连接；首次配对可能需要输入车机显示的连接码。
5. 连接成功后自动进入投屏。已保存的配对记录用于后续免码回连，但首次授权、手机确认与 ROM 行为不能保证在所有设备上完全相同。

如果同一 USB 口还用于电脑调试，应先切回车机 USB Host 模式，再接手机；该测试车的 USB 模式由用户手动切换。

### 日常使用与重连

- 首页打开时插手机，或手机已插着再打开首页，会在符合连接条件时自动尝试有线连接。
- 返回首页会保留正在进行的连接，可以再进入投屏。
- 连接中断后若提示拔线重插，请拔下手机，等待约 **5 秒**再插，给手机和旧会话留出退出时间。
- 本次插线期间手动点过“停止”后，不自动抢连；需要重新点“开始”或重新拔插。
- 提示信任记录缺失或认证失败时，可能需要在手机 HiCar 中删除该车机记录，再重新配对。不要只靠重复点击连接。
- 开机自动打开与后台连接后显示投屏由启动设置控制。测试车已启用开机组件，并验证模拟开机广播可打开首页；完整断电重启和所有后台场景仍需实测。

### 更新安装

可以将 APK 复制到 U 盘，再在车机上覆盖安装。需要保持**相同包名与签名**，并满足系统的版本检查，才能保留应用数据和配对记录。

当前日产稳定构建沿用此前本机调试包的签名，以便覆盖升级，但应用的 `debuggable` 已关闭。另一台电脑生成的默认调试密钥通常不同，不能保证覆盖现有安装；仓库不包含现用私钥。不要为了升级随意卸载，卸载会清除应用数据、配对和部分授权设置。

Root、SuperSU 授权和 ADB 配置属于设备状态，不会随源码或 APK 自动迁移到另一台车机。固件升级、卸载重装、包名或 UID 变化后需要重新检查。

## 画面与声音设置

- **画面流畅度**：自动、30 帧、60 帧。老车机优先以 **30 帧**作为对照测试基线，设置在下一次连接时生效。
- **清晰度**：标准、高、最高。标准由手机决定默认码率，高与最高分别声明 12 Mbps、15 Mbps；降低目标码率不保证手机一定采用。
- **解码方式**：先使用硬件优先；是否切换软件解码，应结合实车耗时和资源占用测试，不能视为普遍更稳定的选择。
- **分辨率**：当前连接跟随屏幕；测试车为 1280×720。设置页暂未开放低分辨率档。
- **界面大小**：改变布局缩放，不降低视频分辨率或解码负担。
- 音乐与导航支持声道设置和试听。用户目前反馈存在音频爆音，尚未定位并修复。

最近旧调试包日志声明的是 1280×720@54fps（自动档），稳定播放阶段实际接收约 25～30fps。声明帧率不等于实际输入或显示帧率；后续需按当前版本现场日志核验。

## 已知限制与后续重点

| 项目 | 状态 |
| --- | --- |
| 首次有线配对、拔线重连、返回投屏 | 已在上述测试设备验证成功，不保证所有场景无异常 |
| 方向盘上一首／下一首 | 已验证；长按复用、播放暂停等扩展暂不实施 |
| 无线 HiCar | 搁置；原厂蓝牙可通话不代表 Android 应用可使用 RFCOMM 数据通道，Root 不等于自动获得无线能力 |
| 异常断联恢复 | 后续重点；仍有需要拔线重插或重新配对的情况，未实现所有故障无感恢复 |
| 音频爆音与音视频稳定性 | 待结合现场日志定位；旧日志出现过音频缓冲放空和视频解码压力，尚不能认定为本次爆音根因 |
| 启动性能 | 待测量冷启动、连接就绪和首帧耗时，再针对瓶颈优化 |
| 省性能画质档 | 计划评估 30fps 和较低分辨率，尚未新增档位 |
| 通话、麦克风及完整断电恢复 | 尚未完成全面验证 |

完整分析、亿连音视频参考结论和暂缓事项见 [agent.md](agent.md)。亿连使用不同手机和协议，不能将其流畅度或音频延迟直接等同于 HiCar 的表现。

## 日志与问题反馈

优先使用应用提供的日志导出功能，将日志通过 U 盘带回分析。反馈到 [Issues](https://github.com/whuandyx/OpenHC4OldNissan/issues) 时请注明：

- 车机型号、Android 与 ROM 版本、是否 Root、应用完整版本。
- 手机型号与系统版本、USB 连接方式、复现步骤及发生时间。
- 是连接失败、断联、黑屏、卡顿、爆音还是延迟；爆音发生在持续音乐、切歌、导航插播还是重新连接时。
- 对应时段的应用日志。不要公开配对密钥、私有连接参数或未脱敏的设备身份数据。

可用 ADB 时，可额外保存 `adb logcat -d -v threadtime`。Android 4 缺少部分新版系统性能统计，单凭没有报错不能证明音画质量正常。

## 从源码构建

需要 JDK 17、Android SDK Platform 36 和 **NDK 21.4.7075529**。NDK 用于构建兼容 API 16 的 USB JNI；Gradle 会为四个 ABI 生成库。

连接手机还需要私有参数文件 `openhc-identity.json`，格式见 [示例](docs/identity.example.json)。将它放到仓库外的单独目录，该目录必须只含此文件，通过 `OPENHC_IDENTITY_DIR` 或 `local.properties` 的 `openhc.identity.dir` 指定。请勿将真实文件提交到仓库。

PowerShell 示例：

```powershell
$env:ANDROID_HOME = 'D:/Android/Sdk'
$env:OPENHC_IDENTITY_DIR = 'D:/private/openhc-identity'
./gradlew.bat :app:testNissanReleaseUnitTest :app:assembleNissanRelease
```

Linux / macOS 使用 `./gradlew`。日产非调试 APK 输出到：

```text
app/build/outputs/apk/nissanRelease/app-nissanRelease.apk
```

构建类型区别：

| 类型 | 调试标志 | Root USB／日产按键辅助程序 |
| --- | --- | --- |
| `nissanRelease` | 关闭 | 保留，面向当前日产适配 |
| `debug` | 开启 | 保留，供诊断使用 |
| 普通 `release` | 关闭 | Root USB 回退关闭，不等同于日产稳定版 |

`nissanRelease` 当前复用本机 debug 签名配置，签名一致性取决于本机密钥；不是仓库自带的统一发布签名。本次适配已通过 238 项 NissanRelease 单元测试与发布构建，并在测试车覆盖安装；这不能替代后续每次修改的验证。

Root USB 和按键验证工具见 [tools/verification](tools/verification)。设备端验证中的 UID 等参数需按实际环境调整，不要直接套用测试车参数。

## 来源与致谢

本项目基于 [LinkeZhang/OpenHC](https://github.com/LinkeZhang/OpenHC) 的 Android 4 适配线继续修改，原项目为 [GGBondLab/OpenHC](https://github.com/GGBondLab/OpenHC)。历史更新见 [CHANGELOG.md](CHANGELOG.md)，其中保留上游及其他设备的记录，不代表全部在日产车机验证。

- [DiPlay](https://github.com/shihabal3amri/DiPlay)：开源车机接收端，为 OpenHC 提供思路和参考。
- OpenHarmony security_device_auth：配对认证代码的移植来源，采用 Apache-2.0 许可。
- 其他组件见 [第三方声明](docs/THIRD_PARTY_NOTICES.md)，安全相关内容见 [SECURITY.md](SECURITY.md)。

HiCar 是华为技术有限公司的商标。本项目与华为、日产及其他车企无关，未获得其授权或认可。

## 许可证

[GPL-3.0-only](LICENSE)
