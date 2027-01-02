# Nissan360Gate 构建与部署

更新：2027-01-02

## 现状

v0.1.1-preview 已实现：独立 Gradle 工程、APK、Xposed 模块、设置/状态 Activity；speed-only 判定、freshness 5000ms、SHADOW would-block、界面启用/停用与阈值 ±5。
在 NTDA3-QEMU 与 **NTDA3_P350 AVD** 上验证了 classic Xposed 加载、模块 Hook 与 MCU 帧模拟；2027-01-02 P350 实车完成只读采集（确认 65H 仅 REVERSE/AUTO_SPEED、外接 360 主机与原厂 R 挡同帧）。
2027-01-02 已在 P350 实车安装 classic Xposed + 0.1.1-preview release 并完成冷启动验证（SHADOW / speed_calibrated=0）；**尚未切 ARMED，未做 SHADOW/ARMED 实车功能验收；没有生产签名包。**

| 文件 | 用途 | 状态 |
|---|---|---|
| `dist/Nissan360Gate-0.1.1-preview-debug.apk` | AVD 验证；含 `BuildConfig.DEBUG` 的 testcmd 注入 | 编译+10 项单测通过；不要装实车 |
| `dist/Nissan360Gate-0.1.1-preview-release-debugsigned.apk` | `BuildConfig.DEBUG=false`，无 testcmd 注入；用本地 debug key 自签的 preview 包 | 编译+签名通过；2027-01-02 已在实车安装（SHADOW）并冷启动验证 |
| `dist/SHA256SUMS` | 上述 APK 的 sha256 | — |

详见 [QEMU 验证结果](../validation/RESULTS-2026-12-23.md)，[设计稿](DESIGN.md)。

## 本地重建

在 `Nissan360Gate/` 下：

```bash
export JAVA_HOME="$HOME/.gradle/jdks/jetbrains_s_r_o_-21-aarch64-os_x.2/jbrsdk_jcef-21.0.10-osx-aarch64-b1163.108/Contents/Home"
export GRADLE_USER_HOME="$PWD/.gradle-user"
export GRADLE_RO_DEP_CACHE="$HOME/.gradle/caches"
export ANDROID_USER_HOME="$PWD/.android-user"
# .android-user 需有 Android debug.keystore（本机从 ~/.android 拷来）
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease

cp app/build/outputs/apk/debug/app-debug.apk \
   dist/Nissan360Gate-0.1.0-preview-debug.apk

~/Library/Android/sdk/build-tools/36.0.0/apksigner sign \
  --ks .android-user/debug.keystore --ks-key-alias androiddebugkey \
  --ks-pass pass:android --key-pass pass:android \
  --out dist/Nissan360Gate-0.1.0-preview-release-debugsigned.apk \
  app/build/outputs/apk/release/app-release-unsigned.apk

shasum -a 256 dist/*.apk > dist/SHA256SUMS
```

注：`assembleRelease` 因 targetSdk=19 会报 `ExpiredTargetSdkVersion` lint fatal，`app/build.gradle.kts` 已关闭该条。
release 的 debug key 签名只用于预览/本地安装，不是可发布的生产签名。
`dist/` 里的 APK 是手工复制/sign 的，Gradle 不会自动更新它们。

## 车机部署前必须满足（全部）

1. 纯逻辑单测和 QEMU 注入/拦截验证已经通过（2026-12-23 已做）。还需要一个经过实车验证的 release 包。
2. 在 P350 的实际 ViewMonitor / AutoCore / autosdk 上复核 Hook 签名，并确认 QEMU(P290) 与 P350 的差异。
3. 实车已证明：独立 gear 值可靠；speed 源时间/单位和仪表标定；turnLight 原值含义；
   `cameraActive` 的新触发只来自转向或倒车里的可区分情况。
4. 已准备 Xposed on Android 4.4.3 (Dalvik) 的安装/卸载和异常恢复方案；先备份 `app_process`。
5. 已由乘员操作完成实车 SHADOW 采集；ARM 默认关闭。

