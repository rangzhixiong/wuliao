package com.anzuo.app;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.MediaPlayer;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.List;

/** 会话详情：文字、表情、语音、照片、视频、语音通话、视频通话 */
public class ScreenChat {

    static MediaPlayer player;

    /**
     * 当前正在看的这一屏消息区。
     *
     * 为什么要留引用：发出一条消息之后，最要紧的是「我自己马上看到它」。
     * 之前这里只靠通信层回调触发整屏重建，中间任何一个环节不出声，用户就会
     * 以为消息没发出去（而对方其实已经收到）。现在改成直接往这一屏里塞一个气泡，
     * 不经过任何回调——回显是本地行为，不该有失败的可能。
     */
    static LinearLayout liveList;
    static ScrollView liveSv;
    static String livePeer = "";
    static long liveLastTs;
    /** 顶栏「已连接 / 未连接」这一行。连接在「已连接↔未连接」之间抖动时，
     *  只改这一行文字，不重建整屏——重建才是频闪的来源。 */
    static TextView liveStatus;
    /** 上一次 build 时该会话的消息条数。onChange 用它判断「是不是真的来了新消息」，
     *  条数没变就绝不重建整屏，只局部刷状态行。 */
    static int liveMsgCount = -1;
    /**
     * 上一次 build 时「我发的每条消息的状态」的指纹（id:state;）。
     *
     * 为什么需要它：ACK 只改 {@code m.state}，**不改条数**。而 onChange 以前
     * 只看条数，条数没变就只刷新顶栏那一行「已连接/未连接」——于是气泡上的
     * 「发送中」永远停在「发送中」，哪怕对方早就收到了、ACK 也已经落盘。
     * 这就是「模拟器明明收到了，真机一直显示发送中」的真正位置：消息没错、
     * 桥没错、ACK 也没错，错的是这一屏从来没重画。
     */
    static String liveStateSig = "";

    /**
     * 这一屏**已经画出来**的消息 id（按渲染顺序）。
     *
     * 为什么需要它：离线发消息时 {@code Comm.send} 里要先 poke、再经桥转发，
     * 比在线慢得多，期间 {@code fire()} 排进 UI 队列的「重建整屏」会先跑完——
     * 那条消息已经由整屏渲染画出来了。等 {@code send} 返回、{@code echo} 再补
     * 一个气泡，用户就看到两条一模一样的消息，直到下一次重建（ACK 到达、
     * 在线状态变化）才收回成一条。在线时 {@code l.post} 几乎是即时的，echo 先跑、
     * 重建后跑，重建会把重复的那条冲掉，所以这个 bug 只在「对方不在线」时露头。
     */
    static final java.util.LinkedHashSet<String> liveIds = new java.util.LinkedHashSet<String>();

    /** 状态指纹交给存储算（锁内、和 append 同一把锁），界面不要自己遍历缓存列表 */
    /** 上一次 build 渲染的 peer。同一个 peer 再次 build = 数据刷新触发的重建，
     *  不是用户主动点进来——这种重建不能强制滚到底部，否则连接一抖就「自动刷到底」。 */
    static String lastBuiltPeer = "";
    /** 刷新重建前记录的滚动位置（1 表示到底），用于重建后恢复，别把用户正在往上翻的位置弄丢 */
    static int lastScrollY = -1;

    /** 表情面板是不是开着——切页面回来保持原状 */
    static boolean emojiOpen;
    static int emojiGroup;

