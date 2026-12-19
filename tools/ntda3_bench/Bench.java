package local.ntda3.recovery;

import android.app.*;
import android.content.*;
import android.os.*;
import android.util.Log;
import android.view.*;
import android.widget.*;

public final class Bench extends Activity implements ServiceConnection {
    private TextView text, pane;
    private Dialog preview;
    private boolean bound, active, done;
    private long start;
    private final Handler handler = new Handler();
    private final Messenger reply = new Messenger(new Handler() {
        public void handleMessage(Message m) {
            if (done) return;
            if (m.what == 3) restore("guard");
            if (m.what != 2 || active) return;
            if (elapsed() >= 60000) { restore("late"); return; }
            active = true;
            preview.dismiss();
            Log.i("Bench360", "mock removed showing=" + preview.isShowing());
            tick.run();
        }
    });
    private long elapsed() { return SystemClock.elapsedRealtime() - start; }
    private final Runnable tick = new Runnable() {
        public void run() {
            if (done) return;
            long left = 60000 - elapsed();
            if (left <= 0) { restore("local"); return; }
            text.setText("测试窗口已隐藏   " + ((left + 999)/1000) + " 秒\n仅模拟 · 原厂影像不受影响\n点击立即恢复");
            handler.postDelayed(this, Math.min(left, 200));
        }
    };
    private TextView label(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(23);
        t.setGravity(Gravity.CENTER);
        t.setPadding(30,30,30,30);
        return t;
    }
    public void onCreate(Bundle b) {
        super.onCreate(b);
        text = label("独立窗口恢复测试");
        setContentView(text);
        text.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { restore("manual"); }
        });
        preview = new Dialog(this);
        preview.requestWindowFeature(Window.FEATURE_NO_TITLE);
        pane = label("360 模拟窗口 · 仅测试");
        pane.setBackgroundColor(0xff126353);
        preview.setContentView(pane);
        preview.setOnCancelListener(new DialogInterface.OnCancelListener() {
            public void onCancel(DialogInterface d) { finish(); }
        });
        preview.show();
        if (b != null || !getIntent().getBooleanExtra("run",false)) { done = true; return; }
        // Never restart a previous run on activity recreation.
        getIntent().removeExtra("run");
        bound = bindService(new Intent(this,Guard.class), this, BIND_AUTO_CREATE);
        handler.postDelayed(new Runnable() {
            public void run() { if (!active) restore("no_ack"); }
        }, 5000);
    }
    public void onServiceConnected(ComponentName n, IBinder binder) {
        if (done || start != 0) return;
        start = SystemClock.elapsedRealtime();
        Message m = Message.obtain(null,1);
        m.replyTo = reply;
        m.arg1 = getIntent().getBooleanExtra("fail_guard", false) ? 1 : 0;
        m.getData().putLong("until", start + 60000);
        try { new Messenger(binder).send(m); } catch (RemoteException e) { restore("send_failed"); }
    }
    public void onServiceDisconnected(ComponentName n) { restore("guard_lost"); }
    private void restore(String why) {
        if (done) return;
        done = true;
        handler.removeCallbacksAndMessages(null);
        if (bound) { unbindService(this); bound = false; }
        if (!isFinishing()) {
            text.setText("模拟窗口恢复验证");
            pane.setText("360 模拟窗口已恢复 · 4 秒后退出");
            preview.show();
            Log.i("Bench360", "restore=" + why + " elapsed_ms=" + elapsed() + " showing=" + preview.isShowing());
            handler.postDelayed(new Runnable() { public void run() { finish(); } }, 4000);
        }
    }
    protected void onPause() {
        if (!done) { finish(); restore("leave"); }
        super.onPause();
    }
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (bound) unbindService(this);
        preview.dismiss();
        super.onDestroy();
    }
}
