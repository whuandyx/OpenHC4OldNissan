package io.github.gcbond.anwprobe;

import android.app.Activity;
import android.os.Bundle;
import android.widget.*;
import android.graphics.Bitmap;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.common.BitMatrix;

public final class Scan extends Activity {
    static volatile String link;
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(128 | 8192);
        if (link == null) { finish(); return; }
        try {
            int size = Math.min(600, getResources().getDisplayMetrics().heightPixels-40);
            BitMatrix qr = new QRCodeWriter().encode(link, BarcodeFormat.QR_CODE,size,size);
            Bitmap bmp = Bitmap.createBitmap(size,size,Bitmap.Config.RGB_565);
            for(int y=0;y<size;y++) for(int x=0;x<size;x++)
                bmp.setPixel(x,y,qr.get(x,y)?0xff000000:0xffffffff);
            LinearLayout row = new LinearLayout(this);
            row.setGravity(17);
            row.setBackgroundColor(0xff101e30);
            ImageView image = new ImageView(this);
            image.setImageBitmap(bmp);
            row.addView(image,size,size);
            TextView label = new TextView(this);
            label.setPadding(24,0,12,0);
            label.setTextSize(22);
            label.setTextColor(0xffffffff);
            label.setText("OpenHC  /  蓝牙测试\n\n请用华为手机扫一扫\n\n本轮仅检测连接\n暂不投屏");
            row.addView(label);
            setContentView(row);
        } catch(Exception ex) { finish(); }
    }
}
