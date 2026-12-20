package com.anzuo.app;

import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.util.List;

/** 会话列表：这是打开应用的第一页 */
public class ScreenChats {

    public static View build(final MainActivity a) {
        LinearLayout c = UI.col(a);
        c.setPadding(UI.dp(a, 16), UI.dp(a, 12), UI.dp(a, 16), UI.dp(a, 16));

        LinearLayout head = UI.row(a);
        LinearLayout ht = UI.col(a);
        ht.addView(UI.bold(a, "消息", 21f, UI.TEXT));
        int online = a.comm.onlineCount();
        // 「已连接」而不是「在线」：只能观测到连接，观测不到对面那台手机的状态
        ht.addView(UI.tv(a, online > 0 ? (online + " 位好友已连接") : "暂无好友连接", 11.5f,
                online > 0 ? UI.GREEN : UI.MUTED), UI.mt(-1, -2, 2, a));
        head.addView(ht, UI.lpW(0, 1f));

        // 一对入口：「我的码」是出示给人扫，「扫码」是我去扫别人。
        // 之前「我的码」藏在「资讯」页的账本信息下面，用户找不到，所以提到首页右上角。
        TextView mine = smallBtn(a, "我的码", UI.BLUE, 0xFFFFFFFF);
        UI.press(mine, new Runnable() {
            public void run() {
                a.share();
            }
        });
        head.addView(mine);

        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-2, -2);
        sp.leftMargin = UI.dp(a, 6);
        TextView add = smallBtn(a, "扫码", UI.CARD2, UI.TEXT);
        UI.press(add, new Runnable() {
            public void run() {
                a.scan();
            }
        });
        head.addView(add, sp);
        c.addView(head);

        UI.space(c, a, 14);

        if (a.chats == null) {
            c.addView(UI.tv(a, "还没有账号", 13f, UI.MUTED));
            return c;
        }

        List<Chat.Friend> fs = a.chats.friends();
        if (fs.isEmpty()) {
            LinearLayout empty = UI.card(a, 18);
            empty.addView(UI.bold(a, "还没有好友", 16f, UI.TEXT));
            UI.space(empty, a, 8);
            empty.addView(UI.tv(a, "这个应用没有服务器，好友只能当面加：一个人打开「我的码」，"
                    + "另一个人扫一下，账本和好友关系一次到位。\n\n"
                    + "重装或换机也走这条路：先输入 6 个词找回账号，再扫一位好友的码——"
                    + "他会把你们之间的聊天记录和发过的朋友圈一起传回来。"
                    + "消息都是签过名的，他只能转交，改不了内容。", 12.5f, UI.MUTED));
            UI.space(empty, a, 14);
            LinearLayout pair = UI.row(a);
            TextView b = UI.button(a, "出示我的码", UI.BLUE, 0xFFFFFFFF);
            UI.press(b, new Runnable() {
                public void run() {
                    a.share();
                }
            });
            pair.addView(b, UI.lpW(0, 1f));
            LinearLayout.LayoutParams pp = UI.lpW(0, 1f);
            pp.leftMargin = UI.dp(a, 8);
            TextView b2 = UI.button(a, "扫对方的码", UI.CARD2, UI.TEXT, UI.LINE);
            UI.press(b2, new Runnable() {
                public void run() {
                    a.scan();
                }
            });
            pair.addView(b2, pp);
            empty.addView(pair);
            c.addView(empty);
            return c;
        }

        // 有消息的排前面，其次按最近联系人
        java.util.Collections.sort(fs, new java.util.Comparator<Chat.Friend>() {
            public int compare(Chat.Friend x, Chat.Friend y) {
                long tx = lastTs(a, x.id), ty = lastTs(a, y.id);
                if (tx != ty) return tx > ty ? -1 : 1;
                return y.lastSeen > x.lastSeen ? 1 : -1;
            }
        });

