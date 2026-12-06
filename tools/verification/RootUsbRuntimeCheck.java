import android.net.*;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;
import android.hardware.usb.*;
import java.io.*;
import java.lang.reflect.*;
import java.util.UUID;

/** 实车回归：只用 /dev/null，验证框架JNI、跨UID FD交接及API19隐藏构造函数。 */
public final class RootUsbRuntimeCheck {
    public static void main(String[] args) {
        Thread watchdog=new Thread(()->{try{Thread.sleep(15000);}catch(Exception ignored){} System.err.println("RUNTIME_CHECK_TIMEOUT");System.exit(2);});
        watchdog.setDaemon(true);watchdog.start();
        try {
            if(args.length==2 && args[0].equals("sender")) { send(args[1]); System.exit(0); }
            // 由root装载DEX后降到OpenHC UID，避免旧Dalvik非root无法创建全局优化缓存。
            if(android.os.Process.myUid()==0) {
                Method gid=android.os.Process.class.getDeclaredMethod("setGid",int.class);gid.setAccessible(true);gid.invoke(null,10043);
                Method setuid=android.os.Process.class.getDeclaredMethod("setUid",int.class);setuid.setAccessible(true);setuid.invoke(null,10043);
            }
            int uid=android.os.Process.myUid();
            if(uid!=10043)throw new IOException("Expected OpenHC uid10043, got "+uid);
            String name="openhc-runtime-"+UUID.randomUUID().toString().replace("-","");
            LocalServerSocket server=new LocalServerSocket(name);
            try {
                String cp=System.getenv("CLASSPATH");
                String cmd="CLASSPATH='"+cp.replace("'","'\\''")+"' exec /system/bin/app_process /system/bin RootUsbRuntimeCheck sender "+name;
                Process child=Runtime.getRuntime().exec(new String[]{"su","-c",cmd});
                LocalSocket socket=server.accept();
                try {
                    socket.setSoTimeout(5000);
                    if(socket.getPeerCredentials().getUid()!=0)throw new IOException("sender is not root");
                    DataInputStream input=new DataInputStream(socket.getInputStream());
                    int marker=input.read();
                    FileDescriptor[] fds=socket.getAncillaryFileDescriptors();
                    ParcelFileDescriptor owned=null;
                    try {
                        if(marker!=0x4f || fds==null || fds.length!=1)throw new IOException("FD protocol failed");
                        owned=ParcelFileDescriptor.dup(fds[0]);
                    } finally {if(fds!=null)for(FileDescriptor fd:fds)new FileInputStream(fd).close();}
                    try {
                        if(input.readInt()!=42)throw new IOException("FD payload failed");
                        ParcelFileDescriptor.AutoCloseInputStream probe=new ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(owned.getFileDescriptor()));
                        try {if(probe.read()!=-1)throw new IOException("Expected /dev/null EOF");}finally{probe.close();}
                        legacyContract(owned);
                    } finally {if(owned!=null)owned.close();}
                    if(child.waitFor()!=0)throw new IOException("root sender failed");
                    System.out.println("PASS APP_PROCESS_JNI FD_TRANSFER uid="+uid+" peer=0 payload=42 legacyUSB=ok");
                } finally {socket.close();}
            } finally {server.close();}
            System.exit(0);
        } catch(Throwable e) {e.printStackTrace();System.exit(1);}
    }
    private static void send(String name)throws Exception {
        if(android.os.Process.myUid()!=0 || !name.matches("openhc-runtime-[a-f0-9]{32}"))throw new IOException("bad sender scope");
        LocalSocket socket=new LocalSocket();
        try {
            socket.connect(new LocalSocketAddress(name,LocalSocketAddress.Namespace.ABSTRACT));
            if(socket.getPeerCredentials().getUid()!=10043)throw new IOException("bad parent uid");
            ParcelFileDescriptor fd=ParcelFileDescriptor.open(new File("/dev/null"),ParcelFileDescriptor.MODE_READ_WRITE);
            try {
                socket.setFileDescriptorsForSend(new FileDescriptor[]{fd.getFileDescriptor()});
                socket.getOutputStream().write(0x4f);socket.getOutputStream().flush();socket.setFileDescriptorsForSend(null);
                DataOutputStream output=new DataOutputStream(socket.getOutputStream());output.writeInt(42);output.flush();
            } finally {fd.close();}
        } finally {socket.close();}
    }
    private static void legacyContract(ParcelFileDescriptor fd)throws Exception {
        Constructor<UsbEndpoint> ep=UsbEndpoint.class.getDeclaredConstructor(int.class,int.class,int.class,int.class);ep.setAccessible(true);
        Parcelable[] endpoints={ep.newInstance(0x83,2,512,0),ep.newInstance(2,2,512,0)};
        Constructor<UsbInterface> iface=UsbInterface.class.getDeclaredConstructor(int.class,int.class,int.class,int.class,Parcelable[].class);iface.setAccessible(true);
        Parcelable[] interfaces={iface.newInstance(0,2,13,0,new Parcelable[0]),iface.newInstance(1,10,0,0,new Parcelable[0]),iface.newInstance(1,10,0,0,endpoints)};
        Constructor<UsbDevice> dev=UsbDevice.class.getDeclaredConstructor(String.class,int.class,int.class,int.class,int.class,int.class,Parcelable[].class);dev.setAccessible(true);
        UsbDevice device=dev.newInstance("/dev/null",0x12d1,0x107e,0xef,2,1,interfaces);
        if(device.getInterfaceCount()!=3 || device.getInterface(2).getEndpointCount()!=2)throw new IOException("legacy layout mismatch");
        Constructor<UsbDeviceConnection> con=UsbDeviceConnection.class.getDeclaredConstructor(UsbDevice.class);con.setAccessible(true);
        UsbDeviceConnection connection=con.newInstance(device);
        try {
            Method open=UsbDeviceConnection.class.getDeclaredMethod("open",String.class,ParcelFileDescriptor.class);open.setAccessible(true);
            System.out.println("JNI_USB_OPEN_DEV_NULL="+open.invoke(connection,"/dev/null",fd));
        } finally {connection.close();}
    }
}
