package pcnode;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * PC 版传输层：协议与安卓端 com.anzuo.app.Net 完全一致（HELLO/HI/SNAP/PUSH/ACK
 * 握手，chat 常驻长连接），只去掉了 android.* 依赖（Looper 主线程检测、Log）。
 *
 * 一个端口 47821 两种连接：
 *   sync —— 交换账本事件，握手完就结束；
 *   chat —— 常驻长连接：消息、ONLINE 通告、保活都走它。
 */
public class Net {

    public interface Sink {
        List<Wire.Ev> all();
        void onMerge(List<Wire.Ev> incoming);
        void onPeer(int active);
    }

    public interface Traffic {
        void onTraffic(long up, long down, boolean own);
    }

    public interface ChatHandler {
        void onChat(Link link);
    }

    // ================================================================ 长连接
    /** 能力位：会收发直连二进制帧（`@AUD`/`@VFR` + 定长裸字节） */
    public static final String CAP_BIN = "b";
    /** 能力位：认识二进制桥转发帧（`@RTO`/`@RFR` + 定长裸字节） */
    public static final String CAP_RELAY = "r";

    public static class Link {
        public final Socket socket;
        /**
         * 按字节读的行读取器（不再是 BufferedReader）。
         *
         * 换成字节流的原因：二进制帧 `@VFR 12 640x360 5120\n<5120B>` 的行头之后
         * 是裸字节，BufferedReader 会因为内部缓冲把后面那 5120 字节提前吞走，
         * 再想按字节取就读不到了。这个读取器自己管缓冲，读行和读定长块共用
         * 同一个缓冲，两者不会互相偷字节。
         */
        public final LineReader in;
        public final OutputStream out;
        public String peerId = "";
        public String peerPub = "";
        public String peerName = "";
        public String peerAddr = "";
        public String myAddr = "";
        /** 对端会收发直连二进制帧（能力位 "b"） */
        public volatile boolean bin;
        /** 对端认识二进制桥转发帧 @RTO/@RFR（能力位 "r"） */
        public volatile boolean binRelay;
        public volatile boolean inbound;
        public volatile long lastIn = System.currentTimeMillis();
        /** 最近一次发 PING 的时刻；0 = 当前没有在等 PONG。
         *
         * 收到**任何**入站字节都会清零（见 read()/readChunk()），所以
         * 「pingAt 不为 0 且已经过去 PING_WAIT」就等于「这条链路这么久
         * 一个字节都没回来」——这是移动网下识别半开连接最快的信号，
         * 比等内核 TCP 重传（分钟级）快一个数量级。 */
        public volatile long pingAt;
        public volatile boolean closed;
        public volatile String closeReason = "";
        public int dirExpect;
        public final List<Wire.Ev> dirBuf = new ArrayList<Wire.Ev>();
        volatile long up, down;
        private java.util.concurrent.ExecutorService writer;

        Link(Socket s, LineReader in, OutputStream out) {
            this.socket = s;
            this.in = in;
            this.out = out;
        }

        public void post(final String line) {
            if (closed) return;
            synchronized (this) {
                if (writer == null) {
                    writer = java.util.concurrent.Executors.newSingleThreadExecutor(
                            new java.util.concurrent.ThreadFactory() {
                                public Thread newThread(Runnable r) {
                                    Thread t = new Thread(r, "pcnode-write");
                                    t.setDaemon(true);
                                    return t;
                                }
                            });
                }
            }
            try {
                writer.execute(new Runnable() {
                    public void run() { send(line); }
                });
            } catch (Exception e) {
                send(line);
            }
        }

        public synchronized boolean send(String line) {
            if (closed) return false;
            try {
                out.write(line.getBytes("UTF-8"));
                out.write('\n');
                out.flush();
                up += len(line);
                return true;
            } catch (Exception e) {
                log("send 写失败 peer=" + shortPeer() + " 异常=" + e.getClass().getSimpleName());
                closed = true;
                closeReason = "写失败：" + e.getClass().getSimpleName();
                closeQuietly(socket);
                return false;
            }
        }

