# 日产车机适配与后续优化记录

当前维护 `v4` 的 HSAE NTDA3_P350。实车为 vehicle13，vehicle14 已通过本地测试、日产 Lint 和发布构建，未安装。请先看[连接设计与权限](docs/NISSAN_CONNECTIONS.md)和[启动分析](docs/vehicle14-startup.md)。下文按历史版本保留当时的结论。

## 历史记录

更新日期：2026-12-12。

仓库：<https://github.com/whuandyx/OpenHC4OldNissan>。唯一维护分支为 `v4`，从已验证的 Android 4 适配提交 `bd15074` 建立。后续仅围绕当前 2020 款日产天籁／HSAE NTDA3／Android 4.4.3 车机优化，不再维护独立 Android 6 产品线；无线仅在 P350 开放手动扫码，其他方向盘按键扩展继续搁置。

当时源码为 audio12：1009 项测试及日产非调试构建通过；最近实车采集为 audio9，audio12 尚待安装和真实行驶验证。维护约定见 `AGENTS.md`。

分支收敛时 CI 对齐日产发布变体：全部 core 测试、platform release 单元测试、app NissanRelease 单元测试、应用 lintNissanRelease 和 NissanRelease 构建。通用 `check` 的平台 Lint 仍有历史问题（蓝牙权限声明、热点反射异常及 Root USB/ZipFile 的低 API Closeable 转换），未在本次扩大修改；不要把日产 CI 通过说成通用平台 Lint 已清零。新增按键唤醒的 LocalSocket.use 已改为 owner 显式关闭；图标保留现有随 APK 打包的 AndroidX 解析器，受限 API 检查仅在该封装处说明并局部允许。

## 连接方案与后续优先级

### stable5：连接后退回系统主页与重启回连排查

2026-12-12 实车 stable4 日志中，三份 tombstone 均指向 `NissanSteering` 线程：`LocalSocket` JNI 的 `jniGetFDFromFileDescriptor` 发生 SIGSEGV。连接已进入 PROJECTING／VideoStarted，随后媒体焦点变化停止按键监听，应用进程崩溃并露出系统主页。方向盘实体键用户已测试，不要求重复测键，也不扩展键位。

- 应用侧由监听线程独占 socket 的读与关闭；停止只设置标志，用自连接唤醒 accept、有限读超时退出，不跨线程关闭 FD。Root 辅助程序同样隔离写入与关闭，停止自己的 logcat 子进程。
- 实车 API 19 的 LocalSocket 超时表现为普通 `IOException("Try again")`，需按空闲处理；连接重置、无效 FD 等其他错误仍退出。流式组行保留超时前的半行，整行拒绝超长／非 ASCII 数据。
- 未完成控制端口只允许同一次系统启动内接管；跨启动、旧格式或无法读取 boot_id 时不复用。此防护不修改配对数据，也不能单独解释本次重启失败。
- 新增仅 debug 的 `NissanKeysStressActivity`。实际应用 UID 下连续 18 次启动／重复停止通过，其中 5 次已收到 READY，且覆盖原厂日志可见性；未新增 tombstone。独立 Root 辅助程序的实时标记、原厂日志可见性和断开退出检查也通过。
- stable5 的 262 项应用测试、377 项平台测试与非调试发布构建通过；APK 沿用现有签名，Root USB 开启，发布包不包含压力测试 Activity。本机安装包为 `D:/git/openhc/OpenHC-0.3.6-android4-nissan-stable5.apk`。
- SuperSU 发现包名规则变回临时／询问，覆盖了 UID 允许规则；现场恢复此包的永久允许、关闭通知，保留其他应用设置。覆盖安装后需核查，不能把 `su -c id` 成功等同于所有辅助命令均已授权。

重启首次失败尚未解决：两次失败均已发送 carInfo 并启动 NCM，但 USB RX 持续为 0，未进入认证；第二次已换新端口仍失败。随后 PIN 配对成功，且之后多次 TRUSTED_RECONNECT 成功，信任文件与已知成功备份一致，暂无证据表明车机丢失配对。用户确认首次失败时手机未弹卡片。保留手机记录做修复后冷启动复测，不以删除记录作为默认操作。

后续若继续出现零 RX，检查手机缓存的 USB 网络发现、ARP／mDNS 与 NCM 收包。当前用户态栈未实现主动 mDNS 公告，仅为待查兼容点；本次未修改认证、未加入 mDNS，不得宣称已解决冷启动回连。

### stable4 实施记录

用户已明确要求实施性能统计、异常恢复和视频积压处理。本轮以 stable3 为基线，保持无线暂缓、方向盘扩展暂缓。

- 性能统计：新增首页入口与可选投屏入口；对话框每秒刷新文字，不重建视频 Surface；关闭／后台后停止面板 CPU、内存与额外音频快照采样。使用已有视频统计及轻量音频内存快照，音频按会话代数保护，旧会话不能覆盖新会话。可手动记录至诊断日志，关闭日志时明确提示未记录。旧系统不可用的指标显示未知，不能当作零或端到端时延。
- 异常恢复：设置开关默认关闭，最多 1～3 次，2／5／10 秒退避。仅在允许重启的临时故障、旧资源彻底收尾后恢复；不得跳过 carInfo 后的拔线保护、认证／授权或用户停止。预算耗尽不可因回到首页或重复 USB 广播无限重置；需稳定投屏一段时间后才重置，关闭开关取消等待。主线程仅在首页监听恢复状态以避免统计或预算变化导致投屏 Surface 重建。
- 视频积压：设置提供原有、低延迟、流畅三档，默认原有。新策略限制待送队列帧数、字节和年龄，清理时保留 H.264 关键帧重同步；不能承诺中断厂商 codec 内的阻塞调用，不能将本机待送队列时限称作端到端延迟上限。界面在下次连接生效并提示重连。

构建验证：256 项应用测试、377 项平台测试及非调试发布构建通过，最终版本 `0.3.6-android4-nissan-stable4`，保留原签名、Root USB 与方向盘辅助程序。安装包已复制到 `E:/OpenHC-0.3.6-android4-nissan-stable4.apk`（已确认 E 盘为 USB 闪存盘），写入刷新后 SHA-256 与本机副本一致。本机副本为 `D:/git/openhc/OpenHC-0.3.6-android4-nissan-stable4.apk`。

验收修正：清理超时／执行器未退出时禁止自动恢复；VPN 权限撤销不自动重试；取消恢复后独立闩锁阻止 USB 重新枚举或回前台自动重开，明确手动开始才解除；耗尽状态不能被刷新设置清除；恢复等待提供立即重试和停止按钮。视频断档标记绑定到丢弃后真正保留的帧，已出队旧帧不能误消费未来断档，解码线程直送也不得越过已经排队的帧。

