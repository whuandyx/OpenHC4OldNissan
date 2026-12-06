package io.github.gcbond.openhc.root;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;

/** 独立 DEX，由 su 启动；仅打开指定华为 NCM 设备并交出 FD，不修改节点权限或系统文件。 */
public final class RootUsbHelper {
    public static void main(String[] args) {
        try {
            System.out.println("ROOT_HELPER uid=" + Process.myUid());
            if (Process.myUid() != 0) throw new IOException("root uid required");
            if (args.length != 5) throw new IOException("invalid arguments");
            String socketName = args[0];
            String path = args[1];
            int appUid = Integer.parseInt(args[2]);
            int vid = Integer.parseInt(args[3]);
            int pid = Integer.parseInt(args[4]);
            if (!socketName.matches("openhc-root-[a-f0-9]{32}") ||
                    !path.matches("/dev/bus/usb/[0-9]{3}/[0-9]{3}") ||
                    !(vid == 0x12d1 || vid == 0x339b) || pid < 0 || pid > 65535 || appUid < 10000) {
                throw new IOException("arguments outside allowed scope");
            }
            if (!new File(path).getCanonicalPath().equals(path)) throw new IOException("unexpected node path");
            LocalSocket socket = new LocalSocket();
            try {
                socket.connect(new LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT));
                if (socket.getPeerCredentials().getUid() != appUid) throw new IOException("unexpected socket peer uid");
                ParcelFileDescriptor device = ParcelFileDescriptor.open(new File(path), ParcelFileDescriptor.MODE_READ_WRITE);
                try {
                    ParcelFileDescriptor.AutoCloseInputStream input = new ParcelFileDescriptor.AutoCloseInputStream(
                            ParcelFileDescriptor.dup(device.getFileDescriptor()));
                    byte[] raw;
                    try {
                        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                        byte[] block = new byte[1024];
                        int count;
                        while ((count = input.read(block)) > 0) {
                            if (bytes.size() + count > 65536) throw new IOException("descriptors too large");
                            bytes.write(block, 0, count);
                        }
                        raw = bytes.toByteArray();
                    } finally { input.close(); }
                    validate(raw, vid, pid);
                    System.out.println("ROOT_HELPER OPEN_OK " + path + " descriptorBytes=" + raw.length);
                    socket.setFileDescriptorsForSend(new FileDescriptor[] {device.getFileDescriptor()});
                    socket.getOutputStream().write(0x4f);
                    socket.getOutputStream().flush();
                    socket.setFileDescriptorsForSend(null);
                    java.io.DataOutputStream payload = new java.io.DataOutputStream(socket.getOutputStream());
                    payload.writeInt(raw.length);
                    payload.write(raw);
                    payload.flush();
                    System.out.println("ROOT_HELPER FD_SENT");
                } finally { device.close(); }
            } finally { socket.close(); }
        } catch (Exception | LinkageError e) {
            System.err.println("ROOT_HELPER FAILED " + e.getClass().getSimpleName() + ": " + e.getMessage());
            System.exit(1);
        }
        System.exit(0); // 独立 app_process 的句柄交接已完成，不保留运行时线程。
    }

    private static int u16(byte[] raw, int pos) {
        return (raw[pos] & 255) | ((raw[pos + 1] & 255) << 8);
    }

    private static void validate(byte[] raw, int vid, int pid) throws IOException {
        if (raw.length < 18 || (raw[0] & 255) != 18 || raw[1] != 1 || u16(raw,8) != vid || u16(raw,10) != pid) {
            throw new IOException("device identity changed or invalid descriptor");
        }
        boolean control = false, bulkData = false;
        boolean currentData = false, bulkIn = false, bulkOut = false;
        for (int pos = 0; pos < raw.length;) {
            if (pos + 2 > raw.length) throw new IOException("truncated descriptor");
            int length = raw[pos] & 255;
            if (length < 2 || pos + length > raw.length) throw new IOException("invalid descriptor length");
            if (raw[pos + 1] == 4) {
                if (length < 9) throw new IOException("short interface descriptor");
                bulkData |= currentData && bulkIn && bulkOut;
                currentData = raw[pos + 5] == 10;
                bulkIn = false;
                bulkOut = false;
                control |= raw[pos + 5] == 2 && raw[pos + 6] == 13;
            } else if (raw[pos + 1] == 5) {
                if (length < 7) throw new IOException("short endpoint descriptor");
                if (currentData && (raw[pos + 3] & 3) == 2 && u16(raw, pos + 4) > 0) {
                    bulkIn |= (raw[pos + 2] & 0x80) != 0;
                    bulkOut |= (raw[pos + 2] & 0x80) == 0;
                }
            }
            pos += length;
        }
        bulkData |= currentData && bulkIn && bulkOut;
        if (!control || !bulkData) throw new IOException("not a Huawei/Honor NCM device");
    }
}
