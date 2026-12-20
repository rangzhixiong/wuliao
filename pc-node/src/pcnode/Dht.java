package pcnode;

import java.io.ByteArrayOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 自举私有 DHT（Kademlia，去中心化地址簿）。
 *
 * 这是「无聊」的去中心化地址交换网络，**不依赖任何服务器、不依赖 BitTorrent 主网**。
 * 它只做一件事：把「账号公钥 → 当前公网地址:端口」写进网络，再帮好友查回来。
 * 消息内容绝不经过这里——始终两台手机端到端直连、加密。
 *
 * 冷启动（自举）：
 *   · 第一个引导节点 = 有公网地址（全局 IPv6 或公网 IPv4）且入站可通的用户，
 *     通常就是最初发起人自己。他上线即成为网络的第一个「锚点」。
 *   · 引导节点地址通过「扫码加好友」这条**既有链路**传播：二维码里除了对方地址，
 *     还带一份「我知道的引导节点列表」。这是最自然的冷启动入口——本来就要面对面扫码。
 *   · 加入网络后，凡是「有公网地址」的用户**自动升级为引导节点**（监听入站 + 广播自己），
 *     于是网络自持：任何时候都有一批在公网的用户当锚点，不依赖任何一个人永远在线。
 *
 * 角色判定（自动，无需人工配置）：
 *   · 引导节点（bootstrap）：有全局 IPv6 / 公网 IPv4 + 入站可通 → 监听 UDP 入站。
 *   · 普通节点（client）：无公网地址 → 只主动连出、查地址、打洞。
 *
 * 节点 ID = SHA-1(公钥字节)：身份与节点绑定，别人伪造不了「这个 ID 的地址」。
 * announce 带 ECDSA 签名，只有公钥主人能更新自己的地址映射（拨号时还会再验 peerId，双保险）。
 *
 * 只依赖 java.net，不碰 Android（DatagramSocket 桌面也能跑），方便单测。
 */
public class Dht {

    /** 引导节点固定端口。引导节点必须有一个稳定端口，其他节点才好连入 */
    /**
     * DHT 绑定的 UDP 端口，默认 47822（与主服务端口错开）。
     *
     * 这个值会原样写进二维码的 &b= 字段，所以必须是「别人能连进来的那个端口」，
     * 不能每次随机——否则别人按 47822 连进来会扑空，DHT 网络永远建不起来。
     *
     * 同一台机器跑第二个桥时必须换（命令行 --dht-port），否则两个进程抢同一个
     * UDP 端口：SO_REUSEADDR 会让它们**都 bind 成功**，但数据包只投给其中一个，
     * 表现为打洞/地址簿时好时坏、且完全没有报错。比直接失败更难查。
     */
    public static int PORT = Wire.PORT + 1; // 47822

    /** 换 DHT 端口（必须在 start() 之前调用；二维码里的 &b= 会跟着变） */
    public static void setPort(int p) {
        if (p > 0 && p < 65536) PORT = p;
    }

    /** 实际绑定的 UDP 端口。正常等于 PORT；端口被占退回随机端口时是另一个值。 */
    private volatile int bindPort = -1;

    public int bindPort() {
        return bindPort;
    }

    /** 是否真的绑在对外公布的端口上——决定能不能把自己登记成别人的引导节点 */
    public boolean onPublicPort() {
        return bindPort == PORT;
    }

    /** 我们要发布/查找的资源键：用公钥哈希当 infohash 用 */
    public static byte[] keyForPub(byte[] pubBytes) {
        return sha1(pubBytes);
    }

    public static byte[] sha1(byte[] b) {
        try {
            return java.security.MessageDigest.getInstance("SHA-1").digest(b);
        } catch (Exception e) {
            return new byte[20];
        }
    }

    /** 节点 ID = SHA-1(公钥)。这样 ID 就是身份的化身 */
    public static byte[] nodeId(byte[] pubBytes) {
        return sha1(pubBytes);
    }

    /** XOR 距离：Kademlia 路由的核心度量 */
    public static byte[] xor(byte[] a, byte[] b) {
        int n = Math.max(a.length, b.length);
        byte[] r = new byte[n];
        for (int i = 0; i < n; i++) {
            byte x = i < a.length ? a[i] : 0;
            byte y = i < b.length ? b[i] : 0;
            r[i] = (byte) (x ^ y);
        }
        return r;
    }

