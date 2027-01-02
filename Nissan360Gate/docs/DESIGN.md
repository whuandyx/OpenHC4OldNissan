# Nissan360Gate：独立 360 限速门控设计

日期：2026-12-23

状态（更新 2027-01-02）：v0.1.1-preview 已实现 speed-only 判定与设置界面（启用/停用、只观察、阈值 ±5）。2027-01-02 P350 实车只读采集确认：外接 360 主机转向触发与原厂 R 挡在车机侧同为 65H `REVERSE(0)` 帧；实车从不上报 GEAR(48)/TURN_LIGHT(17)/VCAN_SPEED(51)。用户规则：**不区分触发来源，按车速过滤——严格 > 阈值拦截；倒车时车速不会 >20 所以放行**。实现中 `SPEED_FRESH_MS=5000ms`，SHADOW 记录 `would_block_speed_above_threshold`。下文第 4/5/6/7 节关于 gear/turn 的旧设计要求已被本规则取代，仅保留作历史记录；实现以 `CHECKLIST.md` 与当前代码为准。

这是一个**独立应用**，不修改 OpenHC，也不修改原厂 `com.hsae.d531mc.vm`。
目标（2027-01-02 规则更新后）：**车速严格大于阈值（默认 20 km/h）时，不拉起倒车/360 显示 Activity**；不区分外接 360 主机转向触发与原厂 R 挡（实车同为 REVERSE 信号）；倒车时车速不会 >20，所以正常显示；低速、速度未知/过期和链路断开一律放行。

## 1. 验收目标

- 新的共享触发（不区分来源）、车速标定有效且 >20 km/h：不出现 `ReverseActivity`、不出现 type2014 窗口、不开相机、不改变焦点；HiCar 导航继续。
- 车速 ≤20、速度未知/过期或读取失败：原厂行为不变（倒车时车速不会 >20）。
- 同一 episode 内：速度越过 20 不关已有画面；被拦后减速不补弹；原服务 200 ms 重试沿用同一次决定。
- 被拦期间速度证据失效或链路断开：**立即放行**，由原服务自己的 200 ms 重试拉起，不伪造信号（不再有 gear R 早放行，也不区分触发来源）。
- 进程重启、首次附着时信号已有效、Hook 异常、配置损坏：默认放行。
- 不碰 MCU、不写 AutoCore 全局 reverse 状态、不调 `setReverse(false)`、不 force-stop / pm disable、不用覆盖窗遮住原画面。

## 2. 本地依据（已用本地 ROM 复核）

本地资产：

- `NTDA3-QEMU/root/system/app/ViewMonitor.apk`（`com.hsae.d531mc.vm`，`android.sharedUserId=android.uid.system`）
- `NTDA3-QEMU/root/system/app/AutoCore.apk`（`com.hsae.core`，同 UID，不同 application）
- `NTDA3-QEMU/root/system/framework/autosdk.jar`
- `NTDA3-QEMU` Android 4.4.3 启动镜像：`boot.log` 有 `sys.boot_completed`、zygote、system_server 514；串口 root shell 可用。QEMU 无真实 MCU/相机，不能替代实车验收。

### ViewMonitor（jadx 复核）

| 位置 | 事实 |
|---|---|
| `ReverseSignalService.startRvmActivity()` | 服务主入口，`startActivity(new Intent(this, ReverseActivity.class))`；`onReverseStateChanged(true)` 和 200 ms Handler 重试都调用它 |
| `ReverseSignalService$2.onReverseStateChanged(boolean)` | true：`setRvmReverseState(true)` → `startRvmActivity()` → `sendEmptyMessageDelayed(0,200)`；false：`setRvmReverseState(false)` → `removeMessages(0)` |
| `ReverseSignalService$1.handleMessage` | `isRVMInReverseState && !WindowActivity.isActivityResumed` 时调 `startRvmActivity()` 并继续 200 ms 定时；否则清理消息 |
| `ReverseSignalService.setRvmReverseState(boolean)` | 静态 synchronized，状态变化的公共点；`ReverseActivity.reverseActivityExecuteQuit()` 也会设 false |
| `WindowBroadcastReceiver.onReceive` | `ACTION_RESTART` 时还有一条 **直接 `context.startActivity(ReverseActivity)`** 的旁路，不经过 `startRvmActivity()` |
| `WindowActivity.addWindowView()`（private） | onStart/onResume 添加 type2014 全屏窗口；onStop 移除；onPause 且 state 为 true 时发动重启广播 |
| 初始值 | `isRVMInReverseState` 静态初值是 **true**；不能把它当作“附着时已有信号”的可靠判断，更不能把附着后的第一个 true 当成新边沿 |

