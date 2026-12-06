#include <jni.h>
#include <errno.h>
#include <sys/ioctl.h>
#include <linux/usbdevice_fs.h>

/* 必须操作 UsbDeviceConnection 持有的同一 FD，使内核同步 cur_altsetting 和端点表。 */
JNIEXPORT jint JNICALL
Java_io_github_gcbond_openhc_platform_usb_LegacyUsbNative_setInterface(
        JNIEnv *env, jobject self, jint fd, jint interface_id, jint alternate) {
    (void)env;
    (void)self;
    if (fd < 0) return -EBADF;
    if (interface_id < 0 || interface_id > 255 || alternate < 0 || alternate > 255) return -EINVAL;
    struct usbdevfs_setinterface request = { (unsigned int)interface_id, (unsigned int)alternate };
    return ioctl(fd, USBDEVFS_SETINTERFACE, &request) == 0 ? 0 : -errno;
}

JNIEXPORT jint JNICALL
Java_io_github_gcbond_openhc_platform_usb_LegacyUsbNative_clearHalt(
        JNIEnv *env, jobject self, jint fd, jint address) {
    (void)env;
    (void)self;
    if (fd < 0) return -EBADF;
    if (address < 1 || address > 255 || (address & 0x70) || !(address & 0x0f)) return -EINVAL;
    unsigned int endpoint = (unsigned int)address;
    return ioctl(fd, USBDEVFS_CLEAR_HALT, &endpoint) == 0 ? 0 : -errno;
}
