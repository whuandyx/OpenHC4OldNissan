# Nissan360Gate 验收与待办清单

更新：2027-01-02（P350 实车只读采集 + 规则更新）
当前版本：v0.1.1-preview（versionCode 2；debug 与 release-debugsigned 预览包）
边界：AVD 与实车只读验证已完成；2027-01-02 已在 P350 实车安装 classic Xposed + 0.1.1-preview release 并通过冷启动验证（SHADOW / speed_calibrated=0）；**尚未做 SHADOW/ARMED 实车功能验收**。

## 0. 结论

- 已通过（AVD）：classic Xposed 2.6.1 加载、Nissan360Gate 在 ViewMonitor/AutoCore 两个进程 Hook 成功、MCU 串口 pty 模拟、门控各场景模拟。
- 2027-01-02 实车确认：外接 360 主机转向触发与原厂 R 挡在车机侧同为 `REVERSE(0)` 帧；65H 仅 REVERSE/AUTO_SPEED（两次采集 GEAR/TURN/VCAN_SPEED 均 0 帧）。
- 用户规则更新：**不区分触发来源，按车速过滤——严格 > 阈值（默认 20）拦截；倒车时车速不会 >20，所以放行**。
- 0.1.1-preview 已实现：`GateEngine` speed-only；`SPEED_FRESH_MS=5000ms`（实车观测间隔 1–4s）；SHADOW 记录 `would_block_speed_above_threshold`；界面含启用/停用（ARMED/OFF）、只观察（SHADOW）、阈值 ±5（20–250，5 的倍数）。
- 待完成：SHADOW/ARMED 实车功能验收、车速标定；实车安装/冷启动已完成（`initial_state=inactive`，未出现 AVD 的初始探测异常）。

### 2027-01-02 实车 ARMED 首次反馈（待查）

- [ ] 用户反馈实车 ARMED 后低速疑似也被拦截，怀疑速度更新有延迟（随后车机断开，未取得当次日志）。
- [ ] 下次连接先抓 `status`/`log`：核对触发时 `speed_raw`、`speed_age_ms`、`speed_fresh`、`reason`、`episode`、`suppressed_attempts`、`activity_resumed`。
- [ ] 重点排查 5s freshness 是否让旧的高车速在减速/停车后仍保留最多 5s，或 MCU 速度帧更新延迟/缺失；确认后调整 freshness 或判定（例如减速/低速后更快失效、需要连续低速样本），未确认前不要把低速误拦视为已解决。

### 2027-01-02 P350 实车只读采集（尚未安装 Xposed/模块）

- 实车在线：`NTDA3_P350`、i.MX6 DualLite 2 核、2GB RAM、ADB root；`/system/bin/app_process` 为原版 9560 字节，无 Xposed/模块；OpenHC 运行 `0.4.0-android4-nissan-vehicle23(340)`。
- 65H 帧仅两种：REVERSE(0) 4 帧（两次 R 挡，均正常拉起原厂 ReverseActivity）、AUTO_SPEED(10) 30 帧；GEAR(48)、TURN_LIGHT(17)、VCAN_SPEED(51) 均 0 帧；`DiagnoseManager.mTurnLight=-1`。
- AUTO_SPEED 间隔：1s×21、2s×5、3s×1、4s×2；min 990ms、max 4000ms、avg 1448.6ms；raw 最高 21。
- `VehicleManager.gear` 默认 0，只有 `onVehicleGearInfoResponse`（action 48）会更新；实车未收到 action 48。旧 gear/turn 判定因此会始终 ALLOW；用户随后更新规则为 speed-only（不区分来源，只按速度过滤）。

## 1. 阻断项（P0，未解决前不进行实车 ARMED）

