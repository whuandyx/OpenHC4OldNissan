# Nissan360Gate

独立于 OpenHC 的 360 限速门控应用，目标：车速严格 > 阈值（默认 20 km/h）时，不拉起原厂倒车/360 显示；不区分触发来源（外接 360 主机转向触发与原厂 R 挡在车机侧同为 REVERSE 信号）；倒车时车速不会 >20，所以正常放行。

当前状态：v0.1.1-preview（versionCode 2）。实现已改为 **speed-only**：`GateEngine` 不再依赖 GEAR/TURN；`SPEED_FRESH_MS=5000ms`（实车采样间隔 1–4s）；SHADOW 会记录 `would_block_speed_above_threshold`；界面支持启用/停用（ARMED/OFF）、只观察（SHADOW）、阈值 ±5（20–250，5 的倍数）。2027-01-02 已在 P350 实车安装 classic Xposed + 0.1.1-preview release 并通过冷启动验证（SHADOW / speed_calibrated=0）；**尚未做 SHADOW/ARMED 实车功能验收**。

- [设计方案](docs/DESIGN.md)
- [部署路径与现状](docs/DEPLOY.md)
- [实车验收与待办清单](docs/CHECKLIST.md)
- [QEMU 验证结果](validation/RESULTS-2026-12-23.md)
- debug APK（本地 `dist/`，不入库）：`Nissan360Gate-0.1.1-preview-debug.apk`（含 testcmd 注入，仅用于 AVD）
- clean preview：`Nissan360Gate-0.1.1-preview-release-debugsigned.apk`（`BuildConfig.DEBUG=false`，不含 testcmd 注入；用 debug key 自签，用于实车预览）

## 结构

- `app/src/main/java/.../core/GateEngine.java`：纯 Java 状态机/判定（20/21、未知放行、episode 只判一次、释放）
- `app/src/main/java/.../GateRuntime.java`：ViewMonitor 进程内的 runtime、遥测 socket、状态文件、配置热读取
- `app/src/main/java/.../ViewMonitorHooks.java`：setRvmReverseState / startRvmActivity / restart 广播 / addWindowView 漏网检测
- `app/src/main/java/.../AutoCoreHooks.java` + `TelemetryClient.java`：只读 gear/speed/turn 回调和时间戳
- `app/src/main/java/.../MainActivity.java`：设置、健康状态、恢复原厂
- `app/src/main/java/.../DebugInjector.java`：仅 debug 的 QEMU testcmd 注入；release 不启用

相关调研（本仓库根目录）：

- [360 速度限制草案](../docs/NISSAN_360_SPEED_DRAFT.md)
- [360 定点 Hook 方案](../docs/NISSAN_360_HOOK_PLAN.md)
- 本地 `NTDA3-QEMU`（未入库）是 Android 4.4.3 QEMU 与 ROM APK。