        /**
         * 发「行头 + 定长裸字节」的帧（能力位 "b"/"r" 才可用）。
         *
         * 线上：`<head> <n>\n` 紧跟 n 字节。调用方给 head 时不带长度，这里补。
         * 直连的 @AUD/@VFR 和经桥的 @RTO/@RFR 都走这一个出口。
         */
        public synchronized boolean sendBin(String head, byte[] body) {
            if (closed || body == null) return false;
            String h = head + " " + body.length;
            try {
                out.write(h.getBytes("UTF-8"));
                out.write('\n');
                out.write(body);
                out.flush();
                up += len(h) + body.length;
                return true;
            } catch (Exception e) {
                log("sendBin 写失败 peer=" + shortPeer() + " bytes=" + body.length);
                closed = true;
                closeReason = "写失败：" + e.getClass().getSimpleName();
                closeQuietly(socket);
                return false;
            }
        }

        /** 读 n 字节原始负载；断流返回 null */
        public byte[] readChunk(int n) {
            try {
                byte[] b = in.readChunk(n);
                down += n;
                lastIn = System.currentTimeMillis();
                pingAt = 0;
                return b;
            } catch (Exception e) {
                closed = true;
                closeReason = "读二进制块失败：" + e.getClass().getSimpleName();
                return null;
            }
        }

        public String read() {
            try {
                String l = in.readLine();
                if (l == null) {
                    closed = true;
                    closeReason = "对方关闭了连接（读到头）";
                } else {
                    down += len(l);
                    lastIn = System.currentTimeMillis();
                    pingAt = 0;
                }
                return l;
            } catch (java.net.SocketTimeoutException e) {
                return "";
            } catch (Exception e) {
                closed = true;
                closeReason = "读失败：" + e.getClass().getSimpleName();
                return null;
            }
        }

        public void close() {
            closed = true;
            synchronized (this) {
                if (writer != null) writer.shutdownNow();
                writer = null;
            }
            closeQuietly(socket);
        }

        private String shortPeer() {
            return peerId == null ? "?" : (peerId.length() > 8 ? peerId.substring(0, 8) : peerId);
        }
    }

    // ================================================================ 字节级读行器
    /**
     * 按 '\n' 切行，同时支持「读 n 字节裸负载」。
     *
     * 与安卓端 com.anzuo.app.Net.LineReader 同源：文本帧的线上字节与原来
     * BufferedReader+OutputStreamWriter 完全一致（UTF-8，'\n' 结尾），
     * 区别只是这条路也能安全地夹裸二进制——读行与读定长块共用同一份缓冲，
     * 谁也不会把对方要的字节提前吃掉。
     */
    public static final class LineReader {
        /**
         * 单行上限 2 MB。协议里最长的行是 64 KB 媒体块的 base64（约 90 KB），
         * 2 MB 给足余量又封了顶——不限长的话，对端一个不带 \n 的流就能把内存吃光
         * （OOM 是 Error，外面 catch(Exception) 接不住，进程直接没）。
         */
        public static final int MAX_LINE = 2 * 1024 * 1024;

        private final InputStream in;
        private final byte[] buf = new byte[16384];
        private int pos = 0, len = 0;
        private final ByteArrayOutputStream line = new ByteArrayOutputStream(512);

        public LineReader(InputStream in) {
            this.in = in;
        }

        /** 读一行（不含换行）。流结束返回 null；SocketTimeoutException 原样抛出 */
        public String readLine() throws java.io.IOException {
            while (true) {
                if (pos >= len) {
                    len = in.read(buf, 0, buf.length);
                    pos = 0;
                    if (len < 0) {
                        len = 0;
                        return null;
                    }
                    if (len == 0) continue;
                }
                int b = buf[pos++] & 0xFF;
                if (b == '\n') {
                    byte[] a = line.toByteArray();
                    line.reset();
                    int n = a.length;
                    if (n > 0 && a[n - 1] == '\r') n--;
                    return new String(a, 0, n, "UTF-8");
                }
                line.write(b);
                if (line.size() > MAX_LINE) {
                    line.reset();
                    throw new java.io.IOException("行超长（>" + MAX_LINE + "），断开这个对端");
                }
            }
        }

        /** 读 n 字节原始负载（跨缓冲区拼接）。中途断流抛 EOFException */
        public byte[] readChunk(int n) throws java.io.IOException {
            if (n < 0) throw new java.io.IOException("负数长度");
            byte[] out = new byte[n];
            int got = 0;
            while (got < n) {
                if (pos >= len) {
                    len = in.read(buf, 0, buf.length);
                    pos = 0;
                    if (len <= 0) throw new java.io.EOFException("读到一半连接断了");
                }
                int c = Math.min(n - got, len - pos);
                System.arraycopy(buf, pos, out, got, c);
                pos += c;
                got += c;
            }
            return out;
        }
    }