车机当前没有在线 ADB，未安装或实车验证。现场至少测试：面板反复打开关闭与退出后台、两档新积压策略下关键帧恢复和触控、可重试故障有限恢复、关闭／停止取消、耗尽后不自动绕过、需要拔线与重新配对的提示保持正确。

用户决定搁置无线方案，后续重点加强有线连接稳定性，特别是异常断联后的恢复能力。最初仅记录方向，随后按用户要求开始 stable4 的有限恢复开发，见上方实施记录。不要自行恢复无线入口、修改蓝牙栈或购买／适配外接无线设备。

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

#### 音频优化与待办

2026-12-12 实车音频对照：stable5 APK 的经典档在约 3 分钟媒体输入期间累计 58 次放空（之后又一次停止），媒体累计起播窗口丢 2629ms、突发丢 3936ms。只将设置改为稳定优化，保持 PCM、TCP、多路分流、自动声道和视频设置不变；12:03:07–12:05:19 复测用户反馈“效果好很多”。这轮媒体末段停止前 8 次放空，导航累计 22 次（播报间歇也会正常放空，不能直接当作爆音次数）。媒体持续送包至拔线前，无播放器失败事件、无再次永久无声的日志证据。

稳定档仍有突发积压，媒体累计突发丢 805ms、稳态削峰丢 453ms；49 份媒体延迟快照为 111–527ms，中位数 361ms，5 份导航快照为 91–166ms。均为应用侧估计，不含手机生成／传输的完整耗时，不能当端到端测量。两轮时长和播报内容不同，不能以计数直接承诺改善百分比。保留稳定档继续用，不因一次短测宣称已解决全部音频故障。

静态审查另发现两项待修复风险：`AudioFocusPolicy.request/update` 保留上一次导航的 `soundStoppedAt`，新请求可能立即被旧截止时间释放（前一轮日志有对应现象）；`AudioOutput` 收到播放器 fatal 后未淘汰死播放器，后续数据仍可能复用它而不再出声。本轮未触发 fatal，不能据此解释此前全部无声；修复需有超时状态与有限重建的回归测试，禁止无限重建或抢占原厂通话焦点。本轮对照只改设置，未部署这些源码修复。

随后较长的 stable5 测试仍反馈导航爆音，音乐积压后加速且音调升高。新日志媒体放空达到 217 次、突发丢 33562ms，导航达到 188 次，一句话内可每约 400～700ms 反复起停，不能用句间停顿解释。存在 RTP 序号不连续和集中补送；它们支持输入不平稳，但不能单独证明发生在哪层，更不能用跳块直接解释音调升高。此前“短测效果改善”不等于长时间混播已稳定。

`nissan-audio6` 保持稳定档参数，修复新导航请求／定时释放残留的 `soundStoppedAt` 并加回归测试；新增每路累计输入帧速率、音轨播放头推进速率、系统报告的轨采样率／设定播放速率、音量与 RTP 序号／时间戳／包长日志，不记录音频内容。输出时钟统计在换轨／flush 后重新计时，支持 32 位播放头回绕；短于有效窗口显示未知，不伪造零值。连续超限丢块事件改为每秒累计汇总，500 包统计仍保留总量，减少音频线程同步写日志压力。未实现变速、重采样、扩大缓冲或死播放器重建。

重启测试日志补充：修复应用启动标记在落盘出口初始化前打印、导致仅 logcat 可见的问题；记录 BOOT_COMPLETED、开机已过时长、标准 USB 枚举数、控制端口是否有启动标识／同次启动／允许复用。仅输出比较结论，不输出 boot_id 或配对材料。晚些实车冷启动复测应保留手机配对；失败后等待约 20～30 秒，及时导出日志，勿先删除记录或反复重启覆盖现场。

audio6 已通过 262 项应用测试、381 项平台测试及非调试构建，并覆盖安装到实车，已确认启动快照写入私有诊断文件。UID、手动身份、信任文件、稳定音频模式与开机组件保留；仅恢复 OpenHC 对应的 SuperSU 永久允许规则。安装包本机路径 `D:/git/openhc/OpenHC-0.3.6-android4-nissan-audio6.apk`。完整冷启动与新音频时钟诊断仍待用户晚些测试，不以当前电脑连接状态代替验证。

#### audio6 当日下午实测结果（2026-12-12）

现场资料位于仓库外 `.analysis/audio6-result-20261212/`。16:44 收到 BOOT_COMPLETED（开机约 67 秒），本次第 1 次连接在 16:44:26.124 完成 TRUSTED_RECONNECT，16:44:32.506 进入投屏，持续至 16:55:36 主动拔线；Root 检查、权限、句柄和 NCM 初始化均成功，无新增 tombstone。这证明本轮重启后已有配对能够回连，不代表所有冷启动场景已解决。文件开头有少量启动行被滚动裁剪，但保留开机广播、认证和投屏全过程。

用户确认仍有导航爆音、音乐变调快放。媒体最后完整统计为 114000 包、42 次放空、累计突发丢 70933ms、稳态削峰丢 1450ms；导航为 24500 包、156 次放空、无超限丢块。放空不能全部等同爆音，但导航有大量同一焦点持有期间的短间隔暂停／恢复，明确不只是自然句间停顿。

导航焦点申请／释放各 30 次，最短持有约 596ms，未再出现原先几毫秒内立即释放，旧超时修复有效。本轮未见投屏过程中原厂蓝牙抢焦点；蓝牙音乐拿回焦点发生在 16:55:36 拔线、OpenHC 放弃之后。没有播放器 Failed，也没有媒体压低／恢复或持续静音事件，不能将这轮故障归因于蓝牙或音量跳变。

音轨创建报告采样率与播放速率均 48000Hz。媒体 223 份有效输出推进速率快照中位 47080 帧/秒、最大 53274 帧/秒（约 250ms 短窗口，有调度／播放头量化误差）；未见持续倍速推进。16:54 附近输入窗口峰值约 119092 帧/秒，而输出仍约 47337 帧/秒，支持集中补送和积压。快照输入窗口与输出窗口不完全同时，不能拿单点相除测真实变速比例。用户听到的音调变化仍未解释，下一步需核查接收／调度延迟、PCM 格式及必要的系统输出时钟；不能以丢块直接解释变调，也不能把 RTP 时间戳直接假设成 48k 采样计数。

