# NTDA3 P350 无线探针

独立 API 19 instrumentation APK，仅用于停车后的台架或实车测试。与 OpenHC 不共享签名、身份和数据。仅接受已核对的原厂服务 APK 摘要及 Binder 描述符。构建产物和独立调试密钥在本机 LocalAppData 下，不提交。

在仓库根目录使用 PowerShell，要求 JDK 17、Android SDK 35 和 build-tools 35.0.0。

```powershell
./tools/anwprobe/build.ps1 -Sdk D:\Android\Sdk
adb install -r "$env:LOCALAPPDATA/OpenHC/anwprobe/probe.apk"
adb shell am instrument -w io.github.gcbond.anwprobe/.Probe
```

默认仅查询。以下主动测试分开运行，确保蓝牙无通话、车机 Wi-Fi 未连接，执行期间不要中止仪器进程。ANW Socket 初始化是全局状态，没有跨进程独占保证。热点测试临时替换系统热点配置并尝试恢复，可能共享车载数据。若中断，检查原厂蓝牙和 Wi-Fi 设置再继续。

```powershell
adb shell am instrument -w -e mode listen io.github.gcbond.anwprobe/.Probe
adb shell am instrument -w -e mode ap io.github.gcbond.anwprobe/.Probe
adb shell am instrument -w io.github.gcbond.anwprobe/.Probe
```

检查输出中是否出现 failure，不能只看 adb 退出码。卸载仅用 adb uninstall io.github.gcbond.anwprobe。

## 2026-12-19 实车记录

- 普通应用 UID 能绑定正在运行的 ANW，蓝牙电源为 1，地址通过格式及占位值检查。未输出地址。
- 25 和 11 返回 2010，原厂日志显示通道占用。改用从 30 向下选择，仅对 2010 跳过。两轮均回读通道 30、29，索引分别为 0、1。控制通道 SDP 创建和删除成功，两个监听关闭，原厂日志确认释放，Socket 状态回到 0。原厂 SPP 状态保持 0。
- 首次查网卡缺 INTERNET 权限，补齐后有一次 6 秒内未获取地址。后续两次取得 wlan0 地址 192.168.43.1。最终版最长等待 15 秒，实测 TCP 绑定成功，地址保持 5 秒。热点回到 11，Wi-Fi 回到 3，原 SSID、密钥类型和密码比对通过。
- 上述测试相互独立。未确认远端 SDP 中 FE35 的字节序、认证通道实际入站、双向数据、手机 DHCP、同时运行、电话共存和投屏。探针只发布控制服务，不接受连接。不能把本地 SDP 句柄当成远端可发现的证据。
- 下一步用外部客户端核对 FE35，再将 ANW profile 17 的连接请求、SocketDataIND 和 SocketWrite 接入 RfcommEndpoint。按请求动态处理认证 UUID，只有回读确认的通道才能交给协议层。热点选择仅使用 wlan0，避免误选车载 usb1 地址。

## 手机扫码探针

构建还需要本机 Gradle 缓存中的 ZXing core 3.4.1。车机停稳、蓝牙空闲时从仓库根目录运行。只传车型字段，不传身份密钥。

```powershell
$h = (Get-Content ../.debug-identity/openhc-identity.json -Raw | ConvertFrom-Json).host
$model = $h.modelId + $h.subModelId
adb shell am instrument -w -e mode scan -e model $model io.github.gcbond.anwprobe/.Probe
```

scan 模式显示临时二维码，最多 180 秒，返回键提前退出。只处理 profile 17 且 Index 等于控制监听索引的请求，接收后只计数，不发协议响应。若 ANW 为入站连接另分配索引，当前过滤可能漏报。不要将连接动画或卡片视为成功建立 RFCOMM。

2026-12-19 两次华为手机扫码均能拉起连接流程，第一轮 GUID 混合字节序提示重新连接，第二轮网络字节序出现动画后失败。两轮均 requests=0、rxBytes=0、socketAfter=0。观察到 DLCI 54，未确认与 HiCar 关联。需独立验证远端 SDP 记录及实际入站索引。

