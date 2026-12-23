# 日产 vehicle17 合版

分支 `nissan/vehicle17` 以本地日产 `6d0a40d`（含 radio1）和上游 Android 4 支持分支 `3f966d4` 的合并提交 `422713b` 为基础。目标是 NTDA3_P350、Android 4.4.3。上游中转、外置 USB 蓝牙及通话相关代码随该合并保留，未在本车验收。原分支不依赖此合版。

## 改动

- vehicle15 保留助手音量修复，调整导航和媒体焦点释放。SocketRunner 接入 TCP_NODELAY。音频队列为空且播放头连续 250 ms 不动时，复核队列后暂停、清除残留并重新预缓冲。连续播放沿用原来的短静音策略。每路同一 SSRC 到包间隔达到 250 ms 时记录 audio_gap_ms、序号差和 RTP 时钟差，单凭间隔不能判定丢包。
- vehicle16 协议和视频线程采用显示优先级，音频读线程采用音频优先级。按需创建有线调度线程，P350 自动回连时省去启动日志的 USB 枚举，空闲且非 USB 插入启动时将前台查线排在下一次动画回调之后。保留 USB 授权、插线优先和 Root 回退。
- vehicle17 仅提高现有可选 BOOT_COMPLETED 接收器的广播优先级，仍由系统决定进程启动时间。将已验证的原厂 ANW 绑定一次性交给回连流程。每次新绑定都校验固件，复用时重新检查服务、蓝牙状态、本机地址、免提对象、已知手机和有线状态。取消、过期或失败时释放。未改系统 ROM、配对数据或切换 USB 角色。
- 修复原合并中的 USB、无线控制器括号错误，以及中转 Socket 兼容、动态广播注册和蓝牙权限处理。诊断退避测试使用可控时钟，验证 119 ms 不重试、120 ms 可重试，消除毫秒取整和真实时间比较造成的偶发失败。

## 验证

`0.4.0-android4-nissan-vehicle17`，versionCode 334。六个 core 模块 680 项、platform release 427 项、app NissanRelease 367 项均通过。lintNissanRelease 0 错误、133 警告，assembleNissanRelease 通过。覆盖安装前核对实车签名及身份，见[构建说明](BUILD_NISSAN.md)。本机 APK 未内置私有身份，仅供启动和诊断。

## P350 实车待验

按[冷启动基线](vehicle14-startup.md)分别采集至少三次冷启动和三次热回连。对照 process_boot_ms、首次查询 boot_ms、first_predraw_boot_ms、binding_reused、firmware_bind_ms、attempt_ms 和首个解码帧。首绘前回调和视频启动事件均不能代表首帧已显示。验证关自动回连、换手机、回连中插线、手动扫码和授权后恢复。播放音乐时交替触发导航和助手，核对音量恢复、playback_head_stalled 与 audio_gap_ms，记录复现率和主观听感。
