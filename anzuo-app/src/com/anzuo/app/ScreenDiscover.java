package com.anzuo.app;

import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 发现：朋友圈和资讯的入口。
 *
 * 为什么要把这两个从底部栏挪上来：底部四个位置是「我每天必用」的功能，
 * 朋友圈和资讯是「想起来才看」的。平级会让每次打开应用都要在五个
 * 同等权重的东西里挑，而其中两个一天也用不上一次。
 */
public class ScreenDiscover {

    public static View build(final MainActivity a) {
        LinearLayout c = UI.col(a);
        c.setPadding(UI.dp(a, 16), UI.dp(a, 12), UI.dp(a, 16), UI.dp(a, 16));

        LinearLayout head = UI.col(a);
        head.addView(UI.bold(a, "发现", 21f, UI.TEXT));
        head.addView(UI.tv(a, "朋友圈和资讯都在这里", 11.5f, UI.MUTED), UI.mt(-1, -2, 2, a));
        c.addView(head);
        UI.space(c, a, 16);

        int posts = 0;
        long latest = 0;
        if (a.chats != null) {
            java.util.List<Chat.Post> ps = a.chats.posts();
            posts = ps.size();
            for (Chat.Post p : ps) if (p.ts > latest) latest = p.ts;
        }
        c.addView(entry(a, "朋友圈",
                posts == 0 ? "还没有动态，发一条试试" : (posts + " 条动态 · 最近 " + ScreenHome.ago(latest)),
                "moments", 0xFF7ED957), UI.mt(-1, -2, 0, a));

        UI.space(c, a, 10);
        c.addView(entry(a, "资讯", "链高 #" + Wire.height(a.evs) + " · 本地账本",
                "feed", UI.BLUE), UI.mt(-1, -2, 0, a));

        UI.space(c, a, 10);
        c.addView(entry(a, "我的码", "让别人扫你，加好友并同步账本",
                "share", 0xFFFFB84D), UI.mt(-1, -2, 0, a));

        UI.space(c, a, 18);
        c.addView(UI.tv(a, "没有推荐、没有热搜、没有「猜你喜欢」——"
                + "这两页的内容全部来自你的好友和你自己这台手机。", 11.5f, UI.MUTED));
        return c;
    }

    static View entry(final MainActivity a, String title, String sub,
                      final String screen, int color) {
        LinearLayout card = UI.row(a);
        card.setBackground(UI.box(UI.CARD, 16, UI.LINE, 1, a));
        card.setPadding(UI.dp(a, 16), UI.dp(a, 15), UI.dp(a, 16), UI.dp(a, 15));

        TextView ic = UI.tv(a, title.substring(0, 1), 17f, 0xFFFFFFFF);
        ic.setGravity(Gravity.CENTER);
        ic.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                android.graphics.Typeface.NORMAL));
        ic.setBackground(UI.box(color, UI.dp(a, 13), a));
        card.addView(ic, UI.lp(UI.dp(a, 44), UI.dp(a, 44)));

        LinearLayout col = UI.col(a);
        col.setPadding(UI.dp(a, 14), 0, 0, 0);
        col.addView(UI.bold(a, title, 16f, UI.TEXT));
        col.addView(UI.tv(a, sub, 12f, UI.MUTED), UI.mt(-1, -2, 3, a));
        card.addView(col, UI.lpW(0, 1f));

        card.addView(UI.tv(a, "›", 22f, UI.MUTED));

        UI.press(card, new Runnable() {
            public void run() {
                a.go(screen);
            }
        });
        return card;
    }
}