视频活动解码期间大多均值 10～20ms、队列 0～1；16:44:41、16:47:18、16:49:56 三个时段发生实际队列超限、等待关键帧，首个时段到 16:44:59 的统计才恢复解码，不能把所有问题只归为音频。另有多次 Surface 被倒车影像等界面覆盖而离开，随后均重建解码器并继续出帧；这些后台缓存清理产生的丢帧必须与前台解码器超限区分。未见本轮 OpenHC 崩溃或永久解码挂死，仍需减少突发积压与等待关键帧的停顿。下一轮单项对照可固定 30fps，保留音频配置以区分共享接收／调度压力。

用户随后要求开始音频优化，并提供切换选项，取代此前“本轮仅列待办”的实施范围。`nissan-stable3` 新增原有模式（默认）与稳定优化（试验），下一次连接生效，设置变更纳入重连提醒。

稳定档参数：起播 120ms／目标 160ms／上限 400ms，音轨请求 80ms（实际不小于系统最小值）；稳态削峰等待 4 秒、间隔 500ms、每次约 5ms（至少一块），关闭起播窗口直接削峰。起播／欠载恢复从零做 5ms 短过渡，原始 PCM 丢块后从上次输出采样做短过渡；AAC 因解码输出可能滞后，不按压缩块边界触发过渡，仅在起播／恢复时处理。过渡不增加采样帧数，不改编码或声道。该过渡不等于完整消除暂停／硬件输出时的爆音，也不是时间拉伸或真正跨块重叠混音。

两档共用写入修复：短写保留剩余数据，返回 0 时按 5ms 等待重试，约 1 秒或 200 次仍无进展则报告本路失败；负值／非法返回长度保留已写计数并报告失败。该超时只能限制反复返回 0 的情况，不能中断已经阻塞在系统内的 write 调用。队列明确标记丢块边界，取走当前块之后发生的削峰标记下一块，不提前处理当前块。

日志输出模式名称、短过渡时长与实际播放参数，并沿用欠载／丢块／延迟和写入失败日志。测试时先将声音延后设为 0；需要对比实际爆音和延迟，不能宣称已根治爆音。

构建验证：243 项应用测试、369 项平台测试及 `assembleNissanRelease` 通过，覆盖缓冲档位、跨块／多声道短过渡、零写重试及取消、短写／错误返回和丢块边界。非调试、Root USB 保留、签名与现有包一致；尚无在线车机，未安装或进行听感与延迟实测。

- [ ] 定位持续播放及切歌／导航插播／重连时的爆音，采集欠载、丢块、短写与音轨启停证据。
- [ ] 测量端到端音频延迟，建立缓冲与延迟对照，避免为了流畅引入明显延迟。
- [ ] 根据测量结果验证有界缓冲、欠载恢复与波形连续性方案，再检查音画同步。

以上未勾选项继续跟踪实车效果与根因；稳定模式属于可回退的试验策略，尚不能替代现场诊断。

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

补充系统侧证据：16:53:37、16:53:46、16:53:53、16:54:25，OpenHC 进程的 AudioTrack 报告 disabled due to previous underrun, restarting；相邻时段 AudioFlinger 出现 BUFFER TIMEOUT。证明音轨确有欠载／重新启用，尚不能据此确定是导航或媒体哪一路，也不能单独解释音调升高。当前 flinger 快照是在拔线后抓取、无活动 OpenHC 音轨，不能据 44.1k HAL 快照断定投屏期间格式错误。

#### audio7 连续输出修复

用户随后澄清不是明确音调升高，而是声音忽快忽慢、像倍速播放，并要求实施修复。当前以稳定 PCM 短断供的频繁 pause/flush/play 为第一项修复，保留原有 120/160/400ms 队列与 80ms 音轨参数，不同时扩大缓冲或禁用削峰。

- 新 `PcmContinuity` 只用于 STABLE + PCM_16 + MEDIA/NAVIGATION/ASSISTANT；CLASSIC、AAC、CALL、RINGTONE 沿用原路径。
- 起播／长停顿恢复时先写入不超过半个请求音轨缓冲、最多 60ms 的真实 PCM，再 play，避免空轨启动及暂停状态下过量阻塞写。
- 短断供在低水位时以 10ms 块淡出到零并补静音，每次连续空档最多 200ms；输入帧数和软件队列不包含静音，音轨写入计数包含实际写成功的静音。真实 PCM 返回后淡入，不额外发 Resumed／焦点请求。
- 长时间无数据后原子确认队列仍为空，再 pause；不 flush、不重置播放头／累计写入计数。重新起播仍按门槛预填，避免重播旧的非零尾音和刚入队数据被误停。
- 增加 USB 帧入队到处理的等待时间、协议单轮工作耗时、待处理／待发队列长度的两秒汇总日志，不改变网络调度顺序，不记录音视频内容或地址。
- 新增状态／淡出／预填／原子停播测试。debug 专用静音真机检查：四轮 300ms 断供及补送，Started=1、Resumed=0、Starved=0、overflow=0；随后长停顿 Starved=1，恢复 Resumed=1，最终 released=true，同进程无 AudioTrack 欠载重启警告。此为可控静音数据检查，不能当成真实导航爆音或音乐快慢已经解决的听感验收。

连续静音会填补短空档，无法重建已经丢失的声音，也不能消除无限持续的网络突发；400ms 硬上限仍可能丢旧数据。下一轮需对比真实混播的补静音量、驱动欠载重启、丢块、USB 排队耗时和用户听感，再决定是否单独调整积压策略。不要用新的 Starved 次数直接与旧版作等价听感比较，因为短空档现在单独计入“短断供补静音”。

audio7 最终验证：262 项应用测试、386 项平台测试共 648 项通过，非调试发布构建通过；签名沿用原包，debug 自检 Activity 未打入发布包。已覆盖安装并打开首页，UID、配对文件、手动身份、音频设置（stable）和开机组件均保留；恢复 OpenHC 的 SuperSU 永久允许。APK 备份 `D:/git/openhc/OpenHC-0.3.6-android4-nissan-audio7.apk`。真实音乐／导航仍待用户复测，静音检查不能替代听感验收。

audio7 后续实测（17:20–17:26，仓库外 `.analysis/audio7-result-20261212/`）：用户反馈只有导航仍爆音，且音乐进度正常时会完全无声，未手动暂停或切输出。媒体至 17:24:09 的统计为 36000 包、0 次放空、突发丢 224ms、削峰丢 464ms；17:24:10.896 首次放空，随后无更多 500 包统计或 Resumed，导航焦点与视频仍继续。未见 Failed，不能判定死播放器或 phone 未发送，因为现有日志未按音频 TCP 原始字节持续统计；需要分辨传输／解析层与播放层。

小艺在 17:25:07.661 才进入使用、17:25:13.912 退出，并将媒体音量恢复正常，晚于无声开始，时间顺序不支持它是本轮断流起因。第一段导航（17:20:39–50）统计显示连续供数、0 短断供和 0 放空直至尾段，导航爆音不应再全部归因于欠载。用户暂未单独对比“只导航”和“音乐混播”。

