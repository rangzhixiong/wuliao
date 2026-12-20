package com.anzuo.app;

import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 内容详情：正文 + 判定 + 评论 */
public class ScreenDetail {

    public static View build(final MainActivity a, final Model.Content x) {
        final LinearLayout c = UI.col(a);
        c.setPadding(UI.dp(a, 16), UI.dp(a, 12), UI.dp(a, 16), UI.dp(a, 24));

        TextView back = UI.tv(a, "‹ 返回", 15f, UI.BLUE);
        back.setPadding(0, UI.dp(a, 4), 0, UI.dp(a, 10));
        UI.press(back, new Runnable() {
            public void run() {
                a.onBackPressed();
            }
        });
        c.addView(back);

        LinearLayout top = UI.row(a);
        top.addView(UI.chip(a, Model.LABELS[x.label], Model.LABEL_COLORS[x.label]));
        top.addView(new View(a), UI.lpW(0, 1f));
        top.addView(UI.tv(a, ScreenHome.ago(x.time), 11f, 0xFF6B82A6));
        c.addView(top);

        TextView title = UI.bold(a, x.title, 21f, UI.TEXT);
        title.setLayoutParams(UI.mt(-1, -2, 12, a));
        c.addView(title);

        TextView meta = UI.tv(a, x.source + " · 已入库，永久保留", 12f, UI.MUTED);
        meta.setLayoutParams(UI.mt(-1, -2, 8, a));
        c.addView(meta);

        LinearLayout bodyCard = UI.card(a, 16);
        bodyCard.addView(UI.tv(a, x.body, 14f, 0xFFD3DEEC));
        bodyCard.setLayoutParams(UI.mt(-1, -2, 14, a));
        c.addView(bodyCard);

        // —— 判定 ——
        UI.space(c, a, 14);
        LinearLayout vote = UI.card(a, 16);
        vote.addView(UI.bold(a, "本条的可信度判定", 15f, UI.TEXT));
        UI.space(vote, a, 6);

        int answered = x.answered();
        TextView stat = UI.tv(vote, "抽样 " + x.sample + " 人 · 已应答 " + answered
                + " · 一致率 " + (answered == 0 ? "—" : Math.round(x.confirm * 100f / answered) + "%"), 12f, UI.MUTED);
        vote.addView(stat);

        UI.space(vote, a, 10);

        if (x.caught) {
            LinearLayout btns = UI.row(a);
            btns.addView(btn(a, "确认", UI.GREEN, 0, x, a, c), UI.lpW(0, 1f));
            LinearLayout.LayoutParams p1 = UI.lpW(0, 1f);
            p1.leftMargin = UI.dp(a, 8);
            btns.addView(btn(a, "存疑", UI.AMBER, 1, x, a, c), p1);
            LinearLayout.LayoutParams p2 = UI.lpW(0, 1f);
            p2.leftMargin = UI.dp(a, 8);
            btns.addView(btn(a, "反驳", UI.RED, 2, x, a, c), p2);
            vote.addView(btns);

            if (x.myVote >= 0) {
                TextView mine = UI.tv(vote, "你已判定：" + new String[]{"确认", "存疑", "反驳"}[x.myVote]
                        + "（截止前可改，票绑定账号而不是设备）", 11f, UI.GREEN);
                mine.setLayoutParams(UI.mt(-1, -2, 9, a));
                vote.addView(mine);
            }
        } else {
            TextView no = UI.tv(vote, "你的账号不在本条的 20% 抽样里，只能查看与评论。", 12f, UI.MUTED);
            vote.addView(no);
        }

        UI.space(vote, a, 12);
        boolean pass = answered > 0 && (x.confirm * 1f / answered) >= 0.80f && answered >= Math.ceil(x.sample * 0.20);
        TextView th = UI.tv(vote, "阈值：应答者中 80% 一致 且 应答数 ≥ 样本的 20%（本条需 "
                + (int) Math.ceil(x.sample * 0.20) + " 票）", 11f, UI.MUTED);
        vote.addView(th);
        TextView res = UI.tv(vote, pass ? "已达成 → 标签将全网更新" : "未达成 → 保持当前标签并继续积累标注",
                12f, pass ? UI.GREEN : UI.AMBER);
        res.setLayoutParams(UI.mt(-1, -2, 6, a));
        vote.addView(res);

        c.addView(vote, UI.mt(-1, -2, 12, a));

        // —— 评论 ——
        UI.space(c, a, 16);
        TextView ch = UI.bold(a, "评论 · " + x.list.size(), 15f, UI.TEXT);
        c.addView(ch);

        for (Model.Comment cm : x.list) {
            LinearLayout card = UI.card(a, 13);
            LinearLayout h = UI.row(a);
            h.addView(UI.bold(a, cm.author, 13f, UI.TEXT), UI.lpW(0, 1f));
            h.addView(UI.tv(a, ScreenHome.ago(cm.time), 11f, 0xFF6B82A6));
            card.addView(h);
            TextView t = UI.tv(a, cm.text, 13f, 0xFFC3D2E6);
            t.setLayoutParams(UI.mt(-1, -2, 6, a));
            card.addView(t);
            TextView g = UI.tv(card, "有用 " + cm.agree, 11f, UI.GREEN);
            g.setLayoutParams(UI.mt(-1, -2, 6, a));
            card.addView(g);
            card.setLayoutParams(UI.mt(-1, -2, 8, a));
            c.addView(card);
        }

        UI.space(c, a, 10);
        final EditText input = a.input("说点什么。评论不会改变历史，只会叠加标注。", false);
        c.addView(input);

        TextView send = UI.button(a, "发表评论", UI.CARD2, UI.TEXT, UI.LINE);
        send.setLayoutParams(UI.mt(-1, -2, 8, a));
        UI.press(send, new Runnable() {
            public void run() {
                String t = input.getText().toString().trim();
                if (t.isEmpty()) return;
                a.hideKeyboard();
                a.comment(x, t);
                Model.Content fresh = a.find(x.id);
                a.goDetail(fresh == null ? x : fresh);
            }
        });
        c.addView(send);

        return a.scroll(c);
    }

    static View btn(final MainActivity a, final String label, int color, final int vote,
                    final Model.Content x, final MainActivity act, final LinearLayout root) {
        TextView t = UI.tv(a, label, 14f, color);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, UI.dp(a, 13), 0, UI.dp(a, 13));
        t.setBackground(UI.box(UI.blend(color, UI.BG, 0.86f), 12, color, 1, a));
        UI.press(t, new Runnable() {
            public void run() {
                if (x.myVote == vote) {
                    a.toast("你已经投过这一项了");
                    return;
                }
                a.vote(x, vote);
                Model.Content fresh = a.find(x.id);
                a.goDetail(fresh == null ? x : fresh);
            }
        });
        return t;
    }
}
