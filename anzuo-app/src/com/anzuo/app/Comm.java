package com.anzuo.app;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 通信引擎：好友连接、消息投递、朋友圈同步、媒体分块。
 *
 * 一条常驻长连接上跑全部控制帧：
 *   HAVE  <ts>                 我已有的「你发来的消息」最大时间戳
 *   MHAVE <ts>                 我已有的朋友圈最大时间戳
 *   MSG   <enc>  / ACK <id>    消息与送达确认
 *   ONLINE <ts> <addr> <sig>   地址通告（D57）：我现在在这个地址
 *   MOM   <enc>                朋友圈帖子
 *   GETF  <hash> <off>         要一块媒体
 *   FIL   <hash> <total> <off> <b64>   给一块媒体
 *   NOF   <hash>               我没有这个文件了（过期/没收到过）
 *   PING / PONG                链路保活（D56），4 分钟一次
 *
 * 投递语义（D50/D51/D55）：
 *   - 消息先落自己的盘，再尝试推。推不出去就留在待发队列，下次连上重发。
 *   - 对方收到后回 ACK，我才把这条标成「已送达」——ACK 是唯一的确证。
 *   - 「已发出」只是「写进 socket 成功」，10 秒没 ACK 就降级成「已暂存」。
 *   - 没有第三方暂存：这就是「消息只存在两端」的字面实现。
 *
 * 在线检测（D56）：pumpOnce 每 8 秒干三件事——对待发的拨号、对空闲的探活、对超时的降级。
 */
public class Comm {

    public interface Listener {
        /** peer 为空表示「整体有变化」，界面自行决定重绘什么 */
        void onChange(String peer);
    }

    private static Comm I;

    public static synchronized Comm get(Context c) {
        if (I == null) I = new Comm(c.getApplicationContext());
        return I;
    }

    public static Comm peek() {
        return I;
    }

    private final Context ctx;
    public MsgStore store;
    public Media media;
    /**
     * 账本本体（事件序列）。Comm 只往里写「目录快照」一种事件，
     * 并把它转发给每条已建立的连接——这就是通讯录能离开这台手机的方式（D69）。
     */
    public Store chainStore;
    /**
     * 对端明确说过「我这儿没有这份文件」的 hash。
     *
     * 只影响界面文案，不代表永久放弃：对方重新拿到文件（比如他自己又发了一次）
     * 会走 onChunk 把它从这里删掉。
     */
    private final Set<String> noFile = new HashSet<String>();

    public volatile String myId = "";
    public volatile String myPub = "";
    public volatile String myName = "";
    /**
     * 我的头像（D71）：媒体哈希 + 版本 + 字节数。
     *
     * 不放进 Message/Post 里，因为头像不是「说过的话」，是「现在的我」——
     * 它没有历史，只有最新一版。空 hash 表示没有头像，界面用首字色块。
     */
    private volatile String myAvatar = "";
    private volatile long myAvatarTs;
    private volatile long myAvatarSize;
    private volatile byte[] seed;
    private volatile String myNameQ = "";

    private final Map<String, Net.Link> links = new HashMap<String, Net.Link>();
    private final Set<String> dialing = new HashSet<String>();
    private final Map<String, Long> activeUntil = new HashMap<String, Long>();
    /** 每个好友最近一次连接断开的原因（供界面定位「为什么掉线」） */
    private final Map<String, String> closeReasons = new HashMap<String, String>();
    private Net.Server server;
    public volatile Listener listener;

    /**
     * 别人该往哪连我。优先用握手时对端回报的公网 IP（最简 STUN），
     * 拿不到就退回本机 WiFi 地址。对称 NAT 下这两个都不对——那是 D46 要中继的原因。
     */
    private volatile String selfAddr = "";

    /** 去中心化地址簿（自举私有 DHT）。不转发消息，只交换「公钥→地址」 */
    private volatile Dht dht;

    /** 入站可达性自检的最近一次结论（NatProbe.NO_PUBLIC/LISTENING/REACHABLE…） */
    private volatile int inboundState = -1;
    /** 自检结论里列出的本机公网地址（v6 在前） */
    private final List<String> inboundAddrs = new ArrayList<String>();
    /** 最近一次被外部敲门（对端 ping 到我的公网地址）的时间，0 表示还没发生过 */
    private volatile long inboundKnockedAt;
    /** 敲门成功那个节点的地址（host:port），空串表示还没被公网敲过 */
    private volatile String inboundKnockedFrom = "";
    /** 主动探测确认的「别人看到的我的公网地址 host:port」，空串表示还没验证过 */
    private volatile String inboundVerifiedAddr = "";
    /**
     * 回显成功的时刻。注意这一条**不是**入站证据：回显是我们发出去的包、由对方
     * 告诉我们「它看到的源地址」，只能证明「我出得去、我的地址是公网地址」。
     * 入站放行与否，只有别人主动敲到我的端口才算数（见 inboundKnockedAt）。
     */
    private volatile long inboundEchoAt;
    /** 最近一次 v6 拨号成功 / 失败的时刻（给 Dial.preferV6 做自愈用） */
    private volatile long v6OkAt, v6FailAt;

    // ================================================================ 桥转发（§17.14）

    /**
     * 我是不是「桥」：有公网地址 + 入站可达 + 愿意转发。
     *
     * 信令转发是强制的（D48）——只要入站可达就自动当桥、自动替人转发信令，
     * 没有开关。媒体转发是自愿的（D45/D48），用 mediaRelayOn 单独控制。
     * 所以「是桥」只取决于一个物理事实：别人能不能连进来。
     */
    private volatile boolean relayReady;
    /**
     * 媒体转发开关：默认关（D45 媒体默认不过中继）。用户自愿开，开了之后
     * 打洞失败的连接才允许经我转发媒体。这是「鼓励开媒体转发赚积分」的入口。
     */
    private volatile boolean mediaRelayOn;
    /**
     * 转发流量台账（§17.14.2 计量基础）：我替别人转发的累计字节数。
     * 区分「自传」（link.up/down 已经是自传）和「转发」——转发是「A 借我发给 B」。
     * 只统计「他人流量」，自己的收发不算（D50 的 own 标记）。
     */
    private volatile long relayBytes;
    /** 信令转发的当日额度（D48：≤50MB/天） */
    private volatile long relayDailyUsed;
    private volatile long relayDayStart = System.currentTimeMillis();

    private Thread pump;
    private volatile boolean started;
    /** 上线时刻：只在最初五分钟里做「点名」（D71） */
    private long startedAt;
    /**
     * 点名窗口的基准时刻。正常等于 startedAt；当「没有可用桥但有待发消息」时会被
     * 重置为当前时刻，重新给一轮五分钟窗口，让桥（普通好友）有机会被再次叫醒。
     */
    private long rollBaseAt;
    /** 上一次重置点名窗口的时刻，用来给重置本身做 60 秒冷却，避免持续重拨 */
    private long lastRollResetAt;
    /** 上线后已经点过名的好友：一轮进程只点一次，不然每 8 秒拨一遍 */
    private final Set<String> rollCall = new HashSet<String>();

    private Comm(Context c) {
        ctx = c;
    }

    // ================================================================ 身份
    public synchronized void setMe(String id, byte[] sd, String name) {
        if (id == null || id.isEmpty() || sd == null) return;
        boolean same = id.equals(myId);
        myId = id;
        seed = sd;
        myName = name == null ? "" : name;
        myPub = Crypto.pubB64(sd);
        myNameQ = b64(myName);
        Log.i("anzuo", "setMe myId=" + id
                + " seedHex=" + Crypto.hex(sd)
                + " pub16=" + (myPub == null ? "" : myPub.substring(0, Math.min(16, myPub.length())))
                + " 首次/换号=" + !same);
        if (!same) {
            File root = new File(ctx.getFilesDir(), "chat");
            store = new MsgStore(root, id);
            media = new Media(root);
            Req.init(root);
        }
        ensureDht(sd);
        pushIdentity();
        ensurePump();
        announceLater();
    }

    /**
     * 改昵称。昵称只是显示名：可以重复、可以随时改，不参与任何验证（D65）。
     * 身份永远只有 account ID 一个。
     *
     * 改完要做三件事：更新自己对外报的名字（新握手用新名字）、
     * 给已连接的好友推一帧 NICK（他们不用重连就能看到）、通知界面重绘。
     */
    public void rename(String newName) {
        String v = Chat.cleanNick(newName);
        if (v.isEmpty() || !ready()) return;
        myName = v;
        myNameQ = b64(v);
        pushIdentity();
        broadcast("NICK\t" + b64(v));
        fire("");
    }

    // ================================================================ 头像
    public String avatarHash() {
        return myAvatar;
    }

    public long avatarTs() {
        return myAvatarTs;
    }

    public long avatarSize() {
        return myAvatarSize;
    }

    /**
     * 把账号里存着的头像交回通信层。**不推送**——只在启动时调用，
     * 真正发给好友的时机是「连上时 greet 报一次」和「用户改头像时广播一次」。
     */
    public synchronized void setMyAvatar(String hash, long ts, long size) {
        String h = hash == null ? "" : hash;
        if (!Avatar.validHash(h)) h = "";
        // 本地刚换过头像，别让一份更旧的账号快照把它顶回去
        if (ts < myAvatarTs) return;
        myAvatar = h;
        myAvatarTs = Math.max(0, ts);
        myAvatarSize = Math.max(0, size);
    }

    /**
     * 换头像。文件先落进媒体库（内容寻址），再广播一条带签名的声明。
     *
     * 广播是尽力而为：此刻离线的好友收不到。所以 greet 里还要再报一次——
     * 「推送」和「上线时补」两条腿，缺一条就会出现「他换过头像我这儿还是旧的」。
     */
    public boolean changeAvatar(File jpg) {
        if (!ready() || jpg == null || media == null) return false;
        String h = media.put(jpg);
        if (h.isEmpty()) return false;
        long size = media.size(h);
        if (size <= 0 || size > Avatar.MAX_BYTES) return false;
        return publishAvatar(h, Avatar.nextTs(myAvatarTs, System.currentTimeMillis()), size);
    }

    /** 撤掉头像，回到首字色块。同样要广播，否则好友那边会一直挂着旧图 */
    public boolean clearAvatar() {
        if (!ready()) return false;
        return publishAvatar("", Avatar.nextTs(myAvatarTs, System.currentTimeMillis()), 0);
    }

    private synchronized boolean publishAvatar(String hash, long ts, long size) {
        if (seed == null || myId == null || myId.isEmpty()) return false;
        String sig = Crypto.sign(seed, Avatar.canon(myId, ts, hash, size));
        if (sig.isEmpty()) return false;
        myAvatar = hash;
        myAvatarTs = ts;
        myAvatarSize = size;
        broadcast("AVA\t" + Avatar.enc(Avatar.make(myId, ts, hash, size, sig)));
        fire("");
        return true;
    }

    /** 我自己的头像声明（每次都要现签：版本号可能刚变过） */
    private String avatarFrame() {
        if (seed == null || myId.isEmpty() || myAvatar.isEmpty()) return null;
        if (media == null || !media.has(myAvatar)) return null;   // 文件没了就别报，免得好友空等
        String sig = Crypto.sign(seed, Avatar.canon(myId, myAvatarTs, myAvatar, myAvatarSize));
        if (sig.isEmpty()) return null;
        return "AVA\t" + Avatar.enc(Avatar.make(myId, myAvatarTs, myAvatar, myAvatarSize, sig));
    }

    /**
     * 收到对方的头像声明。
     *
     * 只认他本人的签名：帧里的 id 必须等于连接身份，公钥必须由 id 算出，
     * 签名必须对得上 (id, ts, hash, size)。少一条就等于「谁连上来谁都能换好友头像」。
     */
    private void onAvatar(Net.Link link, String rest) {
        Avatar.Frame f = Avatar.dec(rest);
        if (f == null) return;
        if (!link.peerId.equals(f.id)) return;
        if (!Avatar.verify(f, link.peerPub)) return;
        Chat.Friend fr = store.friend(link.peerId);
        if (fr == null) return;             // 陌生邻居：没有好友行可以挂，也就不存
        if (f.ts > fr.avatarTs) {
            store.setAvatar(link.peerId, f.hash, f.ts, f.size);
            fire(link.peerId);
        }
        // 文件不在本地就当场要。同一个人只会有一份，哈希就是文件名。
        if (!f.hash.isEmpty() && media != null && !media.has(f.hash)) {
            // 他刚刚亲口说「我的头像是这个」，之前那句 NOF 作废——再要一次
            noFile.remove(f.hash);
            link.send("GETF\t" + f.hash + "\t0");
        }
    }

    /**
     * 「你以前用的头像是这个」——好友在我重装之后帮我把头像捡回来（D71）。
     *
     * 三条限制缺一不可：
     *  · 只在我**没有**头像时采纳：有头像的人不需要别人替他决定长什么样；
     *  · 只认已经通过握手验过身份的好友连接（能走到这儿的都是）；
     *  · 格式与体积都要合法。
     * 采纳之后不立刻广播：等文件真的到了（avatarFrame 要求本地有文件），
     * 再签上我的名字发出去——不给别人一个「我签了、但字节不存在」的声明。
     */
    private void adoptAvatar(Net.Link link, String rest) {
        if (!myAvatar.isEmpty() || media == null) return;
        String[] f = rest.split("\t", -1);
        if (f.length < 3) return;
        String h = f[0].trim();
        long ts, size;
        try {
            ts = Long.parseLong(f[1].trim());
            size = Long.parseLong(f[2].trim());
        } catch (Exception e) {
            return;
        }
        if (!Avatar.validHash(h) || h.isEmpty()) return;
        if (ts <= 0 || size <= 0 || size > Avatar.MAX_BYTES) return;
        myAvatar = h;
        myAvatarTs = ts;
        myAvatarSize = size;
        fire("");
        if (!media.has(h)) link.send("GETF\t" + h + "\t0");
    }

    /** 群发一帧给所有活着的连接 */
    private void broadcast(String frame) {
        List<Net.Link> all;
        synchronized (links) {
            all = new ArrayList<Net.Link>(links.values());
        }
        for (Net.Link l : all) {
            if (l != null && !l.closed) l.send(frame);
        }
    }