    /** 往 OutputStream 写一行 UTF-8 文本并 flush */
    private static void writeLine(OutputStream out, String s) throws Exception {
        out.write(s.getBytes("UTF-8"));
        out.write('\n');
        out.flush();
    }

    public static class Result {
        public boolean ok;
        public String reason = "";
        public int kind = K_OTHER;
        public int height;
        public String tip = "";
        public int received;
        public int sent;
        public long bytesDown;
        public long bytesUp;
        public List<Wire.Ev> merged = new ArrayList<Wire.Ev>();
    }

    // 分诊用错误种类（与安卓端 JoinDiag 常量一致）
    public static final int K_OK = 0;
    public static final int K_REFUSED = 1;
    public static final int K_TIMEOUT = 2;
    public static final int K_NO_ROUTE = 3;
    public static final int K_OTHER = 4;

    private static int len(String s) {
        try {
            return s.getBytes("UTF-8").length + 1;
        } catch (Exception e) {
            return s.length() + 1;
        }
    }

    static void log(String s) {
        System.out.println("[net] " + s);
    }

    // ================================================================= 服务端
    public static class Server {
        private ServerSocket ss;
        private Thread loop;
        private volatile boolean running;
        private final Sink sink;
        private final Set<Socket> clients = Collections.synchronizedSet(new HashSet<Socket>());
        private volatile String lastError = "";
        public Traffic traffic;
        public ChatHandler chat;
        public int port = Wire.PORT;
        public String myId = "";
        public String myPub = "";
        public String myName = "";

        public Server(Sink s) {
            sink = s;
        }

        public boolean isRunning() { return running; }
        public int peers() { return clients.size(); }
        public String lastError() { return lastError; }

        public synchronized boolean start() {
            if (running) return true;
            ss = bindDual(port);
            if (ss == null) return false;
            running = true;
            loop = new Thread(new Runnable() {
                public void run() { acceptLoop(); }
            }, "pcnode-accept");
            loop.setDaemon(true);
            loop.start();
            return true;
        }

        private ServerSocket bindDual(int port) {
            ServerSocket s6 = null;
            try {
                s6 = new ServerSocket();
                s6.setReuseAddress(true);
                s6.bind(new InetSocketAddress(java.net.InetAddress.getByName("::"), port), 16);
                s6.setSoTimeout(800);
                lastError = "";
                return s6;
            } catch (Exception e6) {
                closeQuietly(s6);
                try {
                    ServerSocket s4 = new ServerSocket();
                    s4.setReuseAddress(true);
                    s4.bind(new InetSocketAddress(port), 16);
                    s4.setSoTimeout(800);
                    lastError = "";
                    return s4;
                } catch (Exception e4) {
                    lastError = String.valueOf(e4.getMessage());
                    return null;
                }
            }
        }

        public synchronized void stop() {
            running = false;
            closeQuietly(ss);
            ss = null;
            synchronized (clients) {
                for (Socket s : clients) closeQuietly(s);
                clients.clear();
            }
            if (loop != null) { loop.interrupt(); loop = null; }
        }

        private void acceptLoop() {
            while (running) {
                Socket s = null;
                try {
                    s = ss.accept();
                } catch (java.net.SocketTimeoutException te) {
                    continue;
                } catch (Exception e) {
                    if (running) lastError = String.valueOf(e.getMessage());
                    break;
                }
                if (s == null) continue;
                handle(s);
            }
        }

