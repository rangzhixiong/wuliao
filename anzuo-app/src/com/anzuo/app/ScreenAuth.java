package com.anzuo.app;

import android.graphics.Typeface;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Random;

/** 欢迎 / 注册 / 校验 / 登录 */
public class ScreenAuth {

    static String pendingPhrase = null;
    static int[] verifyIdx = null;

    public static View welcome(final MainActivity a) {
        LinearLayout c = UI.col(a);
        c.setPadding(UI.dp(a, 24), UI.dp(a, 36), UI.dp(a, 24), UI.dp(a, 24));

        c.addView(a.logo(112, true), UI.lp(UI.dp(a, 112), UI.dp(a, 112)));
        UI.space(c, a, 22);

        TextView t = UI.bold(a, "无聊", 34f, UI.TEXT);
        c.addView(t);
        TextView sub = UI.tv(a, "一个没有后台服务器的新阅读器", 15f, UI.MUTED);
        sub.setLayoutParams(UI.mt(-1, -2, 6, a));
        c.addView(sub);

        UI.space(c, a, 30);

        String[][] rows = {
                {"内容碎片化存储", "每条资讯被打散存在各个 App 里，没有中心机房可以关掉它"},
                {"历史永不删除", "只追加、不改写；真假都留着，靠标注而不是删除来纠正"},
                {"五档可信度标签", "由被抽中的用户共同判定：多方证实 / 单一来源 / 存在争议 / 已被反驳 / 信息不足"},
        };
        for (String[] r : rows) {
            LinearLayout card = UI.card(a, 14);
            TextView h = UI.bold(a, r[0], 15f, UI.TEXT);
            card.addView(h);
            TextView d = UI.tv(a, r[1], 13f, UI.MUTED);
            d.setLayoutParams(UI.mt(-1, -2, 5, a));
            card.addView(d);
            card.setLayoutParams(UI.mt(-1, -2, 10, a));
            c.addView(card);
        }

        UI.space(c, a, 26);

        TextView reg = UI.button(a, "创建新账号", UI.BLUE, 0xFFFFFFFF);
        UI.press(reg, new Runnable() {
            public void run() {
                a.go("register");
            }
        });
        c.addView(reg, UI.lp(-1, -2));

        TextView log = UI.ghost(a, "我已有账号 · 用 6 个词恢复", UI.TEXT);
        log.setLayoutParams(UI.mt(-1, -2, 10, a));
        UI.press(log, new Runnable() {
            public void run() {
                a.go("login");
            }
        });
        c.addView(log);

        // 入链的唯一入口：先拿账本，再谈账号
        UI.space(c, a, 18);
        LinearLayout joinCard = UI.card(a, 14);
        joinCard.setBackground(UI.box(0xFF13253F, 14, UI.alpha(UI.BLUE, 0.4f), 1, a));
        joinCard.addView(UI.bold(a, "第一次用？先扫别人的码", 14f, UI.TEXT));
        UI.space(joinCard, a, 6);
        joinCard.addView(UI.tv(joinCard, "没有服务器，账本只能从别人的手机里拿。"
                + "扫一下就在链上了，之后注册的账号直接落在这条链上。", 12f, 0xFFB9CBE4));
        UI.space(joinCard, a, 10);
        TextView sj = UI.button(a, "扫码入链", UI.CARD2, UI.TEXT, UI.LINE);
        UI.press(sj, new Runnable() {
            public void run() {
                a.scan();
            }
        });
        joinCard.addView(sj);
        UI.space(joinCard, a, 6);
        joinCard.addView(UI.tv(joinCard, "本机链高 #" + Wire.height(a.evs), 11f, UI.MUTED));
        c.addView(joinCard, UI.mt(-1, -2, 10, a));

        UI.space(c, a, 22);
        TextView foot = UI.tv(a, "免费注册 · 不限账号数 · 不做身份验证\n短语是唯一凭据，丢失或泄露由你自己负责", 12f, 0xFF607089);
        foot.setGravity(Gravity.CENTER);
        c.addView(foot);

        return a.scroll(c);
    }

