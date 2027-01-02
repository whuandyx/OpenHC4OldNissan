package io.github.gcbond.openhc.platform.bluetooth

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import android.util.Log
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Adapter for the Bluetooth service used by the P350 NTDA3 ROM.
 *
 * The ROM does not publish Android's BluetoothManager service. Its exported
 * `com.anwsdk.service.AnwPhoneLink` binder owns the RFCOMM sockets instead.
 * Keep one instance for the lifetime of a wireless attempt and create one
 * [AnwRfcommServer] per OpenHC RFCOMM service. The service's connection request
 * callback accepts profile 17 internally. This adapter deliberately does not
 * call AcceptConnectRequest again.
 *
 * This class is specific to the ANW API used by NTDA3 P350. It is kept in the
 * platform layer so the session protocol can continue to depend only on
 * [RfcommEndpoint] and [RfcommEvents].
 */
class AnwBluetooth(
    context: Context,
    private val threadName: String = "OpenHC-AnwBluetooth",
    private val profileOnly: Boolean = false,
) : AutoCloseable {

    private val appContext = context.applicationContext
    // All socket operations, incoming broadcasts and Binder data are ordered on this one queue.
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, threadName).apply { isDaemon = true } }
    private val endpoints = HashMap<Int, AnwSocketEndpoint>()
    private val channels = HashSet<Int>()
    private val sdpHandles = HashMap<Int, List<Long>>()
    private val boundLatch = CountDownLatch(1)
    @Volatile private var binder: IBinder? = null
    @Volatile private var serviceUid = -1
    @Volatile private var lost = false
    val serviceLost: Boolean get() = lost || binder?.isBinderAlive == false
    private var bound = false
    private var channelsWereListening = false
    private var initialized = false
    private var callbackRegistered = false
    private var receiverRegistered = false
    private var localAddressValue: String? = null

    internal fun enqueue(task: () -> Unit) {
        try { io.execute(task) } catch (_: RejectedExecutionException) { /* late callback */ }
    }

    private val callback = object : Binder() {
        init {
            attachInterface(null, CALLBACK_DESCRIPTOR)
        }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == CALLBACK_TRANSACTION) {
                if (Binder.getCallingUid() != serviceUid) return false
                data.enforceInterface(CALLBACK_DESCRIPTOR)
                val index = data.readInt()
                val bytes = data.createByteArray()
                val length = data.readInt()
                if (reply != null) reply.writeNoException()
                if (bytes != null && length in 1..bytes.size) {
                    val arrived = SystemClock.elapsedRealtime()
                    enqueue {
                        // connect() verifies the slot before this serial queue can dispatch any data.
                        val target = endpoints[index]
                        if (target is AnwRfcommClient) target.traceFirst(bytes, length, arrived)
                        target?.incomingData(bytes.copyOf(length))
                    }
                }
                return true
            }
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(CALLBACK_DESCRIPTOR)
                return true
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                CONNECT_REQUEST_ACTION -> {
                    if (intent.getIntExtra("ProfileType", -1) != PROFILE_SOCKET) return
                    val index = intent.getIntExtra("Index", -1)
                    val address = intent.getStringExtra("Address").orEmpty()
                    // P350 has already accepted the RFCOMM request before this
                    // broadcast reaches clients. Never call AcceptConnectRequest.
                    enqueue { endpoints[index]?.incomingAccepted(address) }
                }
                CONNECT_STATUS_ACTION -> {
                    if (intent.getIntExtra("Profile", -1) != PROFILE_SOCKET) return
                    val index = intent.getIntExtra("Index", -1)
                    val value = intent.getIntExtra("Value", 0)
                    val lost = intent.getIntExtra("Linklost", 0) != 0
                    if (value <= 0 || lost) enqueue { endpoints[index]?.incomingClosed() }
                    else if (value == 1) {
                        enqueue {
                            val address = intent.getStringExtra("Address").orEmpty()
                            endpoints[index]?.incomingAccepted(address)
                        }
                    }
                }
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            if (!lost && !closing.get()) binder = service
            boundLatch.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            lost = true
            binder = null
            boundLatch.countDown()
            enqueue { endpoints.values.toList().forEach { it.incomingClosed() } }
        }
    }

    /** Only called from the controller worker, never the main looper delivering the bind callback. */
    fun localAddress(): String? {
        if (!bound) {
            val info = appContext.packageManager.getApplicationInfo(SERVICE_PACKAGE, 0)
            val digest = File(info.sourceDir).inputStream().use { anwFirmwareDigest(it) }
            val expected = "7de9db2389a44c6f5e11c8fc04cc74d73c688d81c48aeb32ec302ec91ede27fa"
            check(digest.indices.all { digest[it] == expected.substring(it*2, it*2+2).toInt(16).toByte() }) {
                "Unknown ANW firmware"
            }
            serviceUid = info.uid
            val intent = Intent(SERVICE_ACTION).setClassName(SERVICE_PACKAGE, SERVICE_CLASS)
            bound = appContext.bindService(intent, serviceConnection, 0)
        }
        if (serviceLost || !bound || !boundLatch.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS) ||
            binder?.isBinderAlive != true || binder?.interfaceDescriptor != SERVICE_DESCRIPTOR) throw IOException("ANW bind failed")
        if (readInt(3) != 1) throw IOException("ANW Bluetooth off")
        return AnwPeer.normalize(transactString(TRANSACTION_READ_LOCAL_ADDRESS)).also { localAddressValue = it }
    }

    /** Read on the worker after localAddress() verified and bound this service. No SocketInit. */
    fun connectedPhoneInfo(localAddress: String): AnwPeer.Phone? =
        AnwPeer.currentPhoneInfo(binder ?: throw IOException("ANW disconnected"), localAddress)

    fun connectedPhoneAddress(localAddress: String): String? =
        AnwPeer.currentPhone(binder ?: throw IOException("ANW disconnected"), localAddress)

    // P350 phone profiles only. localAddress() verifies the firmware and binds without SocketInit.
    fun hfpStatus(): Int = readSocketStatus(0, 0)

    fun switchHandsFree(peer: String, restore: Boolean, allowed: () -> Boolean): Boolean {
        check(profileOnly)
        val local = localAddressValue ?: return false
        if (AnwPeer.normalize(peer) != peer || local == peer) return false
        if (readInt(3) != 1 || readInt(67) != 0 || readSocketStatus(PROFILE_SOCKET, 0) != 0 ||
            readSocketStatus(PROFILE_SCO, 0) != 0 || readInt(TRANSACTION_GET_CALL_STATUS) != 0) return false
        if (restore) {
            if (hfpStatus() != 0 || !allowed()) return false
            val reply = transact(27) { writeString(peer) }
            try { reply.readInt() } finally { reply.recycle() }
        } else {
            if (readSocketStatus(2, 0) != 0 || connectedPhoneAddress(local) != peer || !allowed()) return false
            readInt(28)
        }
        // Command return codes are not confirmation. The caller checks profile 0 again.
        return true
    }

    /** Creates one outbound profile-17 RFCOMM connection. */
    fun client(
        address: String,
        uuid: UUID,
        channel: Int?,
        events: RfcommClient.Events,
        mtu: Long = DEFAULT_MTU,
    ): RfcommEndpoint = AnwRfcommClient(this, address, uuid, channel, events, mtu)

    internal fun connect(
        client: AnwRfcommClient,
        address: String,
        uuid: UUID,
        channel: Int?,
        mtu: Long,
    ) {
        val normalized = AnwPeer.normalize(address) ?: throw IOException("ANW 手机蓝牙地址无效")
        val local = localAddressValue ?: localAddress() ?: throw IOException("ANW 本机地址未读取")
        val service = binder ?: throw IOException("ANW disconnected")
        val current = AnwPeer.currentPhone(service, local)
        if (!normalized.equals(current, ignoreCase = true)) throw IOException("ANW 当前免提手机已切换")
        if (readInt(TRANSACTION_GET_CALL_STATUS) != 0) throw IOException("ANW 当前正在通话")
        if (readSocketStatus(PROFILE_SCO, 0) != 0) throw IOException("ANW SCO 音频通道正在使用")
        val control = uuidToAnwBytes(uuid).contentEquals(AnwPeer.controlGuid())
        val remoteChannel = if (control) {
            if (cleaning.get() != 0) throw IOException("上次连接仍在收尾")
            if (readInt(233) != 0 || readInt(67) != 0) throw IOException("ANW 蓝牙正在使用")
            AnwPeer.freshControlChannel(service, normalized).also { client.noteChannel(it) }
        }
            else channel ?: throw IOException("ANW 缺少认证通道")
        if (AnwPeer.currentPhone(service, local) != normalized || readInt(TRANSACTION_GET_CALL_STATUS) != 0 ||
            readSocketStatus(PROFILE_SCO, 0) != 0 || client.cancelled) throw IOException("ANW 手机状态已变化")
        if (remoteChannel !in 1..30) throw IOException("ANW RFCOMM 通道不合法：$remoteChannel")
        // Resolve FE35 before SocketInit. The OEM service may reject SDP while its
        // shared socket subsystem is already owned by another client.
        ensureReady()
        val reply = transact(TRANSACTION_SOCKET_CONNECT) {
            writeInt(PROFILE_RFCOMM)
            writeString(normalized)
            writeByteArray(uuidToAnwBytes(uuid))
            writeInt(remoteChannel)
            writeLong(mtu)
            writeLong(0L)
            writeInt(1)
        }
        val index = try {
            val rc = reply.readInt()
            val out = reply.createIntArray()
            if (rc != SUCCESS || out == null || out.size != 1 || out[0] !in 0..SOCKET_MAX_INDEX) {
                throw IOException("ANW SocketConnect failed ($rc)")
            }
            out[0]
        } finally {
            reply.recycle()
        }
        client.install(index, remoteChannel)
        endpoints[index] = client
        if (!waitForConnected(index, client)) throw IOException("ANW RFCOMM 连接超时")
        verifySocketInfo(index, normalized, remoteChannel)
        client.incomingAccepted(normalized)
    }

    internal fun readSocketStatus(index: Int): Int = readSocketStatus(PROFILE_SOCKET, index)

    private fun readSocketStatus(profile: Int, index: Int): Int {
        val reply = transact(TRANSACTION_GET_CONNECT_STATUS) {
            writeInt(profile)
            writeInt(index)
        }
        return try { reply.readInt() } finally { reply.recycle() }
    }

    private fun verifySocketInfo(index: Int, address: String, channel: Int) {
        val reply = transact(TRANSACTION_GET_SOCKET_INFO) {
            writeInt(index)
            writeInt(1)
        }
        try {
            val rc = reply.readInt()
            val valid = reply.readInt() == 1
            val present = reply.readInt() != 0
            val remote = reply.readString()
            reply.createByteArray()
            val actualChannel = reply.readInt()
            val state = reply.readInt()
            val actual = AnwPeer.normalize(remote)
            if (rc != SUCCESS || !valid || !present || !address.equals(actual, true) ||
                actualChannel != channel || state != 1
            ) throw IOException("ANW SocketInfo 对端或通道不匹配")
        } finally {
            reply.recycle()
        }
    }

    internal fun writeClient(index: Int, bytes: ByteArray): Int = write(index, bytes)

    internal fun closeClient(index: Int) {
        if (endpoints.remove(index) == null) return
        runCatching { transactUnit(TRANSACTION_SOCKET_DISCONNECT) { writeInt(index) } }
        waitForSlot(index)
    }

    /** Creates a one-connection listener backed by ANW profile 17. */
    fun server(
        serviceName: String,
        uuid: UUID,
        events: RfcommEvents,
        mtu: Long = DEFAULT_MTU,
    ): AnwRfcommServer = AnwRfcommServer(this, serviceName, uuid, events, mtu)

    internal fun open(server: AnwRfcommServer, serviceName: String, uuid: UUID, mtu: Long): ListenResult {
        ensureReady()
        channelsWereListening = true
        val uuidBytes = uuidToAnwBytes(uuid)
        val indexAndChannel = run {
            var chosen: Pair<Int, Int>? = null
            for (channel in 30 downTo 1) {
                if (channel in channels) continue
                val result = socketListen(uuidBytes, channel, mtu)
                if (result.code == CHANNEL_BUSY) continue
                if (result.code != SUCCESS || result.index !in 0..SOCKET_MAX_INDEX) {
                    throw IOException("ANW SocketListen failed (${result.code})")
                }
                channels += channel
                endpoints[result.index] = server
                chosen = result.index to channel
                break
            }
            chosen ?: throw IOException("ANW 没有可用的 RFCOMM 通道")
        }

        val index = indexAndChannel.first
        try {
            val info = transact(228) { writeInt(index); writeInt(1) }
            try {
                check(info.readInt() == SUCCESS && info.readInt() == 1 && info.readInt() == 1)
                info.readString()
                info.createByteArray()
                check(info.readInt() == indexAndChannel.second) { "ANW channel mismatch" }
            } finally { info.recycle() }
            val handles = publishServiceRecords(serviceName, uuid, indexAndChannel.second)
            sdpHandles[index] = handles
            return ListenResult(index, indexAndChannel.second)
        } catch (e: Throwable) {
            closeConnection(index, indexAndChannel.second)
            throw e
        }
    }

    internal fun removeListener(index: Int, channel: Int, keepConnection: Boolean) {
        if (index !in endpoints) return
        val handles = sdpHandles.remove(index).orEmpty()
        handles.forEach { handle ->
            try {
                transactUnit(TRANSACTION_REMOVE_SDP) { writeLong(handle) }
            } catch (_: Throwable) {
                // Cleanup is best effort. SocketDisconnect below releases the
                // channel even when a stale SDP handle cannot be removed.
            }
        }
        if (!keepConnection) {
            try { transactUnit(TRANSACTION_SOCKET_DISCONNECT) { writeInt(index) } } catch (_: Throwable) { }
            unregisterEndpoint(index, channel)
            waitForSlot(index)
        }
    }

    internal fun closeConnection(index: Int, channel: Int) {
        removeListener(index, channel, keepConnection = false)
    }

    private val closing = java.util.concurrent.atomic.AtomicBoolean()
    override fun close() {
        if (!closing.compareAndSet(false, true)) return
        // A profile query has no global SocketDeinit to serialize with a new dial.
        val closingSocket = !profileOnly
        if (closingSocket) cleaning.incrementAndGet()
        enqueue {
            try {
                endpoints.toMap().forEach { (_, endpoint) -> endpoint.hostClose() }
                if (callbackRegistered) runCatching { transactUnit(TRANSACTION_UNREGISTER_CALLBACK) { writeStrongBinder(callback) } }
                if (receiverRegistered) runCatching { appContext.unregisterReceiver(receiver) }
                if (initialized && !lost) {
                    // 233 reports global initialization, not the status of a particular slot.
                    if (channelsWereListening) SystemClock.sleep(650)
                    runCatching { transactUnit(TRANSACTION_SOCKET_DEINIT) }
                }
            } finally {
                if (bound) runCatching { appContext.unbindService(serviceConnection) }
                binder = null
                if (closingSocket) cleaning.decrementAndGet()
            }
        }
        io.shutdown()
        if (!io.awaitTermination(3, TimeUnit.SECONDS)) Log.w(TAG, "ANW cleanup still pending")
    }

    private fun readInt(code: Int): Int {
        val reply = transact(code)
        return try { reply.readInt() } finally { reply.recycle() }
    }

    @Suppress("UnspecifiedRegisterReceiverFlag")
    private fun ensureReady() {
        check(!profileOnly) { "Profile binding cannot initialize shared Socket" }
        if (initialized) return
        if (cleaning.get() != 0) throw IOException("原厂蓝牙正在释放上次连接")
        for (index in pendingSlots.keys) {
            if (readSocketStatus(index) != 0) throw IOException("上次 RFCOMM 通道尚未释放")
            pendingSlots.remove(index)
        }
        if (readInt(233) != 0) throw IOException("原厂蓝牙 Socket 正在使用")
        val rc = readInt(TRANSACTION_SOCKET_INIT)
        initialized = true
        if (rc != SUCCESS) throw IOException("ANW SocketInit failed ($rc)")
        transactUnit(TRANSACTION_REGISTER_CALLBACK) { writeStrongBinder(callback) }
        callbackRegistered = true
        appContext.registerReceiver(receiver, IntentFilter(CONNECT_REQUEST_ACTION).apply { addAction(CONNECT_STATUS_ACTION) })
        receiverRegistered = true
    }

    private fun socketListen(uuid: ByteArray, channel: Int, mtu: Long): SocketListenResult {
        val reply = transact(TRANSACTION_SOCKET_LISTEN) {
            writeInt(PROFILE_RFCOMM)
            writeByteArray(uuid)
            writeInt(channel)
            writeLong(mtu)
            writeLong(0L)
            writeInt(1)
        }
        return try {
            val code = reply.readInt()
            val outIndex = reply.createIntArray()?.firstOrNull() ?: -1
            SocketListenResult(code, outIndex)
        } finally {
            reply.recycle()
        }
    }

    private fun publishServiceRecords(name: String, uuid: UUID, channel: Int): List<Long> {
        val records = ArrayList<ByteArray>(2)
        shortUuidBytes(uuid)?.let { records += it }
        records += uuidToAnwBytes(uuid)
        val handles = ArrayList<Long>(records.size)
        try {
            records.forEach { raw ->
                val handle = transactLong(TRANSACTION_CREATE_SDP) {
                    writeInt(SDP_TYPE_SPP)
                    writeString(name)
                    writeByteArray(raw)
                    writeInt(channel)
                    writeInt(0)
                    writeInt(SDP_VERSION)
                    writeLong(0L)
                }
                if (handle <= 0L || handle == 0xffffffffL) throw IOException("ANW SDP 注册失败")
                handles += handle
            }
            return handles
        } catch (e: Throwable) {
            handles.forEach { handle ->
                try { transactUnit(TRANSACTION_REMOVE_SDP) { writeLong(handle) } } catch (_: Throwable) { }
            }
            throw e
        }
    }

    private fun unregisterEndpoint(index: Int, channel: Int) {
        endpoints.remove(index)
        channels.remove(channel)
        sdpHandles.remove(index)
    }

    private fun transact(code: Int, write: (Parcel.() -> Unit)? = null): Parcel {
        val service = binder ?: throw IOException("ANW disconnected")
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(SERVICE_DESCRIPTOR)
            write?.invoke(data)
            if (!service.transact(code, data, reply, 0)) throw IOException("ANW Binder transaction $code 不支持")
            reply.readException()
            return reply
        } catch (e: Throwable) {
            reply.recycle()
            throw e
        } finally {
            data.recycle()
        }
    }

    private fun transactLong(code: Int, write: (Parcel.() -> Unit)? = null): Long {
        val reply = transact(code, write)
        return try { reply.readLong() } finally { reply.recycle() }
    }

    private fun transactString(code: Int): String? {
        val reply = transact(code)
        return try { reply.readString() } finally { reply.recycle() }
    }

    private fun transactUnit(code: Int, write: (Parcel.() -> Unit)? = null) {
        transact(code, write).recycle()
    }

    private fun waitForSlot(index: Int) {
        pendingSlots[index] = true
        val deadline = SystemClock.elapsedRealtime() + SOCKET_CLOSE_WAIT_MS
        while (!serviceLost && SystemClock.elapsedRealtime() < deadline) {
            if (runCatching { readSocketStatus(index) }.getOrNull() == 0) {
                pendingSlots.remove(index)
                return
            }
            SystemClock.sleep(SOCKET_CLOSE_POLL_MS)
        }
        Log.w(TAG, "RFCOMM release unconfirmed, recheck before next SocketInit")
    }

    private fun waitForConnected(index: Int, client: AnwRfcommClient): Boolean {
        val deadline = SystemClock.elapsedRealtime() + SOCKET_CONNECT_WAIT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            if (client.cancelled) return false
            if (readSocketStatus(index) == 1) return true
            SystemClock.sleep(SOCKET_CONNECT_POLL_MS)
        }
        return false
    }

    internal fun write(index: Int, bytes: ByteArray): Int {
        val reply = transact(TRANSACTION_SOCKET_WRITE) {
            writeInt(index)
            writeByteArray(bytes)
            writeInt(bytes.size)
            writeInt(1)
        }
        return try {
            val code = reply.readInt()
            val written = reply.createIntArray()?.firstOrNull() ?: 0
            if (code != SUCCESS) throw IOException("SocketWrite rc=$code")
            Log.i(TAG, "tx index=$index written=$written requested=${bytes.size}")
            written
        } finally {
            reply.recycle()
        }
    }

    internal data class ListenResult(val index: Int, val channel: Int)
    private data class SocketListenResult(val code: Int, val index: Int)

    companion object {
        private const val TAG = "OpenHC-AnwBluetooth"
        // Shared by consecutive bindings. A timed-out cleanup may outlive its controller attempt.
        private val pendingSlots = java.util.concurrent.ConcurrentHashMap<Int, Boolean>()
        private val cleaning = java.util.concurrent.atomic.AtomicInteger()
        private const val SERVICE_PACKAGE = "com.anwsdk.service"
        private const val SERVICE_CLASS = "com.anwsdk.service.AnwSdkService"
        private const val SERVICE_ACTION = "$SERVICE_PACKAGE.AnwPhoneLink"
        private const val SERVICE_DESCRIPTOR = "$SERVICE_PACKAGE.IAnwPhoneLink"
        private const val CALLBACK_DESCRIPTOR = "$SERVICE_PACKAGE.IAnwSocketDataCallBack"
        private const val CONNECT_REQUEST_ACTION = "android.bluetooth.anw.action.CONNECT_REQUEST"
        private const val CONNECT_STATUS_ACTION = "android.bluetooth.anw.action.CONNECT_STATUS"
        private const val CALLBACK_TRANSACTION = 1
        private const val INTERFACE_TRANSACTION = 0x5f4e5446
        private const val TRANSACTION_READ_LOCAL_ADDRESS = 7
        private const val TRANSACTION_SOCKET_DEINIT = 224
        private const val TRANSACTION_SOCKET_DISCONNECT = 226
        private const val TRANSACTION_GET_SOCKET_INFO = 228
        private const val TRANSACTION_SOCKET_WRITE = 227
        private const val TRANSACTION_SOCKET_LISTEN = 223
        private const val TRANSACTION_SOCKET_CONNECT = 225
        private const val TRANSACTION_SOCKET_INIT = 222
        private const val TRANSACTION_GET_CONNECT_STATUS = 23
        private const val TRANSACTION_GET_CALL_STATUS = 42
        private const val TRANSACTION_CREATE_SDP = 229
        private const val TRANSACTION_REMOVE_SDP = 230
        private const val TRANSACTION_REGISTER_CALLBACK = 231
        private const val TRANSACTION_UNREGISTER_CALLBACK = 232
        private const val PROFILE_SOCKET = 17
        private const val PROFILE_SCO = 8
        private const val PROFILE_RFCOMM = 1
        private const val SDP_TYPE_SPP = 0
        private const val SDP_VERSION = 0x0100
        private const val SOCKET_MAX_INDEX = 29
        private const val SUCCESS = 1
        private const val CHANNEL_BUSY = 2010
        private const val BIND_TIMEOUT_MS = 5_000L
        private const val DEFAULT_MTU = 990L
        private const val SOCKET_CLOSE_WAIT_MS = 3_000L
        private const val SOCKET_CLOSE_POLL_MS = 80L
        private const val SOCKET_CONNECT_WAIT_MS = 10_000L
        private const val SOCKET_CONNECT_POLL_MS = 100L
        private const val MAX_PENDING_BYTES = 65_536

        /** ANW's SocketInfo uses RFCOMM profile 17 and a 30-slot index table. */
        internal fun uuidToAnwBytes(uuid: UUID): ByteArray {
            val msb = uuid.mostSignificantBits
            val lsb = uuid.leastSignificantBits
            val full = ByteArray(16)
            for (i in 0 until 8) full[i] = (msb ushr (56 - i * 8)).toByte()
            for (i in 0 until 8) full[8 + i] = (lsb ushr (56 - i * 8)).toByte()
            return byteArrayOf(
                full[3], full[2], full[1], full[0],
                full[5], full[4], full[7], full[6],
                full[8], full[9], full[10], full[11], full[12], full[13], full[14], full[15],
            )
        }

        private fun shortUuidBytes(uuid: UUID): ByteArray? {
            val text = uuid.toString().lowercase()
            val match = Regex("^0000([0-9a-f]{4})-0000-1000-8000-00805f9b34fb$").find(text) ?: return null
            val value = match.groupValues[1].toInt(16)
            return byteArrayOf((value and 0xff).toByte(), ((value ushr 8) and 0xff).toByte())
        }
    }
}