结论：只 Hook `startRvmActivity()` 基本覆盖首次拉起和 200 ms 重试，但 **`WindowBroadcastReceiver` 的 restart 路径必须一起处理**；`addWindowView()` 只能当“主门控漏网检查”，不应贸然在它那里阻止窗口。

### AutoCore（jadx 复核）

| 位置 | 作用 |
|---|---|
| `VehicleManager.onVehicleSpeedInfoResponse(int)` | MCU action10/51 都走这里；最终 `this.mSpeed = speed`，`getSpeed()` 返回缓存 |
| `VehicleManager.onVehicleGearInfoResponse(int)` | 写 `gear`；调用 `ReverseManager.notifyGearInfo(gear)`，后者写 `mCurrentGear` |
| `VehicleManager.onTurnSignalsInfoResponse(int)` | 写 `mTurnLight`；原值是 `data2 & 255`，左右位义未确认 |
| `VehicleManager.getGearId()` | 类内存在，但 `IVehicle` **没有** gear getter |

`autosdk` 的 `VehicleConst$VehicleData$Gear` 枚举 pid：OFF=0，P=1，R=2，N=3，D=4，S=5，L=6，B=7。

这两处 Hook 正好补上旧草案缺的两项：

1. **独立挡位来源**：`onVehicleGearInfoResponse` / `notifyGearInfo` / `mCurrentGear` 都是候选。是否真由本车 MCU 发出、是否含噪声，仍需实车证明。
2. **速度源更新时间**：`onVehicleSpeedInfoResponse` 的调用时刻代表这一包 MCU 速度到达 Android 的时间，比 `getSpeed()` 的 Binder 读取时间有意义。是否周期性发送、是否只在变化时发，需要实测。

### 仍缺的证据

**ROM 身份警告（2026-12-23 启动 QEMU 时实测）**：QEMU `ro.build.display.id=NTDA3_P290`，ViewMonitor `versionName=VA1606XM_BackCar_P600_20170824`、AutoCore `versionName=VA1606XM_AUTOCORE_P340_20170519`，而 P350 实车分析的 ViewMonitor `versionName=20190428`。QEMU 的类形状/行号可与 P350 文档对上，但**不是同一 APK 二进制**；Hook 签名、Gear 值、速度单位上线前必须在 P350 APK/实车重新核对。

见原草案 `OpenHC4OldNissan/docs/NISSAN_360_SPEED_DRAFT.md`：车速单位/比例未和仪表核对，MCU 是否真的发送 GEAR 未知，转向/倒车共用 `cameraActive`。本设计不会绕过这些前置条件。

## 3. 形态：一个独立 APK

建议名 `Nissan360Gate`（包名暂定 `io.github.whuandyx.nissan360gate`），单独仓库。交付仍是**一个普通 APK**：

- 普通应用部分：设置、开关、健康状态、日志导出、恢复按钮。只读自己的存储。
- 同一 APK 内带 Xposed 模块入口（API19 / Dalvik 经典 Xposed）。需要先在 QEMU 验证可用；Xposed 框架本身是前提，不自动安装。
- 注入范围只有两个包：`com.hsae.d531mc.vm`（判定与门控）和 `com.hsae.core`（只读遥测：gear、speed 到达时间、turnLight）。
- 不依赖 OpenHC 的进程、配置、包名或数据。

暂不设常驻前台服务：门控必须活在被 Hook 的 ViewMonitor 进程里，App 进程只负责设置和展示。App 不运行也不影响已经装载的模块（模块读的是文件态设置）。

## 4. 总体结构

