package io.github.gcbond.openhc.platform.usb

import android.content.Context
import android.hardware.usb.*
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import android.os.Process
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.Locale
import java.util.UUID

/** Android 4 调试兜底：只由 root 打开白名单 NCM 节点，不改系统和节点权限。 */
class RootUsbAccess internal constructor(
    private val context: Context, private val cancelled: () -> Boolean, private val log: (String) -> Unit,
) {
    internal data class Candidate(val sysPath: String, val node: String, val vendor: Int, val product: Int, val configuration: Int)
    internal data class Opened(val candidate: Candidate, val device: UsbDevice,
        val connection: UsbDeviceConnection, val description: UsbDeviceDescription)
    private var checked = false
    private var ready = false
    private var helper: File? = null

    internal fun prepare(): Boolean {
        if (checked) return ready
        checked = true
        if (Build.VERSION.SDK_INT !in 16..20) return false
        log("root-usb-v2 检测开始：appUid=${Process.myUid()} SDK=${Build.VERSION.SDK_INT}，等待 SuperSU 授权（最多30秒）")
        var command: RootCommand? = null
        var rootGranted = false
        try {
            command = RootCommand.start(listOf("su", "-c", "id"), log)
            val exit = command.await(30_000, cancelled)
            log("ROOT_CHECK RESULT：exit=$exit uid0=${RootCommand.isRootIdentity(exit, command.output())}")
            if (!RootCommand.isRootIdentity(exit, command.output())) {
                throw IOException("su 未获得 uid=0，exit=$exit output=${command.output().take(1024)}")
            }
            rootGranted = true
            log("ROOT_CHECK SUCCESS：su -c id 成功，已确认 uid=0；开始准备 USB 辅助程序")
            val file = File(context.getDir("root-usb", Context.MODE_PRIVATE), "root-usb-helper.dex")
            context.assets.open("root-usb-helper.dex").use { input ->
                file.outputStream().use { output -> input.copyTo(output); output.fd.sync() }
            }
            helper = file
            ready = true
            log("ROOT_HELPER READY：DEX ${file.length()} 字节；仅临时传递设备句柄")
        } catch (e: Exception) {
            log("${if (rootGranted) "ROOT_HELPER" else "ROOT_CHECK"} FAILED：${failure(e)}；继续标准 USB 流程")
        } finally { command?.close() }
        return ready
    }

    internal fun discover(excluded: Set<String> = emptySet()): Candidate? = if (ready) candidates().firstOrNull { it.node !in excluded } else null
    internal fun nodes(): Set<String> = candidates().map { it.node }.toSet()

    internal fun grantPhonePermission(device: UsbDevice): Boolean {
        if (!HuaweiPhone.isHuaweiVendor(device.vendorId) || device.productId !in HuaweiPhone.NORMAL_PRODUCT_IDS || !prepare()) return false
        var command: RootCommand? = null
        return try {
            val args = listOf("/system/bin/app_process", "/system/bin",
                "io.github.gcbond.openhc.root.RootUsbPermissionGrant", device.deviceName,
                Process.myUid().toString(), device.vendorId.toString(), device.productId.toString())
            val shell = "CLASSPATH=" + RootCommand.quote(helper!!.absolutePath) + " exec " + args.joinToString(" ") { RootCommand.quote(it) }
            command = RootCommand.start(listOf("su", "-c", shell), log)
            val exit = command.await(8_000, cancelled)
            val success = exit == 0 && command.output().contains("ROOT_USB_PERMISSION GRANTED uid=${Process.myUid()}")
            log("ROOT_USB_PERMISSION RESULT：exit=$exit success=$success；由应用复查系统授权")
            success
        } catch (e: Exception) {
            log("ROOT_USB_PERMISSION FAILED：${failure(e)}；回退系统 USB 授权框")
            false
        } finally { command?.close() }
    }

    internal fun open(candidate: Candidate): Opened {
        check(ready)
        if (cancelled()) throw IOException("操作已取消")
        if (candidate !in candidates()) throw IOException("root 打开前 NCM 设备已变化")
        val name = "openhc-root-" + UUID.randomUUID().toString().replace("-", "")
        val server = LocalServerSocket(name)
        val lock = Any()
        var abandoned = false
        var received: ParcelFileDescriptor? = null
        var raw: ByteArray? = null
        var error: Exception? = null
        var done = false
        var accepted: LocalSocket? = null
        val receiver = Thread({
            var owned: ParcelFileDescriptor? = null
            try {
                val socket = server.accept()
                synchronized(lock) { accepted = socket; if (abandoned) socket.close() }
                socket.use {
                    it.soTimeout = 3000
                    if (it.peerCredentials.uid != 0) throw IOException("辅助进程不是 root uid")
                    val input = DataInputStream(it.inputStream)
                    val marker = input.read()
                    val fds = it.ancillaryFileDescriptors ?: emptyArray()
                    try {
                        if (marker != 0x4f || fds.size != 1) throw IOException("USB FD 交接协议错误 marker=$marker count=${fds.size}")
                        owned = ParcelFileDescriptor.dup(fds[0])
                    } finally { fds.forEach { fd -> try { FileInputStream(fd).close() } catch (_: Exception) {} } }
                    val length = input.readInt()
                    if (length !in 18..65536) throw IOException("USB 描述符长度非法 $length")
                    val bytes = ByteArray(length)
                    input.readFully(bytes)
                    synchronized(lock) {
                        if (!abandoned) { received = owned; owned = null; raw = bytes }
                    }
                }
            } catch (e: Exception) { synchronized(lock) { error = e } }
            finally {
                try { owned?.close() } catch (_: Exception) {}
                synchronized(lock) { done = true }
            }
        }, "OpenHC-RootFD").apply { isDaemon = true; start() }
        var command: RootCommand? = null
        var transferred: ParcelFileDescriptor? = null
        try {
            // app_process 会注册 LocalSocket/PFD 等框架 JNI；直接 dalvikvm -cp 不会。
            val args = listOf("/system/bin/app_process", "/system/bin",
                "io.github.gcbond.openhc.root.RootUsbHelper", name, candidate.node,
                Process.myUid().toString(), candidate.vendor.toString(), candidate.product.toString())
            log("ROOT_OPEN START：${candidate.node} vid=%04x pid=%04x config=%d".format(candidate.vendor, candidate.product, candidate.configuration))
            log("ROOT_RUNTIME：使用 app_process 初始化 Android 框架 JNI")
            val shell = "CLASSPATH=" + RootCommand.quote(helper!!.absolutePath) + " exec " +
                args.joinToString(" ") { RootCommand.quote(it) }
            command = RootCommand.start(listOf("su", "-c", shell), log)
            val deadline = System.nanoTime() + 8_000_000_000L
            while (!synchronized(lock) { done }) {
                if (cancelled()) throw IOException("操作已取消")
                if (System.nanoTime() >= deadline) throw IOException("root FD 交接超时 8000ms")
                command.exitCode()?.let { if (it != 0) throw IOException("辅助程序退出 exit=$it ${command.output().take(1024)}") }
                Thread.sleep(25)
            }
            synchronized(lock) { transferred = received; received = null; error?.let { throw it } }
            val fd = transferred ?: throw IOException("辅助程序没有交出 USB FD")
            val exit = command.await(1000, cancelled)
            if (exit != 0) throw IOException("辅助程序退出 exit=$exit")
            val descriptors = RootUsbDescriptors.parse(raw ?: throw IOException("缺少 USB 描述符"), candidate.configuration)
            require(descriptors.vendor == candidate.vendor && descriptors.product == candidate.product) { "设备身份已变化" }
            require(NcmInterfaces.select(descriptors.description()) != null) { "当前配置没有可用 NCM 接口" }
            if (candidate !in candidates()) throw IOException("FD 交接后 NCM 设备已变化")
            log("ROOT_FD RECEIVED：root peer 已验证，收到1个 FD；描述符解析成功")
            if (cancelled()) throw IOException("操作已取消")
            val device = legacyDevice(candidate.node, descriptors)
            log("ROOT_DEVICE BUILT：legacy UsbDevice 接口项=${device.interfaceCount}")
            val constructor = UsbDeviceConnection::class.java.getDeclaredConstructor(UsbDevice::class.java).apply { isAccessible = true }
            val connection = constructor.newInstance(device)
            try {
                val open = UsbDeviceConnection::class.java.getDeclaredMethod("open", String::class.java, ParcelFileDescriptor::class.java).apply { isAccessible = true }
                if (open.invoke(connection, candidate.node, fd) != true) throw IOException("UsbDeviceConnection.open 返回 false")
                if (cancelled()) throw IOException("操作已取消")
                log("ROOT_OPEN SUCCESS：connection fd=${connection.fileDescriptor}，root FD 已交给应用，描述符 ${raw!!.size} 字节；开始初始化 NCM")
                return Opened(candidate, device, connection, descriptors.description())
            } catch (e: Exception) { connection.close(); throw e }
        } catch (e: Exception) {
            log("ROOT_OPEN FAILED：${failure(e)}")
            throw IOException("root USB 打开失败：${failure(e)}", e)
        } finally {
            val cleanup = synchronized(lock) {
                abandoned = true
                val resources = received to accepted
                received = null
                resources
            }
            quietClose { cleanup.first?.close() }
            quietClose { cleanup.second?.close() }
            quietClose { transferred?.close() }
            quietClose { command?.close() }
            // close(server) 在部分旧 ROM 上不能唤醒 accept；自连一次确保线程退出。
            if (receiver.isAlive) try {
                LocalSocket().use { it.connect(LocalSocketAddress(name, LocalSocketAddress.Namespace.ABSTRACT)) }
            } catch (_: Exception) {}
            quietClose { server.close() }
            try { receiver.join(200) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
    }

    private fun quietClose(close: () -> Unit) {
        try { close() } catch (e: Exception) { log("ROOT_CLEANUP：${failure(e)}") }
    }

    private fun legacyDevice(node: String, model: RootUsbDescriptors): UsbDevice {
        val arrayType = Array<Parcelable>::class.java
        val ifaceCtor = UsbInterface::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, arrayType).apply { isAccessible = true }
        val epCtor = UsbEndpoint::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).apply { isAccessible = true }
        val interfaces: Array<Parcelable> = model.interfaces.map { iface ->
            val endpoints: Array<Parcelable> = iface.endpoints.map { ep ->
                epCtor.newInstance(ep.address, ep.attributes, ep.packetSize, ep.interval) as Parcelable
            }.toTypedArray()
            ifaceCtor.newInstance(iface.id, iface.clazz, iface.subclass, iface.protocol, endpoints) as Parcelable
        }.toTypedArray()
        return UsbDevice::class.java.getDeclaredConstructor(String::class.java, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, arrayType).apply { isAccessible = true }
            .newInstance(node, model.vendor, model.product, model.deviceClass, model.subclass, model.protocol, interfaces)
    }

    companion object {
        /** 仅供启用 root 调试的旧系统插拔门控使用；不会请求 root。 */
        fun isPhonePresent(): Boolean = candidates().isNotEmpty()
        internal fun isPresent(candidate: Candidate): Boolean = candidate in candidates()
        private fun candidates(root: File = File("/sys/bus/usb/devices")): List<Candidate> = try {
            root.listFiles().orEmpty().filter { !it.name.contains(':') }.mapNotNull { file ->
                fun read(name: String, radix: Int = 16) = try { File(file, name).readText().trim().toInt(radix) } catch (_: Exception) { null }
                val vid = read("idVendor") ?: return@mapNotNull null
                if (vid != 0x12d1 && vid != 0x339b) return@mapNotNull null
                val pid = read("idProduct") ?: return@mapNotNull null
                val bus = read("busnum", 10) ?: return@mapNotNull null
                val dev = read("devnum", 10) ?: return@mapNotNull null
                val cfg = read("bConfigurationValue", 10) ?: return@mapNotNull null
                if (bus !in 1..999 || dev !in 1..999 || cfg !in 1..255) return@mapNotNull null
                val ifaces = file.listFiles().orEmpty().filter { it.name.startsWith(file.name + ":") }
                fun attr(f: File, name: String) = try { File(f, name).readText().trim().toInt(16) } catch (_: Exception) { -1 }
                if (!ifaces.any { attr(it, "bInterfaceClass") == 2 && attr(it, "bInterfaceSubClass") == 13 } ||
                    !ifaces.any { attr(it, "bInterfaceClass") == 10 }) return@mapNotNull null
                Candidate(file.absolutePath, String.format(Locale.US, "/dev/bus/usb/%03d/%03d", bus, dev), vid, pid, cfg)
            }
        } catch (_: Exception) { emptyList() }
        internal fun kernelState(candidate: Candidate): String = try {
            File(candidate.sysPath).listFiles().orEmpty().filter { it.name.startsWith(File(candidate.sysPath).name + ":") }
                .sortedBy { it.name }.joinToString("; ") { iface ->
                    fun value(name: String) = try { File(iface, name).readText().trim() } catch (_: Exception) { "?" }
                    "${iface.name} alt=${value("bAlternateSetting")} endpoints=${value("bNumEndpoints")}"
                }
        } catch (e: Exception) { "不可读: ${e.message}" }
        private fun failure(e: Throwable): String = generateSequence(e) { it.cause }.take(4)
            .joinToString(" -> ") { "${it.javaClass.simpleName}: ${it.message}" }
    }
}