    public static View build(final MainActivity a, final String peer) {
        // 同一个 peer 被再次 build：这是数据刷新（连接抖动、状态变化）触发的重建，
        // 不是用户主动点进来。重建时不能强制滚到底部，否则「连接隔几秒抖一下」
        // 就会变成「隔几秒自动滚到底」，打断用户往上翻聊天记录。
        final boolean isRefresh = peer != null && peer.equals(lastBuiltPeer);
        if (lastBuiltPeer == null || !peer.equals(lastBuiltPeer)) lastScrollY = -1;
        lastBuiltPeer = peer;
        // 好友查不到、但会话里有消息时，不能直接放弃——那是「好友表 ID 与
        // 消息文件名对不上」时最典型的假空白。先用消息里的真实信息兜底，
        // 再把诊断写到界面上，让用户一眼看出发生了什么。
        Chat.Friend f = a.chats == null ? null : a.chats.friend(peer);
        final List<Chat.Msg> peek = a.chats == null ? null : a.chats.list(peer);
        if (f == null) {
            if (peek == null || peek.isEmpty()) {
                liveList = null;
                liveSv = null;
                livePeer = "";
                liveStatus = null;
                liveMsgCount = -1;
                liveIds.clear();
                LinearLayout c = UI.col(a);
                c.setPadding(UI.dp(a, 18), UI.dp(a, 40), UI.dp(a, 18), 0);
                c.addView(UI.bold(a, "这个会话不存在", 18f, UI.TEXT));
                UI.space(c, a, 8);
                c.addView(UI.ghost(a, "返回", UI.TEXT));
                return c;
            }
            // 好友表里没有这个人，但消息是实打实存在的：造一个占位好友，
            // 名字用消息作者 ID 的前几位，保证消息照样显示、不再空白。
            f = new Chat.Friend();
            f.id = peer;
            f.name = "（" + shortId(peer) + "）";
        }
        a.chats.markRead(peer);
        emojiOpen = false;          // 每次进会话都从收起开始，别一进来就顶着满屏表情

        LinearLayout root = UI.col(a);
        // 关键：root 的高度必须明确 MATCH_PARENT，否则下面的消息区用 weight=1
        // 分配剩余空间时，父容器若按 WRAP_CONTENT 算，weight 就没有可分的空间，
        // 消息区会被压成 0 高——列表页有消息、点进去却一片空白就是它。
        root.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // ---------------- 顶栏 ----------------
        LinearLayout bar = UI.row(a);
        bar.setPadding(UI.dp(a, 10), UI.dp(a, 12), UI.dp(a, 12), UI.dp(a, 8));
        TextView back = UI.tv(a, "‹", 26f, UI.TEXT);
        back.setPadding(UI.dp(a, 8), 0, UI.dp(a, 8), 0);
        UI.press(back, new Runnable() {
            public void run() {
                a.onBackPressed();
            }
        });
        bar.addView(back);
        bar.addView(ScreenChats.avatar(a, f, 34));

        LinearLayout who = UI.col(a);
        who.setPadding(UI.dp(a, 9), 0, 0, 0);
        who.addView(UI.bold(a, f.display(), 15.5f, UI.TEXT));
        boolean on = a.comm.online(peer);
        // 不写「离线」——断网/飞行模式/被杀在协议层不可区分（20.13.2）。
        // 只描述连接事实，把「他到底在不在」留给用户自己判断。
        //
        // 四态，关键是不让「有桥」冒充「能到人」：
        //   已连接         直连活着
        //   经桥可达       最近十分钟真收到过他经桥发来的帧（有凭据）
        //   有中继 · 待验证 我连着桥，但还没有他经桥走通的凭据（可能桥够不到他）
        //   未连接 · 消息会暂存  环顾无人，消息只能先攒着
        boolean confirmed = !on && a.comm.relayConfirmed(peer);
        boolean hasRelay = !on && a.comm.relayAvailable();
        // 桥明确回过 NO_PEER：这是「他此刻确实连不上」的直接证据，比「待验证」具体
        boolean off = !on && a.comm.peerOffline(peer);
        String st = on ? "已连接"
                : (off ? "对方不在线 · 消息会暂存"
                : (confirmed ? "经桥可达"
                : (hasRelay ? "有中继 · 待验证" : "未连接 · 消息会暂存")));
        int stc = on ? UI.GREEN : (off ? UI.MUTED : (confirmed ? UI.BLUE : (hasRelay ? UI.AMBER : UI.MUTED)));
        liveStatus = UI.tv(a, st, 10.5f, stc);
        who.addView(liveStatus);
        // 诊断摘要：挂在标题栏里，绝不可能被消息区布局隐藏。点进会话第一眼
        // 就能看到「这个 peer 对应哪个文件、有几条」，不用再猜空白是为什么。
        {
            List<Chat.Msg> pm = a.chats == null ? null : a.chats.list(peer);
            String ver = "v?";
            try {
                ver = a.getPackageManager().getPackageInfo(a.getPackageName(), 0).versionName;
            } catch (Exception ignore) { }
            String whoLine = ver + " · peer=" + shortId(peer)
                    + " · 本会话 " + (pm == null ? -1 : pm.size()) + " 条";
            who.addView(UI.tv(a, whoLine, 9.5f, UI.AMBER));
        }
        // 有备注就把对方原来的昵称带出来，否则「这个人是谁」会瞬间想不起来
        if (!f.subName().isEmpty()) {
            who.addView(UI.tv(a, "昵称 " + f.subName(), 9.5f, UI.MUTED));
        }
        UI.press(who, new Runnable() {
            public void run() {
                a.editRemark(peer);
            }
        });
        bar.addView(who, UI.lpW(0, 1f));

        TextView vc = chip(a, "语音", UI.BLUE);
        UI.press(vc, new Runnable() {
            public void run() {
                startCall(a, peer, Call.VOICE);
            }
        });
        bar.addView(vc);
        TextView vd = chip(a, "视频", UI.PURPLE);
        LinearLayout.LayoutParams vdlp = UI.lp(-2, -2);
        vdlp.leftMargin = UI.dp(a, 6);
        UI.press(vd, new Runnable() {
            public void run() {
                startCall(a, peer, Call.VIDEO);
            }
        });
        bar.addView(vd, vdlp);
        root.addView(bar);

        // ---------------- 消息区 ----------------
        final ScrollView sv = new ScrollView(a);
        sv.setFillViewport(true);
        // 实时记住滚动位置：连接抖动触发的重建要用它恢复，不能把用户正在
        // 往上翻的位置拽回到底部（「隔几秒自动刷到底」就是这个原因）。
        sv.setOnScrollChangeListener(new View.OnScrollChangeListener() {
            public void onScrollChange(View v, int sx, int sy, int ox, int oy) {
                lastScrollY = sy;
            }
        });
        LinearLayout list = UI.col(a);
        list.setPadding(UI.dp(a, 12), UI.dp(a, 6), UI.dp(a, 12), UI.dp(a, 10));

        List<Chat.Msg> msgs = peek != null ? peek : a.chats.list(peer);

        // 诊断块只在「这一屏一条消息都渲染不出来」时才挂出来——那是它存在的理由
        // （排查用户报的「点进去空白」）。原来是无条件挂在消息区最顶部，正常会话里
        // 它占掉半屏，满屏 msg/xxxx.jsonl 这种内部路径对用户毫无意义，还把消息挤到下面。
        // 标题栏那行「peer=xxxx · 本会话 N 条」一直在，条数对不上时照样看得出来。
        {
            String cr = a.comm == null ? "" : a.comm.lastCloseReason(peer);
            if (msgs.isEmpty()) {
                String diag = a.chats == null ? "" : a.chats.dumpChats();
                LinearLayout db = UI.card(a, 12);
                db.addView(UI.bold(db, "诊断 · 本会话 0 条", 11.5f, UI.AMBER));
                UI.space(db, a, 6);
                db.addView(UI.tv(db, "本机存着的会话：" + "\n" + (diag == null ? "" : diag), 10f, UI.MUTED));
                if (!cr.isEmpty()) {
                    UI.space(db, a, 4);
                    db.addView(UI.tv(db, "最近一次掉线原因：" + cr, 10f, UI.RED));
                }
                list.addView(db, UI.mt(-1, -2, 4, a));
            } else if (!cr.isEmpty()) {
                // 有消息、但这条连接刚断过：只留这一行，别把整块诊断糊到聊天记录上面
                LinearLayout note = UI.card(a, 10);
                note.addView(UI.tv(note, "最近一次掉线原因：" + cr, 10f, UI.RED));
                list.addView(note, UI.mt(-1, -2, 4, a));
            }
        }

        if (msgs.isEmpty()) {
            LinearLayout tip = UI.card(a, 14);
            tip.addView(UI.tv(tip, "这是你和「" + f.display() + "」的第一条消息。"
                    + "\n\n两台手机都连着时是即时的；连不上时，消息存在你的手机里，"
                    + "等他上线再送过去——没有服务器替你们存。", 12f, UI.MUTED));
            list.addView(tip);
        }
        long lastTs = 0;
        int n = 0;
        for (Chat.Msg m : msgs) {
            try {
                // 隔 5 分钟插一条时间分隔（微信是 5 分钟）。
                // 第一条必须无条件插：以前写的是 m.ts - 0 > 10 分钟，靠 m.ts 足够大
                // 才恰好成立——那是巧合，不是判断。
                if (lastTs == 0 || m.ts - lastTs > 5 * 60 * 1000) {
                    TextView t = UI.tv(a, timeLabel(m.ts), 10.5f, UI.MUTED);
                    t.setGravity(Gravity.CENTER);
                    t.setPadding(0, UI.dp(a, n == 0 ? 2 : 10), 0, UI.dp(a, 2));
                    list.addView(t);
                }
                lastTs = m.ts;
                n++;
                list.addView(bubble(a, peer, m), UI.mt(-1, -2, 8, a));
            } catch (Throwable e) {
                // 单条渲染失败不能把整屏拖成空白：显示一条占位，写明是哪条坏了
                TextView bad = UI.tv(a, "[这条消息渲染失败：" + (m == null ? "null" : m.id)
                        + " " + e.getClass().getSimpleName() + "]", 11f, UI.RED);
                list.addView(bad, UI.mt(-1, -2, 8, a));
            }
        }
        sv.addView(list);
        // 关键修复：消息区要垂直填满剩余空间，必须 height=0 + weight=1（和 shell()
        // 里的正确写法一致）。之前误用 lpW(0,1f)=「width=0,height=WRAP_CONTENT」，
        // 导致 ScrollView 在 vertical 父容器里测量异常、高度被算成 0——这就是
        // 「列表页有 27 条消息、点进去却一片空白」的根因。
        LinearLayout.LayoutParams svp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0);
        svp.weight = 1;
        root.addView(sv, svp);