internal interface AnwSocketEndpoint {
    fun incomingAccepted(address: String)
    fun incomingData(bytes: ByteArray)
    fun incomingClosed()
    fun hostClose()
}

/** One ANW profile-17 RFCOMM listener. */
class AnwRfcommServer internal constructor(
    private val host: AnwBluetooth,
    private val serviceName: String,
    private val uuid: UUID,
    private val events: RfcommEvents,
    private val mtu: Long,
) : RfcommEndpoint, AnwSocketEndpoint {

    private var index = -1
    internal var channel = 0
        private set
    private var accepted = false
    private var ended = false
    private val pending = ArrayList<ByteArray>()
    private var pendingSize = 0

    override fun start() = host.enqueue {
        try {
            val listener = host.open(this, serviceName, uuid, mtu)
            index = listener.index
            channel = listener.channel
            events.onListening(channel)
        } catch (e: Exception) {
            ended = true
            events.onListenFailed("ANW: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    override fun write(bytes: ByteArray) = host.enqueue {
        if (ended || !accepted) return@enqueue
        try {
            var offset = 0
            while (offset < bytes.size) {
                val chunk = bytes.copyOfRange(offset, minOf(bytes.size, offset + mtu.toInt()))
                val written = host.write(index, chunk)
                if (written !in 1..chunk.size) throw IOException("ANW write stalled")
                offset += written
            }
        } catch (e: Exception) {
            ended = true
            events.onConnectionError("ANW: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    override fun closeListener() = host.enqueue {
        if (index >= 0) host.removeListener(index, channel, keepConnection = accepted)
        if (!accepted) ended = true
    }

    override fun closeConnection() = host.enqueue {
        ended = true
        pending.clear()
        if (index >= 0) host.closeConnection(index, channel)
    }

    override fun incomingAccepted(address: String) {
        if (ended || accepted) return
        accepted = true
        events.onAccepted(address)
        pending.forEach { events.onData(it) }
        pending.clear()
    }

    override fun incomingData(bytes: ByteArray) {
        if (ended) return
        Log.i("OpenHC-AnwBluetooth", "rx index=$index length=${bytes.size}")
        // Binder can deliver the first packet before the main looper delivers CONNECT_STATUS.
        if (accepted) events.onData(bytes)
        else if (pendingSize + bytes.size <= 65536) {
            pending.add(bytes)
            pendingSize += bytes.size
        } else {
            ended = true
            events.onListenFailed("ANW connection status missing")
        }
    }

    override fun incomingClosed() {
        if (ended) return
        ended = true
        if (accepted) events.onClosed() else events.onListenFailed("ANW disconnected")
    }

    override fun hostClose() {
        ended = true
        if (index >= 0) host.closeConnection(index, channel)
    }
}

/** One outbound ANW profile-17 RFCOMM client. */
class AnwRfcommClient internal constructor(
    private val host: AnwBluetooth,
    private val remoteAddress: String,
    private val uuid: UUID,
    private val requestedChannel: Int?,
    private val events: RfcommClient.Events,
    private val mtu: Long,
) : RfcommEndpoint, AnwSocketEndpoint {

    private val trace = if (uuidToControl(uuid)) AnwHandshakeTrace() else null
    private fun uuidToControl(value: UUID) =
        AnwBluetooth.uuidToAnwBytes(value).contentEquals(AnwPeer.controlGuid())

    internal fun noteChannel(channel: Int) = events.onNote("FE35 刷新复核通过 SCN=$channel")

    internal fun traceFirst(data: ByteArray, length: Int, arrived: Long) {
        if (!ended && !cancelled && connected && io.github.gcbond.openhc.platform.compat.DiagLog.enabled) {
            trace?.first(data, length, arrived, SystemClock.elapsedRealtime())?.let { events.onNote(it) }
        }
    }

    private var index = -1
    private var channel = 0
    @Volatile internal var cancelled = false
        private set
    private var started = false
    private var connected = false
    private var ended = false
    override fun start() = host.enqueue {
        synchronized(this) {
            if (started) throw IllegalStateException("start 只能调用一次")
            started = true
        }
        try {
            host.connect(this, remoteAddress, uuid, requestedChannel, mtu)
        } catch (e: Exception) {
            ended = true
            if (index >= 0) host.closeClient(index)
            events.onConnectFailed("ANW：${e.message ?: e.javaClass.simpleName}")
        }
    }

    override fun write(bytes: ByteArray) = host.enqueue {
        if (!ended && !cancelled && connected && bytes.isNotEmpty()) writeNow(bytes)
    }

    override fun closeListener() = Unit

    override fun closeConnection() {
        cancelled = true
        host.enqueue { if (!ended) hostClose() }
    }

    internal fun install(socketIndex: Int, remoteChannel: Int) {
        index = socketIndex
        channel = remoteChannel
    }

    override fun incomingAccepted(address: String) {
        if (ended || cancelled || connected) return
        val actual = AnwPeer.normalize(address)
        val expected = AnwPeer.normalize(remoteAddress)
        if (actual != null && expected != null && !actual.equals(expected, true)) {
            ended = true
            host.closeClient(index)
            events.onConnectFailed("ANW 对端手机已切换")
            return
        }
        connected = true
        events.onConnected()
    }

    override fun incomingData(bytes: ByteArray) {
        if (!ended && !cancelled && connected) events.onData(bytes)
    }

    override fun incomingClosed() {
        if (ended) return
        ended = true
        when {
            !connected -> events.onConnectFailed("ANW RFCOMM 在连接完成前断开")
            host.serviceLost -> events.onConnectionError("ANW Binder 已断开")
            else -> events.onClosed()
        }
    }

    override fun hostClose() {
        ended = true
        if (index >= 0) host.closeClient(index)
    }

    private fun writeNow(bytes: ByteArray) {
        try {
            var offset = 0
            while (offset < bytes.size) {
                val chunk = bytes.copyOfRange(offset, minOf(bytes.size, offset + mtu.toInt()))
                trace?.beforeWrite(SystemClock.elapsedRealtime())
                val written = host.writeClient(index, chunk)
                if (written !in 1..chunk.size) throw IOException("ANW write stalled")
                offset += written
            }
        } catch (e: Exception) {
            ended = true
            events.onConnectionError("ANW：${e.message ?: e.javaClass.simpleName}")
        }
    }


}
