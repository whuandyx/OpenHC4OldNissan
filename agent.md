# 日产车机适配与后续优化记录

更新日期：2026-12-06。

仓库：<https://github.com/whuandyx/OpenHC4OldNissan>。日产 Android 4 适配维护在 `v4` 分支；该分支从已验证的 `android4-support` 提交 `bd15074` 建立，原有 `main` 为 Android 6 适配线。

## 连接方案与后续优先级

用户决定搁置无线方案，后续重点加强有线连接稳定性，特别是异常断联后的恢复能力。本轮仅记录方向，尚未实施恢复策略改动。不要自行恢复无线入口、修改蓝牙栈或购买／适配外接无线设备。

后续有线开发应按以下顺序推进：

1. 明确异常分类：物理拔线／USB 重新枚举、USB 传输错误、认证失败、网络或控制通道断开、视频解码故障、应用或辅助进程退出。不要把画面黑屏一律判为整条连接断开。
2. 保证会话收尾：清理旧 socket、USB 句柄、解码器、音频、Root 辅助进程及待执行回调，确保旧连接的迟到事件不能结束或污染新连接。
3. 按故障范围恢复：优先恢复局部组件；可自动重连的临时故障采用有限重试和退避，避免无上限重试、重复授权或并发连接。
4. 尊重当前协议限制：已发送 carInfo 后的失败可能需要手机退出当前 USB 模式，不能承诺所有故障都可在不拔线时恢复。确需拔线时给出明确提示；当前等待约 5 秒再插的保护逻辑未经验证不要移除。信任记录缺失／认证证明失败需重新配对，不能靠无限重试解决。
5. 保留主动操作语义：用户点“停止”后不自动抢连；正常返回首页与异常断联分别处理；拔线后等待重新插入，重连成功后恢复投屏和方向盘控制。
6. 增强可导出日志：记录连接批次、阶段、断开原因、Root 是否可用、清理结果、重试次数及耗时，关联 USB／认证／控制／音视频事件；不得记录配对密钥和身份私密内容。车机难以现场调试，应优先保证 U 盘日志能定位问题。

后续验收至少包括：重复拔插、连接中拔线、首页／后台切换、退出后返回投屏、临时通道断开、辅助进程退出、失败后再次连接、手动停止后不自动重连，以及恢复后的音视频和方向盘控制。系统断电／重启恢复应单独验证，不能用模拟开机广播代替实测。没有硬件实测证据的恢复能力应明确标为未验证。

## 当前决定

### 启动与音视频稳定性

#### 音频待办（用户明确暂列待办）

- [ ] 定位持续播放及切歌／导航插播／重连时的爆音，采集欠载、丢块、短写与音轨启停证据。
- [ ] 测量端到端音频延迟，建立缓冲与延迟对照，避免为了流畅引入明显延迟。
- [ ] 根据测量结果验证有界缓冲、欠载恢复与波形连续性方案，再检查音画同步。

本轮不修改音频播放／解码实现。

#### 视频低分辨率开发

用户已要求开始实施。`nissan-stable2` 新增视频分辨率设置：原屏幕（默认）、省性能（宽高各 75%）、低画质（宽高各 50%）。测试车全屏 1280×720 对应 960×540 和 640×360。按当前可用画面区域等比缩小并取偶数，声明 DPI 随尺寸调整，触控继续按实际解码视频尺寸映射。帧率单独设置，建议省性能＋30 帧；选择分辨率不会暗中改帧率。

改动在下次连接生效；返回首页的重连提醒包含分辨率。解码能力查询按选中的视频尺寸执行。默认保持原屏幕分辨率，旧版设置无需迁移。低分辨率设置同时接入现有共用无线配置读取以保持一致，但不恢复无线入口或启动无线适配。

非调试测试包版本为 `0.3.6-android4-nissan-stable2`，本机输出 `D:/git/openhc/OpenHC-0.3.6-android4-nissan-stable2.apk`；签名与 stable1 一致、debuggable 关闭、Root USB 辅助程序保留。已通过 242 项应用测试、359 项平台测试及发布构建。车机当前未连接 ADB，尚未安装或实车验证；需要确认手机实际接受分辨率、触控正确、投屏返回／重连，以及音画效果，不能将单元测试代替这些验证。

用户追加的后续需求：优化应用启动性能、加强音视频稳定性；当前主观反馈音频会有“爆音”。爆音原因尚未确定，不能直接归因于旧硬件、音量、解码或缓冲不足。本轮仅记录和只读检查，未调整播放参数或部署新版本。

用户明确可接受 30 帧，后续以稳定优先评估固定 30fps。最近可用调试日志中向手机声明的是 1280×720@54fps（自动档），稳定播放阶段实际收到约 25–30fps；稳定版安装后设置备份未显式保存 fps，沿用默认自动档。未取得新的现场日志前不能断言当前每次连接的协商值。可在“画面流畅度”选择 30 帧，下一次连接生效；本轮车机不在线，尚未替用户修改设备设置。

