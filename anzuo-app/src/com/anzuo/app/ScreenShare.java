package com.anzuo.app;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 我的入网码：别人扫这个进网 */
public class ScreenShare {

    public static View build(final MainActivity a) {
        String ip = Net.localIp();
        String v6 = Net.globalV6();
        // 没连 WiFi 时主地址是 127.0.0.1，那是废的——有 v6 就让 v6 当主地址
        String primary = ip.startsWith("127.") && v6 != null ? v6 : ip;
        String[] alts = (v6 != null && !v6.equals(primary)) ? new String[]{v6} : null;
        // 模拟器出的码，别人基本连不进来（NAT 入站不通），这个事实要写进码里，
        // 让扫码方直接得到「换方向」的建议，而不是笼统的「不在同一个局域网」
        final boolean emu = Env.emulator();

        String ref = a.st.account == null ? "" : a.st.account.id;
        // 出码时带上「我知道的去中心化引导节点」，扫码方存下来自举网络。
        // 我自己有公网地址时，也把自己算一个。
        java.util.List<String> boot = a.chats == null
                ? new java.util.ArrayList<String>()
                : a.chats.bootstraps();
        if (v6 != null && Net.isGlobalV6(v6)) {
            String me = v6 + ":" + Dht.PORT;
            if (!boot.contains(me)) boot.add(0, me);
        }
        final String payload = Qr.payload(primary, Wire.PORT, ref,
                a.st.account == null ? "" : a.st.account.name, alts, emu,
                boot.toArray(new String[0]));

        LinearLayout c = UI.col(a);
        c.setPadding(UI.dp(a, 16), UI.dp(a, 12), UI.dp(a, 16), UI.dp(a, 24));

        TextView back = UI.tv(a, "‹ 返回", 15f, UI.BLUE);
        back.setPadding(0, UI.dp(a, 4), 0, UI.dp(a, 10));
        UI.press(back, new Runnable() {
            public void run() {
                a.onBackPressed();   // 和系统返回键同一条路，从哪进来的就回哪去
            }
        });
        c.addView(back);

        c.addView(UI.bold(a, "我的码", 20f, UI.TEXT));
        UI.space(c, a, 6);
        if (emu) {
            LinearLayout box = UI.card(a, 14);
            box.setBackground(UI.box(0xFF2A1E1E, 14, UI.alpha(UI.AMBER, 0.45f), 1, a));
            box.addView(UI.bold(a, "你在模拟器里，别人连不进来", 14f, UI.AMBER));
            UI.space(box, a, 6);
            box.addView(UI.tv(box, "模拟器跑在电脑的虚拟网络里（" + ip + "），"
                    + "它能出去，外面进不来。所以这张码发给真机是连不上的——和 WiFi 没关系。\n\n"
                    + "现在能用的方向只有一个：**让真机打开「我的码」，你用这台去扫**。"
                    + "出站是通的，这个方向通常一次就过。\n\n"
                    + "想让它也能被连：模拟器设置里把网络改成「桥接模式」（要重启模拟器），"
                    + "或者把 47821 端口映射到电脑，再用电脑的局域网地址出码。", 12f, 0xFFC3D2E6));
            c.addView(box, UI.mt(-1, -2, 10, a));
        } else if (ip.startsWith("127.") && v6 == null) {
            c.addView(UI.tv(a, "没有拿到网络地址：现在生成的码对方连不上。先连上 WiFi 再打开这一页。",
                    12f, UI.AMBER));
        } else if (ip.startsWith("127.")) {
            c.addView(UI.tv(a, "当前没有局域网地址，码里只放了 IPv6。同一个 WiFi 下的手机反而连不上它——"
                    + "对方得能走 IPv6 才行。", 12f, UI.AMBER));
        } else if (v6 != null) {
            c.addView(UI.tv(a, "同一 WiFi 下一定能连；不在同一个 WiFi 时，两边都能走 IPv6 也有机会——"
                    + "但要看他路由器的 IPv6 防火墙放不放行，所以不保证。",
                    12f, UI.MUTED));
        } else {
            c.addView(UI.tv(a, "这台设备没拿到 IPv6，码里只有内网地址：只能在同一个 WiFi 下扫。",
                    12f, UI.MUTED));
        }

        UI.space(c, a, 14);

        LinearLayout steps = UI.card(a, 14);
        steps.addView(UI.bold(a, "怎么用", 14f, UI.TEXT));
        UI.space(steps, a, 8);
        steps.addView(UI.tv(steps, "① 他打开「无聊」，在「消息」页右上角点「扫码」\n"
                + "② 对着你这一屏，两秒内就认出来\n"
                + "③ 认出来之后自动加好友，你们俩就能直接聊了", 12.5f, 0xFFC3D2E6));
        UI.space(steps, a, 8);
        steps.addView(UI.tv(steps, v6 != null
                ? "同一个 WiFi 下一定能连。不在同一个 WiFi 时，码里还带了一个 IPv6 地址，"
                  + "对方会先试内网、再试 IPv6——能不能成，取决于他那边的 IPv6 防火墙。"
                : "两台手机必须在同一个 WiFi 下——码里只有内网地址，出了这个 WiFi 就到不了。",
                11.5f, UI.MUTED));
        c.addView(steps, UI.mt(-1, -2, 8, a));

        UI.space(c, a, 16);

        LinearLayout card = UI.card(a, 16);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        Bitmap bmp = Qr.encode(payload, 640);
        ImageView iv = new ImageView(a);
        if (bmp != null) {
            iv.setImageBitmap(bmp);
        } else {
            iv.setBackgroundColor(0xFFFFFFFF);
        }
        int side = UI.dp(a, 230);
        card.addView(iv, UI.lp(side, side));
        UI.space(card, a, 12);
        TextView cap = UI.tv(card, emu ? "模拟器码 · 别人连不进来，用它去扫对方"
                        : (v6 != null ? "现场码 · 同 WiFi 必通，跨网看 IPv6" : "现场码 · 只在同一个 WiFi 下有效"),
                12f, emu ? UI.AMBER : UI.MUTED);
        cap.setGravity(Gravity.CENTER);
        card.addView(cap);
        c.addView(card, UI.mt(-1, -2, 10, a));

        UI.space(c, a, 12);

        LinearLayout info = UI.card(a, 16);
        info.addView(UI.bold(a, "码里装了什么", 15f, UI.TEXT));
        UI.space(info, a, 4);
        info.addView(UI.tv(info, "这一屏就是对方扫到的东西。写着「无」的项，码里真的没有——"
                + "不是没检查。", 11f, UI.MUTED));
        UI.space(info, a, 8);
        // 把码原样解析回来再列一遍：出码的人终于能看见自己到底发出了什么
        java.util.List<CodeInfo.Row> rows = CodeInfo.rows(Qr.parse(payload),
                Wire.height(a.evs), payload.length());
        for (CodeInfo.Row r : rows) kv(info, a, r.k, r.v, r.none);
        String chk = CodeInfo.selfCheck(payload, primary, Wire.PORT, ref);
        if (!chk.isEmpty()) {
            UI.space(info, a, 6);
            info.addView(UI.tv(info, chk, 11f, UI.AMBER));
        }
        UI.space(info, a, 8);
        info.addView(UI.tv(info, "「IPv6」这一行决定不在同一个 WiFi 时还能不能连："
                + "显示地址就有机会（看对方路由器的 IPv6 防火墙），显示「无」就只能同 WiFi 扫。",
                11f, UI.MUTED));
        UI.space(info, a, 6);
        info.addView(UI.tv(info, "码里的地址当场有效，所以可以截图、可以发出去。"
                + "但过几个小时对方再扫，很可能已经变了——IPv6 前缀会随拨号更换，"
                + "手机也会定期换掉自己的临时地址。", 11f, UI.MUTED));
        c.addView(info, UI.mt(-1, -2, 10, a));

        UI.space(c, a, 14);

        final TextView text = UI.mono(a, payload, 11f, 0xFFB9CBE4);
        text.setTextIsSelectable(true);
        text.setPadding(UI.dp(a, 12), UI.dp(a, 12), UI.dp(a, 12), UI.dp(a, 12));
        text.setBackground(UI.box(UI.CARD2, 12, UI.LINE, 1, a));
        c.addView(text);

        UI.space(c, a, 10);

        LinearLayout btns = UI.row(a);
        TextView copy = UI.button(a, "复制文本", UI.BLUE, 0xFFFFFFFF);
        UI.press(copy, new Runnable() {
            public void run() {
                ClipboardManager cm = (ClipboardManager) a.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("anzuo", payload));
                a.toast("已复制。截图会被压糊，文字不会");
            }
        });
        btns.addView(copy, UI.lpW(0, 1f));