- [x] **速度 freshness 已按实车调整**：两次实车采集共 107 个 AUTO_SPEED 样本、105 个间隔：1s×84、2s×11、3s×4、4s×6（min 990ms、max 4s）。`GateEngine.SPEED_FRESH_MS` 已从 500ms 改为 **5000ms**，并加入 5s 边界与实车时序单测。待实车安装后复验。
- [x] **SHADOW would_block 已实现**：SHADOW 现在评估同一组输入；超过阈值时 `reason=would_block_speed_above_threshold`、`blocked=false`，不拦截。需要 `speed_calibrated=1` 才会给出 would_block（与 ARMED 判定条件一致）。
- [ ] **初始 reverse 状态探测异常**：ViewMonitor 启动时 `GateRuntime.probeInitialSignal` 抛 `InvocationTargetException`（底层 `Reverse.getStub/recoverLink` 递归 StackOverflow），模块记 `attach_unknown` 并放行。
  - 处理：确认实车是否同样出现；必要时延后/重试探测，或保持 fail-open 并在文档/验收中记录“首次触发不拦截”。收到一次 false 后可正常 false→true 评估。
- [x] **GEAR/TURN 不再需要（规则变更）**：实车 65H 只有 REVERSE/AUTO_SPEED，用户明确不区分来源、只按车速 >阈值 过滤（倒车速度不会 >20）。GateEngine 已移除 gear/turn 判定与 gear-based release；这两项仅保留作状态诊断。注意：共享信号持续有效期间挂 R 不会另触发新 episode，也不会立即放开已拦截的 episode（原设计依赖 gear R 的早放行已取消）。
- [ ] **车速单位/比例未标定**：`AUTO_SPEED` raw 值与仪表 km/h 的比例需乘员实测；标定前 `speed_calibrated` 必须为 0，保持放行。

## 2. 连接车机后的只读检查（先不要装 Xposed）

- [ ] `adb devices -l` 确认在线设备；核对 `ro.build.display.id=NTDA3_P350`、Android 4.4.3 / SDK 19。
- [ ] 记录当前 ViewMonitor/AutoCore/autosdk/libmcud 的版本与 SHA-256，与本地分析副本比对。
- [ ] 记录当前已安装的 OpenHC 版本、配对/身份文件摘要（不导出私钥/配对内容），确认不会动到 OpenHC。
- [ ] `adb shell id` / root 可用性确认；确认可用备份与恢复通道。
- [ ] 只读采集：`logcat -v time` 中的 `mdm fromMCU`、`65H_gotPeripheral`、`ReverseManager`、`ReverseService`，确认 AUTO_SPEED 周期与 REVERSE 帧。
- [ ] 分项确认：静止/低速/20 附近车速 raw 与仪表；转向/挡位无需再采集（已确认由外接 360 主机统一触发，规则不区分来源）。
- [ ] 核对实车是否已有 Xposed（`/system/bin/app_process` 大小/哈希、`/data/data/de.robv.android.xposed.installer`），避免重复或冲突安装。

### 2027-01-02 实车只读快照（未安装）

- [x] 实车在线：`NTDA3_P350`、Android 4.4.3、i.MX6 DualLite 2 核、2GB RAM、ADB root、SELinux Disabled；OpenHC `0.4.0-android4-nissan-vehicle23(340)` 运行。
- [x] 原厂版本：ViewMonitor `20190428`、AutoCore `VA1606XM_AUTOCORE_P340_20170519`，与本地分析一致。
- [x] `/system/bin/app_process` 原版 9560 字节；无 Xposed 数据目录、无 Nissan360Gate、无 `/data/local/tmp/nissan360gate`。
- [x] AutoCore 持有 `/dev/ttymxc1`(rw) 与 `/dev/hsaed531mc`(ro)；MCU 心跳约 2s，链路正常。
- [x] 基线性能：`MemFree` 约 217MB、`Cached` 约 959MB；loadavg ≈ 5.56（2 核）；PSS：ViewMonitor 约 11.8MB、AutoCore 约 11.3MB、OpenHC 约 31.2MB。
- [x] `/system` 只读、剩余约 211MB；`/data` 剩余约 23GB。
- [x] 用户确认：转向触发由外接 360 主机合成后送入倒车触发输入，原车没有独立转向信号；不需要采集转向。实车只提供共享 REVERSE 触发（action 0），无独立 R 挡/转向来源。
- [x] 2027-01-02 10:25 实测外接 360 主机触发：原车只收到 65H `REVERSE(0)` data2=1（帧 `e16506800001000000232cfe`，与 R 挡帧完全相同），随后原厂 ReverseActivity/type2014 正常；无 GEAR/TURN/AVM 等其它动作。外接主机触发与真实 R 挡在车机侧不可区分。

