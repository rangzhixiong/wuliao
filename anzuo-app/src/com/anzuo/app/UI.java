package com.anzuo.app;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 轻量 UI 工具：不依赖任何第三方库，全部用系统控件拼装 */
public class UI {

    public static final int BG      = 0xFF0B1220;
    public static final int CARD    = 0xFF141E33;
    public static final int CARD2   = 0xFF1B2740;
    public static final int TEXT    = 0xFFE8EEF7;
    public static final int MUTED   = 0xFF8FA3BF;
    public static final int BLUE    = 0xFF2E8BFF;
    public static final int GREEN   = 0xFF7ED957;
    public static final int RED     = 0xFFFF5A5F;
    public static final int AMBER   = 0xFFFFB84D;
    public static final int PURPLE  = 0xFF9B8CFF;
    public static final int LINE    = 0xFF23324D;

    public static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    public static GradientDrawable box(int fill, float radiusDp, Context c) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(c, radiusDp));
        return d;
    }

    public static GradientDrawable box(int fill, float radiusDp, int stroke, float strokeDp, Context c) {
        GradientDrawable d = box(fill, radiusDp, c);
        d.setStroke(dp(c, strokeDp), stroke);
        return d;
    }

    public static TextView tv(Context c, String s, float sp, int color) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setLineSpacing(dp(c, 5), 1f);
        return t;
    }

    // 便捷重载：允许直接传容器，自动取其 Context
    public static TextView tv(View v, String s, float sp, int color) {
        return tv(v.getContext(), s, sp, color);
    }

    public static TextView bold(View v, String s, float sp, int color) {
        return bold(v.getContext(), s, sp, color);
    }

    public static TextView mono(View v, String s, float sp, int color) {
        return mono(v.getContext(), s, sp, color);
    }

    public static TextView chip(View v, String s, int color) {
        return chip(v.getContext(), s, color);
    }

    public static TextView bold(Context c, String s, float sp, int color) {
        TextView t = tv(c, s, sp, color);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    public static TextView mono(Context c, String s, float sp, int color) {
        TextView t = tv(c, s, sp, color);
        t.setTypeface(Typeface.MONOSPACE);
        return t;
    }

    public static LinearLayout col(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return l;
    }

    public static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        l.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return l;
    }

    public static LinearLayout card(Context c, float padDp) {
        LinearLayout l = col(c);
        l.setBackground(box(CARD, 18, LINE, 1, c));
        int p = dp(c, padDp);
        l.setPadding(p, p, p, p);
        return l;
    }

    public static void space(LinearLayout parent, Context c, float dp) {
        View v = new View(c);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(c, dp)));
        parent.addView(v);
    }

    public static LinearLayout.LayoutParams lp(int w, int h) {
        return new LinearLayout.LayoutParams(w, h);
    }

    public static LinearLayout.LayoutParams lpW(int w, float weight) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.weight = weight;
        return p;
    }

    public static LinearLayout.LayoutParams mt(int w, int h, int topDp, Context c) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.topMargin = dp(c, topDp);
        return p;
    }

    /** 标签胶囊 */
    public static TextView chip(Context c, String s, int color) {
        TextView t = tv(c, s, 12f, color);
        t.setPadding(dp(c, 9), dp(c, 4), dp(c, 9), dp(c, 4));
        t.setBackground(box(blend(color, BG, 0.82f), 999, color, 0.8f, c));
        return t;
    }

    /** 主按钮 */
    public static TextView button(Context c, String s, int bg, int fg) {
        TextView t = tv(c, s, 15f, fg);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(c, 18), dp(c, 14), dp(c, 18), dp(c, 14));
        t.setBackground(box(bg, 14, c));
        return t;
    }

    public static TextView button(Context c, String s, int bg, int fg, int stroke) {
        TextView t = tv(c, s, 15f, fg);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(c, 18), dp(c, 14), dp(c, 18), dp(c, 14));
        t.setBackground(box(bg, 14, stroke, 1, c));
        return t;
    }

    public static TextView ghost(Context c, String s, int fg) {
        return button(c, s, 0x00000000, fg, LINE);
    }

    public static void press(View v, final Runnable r) {
        v.setOnClickListener(new View.OnClickListener() {
            public void onClick(View x) {
                r.run();
            }
        });
    }

    /** 长按：列表行的第二个动作（点进去是聊天，长按是改备注） */
    public static void longPress(View v, final Runnable r) {
        v.setOnLongClickListener(new View.OnLongClickListener() {
            public boolean onLongClick(View x) {
                r.run();
                return true;      // 消费掉，别再触发单击
            }
        });
    }

    /** 颜色混合：a 为前景色，ratio 越大越接近 a */
    public static int blend(int a, int b, float ratio) {
        int ar = (a >> 16) & 0xFF, ag = (a >> 8) & 0xFF, ab = a & 0xFF;
        int br = (b >> 16) & 0xFF, bg = (b >> 8) & 0xFF, bb = b & 0xFF;
        int r = (int) (ar * (1 - ratio) + br * ratio);
        int g = (int) (ag * (1 - ratio) + bg * ratio);
        int bl = (int) (ab * (1 - ratio) + bb * ratio);
        return Color.rgb(r, g, bl);
    }

    public static int alpha(int color, float a) {
        return (Math.round(a * 255) << 24) | (color & 0x00FFFFFF);
    }

    public static GradientDrawable grad(Context c) {
        GradientDrawable d = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{0xFF11203A, 0xFF0B1220});
        return d;
    }
}
