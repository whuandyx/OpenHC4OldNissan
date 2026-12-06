package io.github.gcbond.openhc.platform.usb

/** 原始 USB 描述符；保留真实备用设置号，独立于 Android UsbManager。 */
internal data class RootUsbDescriptors(
    val vendor: Int, val product: Int, val deviceClass: Int, val subclass: Int, val protocol: Int,
    val interfaces: List<Interface>,
) {
    data class Endpoint(val address: Int, val attributes: Int, val packetSize: Int, val interval: Int)
    data class Interface(val id: Int, val alternate: Int, val clazz: Int, val subclass: Int,
        val protocol: Int, val endpoints: List<Endpoint>)

    fun description() = UsbDeviceDescription(vendor, product, deviceClass, interfaces.mapIndexed { index, iface ->
        UsbInterfaceDescription(index, iface.id, iface.alternate, iface.clazz, iface.subclass, iface.protocol,
            iface.endpoints.mapIndexed { i, ep -> UsbEndpointDescription(i, ep.address, ep.attributes and 3, ep.packetSize) })
    })

    companion object {
        fun parse(raw: ByteArray, configuration: Int): RootUsbDescriptors {
            fun u8(i: Int) = raw[i].toInt() and 255
            fun u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
            require(raw.size in 18..65536 && u8(0) == 18 && u8(1) == 1) { "设备描述符非法" }
            val result = mutableListOf<Interface>()
            var configEnd = 0
            var selected = false
            var found = false
            var expectedEndpoints = 0
            var current: Interface? = null
            var endpoints = mutableListOf<Endpoint>()
            fun finishInterface() {
                current?.let {
                    require(endpoints.size == expectedEndpoints) { "端点数量与描述符不符" }
                    result += it.copy(endpoints = endpoints.toList())
                }
                current = null
                endpoints = mutableListOf()
            }
            var offset = 0
            while (offset < raw.size) {
                require(offset + 2 <= raw.size) { "描述符截断" }
                val size = u8(offset)
                val type = u8(offset + 1)
                require(size >= 2 && size <= raw.size - offset) { "描述符长度非法" }
                if (selected) require(offset + size <= configEnd) { "配置描述符越界" }
                when (type) {
                    2 -> {
                        finishInterface()
                        require(size >= 9 && u16(offset + 2) >= size && u16(offset + 2) <= raw.size - offset)
                        selected = u8(offset + 5) == configuration
                        if (selected) {
                            require(!found) { "配置编号重复" }
                            found = true
                        }
                        configEnd = offset + u16(offset + 2)
                    }
                    4 -> if (selected) {
                        finishInterface()
                        require(size >= 9)
                        expectedEndpoints = u8(offset + 4)
                        current = Interface(u8(offset + 2), u8(offset + 3), u8(offset + 5), u8(offset + 6), u8(offset + 7), emptyList())
                    }
                    5 -> if (selected) {
                        require(size >= 7 && current != null) { "端点没有所属接口" }
                        endpoints += Endpoint(u8(offset + 2), u8(offset + 3), u16(offset + 4), u8(offset + 6))
                    }
                }
                offset += size
                if (selected && offset == configEnd) {
                    finishInterface()
                    selected = false
                }
            }
            finishInterface()
            require(found && result.isNotEmpty()) { "未找到当前 USB 配置" }
            require(result.map { it.id to it.alternate }.distinct().size == result.size) { "接口备用设置重复" }
            return RootUsbDescriptors(u16(8), u16(10), u8(4), u8(5), u8(6), result)
        }
    }
}