## 3. 实车 Xposed 与模块安装（2027-01-02 已完成，保持 SHADOW / speed_calibrated=0）

- [x] 已备份 `/system/bin/app_process` → 设备 `/system/bin/app_process.orig` 与主机 `.gradle-user/car-backup-20270102/app_process.orig`，SHA256 均 `B22B5A81…`；恢复命令见备份目录 `RECOVERY.md`。
- [x] 已校验并放入 `vendor/xposed/2.6.1/app_process_xposed_sdk16` 到 `/system/bin/app_process`（21980 字节，SHA256 `4E76AB16…`，755 root:shell）。
- [x] `XposedBridge.jar`（v54）已放 `/data/data/de.robv.android.xposed.installer/bin/XposedBridge.jar`（644）。
- [x] `pm path` → `/data/app/io.github.whuandyx.nissan360gate-1.apk`，已写入 `conf/modules.list`。
- [x] 已安装 **0.1.1-preview release-debugsigned**（versionCode 2，非 debuggable；不含 testcmd）。界面可勾选“启用高速拦截（ARMED）”、只观察（SHADOW）、阈值 ±5。
- [x] 已创建 `/data/local/tmp/nissan360gate`（777），写入 `version=1 / mode=SHADOW / threshold=20 / speed_calibrated=0`。
- [x] 2027-01-02 10:45 重启车机并正常进系统（冷启动验证通过；模块 runtime_started 约 elapsed 20.5s；OpenHC/ViewMonitor/AutoCore 正常）。
- [x] 启动后 status：`hook_loaded=1`、`faulted=0`、`initial_state=inactive`、`link_alive=1`、`mode=SHADOW`；release hook_detail=`set=ok;start=ok;restart=ok;window=ok`。App UI 已打开并截图验证。
- [x] 未出现 `link_alive=0` 或 `faulted=1`。

## 4. 实车 SHADOW 观测（ARMED 前）

- [ ] 用真实 360 主机触发与 R 挡分别记录：`episode`、`reason`、`speed_raw`、`speed_fresh`、`activity_resumed`。SHADOW 且 `speed_calibrated=1` 时：46–47 km/h 触发应得到 `would_block_speed_above_threshold`（blocked=false）；驻车/≤20 触发得到 `speed_not_above_threshold` 或 `speed_stale`。
- [ ] 确认真实 `AUTO_SPEED` 间隔（已观测 1–4s）在 5s freshness 下的 `speed_fresh`/`speed_age_ms` 行为；若出现 >5s 间隔需复评。
- [x] 实车已确认 gear/turn 不上报，规则不依赖，无需分项确认。
- [ ] 确认前装 360 触发（转向借用倒车信号）到 `setRvmReverseState(true)`、`startRvmActivity`、type2014 窗口的时序；`create=capture` 仅在 debug 需要，实车 release 不应依赖。
- [ ] 确认初始状态探测在实车是否正常（不出现 `attach_unknown`）；若异常，重新评估 P0 项。
- [ ] 在 App 里完成车速标定（0、低速、20 附近与仪表对照）后才允许 `speed_calibrated=1`。

## 5. ARMED 验收（仅乘员操作、普通道路；任何异常立即 OFF）

