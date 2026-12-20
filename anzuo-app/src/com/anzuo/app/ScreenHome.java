package com.anzuo.app;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 资讯 / 节点 / 我的 */
public class ScreenHome {

    public static View build(final MainActivity a, int tab) {
        if (a.st.account == null) return ScreenAuth.login(a);
        // 底部四格按「每天必用」排：消息（谁找我）→ 通讯录（我找谁）→ 发现（想起来才看）→ 我的
        if (tab == 0) return a.shell(a.scroll(ScreenChats.build(a)), tab);
        if (tab == 1) return a.shell(a.scroll(ScreenContacts.build(a)), tab);
        if (tab == 2) return a.shell(a.scroll(ScreenDiscover.build(a)), tab);
        return a.shell(a.scroll(mine(a)), tab);
    }

    static String ago(long t) {
        long d = System.currentTimeMillis() - t;
        long m = d / 60000;
        if (m < 1) return "刚刚";
        if (m < 60) return m + " 分钟前";
        long h = m / 60;
        if (h < 24) return h + " 小时前";
        return (h / 24) + " 天前";
    }

    // ============================ 资讯 ============================
    static View feed(final MainActivity a) {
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

        LinearLayout ht = UI.col(a);
        ht.addView(UI.bold(a, "资讯", 19f, UI.TEXT));
        ht.addView(UI.tv(a, "只追加，不删除", 11f, UI.MUTED));
        head.addView(ht, UI.lpW(0, 1f));

        int caught = 0;
        int todo = 0;
        for (Model.Content x : a.st.contents) {
            if (x.caught) caught++;
            if (x.caught && x.myVote < 0) todo++;
        }
        TextView badge = UI.chip(a, todo > 0 ? (todo + " 条待判定") : "已全部判定",
                todo > 0 ? UI.AMBER : UI.GREEN);
        head.addView(badge);
        c.addView(head);

        UI.space(c, a, 14);

        LinearLayout hintCard = UI.card(a, 12);
        hintCard.setBackground(UI.box(0xFF13253F, 14, UI.alpha(UI.BLUE, 0.35f), 1, a));
        TextView hint = UI.tv(a, "抽样 20%：你的账号被抽中的 " + caught + " 条才会请你判定。判定达到 80% 一致后，标签才会更新。",
                12f, 0xFFB9CBE4);
        hintCard.addView(hint);
        c.addView(hintCard);

        UI.space(c, a, 12);

        for (final Model.Content x : a.st.contents) {
            c.addView(item(a, x), UI.mt(-1, -2, 10, a));
        }
        return c;
    }

    static View item(final MainActivity a, final Model.Content x) {
        LinearLayout card = UI.card(a, 15);

        LinearLayout top = UI.row(a);
        top.addView(UI.chip(a, Model.LABELS[x.label], Model.LABEL_COLORS[x.label]));
        top.addView(new View(a), UI.lpW(0, 1f));
        if (x.caught && x.myVote < 0) {
            top.addView(UI.chip(a, "待你判定", UI.AMBER));
        } else if (x.myVote >= 0) {
            top.addView(UI.chip(a, "已判定", UI.GREEN));
        } else {
            top.addView(UI.tv(a, ago(x.time), 11f, 0xFF6B82A6));
        }
        card.addView(top);

        TextView title = UI.bold(a, x.title, 16f, UI.TEXT);
        title.setLayoutParams(UI.mt(-1, -2, 9, a));
        card.addView(title);

        TextView meta = UI.tv(a, x.source + " · " + ago(x.time), 11f, UI.MUTED);
        meta.setLayoutParams(UI.mt(-1, -2, 5, a));
        card.addView(meta);

        TextView body = UI.tv(a, x.body, 13f, 0xFFC3D2E6);
        body.setMaxLines(2);
        body.setEllipsize(android.text.TextUtils.TruncateAt.END);
        body.setLayoutParams(UI.mt(-1, -2, 8, a));
        card.addView(body);

        LinearLayout foot = UI.row(a);
        foot.setPadding(0, UI.dp(a, 10), 0, 0);
        foot.addView(UI.tv(a, "确认 " + x.confirm, 12f, UI.GREEN));
        TextView d = UI.tv(a, "存疑 " + x.doubt, 12f, UI.AMBER);
        d.setPadding(UI.dp(a, 10), 0, 0, 0);
        foot.addView(d);
        TextView r = UI.tv(a, "反驳 " + x.rebut, 12f, UI.RED);
        r.setPadding(UI.dp(a, 10), 0, 0, 0);
        foot.addView(r);
        foot.addView(new View(a), UI.lpW(0, 1f));
        foot.addView(UI.tv(a, "评论 " + x.list.size(), 12f, UI.MUTED));
        card.addView(foot);

        UI.press(card, new Runnable() {
            public void run() {
                a.goDetail(x);
            }
        });
        return card;
    }