    public static View register(final MainActivity a, final String phrase) {
        pendingPhrase = phrase;
        verifyIdx = null;

        LinearLayout c = UI.col(a);
        c.setPadding(UI.dp(a, 20), UI.dp(a, 20), UI.dp(a, 20), UI.dp(a, 24));

        c.addView(a.topBar("创建账号", "取消", new Runnable() {
            public void run() {
                a.go("welcome");
            }
        }));

        TextView h = UI.bold(a, "这是你的账号短语", 20f, UI.TEXT);
        h.setPadding(UI.dp(a, 2), UI.dp(a, 8), 0, 0);
        c.addView(h);

        TextView note = UI.tv(a, "6 个词，共 66 位熵。这 6 个词就是账号本身——换手机时输入同样的 6 个词就能回来，"
                + "没有找回、没有客服、不能修改。", 13f, UI.MUTED);
        note.setLayoutParams(UI.mt(-1, -2, 6, a));
        c.addView(note);

        UI.space(c, a, 14);

        LinearLayout card = UI.card(a, 18);
        String[] w = phrase.split(" ");
        LinearLayout r1 = UI.row(a);
        LinearLayout r2 = UI.row(a);
        for (int i = 0; i < 6; i++) {
            LinearLayout cell = UI.col(a);
            cell.setGravity(Gravity.CENTER);
            TextView num = UI.tv(a, String.valueOf(i + 1), 11f, 0xFF6B82A6);
            TextView word = UI.mono(a, w[i], 17f, UI.TEXT);
            cell.addView(num);
            cell.addView(word);
            (i < 3 ? r1 : r2).addView(cell, UI.lpW(0, 1f));
        }
        card.addView(r1);
        card.addView(r2, UI.mt(-1, -2, 14, a));
        c.addView(card);

        UI.space(c, a, 12);
        TextView warn = UI.tv(a, "只显示这一次。建议抄在纸上，不要截图、不要存相册。", 12f, UI.AMBER);
        c.addView(warn);

        UI.space(c, a, 18);

        TextView nh = UI.tv(a, "昵称（可留空）", 13f, UI.MUTED);
        c.addView(nh);
        final EditText nick = a.input("例如：海风", false);
        nick.setSingleLine(true);
        nick.setInputType(InputType.TYPE_CLASS_TEXT);
        nick.setLayoutParams(UI.mt(-1, -2, 7, a));
        c.addView(nick);

        UI.space(c, a, 20);

        TextView btn = UI.button(a, "我已抄写，开始校验", UI.BLUE, 0xFFFFFFFF);
        UI.press(btn, new Runnable() {
            public void run() {
                a.hideKeyboard();
                a.setView(verify(a, phrase, nick.getText().toString()));
            }
        });
        c.addView(btn);

        return a.scroll(c);
    }

    public static View verify(final MainActivity a, final String phrase, final String nick) {
        String[] w = phrase.split(" ");
        if (verifyIdx == null) {
            Random r = new Random();
            int i = r.nextInt(6);
            int j = r.nextInt(6);
            while (j == i) j = r.nextInt(6);
            verifyIdx = new int[]{i, j};
        }

        LinearLayout c = UI.col(a);
        c.setPadding(UI.dp(a, 20), UI.dp(a, 20), UI.dp(a, 20), UI.dp(a, 24));
        c.addView(a.topBar("校验短语", null, null));

        TextView h = UI.bold(a, "证明你确实抄下来了", 20f, UI.TEXT);
        h.setPadding(UI.dp(a, 2), UI.dp(a, 8), 0, 0);
        c.addView(h);
        TextView note = UI.tv(a, "随机抽 2 个词。不做这一步，三年后会有大约一半的人弄丢账号。", 13f, UI.MUTED);
        note.setLayoutParams(UI.mt(-1, -2, 6, a));
        c.addView(note);

        UI.space(c, a, 22);

        final EditText e1 = a.input("第 " + (verifyIdx[0] + 1) + " 个词", true);
        final EditText e2 = a.input("第 " + (verifyIdx[1] + 1) + " 个词", true);
        e1.setSingleLine(true);
        e2.setSingleLine(true);
        c.addView(e1);
        e2.setLayoutParams(UI.mt(-1, -2, 10, a));
        c.addView(e2);

        final TextView err = UI.tv(a, "", 13f, UI.RED);
        err.setLayoutParams(UI.mt(-1, -2, 10, a));
        c.addView(err);

        UI.space(c, a, 8);

        TextView btn = UI.button(a, "完成注册", UI.BLUE, 0xFFFFFFFF);
        UI.press(btn, new Runnable() {
            public void run() {
                String v1 = Crypto.normalize(e1.getText().toString());
                String v2 = Crypto.normalize(e2.getText().toString());
                String want1 = phrase.split(" ")[verifyIdx[0]];
                String want2 = phrase.split(" ")[verifyIdx[1]];
                if (v1.equals(want1) && v2.equals(want2)) {
                    a.hideKeyboard();
                    verifyIdx = null;
                    a.createAccount(phrase, nick);
                    a.toast("账号已创建，本地已保存加密信封");
                } else {
                    err.setText("对不上。再看一眼纸上的第 " + (verifyIdx[0] + 1) + " 和第 " + (verifyIdx[1] + 1) + " 个词。");
                }
            }
        });
        c.addView(btn);

        TextView back = UI.ghost(a, "返回看短语", UI.TEXT);
        back.setLayoutParams(UI.mt(-1, -2, 10, a));
        UI.press(back, new Runnable() {
            public void run() {
                a.setView(register(a, phrase));
            }
        });
        c.addView(back);

        return a.scroll(c);
    }