准备单项 A/B：保留 audio7 APK、stable 模式、PCM/TCP、音质和原缓冲，仅关闭 `debug_multi_bus`；已备份原音频设置、写入并复查为 false，主页已打开。目的是请手机混合媒体／导航到单路，减少并行音轨并定位分流问题；手机是否接受以及是否恢复声音，仍需下一轮日志验证。未切 UDP，未清配对，未部署新源码修复。下一轮按音乐→导航混播→小艺退出后恢复的顺序测试。

单路混合后用户反馈“基本没问题”，但仍偶发音频卡顿、快速追赶，接近路口减速等红灯前明显；确认这些严重时刻一直显示 HiCar，没有切换摄像头／原厂界面。本轮记录位于 `.analysis/singlebus-result-20261212/`，实际媒体合流为第 3 路，累计最终 138500 包、8 次长欠载、短断供补静音 20240ms、超限丢 35962ms、稳态丢 1984ms。累计值含文件滚动前的数据，两轮场景／时长不同，不能据此直接给改善百分比。

共享接收／协议调度拥堵有直接证据：17:42:08–18 待处理约 74–100 个以太网帧，最长排队约 372–540ms，音频超限丢弃同步增长；17:42:13 视频发生队列超限。17:44:00–06 排队约 493–597ms，17:44:03 视频超限且音频累计丢弃从 14666ms 升至 16026ms。活动解码平均仍多为十几毫秒，不能把共享排队简单归为硬解码器解不动。画面变化、路口提示、CPU／GC 等均可能加剧突发，但日志没有道路位置、视频字节码率或精确用户时间，尚不能证明路口画面变化是唯一原因。

下一单项对照已准备：从自动帧率改为固定 30fps，保留 75% 分辨率（本车当前实际 960×540）、单路混合、stable/PCM/TCP 及音频缓冲。已备份设置并复查 fps=30、resolution_scale_percent=75、手动身份未变化；audio7 APK 不变。下一次手机重连后核验实际协商帧率和音频排队是否改善。没有改动网络调度或盲目丢弃原始 TCP 帧。

#### audio8 音频连接恢复（2026-12-12）

18:01–18:26 的 audio7 日志确认：18:17:55 手机重置音频 TCP，播放器随数据连接关闭；18:17:56 手机请求 RESETUP，旧实现未应答，此后视频仍正常。这能解释本轮持续无声，但不能解释所有爆音或整体断联。安装前重新采集应用日志、logcat、dmesg、AudioFlinger 和音频服务快照；应用日志与此前采集一致，没有新增投屏测试。

audio8 对有效的当前音频会话 RESETUP 回 200，沿用格式／传输参数，关闭旧音频端点并新建监听，再发 SETUP。必须创建新的 acceptId：ReceiverSession 仅允许 OPENING 端点接受连接，旧 CLOSED 端点不能复用。重复请求仅应答；未知会话不改动活动音频；忽略旧 SETUP 应答和旧端点回调。视频和认证不重建。

989 项测试通过，包含模拟 RST→RESETUP→新监听／新 SETUP→新连接继续接收 PCM 的会话集成测试；非调试 nissanRelease 构建通过。已覆盖安装 audio8，保留配对、音频和画面设置，恢复 OpenHC 的 SuperSU 永久允许，启动首页成功。保留 stable、单路混合、30fps、75% 分辨率。APK 位于 `D:/git/openhc/OpenHC-0.3.6-android4-nissan-audio8.apk`。真实手机 RESETUP 恢复效果仍待复测。

整体断联另有独立证据：18:10:07、18:13:36、18:25:03 的非音频 TCP 通道收到手机 RST，约 30 秒后手机发送投屏 TEARDOWN；现有日志不足以精确确定该端口角色或手机关闭原因。另两次连接停留在 USB 模式切换，随后 user_stop。未见对应 OpenHC 崩溃，不能把这些问题全部归因于音频 RESETUP，也不能声称 audio8 已解决所有断联。

#### audio9 等待连接空转修复

audio11 已实现 USB 用户态视频解包线程拆分：`VideoWorkSession` 的 prepare/complete 仅协议线程运行，process 仅独立串行视频线程运行。AUDIO/DMSDP/control 保持协议线程，不能直接并发 SessionLogic.onData 或共享 DMSDP cipher/router/out。ReceiverSession 视频帧计数为 AtomicLong、断档为并发队列、ended 为 volatile；首帧/错误仍回协议线程。BoundedVideoWorker 容量包含正在处理的数据，2MiB/256 块；视频 TCP EOF 用 fence 排在全部已读字节之后；finally 先 session.stop 再关队列/等待线程，旧任务及完成回调失效。满队列不丢任意密文字节，明确结束本次连接，实测需观察是否触发上限。TUN/无线 SocketRunner 保持原实现。新增阻塞视频时音频/控制仍可处理、旧任务/错误失效、加密向量帧哈希一致，以及 worker 顺序/容量/EOF/退出测试。

audio11 验证：997 项测试通过、0 失败/跳过，非调试构建通过，签名与已安装包一致。APK 为 `D:/git/openhc/OpenHC-0.3.6-android4-nissan-audio11.apk`。构建后 ADB 无设备，尚未安装及实车验收；不得声称已经解决所有卡顿、快播或无声。

audio12 已完成视频生命周期专项加固，详情与复现证据见 `docs/AUDIO_ANALYSIS_2026-12-12.md` 最后一节。USB 启动与收尾通过 UsbRunnerLifecycle 同一锁互斥；视频 worker 真正退出才算 runner 终止，异常关闭队列并回协议线程；FIN 和 RST/解包错误竞态有真实 NTB/TCP 回归测试。被动连接重复 accept 覆盖资源状态及 listener.pending 不释放也已测试复现并修复。1009 项测试／非调试构建通过，audio12 APK 在 D:/git/openhc，尚无设备安装或实车结果。审查工作树 wired-recovery 仅同步 USB 启动闸门修复及四项测试，其 255 项应用测试和 debug 构建通过，未合并其他适配改动。

后续 audio9 19:37–19:46 实测分析及 audio10 修改详见 `docs/AUDIO_ANALYSIS_2026-12-12.md`。audio10 已构建、990 项测试通过、签名匹配；当前 ADB 无设备，尚未安装。不要将源码复现的 TCP 补洞活锁当作本轮最后无声已确认根因，也不要把每 500 包统计停止等同于手机绝对没有再发一个包。