```
 AutoCore 进程                                    ViewMonitor 进程
 ┌──────────────┬──────────────┬──────────────┐    ┌─────────────────────────────┐
 │ onVehicle    │ onVehicle    │ onTurnSignals│    │ setRvmReverseState   → episode
 │ SpeedInfo    │ GearInfo     │ InfoResponse │    │ startRvmActivity     → 主门控
 │ Response     │ Response     │              │    │ WindowBroadcastReceiver → 重启门控
 └──────┬───────┴──────┬───────┴──────┬───────┘    │ WindowActivity.addWindowView → 漏网检测
        │              │              │            └──────────────┬──────────────┘
        └──────────────┴──────────────┘                           │
               只读快照（本地 Unix socket，单向） ──────────────► GateRuntime（volatile Snapshot）
                                                                    │
                                                        纯函数 GateDecision
                                                                    
         Nissan360Gate App（独立进程）──配置/模式/日志/健康──┘（原子配置，冷读）
```

### 4.1 为什么不在 AutoCore 直接拦 reverse 状态

AutoCore 的 `reverse`/`mCurrentGear`/frame 状态还服务于别的原厂逻辑。改它的状态或在 source 处吞回调，影响面大于只拦“倒车 app 发起启动”这一件事。门控只决定 **是否让 `ReverseSignalService.startRvmActivity()` 这次启动发生**。

### 4.2 跨进程通信

AutoCore Hook 只做读取者：在 `onVehicleSpeedInfoResponse(int)`、`onVehicleGearInfoResponse(int)`、`onTurnSignalsInfoResponse(int)` 的 after 钩子里把 `(字段, 原值, SystemClock.elapsedRealtime())` 丢给一个单线程写入器，经 `LocalServerSocket`（Android 4.4 可用）发给 ViewMonitor。写入器不调用原厂逻辑、不改返回值。

ViewMonitor 端一条旁路线程收包并整体替换 `@Volatile Snapshot`；**入口 Hook 只读这个 Snapshot + 固定算术，不做 Binder、su、磁盘 I/O、日志或创建线程**。AutoCore 每 1 s 发一次心跳；ViewMonitor 只保留最新快照。

断链超过 1.5 s、解析失败、序号倒退或未知字段：`telemetryAlive=false`，本轮后续门控一律 ALLOW。链路只承载数值，不承载命令。

## 5. 输入与有效性

旧设计要求三组独立证据；2027-01-02 实车规则改为只按车速判定（GEAR/TURN 在 P350 65H 不可用，且触发来源无法区分）。下表仅保留为历史/诊断参考：

| 输入 | 来源 Hook | 有效条件 |
|---|---|---|
| 共享的 360 触发 | `ReverseSignalService.setRvmReverseState(boolean)` | 一次 false→true 才算新 episode 的开始；true→true 重复不算 |
| 真实挡位 | AutoCore `onVehicleGearInfoResponse(int)`（或 `notifyGearInfo`） | 值 2=R；1/3/4/5/6/7=NOT_R；0/异常/没收到/链路断=UNKNOWN |
| 转向灯 / 非倒车来源 | AutoCore `onTurnSignalsInfoResponse(int)` | 先按 0=无、非 0=有；左右位义、跳变和是否周期刷新待实车核对；不确定→UNKNOWN |
| 车速 | AutoCore `onVehicleSpeedInfoResponse(int)` | raw 在 0..250，且该源样本到达时间距 trigger ≤5000 ms（2027-01-02 实车观测间隔 1–4s；标定后才可拦截） |
| 标定 | 设置中的「车速已与仪表核对」 | 仅在用户完成 0、低速、20 附近的对照后才为 true；否则一律 ALLOW |

只读 Binder getter（现有 `getSpeed` / `getTurnLight`）**只能用于显示和盘后核对**，不能作为门控新鲜度证据：它们只返回缓存，没有 MCU 样例时间。

### 明确不使用的证据

- 单独 `turnLight != 0` 不能证明没有同时挂 R；必须同时 gear=NOT_R。
- `ReverseState=true` 不能当 R：`ReverseManager` 的 AVM frame 也会导致 reverse=true。
- 摄像头画面、`getFrameType`：不能说明是谁触发的。
- 日志轮询 GEAR：延迟、丢行、环形缓冲区限制，只可验证、不可做门控。

## 6. 一次判定（per episode）

GateDecision 是纯函数，无 Android 依赖，独立单测。