        // 只在「这一屏真的挂上去了」之后才认：build 中途 return 时不会误指
        liveList = list;
        liveSv = sv;
        livePeer = peer;
        liveLastTs = lastTs;
        liveMsgCount = msgs.size();
        liveIds.clear();
        for (Chat.Msg m : msgs) if (m != null && m.id != null) liveIds.add(m.id);
        liveStateSig = a.chats == null ? "" : a.chats.stateSigOf(peer);   // 这一屏画完之后的状态基准
        android.util.Log.i("anzuo", "chat 重建 " + (peer == null ? "" : peer.substring(0,
                Math.min(8, peer.length()))) + " 条数=" + msgs.size());

        // 滚动策略：首次进入（或换了一个会话）→ 滚到底；数据刷新重建同一会话 →
        // 恢复之前的位置，绝不强制滚到底。这样「连接隔几秒抖一下」不会再打断
        // 用户往上翻记录。
        final int restoreY = lastScrollY;
        sv.post(new Runnable() {
            public void run() {
                if (!isRefresh) {
                    sv.fullScroll(View.FOCUS_DOWN);
                    lastScrollY = sv.getScrollY();
                } else if (restoreY >= 0) {
                    sv.scrollTo(0, restoreY);
                }
            }
        });

        // ---------------- 输入区 ----------------
        LinearLayout tools = UI.row(a);
        tools.setPadding(UI.dp(a, 12), UI.dp(a, 4), UI.dp(a, 12), UI.dp(a, 4));
        TextView pic = chip(a, "图片", UI.MUTED);
        UI.press(pic, new Runnable() {
            public void run() {
                a.pickImage(peer, 201);
            }
        });
        tools.addView(pic);
        TextView vid = chip(a, "视频", UI.MUTED);
        LinearLayout.LayoutParams lp2 = UI.lp(-2, -2);
        lp2.leftMargin = UI.dp(a, 6);
        UI.press(vid, new Runnable() {
            public void run() {
                a.pickVideo(peer);
            }
        });
        tools.addView(vid, lp2);

