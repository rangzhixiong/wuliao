package pcnode;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * PC 版「无聊」第二节点。
 *
 * 与安卓端 com.anzuo.app 完全同协议：同一个创世哈希、同一套 HELLO/HI 握手、
 * 同一套 MSG/ACK/ONLINE/PING/PONG 帧、同一套 ECDSA 签名验签、同一个 47821 端口。
 *
 * 目的：在只有一台真机的测试环境里，用 PC 充当「另一台设备」，验证
 * 跨网（v6/公网 ↔ 局域网）场景下，两个节点能否通过同一套协议互相发现、直连、收发消息。
 *
 * 用法：
 *   java -cp pc-node.jar pcnode.Node <短语或十六进制seed> [--name 昵称] [--dial host:port] [--port 47821]
 *
 *   交互命令：
 *     dial <host:port>      主动拨号（host 可带 v6，用 [ ] 包裹）
 *     say  <文本>            给当前连接的对端发一条消息
 *     online                立即通告一次 ONLINE 帧
 *     info                  打印本机身份与地址
 *     ips                   打印本机全部候选地址
 *     quit                  退出
 */
public class Node {

    /**
     * 事件回调（GUI 用）。命令行模式传 null，走 System.out。
     * 所有方法都从 Node 的网络/读线程里回调，GUI 要自己切到 EDT。
     */
    public interface Listener {
        void onLog(String line);
        void onPeer(String peerId, String peerName, boolean connected);
        void onMessage(String peerId, String who, String text, long ts, boolean mine);
    }

    private volatile byte[] seed;
    private volatile String myId;
    private volatile String myPub;
    private volatile String myName;
    private final int port;

    /** 手动指定的对外公网地址（NAT 场景：公网 IP 不配在网卡上，需 --public 告知）。 */
    private final String publicAddr;

    /** 持久化：账本 + 好友表。null 表示不持久化（纯内存，测试用）。账号切换时会换成新目录的 Store。 */
    private volatile Store store;
    /** 数据根目录（账号切换时在其下按账号 ID 建子目录，互不干扰）。 */
    private final File dataRoot;
    /** 启动时（构造器）那个账号的 ID——它是「默认账号」，数据用根目录本身。 */
    private final String defaultId;
    /** 当前账号短语（用于换机恢复/重启恢复；内存态，落盘在 account.txt）。 */
    private volatile String accountPhrase;
    /** 媒体仓库（内容寻址）：图片、语音、头像都落在账号目录下的 media/ 里。 */
    private volatile Media media;
    /** 对方明确说过「我这儿也没有」的哈希：别反复要，免得两边互相空转。 */
    private final Set<String> noFile = java.util.Collections.newSetFromMap(
            new ConcurrentHashMap<String, Boolean>());
    /** 事件回调（GUI 用），可为 null。 */
    private volatile Listener listener;

    private Net.Server server;
    /**
     * 去中心化地址簿（DHT）。绑固定端口 Dht.PORT(47822)。
     *
     * 它只做一件事：把「公钥 → 地址」记在别人的内存里，谁需要谁来查。
     * **不转发任何消息**——那是桥（Relay）的活。两件事混在一起就会有人
     * 拿它当免费中继用，网络也就不再是「只交换地址」了。
     */
    private volatile Dht dht;
    /** 被外部敲门的时间（入站可达的唯一硬证据），0 = 还没被敲过 */
    private volatile long inboundKnockedAt;
    /** v6 拨号的最近成败（给 Dial.preferV6 自愈用）：失败就临时排到公网 v4 后面 */
    private volatile long v6OkAt, v6FailAt;
    /** 当前活动连接（命令行 dial/say 的目标；多好友下是「最近一条」）。 */
    private volatile Net.Link peer;
    /** 好友 ID → 连接（多好友并发，参考手机端 Comm.links）。 */
    private final Map<String, Net.Link> links = new ConcurrentHashMap<String, Net.Link>();
    private final Object peerLock = new Object();

    // 收到的消息按 id 去重
    private final java.util.Set<String> seenMsg = java.util.Collections.newSetFromMap(
            new ConcurrentHashMap<String, Boolean>());

    /**
     * 消息 id → 最后一次真正写进 socket 的时刻（内存态，重启即清空）。
     *
     * 有了它，Store 才能把「发送中」和「待发送」分开：写进内核 ≠ 对方收到，
     * 但「刚刚确实推出去过、连接还在、10 秒内没回音」和「压根没连上」是两回事。
     * 状态推导本身仍在 Delivery.stateOf 里，这里只提供事实。
     */
    private final Map<String, Long> sentAtById = new ConcurrentHashMap<String, Long>();

    /**
     * 通讯录上链（D69）的收件缓冲：一条连接一份。
     *
     * 为什么要按连接分开：两条连接同时同步时会各收到一串 DGN/DIR，
     * 共用一份缓冲会把两串搅在一起，攒出的条数对不上，永远不合并。
     */
    private final Map<String, Integer> dirExpect = new ConcurrentHashMap<String, Integer>();
    private final Map<String, List<Wire.Ev>> dirBuf = new ConcurrentHashMap<String, List<Wire.Ev>>();

    // ================================================================ 桥转发（§17.14）
    /** 我是不是桥：有公网地址（v6/v4）+ 入站可达。信令转发强制，媒体转发自愿。 */
    private volatile boolean relayReady;
    /** 媒体转发开关：默认关。--relay 参数打开（自愿转发媒体赚积分）。 */
    private volatile boolean mediaRelayOn;
    /** 转发流量台账：我替别人转发的累计字节数（§17.14 计量基础）。 */
    private volatile long relayBytes;
    /** 信令转发当日额度（D48：≤50MB/天）。 */
    private volatile long relayDailyUsed;
    private volatile long relayDayStart = System.currentTimeMillis();

    /**
     * 连着的桥（收到过 RRY 且验签通过的对端）。
     *
     * 手机端一直有这个集合，PC 端以前只把 RRY 打一行日志就丢了——于是 PC
     * 「够不到对方时想借桥」根本没有桥可用。加好友走桥、以及将来消息兜底都要它。
     */
    private final java.util.Set<String> relayPeers =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    public Node(byte[] seed, String name, int port) {
        this(seed, name, port, null);
    }

    public Node(byte[] seed, String name, int port, String publicAddr) {
        this(seed, name, port, publicAddr, null);
    }

    public Node(byte[] seed, String name, int port, String publicAddr, Store store) {
        this.seed = seed;
        this.myName = name == null || name.isEmpty() ? "PC节点" : name;
        this.port = port;
        this.publicAddr = (publicAddr == null || publicAddr.trim().isEmpty()) ? null : publicAddr.trim();
        this.dataRoot = (store == null) ? null : store.dir();
        this.store = store;
        this.myPub = Crypto.pubB64(seed);
        this.myId = Crypto.accountId(seed);
        this.defaultId = this.myId;
        if (this.store != null) {
            this.store.setOwnerId(this.myId);
            // 昵称/头像从账号目录读回：换设备后这些是空的，等好友再报；
            // 同一台机器重启则应当原样还在（不能每次启动都退回「PC节点」）
            if (this.store.myName() != null && !this.store.myName().isEmpty()) {
                this.myName = this.store.myName();
            }
            this.media = new Media(this.store.dir());
            bindProbe(this.store);
        }
    }

    /**
     * 把「消息何时写进 socket」「好友是否连着」这两个只有 Node 知道的事实交给 Store，
     * 由它合成界面上的四态。每次换账号重建 Store 都要重新绑定一次。
     */
    private void bindProbe(final Store s) {
        if (s == null) return;
        s.sentProbe = new Store.SentProbe() {
            public long sentAt(String msgId) {
                Long v = msgId == null ? null : sentAtById.get(msgId);
                return v == null ? 0L : v.longValue();
            }
            public boolean connected(String peerId) {
                return peerId != null && online(peerId);
            }
        };
    }

    // —— 身份 ——
    public String id() { return myId; }
    /** 实际监听端口（二维码必须写这个，不能写死 Wire.PORT——测试/多开时端口会变）。 */
    public int port() { return port; }    public String pub() { return myPub; }
    public String name() { return myName; }

    /** 当前账号短语（WebServer 展示/恢复用；无则 null）。 */
    public String accountPhrase() { return accountPhrase; }

    /** 设置当前账号短语（main/Gui 启动时记录默认账号的短语）。 */
    public void setAccountPhrase(String p) { this.accountPhrase = p; }

    /**
     * 用短语创建或恢复一个账号（与手机端 createAccount/restore 同语义）。
     *
     * 短语就是身份：seed = PBKDF2(短语, 固定盐, 120000)。同一句话在任何设备算出的
     * 都是同一个账号 ID，所以「创建」和「恢复」在这里是同一件事——派生身份、切到它。
     *
     * @return 派生出的账号 ID；短语格式非法时返回 null。
     */
    public synchronized String createOrRestoreAccount(String phrase, String nick) {
        String p = Crypto.normalize(phrase == null ? "" : phrase);
        if (!restorablePhrase(p)) return null;
        byte[] s = Crypto.seedFromPhrase(p);
        String id = Crypto.accountId(s);
        if (id == null || id.isEmpty()) return null;

        String nn = nick == null ? "" : nick.trim();
        String disp = nn.isEmpty() ? ("用户" + id.substring(0, 4)) : nn;

        // 切身份
        this.seed = s;
        this.myId = id;
        this.myPub = Crypto.pubB64(s);
        this.myName = disp;
        this.accountPhrase = p;

        // 切数据目录：每个账号一个子目录，好友/消息/朋友圈互不干扰。
        // 约定：桥的默认账号（构造时传入的那个 seed）继续用根目录 dataRoot；
        //       网页里新建/恢复的账号一律用 <root>/acct-<id前8位> 子目录。
        this.store = new Store(accountDataDir(id)).load();
        this.store.setOwnerId(id);
        this.media = new Media(this.store.dir());
        bindProbe(this.store);
        // 这个账号以前改过昵称/头像就沿用；全新账号才用登录时填的
        if (this.store.myName() != null && !this.store.myName().isEmpty()) {
            this.myName = this.store.myName();
        } else {
            this.store.setMyProfile(disp, "", 0, 0);
        }
        noFile.clear();

        // 让运行中的 server 用上新身份（否则新账号握手时还报旧 myId）
        if (server != null) {
            server.myId = myId;
            server.myPub = myPub;
            server.myName = myName;
        }

        log("已切换到账号 id=" + shortId(id) + " name=" + disp);
        return id;
    }

    /** 每个账号独立的数据子目录（默认账号用根目录本身，其余账号用 acct-<id> 子目录）。 */
    private File accountDataDir(String id) {
        if (dataRoot == null) return new File(".pcnode-data");
        if (defaultId != null && defaultId.equals(id)) return dataRoot;
        return new File(dataRoot, "acct-" + id.substring(0, Math.min(8, id.length())));
    }

    /** 短语是不是「6 个词、每个词都在词表里」——只做格式检查。 */
    public static boolean validPhrase(String p) {
        String[] w = Crypto.normalize(p == null ? "" : p).split(" ");
        if (w.length != 6) return false;
        for (String x : w) {
            if (x.isEmpty() || !Crypto.validWord(x)) return false;
        }
        return true;
    }

    /**
     * 「能不能拿来登录」——比 {@link #validPhrase} 宽一档：6 个词，每个词是 1~32 个英文字母。
     *
     * 为什么不再要求词表：账号是 {@code PBKDF2(短语字符串)} 算出来的，跟词表没有半点关系。
     * 词表只用来**生成**短语（保证 66 位熵）。用词表卡登录有两个实际后果：
     *   1) 桥/老用户用的是自定短语（例如 "apple banana cherry echo tiger river"），
     *      账号一直好好的，却在网页登录页被判「短语不对」，永远进不去；
     *   2) 词表文件一旦没打进包（真的发生过），所有真实用户一起登不上。
     * 拼错的风险改由界面提示承担：不在词表的词也能进，但会明确警告「这可能是新建的空账号」。
     */
    public static boolean restorablePhrase(String p) {
        String[] w = Crypto.normalize(p == null ? "" : p).split(" ");
        if (w.length != 6) return false;
        for (String x : w) {
            if (x.isEmpty() || x.length() > 32) return false;
        }
        return true;
    }

    /** 短语里有没有词不在词表里（用于给「你可能拼错了」的提示，不拦人）。 */
    public static String unknownWords(String p) {
        StringBuilder sb = new StringBuilder();
        for (String x : Crypto.normalize(p == null ? "" : p).split(" ")) {
            if (x.isEmpty() || Crypto.validWord(x)) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(x);
        }
        return sb.toString();
    }

    /** 生成一个全新的随机 6 词短语（注册页用，与手机端 Crypto.newPhrase 一致）。 */
    public static String newPhrase() {
        return Crypto.newPhrase();
    }

    /** 设置事件回调（GUI 用）。 */
    public void setListener(Listener l) { this.listener = l; }

    /** 拿持久化存储（GUI 展示好友/账本用）。 */
    public Store store() { return store; }

    /** 当前连接的对端 ID（没连上返回空串）。 */
    public String peerId() {
        Net.Link l = peer;
        return (l != null && !l.closed) ? l.peerId : "";
    }

    /** 当前连接的对端昵称。 */
    public String peerName() {
        Net.Link l = peer;
        return (l != null && !l.closed) ? l.peerName : "";
    }

    /** 是否已连接。 */
    public boolean connected() {
        Net.Link l = peer;
        return l != null && !l.closed;
    }

    /** 桥状态：是否入站可达。 */
    public boolean relayReady() { return relayReady; }

    /** 转发累计字节数（§17.14 计量）。 */
    public long relayBytes() { return relayBytes; }

    /** 打开媒体转发（自愿档）。信令转发是强制的，不需要开关。 */
    public void enableMediaRelay() {
        this.mediaRelayOn = true;
        log("媒体转发已开启（自愿档，转发媒体赚积分）");
    }

    /** 判断我当前是否算「桥」：有公网地址 + 入站可达。 */
    private boolean iAmBridge() {
        // PC 节点：有全局 v6 或公网 v4 即视为可被连。信令转发强制，
        // 所以只要「有公网地址」就宣告自己是桥。
        // NAT 场景：公网 IP 不配在网卡上，靠 --public 手动指定。
        if (publicAddr != null) return true;
        String v6 = Net.globalV6();
        if (v6 != null && !v6.isEmpty()) return true;
        String v4 = Net.localIp();
        return v4 != null && !v4.startsWith("127.") && !v4.startsWith("10.")
                && !v4.startsWith("192.168.") && !v4.startsWith("172.");
    }

    /** 本机对外宣告的主地址：优先 --public，其次全局 v6，再其次网卡 v4。 */
    private String publicAddress() {
        if (publicAddr != null) return publicAddr;
        String v6 = Net.globalV6();
        if (v6 != null && !v6.isEmpty()) return v6;
        String v4 = Net.localIp();
        return (v4 == null || v4.startsWith("127.")) ? "" : v4;
    }

    /**
     * 出示给别人扫的地址（写进二维码的 r= 和 b=）。
     *
     * 以前这里把所有内网地址都滤掉，只认公网——于是「没公网地址」的机器永远出不了码，
     * 界面只能显示一句「(无公网地址，不能当引导节点)」。可同一 WiFi 下内网地址完全能连上，
     * 手机端给的码里本来也就是内网地址。现在改成：有公网用公网（跨网能连），
     * 没公网退回网卡 v4（同网段能连），只有彻底没地址（没联网 / 只有 loopback）才返回空。
     */
    public String publicAddressForQr() {
        String h = publicAddress();
        if (h == null || h.isEmpty()) return "";
        if (h.startsWith("127.") || h.startsWith("::1")) return "";
        return h;
    }

