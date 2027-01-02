package com.gxatek.cockpit.demo;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Китайский экран в цветах bZ3X 1920x1080 для проверки перевода остатка на настоящем Android 11.
 * am start -n com.gxatek.cockpit.demo/.Demo --es scene night|day|panel|dialog|veil|quick|ru|scroll|color
 * panel, dialog, veil открываются поверх экрана night, если он уже показан; quick: экран и диалог появляются сразу вместе.
 */
public class Demo extends Activity {
    private int screen, card, text, note, off;
    private FrameLayout root;
    private Dialog dialog;
    private PopupWindow panel;
    private boolean settings;
    private TextView tab;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        show(getIntent());
    }

    @Override protected void onNewIntent(Intent i) {
        show(i);
    }

    private void show(Intent i) {
        String scene = i.getStringExtra("scene") == null ? "night" : i.getStringExtra("scene");
        if (dialog != null) { dialog.dismiss(); dialog = null; }
        if (panel != null) { panel.dismiss(); panel = null; }
        boolean over = scene.equals("panel") || scene.equals("dialog") || scene.equals("veil");
        if (!over || !settings) content(scene);
        settings = over || scene.equals("night") || scene.equals("quick");
        root.post(() -> {
            if (scene.equals("panel")) panel();
            if (scene.equals("dialog") || scene.equals("quick")) dialog(false);
            if (scene.equals("veil")) dialog(true);
            Log.i("ScreenDemo", "scene=" + scene);
        });
    }

    private void content(String scene) {
        boolean day = scene.equals("day");
        screen = day ? 0xFFF5F6FA : 0xFF000000;
        card = day ? 0xFFE8EAF0 : 0xFF22252E;
        text = day ? 0xFF0A1532 : 0xD9FFFFFF;
        note = day ? 0x990A1532 : 0x99FFFFFF;
        off = day ? 0xFFDCDFE8 : 0xFF2C303A;
        root = new FrameLayout(this);
        root.setBackgroundColor(screen);
        root.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        setContentView(root);
        if (scene.equals("ru")) russian();
        else if (scene.equals("scroll")) list();
        else if (scene.equals("color")) colors();
        else settings();
    }

    private GradientDrawable shape(int color, int r) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(r);
        return d;
    }

    private TextView label(FrameLayout at, String s, int x, int y, int w, int h, int px, int color, int gravity) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px);
        t.setTextColor(color);
        t.setGravity(gravity);
        t.setIncludeFontPadding(false);
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(w, h);
        p.leftMargin = x;
        p.topMargin = y;
        at.addView(t, p);
        return t;
    }

    private static final int WRAP = FrameLayout.LayoutParams.WRAP_CONTENT, LEFT = Gravity.START | Gravity.CENTER_VERTICAL;

    private TextView button(FrameLayout at, String s, int x, int y, int w, int h, int px, boolean on) {
        TextView t = label(at, s, x, y, w, h, px, on ? Color.WHITE : text, Gravity.CENTER);
        t.setBackground(shape(on ? 0xFF0078D4 : off, 14));
        t.setClickable(true);
        t.setSelected(on);
        return t;
    }

    private void paint(TextView t, boolean on) {
        t.setBackground(shape(on ? 0xFF0078D4 : off, 14));
        t.setTextColor(on ? Color.WHITE : text);
        t.setSelected(on);
    }

    private FrameLayout box(FrameLayout at, int x, int y, int w, int h, int color, int r) {
        FrameLayout f = new FrameLayout(this);
        f.setBackground(shape(color, r));
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(w, h);
        p.leftMargin = x;
        p.topMargin = y;
        at.addView(f, p);
        return f;
    }

    private void toggle(FrameLayout at, int x, int y, boolean on) {
        box(at, x, y, 84, 44, on ? 0xFF0078D4 : off, 22);
        box(at, on ? x + 44 : x + 4, y + 4, 36, 36, Color.WHITE, 18);
    }

    private void settings() {
        label(root, "车辆设置", 60, 40, WRAP, WRAP, 44, text, LEFT).setTypeface(Typeface.DEFAULT_BOLD);
        label(root, "ADiGO 2.0", 1660, 48, WRAP, WRAP, 28, note, LEFT);
        String[] menu = {"座椅", "灯光", "空调", "显示", "声音", "蓝牙", "驾驶", "系统"};
        for (int i = 0; i < menu.length; i++) {
            TextView t = button(root, menu[i], 60, 130 + i * 104, 260, 88, 32, i == 0);
            if (i == 0) tab = t;
            t.setOnClickListener(v -> { paint(tab, false); tab = t; paint(tab, true); });
        }
        FrameLayout a = box(root, 360, 130, 740, 880, card, 20);
        String[][] rows = {{"座椅加热", "已连接"}, {"座椅通风", ""}, {"智能座椅通风加热", "未连接"}, {"锁车自动关窗", "已开启"}, {"自动除雾", ""}, {"Wi-Fi 5 GHz", "Подключено"}};
        for (int i = 0; i < rows.length; i++) {
            int y = 30 + i * 138;
            label(a, rows[i][0], 36, y, WRAP, WRAP, 32, text, LEFT);
            if (!rows[i][1].isEmpty()) label(a, rows[i][1], 36, y + 50, WRAP, WRAP, 24, note, LEFT);
            toggle(a, 620, y + 8, i % 2 == 0);
            View line = new View(this);
            line.setBackgroundColor(0x1AFFFFFF);
            FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(668, 1);
            p.leftMargin = 36;
            p.topMargin = y + 108;
            a.addView(line, p);
        }
        FrameLayout b = box(root, 1140, 130, 720, 420, card, 20);
        label(b, "驾驶模式", 36, 30, WRAP, WRAP, 32, text, LEFT);
        String[] mode = {"经济", "舒适", "运动"};
        for (int i = 0; i < 3; i++) button(b, mode[i], 36 + i * 220, 90, 208, 80, 30, i == 1);
        label(b, "座椅按摩", 36, 210, WRAP, WRAP, 32, text, LEFT);
        String[] level = {"关闭", "低", "中", "高"};
        for (int i = 0; i < 4; i++) button(b, level[i], 36 + i * 120, 270, 108, 72, 28, i == 2);
        FrameLayout c = box(root, 1140, 590, 720, 420, card, 20);
        String[] tight = {"迎宾灯语", "开门预警", "氛围灯", "后视镜"};
        for (int i = 0; i < 4; i++) button(c, tight[i], 30 + i * 168, 40, 156, 120, 30, false);
        label(c, "胎压", 36, 210, WRAP, WRAP, 28, note, LEFT);
        label(c, "里程", 200, 210, WRAP, WRAP, 28, note, LEFT);
        label(c, "音量", 300, 210, WRAP, WRAP, 28, note, LEFT);
        label(c, "恢复出厂设置", 36, 310, 648, 72, 30, 0xFF4DA3E8, Gravity.CENTER);
    }

    /** Отдельное окно справа поверх экрана: оба окна видны системе сразу. */
    private void panel() {
        FrameLayout p = new FrameLayout(this);
        p.setBackground(shape(0xFF30343F, 0));
        label(p, "空调", 40, 40, WRAP, WRAP, 40, Color.WHITE, LEFT);
        label(p, "温度", 40, 130, WRAP, WRAP, 30, 0x99FFFFFF, LEFT);
        button(p, "自动", 40, 200, 200, 80, 30, true);
        button(p, "内循环", 260, 200, 200, 80, 30, false);
        label(p, "风量", 40, 330, WRAP, WRAP, 30, 0x99FFFFFF, LEFT);
        panel = new PopupWindow(p, 640, 1080, false);
        panel.setClippingEnabled(false);
        panel.showAtLocation(root, Gravity.NO_GRAVITY, 1280, 0);
    }

    /** Диалог с затемнением: небольшой или во весь экран с прозрачными краями. */
    private void dialog(boolean full) {
        dialog = new Dialog(this, android.R.style.Theme_Translucent_NoTitleBar);
        FrameLayout d = new FrameLayout(this);
        FrameLayout k = box(d, full ? 560 : 0, full ? 320 : 0, 800, 440, 0xFF22252E, 28);
        label(k, "提示", 40, 40, 720, 60, 40, Color.WHITE, Gravity.CENTER);
        label(k, "恢复出厂设置", 40, 150, 720, 60, 30, 0x99FFFFFF, Gravity.CENTER);
        button(k, "取消", 60, 310, 320, 88, 32, false);
        button(k, "确定", 420, 310, 320, 88, 32, true);
        dialog.setContentView(d);
        Window w = dialog.getWindow();
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        w.setDimAmount(0.6f);
        w.setLayout(full ? -1 : 800, full ? -1 : 440);
        dialog.show();
    }

    private void russian() {
        label(root, "Настройки автомобиля", 60, 40, WRAP, WRAP, 44, text, LEFT);
        String[] menu = {"Сиденья", "Свет", "Climate", "Wi-Fi 5", "Звук 12", "Bluetooth"};
        for (int i = 0; i < menu.length; i++) button(root, menu[i], 60, 130 + i * 104, 260, 88, 32, i == 0);
        label(root, "Запас хода 412 км • 78 % • 21,5 °C", 400, 140, WRAP, WRAP, 32, text, LEFT);
    }

    private void list() {
        String[] names = {"座椅加热", "座椅通风", "座椅按摩", "灯光", "空调", "显示", "声音", "蓝牙", "网络", "车辆", "驾驶", "系统", "车窗", "天窗", "后视镜", "胎压"};
        ScrollView s = new ScrollView(this);
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < 32; i++) {
            FrameLayout f = new FrameLayout(this);
            f.setBackground(shape(card, 16));
            label(f, names[i % names.length], 40, 30, WRAP, WRAP, 32, text, LEFT);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, 100);
            p.setMargins(60, 10, 60, 10);
            l.addView(f, p);
        }
        s.addView(l);
        root.addView(s, new FrameLayout.LayoutParams(-1, -1));
    }

    /** Непростые фоны: переход цвета, зелёная кнопка Toyota, светлая карточка на тёмном экране. */
    private void colors() {
        FrameLayout g = box(root, 100, 100, 800, 200, 0, 24);
        g.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{0xFF0B3C6F, 0xFF1E8FCB}));
        label(g, "充电", 40, 70, WRAP, WRAP, 44, Color.WHITE, LEFT);
        label(g, "座椅按摩", 420, 76, WRAP, WRAP, 32, Color.WHITE, LEFT);
        TextView t = button(root, "自动大灯", 100, 360, 360, 100, 34, true);
        t.setBackground(shape(0xFF06A190, 50));
        FrameLayout w = box(root, 100, 520, 800, 200, 0xFFF0F2F6, 24);
        label(w, "导航音量", 40, 60, WRAP, WRAP, 36, 0xFF0A1532, LEFT);
        label(w, "推荐", 600, 66, WRAP, WRAP, 28, 0xFFD0382B, LEFT);
        label(root, "关闭", 1100, 120, 90, 56, 30, 0x4DFFFFFF, Gravity.CENTER).setEnabled(false);
        label(root, "锁车自动关窗", 1100, 240, 190, 40, 30, Color.WHITE, LEFT);
        label(root, "智能座椅通风加热", 1100, 320, 250, 80, 30, Color.WHITE, LEFT);
        label(root, "主题模式", 1100, 460, WRAP, WRAP, 40, Color.WHITE, LEFT);
        label(root, "主题模式", 1400, 460, WRAP, WRAP, 40, Color.WHITE, LEFT).setTypeface(Typeface.DEFAULT_BOLD);
    }
}