        final TextView hold = chip(a, "按住说话", UI.GREEN);
        LinearLayout.LayoutParams lp3 = UI.lp(-2, -2);
        lp3.leftMargin = UI.dp(a, 6);
        hold.setTag("idle");
        hold.setOnTouchListener(new View.OnTouchListener() {
            public boolean onTouch(View v, MotionEvent e) {
                if (e.getAction() == MotionEvent.ACTION_DOWN) {
                    if (a.needAudioPermission()) {
                        a.askAudio();
                        return true;
                    }
                    if (a.startVoice()) {
                        hold.setText("松开发送");
                        hold.setBackground(UI.box(UI.alpha(UI.RED, 0.22f), 999, UI.RED, 0.9f, a));
                    }
                    return true;
                }
                if (e.getAction() == MotionEvent.ACTION_UP || e.getAction() == MotionEvent.ACTION_CANCEL) {
                    hold.setText("按住说话");
                    hold.setBackground(UI.box(UI.alpha(UI.GREEN, 0.18f), 999, UI.GREEN, 0.8f, a));
                    final long dur = a.stopVoice();
                    if (dur > 0 && a.voiceFile() != null) {
                        sendVoice(a, peer, a.voiceFile(), dur);
                    }
                    return true;
                }
                return false;
            }
        });
        tools.addView(hold, lp3);
        root.addView(tools);

        LinearLayout bar2 = UI.row(a);
        bar2.setPadding(UI.dp(a, 8), UI.dp(a, 2), UI.dp(a, 12), UI.dp(a, 14));

        final LinearLayout panel = UI.col(a);        // 表情面板，内容在下面填

