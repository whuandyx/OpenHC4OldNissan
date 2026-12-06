import android.net.LocalServerSocket;
import android.net.LocalSocket;
import java.io.*;
import java.lang.reflect.Method;
import java.util.UUID;

/** 在实际 OpenHC UID 下验证 SuperSU、日志 live gate 和断开后的辅助进程退出。 */
public final class NissanKeysRuntimeCheck {
    public static void main(String[] args) throws Exception {
        Thread watchdog = new Thread(new Runnable() { public void run() {
            try { Thread.sleep(15000); } catch (Exception ignored) { }
            System.err.println("NISSAN_RUNTIME_TIMEOUT"); System.exit(2);
        }});
        watchdog.setDaemon(true); watchdog.start();
        Method gid=android.os.Process.class.getDeclaredMethod("setGid",int.class);gid.setAccessible(true);gid.invoke(null,10043);
        Method uid=android.os.Process.class.getDeclaredMethod("setUid",int.class);uid.setAccessible(true);uid.invoke(null,10043);
        String name="openhc-keys-"+UUID.randomUUID().toString().replace("-", "");
        LocalServerSocket server=new LocalServerSocket(name);
        java.lang.Process child=null;
        try {
            child=new ProcessBuilder("su","-c","CLASSPATH='/data/local/tmp/nissan-key-helper.dex' exec /system/bin/app_process /system/bin io.github.gcbond.openhc.root.RootNissanKeys "+name+" 10043")
                    .redirectErrorStream(true).start();
            final java.lang.Process observed=child;
            Thread output=new Thread(new Runnable(){public void run(){try{
                BufferedReader input=new BufferedReader(new InputStreamReader(observed.getInputStream()));String line;
                while((line=input.readLine())!=null)System.out.println(line);
            }catch(Exception ignored){}}});output.setDaemon(true);output.start();
            LocalSocket socket=server.accept();
            try {
                socket.setSoTimeout(5000);
                if(socket.getPeerCredentials().getUid()!=0)throw new IOException("peer not root");
                BufferedReader events=new BufferedReader(new InputStreamReader(socket.getInputStream()));
                String line=events.readLine();
                if(line==null || !line.matches("READY [0-9]+"))throw new IOException("live gate not ready");
                System.out.println("PASS NISSAN_KEY_LIVE_GATE appUid="+android.os.Process.myUid()+" peerUid=0");
                if(!"CORE_READY".equals(events.readLine()))throw new IOException("original core log stream not visible");
                System.out.println("PASS NISSAN_CORE_LOG_STREAM");
            }finally{socket.close();}
            int result=-1;
            for(int i=0;i<50;i++){try{result=child.exitValue();break;}catch(IllegalThreadStateException running){Thread.sleep(100);}}
            if(result!=0)throw new IOException("helper failed to exit after socket close");
            output.join(1000);
            System.out.println("PASS NISSAN_KEY_HELPER_SHUTDOWN");
        }finally{server.close();if(child!=null)child.destroy();}
        System.exit(0);
    }
}