    // ============================ 节点 ============================
    static View node(final MainActivity a) {
        LinearLayout c = UI.col(a);
        c.setPadding(UI.dp(a, 16), UI.dp(a, 12), UI.dp(a, 16), UI.dp(a, 16));

        c.addView(UI.bold(a, "本机节点", 20f, UI.TEXT));
        UI.space(c, a, 4);
        c.addView(UI.tv(a, "这里显示的都是本机的真实状态，不是示意。", 11f, UI.MUTED));
        UI.space(c, a, 12);

        // —— 中继（局域网监听）——
        LinearLayout s = UI.card(a, 16);
        LinearLayout r1 = UI.row(a);
        r1.addView(UI.tv(a, "中继", 13f, UI.MUTED), UI.lpW(0, 1f));
        r1.addView(UI.chip(a, RelayService.running ? "运行中" : "已暂停",
                RelayService.running ? UI.GREEN : UI.AMBER));
        s.addView(r1);
        UI.space(s, a, 10);
        kv(s, a, "监听", Net.localIp() + ":" + Wire.PORT);
        String hv6 = Net.globalV6();
        kv(s, a, "IPv6", hv6 != null ? "有" : "没有（只能同 WiFi）");
        kv(s, a, "电源", RelayService.charging ? "已插电" : "未插电");
        kv(s, a, "网络", RelayService.wifi ? "WiFi" : "非 WiFi");
        kv(s, a, "入向连接", RelayService.peers + " 个（上限 8）");
        kv(s, a, "已服务邻居", RelayService.sessions + " 次");
        kv(s, a, "今日转发", Wire.bytes(RelayService.todayBytes) + " / " + Wire.bytes(Wire.DAILY_CAP));
        if (!RelayService.running) {
            UI.space(s, a, 8);
            s.addView(UI.tv(s, RelayService.state + "。插上充电线、连上 WiFi 会自动开始。", 11f, UI.AMBER));
        }
        c.addView(s, UI.mt(-1, -2, 10, a));

        // —— 入站自检（IPv6 / 公网地址是否真的能被别人连到）——
        UI.space(c, a, 10);
        c.addView(inboundCard(a));

        UI.space(c, a, 10);

        LinearLayout btns = UI.row(a);
        TextView share = UI.button(a, "我的入网码", UI.BLUE, 0xFFFFFFFF);
        UI.press(share, new Runnable() {
            public void run() {
                a.share();
            }
        });
        btns.addView(share, UI.lpW(0, 1f));
        LinearLayout.LayoutParams sp = UI.lpW(0, 1f);
        sp.leftMargin = UI.dp(a, 10);
        TextView scan = UI.button(a, "扫码入链", UI.CARD2, UI.TEXT, UI.LINE);
        UI.press(scan, new Runnable() {
            public void run() {
                a.scan();
            }
        });
        btns.addView(scan, sp);
        c.addView(btns);

        // —— 账本 ——
        UI.space(c, a, 12);
        LinearLayout led = UI.card(a, 16);
        led.addView(UI.bold(a, "本机账本", 15f, UI.TEXT));
        UI.space(led, a, 10);
        kv(led, a, "链高", "#" + Wire.height(a.evs));
        kv(led, a, "事件", a.evs.size() + " 条");
        kv(led, a, "链尖", Wire.tip(a.evs));
        kv(led, a, "创世", Wire.genesis16());
        int mine = 0;
        for (Model.Content x : a.st.contents) if (x.myVote >= 0) mine++;
        kv(led, a, "我的判定", mine + " 条");
        UI.space(led, a, 8);
        led.addView(UI.tv(led, "账本只追加、只同步事件；内容是这些事件投影出来的。"
                + "两台设备对比「链高」和「链尖」就能判断是否一致。", 11f, UI.MUTED));
        c.addView(led, UI.mt(-1, -2, 10, a));

        // —— 奖励池 ——
        UI.space(c, a, 12);
        LinearLayout p = UI.card(a, 16);
        p.addView(UI.bold(a, "本期奖励池", 15f, UI.TEXT));
        UI.space(p, a, 10);
        kv(p, a, "池子总额", String.format("%.2f 币", a.st.poolTotal));
        kv(p, a, "已发放", String.format("%.2f 币（%.0f%%）", a.st.poolPaid,
                a.st.poolTotal <= 0 ? 0 : a.st.poolPaid / a.st.poolTotal * 100));
        kv(p, a, "罚没流入", String.format("%.2f 币", a.st.forfeited));
        kv(p, a, "发放口径", "审核 80% / 算力 20%");
        UI.space(p, a, 10);
        p.addView(UI.tv(p, "罚没是池子的主要来源：每年约 20% 的流通量因 365 天不活跃被强制易手。",
                11f, UI.MUTED));
        c.addView(p, UI.mt(-1, -2, 10, a));

        // —— 这一版做到了什么 ——
        UI.space(c, a, 12);
        LinearLayout n = UI.card(a, 16);
        LinearLayout nh = UI.row(a);
        nh.addView(UI.bold(a, "这一版做到了什么", 15f, UI.TEXT), UI.lpW(0, 1f));
        nh.addView(UI.chip(a, "v0.2", UI.BLUE));
        n.addView(nh);
        UI.space(n, a, 8);
        n.addView(UI.tv(n, "有真实的局域网传输层了：TCP 47821，扫码即连，事件双向同步，"
                + "两端链高与链尖一致。中继在插电 + WiFi 时常驻。\n\n"
                + "还没有的：公网中继、内容分片存储、真正的出块与签名验证。"
                + "所以现在它只能在一间屋子里成立——这正是要验证的那一步。", 12f, UI.MUTED));
        c.addView(n, UI.mt(-1, -2, 10, a));

        return c;
    }