    // —— 启动 ——
    public void start() {
        server = new Net.Server(new Net.Sink() {
            public List<Wire.Ev> all() { return store == null ? new ArrayList<Wire.Ev>() : store.ledger(); }
            public void onMerge(List<Wire.Ev> incoming) {
                if (store != null) store.mergeLedger(incoming);
            }
            public void onPeer(int active) { }
        });
        server.port = port;
        server.myId = myId;
        server.myPub = myPub;
        server.myName = myName;
        server.chat = new Net.ChatHandler() {
            public void onChat(Net.Link link) {
                onNewLink(link);
            }
        };
        if (!server.start()) {
            System.err.println("[启动失败] 监听端口 " + port + " 打不开：" + server.lastError());
            return;
        }
        log("已启动，监听端口 " + port);
        log("本机 ID    = " + myId);
        log("本机昵称   = " + myName);
        log("本机公钥   = " + myPub);
        // 有公网地址就立刻进入「桥」状态，无需等对端连上。
        if (iAmBridge()) {
            relayReady = true;
            log("桥状态     = 入站可达，信令强制转发已就绪" + (mediaRelayOn ? "，媒体转发已开启" : ""));
        } else {
            log("桥状态     = 非桥（无公网地址，仅内网可达）");
        }

        // 通话：给 Call 装一个发帧器（发到当前对端）
        Call.setSender(new Call.Sender() {
            public boolean send(String frame) {
                Net.Link l = peer;
                return l != null && !l.closed && l.send(frame);
            }
            public String peerId() {
                Net.Link l = peer;
                return l == null ? "" : l.peerId;
            }
        });

        // 通话记录：真正通过、挂断之后，在本机聊天里留一条「几点开始 / 多长」。
        // SYSTEM 消息不上线（Chat.canSend 对它返回 false），所以两端各记各的——
        // 这也是事实：这一通电话在我这台机器上是什么时候开始的，只有本机知道。
        // 正文格式与安卓 Comm.recordCall 共用同一套（Call.recordBody）。
        Call.setRecorder(new Call.Recorder() {
            public void onCallEnded(String who, int k, long began, long durMs, int outcome) {
                Store st = store;
                if (st == null || who == null || who.isEmpty()) return;
                if (st.friend(who) == null) {
                    log("  ⇐ 通话记录跳过：不是好友 " + shortId(who));
                    return;
                }
                Chat.Msg m = Chat.make(myId, who, Chat.SYSTEM,
                        Call.recordBody(k, began, durMs, outcome), "", 0,
                        outcome == CallLog.OK ? durMs : 0,
                        System.currentTimeMillis());
                m.acked = true;                       // 本地事件，没有「等 ACK」这回事
                m.state = Chat.Msg.ST_DELIVERED;
                // appendMessage 不去重（它是「写一行」），重入已经由 Call.end 的闸挡住；
                // 这里再按 id 兜一层，避免同一通电话被两处都记一次。
                for (Chat.Msg x : st.messages(who)) if (x.id.equals(m.id)) return;
                st.appendMessage(who, m);
                log("  ⇐ 通话记录 " + m.body);
            }
        });

        startMaintainer();

        // 去中心化地址簿：先起 DHT，再公布自己。两件事都在后台，
        // 端口被封/没有网络时不该拖住整个启动。
        Thread dt = new Thread(new Runnable() {
            public void run() {
                Dht d = ensureDht();
                if (d != null) announceDht();
            }
        }, "pcnode-dht");
        dt.setDaemon(true);
        dt.start();
    }

    /**
     * 每 5 秒做一次「该做的收尾」，与手机端 Comm.pumpOnce 同职责。
     *
     * 现在只有一件事：通讯录改过就把新的一份加密写入链上（20 秒去抖在 Store 里）。
     * 为什么不放在改备注那一刻直接写：加一个好友会连着触发 upsert + 保存 + 界面刷新，
     * 每次都写一份几 KB 的密文，账本会迅速胖到没法同步。
     */
    private void startMaintainer() {
        Thread t = new Thread(new Runnable() {
            public void run() {
                while (true) {
                    try {
                        Thread.sleep(5000);
                    } catch (InterruptedException e) {
                        return;
                    }
                    try {
                        publishDir();
                    } catch (Exception e) {
                        // 维护线程不能死：一次写盘失败下一轮再试
                    }
                    try {
                        keepAlive();
                    } catch (Exception e) {
                        // 同上：心跳出错也不该让维护线程退出
                    }
                }
            }
        }, "pcnode-maintain");
        t.setDaemon(true);
        t.start();
    }

    // ================================================================ 心跳保活（D56 对齐安卓端）
    /** 空闲多久发一个 PING。与安卓端 {@code Delivery.KEEPALIVE_PING} 同一个值。
     *
     * 光猫/运营商的 NAT conntrack 表项常几十秒到几分钟就过期，过期后连接被**静默**
     * 掐断——TCP 收不到 RST/FIN，本端 read 一直阻塞，看上去一切正常。心跳必须快于
     * 这个过期时间主动续命，否则就是「连上一会就掉线」。 */
    /** 空闲多久发一个 PING。与安卓端 {@code Delivery.KEEPALIVE_PING} 同一个值——
     * 这里直接引用它，不再各写一份数字，免得改了一边忘了另一边。 */
    private static final long KEEPALIVE_PING = Delivery.KEEPALIVE_PING;

    /** 空闲多久判死。安卓端 {@code Delivery.KEEPALIVE_DEAD} 也是这个值。 */
    private static final long KEEPALIVE_DEAD = Delivery.KEEPALIVE_DEAD;

    /**
     * 给所有活着的连接续命，顺手清理半开连接。
     *
     * 桥以前**完全不发心跳**：PING 只实现了「收到就回 PONG」，两端谁都不主动发。
     * 后果全写在日志里——连上 2174 次、断开 2167 次，几乎每建一条就立刻死掉；
     * 断开原因清一色是 `写失败：SocketException`／`读失败`，都是「早就断了，
     * 直到下一次读写才发现」。补齐后桥和手机端用同一套阈值，掉线行为才对得上。
     */
    private void keepAlive() {
        long now = System.currentTimeMillis();
        Net.Link p = peer;
        if (p != null && !p.closed) revive(p, now);
        for (Net.Link l : links.values()) {
            if (l != null && l != p && !l.closed) revive(l, now);
        }
        // 响铃/拨号超时收尾：卡在 RINGING 会让之后所有来电都被 busy 拒掉
        Call.tick();
    }

    private void revive(Net.Link l, long now) {
        long idle = now - l.lastIn;
        if (Delivery.probeTimeout(l.pingAt, now)) {
            // 探活发出去 15 秒没有任何字节回来：移动网换基站 / CGNAT 重绑定之后
            // 就是这个样子，socket 不报错，包却哪儿也去不了。快过内核 TCP 重传。
            l.closeReason = "探活超时（" + ((now - l.pingAt) / 1000) + " 秒无任何回应）";
            l.close();
            return;
        }
        if (idle >= KEEPALIVE_DEAD) {
            // 只设原因再关；「连接结束 …」由 readLoop 退出时统一打印，不重复记
            l.closeReason = "心跳超时（" + (idle / 1000) + " 秒没有入站数据）";
            l.close();
            return;
        }
        if (Delivery.probeDue(l.lastIn, l.pingAt, now)) {
            l.pingAt = now;      // 先记时刻再发：回包清零才代表「这一问有答」
            l.send("PING");
        }
    }

    // —— 连接管理 ——
    private void onNewLink(Net.Link link) {
        // 碰撞消解：同 ID 只留 inbound（对方拨进来的）那条；谁 ID 小谁让路
        synchronized (peerLock) {
            Net.Link cur = peer;
            if (cur != null && !cur.closed && cur.peerId.equals(link.peerId)) {
                boolean keepNew;
                if (cur.inbound == link.inbound) {
                    // 同向重复 = 他重连了（换网 / 恢复信号 / 电脑从休眠醒来）。
                    // 新的那条才代表他「现在」的路由，旧的大概率已经半开——
                    // 必须留新的。以前这里也按 ID 大小选，同向时那条规则毫无意义，
                    // 结果是把手机刚重连上来的连接关掉、继续用那条已经死掉的旧连接：
                    // 桥端日志一直是「已连接」，实际一个字节都收不到。
                    keepNew = true;
                } else {
                    // 方向不同才是真正的碰撞：ID 小的留自己拨出去的那条，ID 大的留对方拨进来的
                    boolean iKeepOutbound = myId.compareTo(link.peerId) < 0;
                    keepNew = iKeepOutbound ? !link.inbound : link.inbound;
                }
                if (!keepNew) {
                    link.closeReason = "碰撞淘汰：已有同向连接";
                    link.close();
                    return;
                }
                cur.closeReason = "碰撞淘汰：被新连接替换";
                cur.close();
            }
            peer = link;
        }
        // 多好友连接表：按 peerId 登记，供 sayTo 按需查找
        if (link.peerId != null && !link.peerId.isEmpty()) links.put(link.peerId, link);
        log("已连接对端 peer=" + shortId(link.peerId) + " name=" + link.peerName
                + " inbound=" + link.inbound + " myAddr=" + link.myAddr);
        // 连上就把对端记进好友表——但**只对已经确认过的人**（好友表里已有公钥）。
        // 陌生人连进来只记一条请求：谁拨到我的地址就算我好友，等于确认步骤不存在。
        if (store != null && !link.peerId.isEmpty()) {
            Chat.Friend ex = store.friend(link.peerId);
            boolean known = ex != null && ex.pub != null && !ex.pub.isEmpty();
            if (known) {
                store.upsert(link.peerId, link.peerName, link.peerPub, link.peerAddr);
            } else {
                Store.Req r = store.req(link.peerId);
                long now = System.currentTimeMillis();
                if (r == null || (r.state == Store.Req.NO && now - r.ts > REQ_MUTE_MS)) {
                    r = new Store.Req();
                    r.id = link.peerId;
                    r.dir = Store.Req.IN;
                    r.state = Store.Req.PENDING;
                    r.name = (link.peerName == null || link.peerName.isEmpty())
                            ? ("用户" + link.peerId.substring(0, Math.min(4, link.peerId.length())))
                            : link.peerName;
                    r.pub = link.peerPub;
                    r.addrs = link.peerAddr == null ? "" : link.peerAddr;
                    r.ts = now;
                    store.putReq(r);
                    log("  ⇐ 陌生人连上来了（未确认）：记一条好友请求 " + shortId(link.peerId)
                            + " " + r.name + " → freq 查看，accept <id> 同意");
                }
            }
        }
        Listener l = listener;
        if (l != null) l.onPeer(link.peerId, link.peerName, true);
        // 连上就通告一次 ONLINE（带本机全部候选地址）
        sendOnline(link);
        // 顺手把「我是谁、长什么样」补一遍：头像不在短语里、也不在链上，
        // 换机之后只能靠这条声明找回；离线期间的新头像也靠它补上。
        sendMyAvatar(link);
        // 朋友圈：告诉他我已经到哪个时间点，请他把更新的推给我；一条都没有就请全量。
        // 不主动要，离线期间发的东西就永远停在对方手机里。
        if (store != null) {
            long ts = store.maxPostTs();
            link.send((ts > 0 ? "MHAVE\t" + ts : "MALL"));
        }
        // 通讯录副本：问对方要他在链上见过的、比我新的目录事件（D69）。
        // 问 ts 而不是问「有没有」——答复是增量，重连一百次也只是一条空回复。
        if (store != null) link.send("DG\t" + store.dirTs());
        // 缺的图（会话里的 + 朋友圈的）补一轮
        requestMissingMedia(link);
        // 我是桥的话，主动宣告，让对方知道「可以借我转发」
        if (iAmBridge()) {
            relayReady = true;
            sendRelayAnnounce(link);
        }
        startReadLoop(link);
    }

    private void startReadLoop(final Net.Link link) {
        Thread t = new Thread(new Runnable() {
            public void run() { readLoop(link); }
        }, "pcnode-read-" + shortId(link.peerId));
        t.setDaemon(true);
        t.start();
    }

    private void readLoop(Net.Link link) {
        while (!link.closed) {
            String line = link.read();
            if (line == null) break;
            if (line.isEmpty()) continue;   // 读超时
            try {
                // 二进制帧以 @ 开头：`@AUD 160` / `@VFR …` / `@RTO <target> <n>` /
                // `@RFR <from> <n>`，行头之后紧跟定长裸字节。
                if (line.length() > 1 && line.charAt(0) == '@') {
                    handleBinary(link, line);
                } else {
                    handle(link, line);
                }
            } catch (Exception e) {
                // 单帧出错不拖垮整条连接
            }
        }
        log("连接结束 peer=" + shortId(link.peerId) + " reason=" + link.closeReason);
        // 正在跟他通话就直接收尾：否则状态机停在 ACTIVE，界面写「通话中」却什么声音都没有
        if (Call.busy() && link.peerId != null && link.peerId.equals(Call.peer())) {
            Call.onLinkLost();
        }
        Listener l = listener;
        if (l != null) l.onPeer(link.peerId, link.peerName, false);
        link.close();
        synchronized (peerLock) {
            if (peer == link) peer = null;
        }
        if (link.peerId != null && links.get(link.peerId) == link) links.remove(link.peerId);
    }

    /**
     * 二进制帧：行头（空格分隔）+ 定长裸负载。
     *
     *   @AUD 160                       → 160 字节 μ-law（直连发我的语音）
     *   @VFR 12 640x360 5120           → 5120 字节 H.264 NAL（PC 端不实现视频，丢弃）
     *   @RTO <target> 5120             → 有人托我转给 target 的 5120 字节（我是桥）
     *   @RFR <from> 5120               → 桥转给我的 5120 字节（我是收方）
     *
     * 这里的关键是「桥只认长度、不看内容」：@RTO 的负载我一个字节都不解析，
     * 直接塞进 target 那条连接。这正是「桥只是管道」这条设计的实际落地。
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
        if (n <= 0 || n > 4 * 1024 * 1024) return;
        byte[] body = link.readChunk(n);
        if (body == null) return;
        String cmd = f[0].substring(1);
        if ("RTO".equals(cmd) && f.length >= 3) {
            onRelayToBin(link, Wire.unesc(f[1]), body);
        } else if ("RFR".equals(cmd) && f.length >= 3) {
            onRelayFromBin(link, Wire.unesc(f[1]), body);
        } else if ("AUD".equals(cmd)) {
            Call.onAudioBin(body);
        } else if ("VFR".equals(cmd) && f.length >= 4) {
            // @VFR <seq> <w>x<h> <len>
            onVideoFrame(parseLong(f[1], -1), dimW(f[2]), dimH(f[2]), body);
        }
    }

    /** 二进制版转发请求：我不解析 body，原样搬给 target 那条连接。 */
    private void onRelayToBin(Net.Link link, String target, byte[] body) {
        if (target == null || target.isEmpty() || body == null || body.length == 0) return;
        if (!relayReady) { link.send(Relay.nakFrame(target, "NOT_RELAY")); return; }
        if (target.equals(myId) || target.equals(link.peerId)) return;
        Net.Link to = linkByPeer(target);
        if (to == null) {
            link.send(Relay.nakFrame(target, "NO_PEER"));
            return;
        }
        // 目标不认识二进制转发帧（还是 v0.71 或更老）：让发送方换回文本 RTO。
        // 不能硬发——那边会把行头当未知命令丢掉，然后把裸字节当下一行读，整条连接错位。
        if (!to.binRelay) {
            link.send(Relay.nakFrame(target, "BIN_UNSUP"));
            return;
        }
        if (!to.sendBin("@RFR " + Wire.esc(link.peerId), body)) {
            link.send(Relay.nakFrame(target, "NO_PEER"));
            return;
        }
        relayBytes += body.length;
        // 二进制通道只承载实时流（音频/视频），与文本通道的通话帧一样不占每日额度：
        // 视频几分钟就是几十 MB，一超整通电话就哑掉，桥的上行带宽本身就是上限。
    }

