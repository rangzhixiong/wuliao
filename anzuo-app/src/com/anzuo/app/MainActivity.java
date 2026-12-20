package com.anzuo.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {

    public Model.AppState st;
    public Store store;
    public List<Wire.Ev> evs = new ArrayList<Wire.Ev>();
    private FrameLayout root;
    public int tab = 0;
    public String lastScreen = "welcome";
    private boolean pendingScan = false;
    /** 点接听时若缺相机/麦克风权限，先记下「待接听」，授权后自动接听，别让用户再点一次 */
    private boolean pendingAccept = false;
    /** 上一次 onChange 时通话是否占线：用来检测「通话刚结束」，好摘掉悬浮条 */
    private boolean wasCallBusy = false;

    public Comm comm;
    public MsgStore chats;

    // 选图/选视频之后要发到哪个会话
    public String composePeer = "";
    /**
     * 输入框草稿：消息到达会触发重绘，不能把用户打了一半的字弄丢。
     *
     * 按会话分开放（v1.05）：以前只有一个全局串，从 A 的聊天退回列表再进 B，
     * B 的输入框里躺着 A 的半句话，一点「发送」就发给了 B——比丢草稿严重得多。
     */
    private final java.util.Map<String, String> drafts = new java.util.HashMap<String, String>();

    public String draftFor(String peer) {
        if (peer == null) return "";
        synchronized (drafts) {
            String s = drafts.get(peer);
            return s == null ? "" : s;
        }
    }

    public void setDraft(String peer, String s) {
        if (peer == null) return;
        synchronized (drafts) {
            if (s == null || s.isEmpty()) drafts.remove(peer);
            else drafts.put(peer, s);
        }
    }
    private static final int REQ_IMAGE = 201, REQ_VIDEO = 202, REQ_MOMENT_IMG = 203,
            REQ_AVATAR = 204, REQ_SCAN_IMG = 205;

    private MediaRecorder recorder;
    private File voiceFile;
    private long voiceStart;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Crypto.init(this);
        store = new Store(this);
        st = store.load();
        evs = store.ledger();

        comm = Comm.get(this);
        comm.chainStore = store;        // 目录快照要写进账本（D69）
        Call.init(comm, this);

        Window w = getWindow();
        w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        w.setStatusBarColor(0xFF0B1220);
        w.setNavigationBarColor(0xFF0B1220);
        if (Build.VERSION.SDK_INT >= 23) {
            w.getDecorView().setSystemUiVisibility(0);
        }

        root = new FrameLayout(this);
        root.setBackground(UI.grad(this));
        setContentView(root);

        if (st.contents.isEmpty()) st.contents.addAll(Data.seed());
        bindIdentity();
        refreshFromLedger();

        comm.listener = new Comm.Listener() {
            public void onChange(final String peer) {
                runOnUiThread(new Runnable() {
                    public void run() {
                        // 头像可能是在通信层被改的（从好友那里捡回来、或对方报了更新的版本），
                        // 这里同步回账号，免得下次启动又变回空的（D71）
                        syncMyAvatar();
                        // 关键：通话「结束」检测要在任何 return 之前结算。
                        // 之前 wasCallBusy 只在方法末尾更新，而通话开始/进行中的 onChange
                        // 往往走中间某个 return 分支，导致 wasCallBusy 永远停在 false，
                        // 通话结束时「busy 从 true→false」的下降沿根本检测不到，
                        // 于是对方挂断后不会自动退回（语音/视频都不退）。
                        final boolean justEnded = wasCallBusy && !Call.busy();
                        wasCallBusy = Call.busy();
                        // 来电要打断一切：没有服务器，错过这通就没有第二次
                        if (Call.state == Call.RINGING && !"call".equals(lastScreen)) {
                            go("call");
                            return;
                        }
                        // 通话刚结束：busy 从 true 掉到 false。无论此刻停在哪一页，
                        // 都要重建一次，把顶部那条「通话中」悬浮条摘掉——
                        // 否则通话断了，绿条还挂在聊天页顶上，点了才跳到一个「已结束」的界面。
                        if (justEnded) {
                            // 正在通话页：对方挂断（或自己已挂）后应直接退回通话前的页面，
                            // 别停在通话页等用户再点一次「挂断」。go("call") 时已经把
                            // 通话前的页面压进 back 栈，这里弹栈即可。
                            if ("call".equals(lastScreen)) {
                                if (!back.isEmpty()) {
                                    show(back.remove(back.size() - 1));
                                } else {
                                    goTab(0);
                                }
                            } else {
                                show(lastScreen);
                            }
                            return;
                        }
                        if ("call".equals(lastScreen)) {
                            // 关键：通话进行中（busy 且不是「刚结束」）绝不能重建通话页。
                            // 通话页里有两个 SurfaceView（远端解码渲染目标 + 本地相机预览），
                            // 一旦 go("call") 重建，SurfaceView 销毁→decoderSurface/previewHolder
                            // 置空→解码器失去渲染目标、相机 preview 被打断，于是「只有声音
                            // 没画面」。而通话中 onChat 归一、消息到达等会高频 fire 触发
                            // onChange，若不拦下就会反复重建，相机也随之反复重启
                            // （模拟器「频繁请求相机权限」的来源）。
                            // 通话页自身的 tick（每 300ms）已负责更新时长/状态文字，
                            // 这里什么都不用做，直接 return 即可。
                            if (Call.busy()) return;
                            // 不在通话中（比如刚进通话页但还没拨通/响铃），才重建
                            go("call");
                            return;
                        }
                        if ("home".equals(lastScreen)) {
                            show("home");
                        } else if (lastScreen.startsWith("chat:")) {
                            String p = lastScreen.substring(5);
                            // 只关心「这个会话」的变化，别的会话/全局事件别来重建当前屏
                            if (peer != null && !peer.isEmpty() && !peer.equals(p)) return;
                            // 连接抖动会高频触发 fire：只有「消息条数」或「我发的消息状态」
                            // 真的变了才重建整屏；否则只局部刷顶栏的「已连接/未连接」。
                            //
                            // 为什么必须带上状态：ACK 回来只改 m.state、不改条数。
                            // 只看条数的话，气泡上的「发送中」永远不会翻成「已送达」——
                            // 对方早就收到了、ACK 也落盘了，界面却一直说在发。
                            int now = chats == null ? -1 : chats.list(p).size();
                            boolean stateChanged = chats != null
                                    && !chats.stateSigOf(p).equals(ScreenChat.liveStateSig);
                            if (now != ScreenChat.liveMsgCount || stateChanged) {
                                go(lastScreen);
                            } else {
                                ScreenChat.refreshOnline(MainActivity.this, p);
                            }
                        }
                    }
                });
            }
        };

        RelayService.start(this);
        askNotifications();

        if (!store.disclosed()) {
            go("disclose");
        } else if (st.account != null) {
            go("login");
        } else {
            go("welcome");
        }
    }

    /** 把身份交给通信层；顺带修正旧版本遗留的 ID（签名密钥派生方式改过） */
    private void bindIdentity() {
        if (st.account == null) return;
        byte[] sd = Base64.decode(st.account.seed);
        if (sd.length != 32) return;
        String id = Crypto.accountId(sd);
        if (!id.equals(st.account.id)) {
            st.account.id = id;
            store.save(st);
            toast("账号 ID 已按新的签名密钥重建，旧好友需重新扫码");
        }
        comm.setMe(id, sd, st.account.name);
        applyAvatarFromAccount();
        chats = comm.store;
        replayPending();     // 上次扫码留下的「要加谁」，进程重启也不会丢
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshFromLedger();
        RelayService.foreground = true;
        if ("home".equals(lastScreen)) show("home");
        else if ("call".equals(lastScreen)) go("call");
    }

    @Override
    protected void onPause() {
        super.onPause();
        RelayService.foreground = false;
        // 流量数字是攒在内存里、最多 15 秒才落盘一次（MsgStore.addRx）。
        // 退到后台很可能就再也回不来了，这时候补一次，别让最后那几帧白花。
        if (chats != null) chats.flushRx();
        // 刚改完备注就切后台，20 秒去抖会把它留在本机——这里强制发一次（D69）
        if (comm != null) comm.publishDir(true);
    }

    private void askNotifications() {
        if (Build.VERSION.SDK_INT < 33) return;
        try {
            if (checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 91);
            }
        } catch (Exception e) {
        }
    }

    public void refreshFromLedger() {
        evs = store.ledger();
        String myId = st.account == null ? null : st.account.id;
        st.contents = Ledger.project(evs, myId);
        markSampling();
    }

    public void setView(View v) {
        root.removeAllViews();
        root.addView(v, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    public void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    public void hideKeyboard() {
        try {
            InputMethodManager im = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (im != null && getCurrentFocus() != null)
                im.hideSoftInputFromWindow(getCurrentFocus().getWindowToken(), 0);
        } catch (Exception e) {
        }
    }

    public void markSampling() {
        if (st.account == null) return;
        for (Model.Content c : st.contents) c.caught = Crypto.sampled(st.account.id, c.id);
    }

    public void createAccount(String phrase, String nick) {
        Model.Account a = new Model.Account();
        // 种子由短语派生，不是随机数（D67）——这样「6 个词」才真的是账号本身，
        // 而不是「本地信封的密码」。派生 12 万轮 PBKDF2，大约几百毫秒，
        // 放在注册这一步完全可以接受。
        byte[] seed = Crypto.seedFromPhrase(phrase);
        a.id = Crypto.accountId(seed);
        a.derived = true;
        // 昵称不等于身份：重复、可改都不影响 a.id（D65）
        String nn = Chat.cleanNick(nick);
        a.name = nn.isEmpty() ? "用户" + a.id.substring(0, 4) : nn;
        a.env = Crypto.seal(phrase, seed, a.name);
        a.seed = Base64.encode(seed);
        a.registeredAt = System.currentTimeMillis();
        a.lastActive = a.registeredAt;
        a.balance = 0.0;
        a.todayEarn = 0.0;
        a.dayStamp = a.registeredAt / 86400000L;
        st.account = a;
        markSampling();
        store.save(st);
        comm.setMe(a.id, seed, a.name);
        applyAvatarFromAccount();
        chats = comm.store;
        tab = 0;
        go("home");
        replayPending();     // 欢迎页扫过码的话，这次才真正能加（D64）
    }

    /**
     * 短语能不能拿来登录/恢复：「6 个词，每个词是 1~32 个英文字母」。
     *
     * 不再要求每个词都在 2048 词表里。账号是 PBKDF2(整条短语字符串) 算出来的，
     * 跟词表没有关系；词表只用来**生成**短语（保证 66 位熵）。用词表卡登录会有
     * 两个实际后果：自定短语的老账号（例如桥用的 "apple banana cherry echo tiger river"）
     * 明明一直是同一个账号，却被判「短语不对」永远进不去；词表文件一旦缺了
     * （桌面端真的发生过），所有真实用户一起登不上。
     * 拼错的风险改由界面提示承担：不在词表的词也放行，但会明确警告。
     */
    public static boolean validPhrase(String p) {
        String[] w = Crypto.normalize(p == null ? "" : p).split(" ");
        if (w.length != 6) return false;
        for (String x : w) {
            if (x.isEmpty() || x.length() > 32) return false;
        }
        return true;
    }

    /** 短语里有没有词不在词表里（只用于提示「你可能拼错了」，不拦人） */
    public static String unknownWords(String p) {
        StringBuilder sb = new StringBuilder();
        for (String x : Crypto.normalize(p == null ? "" : p).split(" ")) {
            if (x.isEmpty() || Crypto.validWord(x)) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(x);
        }
        return sb.toString();
    }

    /**
     * 在新设备上凭 6 个词把账号找回来（D67）。
     *
     * 与 {@link #unlock} 的区别：unlock 是「这台设备本来就有账号，用短语解开本地信封」，
     * restore 是「这台设备什么都没有，短语直接就是账号」。后者以前根本不存在，
     * 于是卸载/换机之后只剩「创建新账号」一条路——用户看到的就是「装完不能登录」。
     *
     * 昵称找不回来（它不在链上、也不在短语里）：留空就先叫「用户xxxx」，
     * 等好友连上来，对方的备注与自己的改名都能把它覆盖回来。
     */
    public boolean restore(String phrase, String nick) {
        String p = Crypto.normalize(phrase == null ? "" : phrase);
        if (!validPhrase(p)) {
            lastAuthError = "短语是 6 个词，用空格分开，每个词只能是英文字母。";
            return false;
        }
        byte[] seed = Crypto.seedFromPhrase(p);
        String id = Crypto.accountId(seed);
        if (id.isEmpty()) {
            lastAuthError = "这台设备生成密钥失败，换个设备再试。";
            return false;
        }
        Model.Account a = new Model.Account();
        a.id = id;
        a.derived = true;
        String nn = Chat.cleanNick(nick);
        a.name = nn.isEmpty() ? "用户" + id.substring(0, 4) : nn;
        a.env = Crypto.seal(p, seed, a.name);
        a.seed = Base64.encode(seed);
        a.registeredAt = System.currentTimeMillis();
        a.lastActive = a.registeredAt;
        a.balance = 0.0;
        a.todayEarn = 0.0;
        a.dayStamp = a.registeredAt / 86400000L;
        st.account = a;
        markSampling();
        store.save(st);
        comm.setMe(id, seed, a.name);
        applyAvatarFromAccount();
        chats = comm.store;
        refreshFromLedger();   // 已经入过链的话，链上属于这个 ID 的记录立刻变成「我的」
        replayPending();
        // 身份刚定下来，链上那份加密通讯录现在能解了：解出来就并进好友表（D69）
        comm.tryApplyDir();
        return true;
    }

    /** 最近一次登录失败的说明，界面直接显示（比笼统的「短语不正确」有用） */
    public String lastAuthError = "";

    /**
     * 输入短语。
     *
     * 三条路径，按顺序试：
     *   ① 本机有账号 → 解信封（旧账号、新账号都走得通，AEAD 解不开就是短语错）
     *   ② 本机没账号 → 直接派生身份（restore）
     *   ③ 有账号但信封坏了 → 再试一次派生，ID 对得上才认（不能悄悄换成别人）
     */
    public boolean unlock(String phrase) {
        lastAuthError = "";
        String p = Crypto.normalize(phrase == null ? "" : phrase);
        if (st.account == null) return restore(p, "");
        String[] r = Crypto.open(p, st.account.env);
        if (r == null) {
            // 信封解不开：也许这是「短语派生」的账号而信封损坏了，核对 ID 再决定
            if (validPhrase(p)) {
                byte[] ds = Crypto.seedFromPhrase(p);
                if (Crypto.accountId(ds).equals(st.account.id)) {
                    st.account.seed = Base64.encode(ds);
                    st.account.derived = true;
                    store.save(st);
                    comm.setMe(st.account.id, ds, st.account.name);
                    applyAvatarFromAccount();
                    chats = comm.store;
                    replayPending();
                    comm.tryApplyDir();
                    return true;
                }
            }
            lastAuthError = "这 6 个词和本机账号对不上。"
                    + "（本机已有账号 " + Crypto.shortId(st.account.id) + "）";
            return false;
        }
        byte[] sd = hexToBytes(r[0]);
        st.account.seed = Base64.encode(sd);
        String id = Crypto.accountId(sd);
        if (!id.equals(st.account.id)) st.account.id = id;
        store.save(st);
        comm.setMe(id, sd, st.account.name);
        applyAvatarFromAccount();
        chats = comm.store;
        replayPending();
        comm.tryApplyDir();
        return true;
    }

    public static byte[] hexToBytes(String hex) {
        int n = hex.length() / 2;
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++)
            b[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        return b;
    }

    public void heartbeat() {
        if (st.account == null) return;
        st.account.lastActive = System.currentTimeMillis();
        store.save(st);
    }

    // ============================================================ 账本写入
    public void vote(Model.Content c, int v) {
        if (st.account == null) return;
        store.appendEvent(Wire.Ev.vote(c.id, st.account.id, v, System.currentTimeMillis()));
        double pay = 0.00012;
        st.account.balance += pay;
        st.account.todayEarn += pay;
        st.poolPaid += pay;
        refreshFromLedger();
        store.save(st);
        toast("已写入账本，+" + String.format("%.4f", pay) + " 币");
    }

    public void comment(Model.Content c, String text) {
        if (st.account == null || text == null || text.trim().isEmpty()) return;
        store.appendEvent(Wire.Ev.comment(c.id, st.account.id, text.trim(), System.currentTimeMillis()));
        refreshFromLedger();
    }

    public Model.Content find(String id) {
        for (Model.Content c : st.contents) if (c.id.equals(id)) return c;
        return null;
    }

    // ============================================================ 入链 + 加好友（同一个码）
    public void share() {
        go("share");
    }

    public void scan() {
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            pendingScan = true;
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 11);
            return;
        }
        go("scan");
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        boolean granted = res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED;
        if (code == 11) {
            pendingScan = false;
            if (granted) go("scan");
            else toast("没有相机权限，扫码用不了。可以改用「粘贴文本」。");
        } else if (code == 12 || code == 13) {
            // 通话接听时申请的麦克风(12)/相机(13)权限：授权后自动继续接听，
            // 不要停在「授权后再点一次」——否则用户漏点第二次，45 秒超时就挂断了。
            pendingAccept = false;
            if (granted) {
                Call.accept();
                go("call");
            } else {
                toast("没有相机/麦克风权限，视频通话无法接通");
            }
        }
    }

    /**
     * 扫码得到的一段文本：一件码做两件事——先拿账本，再加好友。
     * 加好友这一步不是「顺手做」的：账本只保证你看到同样的内容，
     * 好友才决定谁能给你发消息。
     */
    public void join(final String payload) {
        final Qr.Join j = Qr.parse(payload);
        if (!Wire.genesis16().equals(j.gen16)) {
            toast(Qr.reason(j.gen16, payload));
            return;
        }

        // 纯引导节点码（桥出码）：只存引导节点，不做账本同步、不做好友。
        if (j.bootOnly) {
            if (j.boot != null && j.boot.length > 0) {
                comm.store.mergeBootstraps(java.util.Arrays.asList(j.boot));
                comm.refreshBootstraps();
                StringBuilder sb = new StringBuilder();
                for (String b : j.boot) sb.append(sb.length() == 0 ? "" : "、").append(b);
                toast("已添加引导节点：" + sb);
            } else {
                toast("这张码里没有引导节点");
            }
            return;
        }

        // 码里可能带多个地址。**任何一条都不能丢**：模拟器就住在「不同网段」里，
        // 它靠 NAT 出站是通的——上一版把跨网段的 v4 当成「不可能」直接扔了，
        // 于是模拟器扫码时只剩 IPv6，而模拟器又恰好没有 IPv6，必然失败。
        // 现在只调顺序：同网段 v4 → 全局 v6 → 其它；没有 IPv6 出口就干脆不试 v6。
        final java.util.List<String> cand = j.candidates();
        final String myV4 = Net.localIp();
        final String myV6 = Net.globalV6();
        java.util.List<String> sameLan = new java.util.ArrayList<String>();
        java.util.List<String> v6s = new java.util.ArrayList<String>();
        java.util.List<String> others = new java.util.ArrayList<String>();
        for (String h : cand) {
            if (JoinDiag.isV6(h)) {
                if (myV6 != null && !myV6.isEmpty()) v6s.add(h);
            } else if (JoinDiag.same24(h, myV4)) {
                sameLan.add(h);
            } else {
                others.add(h);
            }
        }
        final java.util.List<String> tryList = new java.util.ArrayList<String>();
        tryList.addAll(sameLan);
        tryList.addAll(v6s);
        tryList.addAll(others);
        if (tryList.isEmpty()) tryList.addAll(cand);

        toast("正在连接 " + tryList.get(0) + ":" + j.port + "…");
        new Thread(new Runnable() {
            public void run() {
                int per = Math.max(2500, 9000 / Math.max(1, tryList.size()));
                Net.Result ok = null, last = null;
                String hit = null, lastHost = null;
                for (String h : tryList) {
                    Net.Result r = Net.sync(h, j.port, store.ledger(), per);
                    last = r;
                    lastHost = h;
                    if (r.ok) {
                        ok = r;
                        hit = h;
                        break;
                    }
                }
                final Net.Result res = ok != null ? ok : last;
                final String okHost = hit;
                final String failHost = lastHost != null ? lastHost : tryList.get(0);
                // 加好友和入链是两件事。
                //  · 没有账号：先把「要加谁」存下来，注册完再补（D64）——
                //    欢迎页就是在没有账号时扫码的，以前这一步会被静默丢掉。
                //  · 有账号：先落好友再连，连不上也要告诉用户原因，不能沉默。
                final boolean noAccount = st.account == null;
                // 扫码顺便交换去中心化引导节点：对方知道的公网锚点存下来，作为自举网络的入口
                if (j.boot != null && j.boot.length > 0) {
                    comm.store.mergeBootstraps(java.util.Arrays.asList(j.boot));
                    // 关键：store 存了还不够，必须喂给正在运行的 DHT 实例。
                    // 否则 DHT 的 lookup 起始列表永远为空，跨网查不到好友地址。
                    comm.refreshBootstraps();
                }
                if (!j.ref.isEmpty() && noAccount) savePending(j.ref, j.name, j.port, tryList);
                if (!j.ref.isEmpty() && !noAccount) {
                    comm.invite(tryList, j.port, j.ref, j.name, new Comm.InviteCb() {
                        public void done(final int code, final String peer, final String name,
                                         final String host, final int kind, final String why) {
                            runOnUiThread(new Runnable() {
                                public void run() {
                                    if (code == Comm.INV_OK) {
                                        toast("已加好友：" + (name == null || name.isEmpty()
                                                ? Crypto.shortId(peer) : name));
                                    } else if (code == Comm.INV_PENDING) {
                                        // 请求送到了，但要等对方在自己手机上点同意——
                                        // 这一步没人能替他做，所以话必须说清楚，别让人以为已经加上了
                                        toast("好友请求已送出，等对方在手机上点「同意」");
                                        tab = 1;
                                        go("home");
                                    } else if (code == Comm.INV_REFUSED) {
                                        toast("对方拒绝了这次好友请求");
                                    } else if (res != null && res.ok) {
                                        // 入链成功了，所以这里单独说「好友」这一步为什么没成
                                        explainInvite(code, peer, name, host, j.port, kind, why);
                                    }
                                }
                            });
                        }
                    });
                }
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (res != null && res.ok) {
                            store.mergeLedger(res.merged);
                            refreshFromLedger();
                            // 这条链上可能带着「我自己的加密通讯录」——别的设备写进去的。
                            // 已登录：当场解开并入表；还没登录：等输完 6 个词再说（D69）。
                            String dirNote = "";
                            if (st.account != null) {
                                int got = comm.tryApplyDir();
                                if (got > 0) dirNote = " · 通讯录恢复 " + got + " 人";
                            }
                            String extra = tryList.size() > 1 && okHost != null
                                    && !okHost.equals(tryList.get(0))
                                    ? "（备用地址 " + (JoinDiag.isV6(okHost) ? "IPv6" : okHost) + " 连上的）"
                                    : "";
                            String friend = (!j.ref.isEmpty() && noAccount)
                                    ? " · 创建账号后自动加对方为好友" : "";
                            toast("已入链 · 高度 #" + res.height + " · 收到 " + res.received + " 条"
                                    + extra + friend + dirNote);
                            if (st.account == null) {
                                // 从登录页出发的扫码：入链之后回登录页，别把人扔回欢迎页
                                // 再让他重新找一次「我已有账号」——多这一步很像流程断了。
                                if (back.contains("login")) go("login");
                                else go("welcome");
                            } else {
                                tab = 0;
                                go("home");
                            }
                        } else {
                            explainFail(failHost, j.port, res, tryList, j.emu);
                        }
                    }
                });
            }
        }).start();
    }

    /**
     * 入链失败必须说清是哪一种失败——几种原因的解法完全不同：
     * 不在一个网（换网络）、对方端口没开（让对方重启中继）、
     * IPv6 被防火墙拦（换方向）、本机没有 IPv6（换热点）。
     * 以前只 toast 一句 e.getMessage() 然后无条件跳走，等于什么都没说。
     */
    void explainFail(String host, int port, Net.Result r, java.util.List<String> tried,
                     boolean peerEmu) {
        String myV4 = Net.localIp();
        String myV6 = Net.globalV6();
        final int k = JoinDiag.classify(host, myV4, myV6,
                r == null ? JoinDiag.K_OTHER : r.kind, peerEmu);
        StringBuilder sb = new StringBuilder(JoinDiag.detail(k, host, port, myV4));

        if (tried != null && tried.size() > 1) {
            sb.append("\n\n这张码里带了 ").append(tried.size()).append(" 个地址，逐个都试过了：");
            for (int i = 0; i < tried.size(); i++) {
                if (i > 0) sb.append("、");
                sb.append(tried.get(i));
            }
            if (myV6 == null || myV6.isEmpty()) {
                sb.append("\n其中 IPv6 那个没试成——你这台设备当前没有 IPv6 出口。");
            }
        }

        // 自己这台如果是模拟器，最重要的一句在最后：换方向就能通
        if (Env.emulator()) {
            sb.append("\n\n你这边看起来是模拟器：模拟器出站能通、入站不通。"
                    + "解决方法是让对方向你出码、由你去扫——这个方向通常一次就过。");
        }

        String[] acts = JoinDiag.actions(k);
        if (acts.length > 0) {
            sb.append("\n\n可以试：");
            for (int i = 0; i < acts.length; i++) sb.append("\n").append(i + 1).append(". ").append(acts[i]);
        }
        if (r != null && r.reason != null && !r.reason.isEmpty()) {
            sb.append("\n\n技术细节：").append(r.reason);
        }

        new AlertDialog.Builder(this)
                .setTitle(JoinDiag.title(k))
                .setMessage(sb.toString())
                .setPositiveButton("再扫一次", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        go("scan");
                    }
                })
                .setNegativeButton("返回", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        if (st.account == null) go("welcome");
                        else onBackPressed();
                    }
                })
                .show();
    }

    /**
     * 加好友没成，说清楚卡在哪一步。
     *
     * 最重要的一句是「还没加上」——加好友改成双向确认之后（D73），
     * 请求必须真的送到对方手机上、并且他点了同意，关系才成立。
     * 还按老的「关系由码确定」去解释会让人以为已经加上了，白等消息。
     */
    void explainInvite(int code, String peer, String name, String host, int port, int kind, String why) {
        String who = (name == null || name.isEmpty()) ? Crypto.shortId(peer) : name;
        String title;
        StringBuilder sb = new StringBuilder();
        if (code == Comm.INV_NOT_READY) {
            title = "要先生成账号";
            sb.append("加好友需要你自己的身份。先创建账号，再扫一次这张码。");
        } else if (code == Comm.INV_NO_ID) {
            title = "这张码里没有账号";
            sb.append("对方的码是旧版本生成的，只带了地址、没带账号 ID。\n\n")
              .append("让他打开「我的码」重新出一张，你再扫一次——新码里会有 ref 字段。");
        } else if (code == Comm.INV_SELF) {
            title = "这是你自己的码";
            sb.append("扫到的是本机账号的码，不用加自己。");
        } else {
            title = "这次没能把请求送到";
            sb.append("还没加上「").append(who).append("」。\n\n")
              .append("加好友要对方点「同意」才算数，所以这条请求必须先送到他手机上——")
              .append("现在这条线没通，请求就还停在你这里。\n\n");
            if (host != null && !host.isEmpty()) {
                sb.append("这次没连上 ").append(Qr.bracket(host)).append(":").append(port).append("：")
                  .append(JoinDiag.detail(kind, host, port, Net.localIp()));
            }
            sb.append("\n\n另外：你和对方各自连着一台桥（例如家里那台电脑或服务器）时，")
              .append("请求会自动经桥送过去，不需要在同一个 WiFi。");
            String[] acts = JoinDiag.actions(kind);
            if (acts.length > 0) {
                sb.append("\n\n可以试：");
                for (int i = 0; i < acts.length; i++) sb.append("\n").append(i + 1).append(". ").append(acts[i]);
            }
        }
        if (why != null && !why.isEmpty()) sb.append("\n\n技术细节：").append(why);

        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(sb.toString())
                .setPositiveButton("知道了", null)
                .setNegativeButton("看通讯录", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        tab = 1;
                        goTab(1);
                    }
                })
                .show();
    }

    // ============================================================ 待加的好友

    private static final String PEND = "pend";

    /** 扫了码但还没有账号：把「要加谁」存下来，注册完再补（D64） */
    void savePending(String ref, String name, int port, List<String> addrs) {
        Pending p = new Pending();
        p.ref = ref == null ? "" : ref;
        p.name = name == null ? "" : name;
        p.port = port;
        if (addrs != null) p.addrs.addAll(addrs);
        String s = Pending.encode(p);
        if (s.isEmpty()) return;
        getSharedPreferences("anzuo", MODE_PRIVATE).edit().putString(PEND, s).apply();
    }

    Pending loadPending() {
        return Pending.decode(getSharedPreferences("anzuo", MODE_PRIVATE).getString(PEND, ""));
    }

    void clearPending() {
        getSharedPreferences("anzuo", MODE_PRIVATE).edit().remove(PEND).apply();
    }

    /**
     * 注册/登录之后，把欢迎页扫码时没能加成的那个人补上。
     * 没有这一步，扫码得到的 ref 就随着页面一起消失了——码是一次性的。
     */
    public void replayPending() {
        final Pending p = loadPending();
        if (p == null) return;
        if (st.account == null || !comm.ready()) return;   // 还没准备好，留着下次
        clearPending();
        comm.invite(p.addrs, p.port, p.ref, p.name, new Comm.InviteCb() {
            public void done(final int code, final String peer, final String name,
                             final String host, final int kind, final String why) {
                runOnUiThread(new Runnable() {
                    public void run() {
                        String who = (name == null || name.isEmpty()) ? Crypto.shortId(peer) : name;
                        if (code == Comm.INV_OK) toast("已补上扫码时遇到的好友：" + who);
                        else toast("好友「" + who + "」已加进通讯录，等他上线就能发消息");
                    }
                });
            }
        });
    }

    // ============================================================ 昵称与备注

    /**
     * 改昵称（D65）。
     *
     * 昵称 = 别人怎么称呼我：可以重复、可以随时改、不参与任何验证。
     * 身份 = account ID = SHA-256(公钥) 前 20 字节，改不了也不该改。
     * 这两件事分开，是这个应用里唯一「可以反悔」的地方。
     */
    public void editNick() {
        if (st.account == null) return;
        final EditText in = new EditText(this);
        in.setSingleLine(true);
        in.setText(st.account.name);
        in.setSelection(in.getText().length());
        in.setHint("1~12 个字，可以重复");
        new AlertDialog.Builder(this)
                .setTitle("改昵称")
                .setMessage("昵称只影响别人怎么称呼你，不会改动账号 ID；可以重复、随时能改。")
                .setView(in)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        String v = Chat.cleanNick(in.getText().toString());
                        if (v.isEmpty()) {
                            toast("昵称不能为空");
                            return;
                        }
                        st.account.name = v;
                        store.save(st);
                        comm.rename(v);        // 已连接的好友会立刻收到 NICK 帧
                        refreshFromLedger();
                        toast("昵称改为「" + v + "」");
                        if ("home".equals(lastScreen)) show("home");
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 改好友备注（D65）。只存在这一端，不上链、不发给对方——
     * 备注是「我怎么记他」，不是「他叫什么」。
     */
    public void editRemark(final String peer) {
        if (chats == null || peer == null) return;
        final Chat.Friend f = chats.friend(peer);
        if (f == null) return;
        final EditText in = new EditText(this);
        in.setSingleLine(true);
        in.setText(f.remark == null ? "" : f.remark);
        in.setSelection(in.getText().length());
        in.setHint("留空＝显示对方昵称");
        new AlertDialog.Builder(this)
                .setTitle("给「" + f.shortName() + "」加备注")
                .setMessage("对方昵称：" + (f.name == null || f.name.isEmpty() ? "（未设置）" : f.name)
                        + "\n账号：" + Crypto.shortId(peer)
                        + "\n\n备注只存在你这台设备上，对方看不到。")
                .setView(in)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        chats.setRemark(peer, in.getText().toString());
                        comm.refresh();
                        toast("备注已保存");
                    }
                })
                .setNeutralButton("清掉备注", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        chats.setRemark(peer, "");
                        comm.refresh();
                        toast("已恢复显示对方昵称");
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 长按一个好友：只给两个动作——改备注、删掉他。
     *
     * 删除必须有：好友表里万一还留着两条同一人的记录（对方两套设备用同一个号、
     * 或者账号 ID 在旧版本里变过），用户得能自己收拾干净，而不是被一个删不掉的
     * 幽灵好友一直烦着。
     */
    /**
     * 链上通讯录的说明书（D69）。
     *
     * 为什么要能点开看：通讯录上链这件事，用户没法从界面上「看见」。
     * 一句「已备份」就是一句声明，而这里给出的是可以核对的东西——
     * 本机几个人、账本里几条目录事件、我上次什么时候写的，
     * 再加一个「现在就取一次」的按钮。不信就自己试。
     */
    public void dirMenu() {
        if (chats == null) return;
        long ts = chats.dirTs();
        long now = System.currentTimeMillis();
        StringBuilder sb = new StringBuilder();
        sb.append("本机通讯录：").append(chats.friends().size()).append(" 人\n");
        sb.append("链上目录事件：").append(comm.chainDirCount()).append(" 条（大家的加在一起）\n");
        sb.append("我最后一次写入：").append(ts > 0 ? DirBox.ago(ts, now) : "还没写过").append("\n");
        if (chats.dirDirty()) {
            sb.append("\n本机有改动还没写进去，下一次连接时会写一份新的。\n");
        }
        sb.append("\n链上只有密文。解开它需要同一句 6 个词——");
        sb.append("别人就算拿到整条链，也只看到一串随机字节。\n\n");
        sb.append("取回时只并「比本机新」的那一份：你刚在本机改的备注，");
        sb.append("不会被别处三小时前的旧副本冲掉；本机多出来的人也一律保留。");
        new AlertDialog.Builder(this)
                .setTitle("链上的通讯录")
                .setMessage(sb.toString())
                .setPositiveButton("从链上再取一次", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int i) {
                        pullDir();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 手动取一次。放后台线程：账本几百条时要一条条试解，别卡住这一屏 */
    void pullDir() {
        toast("正在从链上取…");
        new Thread(new Runnable() {
            public void run() {
                final int n = comm.tryApplyDir();
                final String why = comm.lastDirSkip();
                runOnUiThread(new Runnable() {
                    public void run() {
                        // 取回 0 人有四种原因，逐个如实说。原来一律说「已经是最新的」，
                        // 其中「本机有未发布改动」那种会让用户以为不必取回，正好反了。
                        if (n > 0) {
                            toast("已取回 " + n + " 人");
                        } else if (why != null && !why.isEmpty()) {
                            toast("没取回：" + why);
                        } else {
                            toast("链上没有你的通讯录副本");
                        }
                        // 必须用 goTab：show() 只认 home/moments/feed/chat:… 这些页面名，
                        // "contacts" 不在其中，会掉进最后的兜底 else 渲染成欢迎页——
                        // 用户点一下「从链上再取一次」，画面上出现「创建新账号」，像是账号丢了。
                        goTab(1);
                    }
                });
            }
        }, "anzuo-dirpull").start();
    }

    public void friendMenu(final String peer) {
        if (chats == null || peer == null) return;
        final Chat.Friend f = chats.friend(peer);
        if (f == null) return;
        final java.util.List<Chat.Friend> twins = chats.sameNameFriends(peer);
        java.util.List<String> items = new java.util.ArrayList<String>();
        items.add("改备注");
        items.add("流量清零（" + Traffic.fmt(f.rx) + "）");
        if (!twins.isEmpty()) items.add("合并到同名好友…");
        items.add("删除好友");
        new AlertDialog.Builder(this)
                .setTitle(f.display())
                .setItems(items.toArray(new String[0]),
                        new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int i) {
                        if (i == 0) editRemark(peer);
                        else if (i == 1) resetRx(peer);
                        else if (i == 2 && !twins.isEmpty()) mergeInto(peer, twins);
                        else confirmRemove(peer);
                    }
                })
                .show();
    }

    /** 把当前好友并进某个同名好友：让用户挑一个目标 */
    void mergeInto(final String peer, final java.util.List<Chat.Friend> twins) {
        final String[] names = new String[twins.size()];
        for (int i = 0; i < twins.size(); i++) names[i] = twins.get(i).display();
        new AlertDialog.Builder(this)
                .setTitle("合并到哪个「" + (chats.friend(peer) == null ? "" : chats.friend(peer).display()) + "」？")
                .setItems(names, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        if (which < 0 || which >= twins.size()) return;
                        String to = twins.get(which).id;
                        if (chats.mergeFriend(peer, to)) {
                            comm.refresh();
                            toast("已合并");
                            show("home");
                        } else {
                            toast("合并失败");
                        }
                    }
                })
                .show();
    }

    /**
     * 流量清零：把「他发来」这个计数归零，从当下重新算。
     *
     * 只清这一端看到的入站数字，对方那张表不归我管——两边各记各的（D66）。
     */
    void resetRx(final String peer) {
        if (chats == null) return;
        final Chat.Friend f = chats.friend(peer);
        if (f == null) return;
        new AlertDialog.Builder(this)
                .setTitle("把流量计数清零？")
                .setMessage("「" + f.display() + "」已计入 " + Traffic.fmt(f.rx) + "（他发给你的累计）。\n\n"
                        + "清零只影响这一行数字，不影响聊天记录，也不影响对方。"
                        + "清零之后再发消息，就从 0 重新数。")
                .setPositiveButton("清零", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        chats.resetRx(peer);
                        comm.refresh();
                        toast("已清零");
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    void confirmRemove(final String peer) {
        if (chats == null) return;
        final Chat.Friend f = chats.friend(peer);
        if (f == null) return;
        new AlertDialog.Builder(this)
                .setTitle("删除「" + f.display() + "」")
                .setMessage("会同时删掉和这个人的全部聊天记录。\n\n"
                        + "对方不会收到任何通知；他那边还留着你，"
                        + "但你再也不会收到他的消息了。")
                .setPositiveButton("删除", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        if (!chats.removeFriend(peer)) {
                            toast("没找到这个人");
                            return;
                        }
                        // 删除 ≠ 抹掉：链是 append-only 的，这里追加一条「删除墓碑」
                        //（kind=x），让删好友这件事本身也进链、可被其它节点同步。
                        if (st.account != null) {
                            comm.publishEvent(Wire.Ev.del(peer, st.account.id,
                                    System.currentTimeMillis()));
                        }
                        comm.refresh();
                        toast("已删除");
                        if (lastScreen != null && lastScreen.startsWith("chat:")) goTab(1);
                        else show("home");
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 好友请求：别人要加我，**必须我点同意**才成为好友。
     *
     * 为什么不能自动加：加好友等于「把对方的公钥写进我的好友表」，此后他发来的
     * 任何消息我都会验签后收下。自动加 = 任何拿到我二维码的人都能往我这儿推送消息。
     * 所以我只在这里把请求列出来，同意与否是人的决定。
     */
    public void showRequests() {
        final java.util.List<Req> ws = Req.waiting();
        if (ws.isEmpty()) {
            toast("没有待处理的好友请求");
            return;
        }
        LinearLayout col = UI.col(this);
        col.setPadding(UI.dp(this, 14), UI.dp(this, 2), UI.dp(this, 14), UI.dp(this, 6));
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("好友请求 · " + ws.size() + " 条")
                .setView(col)
                .setNegativeButton("稍后处理", null)
                .create();
        for (final Req r : ws) {
            LinearLayout card = UI.row(this);
            card.setBackground(UI.box(UI.CARD, 14, UI.LINE, 1, this));
            card.setPadding(UI.dp(this, 12), UI.dp(this, 10), UI.dp(this, 12), UI.dp(this, 10));

            LinearLayout info = UI.col(this);
            String nm = (r.name == null || r.name.isEmpty())
                    ? Chat.placeholderName(r.id) : r.name;
            info.addView(UI.bold(this, nm, 15f, UI.TEXT));
            info.addView(UI.tv(this, "账号 " + Crypto.shortId(r.id)
                    + (r.pub == null || r.pub.isEmpty() ? " · 未带公钥" : ""), 10.5f, UI.MUTED));
            card.addView(info, UI.lpW(0, 1f));

            TextView no = ScreenChats.smallBtn(this, "拒绝", UI.CARD2, UI.MUTED);
            UI.press(no, new Runnable() {
                public void run() {
                    comm.rejectRequest(r.id);
                    dlg.dismiss();
                    toast("已拒绝");
                }
            });
            card.addView(no);

            TextView yes = ScreenChats.smallBtn(this, "同意", UI.BLUE, 0xFFFFFFFF);
            LinearLayout.LayoutParams sp = UI.lpW(-2, 0);
            sp.leftMargin = UI.dp(this, 8);
            UI.press(yes, new Runnable() {
                public void run() {
                    comm.acceptRequest(r.id);
                    dlg.dismiss();
                    toast("已同意，现在可以聊天了");
                }
            });
            card.addView(yes, sp);
            col.addView(card, UI.mt(-1, -2, 8, this));
        }
        dlg.show();
    }

    // ============================================================ 页面路由
    /**
     * 返回栈。只存「上一级是谁」，不存 View——重进页面时数据已经变了，
     * 复用旧 View 会显示过期的消息列表。
     */
    private final java.util.ArrayList<String> back = new java.util.ArrayList<String>();

    public void go(String screen) {
        // 同一个页面重渲染（比如选完图回朋友圈）不算「前进」，不该入栈
        if (lastScreen != null && !screen.equals(lastScreen)) back.add(lastScreen);
        show(screen);
    }

    /**
     * 给不走 {@link #go} 的页面登记历史——全屏看图/看视频是直接换 View 的，
     * 不登记的话按返回键会越过聊天页直接弹回列表。
     */
    public void pushHistory() {
        if (lastScreen == null) return;
        if (!back.isEmpty() && back.get(back.size() - 1).equals(lastScreen)) return;
        back.add(lastScreen);
    }

    /** 只渲染，不动历史。返回键与 go 共用它，避免弹栈时又压栈 */
    private void show(String screen) {
        lastScreen = screen;
        View content;
        if ("welcome".equals(screen)) content = ScreenAuth.welcome(this);
        else if ("register".equals(screen)) content = ScreenAuth.register(this, Crypto.newPhrase());
        else if ("login".equals(screen)) content = ScreenAuth.login(this);
        else if ("home".equals(screen)) content = ScreenHome.build(this, tab);
        else if ("disclose".equals(screen)) content = ScreenDisclose.build(this);
        else if ("share".equals(screen)) content = ScreenShare.build(this);
        else if ("scan".equals(screen)) content = ScreenScan.build(this);
        else if ("call".equals(screen)) content = ScreenCall.build(this);
        // 朋友圈与资讯升为二级页：底部栏仍然高亮「发现」，因为它们是它的下级
        else if ("moments".equals(screen)) content = shell(scroll(ScreenMoments.build(this)), 2);
        else if ("feed".equals(screen)) content = shell(scroll(ScreenHome.feed(this)), 2);
        else if (screen.startsWith("chat:")) content = ScreenChat.build(this, screen.substring(5));
        else content = null;   // 未知页面名交给下面兜底
        // 上面这一串 if 是「页面名 → 视图」的映射表，拼错一个名字原来会直接渲染欢迎页：
        // 已经登录的用户会以为账号丢了（v0.79 点「从链上再取一次」就踩过这个坑，
        // 因为 contacts 不在映射表里，真正的通讯录页是 home + tab=1）。
        // 兜底改成：有账号回首页，并留一条日志，下次一眼能看出是名字写错了。
        if (content == null) {
            Log.w("anzuo", "未知页面名: " + screen + "，已回首页");
            content = chats != null ? ScreenHome.build(this, tab) : ScreenAuth.welcome(this);
            lastScreen = chats != null ? "home" : "welcome";
        }
        // 通话中切到别的页，顶部挂一条「通话中」悬浮条：点它就能回到通话界面。
        // call 页自己不带这条（它本身就是通话界面），其余页面只要还在通话就都带上。
        if (!"call".equals(screen) && Call.busy()) {
            content = wrapCallBar(content);
        }
        setView(content);
    }

    /**
     * 通话中悬浮条：包在页面内容顶部。
     *
     * 通话是独立于当前页面的进行时状态——用户接起电话后回消息、刷朋友圈，
     * 通话仍在继续，但如果没有这条入口，就再也回不到那个接听/挂断界面，
     * 只能等对方挂断。微信/系统电话都是「顶部一条绿条 + 点按返回」，
     * 这里照做：显示对方名 + 通话时长（或「正在呼叫」），点一下回 call 页。
     */
    private View wrapCallBar(View content) {
        LinearLayout outer = UI.col(this);
        outer.setBackgroundColor(Color.TRANSPARENT);

        final Chat.Friend f = chats == null ? null : chats.friend(Call.peer);
        String name = f == null ? "通话中" : f.display();
        String sub;
        if (Call.state == Call.ACTIVE) sub = (Call.kind == Call.VIDEO ? "视频通话 · " : "语音通话 · ") + Call.mmss();
        else if (Call.state == Call.RINGING) sub = "来电";
        else sub = "正在呼叫";

        LinearLayout bar = UI.row(this);
        bar.setBackgroundColor(UI.GREEN);
        bar.setPadding(UI.dp(this, 16), UI.dp(this, 8), UI.dp(this, 16), UI.dp(this, 8));
        LinearLayout left = UI.col(this);
        left.addView(UI.bold(this, name, 14f, 0xFF07120A));
        left.addView(UI.tv(this, sub, 11f, 0xFF1E4A2E));
        bar.addView(left, UI.lpW(0, 1f));
        TextView back = UI.tv(this, "返回通话 ›", 13f, 0xFF07120A);
        back.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        bar.addView(back);
        UI.press(bar, new Runnable() {
            public void run() {
                go("call");
            }
        });
        outer.addView(bar);

        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0);
        cp.weight = 1;
        outer.addView(content, cp);
        return outer;
    }

    public void goTab(int t) {
        tab = t;
        back.clear();          // 换页签等于开新的一段，旧的返回路径作废
        show("home");
    }

    /**
     * 系统返回键：先退一级，没有历史就回当前页签的根页，再按才退出。
     *
     * 之前完全没重写这个方法，所以返回键直接退到桌面——用户只能去点
     * 页面左上角那个「‹ 返回」。那种设计在二级页里会让人以为「应用被关了」。
     */
    @Override
    public void onBackPressed() {
        if (lastScreen != null && "scan".equals(lastScreen)) {
            ScreenScan.release();          // 先关相机，别让它在背后空转
        }
        if (!back.isEmpty()) {
            show(back.remove(back.size() - 1));
            return;
        }
        if (!"home".equals(lastScreen)) {
            show("home");
            return;
        }
        super.onBackPressed();
    }

    public void goDetail(Model.Content c) {
        setView(ScreenDetail.build(this, c));
    }

    public void openChat(String peer) {
        comm.poke(peer);
        go("chat:" + peer);
    }

    // ============================================================ 头像（D71）
    /** 把账号里存着的头像交给通信层：启动、登录、恢复之后各做一次 */
    private void applyAvatarFromAccount() {
        if (comm == null || st == null || st.account == null) return;
        comm.setMyAvatar(st.account.avatar, st.account.avatarTs, st.account.avatarSize);
    }

    /** 通信层持有的头像跟账号对不上时写回去（只写账号，不触发任何网络动作） */
    public void syncMyAvatar() {
        if (st == null || st.account == null || comm == null) return;
        String h = comm.avatarHash();
        if (h == null) h = "";
        if (h.equals(st.account.avatar == null ? "" : st.account.avatar)
                && comm.avatarTs() == st.account.avatarTs) return;
        st.account.avatar = h;
        st.account.avatarTs = comm.avatarTs();
        st.account.avatarSize = comm.avatarSize();
        store.save(st);
    }

    /** 点头像弹出：「从相册选择 / 清除」 */
    public void avatarMenu() {
        new AlertDialog.Builder(this)
                .setTitle("头像")
                .setItems(new String[]{"从相册选择", "清除头像（回到首字色块）"},
                        new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int i) {
                                if (i == 0) pickAvatar();
                                else clearMyAvatar();
                            }
                        })
                .show();
    }

    public void pickAvatar() {
        try {
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.setType("image/*");
            i.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(i, REQ_AVATAR);
        } catch (Exception e) {
            toast("打不开相册：" + e.getMessage());
        }
    }

    /** 换头像：先落媒体库，再广播给已连接的好友；离线的人下次连上时会自己来取 */
    public void setAvatar(final File f) {
        toast("正在更新头像…");
        new Thread(new Runnable() {
            public void run() {
                final boolean ok = comm.changeAvatar(f);
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (!ok) {
                            toast("头像更新失败");
                            return;
                        }
                        if (st.account != null) {
                            st.account.avatar = comm.avatarHash();
                            st.account.avatarTs = comm.avatarTs();
                            st.account.avatarSize = comm.avatarSize();
                            store.save(st);
                        }
                        toast("头像已更新：连着的好友立刻能看到，离线的好友下次上线会自己来取");
                        go("home");
                    }
                });
            }
        }, "anzuo-avatar").start();
    }

    public void clearMyAvatar() {
        if (!comm.clearAvatar()) {
            toast("还没登录，换不了头像");
            return;
        }
        if (st.account != null) {
            st.account.avatar = "";
            st.account.avatarTs = comm.avatarTs();
            st.account.avatarSize = 0;
            store.save(st);
        }
        toast("已恢复首字色块");
        go("home");
    }

    // ============================================================ 选图 / 选视频

    /**
     * 从相册选一张二维码图片来加好友。
     *
     * 为什么要这个入口：相机扫不上是常态——屏幕反光、对不上焦、对方只能截图发过来、
     * 或者干脆没有相机权限。图片走同一个解码器，认出后走同一条 join 流程。
     */
    public void pickScanImage() {
        try {
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.setType("image/*");
            i.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(i, REQ_SCAN_IMG);
        } catch (Exception e) {
            toast("打不开相册：" + e.getMessage());
        }
    }

    /** 相册图片 → 二维码文本 → join()。解码放子线程，别卡 UI */
    private void decodeScannedImage(final Uri uri) {
        toast("正在识别图片…");
        new Thread(new Runnable() {
            public void run() {
                Bitmap bmp = null;
                try {
                    // 先只读尺寸，再按 2 的幂采样：相册原图 4000×3000 全解出来要 48 MB，
                    // 低端机在这一步就 OOM 了，根本轮不到解码。
                    BitmapFactory.Options probe = new BitmapFactory.Options();
                    probe.inJustDecodeBounds = true;
                    InputStream in = getContentResolver().openInputStream(uri);
                    BitmapFactory.decodeStream(in, null, probe);
                    if (in != null) in.close();

                    int sample = 1;
                    int longSide = Math.max(probe.outWidth, probe.outHeight);
                    while (longSide / sample > 2400) sample *= 2;

                    BitmapFactory.Options opt = new BitmapFactory.Options();
                    opt.inSampleSize = sample;
                    in = getContentResolver().openInputStream(uri);
                    bmp = BitmapFactory.decodeStream(in, null, opt);
                    if (in != null) in.close();
                } catch (Exception e) {
                    bmp = null;
                } catch (OutOfMemoryError e) {
                    bmp = null;
                }

                final String text = bmp == null ? null : Qr.decodeImage(bmp);
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (text == null) {
                            toast("这张图里没找到二维码（换原图再试，别截得太糊）");
                            return;
                        }
                        if (!text.startsWith("anzuo://")) {
                            toast("这不是「无聊」的码");
                            return;
                        }
                        join(text);      // 里面的 genesis 校验、加好友、换引导节点都复用
                    }
                });
            }
        }, "anzuo-scanimg").start();
    }

    public void pickImage(String peer, int req) {        composePeer = peer;
        try {
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.setType("image/*");
            i.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(i, req);
        } catch (Exception e) {
            toast("打不开相册：" + e.getMessage());
        }
    }

    /**
     * 朋友圈一次挑多张（最多 9 张，和微信一样）。
     *
     * 系统相册支持多选就一次挑完；不支持的机型只会回一张，
     * 那就再点一次「继续添加」——所以入口从来不是「只能选一次」。
     */
    public void pickMomentImages() {
        int room = Chat.MAX_POST_IMAGES - momentMedia.size();
        if (room <= 0) {
            toast("最多 9 张图");
            return;
        }
        try {
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.setType("image/*");
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(i, REQ_MOMENT_IMG);
        } catch (Exception e) {
            toast("打不开相册：" + e.getMessage());
        }
    }

    public void pickVideo(String peer) {
        composePeer = peer;
        try {
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.setType("video/*");
            i.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(i, REQ_VIDEO);
        } catch (Exception e) {
            toast("打不开相册：" + e.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        // 多选时 data.getData() 是 null，真正的清单在 clipData 里——
        // 所以这一支必须放在「没有 data」的提前返回之前。
        if (req == REQ_MOMENT_IMG) {
            if (res != RESULT_OK || data == null) return;
            List<Uri> us = new ArrayList<Uri>();
            ClipData cd = data.getClipData();
            if (cd != null) {
                for (int i = 0; i < cd.getItemCount(); i++) {
                    if (cd.getItemAt(i) != null) us.add(cd.getItemAt(i).getUri());
                }
            } else if (data.getData() != null) {
                us.add(data.getData());
            }
            if (us.isEmpty()) return;
            addMomentImages(us);
            return;
        }
        // 相册里的二维码：单独一支，因为它不需要 composePeer，也不能被下面的
        // 「data.getData() 为 null 就返回」提前挡掉（有些机型回的是 clipData）。
        if (req == REQ_SCAN_IMG) {
            if (res != RESULT_OK || data == null) return;
            Uri su = data.getData();
            if (su == null && data.getClipData() != null && data.getClipData().getItemCount() > 0) {
                su = data.getClipData().getItemAt(0).getUri();
            }
            if (su == null) return;
            decodeScannedImage(su);
            return;
        }
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        Uri u = data.getData();
        if (req == REQ_AVATAR) {
            File f = saveAvatar(u);
            if (f == null) {
                toast("这张图读不出来");
                return;
            }
            setAvatar(f);
            return;
        }
        if (req == REQ_IMAGE) {
            File f = saveImage(u);
            if (f == null) {
                toast("这张图读不出来");
                return;
            }
            sendMedia(composePeer, Chat.IMAGE, f, "", 0);
        } else if (req == REQ_VIDEO) {
            File f = copyUri(u, 100L * 1024 * 1024);
            if (f == null) {
                toast("视频超过 100 MB 或读取失败");
                return;
            }
            long dur = probeDuration(f);
            sendMedia(composePeer, Chat.VIDEO, f, "", dur);
        }
    }

    /**
     * 朋友圈待发的图（选完回到朋友圈页确认发送）。
     *
     * 存的是已经压好的临时文件，最多 9 个——顺序就是九宫格里的顺序。
     * 放在 Activity 上而不是 ScreenMoments 的静态字段里：发完或取消要能一次清空。
     */
    public List<File> momentMedia = new ArrayList<File>();

    /** 多选回来的图：逐张压到 1280 长边再存，9 张一起压很慢，必须离开 UI 线程 */
    private void addMomentImages(final List<Uri> us) {
        final int room = Chat.MAX_POST_IMAGES - momentMedia.size();
        if (room <= 0) {
            toast("最多 9 张图");
            return;
        }
        toast("正在处理 " + Math.min(room, us.size()) + " 张图…");
        new Thread(new Runnable() {
            public void run() {
                final List<File> got = new ArrayList<File>();
                int n = Math.min(room, us.size());
                for (int i = 0; i < n; i++) {
                    File f = saveImage(us.get(i), 1280, 78);
                    if (f != null) got.add(f);
                }
                runOnUiThread(new Runnable() {
                    public void run() {
                        momentMedia.addAll(got);
                        if (got.size() < Math.min(room, us.size())) {
                            toast("有 " + (Math.min(room, us.size()) - got.size()) + " 张读不出来");
                        } else if (us.size() > room) {
                            toast("只收下前 " + room + " 张（上限 9 张）");
                        }
                        go("home");
                        go("moments");
                    }
                });
            }
        }, "anzuo-pick").start();
    }

    public void sendMedia(final String peer, final int kind, final File f, final String caption, final long dur) {
        if (peer == null || peer.isEmpty()) {
            toast("先选一个会话");
            return;
        }
        toast("正在处理…");
        new Thread(new Runnable() {
            public void run() {
                final Chat.Msg m = comm.sendMedia(peer, kind, f, caption, dur);
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (m == null) toast("发送失败");
                        if (lastScreen.startsWith("chat:")) go("chat:" + peer);
                    }
                });
            }
        }).start();
    }

    /**
     * 头像：正方形裁中间、缩到 256、JPEG 85（大约 20~30 KB）。
     *
     * 必须裁：相册里的图几乎都不是正方形，直接压成方的会把脸拉扁。
     * 必须小：这张图每换一次都要传到每位好友手上，而手机上最大的头像
     * 也只有 88 dp（约 264 px @3x），再大纯粹是花别人的流量。
     */
    private File saveAvatar(Uri u) {
        try {
            BitmapFactory.Options probe = new BitmapFactory.Options();
            probe.inJustDecodeBounds = true;
            InputStream in = getContentResolver().openInputStream(u);
            BitmapFactory.decodeStream(in, null, probe);
            if (in != null) in.close();
            if (probe.outWidth <= 0 || probe.outHeight <= 0) return null;

            int scale = 1;
            while (Math.min(probe.outWidth, probe.outHeight) / scale > Avatar.MAX_EDGE * 2) scale *= 2;

            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = scale;
            in = getContentResolver().openInputStream(u);
            Bitmap bm = BitmapFactory.decodeStream(in, null, o);
            if (in != null) in.close();
            if (bm == null) return null;

            int side = Math.min(bm.getWidth(), bm.getHeight());
            Bitmap sq = Bitmap.createBitmap(bm, (bm.getWidth() - side) / 2, (bm.getHeight() - side) / 2,
                    side, side);
            if (sq != bm) bm.recycle();
            Bitmap small = Bitmap.createScaledBitmap(sq, Avatar.MAX_EDGE, Avatar.MAX_EDGE, true);
            if (small != sq) sq.recycle();

            File f = new File(getCacheDir(), "ava-" + System.currentTimeMillis() + ".jpg");
            FileOutputStream out = new FileOutputStream(f);
            small.compress(Bitmap.CompressFormat.JPEG, 85, out);
            out.close();
            small.recycle();
            return f;
        } catch (Exception e) {
            return null;
        }
    }

    /** 图片压到长边 1600、质量 80 —— 手机直出 4~6 MB，压完 300~800 KB */
    private File saveImage(Uri u) {
        return saveImage(u, 1600, 80);
    }

    /**
     * 相册图 → 临时 JPEG。
     *
     * maxEdge 是长边上限：聊天里发单图给 1600，朋友圈九宫格给 1280——
     * 9 张 1600 的图差不多 4 MB，要一份一份推到每个好友手机上，
     * 而它们最终只显示成屏幕宽度的三分之一。
     */
    private File saveImage(Uri u, int maxEdge, int quality) {
        try {
            BitmapFactory.Options probe = new BitmapFactory.Options();
            probe.inJustDecodeBounds = true;
            InputStream in = getContentResolver().openInputStream(u);
            BitmapFactory.decodeStream(in, null, probe);
            if (in != null) in.close();
            if (probe.outWidth <= 0) return null;

            int scale = 1;
            while (probe.outWidth / scale > maxEdge * 2 || probe.outHeight / scale > maxEdge * 2) {
                scale *= 2;
            }

            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = scale;
            in = getContentResolver().openInputStream(u);
            Bitmap bm = BitmapFactory.decodeStream(in, null, o);
            if (in != null) in.close();
            if (bm == null) return null;

            int max = Math.max(bm.getWidth(), bm.getHeight());
            if (max > maxEdge) {
                float k = maxEdge / (float) max;
                Bitmap s = Bitmap.createScaledBitmap(bm, Math.round(bm.getWidth() * k),
                        Math.round(bm.getHeight() * k), true);
                if (s != bm) bm.recycle();
                bm = s;
            }
            File f = new File(getCacheDir(), "img-" + System.currentTimeMillis() + ".jpg");
            FileOutputStream out = new FileOutputStream(f);
            bm.compress(Bitmap.CompressFormat.JPEG, quality, out);
            out.close();
            bm.recycle();
            return f;
        } catch (Exception e) {
            return null;
        }
    }

    /** 边拷边计数，超过上限立刻放弃（100 MB 的视频不能先读完再判断） */
    private File copyUri(Uri u, long limit) {
        InputStream in = null;
        FileOutputStream out = null;
        try {
            in = getContentResolver().openInputStream(u);
            if (in == null) return null;
            File f = new File(getCacheDir(), "vid-" + System.currentTimeMillis() + ".mp4");
            out = new FileOutputStream(f);
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > limit) {
                    out.close();
                    f.delete();
                    return null;
                }
                out.write(buf, 0, n);
            }
            out.close();
            return f;
        } catch (Exception e) {
            return null;
        } finally {
            try {
                if (in != null) in.close();
            } catch (Exception e) {
            }
        }
    }

    private long probeDuration(File f) {
        try {
            android.media.MediaMetadataRetriever r = new android.media.MediaMetadataRetriever();
            r.setDataSource(f.getAbsolutePath());
            String d = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION);
            r.release();
            return d == null ? 0 : Long.parseLong(d);
        } catch (Exception e) {
            return 0;
        }
    }

    // ============================================================ 录音（语音消息）
    public boolean startVoice() {
        try {
            voiceFile = new File(getCacheDir(), "voice-" + System.currentTimeMillis() + ".m4a");
            recorder = new MediaRecorder();
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioSamplingRate(16000);
            recorder.setAudioEncodingBitRate(24000);
            recorder.setOutputFile(voiceFile.getAbsolutePath());
            recorder.prepare();
            recorder.start();
            voiceStart = System.currentTimeMillis();
            return true;
        } catch (Exception e) {
            recorder = null;
            toast("录音失败：" + e.getMessage());
            return false;
        }
    }

    /** 返回时长（毫秒），失败返回 -1 */
    public long stopVoice() {
        if (recorder == null) return -1;
        long dur = System.currentTimeMillis() - voiceStart;
        try {
            recorder.stop();
        } catch (Exception e) {
            dur = -1;
        }
        try {
            recorder.release();
        } catch (Exception e) {
        }
        recorder = null;
        if (dur < 600) {
            toast("说话时间太短");
            return -1;
        }
        if (dur > Chat.VOICE_MAX_MS) dur = Chat.VOICE_MAX_MS;
        return dur;
    }

    public File voiceFile() {
        return voiceFile;
    }

    public boolean needAudioPermission() {
        return Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED;
    }

    public void askAudio() {
        if (Build.VERSION.SDK_INT >= 23) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 12);
        }
    }

    public boolean needCameraPermission() {
        return Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED;
    }

    public void askCamera() {
        if (Build.VERSION.SDK_INT >= 23) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 13);
        }
    }

    // ============================================================ 外壳
    public View shell(View content, int activeTab) {
        LinearLayout outer = UI.col(this);
        outer.setBackgroundColor(Color.TRANSPARENT);
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0);
        cp.weight = 1;
        outer.addView(content, cp);
        outer.addView(bottomBar(activeTab));
        return outer;
    }

    private View bottomBar(int active) {
        LinearLayout bar = UI.row(this);
        bar.setBackgroundColor(0xF00B1220);
        bar.setPadding(UI.dp(this, 6), UI.dp(this, 8), UI.dp(this, 6), UI.dp(this, 14));
        String[] names = {"消息", "通讯录", "发现", "我的"};
        int unread = chats == null ? 0 : chats.totalUnread();
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            LinearLayout item = UI.col(this);
            // 每个页签是等宽的一格，格子里的字必须「相对格子」居中——
            // 之前只把整列当居中容器，文字自身仍是默认的左对齐，
            // 字数一变（「消息 3」）看起来就歪了
            item.setGravity(Gravity.CENTER_HORIZONTAL);
            item.setPadding(UI.dp(this, 2), UI.dp(this, 3), UI.dp(this, 2), 0);
            String label = names[i];
            if (i == 0 && unread > 0) label = "消息 " + unread;
            TextView t = UI.tv(this, label, 12.5f, active == i ? UI.BLUE : UI.MUTED);
            t.setGravity(Gravity.CENTER);
            t.setSingleLine(true);
            t.setEllipsize(android.text.TextUtils.TruncateAt.END);
            if (active == i) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            View dot = new View(this);
            dot.setBackground(UI.box(active == i ? UI.BLUE : 0x00000000, 99, this));
            LinearLayout.LayoutParams dp = new LinearLayout.LayoutParams(UI.dp(this, 16), UI.dp(this, 3));
            dp.topMargin = UI.dp(this, 4);
            // 宽度给满：文字在整格内居中，而不是在自己那一小段里居中
            item.addView(t, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            item.addView(dot, dp);
            UI.press(item, new Runnable() {
                public void run() {
                    goTab(idx);
                }
            });
            bar.addView(item, UI.lpW(0, 1f));
        }
        return bar;
    }

    public View topBar(String title, String right, Runnable onRight) {
        LinearLayout bar = UI.row(this);
        bar.setPadding(UI.dp(this, 18), UI.dp(this, 16), UI.dp(this, 18), UI.dp(this, 8));
        bar.addView(UI.bold(this, title, 20f, UI.TEXT), UI.lpW(0, 1f));
        if (right != null) {
            TextView r = UI.tv(this, right, 14f, UI.BLUE);
            UI.press(r, onRight);
            bar.addView(r);
        }
        return bar;
    }

    public View logo(int sizeDp, boolean circle) {
        ImageView iv = new ImageView(this);
        iv.setImageResource(R.mipmap.ic_launcher);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        int s = UI.dp(this, sizeDp);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(s, s);
        iv.setLayoutParams(p);
        return iv;
    }

    public EditText input(String hint, boolean mono) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setHintTextColor(0xFF5C718F);
        e.setTextColor(UI.TEXT);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        e.setBackground(UI.box(UI.CARD2, 14, UI.LINE, 1, this));
        e.setPadding(UI.dp(this, 14), UI.dp(this, 13), UI.dp(this, 14), UI.dp(this, 13));
        e.setSingleLine(false);
        if (mono) e.setTypeface(Typeface.MONOSPACE);
        return e;
    }

    public ScrollView scroll(View v) {
        ScrollView s = new ScrollView(this);
        s.setFillViewport(true);
        s.addView(v);
        s.setClipToPadding(false);
        s.setPadding(0, 0, 0, UI.dp(this, 24));
        return s;
    }
}
