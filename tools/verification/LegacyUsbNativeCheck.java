package io.github.gcbond.openhc.platform.usb;

import android.os.ParcelFileDescriptor;
import java.io.File;
import java.lang.reflect.Method;

/** 实车加载新JNI，只对/dev/null执行请求，确认ABI/符号/errno；不操作任何USB硬件。 */
public final class LegacyUsbNativeCheck {
    public static void main(String[] args) {
        try {
            if(android.os.Process.myUid()==0) {
                Method gid=android.os.Process.class.getDeclaredMethod("setGid",int.class);gid.setAccessible(true);gid.invoke(null,10043);
                Method uid=android.os.Process.class.getDeclaredMethod("setUid",int.class);uid.setAccessible(true);uid.invoke(null,10043);
            }
            if(android.os.Process.myUid()!=10043)throw new AssertionError("Expected OpenHC UID");
            System.load(args[0]);
            check(LegacyUsbNative.setInterface(-1,1,1),-9,"invalid fd");
            check(LegacyUsbNative.clearHalt(-1,0x83),-9,"invalid halt fd");
            ParcelFileDescriptor fd=ParcelFileDescriptor.open(new File("/dev/null"),ParcelFileDescriptor.MODE_READ_WRITE);
            try {
                check(LegacyUsbNative.setInterface(fd.getFd(),1,1),-25,"SET_INTERFACE ENOTTY");
                check(LegacyUsbNative.clearHalt(fd.getFd(),0x83),-25,"CLEAR_HALT ENOTTY");
                check(LegacyUsbNative.setInterface(fd.getFd(),256,0),-22,"invalid interface");
                check(LegacyUsbNative.clearHalt(fd.getFd(),0x80),-22,"invalid endpoint");
            } finally {fd.close();}
            System.out.println("PASS LEGACY_USB_JNI uid=10043 checks=6 SET_INTERFACE_ENOTTY=25 CLEAR_HALT_ENOTTY=25");
            System.exit(0);
        } catch(Throwable e) {e.printStackTrace();System.exit(1);}
    }
    private static void check(int actual,int expected,String name) {
        if(actual!=expected)throw new AssertionError(name+" actual="+actual+" expected="+expected);
    }
}
final class LegacyUsbNative {
    static native int setInterface(int fd,int interfaceId,int alternate);
    static native int clearHalt(int fd,int endpoint);
}