        LinearLayout.LayoutParams p = UI.lpW(0, 1f);
        p.leftMargin = UI.dp(a, 10);
        TextView scan = UI.button(a, "我去扫码", UI.CARD2, UI.TEXT, UI.LINE);
        UI.press(scan, new Runnable() {
            public void run() {
                a.scan();
            }
        });
        btns.addView(scan, p);
        c.addView(btns);

        UI.space(c, a, 14);

        LinearLayout warn = UI.card(a, 14);
        boolean canHost = RelayService.running && !emu;
        warn.setBackground(UI.box(canHost ? 0xFF13253F : 0xFF2A1E1E, 14,
                UI.alpha(canHost ? UI.BLUE : UI.AMBER, 0.4f), 1, a));
        warn.addView(UI.bold(a, canHost ? "现在能被连上" : (emu ? "模拟器：别人连不进来" : "现在连不上"),
                14f, canHost ? UI.GREEN : UI.AMBER));
        UI.space(warn, a, 6);
        warn.addView(UI.tv(warn, canHost
                        ? "本机正在监听 " + Wire.PORT + " 端口，对方扫码后应当几秒内同步完。"
                        : (emu
                            ? "中继是在跑的（" + RelayService.state + "），但模拟器的入站被 NAT 挡住了。"
                              + "这台只能当主动方：去扫对方的码。"
                            : "原因：" + RelayService.state + "。请插上充电线并连上同一个 WiFi，再让对方扫。"),
                12f, 0xFFC3D2E6));
        c.addView(warn, UI.mt(-1, -2, 10, a));

        return a.scroll(c);
    }

    static void kv(LinearLayout parent, MainActivity a, String k, String v) {
        kv(parent, a, k, v, false);
    }

    /** none = 这一项码里没有，值要显示成「无」并标成警示色，别和真实值同色 */
    static void kv(LinearLayout parent, MainActivity a, String k, String v, boolean none) {
        LinearLayout r = UI.row(a);
        r.setPadding(0, UI.dp(a, 4), 0, UI.dp(a, 4));
        r.addView(UI.tv(a, k, 12f, UI.MUTED), UI.lpW(0, 1f));
        TextView t = UI.tv(a, v, 12f, none ? UI.AMBER : UI.TEXT);
        t.setTypeface(android.graphics.Typeface.MONOSPACE);
        r.addView(t);
        parent.addView(r);
    }
}