任何一项没满足：只停留在 `SHADOW` / `OFF`。

## QEMU 当前状态与复现

2026-12-24 09:21 CST 时 QEMU 仍在后台运行（`qemu-system-arm` PID 36308）。配置已恢复为
`SHADOW` / `speed_calibrated=0` / `signal=0`。

- 启动：`validation/run-qemu-n360.sh`（后台）
- 串口命令：`python3 validation/qemu_serial.py --wait 2 'busybox cat /data/local/tmp/nissan360gate/status'`
- 重建注入 initramfs：`python3 validation/rebuild-initrd.py`
- QEMU 已手动安装经典 Xposed：`vendor/xposed/2.6.1/`（XposedBridge v54，arm `app_process_xposed_sdk16`），
  `modules.list` 指向 `/data/app/io.github.whuandyx.nissan360gate-*.apk`。
- QEMU rootfs 是 `NTDA3_P290`，ViewMonitor/AutoCore 的 versionName 比 P350 分析副本旧。
- QEMU 每次启动时 initrd 的 init 脚本会把 `config` 覆盖回 `config-shadow`（SHADOW/calibrated=0）。
- 验证使用 debug 版的 `/data/local/tmp/nissan360gate/testcmd`（要 chmod 644 才可被 system UID 读）；
  release 预览包没有这个 testcmd 注入。
- 已通过：`turn_above_threshold` → block（3 次 startActivity 调用被拦）→ `release_speed_stale` → 原活动恢复；
  `gear_r` → 放行；`speed_not_above_threshold`（20 km/h）→ 放行。
  测试只注入了一次速度，因此约 1 秒后因 500ms freshness 失效而 fail-open——**真车 speed 回调频率必须实测**。

验证细节、日志片段和限制：[`validation/RESULTS-2026-12-23.md`](../validation/RESULTS-2026-12-23.md)；
QEMU 首次会话记录：[`validation/QEMU-2026-12-23.md`](../validation/QEMU-2026-12-23.md)。

## 车机部署步骤（第 1 节未满足前不要执行）

### 2.1 安装 Xposed 与模块

1. 先备份可恢复点（至少 `/system/bin/app_process` → `/system/bin/app_process.orig`，以及已知恢复路径）。
2. Xposed：QEMU 是用 `vendor/xposed/2.6.1/` 的 assets 手动安装的，**没有用 installer UI**。
   - 把 `app_process_xposed_sdk16` 放到 `/system/bin/app_process`（755）；
   - 把 `XposedBridge.jar` 放到 `/data/data/de.robv.android.xposed.installer/bin/XposedBridge.jar`（644）；
   - 把 APK 完整路径（`pm path io.github.whuandyx.nissan360gate` 的结果）写进
     `/data/data/de.robv.android.xposed.installer/conf/modules.list`；
   - 重启。具体来源 hash、安装命令见 [`vendor/xposed/2.6.1/README.md`](../vendor/xposed/2.6.1/README.md)。
   这是经典 Xposed（v54）；**不是 LSPosed，也没有按 app 的 scope 选择**。模块自己只处理
   `com.hsae.d531mc.vm` 和 `com.hsae.core` 两个包；其他包不 hook。
3. 安装 Nissan360Gate APK（普通签名即可；它不替代原厂 ViewMonitor，不需要 android.uid.system 签名）。
   **不要装 debug 包到实车**：release preview 才有 `BuildConfig.DEBUG=false`；
   正式使用前还须确认它已在目标 P350 构建上验证。
4. 创建共享目录（App 内「初始化共享目录（需要 root）」按钮，或 `su` 终端）：
   `/data/local/tmp/nissan360gate` 必须可被 app 与 system 读写（测试用 chmod 777）。
   配置：`/data/local/tmp/nissan360gate/config`；状态：`.../status`；日志：`.../log`。
