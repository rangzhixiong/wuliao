package com.anzuo.app;

import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 首次启动的披露页：不可拒绝，所以不做成授权勾选（U111 / D48） */
public class ScreenDisclose {

    public static View build(final MainActivity a) {
        LinearLayout c = UI.col(a);
        c.setPadding(UI.dp(a, 22), UI.dp(a, 40), UI.dp(a, 22), UI.dp(a, 24));

        c.addView(a.logo(56, true), UI.lp(UI.dp(a, 56), UI.dp(a, 56)));
        UI.space(c, a, 18);

        c.addView(UI.bold(a, "开网之前，先说清楚一件事", 22f, UI.TEXT));
        UI.space(c, a, 10);
        c.addView(UI.tv(a, "这个应用没有服务器。你手机里的账本，来自别人手机里的账本。"
                + "所以它也必须替别人做一点事——否则谁都连不上。", 14f, 0xFFC3D2E6));

        UI.space(c, a, 22);

        LinearLayout card = UI.card(a, 18);
        card.addView(UI.bold(a, "它会做什么", 15f, UI.TEXT));
        UI.space(card, a, 10);
        bullet(card, a, "在你插上充电线、并且连着 WiFi 的时候，替附近的邻居转发加密的控制面消息。");
        bullet(card, a, "每天上限 50 MB。按现在的规模，实际每天 1~5 MB——大约等于发 30 条微信。");
        bullet(card, a, "看不到你转发的内容，也不把任何内容存到磁盘上。");
        bullet(card, a, "通知栏会一直显示：正在为几位邻居转发、今天用了多少。");
        c.addView(card, UI.mt(-1, -2, 12, a));

        UI.space(c, a, 12);

        LinearLayout off = UI.card(a, 18);
        off.setBackground(UI.box(0xFF2A1E1E, 18, UI.alpha(UI.AMBER, 0.45f), 1, a));
        off.addView(UI.bold(a, "没有关闭开关", 15f, UI.AMBER));
        UI.space(off, a, 8);
        off.addView(UI.tv(off, "拔掉充电线、断开 WiFi，它就自动停——这两件事你本来就在做。"
                + "除此之外没有设置项：能退出它的只有卸载。", 13f, 0xFFE0CDB0));
        c.addView(off, UI.mt(-1, -2, 12, a));

        UI.space(c, a, 14);

        TextView fine = UI.tv(a, "如果不接受这一点，请在这一步就卸载。装完之后不会有第二次询问。",
                12f, UI.MUTED);
        fine.setGravity(Gravity.CENTER);
        c.addView(fine);

        UI.space(c, a, 26);

        TextView ok = UI.button(a, "我知道了", UI.BLUE, 0xFFFFFFFF);
        UI.press(ok, new Runnable() {
            public void run() {
                a.store.setDisclosed();
                if (a.st.account != null) a.go("login");
                else a.go("welcome");
            }
        });
        c.addView(ok);

        UI.space(c, a, 10);
        TextView scan = UI.ghost(a, "我已经拿到别人的码，先扫码入链", UI.BLUE);
        UI.press(scan, new Runnable() {
            public void run() {
                a.store.setDisclosed();
                a.scan();
            }
        });
        c.addView(scan);

        return a.scroll(c);
    }

    static void bullet(LinearLayout parent, MainActivity a, String text) {
        LinearLayout r = UI.row(a);
        r.setGravity(Gravity.TOP);
        TextView dot = UI.tv(a, "·", 14f, UI.BLUE);
        dot.setTypeface(Typeface.MONOSPACE);
        r.addView(dot);
        TextView t = UI.tv(a, text, 13f, 0xFFC3D2E6);
        t.setPadding(UI.dp(a, 6), 0, 0, 0);
        r.addView(t, UI.lpW(0, 1f));
        r.setPadding(0, UI.dp(a, 4), 0, UI.dp(a, 4));
        parent.addView(r);
    }
}