- [ ] 20 km/h 放行；21 km/h（或更高）共享触发被拦，且无 `ReverseActivity`、无 type2014 窗口。
- [ ] 实车 46–47 km/h 主机触发（已采到该场景）应被拦；驻车（速度过期 >5s）触发应放行。
- [ ] ≤20 触发原厂行为不变；倒车时车速不会 >20，所以正常显示（不区分挡位/转向来源）。
- [ ] 被拦期间速度失效/链路断开 → 原服务 200ms 重试放行；不再依赖挂 R 释放（无 gear 输入）。
- [ ] 被拦期间速度/链路证据失效 → 自动放行。
- [ ] 已显示时跨过 20 不关窗；被拦后减速不补弹。
- [ ] 进程重启/首次附着时信号已有效 → 放行（不误拦）。
- [ ] HiCar 投屏、焦点、相机、音频不受影响。
- [ ] Hook 异常/链路断开 → 自动 ALLOW，并记录 breaker。

## 6. 回退与故障处理

- [ ] App 内「立即恢复原厂 (OFF)」→ 写 `/data/local/tmp/nissan360gate/config` 的 `mode=OFF`，模块约 1 秒内重读。
- [ ] 经典 Xposed：从 `modules.list` 移除 Nissan360Gate APK 路径（或删除该行），重启。
- [ ] 框架异常/无法开机：按备份把 `app_process.orig` 放回 `/system/bin/app_process`，移除 XposedBridge.jar，重启；必要时保留主机侧镜像副本。
- [ ] 卸载 APK。**不要**清白名单配对、不要切 USB 模式、不要修改 OpenHC。
- [ ] 保留现场日志与回退记录；不要把原始日志/APK/签名材料提交到仓库。

## 7. 工程/构建检查

- [x] 360gate 分支与本地 worktree 已就绪（`D:\git\openhc\OpenHC-360`，`nissan/360gate`）。
- [x] 构建环境本地缓存自足：JDK17、Gradle 8.13、Android SDK API36/build-tools 36；0.1.1-preview 离线构建/单测/lint 通过（debug/release 各 10 项）。
- [x] debug 与 release-debugsigned 预览包已在本地 `dist/`（不入库）；release 包非 debuggable、v1/v2/v3 签名通过。
- [x] 构建脚本：`Nissan360Gate/.gradle-user/build-preview.ps1`（`-Offline`）；证据与 MCU 模拟器在 `Nissan360Gate/.gradle-user/mcu-sim/`（均不入库）。
- [x] 界面：启用高速拦截（ARMED）勾选、只观察（SHADOW）、立即恢复原厂（OFF）、阈值 ±5（20–250，5 的倍数）。
- [x] 2027-01-02 已修改 GateEngine/hooks 相关逻辑并重跑单测与构建；规则变更见本节上方。
- [ ] 提交前运行 `python tools/check_public_tree.py`，确认没有身份/签名/日志/APK 进入仓库。

## 8. AVD 验证环境（仅本机，非实车）

- [x] 以 `-writable-system` 启动模拟器，并在会话内安装 classic Xposed + 模块；日志确认 `Loading Xposed v54`、模块类加载、两个进程 hooks ok。
- [x] 用 pty 把 `/dev/ttymxc1` 伪装成 MCU 串口（D531MC 实际打开路径），注入 65H 帧；`fromMCU`/`65H_gotPeripheral` 解析正常。
- [x] 模拟门控场景：ARMED 80 D turn=1 BLOCK（无 ReverseActivity）、20 放行、21 拦截、R 挡 release、减速不补弹、加速不关窗、turn=0 放行、1Hz 速度 stale 放行（见 §1）。
- [x] 证据：`Nissan360Gate/.gradle-user/mcu-sim/evidence/RESULTS.md`、`gate-log.txt`、`gate-status-blocked.txt`、`logcat-session.txt`（本机路径，不入库）。
- [ ] 如需在 AVD 复现：`compat.img` 未改，重启后 Xposed 丢失；`Nissan.ps1` 未改；不要对旧 goldfish 执行 `adb reboot`（会 `Reboot failed -- System halted`），应重启模拟器进程并 `setprop ctl.restart zygote`。