5. 重启后打开 App，状态页应看到 `hook_loaded=1`、`faulted=0`、`link_alive=1`、gear/turn/speed 值。
   若 `link_alive=0` 或 `faulted=1`，保持 OFF/SHADOW，不装车路试。

### 2.2 先 SHADOW，不要直接 ARM

1. 默认 `SHADOW`，`speed_calibrated=0`，阈值 20。SHADOW 只有 `speed_calibrated=1` 时才评估并记录 `would_block_speed_above_threshold`（仍不拦截）。
2. 在 App 里勾「车速已与仪表核对（标定）」前，先实测 raw 与仪表比例；`raw=20/21` 边界要对照。
3. 实车已确认 65H 只上报 REVERSE(0) 与 AUTO_SPEED(10)，GEAR/TURN/VCAN_SPEED 均无；外接 360 主机转向触发与原厂 R 挡同帧，**不需要也不区分来源**。观察 `reason`、`speed_raw`、`speed_fresh`、`activity_resumed`。
4. 所有实车证据齐了才切 ARMED；先乘员操作、普通道路测试。任何异常立即 OFF。

### 2.3 验收抽查

- 20 放行；>20 的共享触发被拦，且无 `ReverseActivity`、无 type2014 窗口；
- ≤20 触发原厂行为不变；倒车时车速不会 >20，所以正常显示；
- 不再依赖 gear/turn 区分，也不再有“挂 R 立即释放”：被拦期间只有速度失效/链路断才放行；
- 已显示时跨过 20 不关窗；被拦后减速不补弹；
- 进程重启/首次附着时信号已有效 → 放行；
- HiCar 投屏、焦点、相机、音频不受影响；
- Hook 异常/链路断 → 自动 ALLOW。
- 2027-01-02 实车时序参考：46–47 km/h 触发应被拦（若 speed_age ≤5s）；驻车触发时速度过期（>5s）→ 放行。

### 2.4 回退

1. App 内「立即恢复原厂 (OFF)」→ 写 `/data/local/tmp/nissan360gate/config` 的 `mode=OFF`，模块 1 秒内重读。
2. 经典 Xposed：从 `modules.list` 移除 Nissan360Gate 的 APK 路径（或删除该行），重启。
3. 如框架异常：按备份把 `app_process.orig` 放回 `/system/bin/app_process`，移除 XposedBridge.jar，重启。
   不要清配对、不要切 USB 模式或修改 OpenHC。
4. 卸载 APK。原厂 ViewMonitor 没有被改过。

## 仍未解决（必须带走）

- 2027-01-02 实车只读已确认：65H 只有 REVERSE(0) 与 AUTO_SPEED(10)，无 GEAR/TURN/VCAN；外接 360 主机触发与原厂 R 挡同帧；用户规则改为不区分来源、按车速严格 > 阈值过滤。
- 0.1.1-preview 已实现 speed-only、freshness 5000ms（实车观测 1–4s 间隔）、SHADOW would-block、界面启用/停用与阈值 ±5；离线单测（debug/release 各 10 项）与构建通过；2027-01-02 已在实车安装并冷启动验证（`hook_loaded=1、faulted=0、initial_state=inactive、mode=SHADOW、link_alive=1`）；**SHADOW/ARMED 实车功能验收仍待做**。
- 初始 reverse 探测（`Reverse.getStub/recoverLink` 递归 StackOverflow）可能仍导致首次触发 `attach_unknown` 放行；实车需确认。
- 车速标定（raw 与仪表 0/低速/20 附近）必须在 `speed_calibrated=1` 前完成；5s freshness 若遇到 >5s 间隔需复评。
- Xposed 安装/卸载/异常恢复方案在实车未执行；无实车首帧/焦点/音频验收。
- 完整待办见 [`CHECKLIST.md`](CHECKLIST.md)；规则更新后的证据见本地 `Nissan360Gate/.gradle-user/mcu-sim/evidence/real-20270102/RESULTS.md`（不入库）。
