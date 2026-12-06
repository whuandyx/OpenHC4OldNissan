package io.github.gcbond.openhc.root;

import android.content.pm.ApplicationInfo;
import android.hardware.usb.UsbDevice;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import java.io.IOException;
import java.lang.reflect.Method;

/** 只向 OpenHC 授予指定华为/荣耀普通模式手机的本次 USB 访问权限。 */
public final class RootUsbPermissionGrant {
    private static Object service(String name, String type) throws Exception {
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, name);
        if (binder == null) throw new IOException("service unavailable: " + name);
        return Class.forName(type + "$Stub").getMethod("asInterface", IBinder.class).invoke(null, binder);
    }

    public static void main(String[] args) {
        try {
            if (Process.myUid() != 0 || Build.VERSION.SDK_INT < 16 || Build.VERSION.SDK_INT > 20)
                throw new IOException("requires root on API16..20");
            Object usb = service("usb", "android.hardware.usb.IUsbManager");
            Class<?> api = Class.forName("android.hardware.usb.IUsbManager");
            Method grant = api.getMethod("grantDevicePermission", UsbDevice.class, int.class);
            Object pm = service("package", "android.content.pm.IPackageManager");
            ApplicationInfo app = (ApplicationInfo) Class.forName("android.content.pm.IPackageManager")
                    .getMethod("getApplicationInfo", String.class, int.class, int.class)
                    .invoke(pm, "io.github.gcbond.openhc", 0, 0);
            if (app == null || app.uid < 10000) throw new IOException("OpenHC not installed");
            if (args.length == 1 && "--probe".equals(args[0])) {
                System.out.println("ROOT_USB_PERMISSION PROBE_OK uid=" + app.uid + " grantMethod=true");
            } else {
                if (args.length != 4) throw new IOException("invalid arguments");
                String node = args[0];
                int uid = Integer.parseInt(args[1]);
                int vid = Integer.parseInt(args[2]);
                int pid = Integer.parseInt(args[3]);
                if (!node.matches("/dev/bus/usb/[0-9]{3}/[0-9]{3}") || uid != app.uid ||
                        !(vid == 0x12d1 || vid == 0x339b) || !(pid >= 0x107d && pid <= 0x107f))
                    throw new IOException("arguments outside allowed scope");
                Bundle devices = new Bundle();
                api.getMethod("getDeviceList", Bundle.class).invoke(usb, devices);
                UsbDevice device = (UsbDevice) devices.getParcelable(node);
                if (device == null || !node.equals(device.getDeviceName()) ||
                        device.getVendorId() != vid || device.getProductId() != pid)
                    throw new IOException("phone absent or identity changed");
                grant.invoke(usb, device, uid);
                System.out.println("ROOT_USB_PERMISSION GRANTED uid=" + uid);
            }
            System.exit(0);
        } catch (Exception | LinkageError e) {
            System.err.println("ROOT_USB_PERMISSION FAILED " + e.getClass().getSimpleName() + ": " + e.getMessage());
            System.exit(1);
        }
    }
}
