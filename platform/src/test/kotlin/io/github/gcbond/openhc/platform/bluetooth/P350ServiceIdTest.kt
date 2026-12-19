package io.github.gcbond.openhc.platform.bluetooth

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals

class P350ServiceIdTest {
    @Test
    fun controlUuidMatchesTheRecordDiscoveredOverTheAir() {
        assertContentEquals(
            byteArrayOf(0x35, -2, 0, 0, 0, 0, 0, 0x10, -128, 0, 0, -128, 0x5f, -101, 0x34, -5),
            AnwBluetooth.uuidToAnwBytes(UUID.fromString("0000fe35-0000-1000-8000-00805f9b34fb")),
        )
    }

    @Test
    fun dynamicAuthenticationUuidKeepsTheLastEightBytesInWireOrder() {
        assertContentEquals(
            byteArrayOf(3, 2, 1, 0, 5, 4, 7, 6, 8, 9, 10, 11, 12, 13, 14, 15),
            AnwBluetooth.uuidToAnwBytes(UUID.fromString("00010203-0405-0607-0809-0a0b0c0d0e0f")),
        )
    }
}
