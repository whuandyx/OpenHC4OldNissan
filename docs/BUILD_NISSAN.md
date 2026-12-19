# Nissan Android 4 构建与测试

本仓库当前面向 `v4` 分支的 2020 款日产天籁车机（HSAE NTDA3、Android 4.4.3、API 19）。应用使用 `nissanRelease` 变体；它是非 debuggable 的日产适配包，仍保留车机所需的 root USB fallback。构建通过不等于真机连接、音视频听感或按键验收通过。

## 环境和身份文件

准备 JDK 17、Android SDK Platform 36 和 NDK 21.4.7075529。要连接手机，请将有效的 `openhc-identity.json` 单独放在仓库外目录，使用环境变量 `OPENHC_IDENTITY_DIR` 或 `local.properties` 的 `openhc.identity.dir` 指向该目录。[结构示例](identity.example.json)只有占位值。未配置时构建仍可能成功，但车机会提示安装包不完整。

```powershell
$env:OPENHC_IDENTITY_DIR = 'D:/private/openhc-identity'
./gradlew.bat :app:testNissanReleaseUnitTest :app:assembleNissanRelease
```

产物位于 `app/build/outputs/apk/nissanRelease/`。当前变体使用本机 debug 密钥签名，应用本身不可调试。覆盖前核对包名、签名和身份文件，不要为解决签名冲突而卸载丢失配对。含私有身份的 APK 不应公开。

## 快速入口

Windows 本地可按改动范围运行：

```powershell
.\tools\build-nissan.ps1 -Scope core
.\tools\build-nissan.ps1 -Scope platform
.\tools\build-nissan.ps1 -Scope app
```

日常局部修改可只跑相关用例，不重复跑Lint/APK。例如视频并发/生命周期：

```powershell
.\tools\build-nissan.ps1 -Scope app -TestsOnly -TestFilter '*UsbVideoLifecycleTest','*BoundedVideoWorkerTest'
```

音频修改还需覆盖平台播放/PCM测试，不能只跑应用策略；可分别选择 `-Scope platform` 与 `-Scope app -TestsOnly`。`-TestFilter` 只允许 app/platform；`full` 会拒绝过滤或省略Lint/APK，避免把局部通过误作发布验收。

完整发布前检查（核心测试、平台测试、日产应用测试、lint 和 APK）：

```powershell
.\tools\build-nissan.ps1 -Scope full
```

脚本默认使用 `--max-workers=2` 和 `--configuration-cache`。需要清楚地测量一次性配置或排查配置缓存时，可加 `-NoConfigurationCache`；需要避免 Gradle daemon 时加 `-NoDaemon`。脚本不读取或生成身份文件、签名配置、配对密钥或 APK 到源码树之外的任何位置。

等价的 CI 任务集合为：

```text
:core:common:test :core:nearby:test :core:auth:test
:core:dmsdp:test :core:hisight:test :core:session:test
:platform:testReleaseUnitTest :app:testNissanReleaseUnitTest
:app:lintNissanRelease :app:assembleNissanRelease
```

CI 通过 `--configuration-cache` 复用配置阶段；代码或构建脚本变化后，Gradle 会自动丢弃不适用的缓存。配置缓存只加速 Gradle 配置，不减少测试、lint 或 APK 任务。

## 实测基线（2026-12-13，Windows 11）

测试环境：Java 17、Gradle 8.13、Android SDK `D:\Android\Sdk`、`--max-workers=2`。以下是同一工作树的完整任务集合，不是干净 checkout 的承诺值：

| 场景 | 结果 | 时间 | 任务状态 |
| --- | --- | ---: | --- |
| 首轮完整检查（原配置） | 成功 | 255.06 s | 136 actionable；115 executed、21 from cache |
| 普通增量复跑（原配置） | 成功 | 26.10 s | 136 actionable；1 executed、135 up-to-date |
| 修复后的配置缓存首轮 | 成功 | 约 138 s | 137 actionable；20 executed、117 up-to-date |
| 修复后的配置缓存命中轮 | 成功 | 约 12 s | 137 actionable；1 executed、136 up-to-date |

配置缓存首轮期间原有的 Kotlin/Android 输出被重新判定；命中轮才用于衡量配置阶段收益。普通增量中唯一反复执行的是 `:app:lintNissanRelease`，其报告任务由 Android Lint 管理，不能通过删测试或伪造输出规避。

优化前测试基线合计 1,326 项：核心六模块 662、平台 release 单测 389、日产应用单测 275；失败、错误和跳过均为 0。这个数字按 XML 报告统计，随测试增删变化，不是对真机行为的承诺。

## 原生库与工具链边界

平台 JNI 仍按现有配置构建 `armeabi-v7a`、`arm64-v8a`、`x86`、`x86_64` 四个 ABI，使用 NDK `21.4.7075529`。当前没有足够的实车证据证明可以删除任一 ABI，因此没有为缩短构建时间改变 APK 内容。真正的车机验收仍需在目标 NTDA3 上安装并记录 ADB/车机日志。

构建前可运行公开树检查：

```powershell
python tools/check_public_tree.py
```

它会拒绝身份 JSON、签名材料、私钥和 APK 进入仓库；不要把本机签名或配对数据加入提交。

## audio13 最终验证（主工作树）

完整发布任务集通过：**1,361 项**（core 662、platform release 395、Nissan app 304），失败/错误/跳过均为0；`lintNissanRelease`、`assembleNissanRelease` 通过。相较1,326项基线新增35项关键回归，没有通过删除协议或并发生命周期覆盖来压低数量。

| 场景 | 耗时 | 实际工作 |
| --- | ---: | --- |
| 最后一次源码修改后的完整验证 | 81.37 s | 编译、全模块检查、受影响单测、Lint、APK |
| 提交后增量完整验证 | 7.46 s | 3项任务执行，134项up-to-date；更新Git元数据与APK |
| 同一代码无改动、配置缓存命中复检 | 2.18 s | 1项执行，136项up-to-date |
| 视频局部回归入口 | 6.93 s | 实际执行16项视频worker/USB生命周期用例，省略Lint/APK |

2.18秒是充分预热后的缓存命中复检，不是重新执行1,361项用例或源码改动后完整编译的时间。前面的同工作树对照26.10→约12秒更适合观察配置缓存收益；本表展示最终交付的实际结果，不保证固定耗时。

日常修改按模块/类过滤，只跑受影响用例；发布仍用不接受过滤的 `-Scope full`。当前 `TestFilter`/`TestsOnly` 快速入口和 full 拒绝过滤的保护均已验证。测试XML可能被最后的局部验证覆盖，完整发布数量以上述完整任务运行记录为准。
