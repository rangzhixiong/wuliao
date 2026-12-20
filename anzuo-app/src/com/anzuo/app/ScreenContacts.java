package com.anzuo.app;

import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 通讯录：好友就是全部社交关系。
 *
 * 和「消息」页的区别：消息页按最近说话时间排（谁刚找过我），
 * 通讯录按名字排（我要找某个人）。同一个数据，两种排序，用途不同。
 */
public class ScreenContacts {

    public static View build(final MainActivity a) {
        LinearLayout c = UI.col(a);
        c.setPadding(UI.dp(a, 16), UI.dp(a, 12), UI.dp(a, 16), UI.dp(a, 16));

        List<Chat.Friend> fs = a.chats == null
                ? new ArrayList<Chat.Friend>()
                : new ArrayList<Chat.Friend>(a.chats.friends());

        LinearLayout head = UI.row(a);
        LinearLayout ht = UI.col(a);
        ht.addView(UI.bold(a, "通讯录", 21f, UI.TEXT));
        int online = a.comm.onlineCount();
        ht.addView(UI.tv(a, fs.isEmpty() ? "还没有好友"
                        : (fs.size() + " 位好友" + (online > 0 ? " · " + online + " 位已连接" : "")),
                11.5f, UI.MUTED), UI.mt(-1, -2, 2, a));
        // 合计一行在这里的作用是「对账」：一个好友几百 KB 时看不出问题，
        // 三个人加起来几十 MB，就说明某条连接在反复重发，值得点进去看。
        long total = a.chats == null ? 0 : a.chats.totalRx();
        if (total > 0) {
            ht.addView(UI.tv(a, "他们发来合计 " + Traffic.fmt(total), 10.5f, UI.MUTED),
                    UI.mt(-1, -2, 2, a));
        }
        head.addView(ht, UI.lpW(0, 1f));

        TextView add = ScreenChats.smallBtn(a, "加好友", UI.BLUE, 0xFFFFFFFF);
        UI.press(add, new Runnable() {
            public void run() {
                a.scan();
            }
        });
        head.addView(add);
        c.addView(head);
        UI.space(c, a, 14);

        // 有人要加我：一条醒目入口，点开逐条「同意 / 拒绝」。
        // 不自动加是有意的——同意就等于把对方公钥写进好友表，此后他发什么我都收。
        final int nReq = a.comm.pendingRequests();
        if (nReq > 0) {
            LinearLayout bar = UI.row(a);
            bar.setBackground(UI.box(UI.CARD, 14, UI.BLUE, 1, a));
            bar.setPadding(UI.dp(a, 12), UI.dp(a, 11), UI.dp(a, 12), UI.dp(a, 11));
            LinearLayout bc = UI.col(a);
            bc.addView(UI.bold(a, "新的朋友 · " + nReq + " 条请求", 14.5f, UI.BLUE));
            bc.addView(UI.tv(a, "你点了同意才会成为好友", 10.5f, UI.MUTED));
            bar.addView(bc, UI.lpW(0, 1f));
            TextView look = ScreenChats.smallBtn(a, "查看", UI.BLUE, 0xFFFFFFFF);
            UI.press(look, new Runnable() {
                public void run() {
                    a.showRequests();
                }
            });
            bar.addView(look);
            c.addView(bar, UI.mt(-1, -2, 10, a));
        }

        // 我发出、还没被答复的请求：留在通讯录里可见，别让人以为「扫完什么都没发生」
        List<Req> sent = Req.sentWaiting();
        for (Req r : sent) {
            LinearLayout card = UI.row(a);
            card.setBackground(UI.box(UI.CARD2, 14, a));
            card.setPadding(UI.dp(a, 12), UI.dp(a, 10), UI.dp(a, 12), UI.dp(a, 10));
            LinearLayout col = UI.col(a);
            String nm = (r.name == null || r.name.isEmpty()) ? Chat.placeholderName(r.id) : r.name;
            col.addView(UI.bold(a, nm, 14.5f, UI.TEXT));
            col.addView(UI.tv(a, "等待对方确认 · 账号 " + Crypto.shortId(r.id), 10.5f, UI.MUTED));
            card.addView(col, UI.lpW(0, 1f));
            c.addView(card, UI.mt(-1, -2, 8, a));
        }

        if (fs.isEmpty()) {
            LinearLayout empty = UI.card(a, 18);
            empty.addView(UI.bold(a, "通讯录是空的", 16f, UI.TEXT));
            UI.space(empty, a, 8);
            empty.addView(UI.tv(empty, "这里没有手机号、没有云端通讯录——好友只能当面加："
                    + "一个人打开「我的码」，另一个人扫一下，**对方点「同意」**才算加上。\n\n"
                    + "两个人都够不到彼此时（各自在运营商网络后面），只要都连着一台桥，"
                    + "请求会自动经桥送过去，不必在同一个 WiFi。\n\n"
                    + "加完之后会自动写一份加密副本到链上。换手机时先用 6 个词恢复账号，"
                    + "入链之后通讯录就回来了；万一链上那份也被清掉了，扫一位老好友的码也能把关系接回来。",
                    12.5f, UI.MUTED));
            UI.space(empty, a, 14);

            LinearLayout btns = UI.row(a);
            TextView mine = UI.button(a, "出示我的码", UI.BLUE, 0xFFFFFFFF);
            UI.press(mine, new Runnable() {
                public void run() {
                    a.share();
                }
            });
            btns.addView(mine, UI.lpW(0, 1f));

            LinearLayout.LayoutParams sp = UI.lpW(0, 1f);
            sp.leftMargin = UI.dp(a, 10);
            TextView scan = UI.button(a, "扫对方的码", UI.CARD2, UI.TEXT, UI.LINE);
            UI.press(scan, new Runnable() {
                public void run() {
                    a.scan();
                }
            });
            btns.addView(scan, sp);
            empty.addView(btns);

            c.addView(empty);
            return c;
        }

        // 按名字排。用 Collator 而不是 String.compareTo：
        // 后者按 UTF-16 码位排，中文会得到一堆看起来随机的顺序。
        // 排序用的是 display()，所以改了备注，位置也跟着变——符合直觉。
        final Collator collator = Collator.getInstance(Locale.CHINA);
        Collections.sort(fs, new Comparator<Chat.Friend>() {
            public int compare(Chat.Friend x, Chat.Friend y) {
                return collator.compare(x.display(), y.display());
            }
        });

        for (Chat.Friend f : fs) c.addView(row(a, f), UI.mt(-1, -2, 7, a));

        UI.space(c, a, 16);
        // 这一行是数字的说明书：没有它，「收 1.2 MB」会被当成「我们聊了多少」
        c.addView(UI.tv(a, "「收」是对方发给你的累计流量，从加上好友那天开始数；"
                + "你自己发的不算在这里。清零在长按菜单里。", 11f, UI.MUTED));
        UI.space(c, a, 8);
        // 这一行可点：它是「通讯录到底有没有离开这台手机」的唯一凭据，
        // 光写一句「已备份」没法自证，点开能看到链上有几条、能不能真取回来（D69）
        TextView dir = UI.tv(a, dirLine(a), 11f, UI.MUTED);
        UI.press(dir, new Runnable() {
            public void run() {
                a.dirMenu();
            }
        });
        c.addView(dir);
        return c;
    }

