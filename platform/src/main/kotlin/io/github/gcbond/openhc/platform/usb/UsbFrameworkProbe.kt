package io.github.gcbond.openhc.platform.usb

import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipFile

/** 只读取实际系统的 USB 过滤方法字节码，不加载或执行系统类，不修改固件。 */
internal object UsbFrameworkProbe {
    fun collect(): List<String> {
        val result = mutableListOf<String>()
        for (path in listOf("/system/framework/services.jar", "/system/framework/services.odex")) {
            val file = File(path)
            if (!file.exists()) continue
            try {
                require(file.length() in 1..MAX_BYTES.toLong()) { "文件大小超出读取上限" }
                val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                result += "$path size=${file.length()} sha256=${hex(hash)}"
                val data = if (path.endsWith(".jar")) {
                    ZipFile(file).use { zip ->
                        val entry = zip.getEntry("classes.dex") ?: return@use null
                        require(entry.size in 1..MAX_BYTES.toLong()) { "DEX 大小超出读取上限" }
                        zip.getInputStream(entry).use { it.readBytes() }
                    }
                } else file.readBytes()
                if (data == null) {
                    result += "$path 不含 classes.dex，继续检查 odex"
                    continue
                }
                val code = methodCode(data)
                result += if (code == null) "$path 未找到目标过滤方法"
                else "$path UsbHostManager.isBlackListed(III)Z 指令=${hex(code)}"
            } catch (e: Exception) {
                result += "$path 核验失败：${e.javaClass.simpleName} ${e.message}"
            }
        }
        return result.ifEmpty { listOf("无法找到 services.jar/odex，当前 ROM 过滤规则尚未核实") }
    }

    /** 支持 Android 4 使用的 DEX/ODEX；只定位一个方法，限制表与指令范围。 */
    fun methodCode(container: ByteArray): ByteArray? {
        val data = if (container.size >= 16 && String(container, 0, 4, Charsets.US_ASCII) == "dey\n") {
            val raw = Dex(container)
            val offset = raw.u32(8)
            val size = raw.u32(12)
            require(offset >= 16 && size > 0 && offset <= container.size - size) { "ODEX 范围非法" }
            container.copyOfRange(offset, offset + size)
        } else container
        require(data.size >= 112 && String(data, 0, 4, Charsets.US_ASCII) == "dex\n") { "不是 DEX/ODEX" }
        val dex = Dex(data)
        val strings = dex.u32(0x3c)
        val types = dex.u32(0x44)
        val protos = dex.u32(0x4c)
        val methods = dex.u32(0x5c)
        val classes = dex.u32(0x64)
        fun string(index: Int): String {
            require(index in 0 until dex.u32(0x38))
            val cursor = dex.cursor(dex.u32(strings + index * 4))
            cursor.uleb()
            val start = cursor.position
            while (cursor.position < data.size && data[cursor.position] != 0.toByte() && cursor.position - start < 1024) cursor.position++
            require(cursor.position < data.size && data[cursor.position] == 0.toByte())
            return String(data, start, cursor.position - start, Charsets.UTF_8)
        }
        fun type(index: Int): String {
            require(index in 0 until dex.u32(0x40))
            return string(dex.u32(types + index * 4))
        }
        val classCount = dex.u32(0x60)
        require(classCount <= data.size / 32)
        for (c in 0 until classCount) {
            val entry = classes + c * 32
            if (type(dex.u32(entry)) != "Lcom/android/server/usb/UsbHostManager;") continue
            val classData = dex.u32(entry + 24)
            if (classData == 0) return null
            val cursor = dex.cursor(classData)
            val staticFields = cursor.uleb()
            val instanceFields = cursor.uleb()
            val directMethods = cursor.uleb()
            val virtualMethods = cursor.uleb()
            require(listOf(staticFields, instanceFields, directMethods, virtualMethods).all { it <= data.size / 2 })
            repeat(staticFields + instanceFields) { cursor.uleb(); cursor.uleb() }
            for (count in listOf(directMethods, virtualMethods)) {
                var methodIndex = 0
                repeat(count) {
                    methodIndex += cursor.uleb()
                    cursor.uleb() // access flags
                    val codeOffset = cursor.uleb()
                    require(methodIndex in 0 until dex.u32(0x58))
                    val method = methods + methodIndex * 8
                    if (codeOffset != 0 && string(dex.u32(method + 4)) == "isBlackListed") {
                        val proto = protos + dex.u16(method + 2) * 12
                        val parameters = dex.u32(proto + 8)
                        if (type(dex.u32(proto + 4)) == "Z" && parameters != 0 &&
                            dex.u32(parameters) == 3 && (0..2).all { type(dex.u16(parameters + 4 + it * 2)) == "I" }) {
                            val units = dex.u32(codeOffset + 12)
                            require(units in 1..4096 && codeOffset + 16 <= data.size - units * 2)
                            return data.copyOfRange(codeOffset + 16, codeOffset + 16 + units * 2)
                        }
                    }
                }
            }
        }
        return null
    }

    private class Dex(val bytes: ByteArray) {
        fun u16(offset: Int): Int {
            require(offset >= 0 && offset <= bytes.size - 2)
            return (bytes[offset].toInt() and 255) or ((bytes[offset + 1].toInt() and 255) shl 8)
        }
        fun u32(offset: Int): Int {
            val value = u16(offset) or (u16(offset + 2) shl 16)
            require(value >= 0) { "DEX 偏移/计数过大" }
            return value
        }
        fun cursor(offset: Int) = Cursor(offset)
        inner class Cursor(var position: Int) {
            fun uleb(): Int {
                var value = 0
                for (shift in 0..28 step 7) {
                    require(position in bytes.indices)
                    val b = bytes[position++].toInt() and 255
                    if (shift == 28) require(b <= 7)
                    value = value or ((b and 127) shl shift)
                    if (b and 128 == 0) return value
                }
                error("非法 ULEB128")
            }
        }
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 255) }
    private const val MAX_BYTES = 32 * 1024 * 1024
}