    /**
     * 上线通告推迟 1.5 秒：让监听器先起来、已有的连接先重连，
     * 否则通告会全部落在「还没连接」的路径上，退化成一次性拨号。
     */
    private void announceLater() {
        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    Thread.sleep(1500);
                } catch (Exception e) {
                    return;
                }
                try {
                    announce();
                } catch (Exception e) {
                }
            }
        }, "anzuo-announce");
        t.setDaemon(true);
        t.start();
    }

    private void pushIdentity() {
        Net.Server s = server;
        if (s == null) return;
        s.myId = myId;
        s.myPub = myPub;
        s.myName = myName;
    }

    // ================================================================ 去中心化地址簿

    /** 初始化并启动 DHT（幂等）。用公钥字节做节点身份 */
    private void ensureDht(byte[] sd) {
        if (dht != null) return;
        byte[] pubBytes;
        try {
            pubBytes = Base64.decode(Crypto.pubB64(sd));
        } catch (Exception e) {
            pubBytes = Crypto.pubB64(sd).getBytes();
        }
        Dht d = new Dht(pubBytes);
        // 被外部敲门 = 入站可达的直接证据，记下来给自检用
        d.setInboundListener(new Dht.InboundListener() {
            public void onKnock(String fromHost, int fromPort) {
                // 先排掉「自己敲自己」：引导节点表里存着我自己（好让别人从码里认识我），
                // 一旦被当成对端拨自己，ping 会从本机直接投递进来、源地址正是我自己的
                // 全局 v6 —— 看起来完美符合「公网敲门」，实际一个包都没出过网。
                if (myOwnHosts().contains(fromHost)) {
                    Log.i("anzuo", "敲门来自我自己，忽略：" + fromHost + ":" + fromPort);
                    return;
                }
                // 只认公网来源。同一个 WiFi 里 192.168.x.x 敲我，证明的是局域网通，
                // 跟光猫放不放行毫无关系——以前不筛来源，局域网一个 ping 就能把
                // 状态顶成「入站可达」，那是自欺欺人。
                if (!NatProbe.isPublicSource(fromHost)) {
                    Log.i("anzuo", "敲门来自私网，不计入入站可达：" + fromHost + ":" + fromPort);
                    return;
                }
                inboundKnockedAt = System.currentTimeMillis();
                inboundKnockedFrom = fromHost + ":" + fromPort;
                if (inboundState < NatProbe.REACHABLE) inboundState = NatProbe.REACHABLE;
                Log.i("anzuo", "入站被公网敲门确认：" + inboundKnockedFrom);
                fire("");
            }
        });
        // 喂入已知引导节点（从扫码/历次连入攒下来的）
        if (store != null) d.addBootstrap(peerBootstraps());
        if (d.start()) dht = d;
    }

    /**
     * 把 store 里新攒下来的引导节点喂给正在运行的 DHT 实例。
     *
     * 关键：DHT 只在 ensureDht 初始化那一刻用 store.bootstraps() 喂过一次。
     * 之后扫码再存进来的引导节点，DHT 的 bootstraps 列表永远看不到——于是
     * DHT 的 lookup() 一开始 known 就是空的，dhtLookup 空手而归，跨网拨号
     * 只剩旧内网地址。这里把 store 里的最新列表补喂进去，作为自举网络的活水。
     */
    public void refreshBootstraps() {
        Dht d = dht;
        if (d == null || store == null) return;
        d.addBootstrap(peerBootstraps());
        // 引导节点就位后，立刻把自己的地址发布一次。否则「账号先于引导节点启动」
        // 的那次 announce 早就因为 lookup 空手而归失败了，之后永远没人知道我的地址。
        if (ready()) announceDht();
    }

    /** 入站可达性自检：返回最近一次结论，没做过就先做一次 */
    public int inboundProbe() {
        if (inboundState < 0) {
            int code = NatProbe.probe(Net.localIps(), Dht.PORT);
            inboundState = code;
            inboundAddrs.clear();
            inboundAddrs.addAll(NatProbe.publicAddrs(Net.localIps()));
            // 真被公网敲到过，就升级成「可达」。inboundKnockedAt 现在只由
            // 「公网来源的敲门」写入，回显不再参与，所以这条判据是干净的。
            if (inboundKnockedAt > 0 && code >= NatProbe.LISTENING) inboundState = NatProbe.REACHABLE;
        }
        return inboundState;
    }

    /** 自检列出的本机公网地址（v6 在前） */
    public List<String> inboundAddrs() {
        inboundProbe();
        return new ArrayList<String>(inboundAddrs);
    }

    /**
     * 重新做一次自检。网络换了（WiFi↔蜂窝、切卡、开热点）地址和结论都会变，
     * 但 inboundProbe() 一旦算过就直接返回缓存——那样「重新检测」按下去没反应，
     * 界面会一直显示上一个网络的地址。
     */
    public int recheckInbound() {
        synchronized (inboundAddrs) {
            inboundState = -1;
            inboundAddrs.clear();
        }
        return inboundProbe();
    }

    /** 最近一次被外部敲门的时间，0 表示还没被敲到过 */
    public long inboundKnockedAt() {
        return inboundKnockedAt;
    }

    /**
     * 主动入站验证：先让某个引导节点回显「它看到的我的源地址」，再**请它照这个地址
     * 往我的引导端口（47822）真发一个包**。
     *
     * 两步必须分开看，混在一起就是撒谎：
     *   ① 回显只证明「我出得去、我的地址是公网地址」。它是我们主动发出的包，回来的
     *      包属于「应答」，任何状态防火墙都会放行，所以证明不了入站。
     *   ② 对方主动敲我的 47822 才是入站证据——那个包不是我请求的回包，是外部主动
     *      发起的。收到它 → onKnock → 才是真的「别人能连到你」。
     *
     * 仍无服务器：验证双方都是网络里的普通节点，谁也没有特权。
     *
     * @return 空串表示「没有可验证的对端」（冷启动）或验证失败；非空是对方看到的
     *         「我的公网地址:端口」（那个端口是本次探测的临时端口，仅供人工核对）。
     */
    public String probeInbound() {
        Dht d = dht;
        if (d == null) return "";
        long before = inboundKnockedAt;
        // 敲哪个地址：自己的全局 v6 优先。运营商 NAT 的 v4 出口从外面永远敲不进来，
        // 拿它验入站只会得到「敲不到」，而真正该验的正是 v6 有没有被放行。
        String v6 = Net.globalV6();
        String seen = d.probeInbound(true, v6 == null ? "" : v6);   // 回显 + 请对方回敲 47822
        if (seen == null || seen.isEmpty()) return "";
        inboundVerifiedAddr = seen;
        inboundEchoAt = System.currentTimeMillis();
        // 等回敲到达。对方只是发一个 UDP 包，正常几百毫秒内就到；等 4 秒足够。
        for (int i = 0; i < 20; i++) {
            if (inboundKnockedAt != before) break;
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                break;
            }
        }
        boolean knocked = inboundKnockedAt != before;
        Log.i("anzuo", "入站验证：回显=" + seen + " 被回敲=" + (knocked ? "是（入站可达）" : "否（可能被防火墙挡）"));
        fire("");
        return seen;
    }

    /** 主动探测确认过的「别人看到的我的公网地址」，空串表示还没有 */
    public String inboundVerifiedAddr() {
        return inboundVerifiedAddr;
    }

    /** 回显成功的时刻（只证明出站通），0 表示没做过 */
    public long inboundEchoAt() {
        return inboundEchoAt;
    }

    /** 敲到我的那个公网节点的地址，空串表示还没被公网敲过 */
    public String inboundKnockedFrom() {
        return inboundKnockedFrom;
    }

    /** 我自己的全部地址（不带端口），用于把「自己」从引导节点和敲门来源里剔掉 */
    private java.util.Set<String> myOwnHosts() {
        java.util.Set<String> s = new java.util.HashSet<String>();
        for (String ip : Net.localIps()) {
            if (ip == null || ip.isEmpty()) continue;
            s.add(ip.trim());
            String bare = Net.stripScope(ip);
            if (bare != null && !bare.isEmpty()) s.add(bare);
        }
        if (selfAddr != null && !selfAddr.isEmpty()) {
            String h = Dial.hostOf(selfAddr);
            if (!h.isEmpty()) s.add(h);
        }
        return s;
    }

    /**
     * 喂给本机 DHT 的引导节点：必须把我自己剔掉。
     *
     * 为什么：announceDht 会把「我自己」也记进引导节点表（别人扫码时靠 &b= 认识我），
     * 而 ensureDht/refreshBootstraps 会把整张表原样喂回 DHT。DHT 于是把自己当成
     * 一个可拨的对端：probeInbound 挑中我、ping 我自己，包在本机就被投递了，
     * 源地址是我自己的全局 v6——onKnock 一看「公网来源」就判「入站可达」。
     * 从头到尾没有任何字节出过网，这是最恶劣的一类假证据。
     */
    private java.util.List<String> peerBootstraps() {
        java.util.List<String> out = new java.util.ArrayList<String>();
        if (store == null) return out;
        java.util.Set<String> mine = myOwnHosts();
        for (String hp : store.bootstraps()) {
            String host = Dial.hostOf(hp);
            if (host.isEmpty() || mine.contains(host)) continue;
            out.add(hp);
        }
        return out;
    }

    /** 有没有已知的引导节点（供入站自检判断「有没有对端能来敲门」） */
    public boolean hasBootstrapPeers() {
        return dht != null && !dht.bootstrapList().isEmpty();
    }

    /** 我是不是「有公网地址」→ 可当引导节点 */
    private boolean iAmPublic() {
        return Dht.hasPublicAddr(Net.localIps());
    }

    /**
     * 上线时把自己的地址发布到 DHT，并把「我」也记进引导节点（如果我有公网地址）。
     * 这是自举网络的关键：有公网地址的人自动成为锚点，网络不依赖任何固定服务器。
     */
    private void announceDht() {
        Dht d = dht;
        if (d == null || !ready()) return;
        try {
            int port = Wire.PORT;
            // 要发布出去的地址：优先「别人连我时看到的地址」（STUN 探测，最准），
            // 拿不到就用本机全局 v6（无 NAT、全球可路由），再退回本机 IPv4。
            // 之前只依赖 selfAddr——纯移动数据/冷启动下它永远为空，导致 DHT
            // 里存的映射是空地址，跨网时对端查到的地址根本连不上。
            java.util.List<String> local = Net.localIps();
            String v6 = Net.globalV6();
            String v4 = Net.localIp();
            String pubAddr = (selfAddr != null && !selfAddr.isEmpty()) ? selfAddr
                    : (v6 != null ? v6 : (v4.startsWith("127.") ? "" : v4));
            if (pubAddr.isEmpty()) {
                Log.i("anzuo", "announceDht 跳过：没有任何可发布地址 localIps=" + local);
                return;
            }
            // 用自己的公钥签「当前地址映射」，只有本人能更新自己的地址
            String canon = "anzuo-addr-v1|" + myId + "|" + pubAddr + "|" + port;
            byte[] sig = Base64.decode(Crypto.sign(seed, canon));
            Log.i("anzuo", "announceDht 引导节点数=" + d.bootstrapList().size()
                    + " 发布地址=" + pubAddr
                    + " 本机公网=" + (iAmPublic() ? "是" : "否")
                    + " 本机IP=" + local);
            String ext = d.announce(port, sig, pubAddr);
            Log.i("anzuo", "announceDht announce 结果 ext=" + (ext == null || ext.isEmpty() ? "(空/无人应答)" : ext));
            // 刷新桥状态：有公网地址 + 入站可达 = 自动当桥（信令转发强制，D48）
            refreshRelayState();
            // 有公网地址就把自己记进引导节点表，广播给后来的人。
            // v6 优先：v6 无 NAT、全球可路由，是引导节点最理想的锚点。
            if (iAmPublic()) {
                if (v6 != null) {
                    store.addSelfBootstrap(v6, Dht.PORT);
                    Log.i("anzuo", "announceDht 把自己加为引导节点 " + v6 + ":" + Dht.PORT);
                } else {
                    for (String ip : local) {
                        if (Dht.hasPublicAddr(java.util.Arrays.asList(ip))) {
                            store.addSelfBootstrap(ip, Dht.PORT);
                            Log.i("anzuo", "announceDht 把自己加为引导节点 " + ip + ":" + Dht.PORT);
                            break;
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.i("anzuo", "announceDht 异常 " + e);
        }
    }

    /**
     * 查好友在 DHT 上登记的地址。拨号前先问一句 DHT，拿到比「好友表里存的旧地址」
     * 更新的地址，跨网重连才有戏。
     */
    private java.util.List<String> dhtLookup(String peerId) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        Dht d = dht;
        if (d == null) return out;
        Chat.Friend f = store.friend(peerId);
        if (f == null || f.pub == null || f.pub.isEmpty()) return out;
        try {
            byte[] key = Dht.keyForPub(Base64.decode(f.pub));
            java.util.List<Dht.Peer> peers = d.lookupAddress(key);
            for (Dht.Peer p : peers) {
                String a = p.host + ":" + p.port;
                if (!out.contains(a)) out.add(a);
            }
            Log.i("anzuo", "dhtLookup peer=" + (peerId.length() > 8 ? peerId.substring(0, 8) : peerId)
                    + " 引导节点数=" + d.bootstrapList().size()
                    + " 查到地址=" + out);
        } catch (Exception e) {
        }
        return out;
    }

    public synchronized void bind(Net.Server s) {
        server = s;
        pushIdentity();
    }

    public boolean ready() {
        return store != null && media != null && !myId.isEmpty() && seed != null;
    }

    private static String b64(String s) {
        try {
            return Base64.encodeUrl(s.getBytes("UTF-8"));
        } catch (Exception e) {
            return "";
        }
    }

    // ================================================================ 出入连接
    /** 由 Net.Server 在收到 mode=chat 的 HELLO 后调用（在连接线程上，可阻塞） */
    public void onChat(Net.Link link) {
        if (!ready() || link == null) {
            if (link != null) link.close();
            return;
        }
        if (link.peerId.isEmpty() || link.peerPub.isEmpty()) {
            link.close();
            return;
        }
        // 公钥必须真的属于这个 ID，否则任何人都能自签一把公钥来冒充好友
        if (!Crypto.idFromPub(link.peerPub).equals(link.peerId)) {
            link.close();
            return;
        }
        if (link.peerId.equals(myId)) {
            link.close();
            return;
        }
        // 关键：先归一。link.peerId 是对方握手时自报的 ID——如果他换过设备、
        // 重装时没走「恢复账号」而是建了新号，这个 ID 会和好友表里的主 ID 对不上。
        // 直接造新记录，就会长出第二个「Noby」（列表两个同名、消息散在两份文件、
        // 点进去空白）。先按「昵称相同 + 地址对得上」找同一个人，找到就归到老熟人。
        String norm = store.mainId(link.peerId);
        Chat.Friend f = store.friend(norm);
        if (f == null) f = store.findTwinByNameAddr(link.peerId, link.peerName, link.peerAddr);
        Log.i("anzuo", "onChat 归一 peerId=" + link.peerId
                + " name=" + link.peerName + " addr=" + link.peerAddr
                + " pub16=" + (link.peerPub == null ? "" : link.peerPub.substring(0, Math.min(16, link.peerPub.length())))
                + " friend(mainId)=" + (store.friend(norm) != null)
                + " twin=" + (f == null ? "null" : f.id));
        if (f == null) {
            // 陌生人连进来：**不能**顺手加成好友。
            //
            // 以前这里直接 new 一个 Friend 落表，等于「谁拨到我的地址谁就是我好友」——
            // 扫码确认那一步形同虚设。现在只记一条请求，等他点同意；
            // 连接先登记着，是为了能把答复（HACK）沿原路回去。
            link.peerId = norm;
            register(norm, link, true);
            Req r = new Req();
            r.id = norm;
            r.name = (link.peerName == null || link.peerName.isEmpty())
                    ? Chat.placeholderName(norm) : Chat.cleanNick(link.peerName);
            r.pub = link.peerPub;
            r.dir = Req.IN;
            r.state = Req.PENDING;
            r.ts = System.currentTimeMillis();
            Req.put(r);
            Log.i("anzuo", "陌生人连上来了（未确认）：记一条好友请求 " + shortId(norm) + " " + r.name);
            // 不 greet：还没成为好友，不该把昵称、在线状态、聊天记录推给陌生人
            fire("");
            readLoop(link);
            return;
        } else {
            // 找到同一个人（老 ID）：沿用老 ID 当主键，别让新 ID 再分走一份文件
            norm = f.id;
            // 关键：把「现在这个新 ID」记成老熟人的别名。否则 mainId() 下次
            // 又认不出新 ID、friend() 又是 null，归一白做、每 8 秒刷一次屏、
            // 列表还冒出第二个同名对话框。这条边要落进 alias.txt 才持久。
            if (!link.peerId.equals(norm)) {
                store.aliasTo(link.peerId, norm);
                // 别名建好后，把历史残留的重复记录一次性收敛掉（同 pub / 同昵称+地址），
                // 别让「两个 test1」继续躺在列表里——光是建别名只保证以后不再长新的，
                // 已经长出来的那两条还得靠 collapse 合并、删掉 losers、搬会话。
                store.collapseNow();
            }
        }
        if (link.peerName != null && !link.peerName.isEmpty()) f.name = link.peerName;
        f.pub = link.peerPub;
        if (link.peerAddr != null && !link.peerAddr.isEmpty()) {
            f.addr = link.peerAddr;
            // 对端从哪个源地址连过来的，也是他的一个真实可达地址（D72）
            if (!f.addrs.contains(link.peerAddr)) f.addrs.add(link.peerAddr);
        }
        f.lastSeen = System.currentTimeMillis();
        store.upsert(f);
        // 归并之后 link.peerId 必须改成主 ID，否则后续 readLoop/onMsg 落盘、
        // addRx 记账、register 登记全都对不上号
        link.peerId = store.mainId(f.id);

        register(link.peerId, link, true);
        greet(link);
        readLoop(link);
    }

    /**
     * 登记一条连接。同一个好友只保留一条。
     *
     * 这里有个必须处理的碰撞（glare）：两个人都打开对方，各拨一次，
     * 于是有两条连接 x（A→B）和 y（B→A）。如果两边都「后到的覆盖先到的」，
     * A 保留 y、B 保留 x，而 y 已被 B 关掉、x 已被 A 关掉——双方都在写一条
     * 对方已经关闭的连接，消息发得出去却收不到，10 分钟后双双判死。
     *
     * 消解办法：按 ID 大小定方向，两端算出来的是同一条。
     *   ID 小的一方保留「自己拨出去的」
     *   ID 大的一方保留「对方拨进来的」
     * 两条规则指的是同一个 socket，所以两端都会留下 x。
     */
    // 注意锁对象：links 的读方（link()/onlineCount()/allLinks…）全都 synchronized (links)。
    // 这里以前是 synchronized 方法（= 锁 this），写方锁 this、读方锁 links = 两个不同的
    // 监视器同时摸同一个 HashMap —— 并发下会把哈希表内部结构写坏（丢链/死循环 get）。
    // 规矩：**谁摸 links 谁就锁 links**，不要用别的锁代替。
    private void register(String peer, Net.Link link, boolean inbound) {
        link.inbound = inbound;
        Net.Link old;
        boolean dropNew = false;
        boolean replaced = false;
        String why = "";
        synchronized (links) {
            old = links.get(peer);
            if (old != null && old != link && !old.closed) {
                boolean keepNew;
                if (old.inbound == link.inbound) {
                    // 同向重复 = 他重连了（换网 / 恢复信号 / 从休眠醒来）。新的那条才代表
                    // 他「现在」的路由，旧的大概率已经半开——必须留新的。
                    //
                    // 以前这里也按 ID 大小选，同向时那条规则毫无意义：ID 小的那一端会把
                    // 对方刚重连上来的连接关掉、继续用那条已经死掉的旧连接。表现就是
                    // 「明明连着，消息却要等好几分钟」——因为旧连接上写进去的字节全进了黑洞。
                    keepNew = true;
                    why = "碰撞淘汰：被同向新连接替换";
                } else {
                    boolean mineIsSmaller = myId.compareTo(peer) < 0;
                    // 该保留的那条，在我这一端应该是「入站」吗？
                    boolean keepInbound = !mineIsSmaller;
                    keepNew = old.inbound != keepInbound;
                    why = "碰撞淘汰：被反方向的连接替换";
                }
                if (!keepNew) {
                    dropNew = true;
                } else {
                    links.put(peer, link);
                    replaced = true;
                }
            } else {
                links.put(peer, link);
            }
        }
        if (dropNew) {
            // 手里这条就是该留的那条，新来的重复连接直接关掉
            link.closeReason = "碰撞淘汰：已有同方向的连接";
            link.close();
            return;
        }
        // 手里这条是碰撞中该淘汰的那条：换掉它（close/落盘都不在 links 锁里做，
        // 它们各自有锁，而且 close 可能反手进 unregister —— 靠 links 锁的可重入兜着，
        // 但别把磁盘 IO 圈进临界区里）
        if (replaced) {
            old.closeReason = why;
            if (store != null) {
                Chat.Friend f = store.friend(peer);
                if (f != null) {
                    f.lastSeen = System.currentTimeMillis();
                    store.upsert(f);
                }
            }
            old.close();
            return;
        }
        // 新连接=对端可能已经升级：上次它说「不认识二进制转发帧」的结论作废，
        // 允许再试一次。只在重连时清，不按时间清，避免反复试错。
        synchronized (relayBinNak) {
            relayBinNak.remove(peer);
        }
        // 连接建立本身就是「他可达」的证据，撤销「桥够不到他」的记录。
        // 这里不 fire：register 由网络线程调用，界面刷新交给 onOnline/收消息那几处。
        synchronized (offlineAt) {
            offlineAt.remove(peer);
        }
        if (store != null) {
            Chat.Friend f = store.friend(peer);
            if (f != null) {
                f.lastSeen = System.currentTimeMillis();
                store.upsert(f);
            }
        }
    }

    private void unregister(String peer, Net.Link link) {
        synchronized (links) {
            if (links.get(peer) == link) {
                links.remove(peer);
                if (link.closeReason != null && !link.closeReason.isEmpty()) {
                    // 和 lastCloseReason 同一把锁（closeReasons），别在 links 锁里裸写
                    synchronized (closeReasons) {
                        closeReasons.put(peer, link.closeReason);
                    }
                }
            }
        }
        // 桥断开就不再是桥：从内存集合里摘掉，免得 relayAvailable/relaySend 白遍历。
        // 桥是普通用户，不持久化，下次它重连再宣告一次自然回到集合里。
        if (link.peerId != null && !link.peerId.isEmpty()) {
            synchronized (relayPeers) {
                relayPeers.remove(link.peerId);
            }
        }
        fire(peer);
    }

    /** 某个好友最近一次掉线的原因；没掉过线返回空串。给「本机节点」诊断页用。 */
    public String lastCloseReason(String peer) {
        synchronized (closeReasons) {
            String s = closeReasons.get(peer);
            return s == null ? "" : s;
        }
    }

    public Net.Link link(String peer) {
        synchronized (links) {
            Net.Link l = links.get(peer);
            return l == null || l.closed ? null : l;
        }
    }

    /** 通话状态变化 —— 交给界面重绘 */
    public void notifyCall() {
        fire("");
    }

    /** 本地改了东西（比如好友备注），让界面重绘一次 */
    public void refresh() {
        fire("");
    }

    /**
     * 「此刻连着对方」——不是「socket 对象没被 close」。
     *
     * 半开连接（对端消失、NAT 表项过期）的 socket 一直是「没关」的状态，
     * 只看 closed 会把死连接当成在线，消息写进黑洞。所以这里必须带上空闲时间（D56）。
     */
    public boolean online(String peer) {
        Net.Link l = link(peer);
        if (l == null) return false;
        return !Delivery.isDead(l.lastIn, System.currentTimeMillis());
    }

    public int onlineCount() {
        synchronized (links) {
            int n = 0;
            for (Net.Link l : links.values()) if (!l.closed) n++;
            return n;
        }
    }

    /**
     * 「有没有活着的桥可用」——不针对某个 peer，只看本机此刻是否连着至少一个
     * 宣告过自己是桥、且连接还活着的对端。桥中转是「信令可送达」的兜底：
     * 直连不通时，只要有个桥能帮我搬帧，文本消息就发得出去。
     *
     * 注意这是弱保证：桥连着我，不等于桥也连着我要找的那个人。所以界面上不能
     * 只凭它说「经桥可达」——那要另看 relayConfirmed(peer) 有没有真凭据。
     */
    public boolean relayAvailable() {
        synchronized (relayPeers) {
            for (String bid : relayPeers) {
                if (bid == null || bid.isEmpty() || bid.equals(myId)) continue;
                Net.Link bl = link(bid);
                if (bl != null) return true;      // 桥还活着
            }
        }
        return false;
    }

    /**
     * 「这个 peer 经桥确实走得通」——有真凭据才返回 true。
     *
     * 凭据只有一种：我在最近十分钟里真的收到了他经桥发来的帧（MSG 或 ACK）。
     * 光有桥不够，因为桥可能压根没连着他。界面据此区分「经桥可达」和
     * 「有中继但没验证过」，不再凭一个全局的 relayAvailable() 就说能到人。
     */
    public boolean relayConfirmed(String peer) {
        if (peer == null || peer.isEmpty()) return false;
        synchronized (relayOkAt) {
            Long t = relayOkAt.get(peer);
            return t != null && System.currentTimeMillis() - t < 10 * 60_000L;
        }
    }

    /**
     * 扫到一个码：连过去，把对方加成好友。
     *
     * refHint 来自码里的 ref（出码人的账号 ID）。连上之后必须核对：
     * 对方在握手时自报的 ID 必须与码里的一致，否则说明这个地址已经被别人占用。
     * 海报码可以不带 ref，那就采用对方自报的 ID（TOFU：第一次见到的就是它）。
     */
    // —— 加好友的结果码：界面必须能区分，否则用户只看到「失败了」三个字 ——
    public static final int INV_OK = 1;
    public static final int INV_NOT_READY = 2;    // 本机还没有账号
    public static final int INV_NO_ID = 3;        // 码里没有账号 ID
    public static final int INV_SELF = 4;         // 扫的是自己的码
    public static final int INV_UNREACHABLE = 5;  // 好友加上了，但这次没连上
    public static final int INV_PENDING = 6;      // 请求送到了，等对方点同意
    public static final int INV_REFUSED = 7;      // 对方拒绝了

    public interface InviteCb {
        /** host 是最后试过的地址；errKind 是「分诊结果码」（JoinDiag.BAD_CODE / SAME_LAN_DEAD /
         *  NO_V6 等，成功时 JoinDiag.K_OK），不是传输层 K_TIMEOUT/K_REFUSED——那个只用于
         *  classify 内部换算，直接递给界面会把「握手失败」错报成「本机没有 IPv6」。 */
        void done(int code, String peerId, String name, String host, int errKind, String why);
    }

    public void invite(String host, int port, String refHint, String nameHint) {
        java.util.List<String> one = new java.util.ArrayList<String>();
        if (host != null && !host.isEmpty()) one.add(host);
        invite(one, port, refHint, nameHint, null);
    }

    /**
     * 扫码加好友。
     *
     * 关键在顺序（D64）：**先把好友落盘，再去连**。
     * 以前是「连上了才算好友」，于是三种情况全部静默失败——
     * 本机还没账号（欢迎页扫码正是这一种）、对方不在线、对方中继没在跑。
     * 而码本身就是介绍信：ref 是自证身份（SHA-256(公钥) 前 20 字节），
     * 存下 ID 不会认错人，公钥等真连上时再补，并用 idFromPub 校验。
     */
    public void invite(final java.util.List<String> hosts, final int port,
                       final String refHint, final String nameHint, final InviteCb cb) {
        if (!ready()) {
            if (cb != null) cb.done(INV_NOT_READY, refHint, nameHint, null, JoinDiag.K_OTHER,
                    "本机还没有账号");
            return;
        }
        if (refHint == null || refHint.isEmpty()) {
            if (cb != null) cb.done(INV_NO_ID, "", nameHint, null, JoinDiag.K_OTHER,
                    "码里没有账号 ID");
            return;
        }
        if (refHint.equals(myId)) {
            if (cb != null) cb.done(INV_SELF, refHint, nameHint, null, JoinDiag.K_OTHER,
                    "这是你自己的码");
            return;
        }
        final java.util.List<String> list = new java.util.ArrayList<String>();
        if (hosts != null) {
            for (String h : hosts) if (h != null && !h.isEmpty() && !list.contains(h)) list.add(h);
        }

        // ① 先落好友：关系由码确定，不以「当场连上」为前提
        // 但先归一：对方可能换机重建过账号（ID 变了），这时码里的新 ID 在好友表里
        // 查不到，直接 upsert 会长出第二个「同名好友」。先按「昵称+地址」这条弱证据
        // 找老熟人（和 onChat 用的是同一套），找到就沿用老 ID，别另起炉灶。
        String firstHost = list.isEmpty() ? "" : list.get(0);
        String firstAddr = firstHost.isEmpty() ? "" : firstHost + ":" + port;
        Chat.Friend twin = store.findTwinByNameAddr(refHint, nameHint, firstAddr);
        String normRef = twin != null ? twin.id : refHint;
        Log.i("anzuo", "invite 归一 refHint=" + refHint
                + " nameHint=" + nameHint + " firstAddr=" + firstAddr
                + " friend(refHint)=" + (store.friend(refHint) != null)
                + " twin=" + (twin == null ? "null" : twin.id)
                + " 好友表现有=" + store.friends().size() + " 人");
        // 把码里的全部候选地址（内网 v4 + 全局 v6 + …）都记下来，别只留连上的那一个。
        // 只留一个的话，两人以后不在同一个 WiFi，就再也拨不通了（D72）。
        java.util.List<String> fullAddrs = new java.util.ArrayList<String>();
        for (String h : list) if (h != null && !h.isEmpty()) fullAddrs.add(h + ":" + port);

        Chat.Friend existing = store.friend(normRef);
        final boolean alreadyFriend = existing != null
                && existing.pub != null && !existing.pub.isEmpty();

        if (alreadyFriend) {
            // 老朋友重新扫一次码：只补地址，直接连，不再走「请求确认」——
            // 关系早就建立了，每次扫码都弹一次确认纯属骚扰。
            if (!fullAddrs.isEmpty()) store.mergeAddrs(normRef, fullAddrs);
            store.collapseNow();
            fire("");
        } else {
            // 还不是好友：记一条「我发出的请求」，**不**先落好友表。
            // 落好友表就意味着对方的公钥已经在手上，而公钥只能从握手或
            // 对方的 HACK 里拿到——没有它，写进去的也只是一条发不出消息的空壳。
            Req r = Req.get(normRef);
            if (r == null) r = new Req();
            r.id = normRef;
            r.dir = Req.OUT;
            r.state = Req.PENDING;
            r.ts = System.currentTimeMillis();
            if (nameHint != null && !nameHint.isEmpty()) r.name = nameHint;
            if (r.name == null || r.name.isEmpty()) r.name = Chat.placeholderName(normRef);
            if (!fullAddrs.isEmpty()) r.addrs = join(fullAddrs);
            Req.put(r);
            fire("");
        }

        // ② 再连：逐个候选地址试；连上之后**还要等对方点同意**
        Thread t = new Thread(new Runnable() {
            public void run() {
                int lastKind = JoinDiag.K_OTHER;
                String lastWhy = "";
                String lastHost = list.isEmpty() ? null : list.get(0);
                for (String h : list) {
                    lastHost = h;
                    Net.Open o = Net.openChat2(h, port, myId, myPub, myName, 6000);
                    if (o.link == null) {
                        lastKind = o.kind;
                        lastWhy = o.reason;
                        continue;
                    }
                    Net.Link l = o.link;
                    if (!l.peerId.equals(refHint)) {
                        // 这个地址上现在是另一个人：不认，换下一个候选
                        l.close();
                        lastKind = JoinDiag.K_OTHER;
                        lastWhy = "这个地址上的人是 " + Crypto.shortId(l.peerId);
                        continue;
                    }
                    // 连接的 peerId 归一：后续 readLoop/onMsg 落盘、addRx 记账都按主 ID 对号
                    l.peerId = normRef;
                    register(normRef, l, false);
                    if (alreadyFriend) {
                        // 老朋友：直接开工
                        if (!fullAddrs.isEmpty()) store.mergeAddrs(normRef, fullAddrs);
                        Chat.Friend f = store.friend(normRef);
                        if (f != null) {
                            if (l.peerName != null && !l.peerName.isEmpty()) f.name = l.peerName;
                            f.pub = l.peerPub;
                            f.addr = h + ":" + port;
                            f.lastSeen = System.currentTimeMillis();
                            store.upsert(f);
                        }
                        greet(l);
                        fire("");
                        if (cb != null) cb.done(INV_OK, normRef,
                                f == null ? nameHint : f.name, h, JoinDiag.K_OK, "");
                        readLoop(l);
                        return;
                    }
                    // 新朋友：直连上了也要发请求，等对方点同意
                    sendHelloOnLink(l, Relay.ST_WAIT, false);
                    // 读线程必须另起：readLoop 会一直阻塞到这条连接断开，
                    // 直接调它的话下面的「等答复」永远轮不到，界面会一直没反应。
                    final Net.Link fl = l;
                    Thread rt = new Thread(new Runnable() {
                        public void run() {
                            readLoop(fl);
                        }
                    }, "anzuo-invite-read");
                    rt.setDaemon(true);
                    rt.start();
                    int st = waitHelloAck(normRef, HELLO_WAIT_MS);
                    if (st == Req.OK) {
                        Chat.Friend f = store.friend(normRef);
                        if (cb != null) cb.done(INV_OK, normRef,
                                f == null ? nameHint : f.name, h, JoinDiag.K_OK, "");
                        return;
                    }
                    if (st == Req.NO) {
                        if (cb != null) cb.done(INV_REFUSED, normRef, nameHint, h,
                                JoinDiag.K_OK, "对方拒绝了");
                        return;
                    }
                    if (cb != null) cb.done(INV_PENDING, normRef, nameHint, h,
                            JoinDiag.K_OK, "请求已送到，等对方在手机上点同意");
                    return;
                }
                fire("");
                // 直连全失败：试试让桥把请求带过去。
                // 这一步是「跨公网加好友」的唯一出路——两人都在 NAT 后面够不到彼此，
                // 但只要都连着同一台桥，桥就能把这条不透明的小帧搬过去。
                if (!alreadyFriend && sendHelloViaBridge(normRef, Relay.ST_WAIT, false)) {
                    Log.i("anzuo", "invite 直连失败，已把好友请求交给桥 target=" + shortId(normRef));
                    int st = waitHelloAck(normRef, HELLO_WAIT_MS);
                    if (st == Req.OK) {
                        Chat.Friend f = store.friend(normRef);
                        if (cb != null) cb.done(INV_OK, normRef,
                                f == null ? nameHint : f.name, lastHost, JoinDiag.K_OK,
                                "经桥加上的");
                        return;
                    }
                    if (st == Req.NO) {
                        if (cb != null) cb.done(INV_REFUSED, normRef, nameHint, lastHost,
                                JoinDiag.K_OK, "对方拒绝了");
                        return;
                    }
                    if (cb != null) cb.done(INV_PENDING, normRef, nameHint, lastHost,
                            JoinDiag.K_OK, "经桥把请求送到了，等对方点同意");
                    return;
                }
                // lastKind 是传输层失败种类（K_TIMEOUT/K_REFUSED/…），不能直接给界面——
                // 界面按 JoinDiag 的分诊码解释，两个值域撞车（K_OTHER=9 恰好等于分诊码
                // NO_V6=9），会把内网 IPv4 错报成「本机没有 IPv6」。这里先换算一次。
                int diagKind = JoinDiag.classify(lastHost, Net.localIp(), Net.globalV6(), lastKind);
                if (cb != null) cb.done(INV_UNREACHABLE, refHint, nameHint, lastHost, diagKind, lastWhy);
            }
        }, "anzuo-invite");
        t.setDaemon(true);
        t.start();
    }

    // ================================================================ 好友请求（HELLO / HACK）

    /** 等对方答复的时长：人要去点一下「同意」，给足时间但别让界面一直转圈 */
    private static final long HELLO_WAIT_MS = 15_000L;

    /** 拒绝之后这段时间内，同一个人再发请求不再弹提示（防止反复骚扰） */
    private static final long REQ_MUTE_MS = 30 * 60_000L;

    /** 我这一端构造的 HELLO / HACK（含签名） */
    private String helloFrame(String state, boolean ack) {
        if (!ready()) return "";
        long ts = System.currentTimeMillis();
        String sig = Crypto.sign(seed, Relay.helloCanon(myId, ts));
        if (sig.isEmpty()) return "";
        if (ack) {
            return Relay.hackPayload(myId, myPub, myNameQ, Wire.genesis16(), state, ts, sig);
        }
        return Relay.helloPayload(myId, myPub, myNameQ, Wire.genesis16(), ts, sig);
    }

    /** 直连链路上发请求（post 是写队列异步接口，返回值是 void，这里按「连接还活着」算成功） */
    private boolean sendHelloOnLink(Net.Link l, String state, boolean ack) {
        String f = helloFrame(state, ack);
        if (f.isEmpty() || l == null || l.closed) return false;
        l.post(f);
        return !l.closed;
    }

    /**
     * 经桥发请求（我够不到他，但桥够得到）。
     *
     * **向所有活着的桥同时投递**，不是只挑一台：地址簿里可能有好几台桥，
     * 我并不知道目标此刻连在哪一台上——只问一台，它回一句 NO_PEER 就白等 15 秒。
     * 全发一遍，谁能送到谁送；对方会收到多份同样的请求，由收方按 ID 去重，
     * 答复也会沿每条路各回来一份，先到先用。
     *
     * @return 是否至少交给了一台桥
     */
    private boolean sendHelloViaBridge(String peer, String state, boolean ack) {
        String f = helloFrame(state, ack);
        if (f.isEmpty()) return false;
        String to = Relay.toFrame(peer, f);
        List<String> bridges;
        synchronized (relayPeers) {
            bridges = new ArrayList<String>(relayPeers);
        }
        int sent = 0;
        for (String bid : bridges) {
            if (bid == null || bid.isEmpty() || bid.equals(peer) || bid.equals(myId)) continue;
            Net.Link bl = link(bid);
            if (bl == null || bl.closed) continue;
            if (!bl.send(to)) continue;
            sent++;
        }
        if (sent > 0) {
            Log.i("anzuo", "HELLO 经 " + sent + " 台桥 → " + shortId(peer) + " " + f.length() + "B");
            return true;
        }
        return false;
    }

    /** 收到请求后的答复：原来从哪条路来的就从哪条路回去 */
    private void replyHello(Net.Link via, boolean viaBridge, String peer, String state) {
        if (via == null) return;
        String f = helloFrame(state, true);
        if (f.isEmpty()) return;
        if (viaBridge) via.post(Relay.toFrame(peer, f));
        else via.post(f);
    }

    /**
     * 校验一条 HELLO / HACK。返回 null 表示可信，否则返回原因（只用于日志）。
     *
     * 三道闸：
     *   1. 创世一致（同一个应用/同一张网络）；
     *   2. ID 自证——ID 必须等于公钥的哈希，否则任何人都能拿别人的 ID 配自己的公钥；
     *   3. 时间戳新鲜 + 签名对得上。
     */
    private String checkHello(Relay.Hello h) {
        if (h.id.isEmpty() || h.pub.isEmpty()) return "缺字段";
        if (!h.gen16.isEmpty() && !Wire.genesis16().equals(h.gen16)) return "不是同一个网络";
        String realId = Crypto.idFromPub(h.pub);
        if (realId.isEmpty() || !realId.equals(h.id)) return "ID 与公钥不匹配";
        if (!Delivery.fresh(h.ts, System.currentTimeMillis())) return "时间戳过期";
        if (!Crypto.verify(h.pub, Relay.helloCanon(h.id, h.ts), h.sig)) return "签名不对";
        return null;
    }

    /** 收到好友请求或答复。via 是「帧抵达的那条连接」，viaBridge 表示它是桥 */
    private void onHello(Net.Link via, boolean viaBridge, String payload) {
        Relay.Hello h = Relay.parseHello(payload);
        if (h == null || !ready()) return;
        if (h.id.equals(myId)) return;
        String bad = checkHello(h);
        if (bad != null) {
            Log.w("anzuo", "收到好友请求但拒绝：" + bad + " id=" + shortId(h.id));
            return;
        }
        String nm = Chat.cleanNick(h.nick());
        if (h.ack) {
            onHelloAck(h, nm);
            return;
        }
        // ── 对方请求加我 ──
        Chat.Friend f = store.friend(h.id);
        if (f != null && f.pub != null && !f.pub.isEmpty()) {
            // 已经是好友（可能换过设备重发）：直接回 ok，顺带把公钥补新
            f.pub = h.pub;
            if (f.name == null || f.name.isEmpty() || Chat.isPlaceholder(f.name)) {
                if (!nm.isEmpty()) f.name = nm;
            }
            store.upsert(f);
            replyHello(via, viaBridge, h.id, Relay.ST_OK);
            fire(h.id);
            return;
        }
        Req old = Req.get(h.id);
        long now = System.currentTimeMillis();
        if (old != null && old.state == Req.NO && now - old.ts < REQ_MUTE_MS) {
            // 刚拒绝过：不弹提示，直接回绝，免得同一请求反复打扰
            replyHello(via, viaBridge, h.id, Relay.ST_NO);
            return;
        }
        // 同一个请求会从每一台桥各到一份（对方是「全桥投递」），也可能同时走直连。
        // 已经有一条待处理的了就只回「wait」，不要重复弹提示、重复刷界面。
        if (old != null && old.state == Req.PENDING && old.dir == Req.IN
                && now - old.ts < 10_000L) {
            old.ts = now;
            if (old.pub == null || old.pub.isEmpty()) old.pub = h.pub;
            Req.put(old);
            replyHello(via, viaBridge, h.id, Relay.ST_WAIT);
            Log.i("anzuo", "好友请求重复抵达（多桥），只回 wait " + shortId(h.id));
            return;
        }
        Req r = new Req();
        r.id = h.id;
        r.name = nm.isEmpty() ? Chat.placeholderName(h.id) : nm;
        r.pub = h.pub;
        r.dir = Req.IN;
        r.state = Req.PENDING;
        r.ts = now;
        Req.put(r);
        Log.i("anzuo", "收到好友请求 " + shortId(h.id) + " " + r.name + "（经桥=" + viaBridge + "）");
        replyHello(via, viaBridge, h.id, Relay.ST_WAIT);
        fire("");
    }

    /** 对方对我发出的请求的答复 */
    private void onHelloAck(Relay.Hello h, String nm) {
        long now = System.currentTimeMillis();
        Req r = Req.get(h.id);
        if (Relay.ST_OK.equals(h.state)) {
            Chat.Friend f = store.friend(h.id);
            if (f == null) f = new Chat.Friend();
            f.id = h.id;
            f.pub = h.pub;
            if (!nm.isEmpty() && (f.name == null || f.name.isEmpty() || Chat.isPlaceholder(f.name))) {
                f.name = nm;
            }
            if (f.name == null || f.name.isEmpty()) f.name = Chat.placeholderName(h.id);
            if (r != null && r.addrs != null && !r.addrs.isEmpty()) {
                for (String a : r.addrs.split(",")) if (!a.isEmpty()) f.addrs.add(a);
            }
            if (f.addr == null || f.addr.isEmpty()) {
                if (!f.addrs.isEmpty()) f.addr = f.addrs.get(0);
            }
            f.lastSeen = now;
            store.upsert(f);
            store.collapseNow();
            Req.remove(h.id);
            Log.i("anzuo", "好友请求已同意 " + shortId(h.id) + " " + f.name);
            fire("");
            return;
        }
        if (Relay.ST_NO.equals(h.state)) {
            if (r == null) {
                r = new Req();
                r.id = h.id;
                r.dir = Req.OUT;
                if (!nm.isEmpty()) r.name = nm;
            }
            r.state = Req.NO;
            r.ts = now;
            r.pub = h.pub;
            Req.put(r);
            Log.i("anzuo", "好友请求被拒绝 " + shortId(h.id));
            fire("");
            return;
        }
        // wait：对方收到了，正在决定
        if (r == null) {
            r = new Req();
            r.id = h.id;
            r.dir = Req.OUT;
            if (!nm.isEmpty()) r.name = nm;
        }
        r.state = Req.PENDING;
        r.ts = now;
        r.pub = h.pub;
        Req.put(r);
        fire("");
    }

    /** 等对方答复：返回 Req.OK / Req.NO / -1（还没答复） */
    private int waitHelloAck(String id, long ms) {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            Chat.Friend f = store.friend(id);
            if (f != null && f.pub != null && !f.pub.isEmpty()) return Req.OK;
            Req r = Req.get(id);
            if (r != null && r.dir == Req.OUT && r.state == Req.NO) return Req.NO;
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                break;
            }
        }
        Chat.Friend f = store.friend(id);
        if (f != null && f.pub != null && !f.pub.isEmpty()) return Req.OK;
        return -1;
    }

    /** 我点了「同意」 */
    public void acceptRequest(String id) {
        Req r = Req.get(id);
        if (r == null) return;
        Chat.Friend f = store.friend(id);
        if (f == null) f = new Chat.Friend();
        f.id = id;
        f.pub = r.pub;
        if (f.name == null || f.name.isEmpty()) f.name = r.name;
        if (r.addrs != null && !r.addrs.isEmpty()) {
            for (String a : r.addrs.split(",")) if (!a.isEmpty() && !f.addrs.contains(a)) f.addrs.add(a);
        }
        f.lastSeen = System.currentTimeMillis();
        store.upsert(f);
        store.collapseNow();
        Req.remove(id);
        // 回 ok 也要有路：先试着直连，再退到桥（对方可能已经等着了）
        if (!sendHelloOnLink(link(id), Relay.ST_OK, true)) {
            sendHelloViaBridge(id, Relay.ST_OK, true);
        }
        Log.i("anzuo", "已同意好友请求 " + shortId(id) + " " + f.name);
        fire("");
    }

    /** 我点了「拒绝」 */
    public void rejectRequest(String id) {
        Req r = Req.get(id);
        if (r == null) return;
        r.state = Req.NO;
        r.ts = System.currentTimeMillis();
        Req.put(r);
        if (!sendHelloOnLink(link(id), Relay.ST_NO, true)) {
            sendHelloViaBridge(id, Relay.ST_NO, true);
        }
        Log.i("anzuo", "已拒绝好友请求 " + shortId(id));
        fire("");
    }

    /** 等对方确认的请求数（界面角标用） */
    public int pendingRequests() {
        return Req.waiting().size();
    }

    private static String join(List<String> xs) {
        StringBuilder sb = new StringBuilder();
        for (String x : xs) {
            if (x == null || x.isEmpty()) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(x);
        }
        return sb.toString();
    }

    /** 界面打开某个会话时调用：立刻尝试连一次（会持续 5 分钟的自动重连） */
    public void poke(String peer) {
        if (!ready() || peer == null) return;
        activeUntil.put(peer, System.currentTimeMillis() + 300_000L);
        dialAsync(peer);
    }

    // ================================================================ 发送
    public Chat.Msg sendText(String peer, String text) {
        if (!ready() || text == null || text.trim().isEmpty()) return null;
        Chat.Msg m = Chat.make(myId, peer, Chat.TEXT, text.trim(), "", 0, 0,
                System.currentTimeMillis());
        return send(peer, m);
    }

    public Chat.Msg sendMedia(String peer, int kind, File src, String caption, long durMs) {
        if (!ready() || src == null) return null;
        String h = media.put(src);
        if (h.isEmpty()) return null;
        long size = media.size(h);
        Chat.Msg m = Chat.make(myId, peer, kind, caption == null ? "" : caption, h, size, durMs,
                System.currentTimeMillis());
        return send(peer, m);
    }

    public Chat.Msg send(String peer, Chat.Msg m) {
        if (!ready()) return null;
        m.sig = Crypto.sign(seed, Chat.canon(m));
        if (m.sig.isEmpty()) return null;
        store.append(peer, m);
        m.state = Chat.Msg.ST_STORED;               // 先按最坏的算，成了再升
        Net.Link l = link(peer);                    // 只认活着的连接
        if (l == null) {
            // 没连着就主动拨一次：openChat 只 poke 一次，之后用户再发消息时，
            // 对方可能已经上线了。不在这里拨，消息就永远卡在「暂存」发不出去。
            poke(peer);
            // 直连不通就走桥中转：真机/模拟器分别在 NAT 后面互相够不到时，
            // 只要有一台入站可达的桥（比如 PC）同时连着双方，就能借它透传。
            // 桥瞎眼只搬字节，端到端验签在接收方照常做（D44/D46）。
            relaySend(peer, m);
        } else {
            // 关键：不能直接 link.send()——发消息来自 UI 主线程，Android 禁止
            // 主线程做网络 I/O，会抛 NetworkOnMainThreadException；send() 的
            // catch 又把整条连接 close 掉，于是「一发消息就掉线」。改走 post()
            // 的写队列线程，网络 I/O 在后台执行，主线程只负责入队。
            l.post("MSG\t" + Chat.enc(m));
            m.progress = -1;
            m.state = Chat.Msg.ST_SENT;             // 写进 socket ≠ 送达（D55）
            m.sentAt = System.currentTimeMillis();
        }
        fire(peer);
        return m;
    }

    /**
     * 直连不通时，把消息经「已宣告的桥」中转给目标（D44/D46）。
     *
     * 桥是普通节点，只是恰好入站可达。它收到 RTO 后原样搬给 target，
     * 不解析、看不懂内容（没有 A↔B 的会话密钥）。target 收到 RFR 后
     * 照常用发送者公钥验签、落盘、经桥回 ACK——端到端语义不变。
     *
     * 这里只做「找一个活着的桥发出去」，不阻塞、不重试。发出去这条帧
     * 如果桥回 RNAK（找不到 target / 额度满），由 onRelayNak 记录，下次
     * 发送再试别的桥。桥集合 relayPeers 只增不减，但这里用 link() 检查
     * 桥是否还连着，死桥自动跳过。
     */
    /**
     * 这条消息是不是「刚经桥发出去、还在等 ACK」。
     *
     * 用来给直连建立后的补发（greet / onOnline）做去重：同一句话已经交给桥搬了
     * 一遍，直连握手成功后又搬一遍纯属浪费（对方按 id 去重不会重复显示，但流量
     * 白烧）。只有状态还是 ST_SENT 才算——若已因超时降回 ST_STORED，说明桥那条
     * 路没成，这次直连必须补上。
     */
    private boolean recentlyRelayed(Chat.Msg m) {
        if (m == null || m.state != Chat.Msg.ST_SENT) return false;
        synchronized (relayJustSent) {
            Long t = relayJustSent.get(m.id);
            return t != null && System.currentTimeMillis() - t < RELAY_RETRY_MS;
        }
    }

    /**
     * 经桥发一条文本消息（异步包装）。UI 线程调它不能阻塞，所以起一个短命线程；
     * 真正的发送逻辑在 relaySendNow。
     */
    private void relaySend(final String peer, final Chat.Msg m) {
        if (peer == null || m == null || m.hasMedia()) return;
        Thread t = new Thread(new Runnable() {
            public void run() {
                relaySendNow(peer, m);
            }
        }, "anzuo-relay");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 同步经桥发送一条文本消息。返回 true 表示「已交给桥」或「刚发过、还在等 ACK」。
     *
     * 为什么不每条都起线程：pumpOnce 的补发可能一次遇到几十条待发消息，一条一个
     * 线程就是几十个线程同时抢 socket（实测 8 条 pending 就起了 8 个）。批量补发
     * 时在同一个线程里依次调这个方法即可。
     *
     * 媒体帧（GETF/FIL）默认不过桥（D45），只有信令/文本走桥。
     * 注意「桥看不懂内容」的说法不成立——Chat.enc() 只是 canon+签名，正文是明文，
     * 桥能读到所有经它中转的消息原文，签名只保证不被篡改。
     */
    private boolean relaySendNow(String peer, Chat.Msg m) {
        if (peer == null || m == null || m.hasMedia()) return false;
        // SYSTEM（通话记录）与无签名消息一律不上线：对端必然验签失败，
        // 发出去等于给自己制造一个永不结束的重发循环。
        if (!Chat.transmittable(m)) return false;
        // 节流 + 退避：同一条消息的重发间隔逐次翻倍（20s→40s→…→10 分钟封顶）。
        //
        // 为什么不能固定 20 秒：只要对面有一条永远收不下的消息（验签不过、目标 ID
        // 不是我……），固定间隔就变成「永不停歇的重发」，两边各 30 条就是每 20 秒
        // 60 帧，一直烧桥、一直烧电，界面上还什么都看不出来。退避把这种死循环
        // 从「每分钟 3 轮」压到「每小时 6 轮」，留出排查时间又不至于彻底放弃。
        long now = System.currentTimeMillis();
        long wait;
        synchronized (relayJustSent) {
            Long last = relayJustSent.get(m.id);
            Integer n = relayTries.get(m.id);
            int attempt = n == null ? 0 : n;
            wait = last == null ? 0 : relayRetryDelay(attempt);
            if (last != null && now - last < wait) return true;   // 还在退避窗口里
            relayJustSent.put(m.id, now);
            relayTries.put(m.id, attempt + 1);
        }
        String to = Relay.toFrame(peer, "MSG\t" + Chat.enc(m));
        List<String> bridges;
        synchronized (relayPeers) {
            bridges = new ArrayList<String>(relayPeers);
        }
        for (String bridgeId : bridges) {
            if (bridgeId == null || bridgeId.isEmpty()) continue;
            if (bridgeId.equals(peer) || bridgeId.equals(myId)) continue;
            Net.Link bl = link(bridgeId);
            if (bl == null) continue;               // 桥已断开，跳过
            if (!bl.send(to)) continue;             // 写失败，换下一个桥
            Log.i("anzuo", "relaySend 经桥 " + shortId(bridgeId)
                    + " → " + shortId(peer) + " id=" + m.id
                    + " " + to.length() + "B 第" + relayTryCount(m.id) + "次");
            // 消息已交给桥，UI 上给个「已发出（经桥）」的过渡态。
            // ACK 仍会经桥回来，回来时 onRelayFrom 里 store.ack 升「已送达」。
            m.progress = -1;
            m.state = Chat.Msg.ST_SENT;
            m.sentAt = System.currentTimeMillis();
            fire(peer);
            return true;
        }
        // 没有任何可用桥：消息保持 ST_STORED，等直连或桥恢复。
        // 把节流记录撤掉——否则明明没发出去，却要白等 20 秒才能重试。
        synchronized (relayJustSent) {
            relayJustSent.remove(m.id);
            relayTries.remove(m.id);
        }
        Log.i("anzuo", "relaySend 无可用的桥，target=" + shortId(peer)
                + " 消息保持暂存");
        return false;
    }

    public Chat.Post post(String text, File mediaFile) {
        List<File> one = new ArrayList<File>();
        if (mediaFile != null) one.add(mediaFile);
        return post(text, one);
    }

    /**
     * 通话结束，往会话里留一条「通话记录」（SYSTEM 消息）。
     *
     * 为什么是 SYSTEM：这是本地发生的事实（我跟谁通过话、多久），不是发给对方
     * 的内容，不签名、不上线、不同步——对方那边也有一条他自己视角的记录。
     * 用 kind=TEXT 会造成「发出去却永远收不到 ACK」的假象，SYSTEM 没有这个包袱。
     * 时长存在 mdur（毫秒），正文写清楚，列表预览也能直接读出来。
     */
    public void recordCall(String who, int callKind, long began, long durMs, int outcome) {
        if (store == null || who == null || who.isEmpty()) return;
        // 只给「已经加为好友的人」记：陌生 ID 没有会话文件，写进去只会生出孤儿
        if (store.friend(who) == null) return;
        if (began <= 0) began = System.currentTimeMillis() - Math.max(0, durMs);
        // 正文里带开始时刻，理由见 Call.recordBody 的注释：连续通话时聊天框
        // 的分隔条不会每条都插，只靠它就会出现「只记了第一次开始时间」的错觉。
        // 没接通的也走这一条路径，只是把「时长」换成「未接通 / 未接来电 / 已拒绝」。
        String body = Call.recordBody(callKind, began, durMs, outcome);
        Chat.Msg m = Chat.make(myId, who, Chat.SYSTEM, body, "", 0,
                outcome == CallLog.OK ? durMs : 0, System.currentTimeMillis());
        m.out = false;        // SYSTEM 不占左右两栏，居中显示
        m.acked = true;
        m.state = Chat.Msg.ST_DELIVERED;
        store.append(who, m);
        fire(who);
    }

    /**
     * 发一条朋友圈，最多 9 张图（和微信一样）。
     *
     * 每张图照旧先进内容寻址的媒体库，帖子里只放哈希与体积——
     * 于是 9 张图和一个 9 行的清单没有区别，传输还是那条 GETF/FIL 通道。
     * 任何一张写不进媒体库就整条不发：发一条缺图的九宫格比不发更糟。
     */
    public Chat.Post post(String text, List<File> files) {
        if (!ready()) return null;
        List<String> hs = new ArrayList<String>();
        List<Long> ss = new ArrayList<Long>();
        if (files != null) {
            for (File f : files) {
                if (f == null) continue;
                if (hs.size() >= Chat.MAX_POST_IMAGES) break;
                String h = media.put(f);
                if (h.isEmpty()) return null;
                long size = media.size(h);
                if (size <= 0) return null;
                hs.add(h);
                ss.add(size);
            }
        }
        Chat.Post p = Chat.makePost(myId, myName, text, hs, ss, System.currentTimeMillis());
        p.sig = Crypto.sign(seed, Chat.canon(p));
        if (p.sig.isEmpty()) return null;
        store.addPost(p);
        String line = "MOM\t" + Chat.enc(p);
        List<Net.Link> all;
        synchronized (links) {
            all = new ArrayList<Net.Link>(links.values());
        }
        for (Net.Link l : all) l.send(line);
        fire("");
        return p;
    }

    // ================================================================ 收
    private void greet(Net.Link link) {
        // 先收下「对方看到的我的地址」——这是后面所有 ONLINE 的内容来源
        if (link.myAddr != null && !link.myAddr.isEmpty()) selfAddr = link.myAddr;
        link.send("HAVE\t" + store.maxTsFrom(link.peerId));
        link.send("MHAVE\t" + store.maxPostTs());
        // 换设备之后本机这段会话是空的：请对方把**两个方向**都发一遍（D68）。
        // 只靠 HAVE 只能要回「我发出去的」那一半，对方发的那一半永远缺。
        if (store.list(link.peerId).isEmpty()) link.send("ALL\t0");
        // 朋友圈同理：本机一条帖子都没有，说明要么新设备，要么刚清过
        if (store.maxPostTs() == 0) link.send("MALL\t0");
        // 「我这台手机上你叫什么」——他换了设备就是占位名，这句帮他把昵称找回来
        Chat.Friend fr = store.friend(link.peerId);
        if (fr != null && fr.name != null && !fr.name.isEmpty()) {
            link.send("YOU\t" + b64(fr.name));
        }
        // 头像：每次连上都报一次自己的版本（D71）。
        // 这是「我换头像时他离线」唯一能补课的地方——推送会丢，连接不会。
        // 对端比对版本号，只有比它手里新的才采纳；不新就只是一帧几十字节。
        String av = avatarFrame();
        if (av != null) link.send(av);
        // 反过来也帮他一把：他重装之后自己的头像找不回来（头像不在短语里）。
        // 我这儿存着他上次用的那一版，报给他，他自己决定要不要捡回去。
        if (myAvatar.isEmpty() && fr != null && fr.avatar != null && !fr.avatar.isEmpty()) {
            link.send("YAVA\t" + fr.avatar + "\t" + fr.avatarTs + "\t" + fr.avatarSize);
        }
        // 通讯录副本：问对方要他在链上见过的、比我新的目录事件（D69）。
        // 问 ts 而不是问「有没有」——答复是增量，重连一百次也只是一条空回复。
        link.send("DG\t" + store.dirTs());
        // 地址通告顺路发：这条连接本来就要建，广播的边际成本是零（D57）
        String of = onlineFrame();
        if (of != null) link.send(of);
        // 桥宣告：如果我是桥（入站可达），告诉对方「可以借我转发」（§17.14）
        refreshRelayState();
        sendRelayAnnounce(link);
        for (Chat.Msg m : store.pending(link.peerId)) {
            if (recentlyRelayed(m)) continue;   // 刚经桥发过，等它的 ACK，别再搬一遍
            if (!link.send("MSG\t" + Chat.enc(m))) break;
        }
        // 上次断在半路的图：这次连上就接着要。一次最多 6 个——
        // 一口气发几百个 GETF 会把对端的写队列撑满，反而谁都收不到。
        resumeMedia(link);
    }

    /** 把「帖子里有图、但本地还没有」的那些补上（只发请求，进度由 onChunk 推） */
    private void resumeMedia(Net.Link link) {
        if (media == null) return;
        int n = 0;
        for (Chat.Post p : store.posts()) {
            for (int i = 0; i < p.mediaCount(); i++) {
                if (n >= 6) return;
                String h = p.hashAt(i);
                if (h.isEmpty() || media.has(h) || noFile.contains(h)) continue;
                if (link.send("GETF\t" + h + "\t0")) n++;
            }
        }
    }

    /** 我的地址通告。不含在线时长，只含「此刻我在哪」（20.13.6） */
    private String onlineFrame() {
        if (seed == null || myId.isEmpty()) return null;
        String addr = selfAddr;
        if (addr == null || addr.isEmpty()) {
            // 同 WiFi 时 v4 一定通，v6 还要看对方防火墙——所以 v4 优先。
            // 只有拿不到 v4（纯移动数据）时才退回 v6。
            String v4 = Net.localIp();
            addr = (v4.startsWith("127.") && Net.globalV6() != null ? Net.globalV6() : v4)
                    + ":" + Wire.PORT;
        }
        long ts = System.currentTimeMillis();
        String sig = Crypto.sign(seed, Delivery.onlineCanon(myId, ts, addr));
        if (sig.isEmpty()) return null;
        // 第 5 字段：本机全部其它地址（逗号分隔），跨网时对方要靠这些重连（D72）。
        // 主地址照旧签在规范串里；备选地址是「尽力而为」——即使被人改了，
        // 拨号时也会核对 peerId，最多白拨一次，不会发错人。老版本读不到第 5 字段，忽略。
        StringBuilder alts = new StringBuilder();
        for (String ip : Net.localIps()) {
            if (ip == null || ip.isEmpty()) continue;
            String a = ip + ":" + Wire.PORT;
            if (a.equals(addr)) continue;
            if (alts.length() > 0) alts.append(',');
            alts.append(Wire.esc(a));
        }
        return "ONLINE\t" + ts + "\t" + Wire.esc(addr) + "\t" + sig
                + (alts.length() > 0 ? "\t" + alts.toString() : "");
    }

    /**
     * 上线通告：只发给「有待发消息」的好友，上限 ANNOUNCE_MAX 个（D57）。
     *
     * 为什么要发：换 IP 之后双方手里都是旧地址，各自的 8 秒扫描都在拨一个
     * 已经不属于对方的地址，永远失败且失败不带来任何新信息。必须有一方先开口。
     */
    public void announce() {
        if (!ready()) return;
        announceDht();      // 先把自己的地址写进去中心化地址簿
        int n = 0;
        for (Chat.Friend f : store.friends()) {
            if (n >= Delivery.ANNOUNCE_MAX) break;
            Net.Link l = link(f.id);
            if (l != null) {
                String of = onlineFrame();
                if (of != null) l.post(of);
                n++;
            } else if (!store.pending(f.id).isEmpty()) {
                dialAsync(f.id);            // 没连接就拨一次，连上后 greet 会带上通告
                n++;
            }
        }
    }

    private void readLoop(Net.Link link) {
        // 入站流量台账（D66）：只数「我读到的」，也就是他发给我的。
        // 连接对象自己会累加 down，这里只需要在每帧之后把增量搬进好友表——
        // 搬在 handle 之前，是因为 handle 里可能抛异常，但字节已经花了。
        long counted = link.down;
        while (!link.closed) {
            String line = link.read();
            if (line == null) break;
            long grew = link.down - counted;
            if (grew > 0 && store != null && !link.peerId.isEmpty()) {
                store.addRx(link.peerId, grew);
                counted = link.down;
            }
            try {
                // 二进制帧以 @ 开头：`@AUD 160` 或 `@VFR 12 640x360 5120`，
                // 行头之后紧跟定长裸字节。走这条路就不用 base64，省 25%。
                if (line.length() > 1 && line.charAt(0) == '@') {
                    handleBinary(link, line);
                } else if (!line.isEmpty()) {
                    handle(link, line);
                }
            } catch (Exception e) {
                // 单帧出错不拖垮整条连接
            }
        }
        // 最后一帧到断开之间的那一段（以及半开连接上永远读不到的最后几帧）也要记上
        if (store != null && !link.peerId.isEmpty()) {
            long tail = link.down - counted;
            if (tail > 0) store.addRx(link.peerId, tail);
            store.flushRx();          // 连接结束是天然的落盘点
        }
        Log.i("anzuo", "readLoop 结束 peer=" + (link.peerId.length() > 8 ? link.peerId.substring(0, 8) : link.peerId)
                + " closeReason=" + link.closeReason + " down=" + link.down + " up=" + link.up);
        link.close();
        unregister(link.peerId, link);
        // 只有「真正的主连接」断开才通知通话层收掉通话。碰撞淘汰关掉的是多余的那条
        // 空连接（up=0 down=0），主连接还在——若这里也调 onPeerGone，会把正在进行的
        // 视频/语音通话误判成「对方已断开」，通话中自动挂断。碰撞淘汰不该误伤通话。
        if (link.closeReason == null || !link.closeReason.startsWith("碰撞淘汰")) {
            Call.onPeerGone(link.peerId);
        }
    }

    /**
     * 二进制帧：行头（空格分隔）+ 定长裸负载。
     *
     *   @AUD 160                      → 160 字节 μ-law（20 ms 语音）
     *   @VFR 1234 640x360 5120        → 5120 字节 H.264 NAL
     *
     * 为什么值得单开一条通道：一帧 640x360 的 I 帧裸数据约 6.7 KB，走 base64
     * 变 8.9 KB，一路通话白烧 25% 的桥上/链路上行。这里发多少就是多少。
     *
     * 安全性没有变差：这两种帧本来就没有签名（逐帧签名来不及），走文本还是
     * 走二进制都一样，靠的是「连接对端是好友」这一道闸。
     */
    private void handleBinary(Net.Link link, String head) {
        String[] f = head.split(" ");
        if (f.length < 2) return;
        int n;
        try {
            n = Integer.parseInt(f[f.length - 1].trim());
        } catch (Exception e) {
            return;
        }
        // 上限 4 MB：足够 1080p 的关键帧，再大就是坏数据，不能让它撑爆内存
        if (n <= 0 || n > 4 * 1024 * 1024) return;
        byte[] body = link.readChunk(n);
        if (body == null) return;
        String cmd = f[0].length() > 1 ? f[0].substring(1) : "";
        if ("RTO".equals(cmd) && f.length >= 3) {
            // 我是桥：`@RTO <target> <n>` + n 字节原样，搬给 target（内容我一个字节都不看）
            onRelayToBin(link, Wire.unesc(f[1]), body);
        } else if ("RFR".equals(cmd) && f.length >= 3) {
            // 我是收方：桥把某人的一段裸字节搬来了
            onRelayFromBin(link, Wire.unesc(f[1]), body);
        } else if ("AUD".equals(cmd)) {
            Call.onAudioBin(body);
        } else if ("VFR".equals(cmd) && f.length >= 4) {
            long seq = parseLong(f[1], -1);
            int w = 0, h = 0;
            int x = f[2].indexOf('x');
            if (x > 0) {
                w = (int) parseLong(f[2].substring(0, x), 0);
                h = (int) parseLong(f[2].substring(x + 1), 0);
            }
            Call.onVideoBin(seq, w, h, body);
        }
    }

    // ================================================================ 二进制桥转发

    /**
     * 二进制桥转发（v0.72）。
     *
     * 文本版桥转发把整帧 base64 后塞进 RTO/RFR 的一个字段，6.7 KB 的视频帧线上
     * 占 8.9 KB——桥多搬 25%，而这段流量是每分钟十几 MB 的实时流。这里的做法是：
     *
     *   A → 桥： `@RTO <target> <n>\n` + n 字节（就是 A 本来要直连发给 B 的裸帧，
     *            形如 `@VFR 12 640x360 5120\n<5120B>`）
     *   桥 → B： `@RFR <from> <n>\n` + 同样那 n 字节（原样，不 base64、不解析）
     *
     * 桥仍然「瞎眼」：它只读行头里的长度，把 n 个字节原封搬走。协议上没有任何
     * 一处需要它理解内容，这也是「桥只是管道」这条设计的实际落地。
     *
     * 兼容性靠能力位 "r"：桥和目标都得带这个位才敢用二进制；否则退回文本 RTO。
     * 目标不认识时桥回 `RNAK BIN_UNSUP`，发送方把该桥拉黑在二进制名单外。
     */
    private boolean relaySendBinRaw(String peer, byte[] frame) {
        if (peer == null || frame == null || frame.length == 0) return false;
        List<String> bridges;
        synchronized (relayPeers) {
            bridges = new ArrayList<String>(relayPeers);
        }
        for (String bid : bridges) {
            if (bid == null || bid.isEmpty()) continue;
            if (bid.equals(peer) || bid.equals(myId)) continue;
            synchronized (relayBinNak) {
                if (relayBinNak.contains(bid)) continue;
            }
            Net.Link bl = link(bid);
            if (bl == null || !bl.binRelay) continue;
            if (bl.sendBin("@RTO " + Wire.esc(peer), frame)) return true;
        }
        // 一帧都没交出去：这条流只能退回 base64 文本（桥不支持二进制，或目标端
        // 不认识）。30 秒最多记一次——这是每帧都会走到的路径，不能每帧刷屏。
        long now = System.currentTimeMillis();
        if (now - lastBinFallbackAt > 30_000L) {
            lastBinFallbackAt = now;
            Log.i("anzuo", "二进制转发不可用 target=" + shortId(peer)
                    + "，该流改走 base64 文本（多耗 33%）");
        }
        return false;
    }

    /** 上一次记录「二进制转发不可用」的时刻，用来给日志去抖 */
    private long lastBinFallbackAt;

    /** 拼一段「行头 + \n + 裸负载」，组成一帧可直接直连发送/经桥搬走的字节 */
    private static byte[] frameBytes(String head, byte[] body) {
        byte[] h;
        try {
            h = (head + "\n").getBytes("UTF-8");
        } catch (Exception e) {
            return null;
        }
        byte[] out = new byte[h.length + body.length];
        System.arraycopy(h, 0, out, 0, h.length);
        System.arraycopy(body, 0, out, h.length, body.length);
        return out;
    }

    private static byte[] audioFrameBytes(byte[] ulaw) {
        return frameBytes("@AUD " + ulaw.length, ulaw);
    }

    private static byte[] videoFrameBytes(byte[] nal, long seq, int w, int h) {
        return frameBytes("@VFR " + seq + " " + w + "x" + h + " " + nal.length, nal);
    }

    /** 我当桥：把 A 托我搬的裸字节转给 target（我不解析里面是什么） */
    private void onRelayToBin(Net.Link link, String target, byte[] frame) {
        if (target == null || target.isEmpty() || frame == null || frame.length == 0) return;
        if (target.equals(myId) || target.equals(link.peerId)) return;
        Net.Link to = link(target);
        if (to == null) {
            link.send(Relay.nakFrame(target, "NO_PEER"));
            return;
        }
        // 目标不认识二进制转发帧：让发送方换回文本 RTO，别把一帧裸字节塞进它的读循环
        if (!to.binRelay) {
            link.send(Relay.nakFrame(target, "BIN_UNSUP"));
            return;
        }
        if (!to.sendBin("@RFR " + Wire.esc(link.peerId), frame)) {
            link.send(Relay.nakFrame(target, "NO_PEER"));
            return;
        }
        // 只记总量，不占每日额度：二进制通道承载的都是实时流（音频/视频）
        relayBytes += frame.length;
    }

    /** 我是收方：桥搬来的是 A 的裸帧，拆出行头再交给通话层 */
    private void onRelayFromBin(Net.Link link, String from, byte[] frame) {
        if (from == null || from.isEmpty() || frame == null || frame.length < 2) return;
        // 与文本 RTO 同一道闸：只认好友，桥自己伪造的帧在这里被挡下
        Chat.Friend fr = store.friend(from);
        if (fr == null || fr.pub == null || fr.pub.isEmpty()) return;
        dispatchInnerFrame(from, frame);
    }

    /**
     * 拆开「桥搬来的裸帧」：前半是行头（`@AUD 160` / `@VFR 12 640x360 5120`），
     * 后面全是负载。行头里的长度只用来校验，真正的长度以字节数为准——
     * 桥原样搬字节，行头与负载不可能被拆开，这里不必再信任它。
     */
    private void dispatchInnerFrame(String peerId, byte[] frame) {
        int nl = -1;
        int lim = Math.min(frame.length, 256);
        for (int i = 0; i < lim; i++) {
            if (frame[i] == '\n') {
                nl = i;
                break;
            }
        }
        if (nl <= 0) return;
        String head;
        try {
            head = new String(frame, 0, nl, "UTF-8");
        } catch (Exception e) {
            return;
        }
        int off = nl + 1;
        byte[] payload = new byte[frame.length - off];
        System.arraycopy(frame, off, payload, 0, payload.length);
        String[] f = head.split(" ");
        if (f.length < 2) return;
        String cmd = f[0].startsWith("@") ? f[0].substring(1) : f[0];
        if ("AUD".equals(cmd)) {
            if (payload.length > 0) Call.onAudioBin(payload);
        } else if ("VFR".equals(cmd) && f.length >= 4) {
            long seq = parseLong(f[1], -1);
            int w = 0, h = 0;
            int x = f[2].indexOf('x');
            if (x > 0) {
                w = (int) parseLong(f[2].substring(0, x), 0);
                h = (int) parseLong(f[2].substring(x + 1), 0);
            }
            if (payload.length > 0) Call.onVideoBin(seq, w, h, payload);
        }
    }

    private void handle(Net.Link link, String line) {
        int tab = line.indexOf('\t');
        String cmd = tab < 0 ? line : line.substring(0, tab);
        String rest = tab < 0 ? "" : line.substring(tab + 1);
        if (!"PING".equals(cmd) && !"PONG".equals(cmd)) {
            Log.i("anzuo", "recv " + (link.peerId.length() > 8 ? link.peerId.substring(0, 8) : link.peerId)
                    + " ← " + cmd + (rest.length() > 40 ? "(" + rest.substring(0, 40) + "...)" : "(" + rest + ")"));
        }

        if ("MSG".equals(cmd)) {
            Chat.Msg m = Chat.dec(rest);
            if (m != null) onMsg(link, m);
        } else if ("ACK".equals(cmd)) {
            store.ack(rest.trim());
            fire(link.peerId);
        } else if ("DG".equals(cmd)) {
            // 对方要目录事件：把我知道的、比他新的都给他（D69）。
            // 只传 kind=d——投票和评论走的是扫码入链那条路（Net.sync），
            // 不在长连接上重复搬，否则每次重连都要把整条链背一遍。
            long ts = parseLong(rest, 0);
            if (chainStore != null) {
                List<Wire.Ev> will = new ArrayList<Wire.Ev>();
                for (Wire.Ev e : chainStore.ledger()) {
                    if (e != null && Wire.KIND_DIR.equals(e.kind) && e.ts > ts) will.add(e);
                }
                // 先报条数，让对端攒够了一次性合并。逐条 merge 会把账本整个 JSON
                // 重写 n 遍，20 条目录事件就是 20 次全量落盘——这是纯粹的浪费。
                link.send("DGN\t" + will.size());
                for (Wire.Ev e : will) {
                    if (!link.send("DIR\t" + Wire.enc(e))) break;
                }
            }
        } else if ("DGN".equals(cmd)) {
            link.dirExpect = (int) parseLong(rest, 0);
            link.dirBuf.clear();
        } else if ("DIR".equals(cmd)) {
            Wire.Ev e = Wire.dec(rest);
            if (e != null && Wire.KIND_DIR.equals(e.kind) && chainStore != null) {
                link.dirBuf.add(e);
                if (link.dirBuf.size() >= link.dirExpect || link.dirExpect <= 0) {
                    chainStore.mergeLedger(new ArrayList<Wire.Ev>(link.dirBuf));
                    long top = 0;
                    for (Wire.Ev x : link.dirBuf) if (x.ts > top) top = x.ts;
                    link.dirBuf.clear();
                    link.dirExpect = 0;
                    // 比本地链上那份还旧的，解出来也不会被采纳，干脆不扫
                    if (top > store.dirTs()) tryApplyDir();
                }
            }
        } else if ("HAVE".equals(cmd)) {
            long ts = parseLong(rest, 0);
            for (Chat.Msg m : store.list(link.peerId)) {
                if (myId.equals(m.from) && m.ts > ts && Chat.transmittable(m)) {
                    if (!link.send("MSG\t" + Chat.enc(m))) break;
                }
            }
        } else if ("ALL".equals(cmd)) {
            // 整段会话（两个方向）都给对方。这是我换设备之后唯一能拿回聊天记录的路：
            // 消息本来就在两台手机上，对方那台也存着我发出去的那一半（D68）。
            // 顺序按时间正序发送，对方 append 时按 id 去重，重复收到不会写两条。
            // SYSTEM（通话记录）不上线：它没有签名，发过去必然被验签拒绝。
            long ts = parseLong(rest, 0);
            for (Chat.Msg m : store.list(link.peerId)) {
                if (m.ts > ts && Chat.transmittable(m)) {
                    if (!link.send("MSG\t" + Chat.enc(m))) break;
                }
            }
        } else if ("MHAVE".equals(cmd)) {
            long ts = parseLong(rest, 0);
            for (Chat.Post p : store.posts()) {
                if (myId.equals(p.author) && p.ts > ts) {
                    if (!link.send("MOM\t" + Chat.enc(p))) break;
                }
            }
        } else if ("MALL".equals(cmd)) {
            // 朋友圈同理：对方手里有我的帖子，也有他自己的（都是签过名的），
            // 一起发过来；第三方作者的帖子验不了签，这里不发。
            long ts = parseLong(rest, 0);
            for (Chat.Post p : store.posts()) {
                if (p.ts <= ts) continue;
                boolean mine = myId.equals(p.author);
                if (!mine && !link.peerId.equals(p.author)) continue;
                if (!link.send("MOM\t" + Chat.enc(p))) break;
            }
        } else if ("MOM".equals(cmd)) {
            Chat.Post p = Chat.decPost(rest);
            if (p == null) return;
            // 作者是他，或者是我自己（恢复时的回灌）。两种都验签，验不过就丢
            boolean mine = myId.equals(p.author);
            if (!mine && !link.peerId.equals(p.author)) return;
            if (!Chat.verify(p, mine ? myPub : link.peerPub)) return;
            // 未确认的人发的帖子也不收（否则陌生人能把内容塞进我的朋友圈）
            Chat.Friend po = store.friend(link.peerId);
            if (po == null || po.pub == null || po.pub.isEmpty()) return;
            if (store.addPost(p)) fire("");
            // 帖子里带图就必须当场要——**这里以前漏了这一步**，
            // 于是朋友圈的图永远停在「接收中 1%」：对方发了帖子和 hash，
            // 我却从来没回过 GETF，文件当然一块都没过来。
            // 帖子和图是两条独立的路：帖子走 MOM，像素走 FIL 分块，缺一不可。
            // 九宫格是 9 张图，一次最多要 3 张——同时开 9 个分块流会把
            // 这条连接的写队列塞满，反而每张都卡在 1%。
            if (media != null) {
                int asked = 0;
                for (int i = 0; i < p.mediaCount() && asked < 3; i++) {
                    String h = p.hashAt(i);
                    if (h.isEmpty() || media.has(h) || noFile.contains(h)) continue;
                    if (link.send("GETF\t" + h + "\t0")) asked++;
                }
            }
        } else if ("NICK".equals(cmd)) {
            // 对方改了昵称：只更新昵称，不动备注（备注是本地起的名字，D65）
            String nm;
            try {
                nm = new String(Base64.decode(rest.trim()), "UTF-8");
            } catch (Exception e) {
                nm = "";
            }
            if (!nm.trim().isEmpty()) {
                Chat.Friend f = store.friend(link.peerId);
                if (f != null && f.pub != null && !f.pub.isEmpty()) {
                    f.name = nm.trim();
                    store.upsert(f);
                    fire(link.peerId);
                } else {
                    // 陌生人报昵称：只更新请求卡片上的名字，绝不因此进好友表
                    Req rq = Req.get(link.peerId);
                    if (rq != null) {
                        rq.name = Chat.cleanNick(nm.trim());
                        Req.put(rq);
                        fire("");
                    }
                }
            }
        } else if (Relay.CMD_HELLO.equals(cmd) || Relay.CMD_HACK.equals(cmd)) {
            // 直连上收到的好友请求：同一条链路既可能是「我连他」也可能是「他连我」，
            // 答复就沿这条链路原样回去，不用再找桥。
            onHello(link, false, line);
        } else if ("YOU".equals(cmd)) {
            // 「在我这台手机上，你叫这个名字」——换设备之后把昵称还给他（D68）。
            // 只在自己还是占位名（用户xxxx）时采纳：否则任何人连上来都能改我的名字。
            String nm;
            try {
                nm = new String(Base64.decode(rest.trim()), "UTF-8");
            } catch (Exception e) {
                nm = "";
            }
            String v = Chat.cleanNick(nm);
            if (!v.isEmpty() && Chat.isPlaceholder(myName)) {
                myName = v;
                myNameQ = b64(v);
                pushIdentity();
                fire("");
            }
        } else if ("GETF".equals(cmd)) {
            serveFile(link, rest);
        } else if ("AVA".equals(cmd)) {
            onAvatar(link, rest);
        } else if ("YAVA".equals(cmd)) {
            adoptAvatar(link, rest);
        } else if ("FIL".equals(cmd)) {
            onChunk(link, rest);
        } else if ("NOF".equals(cmd)) {
            // 对端明确说「我没有这个文件」。记下来，界面就不该再假装在收——
            // 一直转「接收中」会让人以为等一会儿就有，实际上永远不会来。
            String h = rest.trim();
            if (!h.isEmpty() && h.length() < 200) noFile.add(h);
            fire("");
        } else if ("CALL".equals(cmd) || "CACCEPT".equals(cmd) || "CREJECT".equals(cmd)
                || "AUD".equals(cmd) || "AULD".equals(cmd) || "VFR".equals(cmd)) {
            onCallFrame(link.peerId, cmd, rest);
        } else if ("ONLINE".equals(cmd)) {
            onOnline(link, rest);
        } else if ("PING".equals(cmd)) {
            link.send("PONG");
        } else if (Relay.CMD_ANNOUNCE.equals(cmd)) {
            onRelayAnnounce(link, rest);
        } else if (Relay.CMD_TO.equals(cmd)) {
            onRelayTo(link, rest);
        } else if (Relay.CMD_FROM.equals(cmd)) {
            onRelayFrom(link, rest);
        } else if (Relay.CMD_NAK.equals(cmd)) {
            onRelayNak(link, rest);
        }
    }

    /**
     * 通话类帧的统一入口（CALL / CACCEPT / CREJECT / AUD / VFR）。
     *
     * 抽出来是为了让「直连收到」和「经桥收到」走同一套逻辑。区别只在来源是谁：
     * 直连时 peerId = link.peerId；经桥时 peerId = RFR 里的 from。
     *
     * 安全边界要如实说清楚：这五类帧**没有签名**（AUD/VFR 是 50 帧/秒的实时流，
     * 逐帧签名根本来不及）。所以经桥转发时只能靠两道闸：① 桥是我连着的节点，
     * ② from 必须是我的好友。桥若自己伪造，我分辨不出来——这是中继通话的固有
     * 代价，只在「信得过自己的桥」这个前提下成立。
     */
    private void onCallFrame(String peerId, String cmd, String rest) {
        if ("CALL".equals(cmd)) {
            String[] f = rest.split("\t", -1);
            if (f.length >= 2) Call.onIncoming(peerId, (int) parseLong(f[0], 1), f[1]);
        } else if ("CACCEPT".equals(cmd)) {
            Call.onAccept(rest.trim());
        } else if ("CREJECT".equals(cmd)) {
            String[] f = rest.split("\t", -1);
            Call.onReject(f.length > 1 ? f[0] : "declined");
        } else if ("AUD".equals(cmd)) {
            Call.onAudio(rest);              // 老格式：裸 PCM（v0.70 及以前），照旧
        } else if ("AULD".equals(cmd)) {
            Call.onAudioUlaw(rest);          // 新格式：μ-law（v0.71+ 的文本通道）
        } else if ("VFR".equals(cmd)) {
            Call.onVideo(rest);
        }
    }

    // ================================================================ 通话媒体队列

    /**
     * 音视频发送队列：音频一条线程、视频一条线程，互不阻塞。
     *
     * 以前是采集线程直接 write socket：视频帧 6.7 KB，音频帧 160 B，挤在同一条
     * 发送缓冲里按序写。一个视频帧写阻塞（或 TCP 重传），后面的音频帧就跟着等——
     * 听感上是「声音一顿一顿」，画面是「卡住再跳」。分成两条线程之后，视频卡住
     * 也只卡自己，音频照常走。
     *
     * 队列容量刻意做小（音频 16 帧 ≈ 320 ms，视频 4 帧）：实时流积压比丢帧更糟，
     * 满了就丢最旧的。
     */
    private final LinkedBlockingQueue<byte[]> callAudioQ = new LinkedBlockingQueue<byte[]>(16);
    private final LinkedBlockingQueue<Object[]> callVideoQ = new LinkedBlockingQueue<Object[]>(4);
    private volatile boolean callQRun = false;
    private Thread callAudioT, callVideoT;

    /** 通话开始：起两条发送线程。重复调用无副作用 */
    public void startCallQueues() {
        if (callQRun) return;
        callQRun = true;
        callAudioQ.clear();
        callVideoQ.clear();
        callAudioT = new Thread(new Runnable() {
            public void run() {
                loopAudio();
            }
        }, "anzuo-call-aud");
        callAudioT.setDaemon(true);
        callAudioT.start();
        callVideoT = new Thread(new Runnable() {
            public void run() {
                loopVideo();
            }
        }, "anzuo-call-vid");
        callVideoT.setDaemon(true);
        callVideoT.start();
    }

    /** 通话结束：停线程、清队列。没停的话挂着两条空转线程白耗电 */
    public void stopCallQueues() {
        callQRun = false;
        if (callAudioT != null) {
            callAudioT.interrupt();
            callAudioT = null;
        }
        if (callVideoT != null) {
            callVideoT.interrupt();
            callVideoT = null;
        }
        callAudioQ.clear();
        callVideoQ.clear();
    }

    /**
     * 音频入队（μ-law 字节）。由采集线程调用，不阻塞。
     *
     * 返回 false 的两种情形：队列没在跑（通话已结束），或者既没有直连也没有桥
     * （入队也发不出去）。调用方据此判断通话是否该收掉——这样「断线判死」的
     * 逻辑还在采集线程手里，不用跨线程回调。
     */
    public boolean queueCallAudio(byte[] ulaw) {
        if (ulaw == null || ulaw.length == 0 || !callQRun) return false;
        String p = Call.peer;
        if (p == null || p.isEmpty()) return false;
        if (link(p) == null && !hasBridge()) return false;
        if (!callAudioQ.offer(ulaw)) {
            callAudioQ.poll();
            callAudioQ.offer(ulaw);
        }
        return true;
    }

    /** 是否有任何一条活着的桥可用 */
    private boolean hasBridge() {
        synchronized (relayPeers) {
            for (String bid : relayPeers) {
                if (bid != null && !bid.isEmpty() && link(bid) != null) return true;
            }
        }
        return false;
    }

    /** 视频入队（H.264 NAL）。队列满直接丢这一帧——画面顿一下，比积压几秒强 */
    public void queueCallVideo(byte[] nal, long seq, int w, int h) {
        if (nal == null || nal.length == 0 || !callQRun) return;
        if (!callVideoQ.offer(new Object[]{nal, seq, w, h})) {
            callVideoQ.poll();
            callVideoQ.offer(new Object[]{nal, seq, w, h});
        }
    }

    private void loopAudio() {
        while (callQRun) {
            byte[] b;
            try {
                b = callAudioQ.poll(200, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                return;
            }
            if (b == null) continue;
            String p = Call.peer;
            if (p == null || p.isEmpty()) continue;
            try {
                sendAudioNow(p, b);
            } catch (Exception e) {
                // 单帧发送失败不致命，下一帧继续
            }
        }
    }

    private void loopVideo() {
        while (callQRun) {
            Object[] v;
            try {
                v = callVideoQ.poll(200, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                return;
            }
            if (v == null) continue;
            String p = Call.peer;
            if (p == null || p.isEmpty()) continue;
            try {
                sendVideoNow(p, (byte[]) v[0], (Long) v[1], (Integer) v[2], (Integer) v[3]);
            } catch (Exception e) {
            }
        }
    }

    /**
     * 发一帧音频：直连且对端支持二进制 → 裸字节；否则退回 base64 文本。
     *
     * 老版本对端（link.bin=false）拿到的还是 `AUD\t<base64>`，行为与之前一致，
     * 不会因为它看不懂二进制帧而整条连接错位。
     */
    private void sendAudioNow(String peer, byte[] ulaw) {
        Net.Link l = link(peer);
        if (l != null) {
            if (l.bin) l.sendBin("@AUD", ulaw);
            // 文本通道用 AULD 而不是 AUD：AUD 的语义是「裸 PCM」，
            // 老版本收到 μ-law 会当 PCM 播成电流噪声（v0.71 的真 bug）。
            else l.send("AULD\t" + Base64.encode(ulaw));
            return;
        }
        // 没直连：先试二进制转发（省 25%），桥不接受再退回 base64 文本
        if (relaySendBinRaw(peer, audioFrameBytes(ulaw))) return;
        relaySendRaw(peer, "AULD\t" + Base64.encode(ulaw));
    }

    private void sendVideoNow(String peer, byte[] nal, long seq, int w, int h) {
        Net.Link l = link(peer);
        if (l != null) {
            if (l.bin) l.sendBin("@VFR " + seq + " " + w + "x" + h, nal);
            else l.send("VFR\t" + seq + "\t" + w + "x" + h + "\t" + Base64.encode(nal));
            return;
        }
        if (relaySendBinRaw(peer, videoFrameBytes(nal, seq, w, h))) return;
        relaySendRaw(peer, "VFR\t" + seq + "\t" + w + "x" + h + "\t" + Base64.encode(nal));
    }

    /**
     * 把一条帧发给某个 peer：直连优先，连不上就经桥。
     *
     * 给 Call 这类「只认 peer、不关心怎么到」的模块用。以前它们自己
     * comm.link(who) 拿连接，直连不通时返回 null，语音/视频帧就整帧丢掉——
     * 于是真机↔模拟器这种 NAT 死角永远打不了电话。
     *
     * 返回是否交出去了（不等于对方收到）。
     */
    public boolean sendTo(String peer, String frame) {
        if (peer == null || frame == null || frame.isEmpty()) return false;
        Net.Link l = link(peer);
        if (l != null) return l.send(frame);
        return relaySendRaw(peer, frame);
    }

    /**
     * 把一条裸帧经桥转发给 peer。同步执行（在调用者线程里写 socket），
     * 因为 Call 的音频采集线程本来就是同步发的，改成异步会打乱节奏。
     */
    private boolean relaySendRaw(String peer, String frame) {
        List<String> bridges;
        synchronized (relayPeers) {
            bridges = new ArrayList<String>(relayPeers);
        }
        String to = Relay.toFrame(peer, frame);
        for (String bid : bridges) {
            if (bid == null || bid.isEmpty()) continue;
            if (bid.equals(peer) || bid.equals(myId)) continue;
            Net.Link bl = link(bid);
            if (bl == null) continue;
            if (bl.send(to)) return true;
        }
        return false;
    }

    /**
     * 收到地址通告。三条拒绝条件缺一不可，否则「冒充好友改地址」就能把消息劫走。
     */
    private void onOnline(Net.Link link, String rest) {
        String[] f = rest.split("\t", -1);
        if (f.length < 3) return;
        long ts = parseLong(f[0], 0);
        String addr = Wire.unesc(f[1]);
        String sig = f[2];
        if (addr.isEmpty()) return;
        if (!Delivery.fresh(ts, System.currentTimeMillis())) return;      // 重放
        // ONLINE 帧是对方用他自己的真实 ID 签的。link.peerId 可能被归一成了老 ID，
        // 用它拼 canon 会验不过；改用「公钥推出的 ID」——那才是他签名时的身份。
        String signerId = Crypto.idFromPub(link.peerPub);
        if (signerId.isEmpty()) return;
        if (!Crypto.verify(link.peerPub, Delivery.onlineCanon(signerId, ts, addr), sig)) return;

        Chat.Friend fr = store.friend(link.peerId);
        boolean confirmed = fr != null && fr.pub != null && !fr.pub.isEmpty();
        if (confirmed) {
            if (link.peerName != null && !link.peerName.isEmpty()) fr.name = link.peerName;
            if (fr.pub == null || fr.pub.isEmpty()) fr.pub = link.peerPub;
            fr.addr = addr;
            fr.lastSeen = System.currentTimeMillis();
            store.upsert(fr);
        } else {
            // 报到 ≠ 好友。以前这里无条件 upsert：谁连上来谁就自动进通讯录，
            // 「对方点同意」那一步等于不存在。现在只把地址/公钥记进请求表——
            // 那正是将来回连他、把「同意」送回去的唯一线索。
            Req rr = Req.get(link.peerId);
            if (rr != null) {
                if (rr.pub == null || rr.pub.isEmpty()) rr.pub = link.peerPub;
                if (rr.name == null || rr.name.isEmpty() || Chat.isPlaceholder(rr.name)) {
                    if (link.peerName != null && !link.peerName.isEmpty()) rr.name = link.peerName;
                }
                if (rr.addrs == null) rr.addrs = "";
                if (rr.addrs.length() == 0) rr.addrs = addr;
                else if (!("," + rr.addrs + ",").contains("," + addr + ",")) {
                    rr.addrs += "," + addr;
                }
                Req.put(rr);
            }
        }
        // 对方新报的地址也进候选列表：他换网络之后报的新地址，是跨网重连的命根子（D72）
        java.util.List<String> one = new java.util.ArrayList<String>();
        one.add(addr);
        // 第 5 字段（若有）是对方的其它地址，一并收下
        if (f.length >= 5) {
            for (String a : Wire.unesc(f[4]).split(",", -1)) {
                if (!a.trim().isEmpty()) one.add(a.trim());
            }
        }
        store.mergeAddrs(link.peerId, one);

        // 对方主动报到了，把攒着的立刻推过去，不用等下一个 8 秒
        for (Chat.Msg m : store.pending(link.peerId)) {
            if (recentlyRelayed(m)) continue;   // 刚经桥发过，等它的 ACK，别再搬一遍
            if (!link.send("MSG\t" + Chat.enc(m))) break;
        }
        // 他人在线了：之前「桥够不到他」的记录作废，界面文案立刻恢复正常
        clearOffline(link.peerId);
        fire(link.peerId);
    }

    // ================================================================ 桥转发（§17.14）

    /**
     * 收到桥宣告（RRY）：对端告诉我「我入站可达、愿意当桥」。
     *
     * 验签：桥用他自己的私钥签了 announceCanon(relayId, ts)，我拿他的公钥验。
     * 验过之后记下「这个 peer 是桥」，将来我够不到别人时，优先从这些桥里选。
     */
    private void onRelayAnnounce(Net.Link link, String rest) {
        Relay.Frame f = Relay.parse(Relay.CMD_ANNOUNCE + "\t" + rest);
        if (f == null) return;
        // 桥宣告的 relayId 必须是「这条连接的公钥推出来的 ID」——桥签名时用的就是这个身份。
        // 不能用 link.peerId 比对：那可能被归一成了别名的老 ID（onOnline 里踩过同一个坑），
        // 一比对失败就把真桥当成骗子拒掉，中转直接哑火。
        String signerId = Crypto.idFromPub(link.peerPub);
        if (signerId.isEmpty()) return;
        if (!f.relayId.equals(signerId)) return;
        // 防重放：时间戳必须新鲜
        if (!Delivery.fresh(f.ts, System.currentTimeMillis())) return;
        // 验签：桥用公钥证明「我是这个 ID，且我愿意当桥」
        if (!Crypto.verify(link.peerPub, Relay.announceCanon(f.relayId, f.ts), f.sig)) return;
        // 记录：这个 peer 是可用的桥。
        // 集合里存 link.peerId（links 表的 key），relaySend 才能用 link() 找回这条连接；
        // 上面的验签用的是公钥推出的 signerId，两者在上述归一化场景下可能不同，各司其职。
        markRelay(link.peerId);
        Log.i("anzuo", "onRelayAnnounce 桥=" + shortId(link.peerId));
        // 桥刚连上：立刻把攒着的消息试一遍，不用等下一个 8 秒的 relayResendPending。
        // 桥够不到某个人会回 RNAK，消息留在暂存，下一轮再试，不会丢。
        relayResendPending(System.currentTimeMillis());
    }

    /**
     * 收到转发请求（RTO）：有人（link.peerId）要我把它的一条帧转给 target。
     *
     * 我是桥。收到后：
     *   1. 查我有没有连着 target——没有就回 RNAK（NO_PEER）。
     *   2. 检查额度/媒体开关——媒体帧且我没开媒体转发，回 RNAK（NO_MEDIA）。
     *   3. 把 payload 原样转给 target，并给转发方记转发流量。
     */
    private void onRelayTo(Net.Link link, String rest) {
        Relay.Frame f = Relay.parse(Relay.CMD_TO + "\t" + rest);
        if (f == null || f.target.isEmpty() || f.payload.isEmpty()) return;
        // 我这个"桥"此刻并不算入站可达（比如刚启动还没探测完，或者网络变了）。
        // RNAK 必须带上 target，否则发送方 onRelayNak 收不到目标，没法知道是哪条
        // 消息失败、该退回哪个人的暂存。
        if (!relayReady) { link.send(Relay.nakFrame(f.target, "NOT_RELAY")); return; }
        // 防环路：target 不能是我自己，也不能是转发来的这条连接的对方（自己转给自己）
        if (f.target.equals(myId) || f.target.equals(link.peerId)) return;
        // 通话帧（CALL/AUD/VFR…）不计入每日额度：语音视频是连续流，视频几分钟就能
        // 吃掉 50MB/天的上限，一超就整通电话哑掉。这类帧只在「自愿当桥」的节点上
        // 转发，且桥本身有上行带宽这个天然上限。
        boolean isCall = isCallFrame(f.payload);
        // 额度检查（信令 ≤50MB/天，D48）——只对普通信令和文件生效
        if (!isCall && relayDailyUsed >= Wire.DAILY_CAP) {
            link.send(Relay.nakFrame(f.target, "QUOTA"));
            return;
        }
        // 媒体转发是自愿的：payload 是媒体帧（GETF/FIL）且我没开媒体转发 → 拒绝
        if (isMediaFrame(f.payload) && !mediaRelayOn) {
            link.send(Relay.nakFrame(f.target, "NO_MEDIA"));
            return;
        }
        Net.Link to = link(f.target);
        if (to == null) {
            link.send(Relay.nakFrame(f.target, "NO_PEER"));
            return;
        }
        // 转发：给 B 发 RFR（from = A 的 ID，payload = A 的原始帧）
        //
        // 第 3 段带上 A 的公钥（v0.98）。B 那边可能只有 A 的 ID、没有公钥
        // （扫码加的，从没直连成功过），没有公钥就验不了签、ACK 也回不去。
        // 桥握手时已经验过 idFromPub(peerPub)==peerId，带上它不新增信任假设。
        boolean ok = to.send(Relay.fromFrame(link.peerId, f.payload, link.peerPub));
        if (!ok) {
            link.send(Relay.nakFrame(f.target, "NO_PEER"));
            return;
        }
        // 转发流量计量（§17.14）：只算「替别人转」的字节，不含自己的收发。
        // 通话帧只记总量（诊断用），不占每日额度。
        long n = f.payload.length();
        relayBytes += n;
        if (!isCall) relayDailyUsed += n;
    }

    /** 这条 payload 是不是通话帧（实时流，不计量额度） */
    private static boolean isCallFrame(String payload) {
        if (payload == null) return false;
        int tab = payload.indexOf('\t');
        String cmd = tab < 0 ? payload : payload.substring(0, tab);
        return "CALL".equals(cmd) || "CACCEPT".equals(cmd) || "CREJECT".equals(cmd)
                || "AUD".equals(cmd) || "AULD".equals(cmd) || "VFR".equals(cmd);
    }

    /**
     * 收到转发数据（RFR）：桥告诉我「这是 from 通过桥转给我的一条帧」。
     *
     * 我不是桥，我是接收方 B。收到的 payload 是 A 发往我的原始帧。
     * 重要：**桥能读到这条 payload 的明文**（Chat.enc 只有签名没有加密），
     * 所以中继在隐私上等价于「把内容给桥看一遍」。签名只保证桥不能篡改后冒充 A。
     * 我在这里照常按 A 的公钥验签，验不过就丢。
     *
     * 简化处理：把 payload 重新交给 handle 处理，但「连接上下文」要换成 from。
     * 因为 handle 内部很多逻辑依赖 link.peerId（比如 MSG 验签用 link.peerPub）。
     * 桥转发的场景下，link.peerPub 是桥的公钥，不是 A 的公钥——所以不能直接
     * 复用 handle。这里只处理「能按 from 独立验签」的帧类型（MSG/ACK）。
     */
    private void onRelayFrom(Net.Link link, String rest) {
        Relay.Frame f = Relay.parse(Relay.CMD_FROM + "\t" + rest);
        if (f == null || f.from.isEmpty() || f.payload.isEmpty()) return;
        // 把 payload 拆成 cmd + rest
        int tab = f.payload.indexOf('\t');
        String cmd = tab < 0 ? f.payload : f.payload.substring(0, tab);
        String prest = tab < 0 ? "" : f.payload.substring(tab + 1);
        // 好友请求必须**先**处理：它的全部意义就是「我还没有对方的公钥」，
        // 而下面那句「from 不是好友就丢」正好会把它挡在门外。
        if (Relay.CMD_HELLO.equals(cmd) || Relay.CMD_HACK.equals(cmd)) {
            onHello(link, true, f.payload);
            return;
        }
        // 拒绝：桥转发来的「from 不是我的好友」——只有好友的消息才收（D52）
        Chat.Friend fr = store.friend(f.from);
        if (fr == null) {
            // 静默丢弃是上一版的错：它让「ACK 明明到了却被吃掉」变成一桩无头案。
            // 现在至少留一行 —— 排查「对方收到了、我这边一直发送中」时全靠它。
            Log.i("anzuo", "relay 丢弃：from 不是好友 from=" + shortId(f.from)
                    + " cmd=" + cmd + " payload长度=" + f.payload.length());
            return;
        }
        if (fr.pub == null || fr.pub.isEmpty()) {
            // 好友是「扫码只落了 ID」的那种：公钥要等第一次直连握手才补上。
            // 真机在移动网、模拟器在 NAT 后，两边永远直连不上，那一栏就一直是空的。
            //
            // 以前的写法是这里直接 return，于是对方的 ACK 被吃掉——他那边消息
            // 永远停在「发送中」，20 秒后重发一轮，一直循环。而界面上还写着
            // 「经桥可达」，看上去一切正常。这就是本轮的现场。
            //
            // 桥在 RFR 第 3 段捎来了他握手用的公钥。公钥自证身份：
            // idFromPub(pub) == from 就证明这把公钥属于这个 ID，可以放心补表。
            String pub = f.fromPub == null ? "" : f.fromPub.trim();
            String owner = pub.isEmpty() ? "" : Crypto.idFromPub(pub);
            if (!pub.isEmpty() && f.from.equals(owner)) {
                fr.pub = pub;
                store.upsert(fr);
                Log.i("anzuo", "relay 补公钥 from=" + shortId(f.from) + " 来源=RFR第3段");
            } else {
                Log.i("anzuo", "relay 丢弃：缺公钥 from=" + shortId(f.from)
                        + " 桥带=" + (pub.isEmpty() ? "无" : "不配对(" + shortId(owner) + ")")
                        + " cmd=" + cmd);
                return;
            }
        }
        if ("MSG".equals(cmd)) {
            Chat.Msg m = Chat.dec(prest);
            // 下面每一条 return 都会让发送方永远收不到 ACK，于是每 20 秒重发一次。
            // 所以拒绝必须留痕：没有日志的静默丢弃等于「消息永远卡在重发循环里」，
            // 而界面上只会显示一条永远不动的「已发出」。
            if (m == null) {
                Log.i("anzuo", "relay MSG 解析失败 from=" + shortId(f.from)
                        + " 字段数=" + prest.split("\t", -1).length + " len=" + prest.length());
                return;
            }
            if (!f.from.equals(m.from)) {               // 来源必须自洽
                Log.i("anzuo", "relay MSG 来源不符 帧from=" + shortId(f.from)
                        + " 消息from=" + shortId(m.from));
                return;
            }
            // 必须是发给我的。除了 myId，还接受「别名链能追到我」的旧 ID：
            // 账号 ID 是公钥的派生值，历史版本漂过；对方那条消息是照着我当时的 ID
            // 发的，若这里不认，它会永远重发、永远收不到 ACK。签名照旧要验，安全不变。
            String toId = m.to == null ? "" : m.to.trim();
            boolean toMe = myId.equals(toId) || myId.equals(store.resolve(toId));
            if (!toMe) {
                Log.i("anzuo", "relay MSG 不是发给我 消息to=" + shortId(toId)
                        + " 我=" + shortId(myId) + " id=" + m.id);
                return;
            }
            // 用「真正发送者 A 的公钥」验签，而不是桥的公钥
            if (!Chat.verify(m, fr.pub)) {
                // 验不过的原因只有三种，日志要能区分：
                //   ① 公钥与该 ID 不配对（本地好友记录里的公钥是旧的/错的）
                //   ② canon 与签名时不一致（老版本协议格式不同）
                //   ③ 签名本身坏了
                String pubOwner = Crypto.idFromPub(fr.pub);
                Log.i("anzuo", "relay MSG 验签失败 from=" + shortId(f.from)
                        + " id=" + m.id + " ts=" + m.ts
                        + " 公钥归属=" + shortId(pubOwner)
                        + (pubOwner.equals(f.from) ? "(配对)" : "(不配对!)")
                        + " sig长度=" + (m.sig == null ? 0 : m.sig.length())
                        + " 正文长度=" + (m.body == null ? 0 : m.body.length()));
                return;
            }
            store.append(f.from, m);
            noteRelayOk(f.from);                        // 这条桥路对他确实通
            // 回 ACK 也要走桥转发回去（A 需要这个确认）
            Net.Link to = link;  // 桥的这条连接
            to.send(Relay.toFrame(f.from, "ACK\t" + m.id));
            if (m.hasMedia() && media != null && !media.has(m.mh)) {
                // 媒体直连优先：先试直连，直连失败才走桥（D45 默认不过中继）
                dialAsync(f.from);
            }
            fire(f.from);
        } else if ("ACK".equals(cmd)) {
            String ackId = prest.trim();
            boolean fresh = !store.isAcked(ackId);
            store.ack(ackId);
            noteRelayOk(f.from);                        // 他收到了，路是通的
            if (fresh) Log.i("anzuo", "relay ACK 收下 id=" + ackId + " from=" + shortId(f.from));
            fire(f.from);
        } else if ("CALL".equals(cmd) || "CACCEPT".equals(cmd) || "CREJECT".equals(cmd)
                || "AUD".equals(cmd) || "AULD".equals(cmd) || "VFR".equals(cmd)) {
            // 通话帧经桥抵达：交给同一套处理，来源换成真正的主叫方。
            // 这些帧没有签名，能走到这里已经过了「from 是好友」这道闸（上面 fr 检查）。
            // AUD/VFR 是每秒几十帧的实时流，别每帧都去刷凭据（锁竞争白白拖慢音频）；
            // 只在低频信令上记一笔，效果一样。
            if (!"AUD".equals(cmd) && !"AULD".equals(cmd) && !"VFR".equals(cmd)) noteRelayOk(f.from);
            onCallFrame(f.from, cmd, prest);
        }
    }

    /** 记一笔「与这个 peer 经桥通信成功」，顺便清掉超过十分钟的旧记录 */
    private void noteRelayOk(String peer) {
        if (peer == null || peer.isEmpty()) return;
        long now = System.currentTimeMillis();
        // 他刚经桥回了一帧（ACK/来电/信令），这就是「他此刻在线」的最新证据，
        // 必须把之前 RNAK 写下的「够不到」标记清掉。不清的话界面会一直挂着
        // 「对方不在线 · 消息会暂存」，而旁边气泡明明写着「已送达」——两句话互相打脸。
        synchronized (offlineAt) {
            offlineAt.remove(peer);
        }
        synchronized (relayOkAt) {
            relayOkAt.put(peer, now);
            java.util.Iterator<Map.Entry<String, Long>> it = relayOkAt.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Long> e = it.next();
                if (now - e.getValue() > 10 * 60_000L) it.remove();
            }
        }
    }

    /** 收到转发失败（RNAK）：桥告诉我「这条路不通」，换桥或降级。 */
    private void onRelayNak(Net.Link link, String rest) {
        Relay.Frame f = Relay.parse(Relay.CMD_NAK + "\t" + rest);
        if (f == null) return;
        // 桥说「目标不认识二进制转发帧」：把这台桥记下来，之后对它的实时流一律走
        // base64 文本 RTO。否则每帧都要先白扔一帧、再补一帧文本，浪费一倍。
        // 这种情况与「消息有没有送到」无关，不能拿它去动消息状态。
        if ("BIN_UNSUP".equals(f.reason) && link != null && link.peerId != null) {
            synchronized (relayBinNak) {
                relayBinNak.add(link.peerId);
            }
            return;
        }
        Log.i("anzuo", "onRelayNak target=" + shortId(f.target) + " reason=" + f.reason);
        if (f.target == null || f.target.isEmpty()) return;

        // 桥当场否认「这个目标我这儿没有」——这就是「没送到」的直接证据。
        //
        // 以前这里只打日志：消息在 relaySendNow 里刚写进 socket 就被标成「已发出」，
        // 桥回的 NO_PEER 被忽略，于是界面上挂着一条理直气壮的「已发出」，对方却一无所知；
        // 直到 10 秒 ACK 超时由 sweepLinks 降级，看起来就是「一会儿已发出、一会儿已暂存」。
        // 现在立刻退回暂存，并允许重试。
        boolean rejected = "NO_PEER".equals(f.reason) || "NO_MEDIA".equals(f.reason)
                || "QUOTA".equals(f.reason) || "CAP".equals(f.reason);
        if (!rejected) return;

        boolean changed = false;
        List<Chat.Msg> mine = store.list(f.target);
        for (Chat.Msg m : mine) {
            if (!m.out || m.acked) continue;
            if (m.state == Chat.Msg.ST_SENT) {
                m.state = Chat.Msg.ST_STORED;
                changed = true;
            }
        }
        if (changed) {
            // 「对方不在桥这边」不是我的错，别把重发退避次数记在我头上——
            // 否则他只是暂时离线，等他上来时我已经被退避到十分钟一轮了。
            synchronized (relayJustSent) {
                for (Chat.Msg m : mine) {
                    Integer n = relayTries.get(m.id);
                    if (n != null && n > 0) relayTries.put(m.id, 0);
                }
            }
            // 记一笔「这个人此刻够不到」，界面可以直说「对方不在线」而不是含糊的「未送达」
            offlineAt.put(f.target, System.currentTimeMillis());
            fire(f.target);
        }
    }

    /**
     * 最近一次被桥明确告知「够不到」的 peer → 时刻。
     *
     * 十分钟内有效：这是对方上线的反向证据，比「猜」准。对方真的连上来（onOnline /
     * 握手完成）时立刻清掉。
     */
    private final Map<String, Long> offlineAt = new HashMap<String, Long>();

    /** 这个人此刻是不是「刚被桥确认够不到」。界面据此显示「对方不在线」 */
    public boolean peerOffline(String peerId) {
        if (peerId == null) return false;
        synchronized (offlineAt) {
            Long t = offlineAt.get(peerId);
            return t != null && System.currentTimeMillis() - t < 10 * 60_000L;
        }
    }

    /** 对方上线了：撤销「够不到」的记录，界面马上恢复成正常文案 */
    private void clearOffline(String peerId) {
        if (peerId == null) return;
        boolean had;
        synchronized (offlineAt) {
            had = offlineAt.remove(peerId) != null;
        }
        if (had) fire(peerId);
    }

    /** 判断一条帧是不是「媒体帧」（需要媒体转发开关的那类） */
    private static boolean isMediaFrame(String payload) {
        if (payload == null) return false;
        int tab = payload.indexOf('\t');
        String cmd = tab < 0 ? payload : payload.substring(0, tab);
        return "GETF".equals(cmd) || "FIL".equals(cmd) || "NOF".equals(cmd);
    }

    /** 记录「这个 peer 是可用桥」。将来够不到别人时从这些桥里选 */
    private void markRelay(String peerId) {
        // 桥的状态是「连接在不在」的自然推论：桥连着我时才是桥，断开就不是。
        // 所以这里不持久化桥 ID——桥是普通用户，没有特殊身份。只要在内存里
        // 记一个「当前在线且宣告过桥」的集合，桥断开后 link() 返回 null 自然失效。
        synchronized (relayPeers) {
            relayPeers.add(peerId);
        }
    }

    /** 当前在线、且宣告过自己是桥的 peer 集合（供选路用） */
    private final Set<String> relayPeers = new HashSet<String>();

    /**
     * 回过 {@code RNAK BIN_UNSUP} 的桥：它搬得了我的帧，但目标那一端不认识
     * 二进制转发帧（对方还是 v0.71 或更老）。
     *
     * 记下来就不再对这台桥试二进制 RTO——每帧都试一次等于每帧都白扔一帧，
     * 还会让桥多做一次查表。条目在桥重新连上时清掉（见 register）。
     */
    private final Set<String> relayBinNak = new HashSet<String>();

    /**
     * 每个 peer 最近一次「确认经桥走得通」的时刻。
     *
     * 为什么要有：relayAvailable() 只说明「我连着某台桥」，完全不代表那台桥也连着
     * 我正在聊的这个人——桥够不到时会回 RNAK，消息退回暂存。界面若只凭
     * relayAvailable() 就说「经桥可达」，等于在骗用户。
     *
     * 唯一可靠的证据是「我真的收到了对方经桥发来的东西」（MSG 或 ACK）。
     * 收到一次就记一笔，十分钟内算「这条桥路此刻是通的」。
     */
    private final Map<String, Long> relayOkAt = new HashMap<String, Long>();

    /**
     * 消息 id → 上次经桥发出的时刻。用来避免「经桥发一次、直连握手成功后又重发一次」
     * 的双份流量（接收方按 id 去重不会重复显示，但白白搬了两遍字节）。
     */
    private final Map<String, Long> relayJustSent = new HashMap<String, Long>();

    /** 一条消息经桥发出后多久内不再重发（等 ACK 的窗口） */
    private static final long RELAY_RETRY_MS = 20_000L;

    /** 同一条消息已经经桥试过几次。用来做重发退避与日志排查 */
    private final Map<String, Integer> relayTries = new HashMap<String, Integer>();

    /** 第 n 次重发前要等多久：20s、40s、80s…… 封顶 10 分钟 */
    private static long relayRetryDelay(int attempt) {
        if (attempt <= 1) return RELAY_RETRY_MS;
        int shift = Math.min(attempt - 1, 5);          // 最多翻 5 次：20s→640s 后被封顶截断
        long d = RELAY_RETRY_MS << shift;
        return Math.min(d, 600_000L);
    }

    private int relayTryCount(String id) {
        synchronized (relayJustSent) {
            Integer n = relayTries.get(id);
            return n == null ? 0 : n;
        }
    }

    /**
     * 我是不是该主动宣告「我是桥」。条件是：有公网地址 + 入站可达（REACHABLE）。
     * 信令转发强制，所以只要入站可达就宣告，不需要用户开开关。
     */
    private void refreshRelayState() {
        int st = inboundProbe();
        boolean reachable = st >= NatProbe.REACHABLE;
        if (reachable != relayReady) {
            relayReady = reachable;
            Log.i("anzuo", "refreshRelayState relayReady=" + relayReady + " inbound=" + st);
        }
        // 状态变化后，广播一次桥宣告给所有已连接的对端
        if (relayReady) {
            for (Net.Link l : snapshotLinks()) {
                if (l != null && !l.closed) sendRelayAnnounce(l);
            }
        }
    }

    /** 给某条连接发桥宣告帧 */
    private void sendRelayAnnounce(Net.Link l) {
        if (!relayReady || seed == null || myId.isEmpty()) return;
        long ts = System.currentTimeMillis();
        String sig = Crypto.sign(seed, Relay.announceCanon(myId, ts));
        if (sig.isEmpty()) return;
        l.send(Relay.announceFrame(myId, ts, sig));
    }

    /** links 的快照（避免在遍历中加锁） */
    private List<Net.Link> snapshotLinks() {
        synchronized (links) {
            return new ArrayList<Net.Link>(links.values());
        }
    }

    private static String shortId(String id) {
        return id == null || id.length() <= 8 ? id : id.substring(0, 8);
    }

    private void onMsg(Net.Link link, Chat.Msg m) {
        if (!myId.equals(m.to)) return;                 // 不是发给我的
        // 重装/换机之后，好友手里也存着「我发出去的那些」——这是找回聊天记录的
        // 唯一来源（没有服务器）。所以作者是我也收，只是要换成用我自己的公钥验签：
        // 对方无法伪造我的签名，我的旧消息就是这么被证明为真的（D68）。
        boolean mine = myId.equals(m.from);
        // 作者是不是「这条连接上的对方」：不能拿 link.peerId 比——它被归一时可能
        // 改成了老 ID，而对方换机重建账号后用的是新 ID 签名。改按公钥认：
        // 对方的公钥算出的 ID 等于 m.from，才是他本人（Chat.verify 里也会再验一次）。
        boolean fromPeer = !mine && Crypto.idFromPub(link.peerPub).equals(m.from);
        if (!mine && !fromPeer) return;                 // 作者既不是他也不是我
        if (!Chat.verify(m, mine ? myPub : link.peerPub)) return;   // 验签

        // 还没点头的人发来的消息一律不收：不然「同意」这一步形同虚设，
        // 陌生人也能把任意内容写进我的会话文件（直连和经桥两条路都走这里）。
        Chat.Friend owner = store.friend(link.peerId);
        if (owner == null || owner.pub == null || owner.pub.isEmpty()) {
            Log.i("anzuo", "非好友消息已丢弃 peer=" + shortId(link.peerId));
            return;
        }

        store.append(link.peerId, m);
        // 自己发出去的消息不用回 ACK：ACK 的含义是「我收到了你的」，
        // 对一条本来就是自己写的消息回 ACK 没有意义，还会让对方多写一次磁盘
        if (!mine) link.send("ACK\t" + m.id);
        // 他手里有这条，说明当时确实收到了——恢复回来的旧消息直接标成「已送达」，
        // 不然一条三年前的消息会显示成「已暂存」，看着像没发出去
        else store.ack(m.id);
        if (m.hasMedia() && media != null && !media.has(m.mh)) {
            link.send("GETF\t" + m.mh + "\t0");
        }
        fire(link.peerId);
    }

    // ================================================================ 媒体
    private void serveFile(Net.Link link, String rest) {
        String[] f = rest.split("\t", -1);
        if (f.length < 2) return;
        String hash = f[0];
        long off = parseLong(f[1], 0);
        if (media == null || !media.has(hash)) {
            link.send("NOF\t" + hash);
            return;
        }
        long total = media.size(hash);
        byte[] b = media.readRange(hash, off, Media.CHUNK);
        if (b == null) {
            link.send("NOF\t" + hash);
            return;
        }
        link.post("FIL\t" + hash + "\t" + total + "\t" + off + "\t" + Base64.encode(b));
    }

    private void onChunk(Net.Link link, String rest) {
        String[] f = rest.split("\t", -1);
        if (f.length < 4) return;
        String hash = f[0];
        // 非法 hash 直接丢：不能回 GETF，否则对端拿一个垃圾名字就能让我无限自问自答
        if (!Media.validHash(hash)) return;
        long total = parseLong(f[1], 0);
        long off = parseLong(f[2], 0);
        byte[] data = Base64.decode(f[3]);
        if (media == null || data == null || data.length == 0) return;
        if (media.has(hash)) return;                    // 已经有了
        noFile.remove(hash);                            // 真的开始到了，之前那句「我没有」作废

        if (off != media.partSize(hash)) {
            // 乱序/重复块：从实际断点重新要
            link.send("GETF\t" + hash + "\t" + media.partSize(hash));
            return;
        }
        media.writeChunk(hash, off, data);
        long got = media.partSize(hash);
        if (total > 0 && got >= total) {
            boolean ok = media.finish(hash);
            fire("");
            if (!ok) {
                link.send("GETF\t" + hash + "\t0");
            } else {
                // 刚从好友那里捡回来的、属于我自己的头像：现在字节到手了，
                // 才轮到「用自己的签名把它报出去」（见 adoptAvatar）
                if (hash.equals(myAvatar)) {
                    String af = avatarFrame();
                    if (af != null) broadcast(af);
                }
                // 一张到了就接着要下一张。九宫格只靠「开场要 3 张」是补不完的：
                // 那 3 张下完之后就没人再发 GETF，剩下 6 张会一直空着等下次重连。
                askNextPostImage(link);
            }
        } else {
            fire("");
            link.send("GETF\t" + hash + "\t" + got);
        }
    }

    /** 找一张「帖子里有、本地没有」的图，向对方要一块（一次只要一张，串行推进） */
    private void askNextPostImage(Net.Link link) {
        if (media == null) return;
        for (Chat.Post p : store.posts()) {
            for (int i = 0; i < p.mediaCount(); i++) {
                String h = p.hashAt(i);
                if (h.isEmpty() || media.has(h) || noFile.contains(h)) continue;
                if (link.send("GETF\t" + h + "\t0")) return;
            }
        }
    }

    public int progress(String hash) {
        if (media == null || hash == null || hash.isEmpty()) return -1;
        if (media.has(hash)) return 100;
        if (noFile.contains(hash)) return -2;           // 对端明确说：我这儿也没有
        long total = 0;
        for (Chat.Friend f : store.friends()) {
            total = Chat.mediaTotal(store.list(f.id), null, hash);
            if (total > 0) break;
        }
        // 朋友圈的图不走会话，尺寸记在帖子上。以前这里只翻会话，
        // 于是朋友圈的图算不出总量，永远显示 0%（界面写死成「接收中 0%」）。
        if (total <= 0) total = Chat.mediaTotal(null, store.posts(), hash);
        if (total <= 0) return 0;
        return (int) Math.min(99, media.partSize(hash) * 100 / total);
    }

    // ================================================================ 拨号与重试
    private void ensurePump() {
        if (started) return;
        started = true;
        startedAt = System.currentTimeMillis();
        rollBaseAt = startedAt;
        pump = new Thread(new Runnable() {
            public void run() {
                while (true) {
                    try {
                        Thread.sleep(8000);
                    } catch (Exception e) {
                        return;
                    }
                    try {
                        pumpOnce();
                    } catch (Exception e) {
                    }
                    try {
                        if (media != null) {
                            // 90 天过期：只清媒体，文字永久。头像必须放过——
                            // 它不像图片消息那样「看过就算了」，它是这个人的脸
                            media.sweep(90L * 24 * 3600 * 1000, keepMedia());
                        }
                    } catch (Exception e) {
                    }
                }
            }
        }, "anzuo-comm");
        pump.setDaemon(true);
        pump.start();
    }

    /** 过期清理时放过的媒体：我自己的头像 + 每位好友的头像（D71） */
    private Set<String> keepMedia() {
        Set<String> keep = new HashSet<String>();
        if (!myAvatar.isEmpty()) keep.add(myAvatar);
        if (store != null) {
            for (Chat.Friend f : store.friends()) {
                if (f.avatar != null && !f.avatar.isEmpty()) keep.add(f.avatar);
            }
        }
        return keep;
    }

    /**
     * 上线后的「点名」：把好友逐个叫醒一次，交换头像与昵称（D71）。
     *
     * 为什么需要：头像推送是尽力而为——推的那一刻对方离线，这条就永远丢了。
     * 没有服务器，补课只能靠「连上时各报一次自己的版本」。而 pumpOnce
     * 只拨「有待发消息」的人，正好漏掉那些没什么话要说、其实换了头像的人。
     *
     * 每人只拨一次，只在启动后五分钟内做。每轮最多 4 个，防止一下起一堆线程。
     *
     * 注意：这里刻意**不**用 lastSeen 跳过「十分钟内见过」的人。因为本方法
     * 跑在进程刚启动时，「最近见过」恰恰是最需要重建连接的那些——尤其是桥：
     * 桥是普通好友，没有待发消息、也不是活跃会话，普通拨号逻辑永远漏掉它，
     * 但它断了之后中转就哑火。桥会在连上后主动发 RRY 宣告自己，这里只要把它
     * 当普通好友叫醒一次，它自己会完成「重新被识别为桥」这一步。
     */
    private void rollCall(long now) {
        if (now - rollBaseAt > 5 * 60_000L) return;
        int n = 0;
        for (Chat.Friend f : store.friends()) {
            if (n >= 4) break;
            if (rollCall.contains(f.id)) continue;
            rollCall.add(f.id);
            if (online(f.id)) continue;
            n++;
            dialAsync(f.id);
        }
    }

    /**
     * 没桥了但还有话要发 → 重新点名一轮（S2）。
     *
     * 背景：rollCall 每人只点名一次。如果启动时桥恰好还在线，会被跳过并标记已点名；
     * 之后桥断网，relayPeers 清空，而 pumpOnce 的普通拨号只认「有 pending 或活跃
     * 会话」的好友——桥两者都不是，于是永远不重连，中转从此哑火，直到用户手点
     * 桥的会话。
     *
     * 这里不碰任何「桥身份」：只是判断"没有活桥 + 有消息发不出去"，然后清空点名
     * 记录、重置窗口，让所有好友（含桥）被重新叫一轮。桥作为普通好友听到叫声，
     * 连上后自己发 RRY，自己回到 relayPeers。60 秒冷却，避免持续重拨烧电。
     */
    private void keepBridgeAlive(long now) {
        if (relayAvailable()) return;                   // 有活桥，不用管
        boolean hasPending = false;
        for (Chat.Friend f : store.friends()) {
            if (f.id == null || f.id.equals(myId)) continue;
            if (online(f.id)) continue;
            if (!store.pending(f.id).isEmpty()) { hasPending = true; break; }
        }
        if (!hasPending) return;                        // 没话要发，不必为桥而拨
        if (now - lastRollResetAt < 60_000L) return;    // 一分钟最多重置一次
        lastRollResetAt = now;
        rollBaseAt = now;                               // 重新给一轮五分钟号名窗口
        rollCall.clear();                               // 允许把所有人（含桥）再叫一遍
        Log.i("anzuo", "无可用桥且有消息待发，重新点名一轮");
    }

    /**
     * 有活桥就把攒着的消息补发出去（S1）。
     *
     * 为什么必须有：relaySend 原来只在用户点发送那一刻调一次。之后若桥回 RNAK
     * 或丢包，sweepLinks 会把消息降回 ST_STORED，而「重发」只挂在 greet/onOnline
     * （直连建立）上——真机↔模拟器永远没有直连，于是消息永久卡死，界面上表现为
     * 「已发出 → 忽然变暂存 → 再也不动」。
     *
     * 这里每 8 秒扫一次：只要还有未 ACK 的文本消息、且这一秒有活桥，就再交给桥
     * 试一次。relaySendNow 内部有 20 秒同 id 节流，不会变成每 8 秒一次的轰炸。
     *
     * 整批只起一个线程（relayBatchRunning 防重入）：曾经是一句话一个线程，
     * 8 条待发消息就同时冒出 8 个线程抢同一个 socket。
     */
    private void relayResendPending(long now) {
        if (!relayAvailable()) return;
        synchronized (relayBatchLock) {
            if (relayBatchRunning) return;
            relayBatchRunning = true;
        }
        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    for (Chat.Friend f : store.friends()) {
                        if (f.id == null || f.id.equals(myId)) continue;
                        if (online(f.id)) continue;         // 直连活着就走直连，greet 会重发
                        for (Chat.Msg m : store.pending(f.id)) {
                            if (m.hasMedia()) continue;     // 媒体不过桥（D45）
                            if (!relaySendNow(f.id, m)) break;   // 桥没了，这一批到此为止
                        }
                    }
                } finally {
                    synchronized (relayBatchLock) {
                        relayBatchRunning = false;
                    }
                }
            }
        }, "anzuo-relay-batch");
        t.setDaemon(true);
        t.start();
    }

    /** 批量补发线程的互斥锁与运行标志 */
    private final Object relayBatchLock = new Object();
    private boolean relayBatchRunning;

    private void pumpOnce() {
        if (!ready()) return;
        long now = System.currentTimeMillis();
        sweepLinks(now);
        publishDir();           // 好友表改过就顺手写一份到链上（D69），20 秒最多一次
        rollCall(now);          // 上线后逐个叫醒好友，换回头像与昵称（D71）
        keepBridgeAlive(now);   // 桥断了且还有话要发：重新点名，让桥有机会被叫醒
        relayResendPending(now);// 有活桥就把卡在暂存的消息补发出去
        for (Chat.Friend f : store.friends()) {
            if (online(f.id)) continue;
            List<Chat.Msg> pend = store.pending(f.id);
            Long until = activeUntil.get(f.id);
            boolean hot = until != null && until > now;
            if (pend.isEmpty() && !hot) continue;
            dialAsync(f.id);
        }
    }

    /**
     * 每 8 秒顺手做的三件事（D56）：探活、判死、把过期的「已发出」降级。
     *
     * 为什么探活：pumpOnce 对「已经连着」的好友好感地跳过了，于是已建立的
     * 连接上一个字节都不走，被 NAT 静默丢弃后两边都以为还活着。不探活，
     * 消息会写进一条死连接，然后永远等不到 ACK。
     */
    private void sweepLinks(long now) {
        List<Net.Link> all;
        synchronized (links) {
            all = new ArrayList<Net.Link>(links.values());
        }
        for (Net.Link l : all) {
            if (l.closed) continue;
            if (Delivery.probeTimeout(l.pingAt, now)) {
                // 探活发出去 15 秒，一个字节都没回来。移动网换基站 / CGNAT 重绑定
                // 之后就是这个样子：socket 没报错，包却哪儿也去不了。等内核判死
                // 是分钟级，用户看到的就是「消息发出去好几分钟，对面才收到」。
                l.closeReason = "判死：探活发出 " + ((now - l.pingAt) / 1000) + " 秒无任何回应";
                l.close();          // 读线程会随之退出并 unregister
            } else if (Delivery.isDead(l.lastIn, now)) {
                l.closeReason = "判死：空闲 " + ((now - l.lastIn) / 1000) + " 秒没收到对方字节";
                l.close();          // 读线程会随之退出并 unregister
            } else if (Delivery.probeDue(l.lastIn, l.pingAt, now)) {
                l.pingAt = now;     // 先记时刻再发：回包清零才代表「这一问有答」
                l.post("PING");
            }
        }
        // 写进 socket 却不回 ACK，说明对端已经不在了：降级，让界面说实话（D55）
        boolean changed = false;
        for (Chat.Friend f : store.friends()) {
            for (Chat.Msg m : store.list(f.id)) {
                if (!m.out || m.acked) continue;
                if (m.state == Chat.Msg.ST_SENT && now - m.sentAt > Delivery.ACK_TIMEOUT) {
                    m.state = Chat.Msg.ST_STORED;
                    changed = true;
                }
            }
        }
        if (changed) fire("");
    }

    /**
     * 把当前通讯录密封成一条链事件（D69）。
     *
     * 只有三件事同时成立才写：有账号、有好友、且本地改过（20 秒去抖）。
     * 写完之后立刻推给所有已连接的节点——不等下一次扫码入链，
     * 否则「刚加的备注」要等到猴年马月才会出现在别的副本里。
     *
     * 返回写入事件的 hash；没写返回空串。
     */
    public String publishDir() {
        return publishDir(false);
    }

    public String publishDir(boolean force) {
        if (chainStore == null || seed == null || myId == null || myId.isEmpty() || store == null) {
            return "";
        }
        long now = System.currentTimeMillis();
        if (!store.shouldPublish(now, force)) return "";
        List<Chat.Friend> fs = store.friends();
        if (fs.isEmpty()) return "";                 // 空表不发布：会把真表覆盖掉
        Wire.Ev e = DirBox.toEvent(seed, myId, fs, now);
        if (e == null || e.text == null || e.text.isEmpty()) return "";
        chainStore.appendEvent(e);
        store.markPublished(now, e.hash);
        String frame = "DIR\t" + Wire.enc(e);
        List<Net.Link> all;
        synchronized (links) {
            all = new ArrayList<Net.Link>(links.values());
        }
        for (Net.Link l : all) {
            if (!l.closed) l.send(frame);
        }
        return e.hash;
    }

    /**
     * 追加一条链上事件（投票/评论/删除墓碑等通用入口）。
     * 与 vote/comment 一致：只写本地账本，靠后续 Net.sync 同步给其它节点。
     * 返回事件 hash（成功）或空串（未就绪）。
     */
    public String publishEvent(Wire.Ev e) {
        if (chainStore == null || e == null || !ready()) return "";
        chainStore.appendEvent(e);
        return e.hash;
    }

    /**
     * 试着从本地账本里取出「我的通讯录」，并进好友表。
     *
     * 这是「入链 + 短语正确 → 通讯录回来」的最后一步。谁解不开就跳过谁，
     * 不需要知道对方是谁：GCM 的认证标签替我做了这个判断。
     *
     * 返回新增的好友数。
     */
    public int tryApplyDir() {
        if (chainStore == null || seed == null || store == null) return 0;
        DirBox.Snap s = DirBox.latest(chainStore.ledger(), seed);
        if (s == null) return 0;
        int n = store.applySnapshot(s);
        if (n > 0) fire("");
        return n;
    }

    /**
     * 上一次取回为什么没成（空串 = 要么没试过，要么取到了）。
     *
     * 「取回 0 人」有四种完全不同的原因，界面不能一律说「已经是最新的」——
     * 尤其是「本机有未发布的改动」这一种：链上明明有更新的，只是被本机挡住了，
     * 用户该做的事是「先把改动写上去再取回」，与「不必取回」正好相反。
     */
    public String lastDirSkip() {
        return store == null ? "" : store.dirSkip();
    }

    /** 链上有没有我的通讯录（给界面显示「可恢复」用） */
    public int chainDirCount() {
        if (chainStore == null) return 0;
        int n = 0;
        for (Wire.Ev e : chainStore.ledger()) {
            if (e != null && Wire.KIND_DIR.equals(e.kind)) n++;
        }
        return n;
    }

    private void dialAsync(final String peer) {
        synchronized (dialing) {
            if (dialing.contains(peer) || online(peer)) return;
            // 正在跟这个好友通话：通话的连接一定还活着（音频/视频帧在它上面流），
            // 此时绝不能再拨一条新连接——会触发碰撞淘汰，关掉新连接的同时，
            // readLoop 收尾还曾误判挂断整通电话（v0.57 已修误挂断，但碰撞本身
            // 仍会反复拨号浪费）。通话中直接跳过，别打扰正在用的那条。
            if (Call.busy() && peer.equals(Call.peer)) return;
            dialing.add(peer);
        }
        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    if (!ready()) return;
                    Chat.Friend f = store.friend(peer);
                    if (f == null) return;
                    // 候选地址：同网段 v4 → 全局 v6 → 其它 v4 → 其它。
                    // 顺序是「拨通概率」不是「收集顺序」：跨网时只有全局 v6 有机会，
                    // 但同一个 WiFi 下 v4 一定最快，所以 v4 优先、v6 殿后。
                    java.util.List<String> cand = dialCandidates(f);
                    // 先去中心化地址簿问一句：好友此刻在 DHT 上登记的地址，比好友表里的旧地址新。
                    // 跨网时旧地址（内网 v4）早就失效了，DHT 上才是他现在的公网映射。
                    java.util.List<String> fromDht = dhtLookup(peer);
                    for (String a : fromDht) {
                        if (a != null && !a.isEmpty() && !cand.contains(a)) cand.add(0, a);
                    }
                    if (cand.isEmpty()) return;
                    Log.i("anzuo", "dial " + (peer.length() > 8 ? peer.substring(0, 8) : peer) + " 候选=" + cand);
                    for (String a : cand) {
                        int c = a.lastIndexOf(':');
                        if (c <= 0) continue;
                        String host = a.substring(0, c);
                        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
                        int port = (int) parseLong(a.substring(c + 1), Wire.PORT);
                        boolean candV6 = Net.isV6(host);
                        // 跨网地址（v6 或非内网）先尝试 UDP 打洞，再走 TCP
                        Net.Link l = null;
                        // 超时从 4 秒压到 2.5/3.5 秒：一次拨号往往要试好几个候选，
                        // 每个都等 4 秒，四个候选就是 16 秒空等。移动网到云上桥的
                        // RTT 只有几十毫秒，3.5 秒建不上就是真不通，多等没有意义。
                        if (candV6 || !isPrivateV4(host)) {
                            l = Nat.connectViaHole(host, port, myId, myPub, myName, 2500);
                        }
                        if (l == null) {
                            l = Net.openChat(host, port, myId, myPub, myName, 3500);
                        }
                        Log.i("anzuo", "dial " + (peer.length() > 8 ? peer.substring(0, 8) : peer) + " 试 " + host + ":" + port + " → " + (l == null ? "失败" : "成功 peer=" + (l.peerId.length() > 8 ? l.peerId.substring(0, 8) : l.peerId)));
                        // v6 候选的成败要记下来：失败就在 10 分钟内把它排到公网 v4 后面
                        // （「有地址没路由」的网络），成功一次立刻恢复优先。见 Dial.preferV6。
                        if (candV6) {
                            if (l == null) v6FailAt = System.currentTimeMillis();
                            else v6OkAt = System.currentTimeMillis();
                        }
                        if (l == null) continue;                 // 这个地址不通，试下一个
                        // 地址可能已经被别人占用：认 ID 不认地址，否则会把消息发错人。
                        // 但对方换设备/重装、ID 漂移过时，握手回来的 l.peerId 会和好友表里
                        // 的 peer（旧漂移 ID）对不上。此时不能直接关掉——否则每连上就断、
                        // 每 8 秒反复重拨，消息永远发不出去。先归一：沿别名链、按昵称+地址
                        // 认同一个人才算数；认不出、且这个新 ID 也不是已知好友，才算「地址
                        // 被占用」，关掉。
                        String realPeer = store.mainId(l.peerId);
                        if (!realPeer.equals(peer)) {
                            // 沿别名链：l.peerId 是 peer 的别名也算同一个人
                            if (!store.mainId(peer).equals(realPeer)) {
                                // 弱证据：昵称 + 地址对得上，就认成同一个人（ID 漂移过）
                                Chat.Friend twin = store.findTwinByNameAddr(l.peerId, l.peerName, l.peerAddr);
                                if (twin == null || !twin.id.equals(peer)) {
                                    // 都不认识，地址确实被别人占了：关掉
                                    l.close();
                                    continue;
                                }
                            }
                            // 认成同一个人：把真实 ID 记成 peer 的别名，下次 mainId() 直接命中
                            store.aliasTo(l.peerId, peer);
                            store.collapseNow();
                        }
                        // 关键（与 onChat 对齐）：把 link.peerId 归一成好友表主 ID，
                        // 否则 register 用 peer 登记、readLoop/onMsg 却用 l.peerId 落盘——
                        // 两把钥匙对不上，unregister 清不掉、消息也落不进会话文件。
                        l.peerId = store.mainId(peer);
                        // 扫码先落的好友没有公钥（D64），这里补上；公钥由 ID 自证，伪造不了
                        if (!l.peerPub.isEmpty()) {
                            Chat.Friend fr = store.friend(peer);
                            if (fr != null && !l.peerPub.equals(fr.pub)) {
                                fr.pub = l.peerPub;
                                fr.lastSeen = System.currentTimeMillis();
                                store.upsert(fr);
                            }
                        }
                        register(peer, l, false);
                        greet(l);
                        readLoop(l);
                        return;                                   // 连上就收工
                    }
                } catch (Exception e) {
                    // 连不上很正常，8 秒后再来
                } finally {
                    synchronized (dialing) {
                        dialing.remove(peer);
                    }
                }
            }
        }, "anzuo-dial");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 好友的拨号候选，按优先级排好（D72）。
     *
     * 排序规则（记忆里的老规矩，现在真正落地）：
     *   1. 和我同网段的 IPv4 —— 同一个 WiFi，一定最快
     *   2. 全局 IPv6 —— 跨网络的唯一机会
     *   3. 其它 IPv4 —— 不同网段的局域网地址，NAT 后面基本不通，但试一下不亏
     *   4. 剩下的（主机名等）殿后
     *
     * 只排序、绝不丢弃：模拟器/NAT 后面的设备只能靠「不同网段」的那条出去。
     */
    /**
     * 好友的候选地址排序（规则在 Dial 里，桌面单测覆盖）。
     *
     * v6 提到公网 v4 前面：蜂窝网里的手机只有 CGNAT 的 10.x，根本没有公网 v4，
     * 「公网 v4」这一类对它多半是失效的旧映射；而 v6 无 NAT、全球可路由。
     * 但如果本机 v6 刚刚失败过（有地址没路由），Dial.preferV6 会自动退回旧顺序。
     */
    private java.util.List<String> dialCandidates(Chat.Friend f) {
        if (f == null) return new java.util.ArrayList<String>();
        f.syncAddrs();
        boolean prefer = Dial.preferV6(Net.globalV6() != null, v6OkAt, v6FailAt,
                System.currentTimeMillis());
        return Dial.order(f.addrs, Net.localIp(), Net.globalV6() != null, prefer);
    }

    // ================================================================ 通知界面
    private void fire(String peer) {
        Listener l = listener;
        if (l != null) {
            try {
                l.onChange(peer == null ? "" : peer);
            } catch (Exception e) {
            }
        }
    }

    /** 是不是私网 v4（跨网拨不通的那类）。公网 v4 或 v6 返回 false */
    private static boolean isPrivateV4(String host) {
        if (host == null || host.indexOf(':') >= 0) return false; // v6 不是私网 v4
        return !Dht.isPublicV4(host);
    }

    private static long parseLong(String s, long dflt) {
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return dflt;
        }
    }
}
