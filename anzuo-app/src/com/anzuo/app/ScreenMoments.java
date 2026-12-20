package com.anzuo.app;

import android.graphics.Bitmap;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.util.List;

/**
 * 朋友圈：写给好友看的广播。
 *
 * 存法是「每个好友各存一份」——你发一次，N 个好友各拿到一份副本，
 * 所以在谁的手机上都删不掉别人的那一份（im_sim.py 里算过这个代价）。
 */
public class ScreenMoments {

    static boolean composing;
    static String draft = "";

    public static View build(final MainActivity a) {
        LinearLayout c = UI.col(a);
        c.setPadding(UI.dp(a, 16), UI.dp(a, 12), UI.dp(a, 16), UI.dp(a, 16));

        LinearLayout head = UI.row(a);
        TextView back = UI.tv(a, "‹ 返回", 15f, UI.BLUE);
        back.setPadding(0, UI.dp(a, 2), UI.dp(a, 12), UI.dp(a, 2));
        UI.press(back, new Runnable() {
            public void run() {
                a.onBackPressed();
            }
        });
        head.addView(back);
        head.addView(UI.bold(a, "朋友圈", 19f, UI.TEXT), UI.lpW(0, 1f));
        TextView b = UI.button(a, composing ? "取消" : "发一条",
                composing ? UI.CARD2 : UI.BLUE, composing ? UI.TEXT : 0xFFFFFFFF);
        if (composing) b.setBackground(UI.box(UI.CARD2, 14, UI.LINE, 1, a));
        b.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f);
        b.setPadding(UI.dp(a, 14), UI.dp(a, 9), UI.dp(a, 14), UI.dp(a, 9));
        UI.press(b, new Runnable() {
            public void run() {
                composing = !composing;
                if (!composing) {
                    draft = "";
                    a.momentMedia.clear();
                }
                a.go("moments");
            }
        });
        head.addView(b);
        c.addView(head);
        UI.space(c, a, 12);

        if (composing) c.addView(compose(a), UI.mt(-1, -2, 0, a));

        if (a.chats == null) {
            c.addView(UI.tv(a, "还没有账号", 13f, UI.MUTED));
            return c;
        }
        List<Chat.Post> ps = a.chats.posts();
        if (ps.isEmpty() && !composing) {
            LinearLayout empty = UI.card(a, 18);
            empty.addView(UI.bold(a, "这里还没有内容", 16f, UI.TEXT));
            UI.space(empty, a, 8);
            empty.addView(UI.tv(empty, "朋友圈只发给好友，而且不存在服务器上——"
                    + "你发的内容会各存一份在好友的手机里。\n\n"
                    + "也正因为如此：好友没连着时看不到你刚发的，等他上线才会同步过去。", 12.5f, UI.MUTED));
            c.addView(empty);
            return c;
        }