    /** 我是收方：桥搬来的是 A 的一段裸帧，拆出行头交给通话层。 */
    private void onRelayFromBin(Net.Link link, String from, byte[] body) {
        if (from == null || from.isEmpty() || body == null || body.length < 2) return;
        int nl = -1;
        int lim = Math.min(body.length, 256);
        for (int i = 0; i < lim; i++) {
            if (body[i] == '\n') { nl = i; break; }
        }
        if (nl <= 0) return;
        String head;
        try {
            head = new String(body, 0, nl, "UTF-8");
        } catch (Exception e) {
            return;
        }
        int off = nl + 1;
        byte[] payload = new byte[body.length - off];
        System.arraycopy(body, off, payload, 0, payload.length);
        String cmd;
        int sp = head.indexOf(' ');
        if (head.startsWith("@")) cmd = head.substring(1, sp < 0 ? head.length() : sp);
        else cmd = sp < 0 ? head : head.substring(0, sp);
        if ("AUD".equals(cmd)) {
            Call.onAudioBin(payload);
        } else if ("VFR".equals(cmd)) {
            // 桥搬来的视频帧：行头是 `@VFR <seq> <w>x<h>`
            String[] f = head.split(" ");
            if (f.length >= 3) onVideoFrame(parseLong(f[1], -1), dimW(f[2]), dimH(f[2]), payload);
        }
    }

    private static int dimW(String wh) {
        int x = wh == null ? -1 : wh.indexOf('x');
        return x > 0 ? (int) parseLong(wh.substring(0, x), 0) : 0;
    }

    private static int dimH(String wh) {
        int x = wh == null ? -1 : wh.indexOf('x');
        return x > 0 ? (int) parseLong(wh.substring(x + 1), 0) : 0;
    }

    private void handle(Net.Link link, String line) {
        int tab = line.indexOf('\t');
        String cmd = tab < 0 ? line : line.substring(0, tab);
        String rest = tab < 0 ? "" : line.substring(tab + 1);

        if ("MSG".equals(cmd)) {
            Chat.Msg m = Chat.dec(rest);
            if (m != null) onMsg(link, m);
        } else if ("ACK".equals(cmd)) {            onAck(link, rest);
        } else if ("GETF".equals(cmd)) {
            serveFile(link, rest);
        } else if ("FIL".equals(cmd)) {
            onChunk(link, rest);
        } else if ("NOF".equals(cmd)) {
            // 对方明确说「我这儿也没有这张图」：记下来，别每 8 秒再问一次
            String h = rest.trim();
            if (!h.isEmpty()) noFile.add(h);
            log("  ⇐ 对方没有这份媒体 " + h);
        } else if ("AVA".equals(cmd)) {
            onAvatar(link, rest);
        } else if ("AVQ".equals(cmd)) {
            sendMyAvatar(link);
        } else if ("DG".equals(cmd)) {
            // 对方要目录事件：把我知道的、比他新的都给他（D69）。
            // 只传 kind=d——投票和评论走的是扫码入链那条路（Net 同步），
            // 不在长连接上重复搬，否则每次重连都要把整条链背一遍。
            long ts = parseLong(rest.trim(), 0);
            if (store != null) {
                List<Wire.Ev> will = new ArrayList<Wire.Ev>();
                for (Wire.Ev e : store.ledger()) {
                    if (e != null && Wire.KIND_DIR.equals(e.kind) && e.ts > ts) will.add(e);
                }
                // 先报条数，让对端攒够了一次性合并。逐条 merge 会把账本整个文件
                // 重写 n 遍，20 条目录事件就是 20 次全量落盘——纯粹的浪费。
                link.send("DGN\t" + will.size());
                for (Wire.Ev e : will) {
                    if (!link.send("DIR\t" + Wire.enc(e))) break;
                }
            } else {
                link.send("DGN\t0");
            }
        } else if ("DGN".equals(cmd)) {
            dirExpect.put(linkKey(link), Integer.valueOf(parseInt(rest.trim(), 0)));
            dirBuf.put(linkKey(link), new ArrayList<Wire.Ev>());
        } else if ("DIR".equals(cmd)) {
            Wire.Ev e = Wire.dec(rest);
            if (e != null && Wire.KIND_DIR.equals(e.kind) && store != null) {
                String k = linkKey(link);
                List<Wire.Ev> buf = dirBuf.get(k);
                if (buf == null) { buf = new ArrayList<Wire.Ev>(); dirBuf.put(k, buf); }
                buf.add(e);
                Integer exp = dirExpect.get(k);
                int want = exp == null ? 0 : exp.intValue();
                if (buf.size() >= want || want <= 0) {
                    store.mergeLedger(new ArrayList<Wire.Ev>(buf));
                    long top = 0;
                    for (Wire.Ev x : buf) if (x.ts > top) top = x.ts;
                    buf.clear();
                    dirExpect.put(k, Integer.valueOf(0));
                    // 比本地链上那份还旧的，解出来也不会被采纳，干脆不扫
                    if (top > store.dirTs()) {
                        int got = tryApplyDir();
                        if (got > 0) log("  ⇐ 从链上取回通讯录：" + got + " 位好友");
                    }
                }
                // 对方拿到的要是比我新，说明我这份该更新了：标记为脏，下一轮补发
            }
        } else if ("ONLINE".equals(cmd)) {
            onOnline(link, rest);
        } else if (Relay.CMD_HELLO.equals(cmd) || Relay.CMD_HACK.equals(cmd)) {
            onHello(link, false, line);
        } else if ("HAVE".equals(cmd)) {
            serveHistory(link, parseLong(rest.trim(), 0), true);
        } else if ("ALL".equals(cmd)) {
            serveHistory(link, parseLong(rest.trim(), 0), false);
        } else if ("YOU".equals(cmd)) {
            // 换设备之后对方把「我原来叫什么」还给我；只在自己还是占位名时采纳
            String yn;
            try { yn = new String(Base64.decode(rest.trim()), "UTF-8"); } catch (Exception e) { yn = ""; }
            String yv = Chat.cleanNick(yn);
            if (!yv.isEmpty() && Chat.isPlaceholder(myName)) {
                rename(yv);
                log("  ⇐ 对方告诉我以前叫：" + yv);
            }
        } else if ("PING".equals(cmd)) {
            link.send("PONG");
        } else if ("VER".equals(cmd)) {
            // 只读探针：让外面能问出「这台机器跑的是哪次构建」。
            // 老版本不认识这帧，直接丢掉、一声不响——所以「没回 VER」本身就说明是旧版。
            link.send("VER\t" + buildStamp());
        } else if ("PONG".equals(cmd)) {
            // 保活回应，静默
        } else if ("NICK".equals(cmd)) {
            String nm;
            try { nm = new String(Base64.decode(rest.trim()), "UTF-8"); } catch (Exception e) { nm = ""; }
            // 昵称是显示名：同步进好友表，否则「他改了名，我这儿还是旧的」
            if (!nm.isEmpty() && store != null && link.peerId != null && !link.peerId.isEmpty()) {
                Chat.Friend ex = store.friend(link.peerId);
                boolean confirmed = ex != null && ex.pub != null && !ex.pub.isEmpty();
                if (confirmed) {
                    store.upsert(link.peerId, Chat.cleanNick(nm), null, null);
                } else {
                    // 陌生人报昵称只改请求卡片上的名字，绝不因此进好友表
                    Store.Req rq = store.req(link.peerId);
                    if (rq != null) { rq.name = Chat.cleanNick(nm); store.putReq(rq); }
                }
                link.peerName = Chat.cleanNick(nm);
            }
            log("  ⇐ 对方改昵称：" + nm);
        } else if ("MOM".equals(cmd)) {
            Chat.Post p = Chat.decPost(rest);
            if (p != null) onMom(link, p);
        } else if ("MHAVE".equals(cmd)) {
            // 对方报告它已有的朋友圈最大时间戳：把比它新的帖子补发过去
            long ts = parseLong(rest.trim(), 0);
            if (store != null) {
                for (Chat.Post p : store.moments()) {
                    if (p.ts > ts) link.send("MOM\t" + Chat.enc(p));
                }
            }
        } else if ("MALL".equals(cmd)) {
            // 对方一条帖子都没有，把本机全部帖子发过去
            if (store != null) {
                for (Chat.Post p : store.moments()) link.send("MOM\t" + Chat.enc(p));
            }
        } else if ("CALL".equals(cmd)) {
            // 来电：type \t callId
            String[] f = rest.split("\t", -1);
            int type = f.length > 0 ? parseInt(f[0], Call.VOICE) : Call.VOICE;
            String who = f.length > 1 ? f[1] : link.peerId;
            log("  ⇐ 来电 type=" + (type == Call.VIDEO ? "视频" : "语音")
                + " from=" + shortId(who) + " 当前状态=" + Call.state());
            Call.onIncoming(who, type);
        } else if ("CACCEPT".equals(cmd)) {
            log("  ⇐ 对端接听");
            Call.onAccept();
        } else if ("CREJECT".equals(cmd)) {
            String[] f = rest.split("\t", -1);
            log("  ⇐ 对端挂断 why=" + (f.length > 0 ? f[0] : "") + " 状态=" + Call.state());
            Call.onReject(f.length > 0 ? f[0] : "");
        } else if ("AUD".equals(cmd)) {
            Call.onAudio(rest.trim());                 // 老格式：裸 PCM
        } else if ("AULD".equals(cmd)) {
            Call.onAudioUlaw(rest.trim());             // 新格式：μ-law（v0.71+）
        } else if (Relay.CMD_ANNOUNCE.equals(cmd)) {
            onRelayAnnounce(link, rest);
        } else if (Relay.CMD_TO.equals(cmd)) {
            onRelayTo(link, rest);
        } else if (Relay.CMD_FROM.equals(cmd)) {
            onRelayFrom(link, rest);
        } else if (Relay.CMD_NAK.equals(cmd)) {
            onRelayNak(link, rest);
        } else {
            log("  ⇐ 未知帧 " + cmd + " (" + (rest.length() > 40 ? rest.substring(0, 40) + "..." : rest) + ")");
        }
    }

    private void onMsg(Net.Link link, Chat.Msg m) {
        if (!myId.equals(m.to)) return;                      // 不是发给我的
        // 只收「已确认的好友」发来的消息。没有这条闸，任何人拨到我的地址
        // 就能往我的存储里塞内容——扫码确认那一步也就白设了。
        Chat.Friend fr = store == null ? null : store.friend(link.peerId);
        if (fr == null || fr.pub == null || fr.pub.isEmpty()) {
            Chat.Friend byId = store == null ? null : store.friend(m.from);
            if (byId == null || byId.pub == null || byId.pub.isEmpty()) {
                log("  ⇐ 丢弃非好友发来的消息 from=" + shortId(m.from));
                return;
            }
        }
        boolean mine = myId.equals(m.from);
        boolean fromPeer = !mine && Crypto.idFromPub(link.peerPub).equals(m.from);
        if (!mine && !fromPeer) return;
        if (!Chat.verify(m, mine ? myPub : link.peerPub)) {
            log("  ⇐ 收到验签失败的消息，丢弃");
            return;
        }
        if (!seenMsg.add(m.id)) return;                       // 去重
        if (!mine) link.send("ACK\t" + m.id);                 // 不是自己的才回 ACK
        else store.ack(m.id);                                 // 他手里有这条 = 当时确实送达了
        String who = mine ? "我" : (link.peerName.isEmpty() ? shortId(m.from) : link.peerName);
        log("  ⇐ " + who + " [" + time(m.ts) + "]: " + Chat.logPreview(m));
        if (store != null) store.appendMessage(link.peerId, m);
        // 带图的先要图：消息本身只有 32 位哈希，像素走 GETF/FIL 另一条路
        if (m.hasMedia() && media != null && !media.has(m.mh) && !noFile.contains(m.mh)) {
            link.send("GETF\t" + m.mh + "\t0");
        }
        Listener l = listener;
        if (l != null) l.onMessage(link.peerId, who, Chat.preview(m), m.ts, mine);
    }

    /** 收到 ACK：这条我发的消息确实到了对方手里。落盘，重启后仍显示已送达。 */
    private void onAck(Net.Link link, String rest) {
        String id = rest.trim();
        if (id.isEmpty() || store == null) return;
        store.ack(id);
        log("  ⇐ ACK " + shortId(id) + "（已送达）");
    }

    /** 收到朋友圈帖子：验签 + 存 + 回显。 */
    /**
     * 换设备恢复（D68）：把对方缺的消息补给他。
     *
     * `ALL <ts>` 要整段会话（两个方向）——他自己的聊天记录也在发给他的这一半里；
     * `HAVE <ts>` 只要我发出去的那一半。只发能传输的：本地提示（通话记录）没有签名，
     * 发过去对方必然验签失败、白占带宽。
     */
    private void serveHistory(Net.Link link, long since, boolean onlyMine) {
        if (store == null || link == null || link.closed) return;
        int n = 0;
        for (Chat.Msg m : store.messages(link.peerId)) {
            if (m.ts <= since) continue;
            if (onlyMine && !myId.equals(m.from)) continue;
            if (!Chat.transmittable(m)) continue;
            if (!link.send("MSG\t" + Chat.enc(m))) break;
            n++;
        }
        log("  ⇒ 补发历史 " + n + " 条给 " + shortId(link.peerId)
                + "（" + (onlyMine ? "只要我发的" : "整段会话") + "，since=" + since + "）");
    }

    private void onMom(Net.Link link, Chat.Post p) {
        boolean mine = myId.equals(p.author);
        if (!mine && !link.peerId.equals(p.author)) return;
        if (!Chat.verify(p, mine ? myPub : link.peerPub)) {
            log("  ⇐ 朋友圈验签失败，丢弃");
            return;
        }
        // 未确认的人发的帖子也不收（与安卓端同一条闸）
        Chat.Friend pf = store == null ? null : store.friend(link.peerId);
        if (pf == null || pf.pub == null || pf.pub.isEmpty()) {
            log("  ⇐ 丢弃非好友发的帖子 from=" + shortId(p.author));
            return;
        }
        if (store != null && store.addPost(p)) {
            log("  ⇐ 朋友圈：" + (p.name.isEmpty() ? shortId(p.author) : p.name) + "：" + p.text
                    + (p.mediaCount() > 0 ? "（" + p.mediaCount() + " 张图）" : ""));
        }
        // 帖子到了只是「文字到了」：图还在一张一张要。开场并发要 3 张，
        // 之后每收齐一张再要下一张（askNextPostImage），否则九宫格永远只亮前 3 格。
        if (media != null && p.mediaCount() > 0) {
            int asked = 0;
            for (int i = 0; i < p.mediaCount() && asked < 3; i++) {
                String h = p.hashAt(i);
                if (h.isEmpty() || media.has(h) || noFile.contains(h)) continue;
                if (link.send("GETF\t" + h + "\t0")) asked++;
            }
        }
    }

    private void onOnline(Net.Link link, String rest) {
        String[] f = rest.split("\t", -1);
        if (f.length < 3) return;
        long ts = parseLong(f[0], 0);
        String addr = Wire.unesc(f[1]);
        String sig = f[2];
        if (addr.isEmpty()) return;
        if (!Delivery.fresh(ts, System.currentTimeMillis())) return;
        String signerId = Crypto.idFromPub(link.peerPub);
        if (signerId.isEmpty()) return;
        if (!Crypto.verify(link.peerPub, Delivery.onlineCanon(signerId, ts, addr), sig)) {
            log("  ⇐ ONLINE 验签失败，丢弃");
            return;
        }
        StringBuilder extra = new StringBuilder();
        if (f.length >= 5) {
            for (String a : Wire.unesc(f[4]).split(",", -1)) {
                if (!a.trim().isEmpty()) extra.append(a.trim()).append(" ");
            }
        }
        log("  ⇐ 对方在线：主地址 " + addr + (extra.length() > 0 ? " 其它=" + extra : ""));
    }