    static void kv(LinearLayout parent, MainActivity a, String k, String v) {
        LinearLayout r = UI.row(a);
        r.setPadding(0, UI.dp(a, 5), 0, UI.dp(a, 5));
        r.addView(UI.tv(a, k, 13f, UI.MUTED), UI.lpW(0, 1f));
        r.addView(UI.tv(a, v, 13f, UI.TEXT));
        parent.addView(r);
    }

    /**
     * IPv6 / 公网地址的入站可达性自检卡片。
     *
     * 核心要讲清一件事：IPv6 没有 NAT，但有防火墙。有全局 IPv6 地址 ≠
     * 别人能连进来。这张卡把「地址有没有、端口开没开、有没有被外部真的敲到过」
     * 三层摊开，让用户一眼判断自己能不能当引导节点。
     */
    static View inboundCard(final MainActivity a) {
        LinearLayout card = UI.card(a, 16);
        LinearLayout h = UI.row(a);
        h.addView(UI.bold(a, "入站自检（跨网能否被连到）", 15f, UI.TEXT), UI.lpW(0, 1f));
        final TextView badge = UI.chip(a, "检测中…", UI.MUTED);
        h.addView(badge);
        card.addView(h);
        UI.space(card, a, 8);

        final LinearLayout body = UI.col(a);
        card.addView(body);
        card.setTag("inbound");
        renderInbound(a, body, badge);
        return card;
    }