19:31 采集时用户尚未用 audio8 投屏。发现 WAITING_FOR_PHONE 时 SessionWatch 线程持续 RUNNABLE、占满单个核心；SIGQUIT 堆栈定位 watchTermination 的循环。awaitRunnerTermination 在 userStackMode 且 usbRunner 尚未创建时直接返回 false，缺少等待。audio9 将此路径改为最多每 250ms 检查一次，并将跨线程发布的 usbRunner 标为 volatile；执行器创建后的 awaitTermination 行为不变。此缺陷仅证明等待阶段空转，不能当成投屏期间快放的已确认根因。

262 项应用测试及非调试构建通过，已覆盖安装 audio9、恢复 OpenHC 永久 Root 授权并保留配对／设置；等待线程实机检查与日志保存于仓库外 `.analysis/audio8-result-20261212-193114/`。保留 audio8 的 RESETUP 修复，音频听感及重连仍待用户下一轮实测。APK：`D:/git/openhc/OpenHC-0.3.6-android4-nissan-audio9.apk`。

## audio13：离线诊断与有界恢复（2026-12-13）

- 实施范围为离线诊断、音频稳定、有线恢复、视频稳定；另优化构建入口。方向盘其他键、小艺、无线仍搁置。
- 日志改为单写线程有界队列与会话轮转，记录墙钟/单调时间与结构化指标；保留最近有效投屏、故障和当前等待会话。异常计数文件损坏也不覆盖旧会话。
- 故障按90秒限频，保存最新两份前后现场；Root固定命令快照分别记录实际UID、退出码、超时、截断与耗时。无root仍能导出应用日志。关闭诊断时不自动执行系统命令。
- UI导出/分享改后台ZIP，优先可写USB；临时文件完成同步后才改成功文件名。默认不采集音视频及身份文件，导出使用白名单与脱敏。
- 音频添加输入/队列/写入/播放头及进度年龄、PCM峰值/削波统计；确认fatal后收到新有效输入才允许受限替换，不将正常暂停当故障。每路连接最多两次，不因Started立即复位；原生资源释放仍由owner线程负责。
- USB入站队列有界背压，TCP窗口计入未读字节，读取后通告窗口恢复；出站不再删除最老NTB；部分接受的协议Write保留尾部FIFO。具体异常收尾与新增回归见后续验收记录。
- 视频解码参数和算法保持原策略；复核独立解包的FIFO、EOF屏障、错误优先和实际线程退出；积压/解码异常纳入自动诊断。
- 构建使用tools/build-nissan.ps1按core/platform/app/full运行；configuration cache可复用。原配置普通增量26.10秒，对比缓存命中约12秒；255.06秒首轮不是缓存加速的可直接比较基线。没有为降低数字删除协议/生命周期覆盖；避免重复变体运行更有价值。
- audio9日志不能视作新版实测；当前没有真机/可写U盘，APK构建后放仓库外D:/git/openhc，需实车验证导航混播、行驶、拔插、重启和退出再进入。

### 本轮验收与交付

- 2026-12-13 完整日产验证通过：core 662 / platform release 395 / Nissan app 304，合计1361项，失败/错误/跳过0；lintNissanRelease、assembleNissanRelease通过。通用platform lint历史问题仍未宣称清零。
- 新增35项有效回归。视频局部入口16项约6.93秒；完整发布入口禁止过滤，配置缓存充分命中复检约2.18秒；修改源码后的最后完整验证81.37秒。具体缓存边界见docs/BUILD_NISSAN.md。
- 源码构建点a77b810；APK为0.3.6-android4-nissan-audio13 / versionCode322，DEBUG=false、ROOT_USB_FALLBACK=true，v1/v2签名验证通过，证书保持原包一致。
- APK：D:/git/openhc/OpenHC-0.3.6-android4-nissan-audio13.apk（6,355,611字节）；SHA256：c28efb11c8d8796769d167261ee95c3318fb298c37be241788f4fc72c420caf2。
- 最后阶段修复了原始USB短写/负值/异常的整块重发风险：仅明确0字节可有限重试；PARTIAL/UNKNOWN结束旧链路并保留错误，交给既有重连/拔插闸门。两个发送源共享的状态在锁内捕获，poison防止后续NTB继续写入。
- 视频worker完成/错误/EOF通过独立有界队列回协议线程，不等待入站原始帧队列；关键队列满明确终止，普通输入队列满非阻塞拒绝。覆盖OUT阻塞、入站满、worker回调/EOF/异常组合场景。
- 音频所有旧流（包括RESETUP/格式切换）先登记owner释放gate，再异步关闭，待真正released才创建新播放器；gate内部同步但不持锁执行外部close回调，避免与活动流锁反序。新增write_age_ms及playback_head_age_ms，未无证据启用播放头冻结强制重建。
- 最后检查没有ADB设备，只有C/D盘，无可写U盘。已复制APK到上述目录，未安装、未实车验证、未复制到不存在的U盘。后续实车需重点测导航混播、行驶时卡顿/快播/无声、重启首次回连、拔插及退出返回，并从应用导出ZIP。

## vehicle1：车速与360只读前置验证（2026-12-13）

- 草案见 docs/NISSAN_360_SPEED_DRAFT.md；尚未实现或开启20km/h限制，没有安装Hook框架、修改原倒车应用或自动禁用系统服务。速度单位、有效性和MCU源更新年龄均未验证；读取成功不等于物理信号有效。
- 投屏时可独立开启车辆采集：约1Hz、3个固定车辆getter，单后台worker、无叠加排队；不可用退避30秒。入口/解码/USB线程不做车辆RPC。设置→诊断→车速与360信号验证→采集现场，可在未连手机时临时采10秒，导出诊断ZIP。
- Root仅现场封存时做单次能力对照、窗口及过滤事件采集，记录真实UID、超时和耗时；不是持续su轮询。固定日志仅保留所需数值，未知值不得当作0或false。
- 实车必须验证普通UID/root权限、速度比例、共享转向/倒车触发和采样开销；未来注入先做仅记录入口命中验证，注入方式未选定，不宣称root即可实施。
- 源码构建点73d5636；完整验证44秒，1373项测试通过，失败/错误/跳过0，lintNissanRelease与assembleNissanRelease通过。非调试vehicle1/versionCode323，v1/v2签名通过且证书与原包一致。
- APK：D:/git/openhc/OpenHC-0.3.6-android4-nissan-vehicle1.apk；SHA256：2d99a7fa681e789a6c8adc49a5a5e7639b5c440cee2e716acb82a39931c1895c。
- 当前ADB无设备、无挂载U盘，未安装、未复制U盘、未测实车性能；本轮音视频/连接业务策略保持audio13。不要将自动测试通过解释为20km/h控制或实车性能已验证。


