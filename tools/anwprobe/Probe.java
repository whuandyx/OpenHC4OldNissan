package io.github.gcbond.anwprobe;

import android.app.Instrumentation;
import io.github.gcbond.openhc.platform.bluetooth.AnwPeer;
import android.content.*;
import android.net.wifi.*;
import android.os.*;
import java.io.*;
import java.security.MessageDigest;
import java.util.concurrent.*;

public final class Probe extends Instrumentation implements ServiceConnection {
    private static final String PKG = "com.anwsdk.service";
    private static final String TOKEN = PKG + ".IAnwPhoneLink";
    private final CountDownLatch ready = new CountDownLatch(1);
    private volatile IBinder service;
    private String mode;
    private final StringBuilder report = new StringBuilder();

    public void onCreate(Bundle args) {
        model = args == null ? null : args.getString("model");
        mode = args == null ? null : args.getString("mode");
        start();
    }
    public void onServiceConnected(ComponentName name, IBinder binder) {
        service = binder;
        ready.countDown();
    }
    public void onServiceDisconnected(ComponentName name) { service = null; }

    private void verify(Context context) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(context.getPackageManager()
                .getApplicationInfo(PKG, 0).sourceDir)) {
            byte[] buf = new byte[8192];
            int count;
            while ((count = in.read(buf)) != -1) md.update(buf, 0, count);
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : md.digest()) hex.append(String.format(java.util.Locale.US,"%02X", b & 255));
        if (!"7DE9DB2389A44C6F5E11C8FC04CC74D73C688D81C48AEB32EC302EC91EDE27FA".equals(hex.toString()))
            throw new IOException("Unknown ANW firmware");
    }

    private String read(int code) throws Exception {
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TOKEN);
            if (!service.transact(code, data, reply, 0)) throw new IOException("unsupported "+code);
            reply.readException();
            if (code != 7) return Integer.toString(reply.readInt());
            address = AnwPeer.normalize(reply.readString());
            return address == null ? "unavailable" : "valid";
        } finally { data.recycle(); reply.recycle(); }
    }

    private interface Args { void put(Parcel p); }
    private int confirmedChannel, controlChannel;
    private long call(int code, Args args) throws Exception {
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TOKEN);
            if (args != null) args.put(data);
            if (!service.transact(code, data, reply, 0)) throw new IOException("unsupported "+code);
            reply.readException();
            if (code == 231 || code == 232) return 1;
            if (code == 229) return reply.readLong();
            int rc = reply.readInt();
            if (code == 227) {
                int written = reply.createIntArray()[0];
                report.append(" writeRc=").append(rc).append(" sent=").append(written);
                return written;
            }
            if (code == 225) {
                int[] indices = reply.createIntArray();
                int index = indices != null && indices.length == 1 ? indices[0] : -1;
                report.append(" dialRc=").append(rc).append(" index=").append(index);
                if (rc != 1 || index < 0 || index >= 30) throw new IOException("dial rejected or invalid slot");
                return index;
            }
            if (code == 223) {
                int[] index = reply.createIntArray();
                report.append(" listen=").append(rc).append(" index=").append(index[0]);
                return rc == 2010 ? -2 : rc == 1 ? index[0] : -1;
            }
            if (code == 228 && reply.readInt() == 1 && reply.readInt() != 0) {
                reply.readString();
                reply.createByteArray();
                confirmedChannel = reply.readInt();
                report.append(" channel=").append(confirmedChannel).append(" state=").append(reply.readInt());
            }
            return rc;
        } finally { data.recycle(); reply.recycle(); }
    }

    private int status(int profile, int index) throws Exception {
        return (int)call(23, p -> { p.writeInt(profile); p.writeInt(index); });
    }

    private String phone() throws Exception {
        int hfp = status(0, 0);
        String peer = hfp == 1 ? AnwPeer.currentPhone(service, address) : null;
        report.append(" hfp=").append(hfp).append(" phone=")
              .append(peer == null ? "unavailable" : "**:**:**:**:" + peer.substring(12))
              .append(" call=").append(read(42)).append(" sco=").append(status(8, 0));
        return peer;
    }

    // Listen only for timing. Confirm every event against the service, never trust broadcast addresses.
    private void watchPhone() throws Exception {
        Context c = getTargetContext();
        final java.util.concurrent.atomic.AtomicInteger events = new java.util.concurrent.atomic.AtomicInteger();
        BroadcastReceiver receiver = new BroadcastReceiver() {
            public void onReceive(Context context, Intent intent) {
                if (intent.getIntExtra("Profile", -1) == 0) events.incrementAndGet();
            }
        };
        c.registerReceiver(receiver, new IntentFilter("android.bluetooth.anw.action.CONNECT_STATUS"));
        try {
            int last = -1, count = 0;
            for (int i = 0; i <= 30; i++) {
                int state = status(0, 0);
                if (state != last || events.get() != count || i == 30) {
                    count = events.get();
                    report.append("\nt=").append(i).append(" events=").append(count);
                    phone();
                    last = state;
                }
                if (i < 30) SystemClock.sleep(1000);
            }
        } finally { c.unregisterReceiver(receiver); }
    }

    private void confirmRemote(int index, String phone, int requested) throws Exception {
        Parcel in = Parcel.obtain(), out = Parcel.obtain();
        try {
            in.writeInterfaceToken(TOKEN);
            in.writeInt(index);
            in.writeInt(1);
            if (!service.transact(228, in, out, 0)) throw new IOException("socket info unsupported");
            out.readException();
            if (out.readInt() != 1 || out.readInt() != 1 || out.readInt() == 0)
                throw new IOException("no socket info");
            String remote = AnwPeer.normalize(out.readString());
            out.createByteArray();
            int channel = out.readInt(), state = out.readInt();
            report.append(" actualChannel=").append(channel).append(" infoState=").append(state)
                  .append(" peerMatch=").append(phone.equals(remote));
            if (!phone.equals(remote) || state != 1 || channel < 1 || channel > 30 ||
                    (requested > 0 && requested != channel)) throw new IOException("socket not confirmed");
        } finally { in.recycle(); out.recycle(); }
    }

    private void requireIdlePhone(String peer) throws Exception {
        if (peer == null || !"1".equals(read(3)) || !"0".equals(read(42)) || status(8, 0) != 0 ||
                !peer.equals(AnwPeer.currentPhone(service, address)))
            throw new IOException("phone changed, missing or in call");
    }

    private void discover(boolean dial) throws Exception {
        final String peer = phone();
        requireIdlePhone(peer);
        final int channel = AnwPeer.controlChannel(service, peer);
        report.append(" fe35Channel=").append(channel);
        if (!dial) return;
        requireIdlePhone(peer);
        if (!"0".equals(read(67)) || !"0".equals(read(233))) throw new IOException("ANW busy");
        int slot = -1;
        // FE35 in the same GUID byte order verified on the P350 listener. No payload, no retries.
        final byte[] uuid = AnwPeer.controlGuid();
        try {
            long init = call(222, null);
            report.append(" init=").append(init).append(" requested=").append(channel);
            if (init != 1) throw new IOException("socket init");
            requireIdlePhone(peer);
            slot = (int)call(225, p -> {
                p.writeInt(1); p.writeString(peer); p.writeByteArray(uuid); p.writeInt(channel);
                p.writeLong(990); p.writeLong(0); p.writeInt(1);
            });
            long deadline = SystemClock.elapsedRealtime() + 10000;
            while (status(17, slot) != 1) {
                if (SystemClock.elapsedRealtime() >= deadline) throw new IOException("no profile 17 connection");
                if (!"0".equals(read(42)) || status(0, 0) != 1) throw new IOException("phone state changed");
                SystemClock.sleep(250);
            }
            confirmRemote(slot, peer, channel);
            requireIdlePhone(peer);
            report.append(" rfcommConfirmed=true");
        } finally {
            try {
                if (slot >= 0) {
                    final int index = slot;
                    report.append(" close=").append(call(226, p -> p.writeInt(index)));
                    long until = SystemClock.elapsedRealtime() + 3000;
                    int remaining = status(17, index);
                    while (remaining == 1 && SystemClock.elapsedRealtime() < until) {
                        SystemClock.sleep(100);
                        remaining = status(17, index);
                    }
                    report.append(" slotAfter=").append(remaining);
                }
            } finally {
                report.append(" deinit=").append(call(224, null)).append(" socketAfter=").append(read(233));
            }
        }
    }

    private String address, model;
    private void scan(final int slot) throws Exception {
        boolean bench = "bench".equals(mode);
        if (address==null || (!bench && (model==null || !model.matches("(?i)[0-9a-f]{8}"))))
            throw new IOException("missing model or address");
        final String cbName = PKG+".IAnwSocketDataCallBack";
        final CountDownLatch received = new CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicInteger bytes = new java.util.concurrent.atomic.AtomicInteger();
        final int uid = getTargetContext().getPackageManager().getApplicationInfo(PKG,0).uid;
        final java.util.concurrent.atomic.AtomicBoolean ping = new java.util.concurrent.atomic.AtomicBoolean();
        Binder cb = new Binder() {
            protected boolean onTransact(int code, Parcel in, Parcel out, int flags) throws RemoteException {
                if (code!=1) return super.onTransact(code,in,out,flags);
                if (Binder.getCallingUid()!=uid) return false;
                in.enforceInterface(cbName);
                int idx=in.readInt();
                byte[] data=in.createByteArray();
                int len=in.readInt();
                android.util.Log.i("AnwProbe","data idx="+idx+" length="+len);
                if (idx==slot && data!=null && len>0 && len<=data.length) {
                    if (bench && len==4 && data[0]==80 && data[1]==73 && data[2]==78 && data[3]==71) ping.set(true);
                    bytes.addAndGet(len);
                    received.countDown();
                }
                out.writeNoException();
                return true;
            }
        };
        cb.attachInterface(null,cbName);
        final java.util.concurrent.atomic.AtomicInteger requests = new java.util.concurrent.atomic.AtomicInteger();
        BroadcastReceiver incoming = new BroadcastReceiver() {
            public void onReceive(Context c,Intent i) {
                if (i.getIntExtra("Profile",-1)==17)
                    android.util.Log.i("AnwProbe","status idx="+i.getIntExtra("Index",-1)+" value="+i.getIntExtra("Value",-1));
                if(i.getIntExtra("ProfileType",-1)!=17) return;
                android.util.Log.i("AnwProbe","request idx="+i.getIntExtra("Index",-1));
                if(i.getIntExtra("Index",-1)==slot) {
                    requests.incrementAndGet();
                    android.util.Log.i("AnwProbe","control request");
                }
            }
        };
        Context c=getTargetContext();
        IntentFilter filter = new IntentFilter("android.bluetooth.anw.action.CONNECT_REQUEST");
        filter.addAction("android.bluetooth.anw.action.CONNECT_STATUS");
        c.registerReceiver(incoming,filter);
        try {
            call(231,p -> p.writeStrongBinder(cb));
            try {
                android.app.Activity screen;
                if (bench) {
                    Bundle info = new Bundle();
                    info.putString("target",address+"/"+controlChannel);
                    sendStatus(1,info);
                    screen=null;
                } else {
                String pin=String.format(java.util.Locale.US,"%06d",new java.security.SecureRandom().nextInt(1000000));
                Scan.link="hicar://car/connect?devicename=OpenHC&mac="+address+"&moduleid="+model.substring(0,6)
                    +"&submoduleid="+model.substring(6)+"&pin="+pin+"&ability=6";
                screen=startActivitySync(new Intent(c,Scan.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                }
                try {
                    if(!bench && screen.isFinishing()) throw new IOException("QR failed");
                    if (!bench) android.util.Log.i("AnwProbe","QR ready");
                    long end=SystemClock.elapsedRealtime()+(bench ? 35000 : 180000);
                    // P350 accepts profile 17 automatically. A second AcceptConnectRequest
                    // blocks inside the stock service, preventing the normal cleanup path.
                    while ((bench || !screen.isFinishing()) && SystemClock.elapsedRealtime()<end) {
                        if (received.await(100,TimeUnit.MILLISECONDS)) break;
                    }
                    if (ping.get()) {
                        call(227,p -> {p.writeInt(slot); p.writeByteArray(new byte[]{80,79,78,71}); p.writeInt(4); p.writeInt(1);});
                        SystemClock.sleep(500);
                    }
                    report.append(" requests=").append(requests.get()).append(" rxBytes=").append(bytes.get());
                } finally { if(screen!=null) runOnMainSync(screen::finish); }
            } finally {
                Scan.link=null;
                call(232,p -> p.writeStrongBinder(cb));
            }
        } finally { c.unregisterReceiver(incoming); }
    }
    private long publish(int scn, byte[] uuid) throws Exception {
        return call(229, p -> {
            p.writeInt(0); p.writeString("OpenHC Probe"); p.writeByteArray(uuid);
            p.writeInt(scn); p.writeInt(0); p.writeInt(0x0100); p.writeLong(0);
        });
    }
    private void sockets() throws Exception {
        if (!"1".equals(read(3)) || !"0".equals(read(233))) throw new IOException("ANW busy");
        int[] slots = {-1,-1};
        long handle = 0, fullHandle = 0;
        try {
            long init = call(222, null);
            report.append(" init=").append(init);
            if (init != 1) throw new IOException("socket init");
            int candidate=30;
            for (int j=0; j<2; j++) {
                if (candidate<1) throw new IOException("no free channels");
                final int scn = candidate--;
                final byte[] guid = {(byte)(0x35+j),(byte)0xfe,0,0,0,0,0x00,0x10,
                        (byte)0x80,0,0, (byte)0x80,0x5f,(byte)0x9b,0x34,(byte)0xfb};
                report.append(" requested=").append(scn);
                final int index = (int)call(223, p -> {
                    p.writeInt(1); p.writeByteArray(guid); p.writeInt(scn);
                    p.writeLong(990); p.writeLong(0); p.writeInt(1);
                });
                if (index == -2) { j--; continue; }
                if (index < 0 || index >= 30 || (j == 1 && index == slots[0]))
                    throw new IOException("listener unavailable");
                slots[j] = index;
                SystemClock.sleep(300);
                confirmedChannel = 0;
                long info = call(228, p -> { p.writeInt(index); p.writeInt(1); });
                report.append(" info=").append(info);
                if (info != 1 || confirmedChannel != scn) throw new IOException("channel not confirmed");
                if (j == 0) {
                    controlChannel = scn;
                    // P350 compares UUID widths literally, even for Bluetooth base UUIDs.
                    handle = publish(scn, new byte[]{0x35,(byte)0xfe});
                    fullHandle = publish(scn, guid);
                    report.append(" fullSdp=").append(fullHandle);
                    report.append(" sdp=").append(handle);
                    if (handle <= 0 || handle == 0xffffffffL) throw new IOException("invalid SDP handle");
                }
            }
            if ("bench".equals(mode) || "scan".equals(mode)) scan(slots[0]); else SystemClock.sleep(1200);
        } finally {
            try {
                final long record = handle, full = fullHandle;
                if (full > 0 && full != 0xffffffffL && full != record)
                    report.append(" removeFull=").append(call(230,p -> p.writeLong(full)));
                if (record > 0 && record != 0xffffffffL)
                    report.append(" remove=").append(call(230,p -> p.writeLong(record)));
                for (int index : slots) if (index >= 0)
                    report.append(" close=").append(call(226,p -> p.writeInt(index)));
                SystemClock.sleep(600);
            } finally {
                report.append(" deinit=").append(call(224,null)).append(" socketAfter=").append(read(233));
            }
        }
    }
    private int apState(WifiManager w) throws Exception {
        return (Integer)WifiManager.class.getMethod("getWifiApState").invoke(w);
    }
    private void waitState(WifiManager w, int state, boolean ap) throws Exception {
        for (int i=0; i<60; i++) {
            int seen = ap ? apState(w) : w.getWifiState();
            if (seen == state) return;
            if (ap && seen == 14 && state == 13) throw new IOException("AP failed");
            SystemClock.sleep(250);
        }
        throw new IOException("timeout waiting for "+state);
    }
    private void hotspot(WifiManager w) throws Exception {
        if (apState(w)!=11 || w.getWifiState()!=3 || w.getConnectionInfo().getNetworkId()!=-1)
            throw new IOException("requires idle Wi-Fi");
        java.lang.reflect.Method set = WifiManager.class.getMethod("setWifiApEnabled",WifiConfiguration.class,boolean.class);
        java.lang.reflect.Method save = WifiManager.class.getMethod("setWifiApConfiguration",WifiConfiguration.class);
        java.lang.reflect.Method get = WifiManager.class.getMethod("getWifiApConfiguration");
        WifiConfiguration old = (WifiConfiguration)get.invoke(w);
        if (old==null || "*".equals(old.preSharedKey)) throw new IOException("no restorable AP configuration");
        WifiConfiguration test = new WifiConfiguration();
        test.SSID = "OpenHC-Test";
        test.preSharedKey = java.util.UUID.randomUUID().toString();
        test.allowedKeyManagement.set(4);
        boolean attempted = false;
        try {
            if (!w.setWifiEnabled(false)) throw new IOException("Wi-Fi disable");
            waitState(w,1,false);
            attempted = true;
            if (!Boolean.TRUE.equals(set.invoke(w,test,true))) throw new IOException("AP rejected");
            waitState(w,13,true);
            report.append(" apEnabled=true");
            for (int k=0;k<60;k++) {
                java.net.NetworkInterface net = java.net.NetworkInterface.getByName("wlan0");
                if (net!=null) for (java.net.InetAddress a : java.util.Collections.list(net.getInetAddresses()))
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress() && !a.isAnyLocalAddress()) {
                        report.append(" wlanIPv4=").append(a.getHostAddress());
                        try (java.net.ServerSocket socket = new java.net.ServerSocket(0,1,a)) {
                            report.append(" tcpBind=").append(socket.isBound());
                            for (int t=0; t<20; t++) {
                                SystemClock.sleep(250);
                                java.net.NetworkInterface now = java.net.NetworkInterface.getByName("wlan0");
                                if (now==null || !java.util.Collections.list(now.getInetAddresses()).contains(a))
                                    throw new IOException("AP address lost");
                            }
                            report.append(" stable5s=true");
                        }
                        return;
                    }
                SystemClock.sleep(250);
            }
            throw new IOException("no wlan0 IPv4");
        } finally {
            try {
                if (attempted) {
                    set.invoke(w,null,false);
                    try { waitState(w,11,true); } finally { save.invoke(w,old); }
                }
            } finally {
                w.setWifiEnabled(true);
                waitState(w,3,false);
                WifiConfiguration restored = (WifiConfiguration)get.invoke(w);
                boolean same = old.SSID.equals(restored.SSID) && old.allowedKeyManagement.equals(restored.allowedKeyManagement)
                    && java.util.Objects.equals(old.preSharedKey,restored.preSharedKey);
                report.append(" wifiAfter=").append(w.getWifiState()).append(" apAfter=").append(apState(w)).append(" configRestored=").append(same);
                if (!same) throw new IOException("AP config mismatch");
            }
        }
    }
    public void onStart() {
        Context c = getTargetContext();
        boolean bound = false;
        int result = 0;
        try {
            verify(c);
            Intent i = new Intent(PKG+".AnwPhoneLink").setClassName(PKG, PKG+".AnwSdkService");
            bound = c.bindService(i, this, 0);
            if (!bound || !ready.await(5, TimeUnit.SECONDS) || !TOKEN.equals(service.getInterfaceDescriptor()))
                throw new IOException("ANW bind failed");
            report.append("binder=ok power=").append(read(3)).append(" spp=").append(read(67))
                .append(" socket=").append(read(233)).append(" address=").append(read(7));
            WifiManager wifi = (WifiManager)c.getSystemService(Context.WIFI_SERVICE);
            WifiManager.class.getMethod("setWifiApEnabled", WifiConfiguration.class, boolean.class);
            report.append(" apMethod=true apState=").append(WifiManager.class.getMethod("getWifiApState").invoke(wifi));
            if ("phone".equals(mode)) phone();
            else if ("watch".equals(mode)) watchPhone();
            else if ("refresh".equals(mode)) {
                String peer = phone();
                requireIdlePhone(peer);
                if (!"0".equals(read(233)) || !"0".equals(read(67))) throw new IOException("ANW busy");
                report.append(" refreshedFE35=").append(AnwPeer.freshControlChannel(service, peer));
                requireIdlePhone(peer);
                report.append(" cachedAfter=").append(AnwPeer.controlChannel(service, peer));
            }
            else if ("discover".equals(mode)) discover(false);
            else if ("dial".equals(mode)) discover(true);
            else if ("ap".equals(mode)) hotspot(wifi);
            else if ("bench".equals(mode) || "listen".equals(mode) || "scan".equals(mode)) sockets(); else if (mode != null && !"status".equals(mode)) throw new IOException("unknown mode");
            result = -1;
        } catch (Exception e) {
            report.append(" failure=").append(e.getClass().getSimpleName());
            if (e instanceof IOException) report.append(" ").append(e.getMessage());
        } finally {
            if (bound) c.unbindService(this);
            Bundle b = new Bundle();
            b.putString("stream", report.toString()+"\n");
            finish(result, b);
        }
    }
}
