package local.ntda3.recovery;

import android.app.Service;
import android.content.Intent;
import android.os.*;

public final class Guard extends Service {
    private final Handler timer = new Handler();
    private final Messenger endpoint = new Messenger(new Handler() {
        public void handleMessage(Message in) {
            if (in.what != 1 || in.replyTo == null) return;
            final Messenger client = in.replyTo;
            final long until = in.getData().getLong("until");
            long left = until - SystemClock.elapsedRealtime();
            if (left <= 0 || left > 60000) return;
            timer.postDelayed(new Runnable() {
                public void run() { send(client, 3); }
            }, left);
            send(client, 2);
            if (in.arg1 == 1) timer.postDelayed(new Runnable() {
                public void run() { android.os.Process.killProcess(android.os.Process.myPid()); }
            }, 2000);
        }
    });
    private void send(Messenger client, int what) {
        try { client.send(Message.obtain(null, what)); } catch (RemoteException ignored) {}
    }
    public IBinder onBind(Intent i) { return endpoint.getBinder(); }
    public void onDestroy() {
        timer.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