- 启动性能：分别测量冷启动到首页可操作、首页到手机检测／连接就绪、连接到首帧／首段音频的耗时；检查主线程 I/O、Root 检查及组件初始化，延后非必要任务。不能以延后连接初始化换取表面上更快的首页。
- 音频优先：采集爆音发生时的连接批次、播放场景、格式／采样率／声道、接收间隔、队列水位、软件欠载、丢块／削峰、AudioTrack 写入耗时及错误、音轨重建和焦点切换。区分持续播放爆音与开始／暂停／导航插播／重连瞬间的爆音。
- 当前实现线索：`AudioTuning.kt` 默认起播 80ms、队列目标 100ms、硬上限 300ms、AudioTrack 请求缓冲 40ms（实际不小于系统最小值）；代码默认值不代表设备当前生效设置。检查欠载后重启、削峰跳样、短写及格式切换是否引入不连续。Android 4 无法依赖新版系统 underrun 统计，应保留软件侧观测。增大缓冲只能作为对照实验，需要同时评估延迟和音画同步。
- 视频：记录接收帧率／码率、解码及渲染耗时、积压／丢帧、关键帧等待、MediaCodec 错误与 Surface 生命周期，区分传输、解码和显示问题；评估视频负载是否影响音频供给。
- 验收：持续音乐、导航与音乐混播、语音／通话切换、首页和后台切换、异常恢复，比较爆音频次、卡顿、音画同步与资源占用。先建立基线，再做单项调整；不能仅凭日志无报错判定音质正常。

2026-12-06 本轮检查时 ADB 无在线设备，尚未采集本次爆音现场日志。后续结合用户复现时段与导出日志定位。

已有线索：仓库外 `D:/git/openhc/.analysis/device-log-20261206-root-usb10-success.log` 在 15:09:59.184 和 15:10:18.030 记录媒体缓冲放空并暂停重新攒数据；同次会话有视频解码跟不上送帧速度的提示。这是旧调试包测试记录，不能认定与用户当前爆音同时发生，后续需关联复现时间验证。另应检查 `AudioPlayer.writePcm` 在写入返回 0 时退出循环、未写完数据的处理是否会导致音频不连续，当前仅为代码排查项，未证明是本次根因。

### 亿连音视频参考分析

用户反馈：同台车机上亿连的画面流畅度可接受，但音频延迟明显。对照时手机与协议不同（亿连此前使用旧 Android 手机），不能把差异全部归因于车机解码器。以下仅为 APK 静态证据，未测得亿连现场端到端延迟或有效视频帧率。

已核验本机 `.analysis/easyconn/easyconn.apk` 与用户提供的“亿连手机互联（车机端）.apk.1” SHA-256 一致。反编译资料位于仓库外 `D:/git/openhc/.analysis/easyconn/decompiled/sources/`。

- 视频：`net/easyconn/framework/video/EcVideoPlayer.java` 使用系统 MediaCodec 解 H.264，输出到 Surface；独立 render_thread 取输出并立即 releaseOutputBuffer(render=true)。支持配置解码器名称和颜色格式。输入 dequeueInputBuffer(-1) 无限等待，不能原样借用此行为处理断联，否则有阻塞风险。
- `net/easyconn/ui/fragment/MirrorFragment.java` 的 initSurface 将 enableSoftDecode 设为 false；包中虽有软件解码实现，不能据此说用户实际用的是软件解码。
- `net/easyconn/framework/sdkservice/EcSdkManager.java` 创建 ECMirrorConfig 时使用宽高乘 SCALE_SCREEN，quality 参数为 4194304。静态 Java 未证明其真实协商帧率、手机实际发送尺寸／码率，也不能仅凭 quality 数值断言现场实测码率。配置还可能受车机 `/etc/ec.conf` 影响。
- 音频：`net/easyconn/framework/ecaudio/StandardEcAudioTrack.java` 在 Android 4 使用 AudioTrack 流式播放，缓冲为系统 getMinBufferSize；`audiobase/AbstractEcAudioTrack.java` 按格式／声道／采样率缓存音轨，直接 write。
- `audiobase/AbstractEcAudioManager.java` 分音乐、TTS、VR、对讲维护 ConcurrentLinkedQueue 和播放工作线程，当前可见队列无容量上限，逐块播放，未见按实时延迟稳态削峰的逻辑。因此积压存在导致延迟的可能，未证明是用户现场根因。
- 代码存在 getPreCacheTime=200ms，但 isPreCacheEnabled 默认 false，已查到的 StandardEcAudioManager 无覆盖。不能宣称亿连固定预缓存 200ms，更不能据此解释全部音频延迟。音量渐变机制同样有实现但默认关闭，不能当作已启用特性。
- Android 主服务 `EasyConnectService.java:118` 创建 StandardEcAudioManager。包内另有 AirPlay 专用的 `net/easyconn/airplay/AirplayMediaRenderListener.java`，会先攒 64 个块再播放；若每块为 2048 字节且为 44.1kHz 双声道 16 位 PCM，预缓存约 743ms（实际块长未证明）。这是另一条播放路径，不能用来解释用户旧 Android 手机连接亿连时的延迟。