## vehicle2：倒挡/转向区分证据与保守草案（2026-12-13）

- 用户规则更新：真实倒车默认显示；未知挡位/来源/速度不拦截；仅新的非倒车触发判断>20，显示期间跨阈值不处理、阻止后降速不补弹。受阻期间挂R或证据失效必须放行；若没有独立可靠R挡更新，整套控制不启用。
- 普通周期getter增加getTurnLight，共4个RPC；原值不解码，不从转向灯/共用REVERSE推断R。GEAR没有普通Binder getter。
- 手动车辆验证延长为125秒（不依赖投屏持续），并仅在点击时开启一次120秒Root白名单事件跟随，保存GEAR/TURN_LIGHT/REVERSE等时间/原值。约130秒后导出，结果结束后才入日志；重复点击不并发启动。关闭诊断丢弃结果，已启动Root子进程限时退出，不承诺立即取消。
- 跟随不清logcat、不注册厂商回调、不发MCU查询，按开启时间排除旧环形日志；约20KB输出上限，真实UID/匹配数/截断/状态均记录。没有事件不等于没有信号。正常投屏不自动常驻此Root采集。
- 草案及Hook方案见docs/NISSAN_360_SPEED_DRAFT.md、docs/NISSAN_360_HOOK_PLAN.md；Hook未实现/未注入。只读专项调查确认共用信号和200ms重试风险，并核对AutoCore内部gear路径；仍需实车区分与来源健康验证。
- 完整构建1分26秒，1376项测试通过，失败/错误/跳过0；包含转向未知不推断倒挡、原始事件白名单、过滤旧日志和跨年时间边界。lintNissanRelease、assembleNissanRelease通过，DEBUG=false、ROOT_USB_FALLBACK=true；v1/v2签名及证书匹配。
- APK：D:/git/openhc/OpenHC-0.3.6-android4-nissan-vehicle2.apk，versionCode324；SHA256：254e7dc4d34c8e8beb00e2513a898b28036dba47ce491fe67d08aafad966d990。未安装/未实车验证；两分钟采集真实权限、时序和性能待测。

## vehicle3：实时车速原始值对照（2026-12-13）

- 设置→诊断→实时车速对照→查看车速：每秒刷新原始值、读取状态及读取年龄，超过3秒标过期；明确非已确认km/h，源MCU更新时间未知。不可用不显示为0，也不根据数值猜单位。
- 复用现有后台车辆采样结果，不增加车辆RPC。开启普通读取125秒，无需HiCar，不启动Root；可重新开启。两分钟挡位/转向Root事件跟随仍需单独点采集现场。
- 显示快照只接受当前有效采样代际，旧会话迟到结果不能刷新显示。弹窗关闭/设置页脱离时清除UI刷新；普通采样按已有会话或手动窗口到期停止。
- 源码构建点afcd9cf；最后应用验证1分30秒，321项应用测试通过，失败/错误/跳过0；lintNissanRelease及assembleNissanRelease通过。本轮未重复运行未变更的core/platform测试，不把历史结果当本轮全量执行。
- 非调试vehicle3/versionCode325，v1/v2签名和原证书匹配，最低API16。APK：D:/git/openhc/OpenHC-0.3.6-android4-nissan-vehicle3.apk；SHA256：3cbf3a65edf095ced53f0d1b5cdaa80ac6fa330845ed6662800708df2bcfa117。
- 当前无挂载U盘，未复制U盘；未安装或实车验证显示、权限和速度换算。没有新增Hook/速度限制，保留音视频与有线策略。

## vehicle4 360 触发只读观察

- NTDA3_P350 上独立探针按左、右顺序收到两组开关事件，静止读数均为 0，读取耗时 5980 和 934 微秒。该数据来自早期探针，不能代替新版 APK 验收。
- 用本次编译的 ReverseObserver 在车机应用 UID 下单独验证。首次注册失败，给本地 Binder 补上接口描述符后，系统 ReverseManager 注册和注销均返回 true。没有安装 Hook 或拦截画面。
- 应用单元测试 323 项通过，含新触发去重、初始状态未知、20/21 边界和超时放行。未重新执行 core/platform 单测。
- 待覆盖安装后按 docs/NISSAN_DIAGNOSTICS.md 验证手动监听、真实开关回调、投屏结束注销及 U 盘导出。车速原值未经完整标定，MCU 数据年龄未知，转向与倒挡共用同一触发。

## 360 临时测试交接

