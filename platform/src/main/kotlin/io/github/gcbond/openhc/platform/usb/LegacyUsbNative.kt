package io.github.gcbond.openhc.platform.usb

/** Android 4 缺少公开 SET_INTERFACE API，用 USBFS 同步设备与主机的备用设置。 */
internal object LegacyUsbNative {
    val loadError: String? = try {
        System.loadLibrary("openhc_usb_legacy")
        null
    } catch (e: LinkageError) {
        "${e.javaClass.simpleName}: ${e.message}"
    } catch (e: SecurityException) {
        "${e.javaClass.simpleName}: ${e.message}"
    }

    /** 0 成功；失败返回 -errno。 */
    external fun setInterface(fd: Int, interfaceId: Int, alternate: Int): Int
    external fun clearHalt(fd: Int, endpoint: Int): Int
}