对 OpenHC 的借鉴方向：保留硬件解码到 Surface 的路径，先以固定 30fps 验证，再评估同比例低分辨率档；音频将接收、排队和写入耗时分开统计，保持队列有界，检查欠载重启与丢块是否造成波形不连续。适量增加缓冲、淡入淡出或平滑削峰只能作为待验证方案，需要量化爆音和延迟，不能直接照搬亿连队列策略。当前未修改解码／播放代码。

### 方向盘扩展暂缓

方向盘扩展功能暂不实施。保留已验证的上一首、下一首行为。下列候选项仅作后续开发记录，未经用户再次明确要求，不修改映射、不增加长按功能、不据此构建或安装新包。

## 已验证的版本与设备

- 车辆：用户的 2020 款日产天籁；车机 HSAE NTDA3，Android 4.4.3 / API 19，系统显示版本 NTDA3_P350。
- 当前安装：`0.3.6-android4-nissan-stable1`，非调试构建，保留 Root USB 与日产按键适配。
- 对应源码提交：`bd15074`（`android4-support` 分支）。
- 用户已实车确认方向盘上一首、下一首生效；其他按键能力未实车验证。用户此前表示主要只有上一首、下一首两个按键。

## 当前实现

这台车机的原厂按键未作为普通 Android KeyEvent 送到 OpenHC。当前通过 Root 只读原厂 `com.hsae.core` 的实时日志获取事件，再通过现有 HiCar 回控连接发送媒体按键。

| 原厂键码 | 含义 | 发往手机的 Android 键码 |
| --- | --- | --- |
| 26 / W_SEEK_UP | 上一首 | 88 / MEDIA_PREVIOUS |
| 27 / W_SEEK_DOWN | 下一首 | 87 / MEDIA_NEXT |

原厂动作：4 为 SHORT_DOWN，3 为 LONG_DOWN，1 为 SHORT_UP，2 为 LONG_UP。当前在按下后松键时只切换一首；忽略长按重复事件，避免一次操作切多首。当前未给长按分配独立功能。

辅助程序限定 HSAE、NTDA3、API 16–20，校验原厂进程 UID/PID 和本地套接字对端，仅接收键码 26/27。实时标记用于排除历史日志；连接结束时清理本次辅助进程。不修改原厂服务或系统按键布局。

## 后续候选能力（均暂缓）

| 能力 | 已知依据与验证边界 |
| --- | --- |
| 长按播放／暂停 | 原厂可区分长短按，OpenHC 已有 PLAY_PAUSE 指令；仍需修改策略及验证手机响应。可作为后续优先项，但尚未确定具体长按映射。 |
| 快进／快退 | OpenHC 已有媒体键转发能力；实际效果依赖手机播放器，未验证。 |
| 音量加减 | 原厂定义 W_VOLUME_UP=30、W_VOLUME_DOWN=31；可先测试原厂对车机音量的控制，不能据此认定已接入 HiCar。 |
| 接听／挂断 | 原厂定义 ANSWER_CALL=32、END_CALL=33；HiCar 接入路径和手机响应尚未验证。 |
| 语音唤醒 | 原厂定义 START_VR=44；这不等于可直接唤起手机小艺，需要单独研究和实测。 |
| MODE／音源切换 | 原厂定义 MODE=58、SOURCE=60；存在原厂音源切换副作用，需要先确认事件及冲突处理。 |

原厂常量存在不代表当前车辆配有对应实体按键，也不代表当前只接收 26/27 的辅助程序会接收这些事件。

## 源码与验证入口

- `app/src/rootHelper/java/io/github/gcbond/openhc/root/RootNissanKeys.java`：原厂实时日志筛选与 Root 辅助进程。
- `app/src/main/kotlin/io/github/gcbond/openhc/input/NissanSteeringBridge.kt`：应用侧桥接及生命周期。
- `app/src/main/kotlin/io/github/gcbond/openhc/input/NissanSteeringPolicy.kt`：当前按键映射、松键触发与去重。
- `app/src/main/kotlin/io/github/gcbond/openhc/input/MediaKeys.kt`：媒体事件合流与回控发送。
- `platform/src/main/kotlin/io/github/gcbond/openhc/platform/media/MediaKeyForwarder.kt`：播放、暂停、切歌、停止及快进快退媒体键能力。
- `app/src/test/kotlin/io/github/gcbond/openhc/input/NissanSteeringPolicyTest.kt`：策略单元测试。
- `tools/verification/NissanKeysHostCheck.java`、`NissanKeysRuntimeCheck.java`：事件筛选及设备端 Root、日志可见性、辅助程序退出检查。

原厂反编译资料位于仓库外的本机目录 `D:/git/openhc/.analysis/steering-result-20261206/`，其中 `autocore-src/sources/com/hsae/autosdk/hmi/HmiConst.java` 包含上述常量，`autocore-src/sources/com/hsae/core/hmi/HmiManager.java` 包含原厂路由处理。此资料未纳入仓库，新环境可能不存在。

后续如恢复开发，应先备份当前稳定 APK 和配对设置，采集目标键的短按／长按事件，再选择映射并验证每次操作仅触发一次、原厂行为冲突、拔线重连和退出投屏后的行为。