```
onNewEpisodeStart(now, snapshot):
  if mode == OFF:                       ALLOW
  if telemetryAlive == false:           ALLOW  // link_dead
  if !speedCalibrated:                  ALLOW  // speed_uncalibrated
  if speedRaw invalid:                  ALLOW  // speed_unknown / speed_invalid
  if now - speedSourceAtMs > 5000ms:    ALLOW  // speed_stale（实车观测 1–4s 间隔）
  if speedRaw <= threshold:             ALLOW  // 等于 20 放行
  else if mode == ARMED:                BLOCK  // speed_above_threshold，不区分来源
  else                                   ALLOW, reason=would_block_speed_above_threshold (SHADOW)
```

`BLOCK` 一旦产生就属于这个 episode，**不因为后续速度变化重判、不关窗、不补弹**。以下事件除外：

| BLOCK 期间 | 行为 |
|---|---|
| gear 变成 R | episode 转 ALLOW，停止拦截；原服务下一次 200 ms 重试自然拉起（必须实测确认） |
| gear / speed / 链路证据失效 | episode 转 ALLOW（fail-open） |
| `setRvmReverseState(false)` | episode 结束，回 IDLE；下一次 false→true 才重新判定 |
| 同一 episode 的 retry、重复 true | 沿用旧 BLOCK，不重新采样、不写重复日志 |
| 进程重启、首次附着时 state=true | ALLOW，不给这个进行中的 episode 做决定 |
| 任何 Hook 异常 / 状态丢失 | 原逻辑照走，并记录 breaker |

### 生命周期与 200 ms 重试（由源码推出）

被 BLOCK 时 `startRvmActivity` 不调用原方法即返回；`Handler` 的 `sendEmptyMessageDelayed(0,200)` 不依赖 startActivity 的结果，`WindowActivity.isActivityResumed` 仍为 false，因此会继续每 200 ms 重试。**这些重试都读同一个 BLOCK 结果**。

BLOCK 期间新挂 R：下一次 200 ms 重试调用 `startRvmActivity` 时 episode 已经是 ALLOW，于是原方法自己 `startActivity`。不需要伪造 `setReverse`，也不需要调用原服务的退出方法。若实测证明这条恢复不通，就退回“只记录不拦截”，不另造唤醒。

`setRvmReverseState(true)` 与随后的 `startRvmActivity()` 在同一个 callback 线程顺序执行，所以每次请求只依赖在 setter 之前拍好的一个 Snapshot。不要依赖另一个 Binder 回调订阅的到达顺序。

## 7. Hook 清单

| 类.方法 | 时机 | 行为 |
|---|---|---|
| `com.hsae.d531mc.vm.ReverseSignalService.setRvmReverseState(boolean)` | after | episode 边界；不改变原值 |
| `...ReverseSignalService.startRvmActivity()` | before | BLOCK 时跳过原方法；ALLOW 时 `callOriginal` |
| `...WindowBroadcastReceiver.onReceive(Context, Intent)` | before | 仅 `ACTION_RESTART` 且目标 ReverseActivity 时跑同一决定；BLOCK 跳过。其余 action 原样 |
| `...WindowActivity.addWindowView()` | before/after | **先只当漏网检测**；BLOCK episode 中若真的走到这里，记 `gate_miss`，放行这一次并记 breaker；不能默默把它当作已拦截 |
| `com.hsae.core.vehicle.VehicleManager.onVehicleSpeedInfoResponse(int)` | after | 记录 raw、`elapsedRealtime()`；自身不发广播、不改字段 |
| `...onVehicleGearInfoResponse(int)` | after | 记录 gear 原值和时间 |
| `...onTurnSignalsInfoResponse(int)` | after | 记录 turn 原值和时间 |

所有 Hook 都用原方法/原参数，不改变返回值；捕获 Throwable 后 `callOriginal`。类或方法找不到、签名不匹配、Hook 未命中预期的 `handleLoadPackage`：不支持安装，或只在观察模式运行。

不建议第一阶段 Hook `getRvmReverseState()` 或 `ReverseManager`。前者不是状态变化点，后者会把门控带到 AutoCore 的影响面。

## 8. 模式与配置

一个持久化配置（建议 root 写 `/data/local/tmp/nissan360gate/config`，0644、原子 rename；模块在进程启动时读一次；配置损坏/版本不符=OFF）：

