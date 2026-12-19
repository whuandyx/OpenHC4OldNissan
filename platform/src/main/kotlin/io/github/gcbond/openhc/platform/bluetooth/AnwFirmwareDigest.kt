package io.github.gcbond.openhc.platform.bluetooth

import java.io.InputStream
import java.security.MessageDigest

/** 每次绑定前仍校验完整 APK，避免在 API 19 上分配整包大小的数组。 */
internal fun anwFirmwareDigest(input: InputStream): ByteArray {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(32 * 1024)
    while (true) {
        val n = input.read(buffer)
        if (n < 0) return digest.digest()
        if (n > 0) digest.update(buffer, 0, n)
    }
}