    public static View login(final MainActivity a) {
        LinearLayout c = UI.col(a);
        c.setPadding(UI.dp(a, 20), UI.dp(a, 20), UI.dp(a, 20), UI.dp(a, 24));

        c.addView(a.topBar("登录", null, null));

        // ---------------- 这台设备上什么都没有：恢复，而不是「登录失败」 ----------------
        //
        // 以前这里一进来就判断 st.account == null 然后只给一个「创建新账号」，
        // 于是卸载重装 / 换手机的人永远看不到输入短语的地方——
        // 而短语恰恰是唯一能把账号找回来的东西。这不是权限问题，是把路堵死了。
        if (a.st.account == null) {
            TextView h = UI.bold(a, "在新设备上恢复账号", 20f, UI.TEXT);
            h.setPadding(UI.dp(a, 2), UI.dp(a, 8), 0, 0);
            c.addView(h);
            c.addView(UI.tv(a, "输入你抄下来的那 6 个词。账号不存在任何服务器上，"
                    + "它就是这 6 个词——同一句话在每台设备上算出来的都是同一个账号。", 12.5f, UI.MUTED),
                    UI.mt(-1, -2, 6, a));

            UI.space(c, a, 14);

            // 链：没有账本就看不到以前的内容与好友，所以先给一个扫码入口。
            // 不强制：短语本身就能登进来，链可以之后再补。
            int hgt = Wire.height(a.evs);
            LinearLayout chain = UI.card(a, 14);
            chain.setBackground(UI.box(0xFF13253F, 14, UI.alpha(UI.BLUE, 0.4f), 1, a));
            chain.addView(UI.bold(a, hgt > 0 ? "本机已有账本" : "还没入链", 14f, UI.TEXT));
            UI.space(chain, a, 5);
            chain.addView(UI.tv(chain, hgt > 0
                    ? "链高 #" + hgt + "。恢复之后，链上属于你的记录会自动认回来，"
                      + "包括你那份加密的通讯录——只要链上有。"
                    : "没有服务器，账本只能从别人的手机里拿。扫一下就能先拿到链，再登录；"
                      + "也可以先登录、之后在「我的码」里补。\n"
                      + "通讯录是加密写在链上的：入链 + 这 6 个词，好友列表就跟着回来了。",
                    11.5f, 0xFFB9CBE4));
            UI.space(chain, a, 9);
            TextView sc = UI.button(a, hgt > 0 ? "再入一次链" : "先扫码入链（可选）", UI.CARD2, UI.TEXT, UI.LINE);
            UI.press(sc, new Runnable() {
                public void run() {
                    a.scan();
                }
            });
            chain.addView(sc);
            c.addView(chain, UI.mt(-1, -2, 12, a));

            UI.space(c, a, 18);

            TextView label = UI.tv(a, "6 个词", 13f, UI.MUTED);
            c.addView(label);
            final EditText e = a.input("word word word word word word", true);
            e.setSingleLine(false);
            e.setLayoutParams(UI.mt(-1, -2, 7, a));
            c.addView(e);

            TextView nl = UI.tv(a, "昵称（可留空）", 13f, UI.MUTED);
            nl.setLayoutParams(UI.mt(-1, -2, 12, a));
            c.addView(nl);
            final EditText nick = a.input("恢复后想让人怎么叫你", false);
            nick.setSingleLine(true);
            nick.setLayoutParams(UI.mt(-1, -2, 7, a));
            c.addView(nick);

            final TextView msg = UI.tv(a, "", 12.5f, UI.AMBER);
            msg.setLayoutParams(UI.mt(-1, -2, 10, a));
            c.addView(msg);

            TextView ok = UI.button(a, "恢复并进入", UI.BLUE, 0xFFFFFFFF);
            ok.setLayoutParams(UI.mt(-1, -2, 10, a));
            UI.press(ok, new Runnable() {
                public void run() {
                    long now = System.currentTimeMillis();
                    long lock = a.store.lockUntil();
                    if (now < lock) {
                        msg.setText("尝试次数过多，还需等待 " + ((lock - now + 999) / 1000) + " 秒。");
                        return;
                    }
                    a.hideKeyboard();
                    String p = e.getText().toString();
                    if (a.restore(p, nick.getText().toString())) {
                        a.store.onSuccess();
                        a.heartbeat();
                        String unk = MainActivity.unknownWords(p);
                        a.toast(unk.isEmpty()
                                ? ("已恢复 · " + Crypto.shortId(a.st.account.id))
                                : ("已恢复 · " + Crypto.shortId(a.st.account.id) + "（" + unk + " 不在词表，拼错就是新账号）"));
                        a.go("home");
                    } else {
                        // 格式错的不要计入退避次数：那是手滑，不是猜密码
                        if (!MainActivity.validPhrase(p)) {
                            msg.setText(a.lastAuthError);
                        } else {
                            a.store.onFail();
                            msg.setText(a.lastAuthError + "（第 " + a.store.failCount() + " 次失败）");
                        }
                    }
                }
            });
            c.addView(ok);

            UI.space(c, a, 22);
            TextView foot = UI.tv(a, "恢复出来的是「这 6 个词」对应的账号。"
                    + "如果这 6 个词从来没用过，你会得到一个全新的账号——不是找回。", 11f, UI.MUTED);
            c.addView(foot);

            UI.space(c, a, 14);
            TextView neu = UI.ghost(a, "还没有账号？创建一个", UI.TEXT);
            UI.press(neu, new Runnable() {
                public void run() {
                    a.go("register");
                }
            });
            c.addView(neu);

            return a.scroll(c);
        }

        Model.Account acc = a.st.account;

        LinearLayout card = UI.card(a, 18);
        LinearLayout head = UI.row(a);
        head.addView(a.logo(46, true), UI.lp(UI.dp(a, 46), UI.dp(a, 46)));
        LinearLayout info = UI.col(a);
        info.setPadding(UI.dp(a, 12), 0, 0, 0);
        info.addView(UI.bold(a, acc.name, 17f, UI.TEXT));
        info.addView(UI.mono(a, Crypto.shortId(acc.id), 12f, UI.MUTED));
        head.addView(info, UI.lpW(0, 1f));
        card.addView(head);

        UI.space(c, a, 0);
        c.addView(card, UI.mt(-1, -2, 6, a));

        UI.space(c, a, 16);
        TextView t1 = UI.tv(a, "这台设备上已经保存了加密的种子（seed），可以直接进入；"
                + "要在别的设备上登录，输入同样的 6 个词即可。", 13f, UI.MUTED);
        c.addView(t1);

        if (!acc.derived) {
            // 旧版本建的账号：种子是随机的，只被短语加密存在本机。
            // 不说明这一点，用户会以为换个手机输 6 个词就能回来——那时候已经晚了。
            TextView old = UI.tv(a, "注意：这个账号是旧版本创建的（种子随机生成，短语只用来加密它）。"
                    + "短语只能在「还存着这份数据」的设备上解开，卸载或换机之后就找不回来了。", 12f, UI.AMBER);
            old.setLayoutParams(UI.mt(-1, -2, 9, a));
            c.addView(old);
        }

        TextView go = UI.button(a, "进入", UI.BLUE, 0xFFFFFFFF);
        go.setLayoutParams(UI.mt(-1, -2, 18, a));
        UI.press(go, new Runnable() {
            public void run() {
                a.heartbeat();
                a.go("home");
            }
        });
        c.addView(go);

        UI.space(c, a, 26);
        TextView h2 = UI.bold(a, "用短语解锁", 15f, UI.TEXT);
        c.addView(h2);
        TextView note = UI.tv(a, "6 个词，空格分隔。连续输错会触发退避：10 秒 / 1 分钟 / 5 分钟，之后翻倍。", 12f, UI.MUTED);
        note.setLayoutParams(UI.mt(-1, -2, 5, a));
        c.addView(note);

        final EditText e = a.input("word word word word word word", true);
        e.setSingleLine(false);
        e.setLayoutParams(UI.mt(-1, -2, 10, a));
        c.addView(e);

        final TextView msg = UI.tv(a, "", 13f, UI.AMBER);
        msg.setLayoutParams(UI.mt(-1, -2, 8, a));
        c.addView(msg);

        TextView unlock = UI.ghost(a, "解锁并进入", UI.TEXT);
        unlock.setLayoutParams(UI.mt(-1, -2, 10, a));
        UI.press(unlock, new Runnable() {
            public void run() {
                long now = System.currentTimeMillis();
                long lock = a.store.lockUntil();
                if (now < lock) {
                    long s = (lock - now + 999) / 1000;
                    msg.setText("尝试次数过多，还需等待 " + s + " 秒。");
                    return;
                }
                a.hideKeyboard();
                String p = e.getText().toString();
                if (a.unlock(p)) {
                    a.store.onSuccess();
                    a.heartbeat();
                    a.toast("短语正确，已解锁");
                    a.go("home");
                } else {
                    a.store.onFail();
                    int n = a.store.failCount();
                    msg.setText(a.lastAuthError.isEmpty()
                            ? ("短语不正确（第 " + n + " 次失败）。") : a.lastAuthError);
                }
            }
        });
        c.addView(unlock);

        return a.scroll(c);
    }
}
