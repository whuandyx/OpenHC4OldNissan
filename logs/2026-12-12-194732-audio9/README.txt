OpenHC 离线日志导出
导出日期：2026-12-12（北京时间）
已安装版本：0.3.6-android4-nissan-audio9
应用日志保留范围：12-12 18:15:30 至 19:46:38，含旧 audio7 与新 audio9 记录；并非全部属于本轮测试。
系统日志使用 logcat -d 和 events/radio 分别导出。Android 4 没有 crash 日志设备；logcat-all.txt 仅记录该次兼容性错误，有效系统日志在 logcat-main-system.txt。
AudioFlinger、CPU 等为接回电脑后的即时快照，不能等同于投屏异常现场。
anr-traces.txt 与 tombstones 为设备保留的历史转储；traces 包含此前手动 SIGQUIT 诊断，文件存在不代表本轮发生 ANR/崩溃。
未清空设备日志，未改应用设置，未导出配对密钥、身份文件或音频内容。
日志可能含设备和网络标识；对外分享前应脱敏。
