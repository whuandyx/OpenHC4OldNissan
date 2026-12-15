# 亿连音视频参考分析（归档）

归档日期：2026-12-15。内容摘自已提交的agent.md，保留分析当时的证据边界；不是新的实车测试。后续OpenHC实现进展见[分析索引](ANALYSIS_INDEX.md)。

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

