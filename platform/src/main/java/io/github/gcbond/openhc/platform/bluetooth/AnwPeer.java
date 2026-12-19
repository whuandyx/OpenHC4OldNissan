package io.github.gcbond.openhc.platform.bluetooth;

import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import java.io.IOException;
import java.util.Locale;

/** P350 only. Caller verifies the firmware and binds ANW off the UI thread. */
public final class AnwPeer {
    private static final String TOKEN = "com.anwsdk.service.IAnwPhoneLink";
    private AnwPeer() {}

    public static String normalize(String raw) {
        if (raw == null) return null;
        String value = raw.trim().toUpperCase(Locale.US);
        if (!value.matches("[0-9A-F]{12}|[0-9A-F]{2}([:-])[0-9A-F]{2}(?:\\1[0-9A-F]{2}){4}")) return null;
        String digits = value.replace(":", "").replace("-", "");
        if (digits.matches("0{12}|F{12}|020000000000")) return null;
        return digits.replaceAll("(..)(?!$)", "$1:");
    }

    public static String select(int state, String remote, String local) {
        String phone = normalize(remote), car = normalize(local);
        return state == 1 && car != null && phone != null && !phone.equals(car) ? phone : null;
    }

    /** Profile 0 is the current hands-free phone. Never substitute a paired device. */
    public static String currentPhone(IBinder service, String local) throws RemoteException, IOException {
        Phone phone = currentPhoneInfo(service, local);
        return phone == null ? null : phone.address;
    }

    public static final class Phone {
        public final String address;
        public final String name;
        private Phone(String address, String name) { this.address = address; this.name = name; }
    }

    public static Phone currentPhoneInfo(IBinder service, String local) throws RemoteException, IOException {
        Parcel in = Parcel.obtain(), out = Parcel.obtain();
        try {
            in.writeInterfaceToken(TOKEN);
            in.writeInt(0);
            in.writeInt(1); // address[1]
            in.writeInt(1); // name[1]
            in.writeInt(0);
            if (!service.transact(24, in, out, 0)) throw new IOException("ANW device info unsupported");
            out.readException();
            int state = out.readInt();
            String[] addresses = new String[1];
            out.readStringArray(addresses);
            String[] names = new String[1];
            out.readStringArray(names);
            if (state == 0) return null;
            String peer = select(state, addresses[0], local);
            if (peer == null) throw new IOException("ANW HFP peer unavailable");
            return new Phone(peer, names[0]);
        } finally {
            out.recycle();
            in.recycle();
        }
    }

    // P350 BT_Service encodes the first three GUID fields little-endian.
    public static byte[] controlGuid() {
        return new byte[] {0x35,(byte)0xfe,0,0,0,0,0,0x10,(byte)0x80,0,0,(byte)0x80,0x5f,(byte)0x9b,0x34,(byte)0xfb};
    }

    public static boolean isControlService(int type, int shortId, long id32, byte[] guid) {
        switch (type) {
            case 16: return shortId == 0xfe35 || shortId == (short)0xfe35;
            case 32: return id32 == 0xfe35L;
            case 128: return java.util.Arrays.equals(guid, controlGuid());
            default: return false;
        }
    }

    /** Query one FE35 service only. A local listener channel is never a remote channel. */
    public static int controlChannel(IBinder service, String phone) throws IOException, RemoteException {
        return queryControlChannel(service, phone, false);
    }

    /** P350 can return 254 on refresh. Only subsequent confirmed FE35 reads may supply an SCN. */
    public static int freshControlChannel(IBinder service, String phone) throws IOException, RemoteException {
        int refreshed = queryControlChannel(service, phone, true);
        android.os.SystemClock.sleep(350);
        int first = controlChannel(service, phone);
        android.os.SystemClock.sleep(150);
        int second = controlChannel(service, phone);
        return confirmedChannel(refreshed, first, second);
    }

    static int confirmedChannel(int refresh, int first, int second) throws IOException {
        if (first < 1 || first > 30 || first != second || (refresh != 254 && refresh != first))
            throw new IOException("ANW FE35 record unstable");
        return first;
    }

    /** Diagnostic SDP refresh without socket initialization or dialing. */
    private static int queryControlChannel(IBinder service, String phone, boolean refresh) throws IOException, RemoteException {
        String peer = normalize(phone);
        if (peer == null) throw new IOException("missing ANW peer");
        Parcel in = Parcel.obtain(), out = Parcel.obtain();
        try {
            in.writeInterfaceToken(TOKEN);
            in.writeString(peer);
            in.writeByteArray(controlGuid());
            in.writeInt(1);
            in.writeInt(1);
            if (!service.transact(refresh ? 220 : 127, in, out, 0)) throw new IOException("ANW service lookup unsupported");
            out.readException();
            int rc = out.readInt();
            if (rc != 1) throw new IOException("FE35 lookup rc=" + rc);
            if (out.readInt() != 1 || out.readInt() != 1) throw new IOException("missing FE35 record");
            int supported = out.readInt(), channel = out.readInt();
            out.readInt(); // profile version
            out.readInt(); // features
            out.readString(); // service name
            int type = out.readInt(), shortId = out.readInt();
            long id32 = out.readLong();
            byte[] guid = out.createByteArray();
            if (supported != 1 || (!(refresh && channel == 254) && (channel < 1 || channel > 30)) || !isControlService(type, shortId, id32, guid))
                throw new IOException("unconfirmed FE35 support=" + supported + " channel=" + channel + " type=" + type);
            return channel;
        } finally { in.recycle(); out.recycle(); }
    }
}