        final EditText in = a.input("说点什么…", false);
        // 草稿按会话取：全局单例会把 A 打了一半的字带给 B（v1.05 修）
        final String draft0 = a.draftFor(peer);
        in.setText(draft0);
        in.setMaxLines(4);
        if (!draft0.isEmpty()) in.setSelection(draft0.length());
        // 草稿实时回写：消息到达会重绘这一屏，不写回去就把用户打了一半的字弄没了
        in.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a1, int a2, int a3) {
            }

            public void onTextChanged(CharSequence s, int a1, int a2, int a3) {
            }

            public void afterTextChanged(android.text.Editable s) {
                a.setDraft(peer, s.toString());
            }
        });

        // 表情放在输入框左边：这是用得最多的一个键，不该躲在工具行里
        final TextView emo = UI.tv(a, "🙂", 20f, UI.MUTED);
        emo.setGravity(Gravity.CENTER);
        emo.setPadding(UI.dp(a, 6), UI.dp(a, 6), UI.dp(a, 6), UI.dp(a, 6));
        UI.press(emo, new Runnable() {
            public void run() {
                emojiOpen = !emojiOpen;
                panel.setVisibility(emojiOpen ? View.VISIBLE : View.GONE);
                emo.setTextColor(emojiOpen ? UI.BLUE : UI.MUTED);
                if (emojiOpen) {
                    fillEmojiPanel(a, panel, in);
                    if (liveSv != null) liveSv.post(new Runnable() {
                        public void run() {
                            liveSv.fullScroll(View.FOCUS_DOWN);
                        }
                    });
                }
            }
        });
        bar2.addView(emo);
        bar2.addView(in, UI.lpW(0, 1f));

        TextView send = UI.button(a, "发送", UI.BLUE, 0xFFFFFFFF);
        LinearLayout.LayoutParams slp = UI.lp(-2, -2);
        slp.leftMargin = UI.dp(a, 8);
        UI.press(send, new Runnable() {
            public void run() {
                String t = in.getText().toString();
                if (t.trim().isEmpty()) return;
                Chat.Msg m = a.comm.sendText(peer, t);
                if (m == null) {
                    // 一个字都不清空：用户打的东西不能因为一次失败就没了
                    a.toast(a.comm.ready() ? "没发出去：签名失败，检查账号是否完整"
                            : "还没登录，先完成注册再发");
                    return;
                }
                in.setText("");
                a.setDraft(peer, "");
                echo(a, peer, m);
                if (liveSv != null) liveSv.post(new Runnable() {
                    public void run() {
                        liveSv.fullScroll(View.FOCUS_DOWN);
                        lastScrollY = liveSv.getScrollY();
                    }
                });
            }
        });
        bar2.addView(send, slp);
        root.addView(bar2);

        // ---------------- 表情面板 ----------------
        panel.setVisibility(emojiOpen ? View.VISIBLE : View.GONE);
        emo.setTextColor(emojiOpen ? UI.BLUE : UI.MUTED);
        if (emojiOpen) fillEmojiPanel(a, panel, in);
        root.addView(panel);

        return root;
    }

    /**
     * 表情面板：四个分组，8 列网格。
     *
     * 点一下插到光标位置而不是直接发出去——表情常常是夹在话里的，
     * 「点一下发出一整个表情」用两次就会烦。
     */
    static void fillEmojiPanel(final MainActivity a, final LinearLayout panel, final EditText in) {
        panel.removeAllViews();
        panel.setBackground(UI.box(UI.CARD, 0, UI.LINE, 0.6f, a));
        panel.setPadding(UI.dp(a, 10), UI.dp(a, 8), UI.dp(a, 10), UI.dp(a, 8));

        LinearLayout tabs = UI.row(a);
        for (int i = 0; i < Emoji.groupCount(); i++) {
            final int gi = i;
            boolean on = i == emojiGroup;
            TextView t = UI.tv(a, Emoji.name(i), 12f, on ? UI.BLUE : UI.MUTED);
            t.setPadding(UI.dp(a, 10), UI.dp(a, 5), UI.dp(a, 10), UI.dp(a, 5));
            if (on) t.setBackground(UI.box(UI.blend(UI.BLUE, UI.CARD, 0.82f), 999, a));
            UI.press(t, new Runnable() {
                public void run() {
                    emojiGroup = gi;
                    fillEmojiPanel(a, panel, in);
                }
            });
            LinearLayout.LayoutParams lp = UI.lp(-2, -2);
            if (i > 0) lp.leftMargin = UI.dp(a, 6);
            tabs.addView(t, lp);
        }
        panel.addView(tabs);

        ScrollView sc = new ScrollView(a);
        LinearLayout grid = UI.col(a);
        grid.setPadding(0, UI.dp(a, 6), 0, 0);
        String[] g = Emoji.group(emojiGroup);
        LinearLayout line = null;
        for (int i = 0; i < g.length; i++) {
            if (i % 8 == 0) {
                line = UI.row(a);
                grid.addView(line);
            }
            final String ch = g[i];
            TextView t = UI.tv(a, ch, 22f, UI.TEXT);
            t.setGravity(Gravity.CENTER);
            UI.press(t, new Runnable() {
                public void run() {
                    insert(in, ch);
                }
            });
            line.addView(t, new LinearLayout.LayoutParams(0, UI.dp(a, 44), 1f));
        }
        sc.addView(grid);
        panel.addView(sc, UI.lp(-1, UI.dp(a, 176)));
    }

    /**
     * 连接状态抖动时，只刷顶栏这一行，绝不重建整屏。
     *
     * 为什么单独拆出来：连接在「已连接↔未连接」之间来回跳（握手、判死、
     * 重拨）会触发一堆 fire，如果每次都整屏 go("chat:…") 重建，用户看到的
     * 就是持续的频闪。状态变了只改文字；只有消息条数真变了才值得重建。
     */
    static void refreshOnline(MainActivity a, String peer) {
        if (a == null || liveStatus == null || livePeer == null || !peer.equals(livePeer)) return;
        boolean on = a.comm.online(peer);
        boolean confirmed = !on && a.comm.relayConfirmed(peer);
        boolean hasRelay = !on && a.comm.relayAvailable();
        boolean off = !on && a.comm.peerOffline(peer);
        liveStatus.setText(on ? "已连接"
                : (off ? "对方不在线 · 消息会暂存"
                : (confirmed ? "经桥可达"
                : (hasRelay ? "有中继 · 待验证" : "未连接 · 消息会暂存"))));
        liveStatus.setTextColor(on ? UI.GREEN : (off ? UI.MUTED : (confirmed ? UI.BLUE : (hasRelay ? UI.AMBER : UI.MUTED))));
    }

    static void insert(EditText in, String s) {
        try {
            int st = in.getSelectionStart();
            if (st < 0) st = in.getText().length();
            in.getText().insert(st, s);
        } catch (Exception e) {
            in.append(s);
        }
    }

    /**
     * 把「我刚发出去的这条」放进当前这一屏。
     *
     * 这是本地回显，不是渲染远端事件：消息已经签好名、写进自己的盘了，
     * 剩下的事只有一件——让我看见它。所以这里不依赖任何回调、不重建整屏。
     */
    static void echo(MainActivity a, String peer, Chat.Msg m) {
        if (a == null || m == null) return;
        if (a.chats != null) {
            boolean onDisk = false;
            for (Chat.Msg x : a.chats.list(peer)) {
                if (x.id.equals(m.id)) {
                    onDisk = true;
                    break;
                }
            }
            // 正常情况这里一定是 true；不是就补一次落盘，绝不让自己的消息只在内存里活一次
            if (!onDisk) a.chats.append(peer, m);
        }
        if (liveList == null || !peer.equals(livePeer)) {
            android.util.Log.i("anzuo", "echo 当前屏不是这个会话，跳过 id=" + m.id);
            return;
        }

        // 整屏重建已经替我们画过这条了（离线发送时的典型时序）：只把基准对齐，
        // 不再补第二个气泡。这就是「只发一条、聊天窗却有两条同样的字」的根因——
        // 两条都是真消息，只是同一条被画了两遍。
        if (liveIds.contains(m.id)) {
            android.util.Log.i("anzuo", "echo 跳过：整屏重建已画过 id=" + m.id
                    + " 屏上 " + liveIds.size() + " 条");
            if (a.chats != null) {
                liveMsgCount = a.chats.list(peer).size();
                liveStateSig = a.chats.stateSigOf(peer);
            }
            return;
        }
        android.util.Log.i("anzuo", "echo 补画一条 id=" + m.id + " 屏上 " + liveIds.size() + " 条");

        // 与整体渲染同一套规则：隔 5 分钟插分隔，条目间距 8dp
        if (liveLastTs == 0 || m.ts - liveLastTs > 5 * 60 * 1000) {
            TextView t = UI.tv(a, timeLabel(m.ts), 10.5f, UI.MUTED);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, UI.dp(a, 10), 0, UI.dp(a, 2));
            liveList.addView(t);
        }
        liveLastTs = m.ts;
        liveList.addView(bubble(a, peer, m), UI.mt(-1, -2, 8, a));
        liveIds.add(m.id);
        // 本地回显加了一条：同步条数基准，否则下一条 onChange 会以为「条数变了」
        // 又触发一次整屏重建，把用户刚看到的频闪再演一遍。
        // 基准直接取存储条数而不是自增：中间万一还有别的路径落过盘，自增会对不上。
        liveMsgCount = a.chats == null ? liveMsgCount + 1 : a.chats.list(peer).size();
        // 回显的气泡此时是「发送中」（state=ST_SENT），状态基准要跟着走，
        // 否则下一次 onChange 会以为「状态变了」而白重建一次。
        if (a.chats != null) liveStateSig = a.chats.stateSigOf(peer);
        // 新消息到达（发/收）滚到底，这是用户期待的行为；同时记下新位置，
        // 供下一次「数据刷新重建」时恢复，别让刷新又把人拽回旧位置。
        if (liveSv != null) {
            liveSv.post(new Runnable() {
                public void run() {
                    liveSv.fullScroll(View.FOCUS_DOWN);
                    lastScrollY = liveSv.getScrollY();
                }
            });
        }
    }

    static void startCall(MainActivity a, String peer, int kind) {
        // 不再先查「在线」：连接可能正在重建，这时候弹「未连接」等于把用户挡在门外。
        // dial 自己会催一次连接，最多等 10 秒。
        if (Call.busy()) {
            a.toast("正在通话中");
            return;
        }
        if (a.needAudioPermission()) {
            a.askAudio();
            a.toast("通话需要麦克风权限，授权后再点一次");
            return;
        }
        // 视频通话还必须有相机权限：缺了它 openCamera() 里 Camera.open 会直接失败，
        // 通话接是接通了，画面却是黑的/空的——所以这里必须先拦住。
        if (kind == Call.VIDEO && a.needCameraPermission()) {
            a.askCamera();
            a.toast("视频通话需要相机权限，授权后再点一次");
            return;
        }
        if (Call.dial(peer, kind)) a.go("call");
        else a.toast(Call.lastError.isEmpty() ? "现在不能发起通话" : Call.lastError);
    }

    static TextView chip(MainActivity a, String s, int color) {
        TextView t = UI.tv(a, s, 12f, color);
        t.setPadding(UI.dp(a, 10), UI.dp(a, 6), UI.dp(a, 10), UI.dp(a, 6));
        t.setBackground(UI.box(UI.blend(color, UI.BG, 0.80f), 999, color, 0.8f, a));
        return t;
    }

    static void sendVoice(final MainActivity a, final String peer, final File f, final long dur) {
        new Thread(new Runnable() {
            public void run() {
                final Chat.Msg sent = a.comm.sendMedia(peer, Chat.VOICE, f, "", dur);
                a.runOnUiThread(new Runnable() {
                    public void run() {
                        if (sent != null) echo(a, peer, sent);
                    }
                });
            }
        }).start();
    }

    // ============================================================ 气泡
    /**
     * 系统提示的显示文本。
     *
     * <p>v1.00 之前的通话记录只有「视频通话 · 时长 00:42」，没有开始时刻。
     * 这里不重写历史文件，而是在渲染时补出来——具体倒推规则见
     * {@link CallLog#upgrade}（那边不依赖 Android，能在桌面单测里断言）。
     */
    static String sysText(Chat.Msg m) {
        return CallLog.upgrade(m.body, m.ts, m.mdur);
    }

    static View bubble(final MainActivity a, final String peer, final Chat.Msg m) {
        // 系统提示（通话记录、入群等本地事件）：不占左右两栏，居中一条小灰字，
        // 不带头像、不带四态。和微信里的「通话时长 xx:xx」提示条一个意思。
        if (m.kind == Chat.SYSTEM) {
            LinearLayout wrap = UI.col(a);
            wrap.setGravity(Gravity.CENTER_HORIZONTAL);
            TextView t = UI.tv(a, sysText(m), 11f, UI.MUTED);
            t.setGravity(Gravity.CENTER);
            t.setPadding(UI.dp(a, 16), UI.dp(a, 4), UI.dp(a, 16), UI.dp(a, 4));
            wrap.addView(t);
            return wrap;
        }
        boolean out = m.out;
        LinearLayout line = UI.row(a);
        line.setGravity(out ? (Gravity.RIGHT | Gravity.TOP) : (Gravity.LEFT | Gravity.TOP));

        // 气泡最大宽度：留出头像（32dp）与两侧间距，别让一条长消息横贯整屏
        int maxW = (int) (a.getResources().getDisplayMetrics().widthPixels * 0.62f);

        LinearLayout box = UI.col(a);
        box.setBackground(UI.box(out ? 0xFF1D4E8F : UI.CARD2, 14,
                out ? 0xFF2A63B0 : UI.LINE, 1, a));
        box.setPadding(UI.dp(a, 11), UI.dp(a, 9), UI.dp(a, 11), UI.dp(a, 9));

        if (m.kind == Chat.IMAGE) {
            File f = a.comm.media == null ? null : a.comm.media.file(m.mh);
            if (f != null && f.exists()) {
                ImageView iv = new ImageView(a);
                iv.setImageBitmap(decode(f, 700));
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                int w = Math.min(maxW, UI.dp(a, 190));
                iv.setLayoutParams(new LinearLayout.LayoutParams(w, (int) (w * 0.75)));
                iv.setBackground(UI.box(0xFF0B1220, 10, a));
                final File ff = f;
                UI.press(iv, new Runnable() {
                    public void run() {
                        ScreenMedia.show(a, ff, false);
                    }
                });
                box.addView(iv);
            } else {
                box.addView(UI.tv(a, ScreenMoments.fileState(a, m.mh), 13f, UI.MUTED));
            }
            if (!m.body.isEmpty()) {
                UI.space(box, a, 6);
                TextView cap = UI.tv(a, m.body, 14f, UI.TEXT);
                cap.setMaxWidth(maxW);
                box.addView(cap);
            }
        } else if (m.kind == Chat.VOICE) {
            final File f = a.comm.media == null ? null : a.comm.media.file(m.mh);
            LinearLayout vr = UI.row(a);
            String label = (out ? "" : "▷ ") + (m.mdur / 1000) + "″ 语音";
            TextView t = UI.tv(a, label, 14f, UI.TEXT);
            vr.addView(t);
            if (f == null || !f.exists()) {
                TextView st = UI.tv(a, "  " + a.comm.progress(m.mh) + "%", 11f, UI.MUTED);
                vr.addView(st);
            }
            UI.press(vr, new Runnable() {
                public void run() {
                    if (f == null || !f.exists()) {
                        a.toast("音频还没收到，等对方在线时自动补齐");
                        return;
                    }
                    play(a, f);
                }
            });
            box.addView(vr);
        } else if (m.kind == Chat.VIDEO) {
            final File f = a.comm.media == null ? null : a.comm.media.file(m.mh);
            LinearLayout vr = UI.row(a);
            vr.addView(UI.tv(a, "▶", 18f, UI.PURPLE));
            LinearLayout vc = UI.col(a);
            vc.setPadding(UI.dp(a, 8), 0, 0, 0);
            vc.addView(UI.tv(a, "视频 " + (m.mdur / 1000) + "″", 14f, UI.TEXT));
            vc.addView(UI.tv(a, Wire.bytes(m.msize), 10.5f, UI.MUTED));
            vr.addView(vc);
            if (f == null || !f.exists()) {
                vr.addView(UI.tv(a, "  " + a.comm.progress(m.mh) + "%", 11f, UI.MUTED));
            }
            UI.press(vr, new Runnable() {
                public void run() {
                    if (f == null || !f.exists()) {
                        a.toast("视频还没收到（" + a.comm.progress(m.mh) + "%）");
                        return;
                    }
                    ScreenMedia.show(a, f, true);
                }
            });
            box.addView(vr);
        } else {
            // 只有表情的消息放大：一个 😀 和一行汉字同字号，等于没表情。
            // 必须给文字设 maxWidth，否则一条超长消息会撑到整屏宽、贴到对侧边缘。
            TextView t = UI.tv(a, m.body, Emoji.bubbleSp(m.body), UI.TEXT);
            t.setMaxWidth(maxW);
            box.addView(t);
        }

        // 时间与四态并排放在气泡下方（微信/QQ 都是这个位置）。
        // 以前时间是「和上一条隔了 10 分钟才插一行」，于是大部分消息没有时间——
        // 对着一屏消息分不清谁先谁后，也看不出对方那句是几点说的。
        LinearLayout col = UI.col(a);
        col.setGravity(out ? Gravity.RIGHT : Gravity.LEFT);
        col.addView(box, UI.lp(-2, -2));

        String meta = hmm(m.ts);
        if (out) {
            // 四态（D55）：没有 ACK 就不能说「已送达」。文案描述我做了什么，
            // 不断言对方的状态——断网和关机在协议层长得一模一样。
            meta += " · " + stateLabel(a, m);
        }
        TextView st = UI.tv(a, meta, 9.5f,
                out && (m.state == Chat.Msg.ST_STORED || m.state == Chat.Msg.ST_DRAFT)
                        ? UI.AMBER : UI.MUTED);
        st.setPadding(UI.dp(a, 4), UI.dp(a, 3), UI.dp(a, 4), 0);
        // 状态行不进 col（气泡那一列）：那一列的宽度会被气泡撑定，气泡越短被裁得越狠
        // ——真机实测：气泡「2222」下「04:27 · 对方不在线」只剩「04:27 · 对」。
        // 试过 setHorizontallyScrolling（只管 TextView 自己怎么量）和 col.setMinimumWidth
        // （量出来偏小，342 的需求只给到 229），都不够。
        // 干脆让它单独占一行，宽度就是整行宽，怎么都够。
        st.setSingleLine(true);

        int av = UI.dp(a, 32);
        if (out) {
            col.setPadding(0, 0, 0, 0);
            // col 用 UI.col() 创建时默认是 MATCH_PARENT 宽：在水平 line 里它会把
            // 整行占满，头像被挤出屏幕右缘，气泡贴死右边界被裁、状态文字也错位
            // （跑到最左、首字被切）。改成 WRAP_CONTENT 让这一列按内容自适应，
            // 气泡和「18:44 · 已送达」才真正跟头像并排、整体靠右。
            line.addView(col, UI.lp(-2, -2));
            line.addView(meAvatar(a, 32), avatarLp(a, av, true));
        } else {
            Chat.Friend fr = a.chats == null ? null : a.chats.friend(peer);
            if (fr != null) {
                line.addView(ScreenChats.avatar(a, fr, 32), avatarLp(a, av, false));
            } else {
                // 好友被删了但会话还在：留一个同宽占位，别让气泡顶到屏幕边缘
                line.addView(new View(a), avatarLp(a, av, false));
            }
            line.addView(col, UI.lp(-2, -2));
        }
        // 外层再套一列：上面是「气泡 + 头像」那一行，下面是状态行。
        // 状态行在这里拿到的是整行宽度，不会再被短气泡裁字。
        // 入站消息左边缩进一个头像宽，让时间对齐气泡左缘而不是贴到屏幕边。
        LinearLayout outer = UI.col(a);
        outer.setGravity(out ? Gravity.RIGHT : Gravity.LEFT);
        outer.addView(line, UI.lp(-2, -2));
        LinearLayout.LayoutParams slp = UI.lp(-2, -2);
        if (!out) slp.leftMargin = UI.dp(a, 32 + 8);
        outer.addView(st, slp);
        return outer;
    }

    /** 头像的位置参数：头像贴顶（微信也是头顶对齐），与气泡之间 8dp */
    static LinearLayout.LayoutParams avatarLp(MainActivity a, int px, boolean right) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(px, px);
        if (right) lp.leftMargin = UI.dp(a, 8);
        else lp.rightMargin = UI.dp(a, 8);
        return lp;
    }

    /** 「我」的头像：和好友一样是首字色块，但用固定的蓝，避免和对方撞色 */
    static View meAvatar(MainActivity a, int sizeDp) {
        // 自己也可以有头像：以前这里写死一个蓝色首字，换过头像之后自己那一侧却不跟着变
        return ScreenChats.myAvatar(a, sizeDp);
    }

    /** 发出消息的状态文案（只有自己发的才有） */
    /**
     * 四态文案（D55 / D78）。
     *
     * 说人话，只说自己知道的事：
     *   「发送中」  = 字节已经写进通道，正在等对方 ACK（最多 10 秒）
     *   「已送达」  = 收到对方的 ACK，这是唯一的确证
     *   「待发送」  = 还没送出去，会继续重试
     *   「对方不在线」= 桥明确回了 NO_PEER，此刻他确实连不上
     *
     * 以前 ST_SENT 写成「已发出」，用户读成「已发送成功」，于是「都没收到却提示已发送」。
     * 写进 socket 只证明本机内核收下了这串字节，不证明任何人收到了它。
     */
    static String stateLabel(MainActivity a, Chat.Msg m) {
        if (m.state == Chat.Msg.ST_DELIVERED) return "已送达";
        if (m.state == Chat.Msg.ST_SENT) return "发送中";
        if (m.state == Chat.Msg.ST_STORED) {
            boolean off = a != null && a.comm != null && a.comm.peerOffline(m.to);
            return off ? "对方不在线" : "待发送";
        }
        return "待发送";
    }

    /** 时:分。所有消息都带，不再只在「隔了 10 分钟」时出现 */
    static String hmm(long ts) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(ts);
        return String.format("%02d:%02d", c.get(java.util.Calendar.HOUR_OF_DAY),
                c.get(java.util.Calendar.MINUTE));
    }

    static void play(final MainActivity a, File f) {
        try {
            if (player != null) {
                player.release();
                player = null;
            }
            player = new MediaPlayer();
            player.setDataSource(f.getAbsolutePath());
            player.prepare();
            player.start();
            player.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                public void onCompletion(MediaPlayer mp) {
                    mp.release();
                    if (player == mp) player = null;
                }
            });
        } catch (Exception e) {
            a.toast("播放失败：" + e.getMessage());
        }
    }

    static Bitmap decode(File f, int maxPx) {
        try {
            BitmapFactory.Options probe = new BitmapFactory.Options();
            probe.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getAbsolutePath(), probe);
            int scale = 1;
            while (probe.outWidth / scale > maxPx) scale *= 2;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = scale;
            return BitmapFactory.decodeFile(f.getAbsolutePath(), o);
        } catch (Exception e) {
            return null;
        }
    }

    /** ID 太长，占位显示时只取前 6 位，够认人又不占地方 */
    static String shortId(String id) {
        if (id == null || id.isEmpty()) return "未知";
        return id.length() <= 6 ? id : id.substring(0, 6);
    }

    /**
     * 时间分隔条：今天 / 昨天 / 日期。
     *
     * 「14:32」单独出现会让人以为就是今天——隔夜再打开时最容易误读，
     * 所以只要不是今天，就把「昨天」或日期写在前面。
     */
    static String timeLabel(long ts) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(ts);
        java.util.Calendar now = java.util.Calendar.getInstance();
        String hm = String.format("%02d:%02d", c.get(java.util.Calendar.HOUR_OF_DAY),
                c.get(java.util.Calendar.MINUTE));

        int cd = c.get(java.util.Calendar.DAY_OF_YEAR);
        int cy = c.get(java.util.Calendar.YEAR);
        int nd = now.get(java.util.Calendar.DAY_OF_YEAR);
        int ny = now.get(java.util.Calendar.YEAR);

        if (cy == ny && cd == nd) return "今天 " + hm;
        // 昨天：把今天往前推一天再比日号，跨月跨年都对
        java.util.Calendar y = (java.util.Calendar) now.clone();
        y.add(java.util.Calendar.DAY_OF_YEAR, -1);
        if (cy == y.get(java.util.Calendar.YEAR) && cd == y.get(java.util.Calendar.DAY_OF_YEAR)) {
            return "昨天 " + hm;
        }
        String md = (c.get(java.util.Calendar.MONTH) + 1) + "月" + c.get(java.util.Calendar.DAY_OF_MONTH) + "日";
        return (cy == ny ? md : cy + "年" + md) + " " + hm;
    }
}