    /**
     * 通讯录在链上的状态（D69）。
     *
     * 这三句话对应三种真实情况，不能合并成一句「已备份」：
     *  · 发过，而且本机没有未发布的改动 → 说清什么时候发的
     *  · 改过但还没发（没连接、或者还在 20 秒去抖里）→ 明确说「待写入」，
     *    否则用户以为改完备注就安全了
     *  · 从没发过 → 说明触发条件，不制造「云端自动同步」的错觉
     */
    static String dirLine(MainActivity a) {
        if (a.chats == null) return "";
        long ts = a.chats.dirTs();
        long now = System.currentTimeMillis();
        if (a.chats.dirDirty()) {
            return ts > 0
                    ? "通讯录有改动，下次连接会重新加密写入链上（上次 " + DirBox.ago(ts, now) + "）。"
                    : "通讯录还没上链——连上任意一位好友时会自动写一份加密副本。";
        }
        if (ts > 0) {
            return "已加密备份在链上 · " + DirBox.ago(ts, now) + "写入。"
                    + "换手机时先入链，再用同一句 6 个词就能取回。";
        }
        return "通讯录还没上链——连上任意一位好友时会自动写一份加密副本。";
    }

    static View row(final MainActivity a, final Chat.Friend f) {
        LinearLayout card = UI.row(a);
        card.setBackground(UI.box(UI.CARD, 14, UI.LINE, 1, a));
        card.setPadding(UI.dp(a, 12), UI.dp(a, 10), UI.dp(a, 12), UI.dp(a, 10));

        card.addView(ScreenChats.avatar(a, f, 40));

        LinearLayout col = UI.col(a);
        col.setPadding(UI.dp(a, 12), 0, 0, 0);
        col.addView(UI.bold(a, f.display(), 15f, UI.TEXT));
        // 副标题：完整 ID 始终显示；有备注时再把对方自己的昵称带出来，避免「这个人是谁」
        String sub = f.subName().isEmpty()
                ? f.id
                : "昵称 " + f.subName() + " · " + f.id;
        col.addView(UI.mono(a, sub, 10.5f, UI.MUTED), UI.mt(-1, -2, 2, a));
        card.addView(col, UI.lpW(0, 1f));

        boolean on = a.comm.online(f.id);
        // 和聊天页同一套语义：只有「真收到过他经桥发来的帧」才敢说「经桥可达」，
        // 光连着桥只能算「有中继」（桥未必够得到他）。
        boolean confirmed = !on && a.comm.relayConfirmed(f.id);
        boolean hasRelay = !on && a.comm.relayAvailable();
        LinearLayout right = UI.col(a);
        right.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        right.addView(UI.chip(a, on ? "已连接" : (confirmed ? "经桥可达" : (hasRelay ? "有中继" : "未连接")),
                on ? UI.GREEN : (confirmed ? UI.BLUE : (hasRelay ? UI.AMBER : UI.MUTED))));
        // 只显示「他发给你的」——这是会花你流量的那一半。
        // 自己发出去多少不用在这里看：那笔账记在对方手机的同一张表里。
        TextView rx = UI.mono(a, Traffic.line(f.rx), 10f,
                Traffic.heavy(f.rx) ? UI.AMBER : UI.MUTED);
        rx.setGravity(Gravity.RIGHT);
        rx.setPadding(0, UI.dp(a, 3), 0, 0);
        right.addView(rx);
        // 关键：right 必须 WRAP 宽度。UI.col 默认 MATCH_PARENT 宽，在水平 card 里
        // 不传 LayoutParams 会被拉伸成横条——「已连接/未连接」chip 横跨整屏就是它。
        card.addView(right, UI.lp(-2, -2));

        UI.press(card, new Runnable() {
            public void run() {
                a.openChat(f.id);
            }
        });
        UI.longPress(card, new Runnable() {
            public void run() {
                a.friendMenu(f.id);
            }
        });
        return card;
    }
}