        private void handle(final Socket s) {
            clients.add(s);
            sink.onPeer(clients.size());
            new Thread(new Runnable() {
                public void run() {
                    long up = 0, down = 0;
                    Link link = null;
                    boolean own = false;
                    boolean chatMode = false;   // chat 长连接由 onChat 的 readLoop 线程接管，本线程不关
                    try {
                        s.setSoTimeout(0);
                        s.setTcpNoDelay(true);
                        LineReader in = new LineReader(s.getInputStream());
                        OutputStream out = s.getOutputStream();

                        String hello = in.readLine();
                        if (hello == null) return;
                        down += len(hello);
                        String[] h = hello.split("\t", -1);
                        if (h.length < 5 || !"HELLO".equals(h[0])) return;
                        if (!Wire.genesis16().equals(h[2])) {
                            String bye = "BYE\tgenesis-mismatch";
                            writeLine(out, bye); up += len(bye);
                            return;
                        }
                        String mode = h.length > 5 ? h[5] : "sync";
                        String peerId = h.length > 6 ? Wire.unesc(h[6]) : "";
                        String peerPub = h.length > 7 ? h[7] : "";
                        String peerName = h.length > 8 ? new String(Base64.decode(h[8]), "UTF-8") : "";
                        // 第 10 字段：对端能力。b = 直连二进制帧，r = 二进制桥转发帧
                        String peerCap = h.length > 9 && h[9] != null ? h[9] : "";
                        boolean peerBin = peerCap.indexOf('b') >= 0;
                        boolean peerRelay = peerCap.indexOf('r') >= 0;

                        if (!"chat".equals(mode)) s.setSoTimeout(30000);

                        if ("chat".equals(mode) && chat != null) {
                            own = true;
                            String hi = "HI\t" + myId + "\t" + myPub + "\t"
                                    + Base64.encodeUrl(myName.getBytes("UTF-8"))
                                    + "\t" + s.getInetAddress().getHostAddress()
                                    + "\t" + CAP_BIN + CAP_RELAY;
                            writeLine(out, hi); up += len(hi);

                            link = new Link(s, in, out);
                            link.inbound = true;
                            link.peerId = peerId;
                            link.peerPub = peerPub;
                            link.peerName = peerName;
                            link.peerAddr = s.getInetAddress().getHostAddress() + ":" + Wire.PORT;
                            link.bin = peerBin;
                            link.binRelay = peerRelay && peerBin;
                            chatMode = true;   // 长连接：交给 onChat 的 readLoop 管理，不在此 close
                            chat.onChat(link);
                            return;
                        }

                        // 账本同步（一次性）
                        List<Wire.Ev> mine = sink.all();
                        String head = "SNAP\t" + Wire.genesis16() + "\t" + Wire.height(mine)
                                + "\t" + Wire.tip(mine) + "\t" + mine.size();
                        writeLine(out, head); up += len(head);
                        for (Wire.Ev e : mine) {
                            String l = "EVT\t" + Wire.enc(e);
                            writeLine(out, l); up += len(l);
                        }
                        out.write("END\n".getBytes("UTF-8")); out.flush(); up += len("END");

                        String push = in.readLine();
                        if (push != null) {
                            down += len(push);
                            String[] p = push.split("\t", -1);
                            if (p.length >= 2 && "PUSH".equals(p[0])) {
                                int n = parseInt(p[1], 0);
                                List<Wire.Ev> incoming = new ArrayList<Wire.Ev>();
                                for (int i = 0; i < n; i++) {
                                    String l = in.readLine();
                                    if (l == null) break;
                                    down += len(l);
                                    if (!l.startsWith("EVT\t")) continue;
                                    Wire.Ev e = Wire.dec(l.substring(4));
                                    if (e != null) incoming.add(e);
                                }
                                if (!incoming.isEmpty()) sink.onMerge(incoming);
                                List<Wire.Ev> now = sink.all();
                                String ack = "ACK\t" + Wire.height(now) + "\t" + Wire.tip(now);
                                writeLine(out, ack); up += len(ack);
                            }
                        }
                    } catch (Exception e) {
                        // 对端走了就直接结束
                    } finally {
                        if (chatMode) {
                            // chat 长连接：socket 与 Link 生命周期由 onChat 里的 readLoop 管理，
                            // 结束时 Link.close() 会关 socket。这里不 close、不移除、不记账。
                            return;
                        }
                        if (link != null) {
                            link.close();
                            up += link.up;
                            down += link.down;
                        }
                        closeQuietly(s);
                        clients.remove(s);
                        sink.onPeer(clients.size());
                        if (traffic != null) traffic.onTraffic(up, down, own);
                    }
                }
            }, "pcnode-peer").start();
        }
    }

