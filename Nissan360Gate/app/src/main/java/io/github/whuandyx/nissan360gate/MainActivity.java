package io.github.whuandyx.nissan360gate;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import io.github.whuandyx.nissan360gate.core.GateConfig;

/** Settings + health view. No vehicle access and no controller process here. */
public final class MainActivity extends Activity {
    private GateConfig current;
    private TextView configView;
    private TextView thresholdView;
    private TextView statusView;
    private CheckBox calibratedBox;
    private CheckBox enabledBox;
    private boolean updatingUi;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        current = readConfig();
        setContentView(buildUi());
        refreshUi();
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(32, 32, 32, 32);
        scroll.addView(root, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("Nissan360Gate");
        title.setTextSize(24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView intro = new TextView(this);
        intro.setText("独立 360 高速门控（NTDA3）。\n" +
                "只在标定车速严格 > 阈值时拦新一次倒车/360 显示触发；不区分触发来源。\n" +
                "倒车时车速应 ≤ 阈值，会正常显示；未知、链路断开一律放行。需要经典 Xposed (API19/Dalvik)。");
        intro.setPadding(0, 12, 0, 12);
        root.addView(intro);

        configView = new TextView(this);
        configView.setTextSize(16);
        configView.setPadding(0, 8, 0, 8);
        root.addView(configView);

        thresholdView = new TextView(this);
        thresholdView.setTextSize(16);
        root.addView(thresholdView);

        LinearLayout thresholdRow = row();
        Button minus = button("-5");
        minus.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                current = current.withThreshold(current.thresholdKmh - GateConfig.THRESHOLD_STEP);
                refreshUi();
            }
        });
        Button plus = button("+5");
        plus.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                current = current.withThreshold(current.thresholdKmh + GateConfig.THRESHOLD_STEP);
                refreshUi();
            }
        });
        thresholdRow.addView(minus, weight());
        thresholdRow.addView(plus, weight());
        root.addView(thresholdRow);

        calibratedBox = new CheckBox(this);
        calibratedBox.setText("车速已与仪表核对（标定）");
        calibratedBox.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(android.widget.CompoundButton buttonView, boolean isChecked) {
                if (updatingUi) return;
                current = current.withCalibrated(isChecked);
                refreshUi();
            }
        });
        root.addView(calibratedBox);

        enabledBox = new CheckBox(this);
        enabledBox.setText("启用高速拦截（ARMED）");
        enabledBox.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(android.widget.CompoundButton buttonView, boolean isChecked) {
                if (updatingUi) return;
                current = current.withMode(isChecked ? GateConfig.MODE_ARMED : GateConfig.MODE_OFF);
                refreshUi();
            }
        });
        root.addView(enabledBox);

        Button shadow = button("只观察（SHADOW，不拦截）");
        shadow.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                current = current.withMode(GateConfig.MODE_SHADOW);
                refreshUi();
            }
        });
        root.addView(shadow);

        Button save = button("保存并应用配置");
        save.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean ok = GateFiles.writeText(GatePaths.CONFIG, current.format());
                toast(ok ? "配置已写入；模块 ≤1 秒重读" : "写入失败，请先初始化共享目录（root）");
                refreshUi();
            }
        });
        root.addView(save);

        Button off = button("立即恢复原厂 (OFF)");
        off.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                current = current.withMode(GateConfig.MODE_OFF);
                boolean ok = GateFiles.writeText(GatePaths.CONFIG, current.format());
                toast(ok ? "已写 OFF；模块将放行全部触发" : "写入失败");
                refreshUi();
            }
        });
        root.addView(off);

        Button init = button("初始化共享目录（需要 root）");
        init.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                initSharedDir();
                refreshUi();
            }
        });
        root.addView(init);

        Button refresh = button("刷新状态");
        refresh.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { refreshUi(); }
        });
        root.addView(refresh);

        statusView = new TextView(this);
        statusView.setTypeface(Typeface.MONOSPACE);
        statusView.setTextSize(12);
        statusView.setPadding(0, 20, 0, 0);
        root.addView(statusView);
        return scroll;
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        return row;
    }

    private Button button(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        return b;
    }

    private static LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    private void refreshUi() {
        boolean armedWarning = GateConfig.MODE_ARMED.equals(current.mode) && !current.speedCalibrated;
        configView.setText("模式：" + current.mode +
                (GateConfig.MODE_ARMED.equals(current.mode) ? "（ARMED：会实际拦截）"
                        : GateConfig.MODE_SHADOW.equals(current.mode) ? "（SHADOW：只记录，不拦截）" : "（OFF：不拦截）") +
                "\n阈值：> " + current.thresholdKmh + " km/h（等于放行，步进 5，最低 20，最高 250）" +
                "\n车速标定：" + (current.speedCalibrated ? "已核对" : "未核对"));
        configView.setTextColor(armedWarning ? Color.RED : Color.DKGRAY);
        thresholdView.setText("当前阈值：" + current.thresholdKmh + " km/h");
        updatingUi = true;
        try {
            if (calibratedBox != null) calibratedBox.setChecked(current.speedCalibrated);
            if (enabledBox != null) enabledBox.setChecked(GateConfig.MODE_ARMED.equals(current.mode));
        } finally {
            updatingUi = false;
        }
        String st = GateFiles.readText(GatePaths.STATUS);
        statusView.setText(st == null
                ? "尚无模块状态（确认 Xposed 模块已启用、两个作用域已勾选、已重启）。"
                : st);
    }

    private GateConfig readConfig() {
        String text = GateFiles.readText(GatePaths.CONFIG);
        return text == null ? GateConfig.defaults() : GateConfig.parse(text);
    }

    private void initSharedDir() {
        try {
            java.io.File dir = new java.io.File(GatePaths.DIR);
            if (dir.exists() && dir.canWrite()) {
                toast("共享目录已可用");
                return;
            }
            Process p = Runtime.getRuntime().exec(new String[]{
                    "su", "-c", "mkdir -p " + GatePaths.DIR + " && chmod 777 " + GatePaths.DIR
            });
            int code = p.waitFor();
            toast(code == 0 ? "共享目录已初始化" : "su 返回 " + code);
        } catch (Throwable t) {
            toast("初始化失败（需要 root 和 su）");
        }
    }

    private void toast(String s) {
        try { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) { }
    }
}