    static void renderInbound(final MainActivity a, final LinearLayout body, final TextView badge) {
        body.removeAllViews();
        if (a.comm == null) {
            body.addView(UI.tv(body, "还没登录，无法自检。", 12f, UI.MUTED));
            badge.setText("未登录");
            return;
        }
        int code = a.comm.inboundProbe();
        java.util.List<String> addrs = a.comm.inboundAddrs();

        // 结论徽标
        if (code == NatProbe.REACHABLE) {
            badge.setText("入站可达");
            badge.setTextColor(UI.GREEN);
        } else if (code == NatProbe.LISTENING) {
            badge.setText("待验证");
            badge.setTextColor(UI.AMBER);
        } else if (code == NatProbe.LISTEN_FAIL) {
            badge.setText("端口被占");
            badge.setTextColor(UI.RED);
        } else {
            badge.setText("无公网地址");
            badge.setTextColor(UI.AMBER);
        }

        // 公网地址
        if (addrs.isEmpty()) {
            kv(body, a, "公网地址", "没有（只能同 WiFi）");
            UI.space(body, a, 6);
            body.addView(UI.tv(body, "这台手机拿不到全局 IPv6，也没有公网 IPv4。跨网直连靠的是"
                    + "别人能连到你——没有公网地址就无从谈起，只能等在同一 WiFi 里。",
                    11f, UI.MUTED));
        } else {
            for (String ip : addrs) {
                String label = Net.isV6(ip) ? "IPv6" : "IPv4";
                kv(body, a, label, short6(ip));
            }
        }

        // 端口
        if (code >= NatProbe.LISTENING) {
            kv(body, a, "引导端口", Dht.PORT + " 已监听");
        }

        // 入站是否被验证过
        //
        // 两种证据必须分开写，混着写就是撒谎：
        //   敲门 = 别人主动发到我 47822 的包 → 才是「入站可达」
        //   回显 = 我发出去、由对方告诉我它看到的源地址 → 只能证明「我出得去」
        long knocked = a.comm.inboundKnockedAt();
        String knockedFrom = a.comm.inboundKnockedFrom();
        String verified = a.comm.inboundVerifiedAddr();
        if (code == NatProbe.REACHABLE && knocked > 0) {
            UI.space(body, a, 6);
            String who = knockedFrom == null || knockedFrom.isEmpty() ? "" : short6(knockedFrom);
            body.addView(UI.tv(body, "已被公网节点主动敲门成功" + (who.isEmpty() ? "" : "（来自 " + who + "）")
                    + "——说明入站真的放行，别的节点能从公网连到你的 " + Dht.PORT
                    + "，你可以当引导节点。", 11f, UI.GREEN));
        } else if (code >= NatProbe.LISTENING) {
            UI.space(body, a, 6);
            if (verified != null && !verified.isEmpty()) {
                body.addView(UI.tv(body, "外部节点看到的你：" + short6(verified)
                        + "。这只证明你出得去——那条回显是我自己请求的应答，任何防火墙都会放行；"
                        + "入站到底放不放行，要等别人主动敲 " + Dht.PORT + " 才算数。", 11f, UI.AMBER));
                UI.space(body, a, 4);
            }
            if (a.comm.hasBootstrapPeers()) {
                body.addView(UI.tv(body, "现在还没有外部节点真的敲进来过，所以不能说「入站可达」。"
                        + "点下面的「请别的节点敲我一次」：它会照你的公网地址往 " + Dht.PORT
                        + " 发一个包，敲到了这里自动变成「入站可达」。", 11f, UI.AMBER));
            } else {
                body.addView(UI.tv(body, "你现在是网络里第一台设备，没有别的节点能来敲门，"
                        + "所以入站还无法被验证。让第二台设备扫码入链后，它就会来敲你，"
                        + "敲到了这里会自动变成「入站可达」。", 11f, UI.AMBER));
            }
            body.addView(UI.tv(body, "要手动确认：进光猫/路由器管理页，给端口 " + Dht.PORT
                    + "（UDP）放行入站 IPv6。", 11f, UI.MUTED));
        }

        UI.space(body, a, 8);
        if (code >= NatProbe.LISTENING && a.comm.hasBootstrapPeers()) {
            final TextView probeBtn = UI.ghost(a, "请别的节点敲我一次", UI.BLUE);
            UI.press(probeBtn, new Runnable() {
                public void run() {
                    probeBtn.setText("验证中…");
                    new Thread(new Runnable() {
                        public void run() {
                            final String seen = a.comm.probeInbound();
                            a.runOnUiThread(new Runnable() {
                                public void run() {
                                    renderInbound(a, body, badge);
                                }
                            });
                        }
                    }, "anzuo-inbound-probe").start();
                }
            });
            body.addView(probeBtn);
        }
        TextView refresh = UI.ghost(a, "重新检测", UI.BLUE);
        UI.press(refresh, new Runnable() {
            public void run() {
                // 必须真的重算：换过网络之后地址和结论都变了，只重画等于骗自己
                a.comm.recheckInbound();
                renderInbound(a, body, badge);
            }
        });
        body.addView(refresh);
    }