    // ================================================================= 客户端
    public static Result sync(String host, int port, List<Wire.Ev> mine, int timeoutMs) {
        Result r = new Result();
        Socket s = new Socket();
        LineReader in = null;
        OutputStream out = null;
        try {
            s.connect(new InetSocketAddress(host, port), Math.min(8000, timeoutMs));
            s.setSoTimeout(timeoutMs);
            s.setTcpNoDelay(true);
            in = new LineReader(s.getInputStream());
            out = s.getOutputStream();

            String hello = "HELLO\t2\t" + Wire.genesis16() + "\t" + Wire.height(mine)
                    + "\t" + Wire.tip(mine) + "\tsync\t\t\t";
            writeLine(out, hello);
            r.bytesUp += len(hello);

            String head = in.readLine();
            if (head == null) { r.reason = "对方没有应答"; return r; }
            r.bytesDown += len(head);
            String[] h = head.split("\t", -1);
            if (h.length >= 2 && "BYE".equals(h[0])) {
                r.reason = "这不是无聊的链（创世哈希不匹配）"; return r;
            }
            if (h.length < 5 || !"SNAP".equals(h[0])) { r.reason = "握手失败"; return r; }
            if (!Wire.genesis16().equals(h[1])) {
                r.reason = "这不是无聊的链（创世哈希不匹配）"; return r;
            }
            int n = parseInt(h[4], 0);
            List<Wire.Ev> incoming = new ArrayList<Wire.Ev>();
            for (int i = 0; i < n; i++) {
                String l = in.readLine();
                if (l == null) break;
                r.bytesDown += len(l);
                if (l.startsWith("EVT\t")) {
                    Wire.Ev e = Wire.dec(l.substring(4));
                    if (e != null) incoming.add(e);
                }
            }
            String end = in.readLine();
            if (end != null) r.bytesDown += len(end);

            r.received = incoming.size();
            List<Wire.Ev> merged = Wire.merge(mine, incoming);

            List<Wire.Ev> send = new ArrayList<Wire.Ev>();
            Set<String> seen = new HashSet<String>();
            for (Wire.Ev e : incoming) seen.add(e.hash);
            for (Wire.Ev e : mine) if (!seen.contains(e.hash)) send.add(e);
            StringBuilder sb = new StringBuilder();
            sb.append("PUSH\t").append(send.size()).append("\n");
            for (Wire.Ev e : send) sb.append("EVT\t").append(Wire.enc(e)).append("\n");
            out.write(sb.toString().getBytes("UTF-8")); out.flush();
            r.bytesUp += len(sb.toString());
            r.sent = send.size();

            String ack = in.readLine();
            if (ack != null) r.bytesDown += len(ack);

            r.ok = true;
            r.merged = merged;
            r.height = Wire.height(merged);
            r.tip = Wire.tip(merged);
            return r;
        } catch (java.net.SocketTimeoutException e) {
            r.kind = K_TIMEOUT;
            r.reason = "连接超时：8 秒内对方没有任何回应";
            return r;
        } catch (java.net.NoRouteToHostException e) {
            r.kind = K_NO_ROUTE;
            r.reason = "没有到 " + host + " 的路由";
            return r;
        } catch (java.net.ConnectException e) {
            r.kind = K_REFUSED;
            r.reason = host + ":" + port + " 拒绝连接";
            return r;
        } catch (Exception e) {
            r.kind = K_OTHER;
            r.reason = String.valueOf(e.getMessage());
            return r;
        } finally {
            closeQuietly(s);
        }
    }

    public static class Open {
        public Link link;
        public int kind = K_OTHER;
        public String reason = "";
    }

    public static Link openChat(String host, int port, String myId, String myPub,
                                String myName, int timeoutMs) {
        return openChat2(host, port, myId, myPub, myName, timeoutMs).link;
    }