    // ================================================================ 桥转发（§17.14）

    /** 收到桥宣告（RRY）：对端告诉我「我入站可达、愿意当桥」。验签后记下。 */
    private void onRelayAnnounce(Net.Link link, String rest) {
        Relay.Frame f = Relay.parse(Relay.CMD_ANNOUNCE + "\t" + rest);
        if (f == null || !f.relayId.equals(link.peerId)) return;
        if (!Delivery.fresh(f.ts, System.currentTimeMillis())) return;
        if (link.peerPub.isEmpty()) return;
        if (!Crypto.verify(link.peerPub, Relay.announceCanon(f.relayId, f.ts), f.sig)) {
            log("  ⇐ RRY 验签失败，丢弃");
            return;
        }
        log("  ⇐ 桥宣告：peer=" + shortId(f.relayId) + " 入站可达");
        relayPeers.add(link.peerId);
    }

    /** 收到转发请求（RTO）：有人要我把它的一条帧转给 target。我是桥。 */
    private void onRelayTo(Net.Link link, String rest) {
        Relay.Frame f = Relay.parse(Relay.CMD_TO + "\t" + rest);
        if (f == null || f.target.isEmpty() || f.payload.isEmpty()) return;
        // 我这个"桥"此刻不算入站可达：RNAK 要带 target，发送方才知道是哪条失败
        if (!relayReady) { link.send(Relay.nakFrame(f.target, "NOT_RELAY")); return; }
        if (f.target.equals(myId) || f.target.equals(link.peerId)) return;
        // 当日额度（信令 ≤50MB/天）
        if (System.currentTimeMillis() - relayDayStart > 86400000L) {
            relayDayStart = System.currentTimeMillis();
            relayDailyUsed = 0;
        }
        // 通话帧（CALL/AUD/VFR…）不占额度：视频几分钟就能吃掉 50MB/天，一超整通
        // 电话就哑掉。这类帧只在自愿当桥的节点上转发，桥的上行带宽本身就是上限。
        boolean isCall = isCallFrame(f.payload);
        if (!isCall && relayDailyUsed >= Wire.DAILY_CAP) {
            link.send(Relay.nakFrame(f.target, "QUOTA"));
            return;
        }
        // 媒体帧需要媒体转发开关
        if (isMediaFrame(f.payload) && !mediaRelayOn) {
            link.send(Relay.nakFrame(f.target, "NO_MEDIA"));
            return;
        }
        Net.Link to = linkByPeer(f.target);
        if (to == null) {
            link.send(Relay.nakFrame(f.target, "NO_PEER"));
            return;
        }
        // 第 3 段带上发送方公钥（v0.98）：接收方可能只有 ID、没有公钥，
        // 没有它就无法验签、ACK 也回不去（表现为「对方收到了，我这边一直发送中」）。
        if (!to.send(Relay.fromFrame(link.peerId, f.payload, link.peerPub))) {
            link.send(Relay.nakFrame(f.target, "NO_PEER"));
            return;
        }
        long n = f.payload.length();
        relayBytes += n;
        if (!isCall) relayDailyUsed += n;      // 通话帧只记总量，不占每日额度
        log("  ⇒ 转发 " + n + "B 给 " + shortId(f.target) + "（累计 " + relayBytes + "B）");
    }

    /** 这条 payload 是不是通话帧（实时流，不计量额度） */
    private static boolean isCallFrame(String payload) {
        if (payload == null) return false;
        int tab = payload.indexOf('\t');
        String cmd = tab < 0 ? payload : payload.substring(0, tab);
        return "CALL".equals(cmd) || "CACCEPT".equals(cmd) || "CREJECT".equals(cmd)
                || "AUD".equals(cmd) || "AULD".equals(cmd) || "VFR".equals(cmd);
    }

    /** 收到转发数据（RFR）：桥转给我一条来自 from 的帧。我是接收方 B。 */
    private void onRelayFrom(Net.Link link, String rest) {
        Relay.Frame f = Relay.parse(Relay.CMD_FROM + "\t" + rest);
        if (f == null || f.from.isEmpty() || f.payload.isEmpty()) return;
        // PC 节点不维护好友表，这里只处理能独立验签的消息帧
        int tab = f.payload.indexOf('\t');
        String cmd = tab < 0 ? f.payload : f.payload.substring(0, tab);
        String prest = tab < 0 ? "" : f.payload.substring(tab + 1);
        // 好友请求要先处理：它的意义就是「我还没有对方公钥」，
        // 任何基于「已认识」的过滤都会把它挡在门外。
        if (Relay.CMD_HELLO.equals(cmd) || Relay.CMD_HACK.equals(cmd)) {
            onHello(link, true, f.payload);
            return;
        }
        if ("MSG".equals(cmd)) {
            Chat.Msg m = Chat.dec(prest);
            if (m == null) return;
            if (!f.from.equals(m.from) || !myId.equals(m.to)) return;
            // 桥转来的消息同样只认「已确认的好友」：加好友是双向确认的，
            // 没确认过的人不能借桥往我这里塞内容。
            Chat.Friend fr = store == null ? null : store.friend(f.from);
            if (fr == null || fr.pub == null || fr.pub.isEmpty()) {
                // 好友是「扫码只落了 ID」、公钥还没换过手（v0.98）：用桥捎来的公钥
                // 自证后补进好友表，否则这条消息（很可能就是个 ACK）会被白白丢掉，
                // 对方那边永远停在「发送中」。
                String pub = f.fromPub == null ? "" : f.fromPub.trim();
                if (fr != null && !pub.isEmpty() && f.from.equals(Crypto.idFromPub(pub))) {
                    fr.pub = pub;
                    store.upsert(fr.id, fr.name, pub, fr.addr);
                    log("  ⇐ 补公钥（经桥）" + shortId(f.from));
                } else {
                    log("  ⇐ 桥转来非好友消息，丢弃 " + shortId(f.from));
                    return;
                }
            }
            // 验签是「这条确实是这个人写的」的唯一凭据，桥只是邮差。
            // 不验就收 = 恶意桥可以给我塞任何人「说」的任何话；直连路径（onMsg）一直有这道闸。
            // 必须在去重之前验：否则验签失败的消息占着去重表，对方修好公钥重发就被误丢。
            if (!Chat.verify(m, fr.pub)) {
                log("  ⇐ 经桥消息验签失败，丢弃 " + shortId(f.from) + " id=" + m.id);
                return;
            }
            if (!seenMsg.add(m.id)) return;
            // 先落盘再回 ACK：ACK 的含义是「我收下了」，没写进账本就回执等于骗对方别再发。
            // 这里以前既不验签也不落盘，只回 ACK —— 经桥来的消息永久丢失，界面却显示「已送达」。
            if (store != null) store.appendMessage(f.from, m);
            link.send(Relay.toFrame(f.from, "ACK\t" + m.id));
            log("  ⇐ " + shortId(f.from) + "（经桥）[" + time(m.ts) + "]: " + Chat.logPreview(m));
        } else if ("ACK".equals(cmd)) {
            // 经桥回来的 ACK 和直连的一样，都必须落进 Store，否则 PC 这边
            // 发出去的消息永远停在「发送中」——安卓端早就修了这一路，
            // PC 这边原来只打了个日志（v0.98 补齐，两端同构）。
            String ackId = prest.trim();
            if (store != null && !ackId.isEmpty()) store.ack(ackId);
            log("  ⇐ ACK（经桥）" + ackId);
        }
    }

    /** 收到转发失败（RNAK）。 */
    private void onRelayNak(Net.Link link, String rest) {
        Relay.Frame f = Relay.parse(Relay.CMD_NAK + "\t" + rest);
        if (f == null) return;
        log("  ⇐ RNAK target=" + shortId(f.target) + " reason=" + f.reason);
        // PC 端不需要在这里回滚状态：Store.messages() 每次按「有 ACK 才算已送达」重新推导，
        // 界面上永远不会出现「写进 socket 就当发送成功」的假象（手机端才会，已在 Comm 里修）。
        // 但把话说清楚：这条没送到，别让人以为已经发出去了。
        if ("NO_PEER".equals(f.reason)) {
            log("  ⇐ 桥这边够不到 " + shortId(f.target) + "：对方没连在桥上，消息等他上线再发");
        }
    }

    // ================================================================ 好友请求（HELLO / HACK）

    /** 等对方点「同意」的时长：人要走过去点一下，给足但不无限等 */
    private static final long HELLO_WAIT_MS = 15_000L;
    /** 拒绝之后这段时间内，同一人再发请求不再打扰 */
    private static final long REQ_MUTE_MS = 30 * 60_000L;