## P350 服务发现复测

Windows 电脑蓝牙开启、车机通过 ADB 连接时运行 python tools/anwprobe/bench.py。脚本只查询本次探针提供的车机地址，默认不主动建立 RFCOMM。可选 --ping 会发起 FE35 连接，可能弹出配对提示，仅用于明确允许电脑配对的台架。不要单独记录 bench 模式的原始 instrumentation 输出，其中有蓝牙地址。构建使用 ZXing core 3.4.1。

P350 将 GUID 前三个字段按小端解释。网络序输入时电脑读到 35FE0000 开头的错误 UUID。改用 GUID 后，单独发布 128 位记录时，Windows 指定 128 位查询成功，指定 16 位及默认查询无匹配。单独发布 16 位记录后默认查询成功。最终同时向同一监听通道注册两条记录，电脑通过 16 位、128 位、默认查询均得到正确 FE35 服务，SDP 协议描述均指向 RFCOMM 30。此前电脑直连曾超时，不能据此断定手机配对状态。手机是否使用短 UUID 仍需实测。

## 手机入站与原厂自动接听

双 SDP 记录版本在手机改用 USB 共享网络后，实车收到 DLCI 60、profile 17、index 0 的请求及连接状态 1。网络环境与 SDP 同时改变，不能单独归因。未验证首包与认证。

P350 原厂程序在探针处理广播前已调用 SocketConnectResponse。旧版探针再次调用 AcceptConnectRequest 后，Binder 事务 0x19 持续阻塞，超时和 finally 无法执行。新版仅观察请求、状态与数据长度，禁止重复应答。不要覆盖安装旧版探针重试。

经用户授权单独重启原厂 ANW 服务后，新版实车扫码收到 requests=1、rxBytes=163。removeFull=1、remove=1、close=1 两次、deinit=1、socketAfter=0。仅计数，未解析或回复首包。

## P350 主动回连预检

先在车机停稳、原厂免提已连接目标华为手机时使用。无需扫码或切换热点。以下命令在 OpenHC 仓库根目录分别执行。首条只安装独立探针并读状态，后续每次只执行指定阶段。日志保存在本机 `%LOCALAPPDATA%/OpenHC/anwprobe/`。

```powershell
./tools/anwprobe/run.ps1 -Install
./tools/anwprobe/run.ps1 -Mode watch
./tools/anwprobe/run.ps1 -Mode discover
./tools/anwprobe/run.ps1 -Mode dial -ParkedAndIdle
```

1. phone 查询 HFP 状态及当前地址，显示最后两字节。hfp=1 且 phone 有效时核对目标。若原厂只连了媒体音频，先连接免提。探针不会自行选择配对列表里的其他设备。
2. watch 在约 30 秒内观察原厂 HFP 广播并每秒读取状态。可在手机端手动断开、重连原厂蓝牙。比较 events 计数和 hfp 状态变化。广播只用来触发复核。
3. discover 对当前免提手机查询 FE35 的远端 RFCOMM 通道，不初始化共享 Socket。未查到时检查手机 HiCar 服务是否可发现、原厂服务缓存和 GUID 返回格式。不要使用车机的本地监听号代替手机通道。
4. dial 只在车辆停稳、无通话、OpenHC 无线和其他蓝牙探针均空闲时执行。重新查询目标及通道，单次拨号，不写业务数据。成功需同时看到 rfcommConfirmed=true、close=1、slotAfter=0、deinit=1、socketAfter=0。没有验证 HiCar 认证或投屏。若有 failure 或回收异常，先检查原厂电话、音乐及 Socket 状态，不自动重试。10 秒仅限制状态轮询，无法强制结束阻塞中的原厂 Binder 调用。不要中途终止。

全局 Socket 接口没有进程间独占锁。拨号测试不修改系统配对、热点或 OpenHC 信任库。手机地址后两字节仅供人工核对，不作为授权依据。
单独刷新 FE35 可使用 ./tools/anwprobe/run.ps1 -Mode refresh。该命令读取当前免提手机并刷新服务记录，复核两次有效通道，不打开 RFCOMM 或热点。