    public static Open openChat2(String host, int port, String myId, String myPub,
                                 String myName, int timeoutMs) {
        Open o = new Open();
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            s.setSoTimeout(20000);
            s.setTcpNoDelay(true);
            LineReader in = new LineReader(s.getInputStream());
            OutputStream out = s.getOutputStream();
            String hello = "HELLO\t2\t" + Wire.genesis16() + "\t1\t\tchat\t"
                    + Wire.esc(myId) + "\t" + myPub + "\t"
                    + Base64.encodeUrl(myName.getBytes("UTF-8"))
                    + "\t" + CAP_BIN + CAP_RELAY;
            writeLine(out, hello);
            String hi = in.readLine();
            if (hi == null) {
                closeQuietly(s);
                o.kind = K_OTHER;
                o.reason = "连上了，但对方没有说话就断开了";
                return o;
            }
            String[] f = hi.split("\t", -1);
            if (f.length < 4 || !"HI".equals(f[0])) {
                closeQuietly(s);
                o.kind = K_OTHER;
                o.reason = "对方以「账本同步」应答，没有开聊天模式（对方节点没在跑）";
                return o;
            }
            s.setSoTimeout(0);
            Link link = new Link(s, in, out);
            link.peerId = Wire.unesc(f[1]);
            link.peerPub = f[2];
            link.peerName = new String(Base64.decode(f[3]), "UTF-8");
            if (f.length >= 5 && f[4] != null && !f[4].trim().isEmpty()) {
                link.myAddr = f[4].trim() + ":" + Wire.PORT;
            }
            // 第 6 字段：对端能力（老版本只发 5 个字段）
            String cap = f.length > 5 && f[5] != null ? f[5] : "";
            link.bin = cap.indexOf('b') >= 0;
            link.binRelay = cap.indexOf('r') >= 0 && link.bin;
            o.link = link;
            o.kind = K_OK;
            return o;
        } catch (Exception e) {
            closeQuietly(s);
            o.kind = kindOf(e);
            o.reason = String.valueOf(e.getMessage());
            return o;
        }
    }

    static int kindOf(Exception e) {
        if (e == null) return K_OTHER;
        if (e instanceof java.net.ConnectException) {
            String m = e.getMessage();
            return m != null && m.toLowerCase().contains("refused") ? K_REFUSED : K_TIMEOUT;
        }
        if (e instanceof java.net.NoRouteToHostException) return K_NO_ROUTE;
        if (e instanceof java.net.SocketTimeoutException) return K_TIMEOUT;
        String m = String.valueOf(e.getMessage()).toLowerCase();
        if (m.contains("refused")) return K_REFUSED;
        if (m.contains("unreachable") || m.contains("no route")) return K_NO_ROUTE;
        return K_OTHER;
    }

    // ================================================================ 本机地址
    public static List<String> localIps() {
        List<String> v6 = new ArrayList<String>();
        List<String> v4 = new ArrayList<String>();
        try {
            java.util.Enumeration<java.net.NetworkInterface> en =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (en != null && en.hasMoreElements()) {
                java.net.NetworkInterface ni = en.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                String n = ni.getName() == null ? "" : ni.getName();
                if (n.startsWith("tun") || n.startsWith("p2p") || n.startsWith("dummy")) continue;
                java.util.Enumeration<java.net.InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    java.net.InetAddress a = as.nextElement();
                    if (a.isLoopbackAddress() || a.isLinkLocalAddress()) continue;
                    String ip = stripScope(a.getHostAddress());
                    if (ip == null || ip.isEmpty()) continue;
                    if (a instanceof java.net.Inet6Address) {
                        if (isGlobalV6(ip) && !v6.contains(ip)) v6.add(ip);
                    } else if (a instanceof java.net.Inet4Address) {
                        if (!v4.contains(ip)) v4.add(ip);
                    }
                }
            }
        } catch (Exception e) {
        }
        List<String> all = new ArrayList<String>(v6);
        all.addAll(v4);
        return all;
    }

    /**
     * 全局（可被外部连的）IPv6。
     *
     * 必须过 isGlobalV6：以前这里是「取第一个 v6」，于是网卡上的 fe80:: 链路本地地址
     * 会被当成「我有公网 v6」，写进二维码和 ONLINE 通告里——对方拿到 fe80 根本连不上，
     * 症状就是「码扫了没反应」。链路本地/唯一本地/回环一律不算。
     */
    public static String globalV6() {
        for (String ip : localIps()) if (isGlobalV6(ip)) return stripScope(ip);
        return null;
    }

    public static String stripScope(String ip) {
        if (ip == null) return null;
        int p = ip.indexOf('%');
        return p < 0 ? ip : ip.substring(0, p);
    }

    public static boolean isV6(String ip) {
        return ip != null && ip.indexOf(':') >= 0;
    }

    public static boolean isGlobalV6(String ip) {
        if (ip == null) return false;
        String s = ip.trim().toLowerCase();
        if (s.indexOf(':') < 0) return false;
        if (s.equals("::") || s.equals("::1")) return false;
        if (s.startsWith("fe80")) return false;
        if (s.startsWith("fc") || s.startsWith("fd")) return false;
        if (s.startsWith("::ffff")) return false;
        if (s.startsWith("ff")) return false;
        return true;
    }

    public static String localIp() {
        for (String ip : localIps()) if (!isV6(ip)) return ip;
        return "127.0.0.1";
    }

    static int parseInt(String s, int dflt) {
        try { return Integer.parseInt(s.trim()); }
        catch (Exception e) { return dflt; }
    }

    static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try { c.close(); } catch (Exception e) {}
    }
}
