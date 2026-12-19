package io.github.gcbond.openhc.platform.bluetooth

import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse

class AnwFirmwareDigestTest {
    @Test fun matchesWholeFileAcrossBufferBoundaryAndDetectsTailChange() {
        for (size in listOf(0, 1, 32767, 32768, 32769, 98309)) {
            val data = ByteArray(size) { it.toByte() }
            val expected = MessageDigest.getInstance("SHA-256").digest(data)
            assertContentEquals(expected, anwFirmwareDigest(data.inputStream()))
            if (size > 0) {
                data[size - 1] = (data.last() + 1).toByte()
                assertFalse(expected.contentEquals(anwFirmwareDigest(data.inputStream())))
            }
        }
    }
}
