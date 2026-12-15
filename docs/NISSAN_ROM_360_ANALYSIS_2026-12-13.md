# NTDA3_P350 后装360、倒车窗口与车速：静态及既有日志分析

日期：2026-12-13；2026-12-15归档。以下为当时只读分析快照，不是当前实现状态。分析时未改ROM、原车应用或OpenHC代码，未调用MCU控制接口。

后续vehicle1–3已加入只读采集和实时原始车速显示；仍未实现Hook或限速。最新规则为真实倒车默认显示、来源/挡位未知不拦截，仅新非倒车触发判断速度。请以[NISSAN_360_SPEED_DRAFT.md](NISSAN_360_SPEED_DRAFT.md)和[NISSAN_360_HOOK_PLAN.md](NISSAN_360_HOOK_PLAN.md)为准。下文建议不是已完成的功能或实车验收。

## 用户确认的实际接线

后装360主机自行完成拼接，合成总画面送入原车倒车视频输入。倒车、转向均复用同一显示触发信号。因此该信号在OpenHC里应称cameraActive/360占屏，不应命名为gearR。

视频链路：四路摄像头 → 后装360主机拼接/切视角 → 原车相机视频输入 → ViewMonitor的Camera预览/系统级窗口 → 屏幕。
控制链路：360主机的倒车/转向显示触发 → 原车MCU → AutoCore ReverseManager → ReverseSignalService → ReverseActivity。

## ROM和运行证据

- 输入：用户现用升级目录下update.zip。直接读取build.prop：NTDA3_P350、Android4.4.3、API19。
- ViewMonitor.apk：包com.hsae.d531mc.vm，中文名“倒车”，versionName=20190428，android.uid.system/persistent，包含CAMERA、SYSTEM_ALERT_WINDOW和STATUS_BAR等权限。
- ReverseSignalService.java:34-45,127-131：监听原车Reverse状态，触发startActivity；未resumed时每200ms尝试再次打开。
- WindowActivity.java:25,94-111：通过WindowManager.addView添加type2014的系统级窗口；onPause时若仍有信号会请求重新显示。
- PreviewSurfaceView.java:21,47-48：Camera.open → setPreviewDisplay → startPreview。ReverseActivity.java:147-158只构造预览/警告图/静态辅助线，配置有AVM时隐藏后两者；未见本App负责四路相机拼接。
- native libmcud.so提供getQuickReverseStateNative，与/dev/fastcamera相关；ROM还存在底层快速倒车支持。不能仅凭APK存在就断言所有阶段均由Activity显示。

已有真实车机audio9日志：[公开脱敏副本](../logs/2026-12-12-194732-audio9/logcat-main-system.txt)。下列行号对应本地原始文件，脱敏/空行整理后行号可能变化，请按时间和事件检索。

- 2477行：12-12 19:44:08.530，MCU 65H REVERSE data2=1。
- 2497行：19:44:08.550，fastcamera=0。
- 2515行：ReverseService收到true。
- 2823行：19:44:08.940，ReverseActivity addWindowView，type2014。
- 2839/2847行：surfaceCreated，相机预览申请720×480。
- 3795/3815行：19:44:16.510/520，reverse=false，服务收到退出。
- 4917/5285等行存在同样的再次进入流程。

结论：这些已记录的实车片段确实经过倒车App的显示窗口；“系统抢屏”的感觉来自系统应用的高优先级窗口及重新拉起机制。720×480是该次车机预览配置，不等同360摄像头原始分辨率，也不能直接判断其他制式/配置的最高能力。这是audio9旧日志，不是audio13的新测试。

## 车速：有数据和只读getter，单位仍需核实