- `mode`: `OFF` / `SHADOW` / `ARMED`
  - OFF：不 Hook 行为；SHADOW：照常运行，只记录 `would_allow` / `would_block`，永不阻止；
  - ARMED：才允许跳过 startActivity。**只有本地检查全部为绿才能切**。
- `thresholdKmh`: 默认 20，下限 20；严格 `>`。
- `speedCalibrated`: 只有与仪表核对过才 true。
- `romDigest`: 允许的 ViewMonitor/AutoCore/autosdk SHA-256；不一致 → 不可 ARM。

App 页面最小集合：

1. 首页：模式、立即恢复原厂、最近一次决定（reason）、「为什么放行」的字段快照。
2. 健康页：Hook 是否加载；AutoCore 链路心跳；gear 当前值/时间；speed 当前 raw/源时间/年龄；turnLight 原值；cameraActive；`isActivityResumed`；漏网计数。
3. 阈值/标定：阈值默认 20（只能上调），车速标定确认。
4. 日志：只存边界和状态变更，自己的环形日志，导出 ZIP；不读 OpenHC 的日志，不采集画面/VIN。

「立即恢复原厂」写入 OFF 并通知 ViewMonitor；若 App 进程死了，模块只看文件/上次快照，默认模式仍为上次值；发生异常自动降级为 SHADOW/OFF。

## 9. 安全默认与熔断

- 一切未知 `ALLOW`：没有新鲜 gear、没有 turn、速度无效、没标定、链路断、超时、配置坏、第一次附着。
- 任何 `gate_miss`（BLOCK 时到 `addWindowView`）→ 本 episode 放行，记 breaker；必须查明前不 ARM。
- Hook 抛异常 → catch 后原样调用，记 breaker；不使用 `XC_MethodReplacement` 吞掉原逻辑。
- 不用“成功率”推测安全性。只有以下实车事实齐全才打开 ARM：真实挡位能可靠区分 R/非 R、速度源时间可用且与仪表标定、共享触发来自转向时可辨识、放行路径在阻断后能恢复。
- 模块退出/卸载后不会留下半拉起的 Activity：因为不允许时根本没调用 startActivity。

## 10. 验证方案（利用本地 QEMU + ROM）

### 10.1 纯逻辑

`GateDecision` / `GateRuntime` 用 JVM 单测覆盖：20 放行、21 拒绝、无效速度、负值、>250、刚好超时、gear R/UNKNOWN/NOT_R、turn 0/非 0、速度跨阈值不重判、BLOCK 中 gear 变 R 转 ALLOW、blocked 后减速不弹、attach 时 active 放行、每个 episode 只判一次、链路断开、异常。

### 10.2 QEMU 上验证注入与入口（可以在车上线前做）

本地 `NTDA3-QEMU` 有完整 API19 系统、root 串口和 `ViewMonitor.apk`/`AutoCore.apk`/`autosdk.jar`，先做：

1. 在 QEMU 的 rootfs 里装可用 API19 Xposed（当前 rootfs 没有 Xposed，需自备）并确认最小模块能 `handleLoadPackage` 两个包；
2. 测试专用反射入口（只在测试构建）在 AutoCore 里调用 `VehicleManager.onVehicleGearInfoResponse(2/4/…)`、`onVehicleSpeedInfoResponse(80)`、`onTurnSignalsInfoResponse(1)`；在 ViewMonitor 里调用 `ReverseSignalService.setRvmReverseState(true/false)` 或 capture 到的 callback，模拟新触发；
3. 断言：BLOCK 时无 `startActivity`、无 `addWindowView`、无 type2014 窗；ALLOW 时原方法仍被调用；BLOCK 后 gear 变 R，下一次 200 ms retry 会走原 startActivity。

QEMU 没有真实 MCU、相机、HiCar，也没有真实 R 挡时序；只用于验证注入、state machine、入口是否命中、是否漏网，不能写“已实车通过”。

### 10.3 实车之前/之后

1. 只读确认：`onVehicleSpeedInfoResponse` 的频率；`onVehicleGearInfoResponse` 是否真有值（旧 audio9 log 无 GEAR）；`onTurnSignalsInfoResponse` 的原值含义；车速 raw 与仪表的比例。
2. 只装模块不 arm（SHADOW）：确认命中 `startRvmActivity` 两次路径和 restart 广播，先不与原厂行为对抗。
3. 台架/停驶：阈值调到 30，用转向灯触发（绝不为测试高速倒车），比较 would_block；再验证 R 挡。
4. 实车：只在乘员操作、允许的道路进行普通驾驶的转向触发测试。任何异常立即恢复 OFF。