        for (Chat.Post p : ps) c.addView(post(a, p), UI.mt(-1, -2, 10, a));
        return c;
    }

    static View compose(final MainActivity a) {
        LinearLayout card = UI.card(a, 14);
        card.addView(UI.bold(a, a.st.account == null ? "我" : a.st.account.name, 14f, UI.TEXT), UI.mt(-1, -2, 0, a));
        UI.space(card, a, 8);

        final EditText in = a.input("这一刻的想法…", false);
        in.setText(draft);
        in.setMinLines(3);
        card.addView(in);

        // 已选的图：一张一张摆出来，点一下删掉。选图时看不到自己挑了什么，
        // 是九宫格最容易出错的地方——发出去才发现多了或少了一张。
        if (!a.momentMedia.isEmpty()) {
            UI.space(card, a, 10);
            card.addView(picked(a, in));
        }

        UI.space(card, a, 8);
        LinearLayout row = UI.row(a);
        int n = a.momentMedia.size();
        String label = n == 0 ? "＋ 图片" : "已选 " + n + "/" + Chat.MAX_POST_IMAGES + " 张";
        TextView pick = ScreenChat.chip(a, label, n >= Chat.MAX_POST_IMAGES ? UI.MUTED : UI.BLUE);
        UI.press(pick, new Runnable() {
            public void run() {
                draft = in.getText().toString();
                a.pickMomentImages();
            }
        });
        row.addView(pick);
        row.addView(new View(a), UI.lpW(0, 1f));

        TextView pub = UI.button(a, "发布", UI.BLUE, 0xFFFFFFFF);
        pub.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f);
        pub.setPadding(UI.dp(a, 16), UI.dp(a, 9), UI.dp(a, 16), UI.dp(a, 9));
        UI.press(pub, new Runnable() {
            public void run() {
                String t = in.getText().toString().trim();
                if (t.isEmpty() && a.momentMedia.isEmpty()) {
                    a.toast("写点什么，或者配几张图");
                    return;
                }
                Chat.Post p = a.comm.post(t, a.momentMedia);
                if (p == null) {
                    a.toast("发布失败");
                    return;
                }
                composing = false;
                draft = "";
                a.momentMedia.clear();
                a.go("moments");
            }
        });
        row.addView(pub);
        card.addView(row);

        if (a.comm.onlineCount() == 0) {
            UI.space(card, a, 8);
            card.addView(UI.tv(card, "现在没有好友连接：这条会存在你手机上，等他们上线时再送过去。",
                    11f, UI.AMBER));
        }
        return card;
    }

    /** 待发图缩略图：3 列，点一下从这一条里删掉 */
    static View picked(final MainActivity a, final EditText in) {
        LinearLayout box = UI.col(a);
        int gap = UI.dp(a, 4);
        int cols = 3;
        int cell = (contentWidth(a) - gap * (cols - 1)) / cols;
        LinearLayout row = null;
        for (int i = 0; i < a.momentMedia.size(); i++) {
            if (i % cols == 0) {
                row = UI.row(a);
                row.setGravity(Gravity.TOP);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                if (i > 0) lp.topMargin = gap;
                box.addView(row, lp);
            }
            final File f = a.momentMedia.get(i);
            Bitmap bm = ScreenChat.decode(f, 320);
            if (bm == null) continue;
            ImageView iv = new ImageView(a);
            iv.setScaleType(ImageView.ScaleType.FIT_XY);
            iv.setImageDrawable(new Pic(bm, 0.08f));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(cell, cell);
            lp.rightMargin = (i % cols == cols - 1) ? 0 : gap;
            iv.setLayoutParams(lp);
            UI.press(iv, new Runnable() {
                public void run() {
                    draft = in.getText().toString();
                    a.momentMedia.remove(f);
                    a.go("moments");
                }
            });
            row.addView(iv);
        }
        UI.space(box, a, 6);
        box.addView(UI.tv(box, "点缩略图可以删掉", 11f, UI.MUTED));
        return box;
    }

    /** 卡片里能用的宽度：屏幕宽 - 页面左右各 16 - 卡片左右各 14 */
    static int contentWidth(MainActivity a) {
        return a.getResources().getDisplayMetrics().widthPixels - UI.dp(a, 60);
    }

    /** 九宫格缩略图缓存：一张 360px 的位图约 0.5 MB，18 张够翻两屏 */
    private static final java.util.LinkedHashMap<String, Bitmap> THUMBS =
            new java.util.LinkedHashMap<String, Bitmap>(8, 0.75f, true) {
                protected boolean removeEldestEntry(java.util.Map.Entry<String, Bitmap> e) {
                    return size() > 18;
                }
            };

    static Bitmap thumb(File f, String hash) {
        if (f == null || !f.exists()) return null;
        synchronized (THUMBS) {
            Bitmap b = THUMBS.get(hash);
            if (b != null && !b.isRecycled()) return b;
        }
        Bitmap b = ScreenChat.decode(f, 360);
        if (b != null) {
            synchronized (THUMBS) {
                THUMBS.put(hash, b);
            }
        }
        return b;
    }

    static View post(MainActivity a, Chat.Post p) {
        LinearLayout card = UI.card(a, 14);
        LinearLayout head = UI.row(a);
        Chat.Friend f = a.chats.friend(p.author);
        Chat.Friend fake = f;
        if (fake == null) {
            fake = new Chat.Friend();
            fake.id = p.author;
            fake.name = p.name == null || p.name.isEmpty() ? "好友" : p.name;
        }
        head.addView(ScreenChats.avatar(a, fake, 38));
        LinearLayout who = UI.col(a);
        who.setPadding(UI.dp(a, 10), 0, 0, 0);
        String nm = f != null ? f.display() : fake.name;
        who.addView(UI.bold(a, nm, 14.5f, p.author.equals(a.comm.myId) ? UI.BLUE : UI.TEXT));
        who.addView(UI.tv(a, ScreenChats.ago(p.ts), 10.5f, UI.MUTED));
        head.addView(who, UI.lpW(0, 1f));
        if (p.author.equals(a.comm.myId)) head.addView(UI.chip(a, "我", UI.BLUE));
        card.addView(head);

        if (!p.text.isEmpty()) {
            UI.space(card, a, 10);
            card.addView(UI.tv(card, p.text, 14f, UI.TEXT));
        }
        if (p.hasMedia()) {
            UI.space(card, a, 10);
            card.addView(grid(a, p));
        }
        return card;
    }

    /**
     * 九宫格（最多 9 张，和微信一样）。
     *
     * 列数不是「有几张排几张」，而是照微信的规矩：
     *   1 张     大图，按原比例，最多占 62% 宽
     *   2 / 4 张 两列（4 张正好 2×2，不会出现 3+1 的残行）
     *   3 张以上 三列
     *
     * 一张都没到的也要占位：整块空白会让人以为这条根本没配图，
     * 而灰格子在，就知道「图在路上」。
     */
    static View grid(final MainActivity a, final Chat.Post p) {
        LinearLayout box = UI.col(a);
        int n = p.mediaCount();
        int gap = UI.dp(a, 4);
        int W = contentWidth(a);

        if (n == 1) {
            File f = a.comm.media == null ? null : a.comm.media.file(p.hashAt(0));
            Bitmap bm = f == null ? null : ScreenChat.decode(f, 900);
            if (bm == null) {
                box.addView(placeholder(a, W / 3, W / 3, p, 0, false));
                box.addView(UI.tv(box, fileState(a, p.hashAt(0)), 12f, UI.MUTED), UI.mt(-1, -2, 6, a));
                return box;
            }
            // 单图别拉成方块：竖图竖着、横图横着，高宽都在 [0.75, 1.35] 之间夹住
            float ar = bm.getWidth() / (float) Math.max(1, bm.getHeight());
            int w = Math.round(W * 0.62f);
            int h = Math.round(w / Math.max(0.75f, Math.min(1.35f, ar)));
            ImageView iv = new ImageView(a);
            iv.setScaleType(ImageView.ScaleType.FIT_XY);
            iv.setImageDrawable(new Pic(bm, 0.06f));
            iv.setLayoutParams(new LinearLayout.LayoutParams(w, h));
            final File ff = f;
            UI.press(iv, new Runnable() {
                public void run() {
                    ScreenMedia.show(a, ff, false);
                }
            });
            box.addView(iv);
            return box;
        }

        int cols = (n == 2 || n == 4) ? 2 : 3;
        int cell = (W - gap * (cols - 1)) / cols;
        int missing = 0;
        LinearLayout row = null;
        for (int i = 0; i < n; i++) {
            if (i % cols == 0) {
                row = UI.row(a);
                row.setGravity(Gravity.TOP);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                if (i > 0) lp.topMargin = gap;
                box.addView(row, lp);
            }
            String h = p.hashAt(i);
            File f = a.comm.media == null ? null : a.comm.media.file(h);
            Bitmap bm = thumb(f, h);
            View v;
            if (bm != null) {
                ImageView iv = new ImageView(a);
                iv.setScaleType(ImageView.ScaleType.FIT_XY);
                iv.setImageDrawable(new Pic(bm, 0.08f));
                final File ff = f;
                UI.press(iv, new Runnable() {
                    public void run() {
                        ScreenMedia.show(a, ff, false);
                    }
                });
                v = iv;
            } else {
                missing++;
                v = placeholder(a, cell, cell, p, i, true);
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(cell, cell);
            lp.rightMargin = (i % cols == cols - 1) ? 0 : gap;
            v.setLayoutParams(lp);
            row.addView(v);
        }
        if (missing > 0) {
            UI.space(box, a, 6);
            box.addView(UI.tv(box, "还有 " + missing + " 张在等对方上线（会自动补齐）", 11.5f, UI.MUTED));
        }
        return box;
    }

    /** 还没到的图：灰格子 + 百分比，比一整块空白诚实 */
    static View placeholder(MainActivity a, int w, int h, Chat.Post p, int index, boolean small) {
        String hash = p.hashAt(index);
        int pg = a.comm.progress(hash);
        String label = pg > 0 ? pg + "%" : "…";
        TextView t = UI.tv(a, label, small ? 11f : 13f, UI.MUTED);
        t.setGravity(Gravity.CENTER);
        t.setBackground(UI.box(UI.CARD2, 8, a));
        t.setLayoutParams(new LinearLayout.LayoutParams(w, h));
        return t;
    }

    /**
     * 一份媒体现在的状态，说人话。
     *
     * progress 的三个返回值各有含义，不能都压成一个百分数：
     *   100        有了
     *   1 ~ 99     真在收，数字会动
     *   0          一块都还没来（对方此刻不在线，或者连接刚断）
     *   -2         对方明确回过 NOF：他那儿也没这份文件了
     */
    static String fileState(MainActivity a, String hash) {
        int pg = a.comm.progress(hash);
        if (pg == 100) return "已收到";
        if (pg == -2) return "这张图对方也已经没有了（媒体只保留 90 天）";
        if (pg <= 0) return "图片等待接收 · 对方上线后会自动补齐";
        return "图片接收中 " + pg + "%";
    }
}
