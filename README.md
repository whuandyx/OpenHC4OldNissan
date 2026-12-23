# OpenHC for Old Nissan

面向 **2020 款日产天籁 HSAE NTDA3** 的 HiCar 接收端，维护分支为 `v4`。支持 USB 有线、无线扫码、指定手机回连和开机自动回连。

## 支持范围

| 项目 | 当前范围 |
|---|---|
| 车机 | HSAE NTDA3，ROM `NTDA3_P350`，Android 4.4.3 / API 19 |
| 手机 | 实测华为 nova 14，车主反馈为鸿蒙 7.0。其他机型和系统版本待验证 |
| 实车版本 | `vehicle13`（330），已验证重启后自动回连、手动选择手机和投屏 |
| 当前源码 | `0.3.6-android4-nissan-vehicle14`（331），已本地构建，启动优化待实车验证 |

请使用 `nissanRelease`。无线入口仅对上述 P350 环境开放。源码最低 API 16 不代表其他车机或 ROM 已通过验证。

## 怎么连接

- **首次无线**　停车后开启手机蓝牙和 Wi-Fi，在首页点「扫码连接」，按手机提示确认。车机会临时开启热点。
- **日常回连**　保持原厂蓝牙配对，在「设置 → 启动」开启「原厂蓝牙连接后自动启动 HiCar」。需要随车启动时同时开启「开机自动打开 OpenHC」。未插手机时优先无线。
- **切换手机**　先让目标手机连上原厂蓝牙，再点「选择手机」。编辑移除仅清除 OpenHC 回连记录。未记录的手机请扫码。
- **USB 有线**　手机关闭 USB 调试，用数据线接车机 USB Host 口，按提示授权。也可以从首页点「有线连接」。

## 上游基线

当前基于上游 `0.4.0-android4`（326）：合并 0.3.9 中转模式（relay）、外置 USB 蓝牙（CSR8510 A10，用户态 HCI/L2CAP/SDP/RFCOMM）。详见[更新记录](CHANGELOG.md)。

## 无线能免 Root 吗？

**默认热点的无线连接流程不强制使用 Root。** 测试车已 Root，默认网段投屏成功只证明该次无需提权改址，未 Root 整机仍待验证。扫码超时后的备用网段切换、受限 USB 回退、日产方向盘切歌辅助程序需要 Root。详见[连接设计与权限表](docs/NISSAN_CONNECTIONS.md)。

## 构建与排障

连接需要自行提供有效的 `openhc-identity.json`，示例不能用于认证。覆盖安装需保持包名和签名一致。诊断日志可在「设置 → 诊断」导出，请勿公开原始日志、身份或配对密钥。

[构建与测试](docs/BUILD_NISSAN.md) · [连接设计](docs/NISSAN_CONNECTIONS.md) · [离线诊断](docs/NISSAN_DIAGNOSTICS.md) · [启动分析](docs/vehicle14-startup.md) · [问题反馈](https://github.com/whuandyx/OpenHC4OldNissan/issues)

基于 [LinkeZhang/OpenHC](https://github.com/LinkeZhang/OpenHC) 和 [GGBondLab/OpenHC](https://github.com/GGBondLab/OpenHC)，感谢 [DiPlay](https://github.com/shihabal3amri/DiPlay) 的参考实现。配对认证移植自 OpenHarmony security_device_auth（Apache-2.0）。

[GPL-3.0-only](LICENSE) · [第三方声明](docs/THIRD_PARTY_NOTICES.md) · [安全说明](SECURITY.md)