## 11. 分阶段交付

- **P0**：本设计 + GateDecision 纯函数与测试；QEMU/Xposed 最小 Hook 探针。
- **P1**：独立 App 壳（状态/设置/日志），只在 SHADOW 下跑；读取现有 Binder getter 做显示，不做控制。
- **P2**：AutoCore 只读遥测 Hook（gear/speed 源时间/turn）→ 本地 socket → ViewMonitor 状态页；证明数据真实。
- **P3**：`setRvmReverseState`/`startRvmActivity`/`WindowBroadcastReceiver` 观察 Hook，不拦截；确认 episode/重试/漏网。
- **P4**：QEMU 门控 + 台架；证据齐全才允许 ARM。
- **P5**：实车普通驾驶验证，ARM 默认关闭，可随时回 OFF。

每一阶段退出条件不满足就停在那里，不用构建通过或模拟通过代替实车验收。

## 12. 已否决的路线

- 纯 root App、不注入进程：`startRvmActivity` 与 `startActivity` 都在 system UID 的 ViewMonitor 进程里，root shell 只能强杀/禁用或改系统状态，没有入口级钩子；所以目前可行的是进程内 Hook（Xposed），纯 root 方案不成立。
- 反复 `am force-stop` / `pm disable` 原倒车 app：原服务 200 ms 重试、系统应用、其它功能受影响。
- 覆盖窗盖住原窗：原 Activity 已经拉起，只是更难看；与重启广播抢焦点。
- 伪造 `reverse(false)` 或清 trigger：会影响其它原厂消费者，且无法再显示。
- 按 turnLight 单独拦截：不能证明没有同时挂 R。
- 超过 20 一律不显示（包括 R）：违反“真实倒车优先”。
- 用 Binder `getSpeed` 或 `getTurnLight` 直接当安全数据：只有缓存，无源时间。

## 13. 仍未解决、需要下一步探针的问题

1. `onVehicleSpeedInfoResponse` 的更新频率/是否周期发送；500 ms 门限是否可行。
2. `onVehicleGearInfoResponse` 在 NTDA3 上是否真的收到；值映射是否就是 autosdk 的 pid；是否被其它逻辑复用。
3. `onTurnSignalsInfoResponse` 原值是什么（0/1/2 还是位域）；是否转向灯结束才变 0。
4. 共享 `cameraActive` 从 false→true 时，gear=NOT_R + turn 非 0 是否足以被称为“非倒车来源”。
5. Xposed API19 在这个 root 镜像/实际车机是否可用、安装与恢复是否可接受。
6. 阻断 `startRvmActivity` 后，200 ms 重试是否真的保持；gear 变 R 后 200 ms 内能否恢复。
7. `WindowBroadcastReceiver` 的直接 startActivity 路径是否能在 blocked episode 到达。

以上任何一项不成立，对应门控保持 SHADOW/OFF，不拿“未知”当“非倒车”。

## 14. 与既有 OpenHC 调研的关系

既有材料只到“只读 + 模拟”：

- `OpenHC4OldNissan/docs/NISSAN_360_SPEED_DRAFT.md`：20/>20、未知放行、同 episode 不重判的原始规则。
- `OpenHC4OldNissan/docs/NISSAN_360_HOOK_PLAN.md`：候选入口、注入边界、200 ms 重试/恢复要求。
- `OpenHC4OldNissan/docs/NISSAN_ROM_360_ANALYSIS_2026-12-13.md`：360 共用信号、车速/isBinder/挡位缺口。
- `OpenHC4OldNissan/agent.md`（vehicle1–6）：实车只读采集与 20/21 边界单测。

本设计的增量是：一个**独立 App**的完整形态；把 episode 边界放到 `setRvmReverseState`；明确了 `WindowBroadcastReceiver` 旁路；把 gear 和速度源时间的候选 Hook 点落实到 AutoCore 的 `VehicleManager`；并规定 QEMU 与实车的分层验证。