        for (Chat.Friend f : fs) c.addView(row(a, f), UI.mt(-1, -2, 8, a));
        return c;
    }

    /** 顶栏小按钮：字号与内边距都比常规按钮小一号，两枚并排也放得下 */
    static TextView smallBtn(MainActivity a, String text, int bg, int fg) {
        TextView t = bg == UI.CARD2 ? UI.button(a, text, bg, fg, UI.LINE) : UI.button(a, text, bg, fg);
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f);
        t.setPadding(UI.dp(a, 11), UI.dp(a, 8), UI.dp(a, 11), UI.dp(a, 8));
        return t;
    }

    static long lastTs(MainActivity a, String peer) {
        List<Chat.Msg> l = a.chats.list(peer);
        return l.isEmpty() ? 0 : l.get(l.size() - 1).ts;
    }

    static View row(final MainActivity a, final Chat.Friend f) {
        LinearLayout card = UI.row(a);
        card.setBackground(UI.box(UI.CARD, 16, UI.LINE, 1, a));
        card.setPadding(UI.dp(a, 12), UI.dp(a, 11), UI.dp(a, 12), UI.dp(a, 11));

        card.addView(avatar(a, f, 42));
        LinearLayout col = UI.col(a);
        col.setPadding(UI.dp(a, 11), 0, 0, 0);

        LinearLayout top = UI.row(a);
        top.addView(UI.bold(a, f.display(), 15f, UI.TEXT), UI.lpW(0, 1f));
        List<Chat.Msg> l = a.chats.list(f.id);
        long ts = l.isEmpty() ? f.lastSeen : l.get(l.size() - 1).ts;
        top.addView(UI.tv(a, ago(ts), 10.5f, UI.MUTED));
        col.addView(top);

        LinearLayout bot = UI.row(a);
        TextView pv = UI.tv(a, l.isEmpty() ? "打个招呼吧" : Chat.preview(l.get(l.size() - 1)),
                12.5f, UI.MUTED);
        pv.setMaxLines(1);
        pv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        bot.addView(pv, UI.lpW(0, 1f));
        int un = a.chats.unread(f.id);
        if (un > 0) bot.addView(UI.chip(a, un > 99 ? "99+" : ("" + un), UI.RED));
        col.addView(bot, UI.mt(-1, -2, 3, a));

        card.addView(col, UI.lpW(0, 1f));

        if (a.comm.online(f.id)) {
            View dot = new View(a);
            dot.setBackground(UI.box(UI.GREEN, 99, a));
            LinearLayout.LayoutParams dp = new LinearLayout.LayoutParams(UI.dp(a, 8), UI.dp(a, 8));
            dot.setLayoutParams(dp);
            card.addView(dot);
        }

        UI.press(card, new Runnable() {
            public void run() {
                a.openChat(f.id);
            }
        });
        // 长按：改备注 / 删除。列表里最自然的入口，不用进会话
        UI.longPress(card, new Runnable() {
            public void run() {
                a.friendMenu(f.id);
            }
        });
        return card;
    }

    /**
     * 头像：有图就显示图，没有图用名字首字造一个稳定的色块（D71）。
     *
     * 图的来源是内容寻址的媒体库：好友换头像时推的是一个哈希，
     * 字节走 GETF/FIL 分块，到了就自动出现在这里。所以「头像」和
     * 「图片消息」其实共用一条通道，只是多了一个版本号防乱序。
     */
    static View avatar(MainActivity a, Chat.Friend f, int sizeDp) {
        if (f == null) return avatarOf(a, "", "?", "", sizeDp);
        // 「我」不在自己的通讯录里，头像存在通信层
        if (a.comm != null && f.id != null && f.id.equals(a.comm.myId)) return myAvatar(a, sizeDp);
        return avatarOf(a, f.id, f.display(), f.avatar, sizeDp);
    }

    /** 我自己的头像：聊天里自己那一侧、朋友圈里我的帖子都用它 */
    static View myAvatar(MainActivity a, int sizeDp) {
        String h = a.comm == null ? "" : a.comm.avatarHash();
        String nm = (a.comm == null || a.comm.myName == null || a.comm.myName.isEmpty())
                ? "我" : a.comm.myName;
        String id = a.comm == null ? "" : a.comm.myId;
        return avatarOf(a, id, nm, h, sizeDp);
    }

    static View avatarOf(MainActivity a, String id, String name, String hash, int sizeDp) {
        int px = UI.dp(a, sizeDp);
        File f = (hash == null || hash.isEmpty() || a.comm == null || a.comm.media == null)
                ? null : a.comm.media.file(hash);
        Bitmap bm = f == null ? null : Pic.bitmap(f, hash);
        if (bm != null) {
            ImageView iv = new ImageView(a);
            // FIT_XY：让 Drawable 精确铺满这个方块，再由 Pic 自己做中心裁切
            iv.setScaleType(ImageView.ScaleType.FIT_XY);
            iv.setImageDrawable(new Pic(bm, true));
            iv.setLayoutParams(new LinearLayout.LayoutParams(px, px));
            return iv;
        }
        TextView t = UI.tv(a, Avatar.letter(name), sizeDp * 0.42f, 0xFFFFFFFF);
        t.setGravity(Gravity.CENTER);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setBackground(UI.box(Avatar.color(id), sizeDp / 2, a));
        t.setLayoutParams(new LinearLayout.LayoutParams(px, px));
        return t;
    }

    static String ago(long t) {
        if (t <= 0) return "";
        long d = System.currentTimeMillis() - t;
        long m = d / 60000;
        if (m < 1) return "刚刚";
        if (m < 60) return m + " 分钟前";
        long h = m / 60;
        if (h < 24) return h + " 小时前";
        return (h / 24) + " 天前";
    }
}