- AutoCore MCU链路：core/mcu/McuReceiver.java:327-333 AUTO_SPEED(action10)，442-448 VCAN_SPEED(action51)。均组合为((data2 & 255)<<8)+(data3 & 255)，未做比例换算。
- core/vehicle/VehicleManager.java:712-734保存mSpeed；925-927提供getSpeed。
- autosdk/vehicle/Vehicle.java:247-252通过Binder同步getSpeed。
- 服务名com.hsae.auto.IBINDER_VEHICLE，由AutoService注册；VehicleStub的getter未见单独权限检查或授权key参数。
- 车速推送回调有厂商key/权限位检查；不应为了监听车速去伪造授权。优先验证同步getter，在后台低频采样即可。
- 原车真实日志有AUTO_SPEED及Diagnose speed=0/4/16/36/38等变化，证明系统已接收该值。静态代码不能证明它就是km/h；需和仪表对照确认缩放。
- 普通OpenHC进程是否能查到/调用Binder尚待真机验证；若受限，可沿用已授权root的独立只读helper调用同一个getter，不必刷ROM。当前OpenHC没有订阅这些车速/倒车接口，audio13也没有专门输出这些字段。

## 360占屏状态与档位的区别

- Reverse.java通过com.hsae.auto.IBINDER_REVERSE提供getReverseState、getFrameType及不带厂商key的状态回调。
- ReverseManager.java:795-839：逆向显示信号、AVM frame非零均可能促成reverse(true)。因此该值本身也不是可靠的变速箱R挡证明。
- ReverseConst.AVMFrame有0=DA、3=后视+全景、7=前视+全景、11/12=左右视等原生模式，但不能假定后装360把它自己的视角回传给原车。
- ROM存在Gear枚举和MCU action48解析，但IVehicle没有档位getter；VehicleManager.onVehicleGearInfoResponse只更新内部状态/CarPlay，没有向SDK客户端分发Gear回调。不能据SDK有Gear接口名就声称OpenHC可直接取得真实P/R/N/D。
- ACTION_REVERSING/ACTION_VEHICLE_SPEED在SDK里虽有常量，当前反编译Java未见实际广播发送者；优先Binder而不是靠猜广播。

## 推荐的适配边界

1. 先加只读诊断：cameraActive、原生AVM frame、速度原值/来源/有效性/数据年龄、前台包/窗口、HiCar Surface状态及音频焦点。事件变化即记录，速度只低频采样；未知不当作0。
2. 收到cameraActive立即让原车显示优先；禁止HiCar连接成功/恢复时自动顶到前台。保持USB/TCP/协议保活和音频链路；隐藏时使用既有视频Surface/解码生命周期释放非必要显示资源，不任意丢加密字节。
3. 收到明确退出后，对HiCar“恢复前台”做短暂防抖并取消旧延迟任务。仅在原先确为HiCar、连接仍有效且没有手动返回原车主页时恢复，按既有机制等关键帧/重同步，避免返回黑屏。
4. 车速用于补充上下文、日志分组和已验证后的恢复策略；实际显示触发信号作为360占屏的主依据。原车360显示/退出及后装盒子速度阈值继续由原系统控制。
5. 此路径可改善HiCar避让、后台资源占用和返回稳定性；后装主机拼接质量、输入制式和原360自身延迟不能仅靠OpenHC改变。

建议回归：倒车触发、左右转向触发、短脉冲/快速重复触发、相机活动期间HiCar首次连接/重连、相机退出时用户已回原车主页、Binder不可用/速度过期、Surface重建；区分正常相机覆盖与真正视频异常。

## 同时发现的音频关联线索

VehicleManager每次收到速度都会调用AudioVolumeConverter.speedOffset，继而执行原生ChangeSpeedVolumeIncreaseNative。旧日志2237等行显示随速音量mCurrentLevel=2；2255等行为speedLevel=2，3047等行为speedLevel=0。

这证明原车有实际运行的随速音量补偿。后续导航爆音对照值得记录该设置，并在用户手动关闭随速补偿后比较。当前证据不能把快播、卡顿或持续无声归因于它；不能用此线索替代已有音频传输/播放头诊断。

## 分析限制

JADX合并反编译多个APK/JAR，存在同名类来源覆盖风险；关键结论以AutoCore服务注册、SDK getter、MCU解析、ViewMonitor实际调用及原车日志交叉核对。未连接真机，未验证普通UID的Binder访问、车速单位、真实档位可读性和后装盒子的详细协议。
