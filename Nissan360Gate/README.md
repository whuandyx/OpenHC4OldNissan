# Nissan360Gate

独立于 OpenHC 的 360 限速门控应用，目标：车速 >20 km/h 时，转向灯借用倒车信号触发的新 360 画面不拉起原厂倒车应用；真实 R 挡、低速和未知情况一律放行。

当前状态：v0.1.0-preview debug 已实现，并在 NTDA3-QEMU 做了入口/状态机验证；实车尚未验证。

部署文件已于 2026-12-24 复核：`docs/DEPLOY.md` 已按当前两个 APK、构建命令和 QEMU 状态更正。

- [设计方案](docs/DESIGN.md)
- [部署路径与现状](docs/DEPLOY.md)
- [QEMU 验证结果](validation/RESULTS-2026-12-23.md)
- debug APK（本地 `dist/`，不入库）：`Nissan360Gate-0.1.0-preview-debug.apk`（含 QEMU 用 debug 注入）
- clean preview：`Nissan360Gate-0.1.0-preview-release-debugsigned.apk`（`BuildConfig.DEBUG=false`，不含 testcmd 注入；未在 QEMU 重新装验；用 debug key 自签）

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