- 2026-12-19 原厂应用入口已用实机日志复核，两次完整触发，未验证真实拦截。60 秒只读采集已经结束，车机未安装 Hook。
- 下一步先做独立模拟窗口、60 秒自动恢复和断联故障测试。详见 [入口证据及执行清单](docs/NISSAN_360_HOOK_PLAN.md#2026-12-19-实车入口复核与-60-秒测试待办)。实车继续分项只读采集。vehicle5 阈值设置仅模拟。

## vehicle5 安装与桌面模拟

vehicle5 (327) 已覆盖安装并启动，UID 10043，安装前后 6 个配对和设置文件摘要一致。SuperSU 安装后未检出 OpenHC 单独条目，待实机确认授权。第一阶段电脑模拟运行 4 项测试通过，隐藏窗口持续信号 60.033 秒恢复。详见 docs/NISSAN_360_HOOK_PLAN.md。未修改原厂倒车应用。

## 第二阶段交接

- tools/ntda3_recovery_check.py 已验证独立模拟显示进程的断链、控制进程退出、心跳超时、重建及 60 秒截止。实机参与 ADB 心跳，原厂应用没有任何改动。详情见 docs/NISSAN_360_HOOK_PLAN.md。
- vehicle5 UID 10043 在 ADB 断链前通过 su 调用 id 返回 uid=0。SuperSU 未检出 OpenHC 单独持久授权，不能据此推断重启后的应用授权。调试通道断开后需要复核连接。
- 手动重新插线后 NTDA3 已上线，vehicle5 版本 327。再次从 ADB 切到 UID 10043 执行 su -c id 返回 uid=0。未发现 OpenHC 单独的 SuperSU 持久授权条目，未重启或验证应用进程直接申请。原厂 ReverseSignalService 仍在 PID 679 运行。
- 本机双进程测试包 local.ntda3.recovery 的 Dialog 已在 60012 ms 恢复，守护进程被终止时也恢复。原厂画面从未被隐藏，详见 docs/NISSAN_360_HOOK_PLAN.md。
- vehicle6 (328) 注册后查询 360 当前状态，中途已开则保留；仅新触发模拟速度判断。应用 327 项、平台 397 项、会话 138 项结果通过。车机 UID 10043 独立监听器注册、查询空闲、注销正常；未安装 vehicle6，未修改原厂显示。

## 2026-12-19 原厂 ANW 无线方案一

用户恢复无线方案一验证并授权停车测试。独立探针和实车证据见 [ANW 探针](tools/anwprobe/README.md)。双监听与热点单测通过，尚未做手机端联调。未变更有线应用和配对。
- vehicle7 (329) 增加车速源时间和 500 ms 读取预算检查。P350 仅返回缓存值，来源时间未知默认放行。应用、平台和会话测试结果 331/397/138 项通过。车机 UID 10043 独立调用新版测量代码，静止读数 0 耗时 14 ms，source_unknown 放行；模拟事件已等待 600 ms，timeout 放行。未安装整包、未测试实际拦截。

P350 双宽度 SDP 和原厂自动接听已完成手机入站验证，控制通道收到 163 字节，清理成功。不要再次调用 AcceptConnectRequest。未完成握手响应、认证、Wi-Fi 投屏。详见 tools/anwprobe/README.md。

无线独立测试版通过 ANW 加密握手、子通道认证和手机 WPA 验证，等待 TCP 超时。构建方式、限制见 docs/NISSAN_ANW.md。

P350 无线第三轮已实车投屏，临时切换 wlan0 至 192.168.47.1，VideoStarted 1280×720，约 43 秒后客户端离开热点。测试版没有固化网段，详见 docs/NISSAN_ANW.md。

日产 nissanRelease 首页整合有线和 ANW 手动扫码。第四轮默认网段在 WPA 完成后断开，未收到 HiCar TCP 连接。整合包尚未上车，验证顺序见 docs/NISSAN_ANW.md。

P350 主动回连离线准备完成。已核对原厂 24、127、225、228 事务，新增共享地址与 FE35 查询、独立探针及 tools/anwprobe/run.ps1。nissanRelease 构建和针对性测试 80 项通过（应用 44、平台 36）。尚未上车，原厂广播可达性、手机服务发现、主动拨号和资源恢复均待实测。详见 docs/NISSAN_ANW.md。

vehicle8 正式包增加 P350 应用启动 HFP 查询、进程内原厂 CONNECT_STATUS 监听和亮屏复查，首页显示脱敏状态。只读观察，不开启自动拨号。实车未验证，参见 docs/NISSAN_ANW.md 及 tools/anwprobe/hfp-log.ps1。

vehicle9 正式包默认热点等待 TCP 超时后自动重新显示一次二维码，二次认证后通过 Root 临时将 wlan0 改为 192.168.47.1。未改动默认系统配置。离线 140 项测试通过（会话 53、应用 51、平台 36），另有 5 项模拟 shell 条件验证。APK 签名、包名、连接参数已核对。尚未安装实测，需验证 SuperSU、备用网段 DHCP、投屏和退出恢复，详见 docs/NISSAN_ANW.md。

vehicle10 已覆盖安装，164 项针对性测试通过。手动扫码 vehicle9 首轮默认网段实测成功。vehicle10 启动识别已配对手机并主动连通 FE35，Nearby 阶段收到 12 字节非法帧后超时，未实现免码投屏。记录见 docs/NISSAN_ANW.md。

## vehicle12 启动免扫码回连通过

正式包覆盖升级未删除配对。15:57:29.210 查询已连接的历史手机，15:57:31.340 刷新复核 FE35 通道 6，首包 38 字节且 0x7F 位于起始位置。手机协商认证通道 8，15:57:33.540 Authenticated(TRUSTED_RECONNECT)，15:57:35.240 WIFI_HANDSHAKE，15:57:36.860 PROJECTING，15:57:38.000 VideoStarted(1280x720@30)。从识别到首个视频事件约 8.79 秒。实际网关 192.168.43.1，无备用网段切换。投屏时曾出现 SuperSU 提示，随后前台恢复到 OpenHC。未代用户授权。
本次只验证了应用启动时免提已连接这一顺序。应用常驻后的 HFP_UP 自动投屏、冷车点火、休眠恢复、多次重连和 Root 网段切换仍待实车测试。保留动态服务发现，不固定通道 6 或 8。

无线音频第一阶段已通过平台与应用单测，实车连续播放待验收。见 [测试记录](docs/wireless-audio-stage1.md)。

启动只读查询提前与回连计时仅本地验证，348 项应用单测通过，未安装。基线及实车复测见 [ANW 记录](docs/NISSAN_ANW.md)。

vehicle14 冷启动优化仅限本地。应用 353 项、平台 410 项测试通过，nissanRelease 构建、签名和身份文件已核对。未安装，车机保持 vehicle13。详见 [离线分析](docs/vehicle14-startup.md)。

## 2027-01-01 NTDA3_P350 AVD：classic Xposed 与 MCU 模拟验证

- 在本地 `nissan-avd`（NTDA3_P350 / Android 4.4.3 / API19，`127.0.0.1:5565`）以 `-writable-system` 启动，手动安装 classic Xposed 2.6.1（XposedBridge v54、app_process sdk16）和 Nissan360Gate debug 包。Zygote 日志 `Loading Xposed v54` 与模块类加载成功；ViewMonitor `set=ok;start=ok;restart=ok;create=capture;window=ok`，AutoCore `speed=ok;gear=ok;turn=ok`，模块 status `hook_loaded=1、faulted=0、link_alive=1`。
- 确认 D531MC 的 `libmcud.so` 实际打开 `/dev/ttymxc1`（不是 `/dev/hsaed531mc`）；用 pty 软链该节点并注入实车格式 65H 帧（CRC 已与实车日志逐字节核对）：AUTO_SPEED(10)、VCAN_SPEED(51)、REVERSE(0)、GEAR(48)、TURN_LIGHT(17)。AutoCore 能解析 `fromMCU`/`65H_gotPeripheral`，完整链路 MCU→AutoCore→ReverseManager→ViewMonitor 已验证。`rom/mcu.bin` 是 256KB 的 MCU 固件备份（update.zip 的 `data/media/0/backup/mcu.bin`），不是可回放的数据。
- ARMED 模拟（仅 AVD，speed_calibrated=1）：80 km/h + D 挡 + turn=1 触发 `blocked=1 reason=turn_above_threshold`，`suppressed_attempts` 递增、`gate_misses=0`、无 ReverseActivity；20 km/h 与 turn=0 放行；21 km/h 拦截；BLOCK 中挂 R 挡 `release_gear_r` 并放行（原服务 200ms 重试拉起 ReverseActivity）；被拦后减速不补弹；20 显示后加速不关窗；真 R 挡直接 `gear_r` 放行。SHADOW 当前 `reason=mode_SHADOW` 直接放行，未记录 would_block。
- 实车前端阻断项：12-19 实车日志中 AUTO_SPEED 约 1 Hz，而 `GateEngine.SPEED_FRESH_MS=500ms`；AVD 把速度周期改为 1000ms 后约 0.5–1 秒即 `release_speed_stale` 放行并拉起原厂 Activity，ARMED 前必须处理 freshness 或提高速度源刷新率。另有初始 reverse 探测异常（`Reverse.getStub/recoverLink` 递归 StackOverflow）导致 `attach_unknown` 首次放行、GEAR/TURN/VCAN_SPEED 未在实车日志出现、车速单位与挡位/转向真值未标定。
- 验证限制：仅 AVD，未安装实车、未做真实相机/360/焦点/音频验收。AVD 的 `/system` 写入仅在 `-writable-system` 会话内有效，`compat.img` 未修改；旧 goldfish 上 `adb reboot` 会 `Reboot failed -- System halted`，需重启模拟器进程并用 `setprop ctl.restart zygote` 重启 Android 侧。完整清单见 [Nissan360Gate 验收与待办清单](Nissan360Gate/docs/CHECKLIST.md)，本机证据在 `Nissan360Gate/.gradle-user/mcu-sim/evidence/`（不入库）。

### 2027-01-02 P350 实车只读采集（尚未安装）

- 实车 `NTDA3_P350` / Android 4.4.3 / i.MX6 DualLite 2 核 / 2GB RAM；OpenHC `0.4.0-android4-nissan-vehicle23(340)` 运行；`/system/bin/app_process` 原版 9560 字节，无 Xposed、无 Nissan360Gate、无 `/data/local/tmp/nissan360gate`。`/system` 只读、剩余约 211MB；`/data` 剩余约 23GB；SELinux Disabled；loadavg ≈5.5（2 核），ViewMonitor PSS 约 11.8MB、AutoCore 约 11.3MB。
- AutoCore 持有 `/dev/ttymxc1`(rw) 与 `/dev/hsaed531mc`(ro)，MCU 心跳约 2s 正常。用户操作期间实车 logcat：34 帧 65H 中 REVERSE 4 帧（10:09:09、10:10:16 两次 R 挡均正常拉起原厂 ReverseActivity）、AUTO_SPEED 30 帧（间隔 1s×21、2s×5、3s×1、4s×2，min 990ms/max 4s、avg 1448.6ms，raw 最大 21）；GEAR(48)/TURN_LIGHT(17)/VCAN_SPEED(51) 均 0 帧，`DiagnoseManager.mTurnLight=-1`。
- 结论：500ms freshness 在实车 1s+ 间隔下不成立；`VehicleManager.gear` 默认 0，只有 action 48 更新，实车未收到时 gear 永远未知；缺 TURN(17) 同样。GateEngine 会始终 ALLOW，**当前设计在实车上无法拦截**。在找到可靠独立挡位/转向来源或重新设计判定前，不安装 Xposed、不切 ARMED；转向灯是否实际操作待用户确认。证据见 `Nissan360Gate/.gradle-user/mcu-sim/evidence/real-20270102/RESULTS.md`（不入库）。
- 用户确认（2027-01-02）：转向触发由外接 360 主机合成后送入原车倒车触发输入，原车没有独立转向信号，不需要采集转向；因此 TURN_LIGHT(17) 永远不可用。结合 GEAR(48) 缺失，当前基于 AutoCore 挡位/转向 Hook 的 Xposed 方案在实车上只能 fail-open；下一步需从 360 主机侧获取触发源或由主机侧处理车速限制，或重新设计信号来源，暂不安装 Xposed。
- 2027-01-02 10:25 外接 360 主机触发实测：原车仅收到 65H REVERSE(0) data2=1 帧 `e16506800001000000232cfe`（10:25:12.500），与 R 挡帧完全相同，随后 ReverseManager→ReverseService→ReverseActivity/type2014 正常；10:25:22.140 收到 REVERSE=0。期间无 TURN(17)/GEAR(48)/AVM(55) 等其它动作。结论：车机侧无法区分外接 360 主机转向触发与真实 R 挡，当前 Xposed 门控无法仅凭原车信号实现目标，需从 360 主机取触发源或主机侧限速。
- 用户最终规则（2027-01-02）：不区分触发来源，统一按车速严格 > 阈值过滤；倒车时车速不会 >20 所以放行。已实现 **0.1.1-preview**：GateEngine speed-only（移除 gear/turn 判定与 gear-based release，gear/turn 仅诊断）；`SPEED_FRESH_MS=5000ms`（两次实车采集 107 个 AUTO_SPEED、间隔 1s×84/2s×11/3s×4/4s×6，max 4s）；SHADOW 记录 `would_block_speed_above_threshold`；界面提供“启用高速拦截（ARMED）”勾选、“只观察（SHADOW）”、“立即恢复原厂（OFF）”、阈值 ±5（20–250，5 的倍数）。离线构建/lint 通过，debug/release 各 10 项单测通过。待实车安装 0.1.1-preview 并复验。
- 2027-01-02 实车安装与冷启动（0.1.1-preview）：实车 `app_process`、`libdvm.so`、`libandroid_runtime.so`、`framework.jar` 均与 `rom/update.zip` 字节一致（app_process SHA256 `B22B5A81…`）。已备份 `/system/bin/app_process` 到设备与主机（`.gradle-user/car-backup-20270102/`，恢复见 RECOVERY.md），安装 classic Xposed 2.6.1（app_process SHA256 `4E76AB16…`、XposedBridge v54）与 0.1.1-preview release（非 debuggable），写 `mode=SHADOW/threshold=20/speed_calibrated=0`。10:45 重启后正常进系统，模块 `runtime_started` 约 elapsed 20.5s；status：`hook_loaded=1、faulted=0、initial_state=inactive、mode=SHADOW、link_alive=1`，Hook `set=ok;start=ok;restart=ok;window=ok`；OpenHC vehicle23、ViewMonitor、AutoCore 正常。App 设置界面已在实车打开并截图验证（`.gradle-user/evidence-real-20270102/ui-main.png`）。**尚未切 ARMED，未做 SHADOW/ARMED 实车功能验收；初始探测异常未在实车出现。**
- 2027-01-02 实车首次 ARMED 反馈（待查）：用户反馈低速疑似也被拦截，怀疑速度延迟，随后车机断开。下次连接先读取 `status/log`，核对触发时 `speed_raw`、`speed_age_ms`、`speed_fresh`、`reason`，重点检查 5s freshness 是否让旧高车速在减速/停车后仍保留最多 5s，或 MCU 速度帧更新延迟/缺失；未确认前不要把低速误拦当作已解决。