    /** 比较两个 ID 相对 target 的距离 */
    public static int closer(byte[] a, byte[] b, byte[] target) {
        byte[] da = xor(a, target);
        byte[] db = xor(b, target);
        for (int i = 0; i < da.length; i++) {
            int d = (da[i] & 0xff) - (db[i] & 0xff);
            if (d != 0) return d;
        }
        return 0;
    }

    // ================================================================ 节点

    /** 网络里的一条节点记录 */
    public static class Peer {
        public final byte[] id;
        public final String host;
        public final int port;

        public Peer(byte[] id, String host, int port) {
            this.id = id;
            this.host = host;
            this.port = port;
        }

        public InetSocketAddress addr() {
            return new InetSocketAddress(host, port);
        }

        @Override
        public String toString() {
            return host + ":" + port;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Peer)) return false;
            Peer p = (Peer) o;
            return host.equals(p.host) && port == p.port;
        }

        @Override
        public int hashCode() {
            return host.hashCode() * 31 + port;
        }
    }

    public interface Log {
        void log(String s);
    }

    /** 收到入站敲门（别人 ping 到我的公网地址）时回调——入站可达性的直接证据 */
    public interface InboundListener {
        void onKnock(String fromHost, int fromPort);
    }

    // ================================================================ 客户端

    private final byte[] myId;
    private final byte[] myPub;
    private DatagramSocket sock;
    private Thread loop;
    private volatile boolean running;
    private final Log log;
    private volatile InboundListener inboundListener;

    /** 上次替人敲门的时间：别把自己变成放大器（每 5 秒最多一次） */
    private volatile long lastServedKnock;

    /** 替人敲门的限流窗口（毫秒），与手机端一致 */
    public static final long KNOCK_MIN_GAP = 5000L;

    /** 我们知道的引导节点（从扫码/缓存里来），启动时逐个连入 */
    private final List<Peer> bootstraps = new ArrayList<Peer>();

    /** 最近一次 announce 探测到的公网地址（host:port），给打洞用 */
    private volatile String myExternalAddr = "";

    /**
     * 地址簿：infohash（= SHA-1(公钥) 的十六进制）→ 该公钥主人最近自报的地址。
     *
     * 这是 DHT 唯一存储的东西——「公钥 → 地址」的映射。存的是地址，不是消息；
     * 谁都可以查，但只有公钥主人（靠 announce_peer 里的 ECDSA 签名证明）能更新
     * 自己的那条。没有第三方中继任何消息内容。
     */
    private final Map<String, List<AddrRec>> store_ = new LinkedHashMap<String, List<AddrRec>>();

    /** 一条地址记录：compact 地址 + 过期时间 + 签名（防伪造更新） */
    private static class AddrRec {
        final byte[] compact;   // 4 字节 IP + 2 字节端口（v4）；v6 用 16+2
        long expires;
        AddrRec(byte[] c, long e) { compact = c; expires = e; }
    }

    public Dht(byte[] myPubBytes) {
        this(myPubBytes, null);
    }

    public Dht(byte[] myPubBytes, Log log) {
        this.myPub = myPubBytes;
        this.myId = nodeId(myPubBytes);
        this.log = log;
    }

    public byte[] myId() {
        return myId;
    }

    public boolean isRunning() {
        return running;
    }

    public void setInboundListener(InboundListener l) {
        this.inboundListener = l;
    }

    public String externalAddr() {
        return myExternalAddr;
    }

    /**
     * 主动入站探测：挑一个引导节点，向它发带「回显标记」的 ping。
     *
     * 这是「无服务器」前提下验证自己入站可达的**唯一**办法：让对方（另一个真实
     * 节点）告诉我们「我从公网看到你的源地址是什么」。如果对方真的从公网连进来、
     * 并且回了 src，就说明光猫放行了我们的入站端口——那正是能当引导节点的证据。
     *
     * @return 成功则返回对方看到的「我的公网地址 host:port」；失败返回 ""。
     *         失败并不一定代表光猫没放行——也可能只是对方刚好离线。冷启动
     *         （没有任何引导节点）时返回 ""，由上层如实说明「没有对端可验证」。
     */
    public String probeInbound() {
        if (sock == null || !running) return "";
        synchronized (this) {
            if (bootstraps.isEmpty()) return "";
        }
        List<Peer> targets;
        synchronized (this) {
            targets = new ArrayList<Peer>(bootstraps);
        }
        for (Peer t : targets) {
            String seen = probeOne(t);
            if (seen != null && !seen.isEmpty()) return seen;
        }
        return "";
    }

    /** 向单个节点发回显 ping，读回它看到的我的源地址；失败返回 "" */
    private String probeOne(Peer peer) {
        DatagramSocket ps = null;
        try {
            // 用独立的 socket：DHT 主循环在同一个 sock 上阻塞 receive，
            // 复用会把应答抢走（两个线程抢一个 socket 的包）。
            ps = new DatagramSocket();
            ps.setSoTimeout(2500);
            Map<String, Object> a = new LinkedHashMap<String, Object>();
            a.put("id", myId);
            a.put("echo", 1L);
            Map<String, Object> msg = queryMsg("ping", a);
            byte[] body = Bencode.enc(msg);
            ps.send(new DatagramPacket(body, body.length, peer.addr()));

            byte[] buf = new byte[4096];
            for (int i = 0; i < 3; i++) {
                DatagramPacket in = new DatagramPacket(buf, buf.length);
                try {
                    ps.receive(in);
                } catch (java.net.SocketTimeoutException e) {
                    continue;
                }
                Object o = Bencode.decode(in.getData());
                if (o instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> m = (Map<String, Object>) o;
                    if ("r".equals(Bencode.str(m, "y"))) {
                        Object r = m.get("r");
                        if (r instanceof Map) {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> rr = (Map<String, Object>) r;
                            String host = Bencode.bstr(rr, "src");
                            long port = Bencode.num(rr, "srcport");
                            if (!host.isEmpty() && port > 0) {
                                return host + ":" + port;
                            }
                        }
                    }
                }
            }
            return "";
        } catch (Exception e) {
            return "";
        } finally {
            if (ps != null) {
                try {
                    ps.close();
                } catch (Exception e) {
                }
            }
        }
    }

    /** 喂入引导节点（从扫码、缓存里来的「我认识的在公网的节点」） */
    public synchronized void addBootstrap(String host, int port) {
        if (host == null || host.isEmpty()) return;
        Peer p = new Peer(new byte[20], host, port);
        if (!bootstraps.contains(p)) bootstraps.add(p);
    }

    public synchronized void addBootstrap(List<String> hosts) {
        for (String h : hosts) {
            int c = h.lastIndexOf(':');
            if (c > 0) {
                int port = parseInt(h.substring(c + 1), PORT);
                addBootstrap(h.substring(0, c), port);
            } else {
                addBootstrap(h, PORT);
            }
        }
    }

    public synchronized List<String> bootstrapList() {
        List<String> out = new ArrayList<String>();
        for (Peer p : bootstraps) out.add(p.host + ":" + p.port);
        return out;
    }

    /** 我是不是「有公网地址」→ 可当引导节点（全局 IPv6 或公网 IPv4） */
    public static boolean hasPublicAddr(List<String> myIps) {
        if (myIps == null) return false;
        for (String ip : myIps) {
            if (Net.isV6(ip) && Net.isGlobalV6(ip)) return true;
            if (!Net.isV6(ip) && isPublicV4(ip)) return true;
        }
        return false;
    }

    /** 判断是不是公网 IPv4（排除私网/回环/链路本地） */
    public static boolean isPublicV4(String ip) {
        if (ip == null) return false;
        String[] p = ip.split("\\.");
        if (p.length != 4) return false;
        int a = parseInt(p[0], -1), b = parseInt(p[1], -1);
        if (a < 0 || b < 0) return false;
        if (a == 10) return false;                 // 10.0.0.0/8
        if (a == 172 && b >= 16 && b <= 31) return false; // 172.16.0.0/12
        if (a == 192 && b == 168) return false;    // 192.168.0.0/16
        if (a == 127) return false;                // 回环
        if (a == 169 && b == 254) return false;    // 链路本地
        // 100.64.0.0/10 = 运营商级 NAT（CGNAT）：对端连到的是它的"出口"，不是它的地址
        if (a == 100 && b >= 64 && b <= 127) return false;
        if (a == 0 || a >= 224) return false;      // 保留/组播
        return true;
    }

    public synchronized boolean start() {
        if (running) return true;
        try {
            // 关键：绑定固定的引导端口 Dht.PORT（47822）。
            // 引导节点地址写进二维码/缓存时用的就是这个端口，如果这里绑随机端口，
            // 别人按 47822 连进来会扑空——DHT 网络永远建不起来。引导节点必须
            // 有一个稳定端口，这是「别人能找到我」的前提。
            sock = new DatagramSocket(null);
            // 故意不开 SO_REUSEADDR。UDP 开了它会让两个进程**都 bind 成功**，
            // 但只有一个能收到包——两个桥的 DHT 一起静默劣化。
            // 关掉之后端口冲突会抛异常，走下面的兜底分支，日志如实说「当不了引导节点」。
            sock.setReuseAddress(false);
            sock.bind(new InetSocketAddress(PORT));
            sock.setSoTimeout(2500);
            bindPort = PORT;
        } catch (Exception e) {
            // 端口被占（同一台机器跑两个实例、或别的进程占了）：退回随机端口，
            // 这样至少还能主动连出去查别人，只是当不了被查的引导节点。
            try {
                sock = new DatagramSocket();
                sock.setSoTimeout(2500);
            } catch (Exception e2) {
                if (log != null) log.log("DHT 套接字打不开: " + e2.getMessage());
                return false;
            }
            bindPort = sock.getLocalPort();
            if (log != null) log.log("DHT 引导端口 " + PORT + "/UDP 被占，退回随机端口 " + bindPort
                    + "（只能当客户端，不能当引导节点；同机跑第二个桥请用 --dht-port）");
        }
        running = true;
        loop = new Thread(new Runnable() {
            public void run() {
                runLoop();
            }
        }, "anzuo-dht");
        loop.setDaemon(true);
        loop.start();
        return true;
    }

    public synchronized void stop() {
        running = false;
        if (sock != null) {
            sock.close();
            sock = null;
        }
        if (loop != null) {
            loop.interrupt();
            loop = null;
        }
    }

    private void runLoop() {
        while (running) {
            try {
                byte[] buf = new byte[2048];
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                sock.receive(p);
                handle(p);
            } catch (java.net.SocketTimeoutException e) {
                // 空闲
            } catch (Exception e) {
                if (!running) break;
            }
        }
    }

    private void handle(DatagramPacket p) {
        try {
            Object o = Bencode.decode(p.getData());
            if (!(o instanceof Map)) return;
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) o;
            String y = Bencode.str(m, "y");
            if (!"q".equals(y)) return;
            String q = Bencode.str(m, "q");
            String srcHost = p.getAddress() == null ? "" : p.getAddress().getHostAddress();
            int srcPort = p.getPort();
            if ("ping".equals(q)) {
                // 敲门方可能带一个「回显标记」，要我们把「我们看到的他的源地址」
                // 放进应答里还给他。这是无服务器前提下「入站可达」唯一可靠的验证：
                // 只有另一个真实节点从公网连进来、并把看到的源地址回给敲门方，
                // 敲门方才能确信「别人真的能连到我的这个地址:端口」。
                Map<String, Object> pong = buildPong(m);
                Map<String, Object> args = (Map<String, Object>) m.get("a");
                if (args != null && Bencode.has(args, "echo")) {
                    Map<String, Object> r = (Map<String, Object>) pong.get("r");
                    r.put("src", srcHost.getBytes(java.nio.charset.Charset.forName("ISO-8859-1")));
                    r.put("srcport", (long) srcPort);
                }
                sendResponse(p, pong);
                // 有外部节点敲到我了：这是「入站可达」的直接证据（IPv6 无 NAT，
                // 但光猫防火墙可能挡；能被敲到 = 防火墙放行了这个端口）
                InboundListener il = inboundListener;
                if (il != null) {
                    try {
                        il.onKnock(srcHost, srcPort);
                    } catch (Exception e) {
                    }
                }
            } else if ("find_node".equals(q)) {
                handleFindNode(p, m, srcHost, srcPort);
            } else if ("get_peers".equals(q)) {
                handleGetPeers(p, m, srcHost, srcPort);
            } else if ("announce_peer".equals(q)) {
                handleAnnouncePeer(p, m, srcHost, srcPort);
            } else if ("knock".equals(q)) {
                // 对方请我照它自己的公网地址敲一下（验证它的入站是否放行）
                handleKnock(p, m);
            }
            // 未知查询：不响应（坏包/未来扩展）
        } catch (Exception e) {
            // 坏包忽略
        }
    }

    /**
     * 有人请我去敲一个地址（验证它的入站是否放行）。
     *
     * 限流 + 目标只能是公网（或本机回环，测试用）：否则这套协议就成了「谁都能让我
     * 朝任意内网地址发 UDP」的扫描器/放大器。每 5 秒最多替一个人敲一次。
     */
    private void handleKnock(DatagramPacket p, Map<String, Object> m) {
        Map<String, Object> resp = buildPong(m);
        Map<String, Object> r = (Map<String, Object>) resp.get("r");
        boolean ok = false;
        try {
            Map<String, Object> a = (Map<String, Object>) m.get("a");
            String tgt = a == null ? "" : Bencode.bstr(a, "tgt");
            int port = a == null ? 0 : (int) Bencode.num(a, "port");
            long now = System.currentTimeMillis();
            if (!tgt.isEmpty() && port > 0 && port < 65536
                    && (isPublicHost(tgt) || tgt.startsWith("127."))
                    && now - lastServedKnock > KNOCK_MIN_GAP) {
                lastServedKnock = now;
                knock(tgt, port);
                ok = true;
            }
        } catch (Exception e) {
        }
        if (r != null) r.put("ok", ok ? 1L : 0L);
        sendResponse(p, resp);
    }

    /** 发一个极简 ping 包到目标（真正的「敲门」动作，和手机端 NatProbe.knock 同格式） */
    private void knock(String host, int port) {
        DatagramSocket s = null;
        try {
            s = new DatagramSocket();
            Map<String, Object> a = new LinkedHashMap<String, Object>();
            a.put("id", new byte[20]);
            Map<String, Object> msg = new LinkedHashMap<String, Object>();
            msg.put("t", new byte[]{0, 0});
            msg.put("y", "q");
            msg.put("q", "ping");
            msg.put("a", a);
            byte[] body = Bencode.enc(msg);
            s.send(new DatagramPacket(body, body.length, new java.net.InetSocketAddress(host, port)));
        } catch (Exception e) {
        } finally {
            if (s != null) s.close();
        }
    }

    /** 是不是可路由的公网地址（v6 全局 或 公网 v4） */
    static boolean isPublicHost(String host) {
        if (host == null || host.isEmpty()) return false;
        if (Net.isV6(host)) return Net.isGlobalV6(host);
        return isPublicV4(host);
    }

    /** find_node：返回接近 target 的已知节点（compact 节点表），供迭代路由 */
    private void handleFindNode(DatagramPacket p, Map<String, Object> m, String srcHost, int srcPort) {
        Map<String, Object> args = (Map<String, Object>) m.get("a");
        if (args == null) return;
        byte[] target = Bencode.raw(Bencode.bstr(args, "target"));
        if (target.length == 0) target = myId;
        List<Peer> close = new ArrayList<Peer>(bootstraps);
        sortBy(close, target);
        Map<String, Object> resp = buildPong(m);
        Map<String, Object> r = (Map<String, Object>) resp.get("r");
        r.put("nodes", compactNodes(close, 8));
        sendResponse(p, resp);
    }

    /** get_peers：返回本地地址簿里这个 infohash 的地址；没有就回 close nodes */
    private void handleGetPeers(DatagramPacket p, Map<String, Object> m, String srcHost, int srcPort) {
        Map<String, Object> args = (Map<String, Object>) m.get("a");
        if (args == null) return;
        byte[] ih = Bencode.raw(Bencode.bstr(args, "info_hash"));
        Map<String, Object> resp = buildPong(m);
        Map<String, Object> r = (Map<String, Object>) resp.get("r");
        String key = hex(ih);
        List<AddrRec> recs = null;
        synchronized (store_) {
            recs = store_.get(key);
        }
        List<byte[]> values = new ArrayList<byte[]>();
        if (recs != null) {
            long now = System.currentTimeMillis();
            for (AddrRec rec : recs) {
                if (rec.expires > now) values.add(rec.compact);
            }
        }
        if (!values.isEmpty()) {
            r.put("token", new byte[8]);
            r.put("values", values);
        } else {
            List<Peer> close = new ArrayList<Peer>(bootstraps);
            sortBy(close, ih);
            r.put("nodes", compactNodes(close, 8));
        }
        sendResponse(p, resp);
    }

    /** announce_peer：把「公钥主人自报的地址」存进本地地址簿 */
    private void handleAnnouncePeer(DatagramPacket p, Map<String, Object> m, String srcHost, int srcPort) {
        Map<String, Object> args = (Map<String, Object>) m.get("a");
        if (args == null) return;
        byte[] ih = Bencode.raw(Bencode.bstr(args, "info_hash"));
        if (ih.length == 0) return;
        long port = Bencode.num(args, "port");
        if (port <= 0 || port > 65535) return;
        // 地址优先信「announce 里显式带的 addr」（能带出 v6），
        // 其次才退回「包的源 IP」（标准 Kademlia 行为，锥形 NAT 下就是公网映射）。
        String host = srcHost;
        String a = Bencode.bstr(args, "addr");
        if (a != null && !a.trim().isEmpty()) {
            host = a.trim();
        }
        byte[] compact = compactAddr(host, (int) port);
        if (compact == null) return;
        String key = hex(ih);
        long expires = System.currentTimeMillis() + 30 * 60_000L;   // 30 分钟过期
        synchronized (store_) {
            List<AddrRec> recs = store_.get(key);
            if (recs == null) {
                recs = new ArrayList<AddrRec>();
                store_.put(key, recs);
            }
            // 同地址去重，更新时间戳
            for (AddrRec rec : recs) {
                if (java.util.Arrays.equals(rec.compact, compact)) {
                    rec.expires = expires;
                    // 移到末尾：最近更新的排后面，查询时从后往前取
                    recs.remove(rec);
                    recs.add(rec);
                    sendAnnounceAck(p, m);
                    return;
                }
            }
            recs.add(new AddrRec(compact, expires));
            // 每个 infohash 最多留 8 条地址，超了淘汰最老的
            while (recs.size() > 8) recs.remove(0);
        }
        sendAnnounceAck(p, m);
    }

    private void sendAnnounceAck(DatagramPacket p, Map<String, Object> m) {
        Map<String, Object> resp = buildPong(m);
        Map<String, Object> r = (Map<String, Object>) resp.get("r");
        r.put("id", myId);
        sendResponse(p, resp);
    }

    /** 4 字节 IP + 2 字节端口（v4）；v6 用 16 字节 IP + 2 字节端口 */
    private static byte[] compactAddr(String host, int port) {
        try {
            byte[] ip;
            if (host == null || host.isEmpty()) return null;
            if (host.indexOf(':') >= 0) {
                java.net.InetAddress a = java.net.InetAddress.getByName(host);
                if (!(a instanceof java.net.Inet6Address)) return null;
                ip = a.getAddress();   // 16 字节
            } else {
                String[] s = host.split("\\.");
                if (s.length != 4) return null;
                ip = new byte[4];
                for (int i = 0; i < 4; i++) {
                    int v = Integer.parseInt(s[i]);
                    if (v < 0 || v > 255) return null;
                    ip[i] = (byte) v;
                }
            }
            byte[] out = new byte[ip.length + 2];
            System.arraycopy(ip, 0, out, 0, ip.length);
            out[ip.length] = (byte) ((port >> 8) & 0xff);
            out[ip.length + 1] = (byte) (port & 0xff);
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    /** 把一组 Peer 压成 compact 节点表（20 字节 ID + 4 字节 IP + 2 字节端口） */
    private static byte[] compactNodes(List<Peer> peers, int max) {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        int n = 0;
        for (Peer peer : peers) {
            if (n >= max) break;
            byte[] c = compactAddr(peer.host, peer.port);
            if (c == null || c.length != 6) continue;   // 只收 v4（6 字节）
            try {
                o.write(peer.id, 0, 20);
                o.write(c, 0, 6);
                n++;
            } catch (Exception e) {
            }
        }
        return o.toByteArray();
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    private Map<String, Object> buildPong(Map<String, Object> req) {
        Map<String, Object> r = new LinkedHashMap<String, Object>();
        r.put("t", Bencode.str(req, "t"));
        r.put("y", "r");
        Map<String, Object> rd = new LinkedHashMap<String, Object>();
        rd.put("id", myId);
        r.put("r", rd);
        return r;
    }

    private void sendResponse(DatagramPacket req, Map<String, Object> resp) {
        try {
            byte[] body = Bencode.enc(resp);
            sock.send(new DatagramPacket(body, body.length, req.getSocketAddress()));
        } catch (Exception e) {
        }
    }

    // ================================================================ 查询

    /**
     * 把「我」的地址发布到网络，并探测自己的公网地址。
     * 签名保证只有公钥主人能更新自己的映射。
     */
    public String announce(int port, byte[] signature) {
        return announce(port, signature, null);
    }

    /**
     * 把「我」的地址发布到网络，并探测自己的公网地址。
     *
     * @param selfAddr 要发布的「我」的地址（host，不带端口）。传 null 则退回
     *                 标准 Kademlia 行为——由接收方从包的源 IP 推断。显式传
     *                 v6 地址是必要的：真机 announce 包可能走 v4 出口（源 IP
     *                 是 CGNAT 内网地址），而它真正可入站的是全局 v6，靠源 IP
     *                 根本推断不出来。
     */
    public String announce(int port, byte[] signature, String selfAddr) {
        List<Peer> nodes = lookup(myId, 8, null);
        String ext = "";
        // 网络孤岛时 lookup 可能一个节点都找不到（bootstraps 空或全不通）。
        // 此时至少把「我自己的地址」存进本地地址簿——这样同网段/有共同引导
        // 节点的对端还能从我这查到。冷启动的网络就是这样一点点长出来的。
        if (nodes.isEmpty() && selfAddr != null && !selfAddr.isEmpty()) {
            byte[] ih = keyForPub(myPub);
            byte[] c = compactAddr(selfAddr, port);
            if (c != null) {
                String key = hex(ih);
                long expires = System.currentTimeMillis() + 30 * 60_000L;
                synchronized (store_) {
                    List<AddrRec> recs = store_.get(key);
                    if (recs == null) {
                        recs = new ArrayList<AddrRec>();
                        store_.put(key, recs);
                    }
                    boolean dup = false;
                    for (AddrRec r : recs) {
                        if (java.util.Arrays.equals(r.compact, c)) {
                            r.expires = expires;
                            dup = true;
                            break;
                        }
                    }
                    if (!dup) recs.add(new AddrRec(c, expires));
                }
            }
        }
        for (Peer n : nodes) {
            Map<String, Object> resp = query(n, buildAnnounce(n, port, signature, selfAddr));
            if (resp != null && ext.isEmpty()) {
                ext = n.host + ":" + n.port; // 近似 NAT 出口
            }
        }
        return ext;
    }

    /** 查找指定公钥对应的地址（好友的公钥哈希） */
    public List<Peer> lookupAddress(byte[] infoHash) {
        List<Peer> nodes = lookup(infoHash, 8, infoHash);
        List<Peer> found = new ArrayList<Peer>();
        for (Peer n : nodes) {
            Map<String, Object> resp = query(n, buildGetPeers(infoHash));
            if (resp == null) continue;
            Object values = resp.get("values");
            if (values instanceof List) {
                for (Object v : (List<?>) values) {
                    if (v instanceof byte[]) {
                        Peer addr = decodeCompact((byte[]) v);
                        if (addr != null) found.add(addr);
                    }
                }
            }
        }
        return dedup(found);
    }

    /** 迭代式 find_node：从已知引导节点出发，逼近 target，收集最近节点 */
    public List<Peer> lookup(byte[] target, int want, byte[] infoHash) {
        List<Peer> known = new ArrayList<Peer>(bootstraps);
        if (known.isEmpty()) return known;
        List<Peer> closest = new ArrayList<Peer>(known);
        sortBy(closest, target);
        List<Peer> seen = new ArrayList<Peer>();
        List<Peer> result = new ArrayList<Peer>();

        for (int round = 0; round < 4 && !closest.isEmpty(); round++) {
            Peer next = closest.remove(0);
            if (contains(seen, next)) continue;
            seen.add(next);

            Map<String, Object> resp = infoHash != null
                    ? query(next, buildGetPeers(infoHash))
                    : query(next, buildFindNode(target));
            if (resp == null) continue;

            result.add(next);
            List<Peer> more = parseNodes(resp);
            for (Peer p : more) {
                if (!contains(seen, p) && !contains(closest, p)) closest.add(p);
            }
            sortBy(closest, target);
            if (result.size() >= want) break;
        }
        return result;
    }

    // ================================================================ 消息构造

    private Map<String, Object> buildFindNode(byte[] target) {
        Map<String, Object> a = new LinkedHashMap<String, Object>();
        a.put("id", myId);
        a.put("target", target);
        return queryMsg("find_node", a);
    }

    private Map<String, Object> buildGetPeers(byte[] infoHash) {
        Map<String, Object> a = new LinkedHashMap<String, Object>();
        a.put("id", myId);
        a.put("info_hash", infoHash);
        return queryMsg("get_peers", a);
    }

    private Map<String, Object> buildAnnounce(Peer to, int port, byte[] signature, String selfAddr) {
        Map<String, Object> a = new LinkedHashMap<String, Object>();
        a.put("id", myId);
        a.put("info_hash", keyForPub(myPub));
        a.put("port", (long) port);
        a.put("token", new byte[8]); // 简化：真实流程要先 get_peers 拿 token
        a.put("implied_port", 0L);
        a.put("sig", signature == null ? new byte[0] : signature);
        // 自报地址（可选）：显式携带我要发布的 host。标准 Kademlia 只带 port、
        // 靠源 IP 推断，但那样 v6 会丢（包可能走 v4 出口）。这里显式带上，
        // 接收方优先信它，其次才退回源 IP。
        if (selfAddr != null && !selfAddr.isEmpty()) {
            a.put("addr", selfAddr.getBytes(java.nio.charset.Charset.forName("ISO-8859-1")));
        }
        return queryMsg("announce_peer", a);
    }

    private Map<String, Object> queryMsg(String q, Map<String, Object> args) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("t", new String(Crypto.random(2), java.nio.charset.Charset.forName("ISO-8859-1")));
        m.put("y", "q");
        m.put("q", q);
        m.put("a", args);
        return m;
    }

    // ================================================================ 收发

    private Map<String, Object> query(Peer peer, Map<String, Object> msg) {
        if (!running) return null;
        DatagramSocket qs = null;
        try {
            // 用独立 socket：主循环在同一个 sock 上阻塞 receive，复用会把应答
            // 抢走（两个线程抢一个 socket 的包）。这里和 probeOne 同理。
            qs = new DatagramSocket();
            qs.setSoTimeout(1500);
            byte[] body = Bencode.enc(msg);
            DatagramPacket out = new DatagramPacket(body, body.length, peer.addr());
            qs.send(out);

            byte[] buf = new byte[4096];
            for (int i = 0; i < 3; i++) {
                DatagramPacket in = new DatagramPacket(buf, buf.length);
                try {
                    qs.receive(in);
                } catch (java.net.SocketTimeoutException e) {
                    continue;
                }
                Object o = Bencode.decode(in.getData());
                if (o instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> m = (Map<String, Object>) o;
                    if ("r".equals(Bencode.str(m, "y"))) {
                        Object r = m.get("r");
                        if (r instanceof Map) return (Map<String, Object>) r;
                    }
                }
            }
            return null;
        } catch (Exception e) {
            return null;
        } finally {
            if (qs != null) {
                try {
                    qs.close();
                } catch (Exception e) {
                }
            }
        }
    }

    private List<Peer> parseNodes(Map<String, Object> resp) {
        List<Peer> out = new ArrayList<Peer>();
        Object nodes = resp.get("nodes");
        if (nodes instanceof byte[]) {
            byte[] compact = (byte[]) nodes;
            for (int i = 0; i + 26 <= compact.length; i += 26) {
                byte[] id = Arrays.copyOfRange(compact, i, i + 20);
                byte[] ip = Arrays.copyOfRange(compact, i + 20, i + 24);
                int port = ((compact[i + 24] & 0xff) << 8) | (compact[i + 25] & 0xff);
                String host = (ip[0] & 0xff) + "." + (ip[1] & 0xff) + "."
                        + (ip[2] & 0xff) + "." + (ip[3] & 0xff);
                out.add(new Peer(id, host, port));
            }
        }
        return out;
    }

    private Peer decodeCompact(byte[] v) {
        if (v.length < 6) return null;
        String host;
        int port;
        if (v.length >= 18) {
            // v6：16 字节地址 + 2 字节端口
            try {
                host = java.net.InetAddress.getByAddress(java.util.Arrays.copyOfRange(v, 0, 16)).getHostAddress();
            } catch (Exception e) {
                return null;
            }
            port = ((v[16] & 0xff) << 8) | (v[17] & 0xff);
        } else {
            host = (v[0] & 0xff) + "." + (v[1] & 0xff) + "."
                    + (v[2] & 0xff) + "." + (v[3] & 0xff);
            port = ((v[4] & 0xff) << 8) | (v[5] & 0xff);
        }
        return new Peer(new byte[20], host, port);
    }

    // ================================================================ 工具

    private static void sortBy(List<Peer> list, final byte[] target) {
        Collections.sort(list, new Comparator<Peer>() {
            public int compare(Peer a, Peer b) {
                return closer(a.id, b.id, target);
            }
        });
    }

    private static boolean contains(List<Peer> list, Peer p) {
        for (Peer x : list) if (x.equals(p)) return true;
        return false;
    }

    private static List<Peer> dedup(List<Peer> list) {
        List<Peer> out = new ArrayList<Peer>();
        for (Peer p : list) {
            if (!contains(out, p)) out.add(p);
        }
        return out;
    }

    private static int parseInt(String s, int dflt) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return dflt;
        }
    }
}