    /** IPv6 太长，缩略卡片里掐头去尾，否则会把一行字挤成三行 */
    static String short6(String v6) {
        if (v6 == null || v6.isEmpty()) return "无";
        if (v6.length() <= 22) return v6;
        return v6.substring(0, 11) + "…" + v6.substring(v6.length() - 8);
    }

    // ============================ 我的 ============================
    static View mine(final MainActivity a) {
        final Model.Account acc = a.st.account;
        long now = System.currentTimeMillis();
        LinearLayout c = UI.col(a);
        c.setPadding(UI.dp(a, 16), UI.dp(a, 12), UI.dp(a, 16), UI.dp(a, 16));

        c.addView(UI.bold(a, "我的账号", 20f, UI.TEXT));
        UI.space(c, a, 12);

        LinearLayout head = UI.card(a, 16);
        LinearLayout row = UI.row(a);
        // 头像是「别人怎么看你」的第一眼，直接可点：不用再翻到设置里找
        View av = ScreenChats.myAvatar(a, 52);
        UI.press(av, new Runnable() {
            public void run() {
                a.avatarMenu();
            }
        });
        row.addView(av, UI.lp(UI.dp(a, 52), UI.dp(a, 52)));
        LinearLayout info = UI.col(a);
        info.setPadding(UI.dp(a, 12), 0, 0, 0);
        LinearLayout nrow = UI.row(a);
        nrow.addView(UI.bold(a, acc.name, 17f, UI.TEXT));
        // 昵称就是一个显示名：可以重复、可以改，和身份（下面那行 ID）是两回事
        TextView nick = UI.tv(a, "改名", 11f, UI.BLUE);
        nick.setPadding(UI.dp(a, 10), 0, 0, 0);
        UI.press(nick, new Runnable() {
            public void run() {
                a.editNick();
            }
        });
        nrow.addView(nick);
        TextView ape = UI.tv(a, "换头像", 11f, UI.BLUE);
        ape.setPadding(UI.dp(a, 10), 0, 0, 0);
        UI.press(ape, new Runnable() {
            public void run() {
                a.avatarMenu();
            }
        });
        nrow.addView(ape);
        info.addView(nrow);
        info.addView(UI.mono(a, Crypto.shortId(acc.id), 11f, UI.MUTED));
        row.addView(info, UI.lpW(0, 1f));
        int s = acc.state(now);
        row.addView(UI.chip(a, acc.stateName(now), s == 0 ? UI.GREEN : (s == 1 ? UI.AMBER : UI.RED)));
        head.addView(row);

        UI.space(head, a, 12);
        TextView idl = UI.tv(head, idleText(acc, now), 12f, 0xFFB9CBE4);
        head.addView(idl);
        UI.space(head, a, 4);
        head.addView(UI.tv(head, "昵称只是别人怎么称呼你，可以重复、随时可改；身份是上面那串 ID，改不了。"
                + "头像也是「别人怎么看你」：改完立刻推给连着的好友，没连上的下次上线自己来取。",
                10.5f, UI.MUTED));
        c.addView(head, UI.mt(-1, -2, 10, a));

        // —— 我的码：被问得最多的一项，放在账号卡片正下方，缩略图 + 一键放大 ——
        UI.space(c, a, 12);
        LinearLayout qc = UI.card(a, 16);
        LinearLayout qh = UI.row(a);
        qh.addView(UI.bold(a, "我的码", 15f, UI.TEXT), UI.lpW(0, 1f));
        boolean ok = RelayService.running;
        boolean qEmu = Env.emulator();
        qh.addView(UI.chip(a, qEmu ? "模拟器 · 别人连不进来" : (ok ? "可以扫" : "现在扫不上"),
                qEmu ? UI.AMBER : (ok ? UI.GREEN : UI.AMBER)));
        qc.addView(qh);
        UI.space(qc, a, 10);

        LinearLayout qrow = UI.row(a);
        String qv6 = Net.globalV6();
        String qv4 = Net.localIp();
        String qPrimary = qv4.startsWith("127.") && qv6 != null ? qv6 : qv4;
        String[] qAlts = (qv6 != null && !qv6.equals(qPrimary)) ? new String[]{qv6} : null;
        Bitmap qb = Qr.encode(Qr.payload(qPrimary, Wire.PORT, acc.id, acc.name, qAlts, qEmu), 320);
        ImageView qiv = new ImageView(a);
        if (qb != null) qiv.setImageBitmap(qb);
        int qs = UI.dp(a, 96);
        qrow.addView(qiv, UI.lp(qs, qs));
        LinearLayout qtxt = UI.col(a);
        qtxt.setPadding(UI.dp(a, 12), 0, 0, 0);
        qtxt.addView(UI.tv(a, qEmu
                ? "模拟器的地址别人进不来：这张码只能自己留着看，要加好友得你去扫对方。"
                : (ok ? "好友扫这一张就能加你，同时拿到你手机上的账本。"
                      : "现在连不上：中继没在跑，码里的地址没人接。"), 12f,
                qEmu ? UI.AMBER : (ok ? 0xFFC3D2E6 : UI.AMBER)));
        UI.space(qtxt, a, 8);
        qtxt.addView(UI.tv(a, qPrimary + ":" + Wire.PORT, 11f, UI.MUTED));
        UI.space(qtxt, a, 2);
        // 「无」也要写出来：不写会让人以为没检查，而这一行决定能不能跨网扫
        qtxt.addView(UI.tv(a, qv6 != null ? "IPv6：" + short6(qv6) + "（跨网可试）" : "IPv6：无（只能同 WiFi）",
                10.5f, qv6 != null ? UI.GREEN : UI.AMBER));
        qrow.addView(qtxt, UI.lpW(0, 1f));
        qc.addView(qrow);

        UI.space(qc, a, 10);
        TextView open = UI.button(a, "放大出示", UI.BLUE, 0xFFFFFFFF);
        UI.press(open, new Runnable() {
            public void run() {
                a.share();
            }
        });
        qc.addView(open);
        c.addView(qc, UI.mt(-1, -2, 10, a));

        // 状态进度
        UI.space(c, a, 12);
        LinearLayout prog = UI.card(a, 16);
        prog.addView(UI.bold(a, "双阈值", 15f, UI.TEXT));
        UI.space(prog, a, 8);
        prog.addView(bar(a, "90 天 → 退出抽样框", Math.min(1f, acc.daysIdle(now) / 90f), UI.AMBER));
        UI.space(prog, a, 10);
        prog.addView(bar(a, "365 天 → 余额归零", Math.min(1f, acc.daysIdle(now) / 365f), UI.RED));
        UI.space(prog, a, 10);
        TextView expl = UI.tv(prog, "真正卡住人的是 90 天：一次参与就能回到活跃。365 天只对彻底放弃的人生效。", 11f, UI.MUTED);
        prog.addView(expl);
        c.addView(prog, UI.mt(-1, -2, 10, a));

        // 余额
        UI.space(c, a, 12);
        LinearLayout bal = UI.card(a, 16);
        bal.addView(UI.tv(a, "余额", 12f, UI.MUTED));
        TextView b = UI.bold(bal, String.format("%.4f 币", acc.balance), 28f, UI.TEXT);
        b.setLayoutParams(UI.mt(-1, -2, 4, a));
        bal.addView(b);
        TextView earn = UI.tv(bal, String.format("今日  +%.4f 币", acc.todayEarn), 12f, UI.GREEN);
        earn.setLayoutParams(UI.mt(-1, -2, 6, a));
        bal.addView(earn);
        TextView note = UI.tv(bal, "币没有特权：不能换票权、不能换抽样权重，只能买商品与服务。", 11f, UI.MUTED);
        note.setLayoutParams(UI.mt(-1, -2, 8, a));
        bal.addView(note);
        c.addView(bal, UI.mt(-1, -2, 10, a));

        // 中继：只读，没有开关
        UI.space(c, a, 12);
        LinearLayout rl = UI.card(a, 16);
        LinearLayout rh = UI.row(a);
        rh.addView(UI.bold(a, "中继", 15f, UI.TEXT), UI.lpW(0, 1f));
        rh.addView(UI.chip(a, RelayService.running ? "运行中" : "已暂停",
                RelayService.running ? UI.GREEN : UI.AMBER));
        rl.addView(rh);
        UI.space(rl, a, 8);
        rl.addView(UI.tv(rl, RelayService.running
                ? "插电 + WiFi 时替邻居转发，今日已用 " + Wire.bytes(RelayService.todayBytes) + "。"
                : RelayService.state + "。插电并连 WiFi 会自动开始。", 12f, 0xFFC3D2E6));
        UI.space(rl, a, 6);
        rl.addView(UI.tv(rl, "这一项没有开关：拔掉充电线或断开 WiFi 就会停。"
                + "能退出它的只有卸载。", 11f, UI.MUTED));
        c.addView(rl, UI.mt(-1, -2, 10, a));

        // 账本：从"主功能"退成后台支撑，但数字仍然要能看到
        UI.space(c, a, 12);
        LinearLayout led = UI.card(a, 16);
        LinearLayout lh = UI.row(a);
        lh.addView(UI.bold(a, "账本", 15f, UI.TEXT), UI.lpW(0, 1f));
        lh.addView(UI.chip(a, "#" + Wire.height(a.evs), UI.BLUE));
        led.addView(lh);
        UI.space(led, a, 8);
        led.addView(UI.tv(led, "链尖 " + Wire.tip(a.evs) + " · 事件 " + a.evs.size() + " 条", 11.5f, UI.MUTED));
        UI.space(led, a, 10);
        TextView nd = UI.ghost(a, "节点与账本详情", UI.TEXT);
        UI.press(nd, new Runnable() {
            public void run() {
                a.setView(a.scroll(node(a)));
                a.lastScreen = "node";
            }
        });
        led.addView(nd);
        c.addView(led, UI.mt(-1, -2, 10, a));

        UI.space(c, a, 14);

        TextView hb = UI.button(a, "记录一次活动（心跳）", UI.BLUE, 0xFFFFFFFF);
        UI.press(hb, new Runnable() {
            public void run() {
                a.heartbeat();
                a.toast("已记录，90 天倒计时重置");
                a.go("feed");
            }
        });
        c.addView(hb);

        UI.space(c, a, 10);

        TextView demo = UI.ghost(a, "演示：模拟 365 天不活跃", UI.AMBER);
        UI.press(demo, new Runnable() {
            public void run() {
                Model.Account x = a.st.account;
                x.lastActive = System.currentTimeMillis() - 366L * 86400000L;
                a.st.forfeited += x.balance;
                a.st.poolTotal += x.balance * 0.0;
                x.balance = 0;
                x.todayEarn = 0;
                a.store.save(a.st);
                a.toast("已过期：余额全额划入奖励池，账号与历史保留");
                a.go("feed");
            }
        });
        c.addView(demo);

        UI.space(c, a, 18);
        TextView out = UI.tv(a, "退出并清除本机数据", 13f, UI.RED);
        out.setGravity(Gravity.CENTER);
        out.setPadding(0, UI.dp(a, 12), 0, UI.dp(a, 12));
        UI.press(out, new Runnable() {
            public void run() {
                // 这一下删的是账号本身：好友、聊天记录、朋友圈、流量台账全部消失，
                // 短语没抄下来就永远回不来。误触一次就没了，所以必须先问一句。
                new AlertDialog.Builder(a)
                        .setTitle("确认清除本机数据？")
                        .setMessage("这会删掉本机的账号与全部数据：好友、聊天记录、朋友圈、"
                                + "流量台账。短语若没抄下来，这个账号永远回不来。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("仍要清除", new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int i) {
                                a.store.clear();
                                a.st = new Model.AppState();
                                a.toast("已清除。短语若没抄下来，这个账号就回不来了。");
                                a.go("welcome");
                            }
                        })
                        .show();
            }
        });
        c.addView(out);

        // 版本号：覆盖安装后到底装的是哪一版，只能在这里看（没有 BuildConfig）
        UI.space(c, a, 10);
        TextView ver = UI.tv(a, "无聊 " + verName(a) + " · " + a.getPackageName(), 10.5f, UI.MUTED);
        ver.setGravity(Gravity.CENTER);
        c.addView(ver);

        return c;
    }

    static String verName(MainActivity a) {
        try {
            return a.getPackageManager().getPackageInfo(a.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    static String idleText(Model.Account acc, long now) {
        int d = acc.daysIdle(now);
        if (d >= 365) return "已超过 365 天：余额已全额划入奖励池，只剩账号与历史。";
        if (d >= 90) return "已超过 90 天：不在抽样框内，票权为 0。还差 " + (365 - d) + " 天余额归零。";
        return "距退出抽样框还有 " + (90 - d) + " 天，距余额归零还有 " + (365 - d) + " 天。";
    }

    static View bar(MainActivity a, String label, float p, int color) {
        LinearLayout c = UI.col(a);
        LinearLayout r = UI.row(a);
        r.addView(UI.tv(a, label, 12f, UI.MUTED), UI.lpW(0, 1f));
        r.addView(UI.tv(a, Math.round(p * 100) + "%", 12f, color));
        c.addView(r);
        LinearLayout track = new LinearLayout(a);
        track.setBackground(UI.box(0xFF0E1727, 99, a));
        View fill = new View(a);
        fill.setBackground(UI.box(color, 99, a));
        LinearLayout.LayoutParams fp = new LinearLayout.LayoutParams(0, UI.dp(a, 6));
        fp.weight = Math.max(0.01f, p);
        track.addView(fill, fp);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UI.dp(a, 6));
        tp.topMargin = UI.dp(a, 6);
        c.addView(track, tp);
        return c;
    }
}