    /** 我这一端构造的 HELLO / HACK（含签名） */
    private String helloFrame(String state, boolean ack) {
        if (seed == null || myId == null || myPub == null) return "";
        long ts = System.currentTimeMillis();
        String sig = Crypto.sign(seed, Relay.helloCanon(myId, ts));
        if (sig.isEmpty()) return "";
        String nick = Base64.encodeUrl((myName == null ? "" : myName)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        if (ack) return Relay.hackPayload(myId, myPub, nick, Wire.genesis16(), state, ts, sig);
        return Relay.helloPayload(myId, myPub, nick, Wire.genesis16(), ts, sig);
    }

    private boolean sendHelloOnLink(Net.Link l, String state, boolean ack) {
        String f = helloFrame(state, ack);
        if (f.isEmpty() || l == null || l.closed) return false;
        l.send(f);
        return true;
    }

    /** 经所有活着的桥同时投递：我不知道目标连在哪一台，全发一遍，谁送到算谁 */
    private int sendHelloViaBridges(String peer, String state, boolean ack) {
        String f = helloFrame(state, ack);
        if (f.isEmpty()) return 0;
        String to = Relay.toFrame(peer, f);
        java.util.List<String> bs;
        synchronized (relayPeers) {
            bs = new ArrayList<String>(relayPeers);
        }
        int sent = 0;
        for (String bid : bs) {
            if (bid == null || bid.isEmpty() || bid.equals(peer) || bid.equals(myId)) continue;
            Net.Link bl = linkByPeer(bid);
            if (bl == null) continue;
            if (bl.send(to)) sent++;
        }
        if (sent > 0) log("  ⇒ 好友请求经 " + sent + " 台桥 → " + shortId(peer));
        return sent;
    }

    private void replyHello(Net.Link via, boolean viaBridge, String peer, String state) {
        if (via == null) return;
        String f = helloFrame(state, true);
        if (f.isEmpty()) return;
        if (viaBridge) via.send(Relay.toFrame(peer, f));
        else via.send(f);
    }

    /** 校验：创世一致 + ID 自证（ID == 公钥哈希）+ 时间戳新鲜 + 签名对得上 */
    private String checkHello(Relay.Hello h) {
        if (h.id.isEmpty() || h.pub.isEmpty()) return "缺字段";
        if (!h.gen16.isEmpty() && !Wire.genesis16().equals(h.gen16)) return "不是同一个网络";
        String realId = Crypto.idFromPub(h.pub);
        if (realId.isEmpty() || !realId.equals(h.id)) return "ID 与公钥不匹配";
        if (!Delivery.fresh(h.ts, System.currentTimeMillis())) return "时间戳过期";
        if (!Crypto.verify(h.pub, Relay.helloCanon(h.id, h.ts), h.sig)) return "签名不对";
        return null;
    }

    private void onHello(Net.Link via, boolean viaBridge, String payload) {
        Relay.Hello h = Relay.parseHello(payload);
        if (h == null || store == null || myId == null) return;
        if (h.id.equals(myId)) return;
        String bad = checkHello(h);
        if (bad != null) {
            log("  ⇐ 好友请求被拒：" + bad + " id=" + shortId(h.id));
            return;
        }
        String nm = Chat.cleanNick(h.nick());
        if (h.ack) {
            onHelloAck(h, nm);
            return;
        }
        Chat.Friend f = store.friend(h.id);
        if (f != null && f.pub != null && !f.pub.isEmpty()) {
            f.pub = h.pub;
            if ((f.name == null || f.name.isEmpty()) && !nm.isEmpty()) f.name = nm;
            store.upsert(f.id, f.name, f.pub, f.addr);
            replyHello(via, viaBridge, h.id, Relay.ST_OK);
            log("  ⇒ 已经是好友，直接回 ok：" + shortId(h.id));
            return;
        }
        Store.Req old = store.req(h.id);
        long now = System.currentTimeMillis();
        if (old != null && old.state == Store.Req.NO && now - old.ts < REQ_MUTE_MS) {
            replyHello(via, viaBridge, h.id, Relay.ST_NO);
            return;
        }
        if (old != null && old.state == Store.Req.PENDING && old.dir == Store.Req.IN
                && now - old.ts < 10_000L) {
            old.ts = now;
            if (old.pub == null || old.pub.isEmpty()) old.pub = h.pub;
            store.putReq(old);
            replyHello(via, viaBridge, h.id, Relay.ST_WAIT);
            return;
        }
        Store.Req r = new Store.Req();
        r.id = h.id;
        r.name = nm.isEmpty() ? ("用户" + h.id.substring(0, Math.min(4, h.id.length()))) : nm;
        r.pub = h.pub;
        r.dir = Store.Req.IN;
        r.state = Store.Req.PENDING;
        r.ts = now;
        store.putReq(r);
        log("  ⇐ 收到好友请求 " + shortId(h.id) + " " + r.name
                + "（经桥=" + viaBridge + "）→ 用 accept " + shortId(h.id) + " 同意");
        replyHello(via, viaBridge, h.id, Relay.ST_WAIT);
    }

    private void onHelloAck(Relay.Hello h, String nm) {
        long now = System.currentTimeMillis();
        Store.Req r = store.req(h.id);
        if (Relay.ST_OK.equals(h.state)) {
            Chat.Friend f = store.friend(h.id);
            if (f == null) f = new Chat.Friend();
            f.id = h.id;
            f.pub = h.pub;
            if (!nm.isEmpty() && (f.name == null || f.name.isEmpty())) f.name = nm;
            if (f.name == null || f.name.isEmpty()) {
                f.name = "用户" + h.id.substring(0, Math.min(4, h.id.length()));
            }
            store.upsert(f.id, f.name, f.pub, f.addr);
            if (r != null && r.addrs != null && !r.addrs.isEmpty()) {
                store.addAddrs(h.id, java.util.Arrays.asList(r.addrs.split(",")));
            }
            store.removeReq(h.id);
            log("  ⇒ 好友请求已同意：" + shortId(h.id) + " " + f.name);
            return;
        }
        if (Relay.ST_NO.equals(h.state)) {
            if (r == null) {
                r = new Store.Req();
                r.id = h.id;
                r.dir = Store.Req.OUT;
                if (!nm.isEmpty()) r.name = nm;
            }
            r.state = Store.Req.NO;
            r.ts = now;
            r.pub = h.pub;
            store.putReq(r);
            log("  ⇒ 好友请求被拒绝：" + shortId(h.id));
            return;
        }
        if (r == null) {
            r = new Store.Req();
            r.id = h.id;
            r.dir = Store.Req.OUT;
            if (!nm.isEmpty()) r.name = nm;
        }
        r.state = Store.Req.PENDING;
        r.ts = now;
        r.pub = h.pub;
        store.putReq(r);
    }

    /** 等对方答复：返回 Store.Req.OK / NO / -1 */
    private int waitHelloAck(String id, long ms) {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            Chat.Friend f = store.friend(id);
            if (f != null && f.pub != null && !f.pub.isEmpty()) return Store.Req.OK;
            Store.Req r = store.req(id);
            if (r != null && r.dir == Store.Req.OUT && r.state == Store.Req.NO) return Store.Req.NO;
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                break;
            }
        }
        Chat.Friend f = store.friend(id);
        if (f != null && f.pub != null && !f.pub.isEmpty()) return Store.Req.OK;
        return -1;
    }

    /** 同意某人的好友请求（网页 / 命令行都走这里） */
    public synchronized String acceptRequest(String id) {
        Store.Req r = store.reqByPrefix(id);
        if (r == null) return "没有这条请求";
        id = r.id;                       // 允许只打前 8 位

        Chat.Friend f = store.friend(id);
        if (f == null) f = new Chat.Friend();
        f.id = id;
        f.pub = r.pub;
        if (f.name == null || f.name.isEmpty()) f.name = r.name;
        store.upsert(f.id, f.name, f.pub, f.addr);
        if (r.addrs != null && !r.addrs.isEmpty()) {
            store.addAddrs(id, java.util.Arrays.asList(r.addrs.split(",")));
        }
        store.removeReq(id);
        Net.Link l = linkByPeer(id);
        if (!sendHelloOnLink(l, Relay.ST_OK, true)) {
            sendHelloViaBridges(id, Relay.ST_OK, true);
        }
        log("  ⇒ 已同意好友请求 " + shortId(id) + " " + f.name);
        return "已同意 " + (f.name == null || f.name.isEmpty() ? shortId(id) : f.name);
    }

    /** 拒绝某人的好友请求 */
    public synchronized String rejectRequest(String id) {
        Store.Req r = store.reqByPrefix(id);
        if (r == null) return "没有这条请求";
        id = r.id;                       // 允许只打前 8 位

        r.state = Store.Req.NO;
        r.ts = System.currentTimeMillis();
        store.putReq(r);
        Net.Link l = linkByPeer(id);
        if (!sendHelloOnLink(l, Relay.ST_NO, true)) {
            sendHelloViaBridges(id, Relay.ST_NO, true);
        }
        log("  ⇒ 已拒绝好友请求 " + shortId(id));
        return "已拒绝 " + shortId(id);
    }

    /** 命令行列出好友请求（网页里也有同样的列表） */
    public void printRequests() {
        if (store == null) { log("账号还没准备好"); return; }
        List<Store.Req> in = store.reqsWaiting();
        List<Store.Req> out = store.reqsSent();
        if (in.isEmpty() && out.isEmpty()) {
            log("没有待处理的好友请求");
            return;
        }
        for (Store.Req r : in) {
            log("  待我同意：" + shortId(r.id) + " " + r.name
                    + "  → accept " + r.id.substring(0, Math.min(6, r.id.length())));
        }
        for (Store.Req r : out) {
            log("  等对方同意：" + shortId(r.id) + " " + r.name);
        }
    }

    /** 查一条「对端连接」：先查多好友连接表，再查当前 peer。 */
    private Net.Link linkByPeer(String peerId) {
        Net.Link l = links.get(peerId);
        if (l != null && !l.closed) return l;
        Net.Link cur = peer;
        if (cur != null && !cur.closed && cur.peerId.equals(peerId)) return cur;
        return null;
    }

    private static boolean isMediaFrame(String payload) {
        if (payload == null) return false;
        int tab = payload.indexOf('\t');
        String cmd = tab < 0 ? payload : payload.substring(0, tab);
        return "GETF".equals(cmd) || "FIL".equals(cmd) || "NOF".equals(cmd);
    }

    /** 发桥宣告帧。 */
    private void sendRelayAnnounce(Net.Link l) {
        if (!relayReady || l == null || l.closed) return;
        long ts = System.currentTimeMillis();
        String sig = Crypto.sign(seed, Relay.announceCanon(myId, ts));
        if (sig.isEmpty()) return;
        l.send(Relay.announceFrame(myId, ts, sig));
        log("  ⇒ 桥宣告（RRY）：我入站可达");
    }

    // —— ONLINE 通告 ——
    private void sendOnline(Net.Link link) {
        String v6 = Net.globalV6();
        String v4 = Net.localIp();
        String addr = publicAddress();
        if (addr.isEmpty()) addr = (v6 != null) ? v6 : (v4.startsWith("127.") ? "" : v4);
        if (addr.isEmpty()) addr = link.myAddr.isEmpty() ? v4 : link.myAddr;
        long ts = System.currentTimeMillis();
        String canon = Delivery.onlineCanon(myId, ts, addr);
        String sig = Crypto.sign(seed, canon);
        String alts = "";
        for (String ip : Net.localIps()) {
            if (ip.equals(addr)) continue;
            alts += (alts.isEmpty() ? "" : ",") + ip;
        }
        String frame = "ONLINE\t" + ts + "\t" + Wire.esc(addr) + "\t" + sig
                + (alts.isEmpty() ? "" : "\t" + Wire.esc(alts));
        link.send(frame);
        log("  ⇒ ONLINE " + addr + (alts.isEmpty() ? "" : " 其它=" + alts));
    }

    // —— 主动拨号 ——
    public void dial(String hostPort) {
        String host = hostPort;
        int p = port;
        if (hostPort.contains(":")) {
            // v6 用 [ ] 包裹，v4 用 host:port
            if (hostPort.startsWith("[")) {
                int close = hostPort.indexOf(']');
                host = hostPort.substring(1, close);
                String tail = hostPort.substring(close + 1);
                if (tail.startsWith(":")) p = parseInt(tail.substring(1), port);
            } else {
                int idx = hostPort.lastIndexOf(':');
                host = hostPort.substring(0, idx);
                p = parseInt(hostPort.substring(idx + 1), port);
            }
        }
        log("拨号 " + host + ":" + p + " ...");
        Net.Open o = Net.openChat2(host, p, myId, myPub, myName, 8000);
        if (o.link == null) {
            log("拨号失败：" + o.reason + " (kind=" + o.kind + ")");
            return;
        }
        onNewLink(o.link);
    }

    // —— 发消息 ——
    /** 命令行用：发给当前对端（peer）。 */
    public void say(String text) {
        Net.Link link = peer;
        if (link == null || link.closed) {
            log("没有已连接的对端，先 dial");
            return;
        }
        sayTo(link.peerId, text);
    }

    /**
     * 发给指定好友。参考手机端 Comm.send(peer, m)：
     * 签名 → 落盘（ST_STORED）→ 找连接，有就发（ST_SENT）；没有就按好友地址主动拨号，连上发；
     * 都不行消息留在盘里，等对方上线补发。
     */
    public boolean sayTo(String peerId, String text) {
        if (peerId == null || peerId.isEmpty() || text == null || text.trim().isEmpty()) return false;
        if (store != null) {
            // 命令行常只打 8 位前缀：先归一成完整 ID，否则下面一律判「不是好友」
            Chat.Friend byPre = store.friendByPrefix(peerId);
            if (byPre != null) peerId = byPre.id;
            Chat.Friend f0 = store.friend(peerId);
            boolean ok = f0 != null && f0.pub != null && !f0.pub.isEmpty();
            if (!ok) {
                // 不是好友就不该发：对方那边会当陌生人丢掉，我这边还会落一条永远发不出去的记录
                Store.Req rq = store.reqByPrefix(peerId);
                log("  ⇒ " + shortId(peerId) + " 还不是好友"
                        + (rq != null ? "（请求等人点同意：" + rq.name + "）" : "（先 add 扫码发请求）"));
                return false;
            }
        }
        Chat.Msg m = Chat.make(myId, peerId, Chat.TEXT, text.trim(), "", 0, 0, System.currentTimeMillis());
        m.sig = Crypto.sign(seed, Chat.canon(m));
        if (m.sig.isEmpty()) {
            log("  ⇒ 签名失败，消息未发出");
            return false;
        }
        m.out = true;
        m.state = Chat.Msg.ST_STORED;
        if (store != null) store.appendMessage(peerId, m);
        return sendMsg(peerId, m);
    }

    /** 把一条已签好名、已落盘的消息发给 peerId（有连接直接发，没连接拨号）。 */
    private boolean sendMsg(String peerId, Chat.Msg m) {
        Net.Link l = linkByPeer(peerId);
        if (l != null && !l.closed) {
            if (l.send("MSG\t" + Chat.enc(m))) {
                m.state = Chat.Msg.ST_SENT;
                m.sentAt = System.currentTimeMillis();
                sentAtById.put(m.id, Long.valueOf(m.sentAt));
                log("  ⇒ 我 [" + time(m.ts) + "] → " + shortId(peerId) + ": " + Chat.logPreview(m));
                Listener ln = listener;
                if (ln != null) ln.onMessage(peerId, "我", Chat.preview(m), m.ts, true);
                return true;
            }
            log("  ⇒ 发送失败（连接已断）");
        }
        // 没连着：按好友候选地址拨号，连上就发
        if (store != null) {
            Chat.Friend f = store.friend(peerId);
            if (f != null) {
                for (String hp : dialCandidates(f)) {
                    if (dialAndSend(hp, peerId, m)) return true;
                }
            }
        }
        // 直连不通 → 经桥转发。桥只搬字节，端到端签名在接收方照常校验，
        // 所以「经桥」不改变任何安全性质（和手机端 D44/D46 一致）。
        if (relayMsg(peerId, m)) return true;
        log("  ⇒ 消息已暂存（" + shortId(peerId) + " 不在线），待其上线补发");
        return false;
    }

    /** 把一条消息交给所有活着的桥（我不知道对方连在哪一台，全发一遍） */
    private boolean relayMsg(String peerId, Chat.Msg m) {
        String to = Relay.toFrame(peerId, "MSG\t" + Chat.enc(m));
        java.util.List<String> bs;
        synchronized (relayPeers) {
            bs = new ArrayList<String>(relayPeers);
        }
        int sent = 0;
        for (String bid : bs) {
            if (bid == null || bid.isEmpty() || bid.equals(peerId) || bid.equals(myId)) continue;
            Net.Link bl = linkByPeer(bid);
            if (bl == null) continue;
            if (bl.send(to)) sent++;
        }
        if (sent == 0) return false;
        m.state = Chat.Msg.ST_SENT;
        m.sentAt = System.currentTimeMillis();
        sentAtById.put(m.id, Long.valueOf(m.sentAt));
        log("  ⇒ 经 " + sent + " 台桥发往 " + shortId(peerId) + ": " + Chat.logPreview(m));
        return true;
    }

    /** 好友的候选地址（规则同手机端 Dial：v6 优先 → 公网 v4 → 私网 v4，保证不丢）。 */
    private List<String> dialCandidates(Chat.Friend f) {
        List<String> raw = new ArrayList<String>();
        if (f.addr != null && !f.addr.isEmpty()) raw.add(f.addr);
        if (f.addrs != null) for (String a : f.addrs) if (a != null && !a.isEmpty() && !raw.contains(a)) raw.add(a);
        // DHT 里登记的地址可能比他手机里记着的更新（他刚换了网络）。
        if (dht != null && dht.isRunning()) {
            for (String a : dhtLookup(f.id)) if (!raw.contains(a)) raw.add(a);
        }
        boolean prefer = Dial.preferV6(Net.globalV6() != null, v6OkAt, v6FailAt, System.currentTimeMillis());
        return Dial.order(raw, Net.localIp(), Net.globalV6() != null, prefer);
    }

    /** 拨一个地址，连上后把待发消息发出去。 */
    private boolean dialAndSend(String hostPort, String peerId, Chat.Msg m) {
        String host = hostPort;
        int p = port;
        if (hostPort.contains(":")) {
            if (hostPort.startsWith("[")) {
                int close = hostPort.indexOf(']');
                host = hostPort.substring(1, close);
                String tail = hostPort.substring(close + 1);
                if (tail.startsWith(":")) p = parseInt(tail.substring(1), port);
            } else {
                int idx = hostPort.lastIndexOf(':');
                host = hostPort.substring(0, idx);
                p = parseInt(hostPort.substring(idx + 1), port);
            }
        }
        log("拨号 " + host + ":" + p + "（给 " + shortId(peerId) + " 发消息）...");
        Net.Open o = Net.openChat2(host, p, myId, myPub, myName, 8000);
        // v6 成败要记：失败就在 10 分钟内把它排到公网 v4 之后（与手机端同一规则）
        if (Net.isV6(host)) {
            if (o.link == null) v6FailAt = System.currentTimeMillis();
            else v6OkAt = System.currentTimeMillis();
        }
        if (o.link == null) {
            log("  拨号失败：" + o.reason);
            return false;
        }
        onNewLink(o.link);
        Net.Link l = linkByPeer(peerId);
        if (l == null || l.closed) return false;
        if (l.send("MSG\t" + Chat.enc(m))) {
            m.state = Chat.Msg.ST_SENT;
            m.sentAt = System.currentTimeMillis();
            sentAtById.put(m.id, Long.valueOf(m.sentAt));
            log("  ⇒ 我 [" + time(m.ts) + "] → " + shortId(peerId) + ": " + Chat.logPreview(m));
            Listener ln = listener;
            if (ln != null) ln.onMessage(peerId, "我", Chat.preview(m), m.ts, true);
            return true;
        }
        return false;
    }

    /** 好友是否在线（有活连接）。 */
    public boolean online(String peerId) {
        Net.Link l = linkByPeer(peerId);
        return l != null && !l.closed;
    }

    /** 发一条纯文字朋友圈。 */
    public Chat.Post post(String text) {
        return post(text, null);
    }

    /**
     * 发一条朋友圈，可带 0~9 张图（与手机端 Comm.post 同语义）。
     *
     * 图先落进媒体库拿到哈希，帖子只带哈希；像素由对方按 GETF/FIL 来取。
     * 广播给**所有**活着的连接，而不是只发给当前对端——只发一个人，
     * 其他好友就永远看不到这条（手机端踩过这个坑）。
     */
    public Chat.Post post(String text, List<File> images) {
        String t = text == null ? "" : text.trim();
        List<String> hs = new ArrayList<String>();
        List<Long> ss = new ArrayList<Long>();
        if (images != null && media != null) {
            for (File f : images) {
                if (f == null || !f.isFile()) continue;
                if (hs.size() >= Chat.MAX_POST_IMAGES) break;
                if (f.length() <= 0 || f.length() > Chat.MAX_IMAGE) continue;
                String h = media.put(f);
                if (h.isEmpty()) continue;
                hs.add(h);
                ss.add(media.size(h));
            }
        }
        if (t.isEmpty() && hs.isEmpty()) {
            log("  ⇒ 朋友圈内容不能为空");
            return null;
        }
        Chat.Post p = Chat.makePost(myId, myName, t, hs, ss, System.currentTimeMillis());
        p.sig = Crypto.sign(seed, Chat.canon(p));
        if (p.sig.isEmpty()) return null;
        if (store != null) store.addPost(p);
        broadcast("MOM\t" + Chat.enc(p));
        log("  ⇒ 朋友圈：" + t + (hs.isEmpty() ? "" : "（" + hs.size() + " 张图）"));
        return p;
    }

    /**
     * 用「已经在媒体库里的哈希」发帖（网页上传流程：先一张张传，再带着哈希发）。
     *
     * 与 post(text, files) 的区别只有入口：那边收文件，这边收哈希。
     * 哈希必须能在本地库里查到——查不到的丢掉，否则帖子会引用一份
     * 自己都没有的图，好友来要时只能回 NOF。
     */
    public Chat.Post postWithHashes(String text, List<String> hashes) {
        String t = text == null ? "" : text.trim();
        List<String> hs = new ArrayList<String>();
        List<Long> ss = new ArrayList<Long>();
        if (hashes != null && media != null) {
            for (String h : hashes) {
                if (h == null || h.isEmpty() || hs.size() >= Chat.MAX_POST_IMAGES) continue;
                if (!media.has(h)) continue;
                if (hs.contains(h)) continue;
                hs.add(h);
                ss.add(media.size(h));
            }
        }
        if (t.isEmpty() && hs.isEmpty()) return null;
        Chat.Post p = Chat.makePost(myId, myName, t, hs, ss, System.currentTimeMillis());
        p.sig = Crypto.sign(seed, Chat.canon(p));
        if (p.sig.isEmpty()) return null;
        if (store != null) store.addPost(p);
        broadcast("MOM\t" + Chat.enc(p));
        log("  ⇒ 朋友圈：" + t + (hs.isEmpty() ? "" : "（" + hs.size() + " 张图）"));
        return p;
    }

    /** 群发一帧给所有活着的连接（手机端 broadcast 同语义） */    private void broadcast(String frame) {
        for (Net.Link l : new ArrayList<Net.Link>(links.values())) {
            if (l != null && !l.closed) l.send(frame);
        }
        Net.Link cur = peer;
        if (cur != null && !cur.closed && !links.containsKey(cur.peerId)) cur.send(frame);
    }

    // ================================================================ 媒体（GETF/FIL）

    /**
     * 有人向我要一块媒体。
     *
     * 每次都现读 64 KB，不整块进内存——一张 100 MB 的视频也只需要一块的缓冲。
     * 没有文件就回 NOF：这句「我也没有」比沉默有用，对方会停止一遍遍重试。
     */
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
        // post 而不是 send：一块 64KB 的 base64 大约 87KB，同步写会卡住读线程
        link.post("FIL\t" + hash + "\t" + total + "\t" + off + "\t" + Base64.encode(b));
    }

    /** 收到一块媒体：追加到 .part，收齐校验哈希后转正。 */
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
        if (media.has(hash)) return;
        noFile.remove(hash);

        if (off != media.partSize(hash)) {
            // 乱序/重复块：从实际断点重新要，不要跳着写（写出来的文件哈希必然不对）
            link.send("GETF\t" + hash + "\t" + media.partSize(hash));
            return;
        }
        media.writeChunk(hash, off, data);
        long got = media.partSize(hash);
        if (total > 0 && got >= total) {
            boolean ok = media.finish(hash);
            if (!ok) {
                link.send("GETF\t" + hash + "\t0");
                return;
            }
            log("  ⇐ 媒体收齐 " + hash + "（" + Wire.bytes(media.size(hash)) + "）");
            // 刚捡回来的、属于我自己的头像：字节到手了才轮到「用我的签名再报一次」
            if (store != null && hash.equals(store.myAvatar())) sendMyAvatar(link);
            // 一张到了就接着要下一张，否则九宫格剩下的格子永远空着
            askNextPostImage(link);
        } else {
            link.send("GETF\t" + hash + "\t" + got);
        }
    }

    /** 找一张「帖子里有、本地没有」的图，向对方要一块（一次只要一张，串行推进） */
    private void askNextPostImage(Net.Link link) {
        if (media == null || store == null) return;
        for (Chat.Post p : store.moments()) {
            for (int i = 0; i < p.mediaCount(); i++) {
                String h = p.hashAt(i);
                if (h.isEmpty() || media.has(h) || noFile.contains(h)) continue;
                if (link.send("GETF\t" + h + "\t0")) return;
            }
        }
    }

    /** 连上时把「本机缺的图」补一轮（会话里的 + 朋友圈的），最多先要 6 张 */
    private void requestMissingMedia(Net.Link link) {
        if (media == null || store == null) return;
        int asked = 0;
        for (Chat.Friend fr : store.friends()) {
            for (Chat.Msg m : store.messages(fr.id)) {
                if (!m.hasMedia() || m.mh.isEmpty()) continue;
                if (media.has(m.mh) || noFile.contains(m.mh)) continue;
                if (link.send("GETF\t" + m.mh + "\t0")) asked++;
                if (asked >= 6) return;
            }
        }
        for (Chat.Post p : store.moments()) {
            for (int i = 0; i < p.mediaCount(); i++) {
                String h = p.hashAt(i);
                if (h.isEmpty() || media.has(h) || noFile.contains(h)) continue;
                if (link.send("GETF\t" + h + "\t0")) asked++;
                if (asked >= 6) return;
            }
        }
    }

    /**
     * 一份媒体的进度：100 有了 / 0~99 正在收 / 0 一块都没来 / -2 对方也说没有。
     * 三种 0 附近的状态不能压成一个数字，否则界面只能写「接收中 0%」骗人。
     */
    public int progress(String hash) {
        if (media == null || hash == null || hash.isEmpty()) return -1;
        if (media.has(hash)) return 100;
        if (noFile.contains(hash)) return -2;
        long total = 0;
        if (store != null) {
            for (Chat.Friend fr : store.friends()) {
                total = Chat.mediaTotal(store.messages(fr.id), null, hash);
                if (total > 0) break;
            }
            if (total <= 0) total = Chat.mediaTotal(null, store.moments(), hash);
        }
        if (total <= 0) return 0;
        return (int) Math.min(99, media.partSize(hash) * 100 / total);
    }

    // ================================================================ 发图 / 头像 / 昵称

    /**
     * 发一张图（或一段语音/视频）。文件先落媒体库，消息只带哈希。
     *
     * 没发出去的图也必须先在本地库里：对方来 GETF 时我方要有货，
     * 否则「我发了但他说图裂了」。
     */
    public Chat.Msg sendImage(String peerId, File file, String caption) {
        if (file == null || !file.isFile()) return null;
        long size = file.length();
        if (size <= 0) return null;
        int kind = Chat.IMAGE;
        String lower = file.getName().toLowerCase();
        if (lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".webm")) {
            if (size > Chat.MAX_VIDEO) return null;
            kind = Chat.VIDEO;
        } else if (size > Chat.MAX_IMAGE) {
            return null;
        }
        return sendMedia(peerId, kind, file, caption, 0);
    }

    /**
     * 发一份媒体消息（图 / 语音 / 视频）。文件先落媒体库，消息只带哈希。
     *
     * 没发出去的图也必须先在本地库里：对方来 GETF 时我方要有货，
     * 否则「我发了但他说图裂了」。
     *
     * @param kind Chat.IMAGE / Chat.VOICE / Chat.VIDEO
     * @param dur  语音/视频时长（毫秒），图给 0
     */
    public Chat.Msg sendMedia(String peerId, int kind, File file, String caption, long dur) {
        if (media == null || file == null || !file.isFile()) return null;
        long size = file.length();
        if (size <= 0) return null;
        long cap = kind == Chat.VOICE ? Chat.MAX_VOICE
                : (kind == Chat.VIDEO ? Chat.MAX_VIDEO : Chat.MAX_IMAGE);
        if (size > cap) return null;
        String h = media.put(file);
        if (h.isEmpty()) return null;
        Chat.Msg m = Chat.make(myId, peerId, kind, caption == null ? "" : caption.trim(),
                h, size, dur, System.currentTimeMillis());
        m.sig = Crypto.sign(seed, Chat.canon(m));
        if (m.sig.isEmpty()) return null;
        m.out = true;
        m.state = Chat.Msg.ST_STORED;
        if (store != null) store.appendMessage(peerId, m);
        sendMsg(peerId, m);
        return m;
    }

    /** 改昵称：昵称只是显示名，可以重复、随时可改，不参与任何验证。 */
    public boolean rename(String newName) {
        String v = Chat.cleanNick(newName);
        if (v.isEmpty()) return false;
        myName = v;
        if (server != null) server.myName = v;
        if (store != null) store.setMyProfile(v, null, store.myAvatarTs(), store.myAvatarSize());
        broadcast("NICK\t" + Base64.encodeUrl(v.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        log("  ⇒ 改昵称：" + v);
        return true;
    }

    public String avatarHash() {
        return store == null ? "" : store.myAvatar();
    }

    /** 换头像：文件先落媒体库，再广播一条本人签名的声明。 */
    public boolean changeAvatar(File jpg) {
        if (media == null || jpg == null || !jpg.isFile()) return false;
        long size = jpg.length();
        if (size <= 0 || size > Avatar.MAX_BYTES) return false;
        String h = media.put(jpg);
        if (h.isEmpty()) return false;
        return publishAvatar(h, Avatar.nextTs(store == null ? 0 : store.myAvatarTs(),
                System.currentTimeMillis()), media.size(h));
    }

    public boolean clearAvatar() {
        return publishAvatar("", Avatar.nextTs(store == null ? 0 : store.myAvatarTs(),
                System.currentTimeMillis()), 0);
    }

    private boolean publishAvatar(String hash, long ts, long size) {
        String s = Crypto.sign(seed, Avatar.canon(myId, ts, hash, size));
        if (s.isEmpty()) return false;
        if (store != null) store.setMyProfile(null, hash, ts, size);
        broadcast("AVA\t" + Avatar.enc(Avatar.make(myId, ts, hash, size, s)));
        log(hash.isEmpty() ? "  ⇒ 已撤掉头像" : "  ⇒ 已换头像 " + hash);
        return true;
    }

    /** 我自己的头像声明：每次现签（版本号可能刚变过），文件不在就不报，免得好友空等 */
    private void sendMyAvatar(Net.Link link) {
        if (link == null || store == null || media == null) return;
        String h = store.myAvatar();
        if (h.isEmpty() || !media.has(h)) return;
        long ts = store.myAvatarTs();
        long size = store.myAvatarSize() > 0 ? store.myAvatarSize() : media.size(h);
        String s = Crypto.sign(seed, Avatar.canon(myId, ts, h, size));
        if (s.isEmpty()) return;
        link.send("AVA\t" + Avatar.enc(Avatar.make(myId, ts, h, size, s)));
    }

    /** 收到好友的头像声明：只认他本人的签名（公钥哈希必须等于帧里的 id）。 */
    private void onAvatar(Net.Link link, String rest) {
        Avatar.Frame f = Avatar.dec(rest);
        if (f == null) return;
        if (!link.peerId.equals(f.id)) return;
        if (!Avatar.verify(f, link.peerPub)) {
            log("  ⇐ 头像验签失败，丢弃");
            return;
        }
        if (store == null) return;
        Chat.Friend fr = store.friend(link.peerId);
        if (fr == null) return;
        if (f.ts > fr.avatarTs) {
            store.setAvatar(link.peerId, f.hash, f.ts, f.size);
            log("  ⇐ 好友换头像 " + shortId(f.id));
        }
        if (!f.hash.isEmpty() && media != null && !media.has(f.hash)) {
            noFile.remove(f.hash);
            link.send("GETF\t" + f.hash + "\t0");
        }
    }

    // ================================================================ 扫码加好友

    /**
     * 用一张引导码加好友（扫码和「粘贴码」走同一条路）。
     *
     * 顺序很重要：**先把好友写进表，再去连**。反过来的话，连不上（对面在 NAT
     * 后面、或者只是暂时不在线）就什么都留不下——用户看到的是「扫了但没加」。
     * 手机端在这里踩过坑，PC 端照正确的顺序做。
     *
     * @return 给界面直接显示的一句话；null 表示码不合法
     */
    public String addByQr(String payload) {
        Qr.Join j = Qr.parse(payload);
        if (!Wire.genesis16().equals(j.gen16)) return Qr.reason(j.gen16, j.raw);
        if (j.bootOnly) {
            int n = mergeBootstraps(j.boot);
            return n > 0 ? ("已记下 " + n + " 个引导节点") : "这些引导节点我本来就有";
        }
        if (j.ref == null || j.ref.isEmpty()) return "这张码里没有账号 ID，加不了好友";
        if (j.host == null || j.host.isEmpty()) return "这张码里没有可用地址";
        // 扫自己的码不该把自己加成好友：会多出一个永远连不上的「自己」，
        // 而且这个垃圾条目会被 DirBox 加密写进链上，每台设备都跟着多一条。
        if (myId != null && myId.equals(j.ref)) return "这是你自己的码";
        if (store == null) return "账号还没准备好";

        String nm = j.name == null ? "" : j.name;
        List<String> all = new ArrayList<String>();
        if (j.addr() != null && !j.addr().isEmpty()) all.add(j.addr());
        for (String c : j.candidates()) if (!all.contains(c)) all.add(c);
        if (j.boot != null && j.boot.length > 0) mergeBootstraps(j.boot);

        // 已经是好友（有公钥）→ 老行为，直接连。
        // 还不是 → 只记一条「我发出的请求」，**不**写好友表：没有对方公钥的
        // 好友条目是个空壳，发不出消息，还会让界面显示一个永远离线的假联系人。
        Chat.Friend known0 = store.friend(j.ref);
        final boolean known = known0 != null && known0.pub != null && !known0.pub.isEmpty();
        if (known) {
            store.addAddrs(j.ref, all);
        } else {
            Store.Req r = store.req(j.ref);
            if (r == null) r = new Store.Req();
            r.id = j.ref;
            r.dir = Store.Req.OUT;
            r.state = Store.Req.PENDING;
            r.ts = System.currentTimeMillis();
            if (!nm.isEmpty()) r.name = nm;
            if (r.name == null || r.name.isEmpty()) {
                r.name = "用户" + j.ref.substring(0, Math.min(4, j.ref.length()));
            }
            r.addrs = join(all);
            store.putReq(r);
        }

        log("  ⇒ 扫码" + (known ? "加好友 " : "发好友请求 ") + shortId(j.ref)
                + (nm.isEmpty() ? "" : "（" + nm + "）") + " 地址 " + all);

        final String ref = j.ref;
        Thread t = new Thread(new Runnable() {
            public void run() {
                List<String> cands = known
                        ? dialCandidates(store.friend(ref)) : new ArrayList<String>(candsOf(ref));
                for (String hp : cands) {
                    try {
                        Net.Open o = Net.openChat2(hostOf(hp), portOf(hp), myId, myPub, myName, 8000);
                        if (o.link == null) continue;
                        if (!o.link.peerId.equals(ref)) { o.link.close(); continue; }
                        if (!known) sendHelloOnLink(o.link, Relay.ST_WAIT, false);
                        onNewLink(o.link);
                        return;
                    } catch (Exception e) {
                    }
                }
                if (!known) {
                    int n = sendHelloViaBridges(ref, Relay.ST_WAIT, false);
                    if (n > 0) log("  ⇒ 直连不通，好友请求已交给 " + n + " 台桥");
                    else log("  ⇒ 暂时连不上 " + shortId(ref) + "，也没有可用的桥");
                } else {
                    log("  ⇒ 暂时连不上 " + shortId(ref) + "（地址已记下，等他上线）");
                }
            }
        }, "pcnode-addfriend");
        t.setDaemon(true);
        t.start();
        String disp = nm.isEmpty() ? shortId(j.ref) : nm;
        if (!known) return "已向 " + disp + " 发出好友请求，等对方点同意";
        return "已添加 " + disp + (online(j.ref) ? "，已连上" : "，正在后台连接");
    }

    /** 还没成为好友时，只能靠请求里记下的地址去拨 */
    private List<String> candsOf(String id) {
        Store.Req r = store.req(id);
        List<String> out = new ArrayList<String>();
        if (r == null || r.addrs == null || r.addrs.isEmpty()) return out;
        for (String a : r.addrs.split(",")) if (!a.trim().isEmpty()) out.add(a.trim());
        return out;
    }

    /**
     * 记下引导节点（DHT 自举入口）。返回新增条数。
     *
     * 只在扫码那一刻落盘是不够的：运行中的 DHT 实例在启动时只读过一次列表，
     * 之后新扫进来的引导节点它永远看不到。所以这里还要顺手补喂一次并重新 announce。
     */
    private synchronized int mergeBootstraps(String[] boot) {
        if (boot == null || boot.length == 0) return 0;
        List<String> hs = new ArrayList<String>();
        for (String b : boot) if (b != null && !b.trim().isEmpty()) hs.add(b.trim());
        int n = store == null ? 0 : store.mergeBootstraps(hs);
        if (n > 0) {
            Dht d = ensureDht();
            if (d != null) {
                d.addBootstrap(store.bootstraps());
                announceDht();
            }
            log("  ⇒ 记下 " + n + " 个引导节点：" + join(hs));
        }
        return n;
    }

    private static String join(List<String> xs) {
        StringBuilder sb = new StringBuilder();
        for (String x : xs) { if (sb.length() > 0) sb.append(' '); sb.append(x); }
        return sb.toString();
    }

    /**
     * 启动 DHT（幂等）。绑不上固定端口就退回随机端口——那样当不了引导节点，
     * 但仍能主动查别人，比「整个功能不存在」强。
     */
    private synchronized Dht ensureDht() {
        if (dht != null && dht.isRunning()) return dht;
        try {
            byte[] pub = Base64.decode(myPub);
            Dht d = new Dht(pub, new Dht.Log() {
                public void log(String s) { Node.this.log("  [dht] " + s); }
            });
            // 被外部敲门 = 入站可达的直接证据。没被敲过时只能说「在监听」。
            d.setInboundListener(new Dht.InboundListener() {
                public void onKnock(String fromHost, int fromPort) {
                    inboundKnockedAt = System.currentTimeMillis();
                    log("  ⇐ DHT 被外部敲门 " + fromHost + ":" + fromPort + "（入站可达）");
                }
            });
            if (store != null) d.addBootstrap(store.bootstraps());
            if (d.start()) {
                dht = d;
                log("DHT 已启动：节点 ID " + hex8(d.myId()) + " 端口 " + d.bindPort()
                        + (d.onPublicPort() ? "" : "（非公布端口，不能当引导节点）")
                        + " 引导节点 " + d.bootstrapList().size() + " 个");
                return d;
            }
            log("DHT 启动失败（端口 " + Dht.PORT + "/UDP 打不开）");
        } catch (Exception e) {
            log("DHT 启动异常：" + e);
        }
        return null;
    }

    /**
     * 把自己的地址发布到 DHT（签名，只有本人能改自己的映射）。
     *
     * 发布什么地址：优先「别人连我时看到的地址」（--public 指定 / STUN 探测），
     * 其次本机全局 v6（无 NAT、全球可路由），最后退回局域网 v4。
     * 局域网 v4 对跨网没有用，但对同 WiFi 有用，聊胜于无。
     */
    private void announceDht() {
        Dht d = ensureDht();
        if (d == null || seed == null) return;
        String pubAddr = publicAddress();
        if (pubAddr.isEmpty()) {
            String v6 = Net.globalV6();
            String v4 = Net.localIp();
            pubAddr = v6 != null ? v6 : (v4 == null || v4.startsWith("127.") ? "" : v4);
        }
        if (pubAddr.isEmpty()) return;
        try {
            String canon = "anzuo-addr-v1|" + myId + "|" + pubAddr + "|" + port;
            String sigB64 = Crypto.sign(seed, canon);
            if (sigB64.isEmpty()) return;
            String ext = d.announce(port, Base64.decode(sigB64), pubAddr);
            log("  ⇒ DHT 已公布地址 " + pubAddr + ":" + port
                    + (ext == null || ext.isEmpty() ? "（暂无节点应答）" : "（外部看到 " + ext + "）"));
            // 有公网地址 且 真的绑在公布端口上 → 才把自己记成引导节点，
            // 后来的人才有入口。退回随机端口时绝不能登记，那是个连不上的地址。
            if (Dht.hasPublicAddr(Net.localIps()) && d.onPublicPort()) {
                store.addSelfBootstrap(pubAddr, d.bindPort());
            }
        } catch (Exception e) {
            log("DHT 公布失败：" + e);
        }
    }

    /** 查好友在 DHT 上登记的地址（可能比好友表里的旧地址新） */
    public List<String> dhtLookup(String peerId) {
        List<String> out = new ArrayList<String>();
        Dht d = dht;
        if (d == null || store == null || peerId == null) return out;
        Chat.Friend f = store.friend(peerId);
        if (f == null || f.pub == null || f.pub.isEmpty()) return out;
        try {
            byte[] key = Dht.keyForPub(Base64.decode(f.pub));
            for (Dht.Peer p : d.lookupAddress(key)) {
                String a = bracketHostPort(p.host) + ":" + p.port;
                if (!out.contains(a)) out.add(a);
            }
        } catch (Exception e) {
        }
        return out;
    }

    private static String hex8(byte[] b) {
        if (b == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < b.length && i < 4; i++) sb.append(String.format("%02x", b[i]));
        return sb.toString();
    }

    /** DHT 是否在跑 / 有没有被外部敲过（界面用，不猜） */
    public boolean dhtRunning() { return dht != null && dht.isRunning(); }
    public long inboundKnockedAt() { return inboundKnockedAt; }

    // ================================================================ 视频（@VFR）
    //
    // 编码/解码都不在 Java 里做：浏览器有 WebCodecs，能直接产出 H.264 Annex-B
    // 裸流——那正是手机端 MediaCodec 认识的格式。Java 端只当一个「搬砖工」：
    // 收到浏览器编好的 NAL 就打成 @VFR 发给对端，收到对端的 @VFR 就排队等浏览器来取。
    //
    // 这样跨端是真通，不是「PC 内自嗨」：手机端一行协议都不用改。

    /** 一帧视频：序号 + 真实尺寸 + 裸 NAL */
    public static class VFrame {
        public long seq;
        public int w, h;
        public byte[] nal;
        /** 哪一通电话的帧（= Call.startedAt）。上一通的残留绝不能再画给用户看 */
        public long stamp;
    }

    /**
     * 收到的视频帧队列（最多 40 帧，约 2.5 秒）。
     *
     * 为什么要排队而不是只留最新一帧：浏览器是轮询取帧的，如果只留最新，
     * 轮询间隔里的帧全被覆盖，画面就会一跳一跳。留 2.5 秒的余量，
     * 网络抖一下也不至于直接黑屏。超过就丢最旧的——实时通话不补历史。
     */
    private final java.util.ArrayDeque<VFrame> videoQ = new java.util.ArrayDeque<VFrame>();
    private static final int VIDEO_Q_MAX = 40;
    /** 我发出去的帧序号（发送端自增，接收端靠它判新旧/乱序） */
    private final java.util.concurrent.atomic.AtomicLong videoSeq =
            new java.util.concurrent.atomic.AtomicLong(0);

    /**
     * 发一帧视频给当前对端（浏览器编码好的 H.264 Annex-B 裸流）。
     *
     * 帧序号只增不减（跨通话继续往下走）：接收端每通电话都会把「已收到的最大序号」
     * 复位，序号往回跳反而会被判成旧帧丢掉。
     */
    public boolean sendVideoFrame(byte[] nal, int w, int h) {
        Net.Link l = peer;
        if (l == null || l.closed) return false;
        if (nal == null || nal.length == 0) return false;
        long seq = videoSeq.incrementAndGet();
        boolean key = hasNalType(nal, 5) || hasNalType(nal, 7);
        boolean ok = l.sendBin("@VFR " + seq + " " + w + "x" + h, nal);
        vSent++;
        if (vSent == 1) {
            log("  → 视频首帧 " + w + "x" + h + " " + nal.length + "B 关键帧=" + key
                    + " 头16字节=" + hex16(nal));
        } else if (vSent % 30 == 0) {
            log("  → 视频已发 " + vSent + " 帧（" + w + "x" + h + " 本帧 "
                    + nal.length + "B" + (key ? " 关键帧" : "") + "）");
        }
        return ok;
    }

    private int vSent, vRcv, vSkip;

    /** Annex-B 起始码扫描：找有没有指定类型的 NAL（5=IDR 7=SPS 8=PPS） */
    private static boolean hasNalType(byte[] b, int want) {
        int n = Math.min(b.length - 4, 256);
        for (int i = 0; i <= n; i++) {
            if (b[i] != 0 || b[i + 1] != 0) continue;
            int off;
            if (b[i + 2] == 1) off = i + 3;
            else if (b[i + 2] == 0 && b[i + 3] == 1) off = i + 4;
            else continue;
            if (off < b.length && (b[off] & 0x1F) == want) return true;
        }
        return false;
    }

    private static String hex16(byte[] b) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(16, b.length);
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(' ');
            sb.append(Character.forDigit((b[i] >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b[i] & 0xF, 16));
        }
        return sb.toString();
    }

    /** 收到对端一帧视频：入队，等浏览器来取 */
    private void onVideoFrame(long seq, int w, int h, byte[] nal) {
        if (nal == null || nal.length == 0) return;
        if (!Call.isVideo() || Call.state() != Call.ACTIVE) return;   // 不是视频通话就不收
        synchronized (videoQ) {
            // 迟到的旧帧直接丢：实时通话里补一帧过期画面只会让人更晕
            if (!videoQ.isEmpty() && seq <= videoQ.peekLast().seq) return;
            VFrame f = new VFrame();
            f.seq = seq;
            f.w = w;
            f.h = h;
            f.nal = nal;
            f.stamp = Call.startedAt();
            videoQ.addLast(f);
            while (videoQ.size() > VIDEO_Q_MAX) videoQ.removeFirst();
            vRcv++;
            if (vRcv == 1) {
                log("  ⇐ 视频首帧 " + w + "x" + h + " " + nal.length + "B 关键帧="
                        + (hasNalType(nal, 5) || hasNalType(nal, 7)) + " 头16字节=" + hex16(nal));
            } else if (vRcv % 30 == 0) {
                log("  ⇐ 视频已收 " + vRcv + " 帧（跳过旧帧 " + vSkip + "）");
            }
        }
    }

    /** 浏览器来取帧：返回 seq > after 的所有帧（最多 max 帧） */
    public List<VFrame> videoFramesAfter(long after, int max) {
        List<VFrame> out = new ArrayList<VFrame>();
        long now = Call.startedAt();
        synchronized (videoQ) {
            // 上一通电话的帧必须清掉：浏览器每通电话都从 seq=0 开始取，
            // 队列里要是还躺着上一通的帧，第二通一接起来就会先闪回上一次的画面。
            for (java.util.Iterator<VFrame> it = videoQ.iterator(); it.hasNext(); ) {
                if (it.next().stamp != now) {
                    it.remove();
                    vSkip++;
                }
            }
            for (VFrame f : videoQ) {
                if (f.seq <= after) continue;
                out.add(f);
                if (out.size() >= max) break;
            }
        }
        return out;
    }

    public void clearVideoQueue() {
        synchronized (videoQ) { videoQ.clear(); }
    }

    private static String hostOf(String hostPort) {
        if (hostPort == null) return "";
        String t = hostPort.trim();
        if (t.startsWith("[")) {
            int c = t.indexOf(']');
            return c > 0 ? t.substring(1, c) : t;
        }
        int i = t.lastIndexOf(':');
        return i > 0 ? t.substring(0, i) : t;
    }

    private int portOf(String hostPort) {
        if (hostPort == null) return port;
        String t = hostPort.trim();
        int i = t.lastIndexOf(':');
        if (i <= 0) return port;
        return parseInt(t.substring(i + 1), port);
    }

    // ================================================================ 通讯录 / 资讯

    /**
     * 把当前通讯录密封成一条链事件（D69）。
     *
     * 只有三件事同时成立才写：有账号、有好友、且本地改过（20 秒去抖）。
     * 写完之后立刻推给所有已连接的节点——不等下一次扫码入链，
     * 否则「刚加的备注」要等到猴年马月才会出现在别的副本里。
     *
     * @return 写入事件的 hash；没写返回空串
     */
    public String publishDir() {
        return publishDir(false);
    }

    public synchronized String publishDir(boolean force) {
        if (store == null || seed == null || myId == null || myId.isEmpty()) return "";
        long now = System.currentTimeMillis();
        if (!store.shouldPublish(now, force)) return "";
        List<Chat.Friend> fs = store.friends();
        if (fs.isEmpty()) return "";                 // 空表不发布：会把真表覆盖掉
        Wire.Ev e = DirBox.toEvent(seed, myId, fs, now);
        if (e == null || e.text == null || e.text.isEmpty()) return "";
        store.appendEvent(e);
        store.markPublished(now, e.hash);
        broadcast("DIR\t" + Wire.enc(e));
        log("  ⇒ 通讯录已加密写入链上（" + fs.size() + " 位好友，" + Wire.bytes(e.text.length()) + "）");
        return e.hash;
    }

    /**
     * 「立即备份」按钮：用户要的是「确保现在这一份在链上」，不是一个技术意义上的 hash。
     *
     * 已经是最新的就**不要**再写一条：加密带随机 IV，同样的通讯录每次密文都不同，
     * 点十次就会在账本里留下十条内容一样的密文，白白撑大每个人的链。
     *
     * @return 写入（或已存在）的事件 hash；空表示没写成（没好友 / 没账号）
     */
    public String backupDirNow() {
        if (store == null || myId == null || myId.isEmpty()) return "";
        if (store.friends().isEmpty()) return "";
        if (!store.dirDirty() && store.dirTs() > 0) return store.dirHash();   // 已经是最新的
        // 走到这里只有两种可能：本地改过，或者链上一份都没有（从旧版本升级上来的老用户）。
        // 后者不能指望 dirDirty —— 从没往链上写过的人根本没有「脏」这个概念，
        // 不补这一下，点「立即备份」会永远回「写入失败」。
        if (!store.dirDirty()) store.markDirDirty();
        return publishDir(true);
    }

    /** 上一次从链上取回为什么没成（空串 = 取到了，或还没试过）。界面要如实说明。 */
    public String dirSkip() {
        return store == null ? "" : store.dirSkip();
    }

    /**
     * 试着从本地账本里取出「我的通讯录」，并进好友表。
     *
     * 这是「入链 + 短语正确 → 通讯录回来」的最后一步。谁解不开就跳过谁，
     * 不需要知道对方是谁：GCM 的认证标签替我做了这个判断。
     *
     * @return 新增的好友数
     */
    public int tryApplyDir() {
        if (store == null || seed == null) return 0;
        DirBox.Snap s = DirBox.latest(store.ledger(), seed);
        if (s == null) return 0;
        return store.applySnapshot(s);
    }

    /** 链上有没有我的通讯录（给界面显示「可恢复」用） */
    public int chainDirCount() {
        if (store == null) return 0;
        int n = 0;
        for (Wire.Ev e : store.ledger()) {
            if (e != null && Wire.KIND_DIR.equals(e.kind)) n++;
        }
        return n;
    }

    /** 链上那份通讯录的时间戳（0 = 没有）。界面用来说「上次备份是什么时候」 */
    public long chainDirTs() {
        if (store == null || seed == null) return 0;
        DirBox.Snap s = DirBox.latest(store.ledger(), seed);
        return s == null ? 0 : s.ts;
    }

    private static String linkKey(Net.Link l) {
        if (l == null) return "";
        if (l.peerId != null && !l.peerId.isEmpty()) return l.peerId;
        return "anon-" + System.identityHashCode(l);
    }

    /** 改备注：只在本机生效，不告诉对方 */
    public boolean remark(String peerId, String remark) {
        return store != null && store.setRemark(peerId, remark);
    }

    /** 删好友：本机通讯录与会话一起删。对方那边的记录不受影响（没有服务器可删）。 */
    public boolean deleteFriend(String peerId) {
        if (store == null) return false;
        boolean ok = store.removeFriend(peerId);
        if (ok) {
            Net.Link l = links.remove(peerId);
            if (l != null) l.close();
            log("  ⇒ 已删除好友 " + shortId(peerId));
        }
        return ok;
    }

    /** 给一条内容投票：事件追加进账本（下次同步带给好友），投影立刻变。 */
    public boolean vote(String cid, int v) {
        if (cid == null || cid.isEmpty() || v < 0 || v > 2 || store == null) return false;
        store.appendEvent(Wire.Ev.vote(cid, myId, v, System.currentTimeMillis()));
        return true;
    }

    public boolean comment(String cid, String text) {
        String t = text == null ? "" : text.trim();
        if (cid == null || cid.isEmpty() || t.isEmpty() || store == null) return false;
        if (t.length() > 200) t = t.substring(0, 200);
        store.appendEvent(Wire.Ev.comment(cid, myId, t, System.currentTimeMillis()));
        return true;
    }

    public List<Feed.Content> feed() {
        return Feed.project(store == null ? null : store.ledger(), myId);
    }

    public Media media() { return media; }

    public List<Chat.Post> moments() {
        return store == null ? new ArrayList<Chat.Post>() : store.moments();
    }

    /**
     * 构建戳：build.sh 每次会把「日期-时间 + 源码指纹」写进 jar 根目录的 build-stamp.txt。
     *
     * 为什么需要它：以前判断「服务器上那台桥是哪一版」只能靠猜——HI 各版长得一样，
     * 二进制能力位从 v0.72 起就一直是 "br"。结果就是每次都要靠「发个新帧看有没有回」来试。
     * 现在启动日志打印它、`VER` 帧也回它，一眼就能对上 sha256。
     */
    public static String buildStamp() {
        InputStream in = Node.class.getClassLoader().getResourceAsStream("build-stamp.txt");
        if (in == null) return "dev（源码直跑，未经 build.sh 打包）";
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[256];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            return new String(bo.toByteArray(), "UTF-8").trim();
        } catch (Exception e) {
            return "dev";
        } finally {
            try { in.close(); } catch (Exception ignore) { }
        }
    }

    public void info() {
        log("本机 ID    = " + myId);
        log("程序版本   = " + buildStamp());
        log("本机昵称   = " + myName);
        log("本机公钥   = " + myPub);
        log("监听端口   = " + port);
        log("对外公网   = " + (publicAddr == null ? "(未指定)" : publicAddr));
        log("全局 v6    = " + (Net.globalV6() == null ? "(无)" : Net.globalV6()));
        log("内网 v4    = " + Net.localIp());
        log("候选地址   = " + Net.localIps());
        log("是否桥     = " + (iAmBridge() ? "是（入站可达）" : "否"));
        Net.Link link = peer;
        if (link != null && !link.closed) {
            log("对端       = " + shortId(link.peerId) + " (" + link.peerName + ")");
        } else {
            log("对端       = 未连接");
        }
    }

    public void ips() {
        log("候选地址列表（全局 v6 优先）：");
        if (publicAddr != null) log("  - " + publicAddr + ":" + port + "  ← 对外公网");
        for (String ip : Net.localIps()) log("  - " + ip + ":" + port);
    }

    /**
     * 本机的引导码（网页「我的码」和命令行 qr 用的是同一个串）。
     *
     * 与手机端 anzuo://join 完全同协议：g=创世、r=可直连地址、ref=账号 ID、n=昵称。
     * 不带 b=（引导节点）：PC 端没有 DHT，写出去只会让扫码方去 ping 一个没人应答的端口。
     *
     * @return 没有可用地址（没联网）时返回 null
     */
    public String qrCode() {
        String host = publicAddressForQr();
        if (host == null || host.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        sb.append("anzuo://join?v=1&g=").append(Wire.genesis16());
        sb.append("&r=").append(bracketHostPort(host)).append(":").append(port);
        // 引导节点（DHT 入口）：只在我真有公网地址、而且真的绑在公布端口上时才写。
        // 写内网地址、或写一个自己没在听的端口，等于给扫码方一个必然扑空的地址，比不写更糟。
        if (dhtRunning() && dht != null && dht.onPublicPort() && Dht.hasPublicAddr(Net.localIps())) {
            sb.append("&b=").append(bracketHostPort(host)).append(":").append(dht.bindPort());
            int extra = 0;
            if (store != null) {
                for (String b : store.bootstraps()) {
                    if (extra >= 3) break;
                    if (b.contains(host)) continue;
                    sb.append(',').append(b);
                    extra++;
                }
            }
        }
        if (myId != null && !myId.isEmpty()) sb.append("&ref=").append(myId);
        if (myName != null && !myName.isEmpty()) {
            try { sb.append("&n=").append(Base64.encodeUrl(myName.getBytes(java.nio.charset.StandardCharsets.UTF_8))); }
            catch (Exception e) { }
        }
        return sb.toString();
    }

    /** 打印本机引导码：手机扫这个码就能直连本机。 */
    public void qr() {
        String payload = qrCode();
        if (payload == null) {
            log("本机没有可用地址（连上网线/ WiFi 再试）");
            return;
        }
        log("本机码（手机扫码即可直连本机）：");
        log("  " + payload);
        if (!relayReady) log("  注：本机没有公网地址，这张码只在同一局域网内有效。");
    }

    /** v6 地址加方括号，v4 原样 */
    private String bracketHostPort(String host) {
        if (host.indexOf(':') >= 0) return "[" + host + "]";
        return host;
    }

    public void onlineNow() {
        Net.Link link = peer;
        if (link != null && !link.closed) sendOnline(link);
        else log("没有连接，无法通告 ONLINE");
    }

    // —— 工具 ——
    private void log(String s) {
        System.out.println(s);
        Listener l = listener;
        if (l != null) l.onLog(s);
    }

    private static String shortId(String id) {
        if (id == null || id.length() < 12) return id;
        return id.substring(0, 6) + "…" + id.substring(id.length() - 6);
    }

    private static String time(long ts) {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("HH:mm:ss");
        return f.format(new java.util.Date(ts));
    }

    private static long parseLong(String s, long dflt) {
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return dflt; }
    }

    private static int parseInt(String s, int dflt) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return dflt; }
    }

    // ================================================================ 入口
    public static void main(String[] args) throws Exception {
        // 词表必须在任何短语派生/校验之前加载（与安卓端 assets/words.txt 一致）
        Crypto.initWords();
        System.out.println("[词表] " + Crypto.wordCount() + " 词");
        if (Crypto.wordCount() < 2048) {
            System.err.println("[词表] 警告：正常应为 2048 词。缺词会导致新短语熵不足、"
                    + "用户输入真实短语被判非法。请确认 words.txt 与 jar 同目录或已打进 jar。");
        }

        if (args.length < 1) {
            System.out.println("用法: java -cp pc-node.jar pcnode.Node <短语或seed|--new> [--name 昵称] [--dial host:port] [--port 47821] [--public 公网IP] [--relay] [--gui] [--web 8080]");
            System.out.println("  --new     像手机端一样自动生成 6 词短语（存到 .pcnode-data/phrase.txt，重启沿用同一身份）");
            System.out.println("  短语示例: 6 个英文单词（与安卓端短语一致）");
            System.out.println("  seed 示例: 64 位十六进制");
            System.out.println("  --public 指定对外公网地址（NAT 场景：公网 IP 不配在网卡上时必填，如 --public 203.0.113.10）");
            System.out.println("  --relay   开启媒体转发（自愿档）；信令转发强制、无需开关");
            System.out.println("  --gui     启动图形界面（PC 客户端）；不加则走命令行（服务器桥用）");
            System.out.println("  --web N   启动网页界面（手机端同款），监听 N 端口，任何浏览器都能打开");
            System.out.println("  --dht-port N  DHT 的 UDP 端口（默认 47822）。同一台机器跑第二个桥时必须换，");
            System.out.println("                否则两个进程抢同一端口，DHT 会静默时好时坏");
            return;
        }

        String phraseOrSeed = args[0];
        // 第一个参数必须是「短语 / seed / --new」。写成 `--port 47891` 会拿 "--port"
        // 当短语算出另一个账号（踩过：以为在换端口，其实换成了新身份）。
        if (phraseOrSeed.startsWith("--") && !"--new".equals(phraseOrSeed)) {
            System.err.println("[参数错误] 第一个参数必须是 6 词短语、64 位 seed 或 --new，收到的是 " + phraseOrSeed);
            System.err.println("           例: java -cp pc-node.jar pcnode.Node \"a b c d e f\" --port 47891");
            return;
        }
        // 第一个参数必须是「短语 / seed / --new」。写成 `--port 47891` 会拿 "--port"
        // 当短语算出另一个账号（踩过：以为在换端口，其实换成了新身份）。
        if (phraseOrSeed.startsWith("--") && !"--new".equals(phraseOrSeed)) {
            System.err.println("[参数错误] 第一个参数必须是 6 词短语、64 位 seed 或 --new，收到的是 " + phraseOrSeed);
            System.err.println("           例: java -cp pc-node.jar pcnode.Node \"a b c d e f\" --port 47891");
            return;
        }

        // --new：与手机端「创建新账号」等价——随机 6 词，落盘 .pcnode-data/phrase.txt。
        // 只在没有存档时生成；有存档就沿用，所以重启/断电都不会掉身份。
        // 不这么做的话，桥必须先有人手工想一串词，词还可能不在 2048 词表内（aliyun/relay 就踩过）。
        if ("--new".equals(phraseOrSeed)) {
            File pf = new File(".pcnode-data/phrase.txt");
            String saved = null;
            if (pf.isFile()) {
                try {
                    saved = Crypto.normalize(new String(
                            java.nio.file.Files.readAllBytes(pf.toPath()), "UTF-8"));
                } catch (Exception e) {
                    saved = null;
                }
            }
            if (saved != null && saved.split(" ").length == 6) {
                phraseOrSeed = saved;
                System.out.println("[身份] 沿用已保存的短语：" + pf.getAbsolutePath());
            } else {
                phraseOrSeed = Crypto.newPhrase();
                File dir = pf.getParentFile();
                if (dir != null && dir.isDirectory()) {
                    String[] old = dir.list();
                    if (old != null && old.length > 0) {
                        System.out.println("[身份] 注意：.pcnode-data 里已有旧数据但没有 phrase.txt，"
                                + "新身份会与旧好友表混用。要干净起步，先把该目录改名。");
                    }
                }
                if (dir != null) dir.mkdirs();
                java.io.FileOutputStream fo = new java.io.FileOutputStream(pf);
                fo.write(phraseOrSeed.getBytes("UTF-8"));
                fo.close();
                try {
                    pf.setReadable(false, false);
                    pf.setReadable(true, true);
                    pf.setWritable(false, false);
                    pf.setWritable(true, true);
                } catch (Exception ignore) {
                }
                System.out.println("======================================================");
                System.out.println(" 已生成新账号。这 6 个词就是它，已存到：");
                System.out.println("   " + pf.getAbsolutePath());
                System.out.println();
                System.out.println("   " + phraseOrSeed);
                System.out.println();
                System.out.println(" 请抄下来：换机器、换目录启动都靠它回来。丢了就是另一个号。");
                System.out.println("======================================================");
            }
        }
        String name = "PC节点";
        String dialTarget = null;
        int port = Wire.PORT;
        boolean mediaRelay = false;
        String publicAddr = null;
        boolean gui = false;
        int webPort = 0;
        int dhtPort = 0;

        for (int i = 1; i < args.length; i++) {
            if ("--name".equals(args[i]) && i + 1 < args.length) name = args[++i];
            else if ("--dial".equals(args[i]) && i + 1 < args.length) dialTarget = args[++i];
            else if ("--port".equals(args[i]) && i + 1 < args.length) port = parseInt(args[++i], Wire.PORT);
            else if ("--public".equals(args[i]) && i + 1 < args.length) publicAddr = args[++i];
            else if ("--relay".equals(args[i])) mediaRelay = true;
            else if ("--gui".equals(args[i])) gui = true;
            else if ("--web".equals(args[i]) && i + 1 < args.length) webPort = parseInt(args[++i], 0);
            else if ("--dht-port".equals(args[i]) && i + 1 < args.length) dhtPort = parseInt(args[++i], 0);
        }

        // DHT 端口必须在 start() 之前设定：二维码的 &b= 会跟着用它
        if (dhtPort > 0) {
            Dht.setPort(dhtPort);
            System.out.println("[DHT] 端口 = " + Dht.PORT + "（--dht-port 指定）");
        }

        // GUI 模式：交给 Gui 启动（复用同一套参数）
        if (gui) {
            Gui.main(args);
            return;
        }

        byte[] seed;
        if (phraseOrSeed.matches("[0-9a-fA-F]{64}")) {
            // 直接当 seed（64 位十六进制）
            seed = new byte[32];
            for (int i = 0; i < 32; i++) {
                seed[i] = (byte) Integer.parseInt(phraseOrSeed.substring(i * 2, i * 2 + 2), 16);
            }
            System.out.println("[身份] 直接用 seed 派生");
        } else {
            // 当短语
            seed = Crypto.seedFromPhrase(phraseOrSeed);
            System.out.println("[身份] 用短语派生 seed");
        }

        // 持久化到 .pcnode-data（账本 + 好友 + 消息），桥/客户端都持久化
        Store store = new Store(new File(".pcnode-data")).load();
        Node node = new Node(seed, name, port, publicAddr, store);
        // 启动参数是短语的话，记下来——网页「我的」页展示、以及切回桥默认账号都用它
        if (!phraseOrSeed.matches("[0-9a-fA-F]{64}")) {
            node.setAccountPhrase(Crypto.normalize(phraseOrSeed));
        }
        if (mediaRelay) node.enableMediaRelay();
        node.start();
        node.info();
        System.out.println();

        // 网页界面（手机端同款）：任何浏览器打开都能用
        if (webPort > 0) {
            try {
                WebServer web = new WebServer(node, webPort, new File("web"));
                web.start();
            } catch (Exception e) {
                System.err.println("[web] 启动失败：" + e.getMessage());
            }
        }

        if (dialTarget != null) {
            node.dial(dialTarget);
        }

        // 交互循环
        BufferedReader stdin = new BufferedReader(new InputStreamReader(System.in, "UTF-8"));
        System.out.println("输入命令 (dial/say/add/msg/online/info/ips/qr/relay/freq/accept/reject/quit):");
        String line;
        while ((line = stdin.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty()) continue;
            if (line.equals("quit") || line.equals("exit")) break;
            if (line.startsWith("dial ")) node.dial(line.substring(5).trim());
            else if (line.startsWith("say ")) node.say(line.substring(4));
            else if (line.startsWith("add ")) System.out.println(node.addByQr(line.substring(4).trim()));
            else if (line.startsWith("msg ")) {
                // msg <账号ID或前缀> <正文>：指定收件人发一条（没有直连时会自动经桥）
                String rest = line.substring(4).trim();
                int sp = rest.indexOf(' ');
                if (sp <= 0) System.out.println("用法: msg <账号ID> <正文>");
                else System.out.println(node.sayTo(rest.substring(0, sp).trim(),
                        rest.substring(sp + 1)) ? "已发出" : "没发出去");
            }
            else if (line.equals("online")) node.onlineNow();
            else if (line.equals("info")) node.info();
            else if (line.equals("ips")) node.ips();
            else if (line.equals("qr")) node.qr();
            else if (line.equals("relay")) node.enableMediaRelay();
            else if (line.equals("freq")) node.printRequests();
            else if (line.startsWith("accept ")) System.out.println(node.acceptRequest(line.substring(7).trim()));
            else if (line.startsWith("reject ")) System.out.println(node.rejectRequest(line.substring(7).trim()));
            else System.out.println("未知命令: " + line);
        }
        if (line != null) {
            // 用户显式输入 quit/exit 才退出
            System.out.println("退出。");
            System.exit(0);
        } else {
            // stdin 读到 EOF（如 nohup </dev/null 后台运行、终端关闭）：
            // 不退出，让桥 + 网页服务常驻。阻塞等待，进程由外部 pkill 结束。
            System.out.println("[stdin 已关闭，进入常驻模式，桥/网页服务继续运行]");
            while (true) {
                try { Thread.sleep(60000L); } catch (InterruptedException e) { break; }
            }
        }
    }
}
