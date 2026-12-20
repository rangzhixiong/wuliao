package com.anzuo.app;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 传输层：一个端口，两种连接。
 *
 *  sync —— 交换账本事件，握手完就结束（一次性的）。
 *  chat —— 常驻长连接：消息、朋友圈、媒体分块都走它（D50）。
 *
 * 为什么合成一个端口：手机只有一个 IP 一个 NAT 孔，开两个端口就要两次穿透，
 * 而且防火墙/省电策略对「多端口监听」不友好。用 HELLO 的 mode 字段分流最省。
 */
public class Net {

    public interface Sink {
        List<Wire.Ev> all();

        void onMerge(List<Wire.Ev> incoming);

        void onPeer(int active);
    }

    /** 每条连接结束后回报流量；own=true 表示这是自己的通信，不计入中继额度（D49） */
    public interface Traffic {
        void onTraffic(long up, long down, boolean own);
    }

    public interface ChatHandler {
        /** 在连接线程上调用，允许阻塞到连接结束 */
        void onChat(Link link);
    }

    // ================================================================ 长连接

    /**
     * 按行读文本，同时能读「行头 + 定长二进制块」。
     *
     * 为什么不用 BufferedReader：语音/视频帧原来是 base64 塞在文本行里，体积膨胀
     * 4/3，一路通话白烧 25% 的流量。要发原始字节就必须能从同一条流里按字节读，
     * 而 BufferedReader 是字符流，会把 0x80 以上的字节按 UTF-8 解码成两个字符，
     * 二进制直接坏掉。
     *
     * 这里的 readLine 与 BufferedReader.readLine 语义一致（按 \n 切、丢掉 \r、
     * UTF-8 解码、超时抛异常、已读的半行留在缓冲里下次继续），所以文本帧的
     * 线上字节与改造前**完全一样**，老版本互通不受影响。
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

        /** 读 n 字节原始负载（会跨缓冲区拼接）。中途断流抛 EOFException */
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

    public static class Link {
        public final Socket socket;
        public final LineReader in;
        public final OutputStream out;
        public String peerId = "";
        public String peerPub = "";
        public String peerName = "";
        public String peerAddr = "";
        /**
         * 对端是否支持二进制帧（HELLO/HI 的 cap 字段带 "b"）。
         *
         * 只有两边都新版本才敢发二进制：老版本读到 `@VFR 123 640x360 5120` 会把
         * 它当未知命令丢掉，紧接着那 5120 字节的裸 NAL 会被它按「一行」硬读，
         * 直到撞上下一个 \n——整条连接的解析就此错位。所以这个开关必须先协商。
         */
        public volatile boolean bin;
        /**
         * 对端是否认识「二进制桥转发帧」（能力位 "r"，v0.72+）。
         *
         * 它是 {@link #bin} 的超集：不认识裸字节帧的节点不可能认识裸字节转发帧，
         * 所以赋值处一律要求两个能力位同时成立。
         */
        public volatile boolean binRelay;
        /**
         * 对方看到的「我」的地址（host:port）。这是最简版的 STUN：
         * 服务端把 accept 到的源地址回给客户端，客户端据此知道别人该往哪连我。
         * 只在锥形 NAT 下有效——对称 NAT 会对每个目的地分配不同端口，这个地址对第三方无用。
         */
        public String myAddr = "";
        /**
         * 这条连接是别人连进来的（true），还是我主动拨出去的（false）。
         *
         * 两个人同时点开对方时，会各建一条，然后各自把对端建的那条关掉——
         * 最后两边都在用一条对方已经关掉的连接，谁读不到东西，10 分钟后
         * 双双判死。碰撞消解（Comm.register）要靠这个字段分方向。
         */
        public volatile boolean inbound;
        /** 最后一次读到完整一行的时刻；保活全靠它判断连接是不是已经半开（D56） */
        public volatile long lastIn = System.currentTimeMillis();
        /** 最近一次发 PING 的时刻；0 = 当前没有在等 PONG。
         *
         * 收到**任何**入站字节都会清零（见 read()/readChunk()），所以
         * 「pingAt 不为 0 且已经过去 PING_WAIT」就等于「这条链路这么久
         * 一个字节都没回来」——这是移动网下识别半开连接最快的信号，
         * 比等内核 TCP 重传（分钟级）快一个数量级。 */
        public volatile long pingAt;
        public volatile boolean closed;
        /** 连接是怎么断的：读失败 / 写失败 / 判死 / 碰撞淘汰 / 对方关掉。给界面定位用。 */
        public volatile String closeReason = "";
        /**
         * 目录事件的接收缓冲（D69）。放在连接上而不是 Comm 上：
         * 两条连接同时同步时会各收到一串 DGN/DIR，共用一份缓冲会把两串搅在一起。
         */
        public int dirExpect;
        public final java.util.List<com.anzuo.app.Wire.Ev> dirBuf =
                new java.util.ArrayList<com.anzuo.app.Wire.Ev>();
        volatile long up, down;
        /**
         * 写队列：读线程只负责读，发送一律交给这一条线程。
         * 否则一次 87 KB 的分块写入一旦把发送缓冲塞满，读线程就卡在写里，
         * 而对面也正卡在写给我们——两边互相等，连接永久僵死。
         */
        private java.util.concurrent.ExecutorService writer;

        Link(Socket s, LineReader in, OutputStream out) {
            this.socket = s;
            this.in = in;
            this.out = out;
        }

        /** 排队发送（保序，不阻塞调用者） */
        public void post(final String line) {
            if (closed) return;
            synchronized (this) {
                if (writer == null) {
                    writer = java.util.concurrent.Executors.newSingleThreadExecutor(
                            new java.util.concurrent.ThreadFactory() {
                                public Thread newThread(Runnable r) {
                                    Thread t = new Thread(r, "anzuo-write");
                                    t.setDaemon(true);
                                    return t;
                                }
                            });
                }
            }
            try {
                writer.execute(new Runnable() {
                    public void run() {
                        send(line);
                    }
                });
            } catch (Exception e) {
                send(line);
            }
        }

        public synchronized boolean send(String line) {
            if (closed) return false;
            // 主线程绝不能直接做网络 I/O：Android 会抛 NetworkOnMainThreadException，
            // 而这里一旦 catch 就会 closeQuietly(socket) 把整条连接关掉——这正是
            // 「一发消息就掉线」的根因。主线程来的调用统一转成 post() 走写队列线程。
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                post(line);
                return true;                      // 乐观返回：入队即视为已发出
            }
            try {
                // 写 UTF-8 字节而不是字符：与原来 OutputStreamWriter(..., "UTF-8")
                // 产出的线上字节完全一致，中文消息不受影响；区别只是现在这条流
                // 也能塞裸二进制（见 sendBin）。
                out.write(line.getBytes("UTF-8"));
                out.write('\n');
                out.flush();
                up += len(line);
                return true;
            } catch (Exception e) {
                android.util.Log.i("anzuo", "send 写失败 peer="
                        + (peerId == null ? "?" : (peerId.length() > 8 ? peerId.substring(0, 8) : peerId))
                        + " line=" + (line.length() > 30 ? line.substring(0, 30) : line)
                        + " 异常=" + e.getClass().getSimpleName() + " " + e.getMessage()
                        + " 线程=" + Thread.currentThread().getName());
                closed = true;
                closeReason = "写失败：" + e.getClass().getSimpleName() + " " + e.getMessage();
                closeQuietly(socket);
                return false;
            }
        }

        /**
         * 发一个「行头 + 定长二进制块」的帧。
         *
         * 线上格式：`@VFR 123 640x360 5120\n` 后紧跟 5120 字节原始 NAL。
         * 行头最后一个字段是字节数，接收端据此 readChunk。
         *
         * 相比 `VFR\t123\t640x360\t<base64>`：同样一帧 640x360 的关键帧，
         * base64 要 8.9 KB，这里 6.7 KB——省下的就是纯浪费。
         *
         * 只在 link.bin=true（两端都是新版本）时调用，老版本看不懂这种帧。
         */
        public synchronized boolean sendBin(String head, byte[] body) {
            if (closed || body == null) return false;
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                final String h = head + " " + body.length;
                final byte[] b = body;
                Thread t = new Thread(new Runnable() {
                    public void run() {
                        sendBin(h, b);
                    }
                }, "anzuo-sendbin");
                t.setDaemon(true);
                t.start();
                return true;                  // 乐观返回，同 post()
            }
            String h = head + " " + body.length;
            try {
                out.write(h.getBytes("UTF-8"));
                out.write('\n');
                out.write(body);
                out.flush();
                up += len(h) + body.length;
                return true;
            } catch (Exception e) {
                android.util.Log.i("anzuo", "sendBin 写失败 peer="
                        + (peerId == null ? "?" : (peerId.length() > 8 ? peerId.substring(0, 8) : peerId))
                        + " head=" + (head.length() > 24 ? head.substring(0, 24) : head)
                        + " bytes=" + body.length
                        + " 异常=" + e.getClass().getSimpleName());
                closed = true;
                closeReason = "写失败：" + e.getClass().getSimpleName() + " " + e.getMessage();
                closeQuietly(socket);
                return false;
            }
        }

        /** 读 n 字节二进制负载；失败返回 null（调用方按连接已断处理） */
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

        /** 阻塞读一行；连接断了返回 null */
        public String read() {
            try {
                String l = in.readLine();
                if (l == null) {
                    closed = true;
                    closeReason = "对方关闭了连接（读到头）";
                    android.util.Log.i("anzuo", "read 返回null(读到头) peer="
                            + (peerId == null ? "?" : (peerId.length() > 8 ? peerId.substring(0, 8) : peerId))
                            + " 当前线程=" + Thread.currentThread().getName()
                            + " inbound=" + inbound);
                } else {
                    down += len(l);
                    lastIn = System.currentTimeMillis();
                    pingAt = 0;
                }
                return l;
            } catch (java.net.SocketTimeoutException e) {
                // 读超时不是断线：连接还在，只是这一会儿没数据。不置 closed。
                return "";
            } catch (Exception e) {
                closed = true;
                closeReason = "读失败：" + e.getClass().getSimpleName();
                android.util.Log.i("anzuo", "read 抛异常 " + e.getClass().getSimpleName()
                        + " msg=" + e.getMessage()
                        + " peer=" + (peerId == null ? "?" : (peerId.length() > 8 ? peerId.substring(0, 8) : peerId))
                        + " 当前线程=" + Thread.currentThread().getName()
                        + " inbound=" + inbound
                        + " closed=" + closed);
                return null;
            }
        }

        public void close() {
            if (!closed) {
                android.util.Log.i("anzuo", "Link.close 触发 peer="
                        + (peerId == null ? "?" : (peerId.length() > 8 ? peerId.substring(0, 8) : peerId))
                        + " inbound=" + inbound
                        + " reason=" + (closeReason == null ? "(未设置)" : closeReason)
                        + " up=" + up + " down=" + down);
            }
            closed = true;
            synchronized (this) {
                if (writer != null) writer.shutdownNow();
                writer = null;
            }
            closeQuietly(socket);
        }
    }

    public static class Result {
        public boolean ok;
        public String reason = "";
        /** 失败种类，供 {@link JoinDiag} 分诊：超时 / 端口拒绝 / 无路由 / 其它 */
        public int kind = JoinDiag.K_OK;
        public int height;
        public String tip = "";
        public int received;
        public int sent;
        public long bytesDown;
        public long bytesUp;
        public List<Wire.Ev> merged = new ArrayList<Wire.Ev>();
    }

    /**
     * 能力位：会发「行头 + 定长裸字节」的二进制帧。
     *
     * 握手时双方各自在 HELLO / HI 里带上自己支持的能力，只有对面也带 "b"
     * 才启用二进制通道。老版本（v0.70 及以前）根本没这个字段，读出来是空串，
     * 于是自动退回 base64 文本帧——互通不破。
     */
    public static final String CAP_BIN = "b";

    /**
     * 能力位：会收发「二进制桥转发帧」。
     *
     * 文本版桥转发是 `RTO\t<target>\t<base64 整帧>`：一帧 6.7 KB 的视频出成 base64
     * 就是 8.9 KB，桥白白多搬 25%。带 "r" 的节点改用
     * {@code @RTO <target> <n>\n<n 字节原样>}，桥只认行头里的长度，把 n 个字节
     * 原封不动搬到对端（{@code @RFR <from> <n>}），不 base64、不解析内容。
     *
     * 为什么和 "b" 分开：老版本桥（v0.71）认 "b"（能收直连二进制帧），但它的
     * 读循环把 `@RTO ...` 当未知命令丢掉、后面那 n 个裸字节会被它当成下一行的
     * 开头——整条连接就此错位。所以必须让发送方先确认「桥也会搬二进制」。
     */
    public static final String CAP_RELAY = "r";

    /** 往 OutputStream 写一行 UTF-8 文本并 flush */
    private static void writeLine(OutputStream out, String s) throws Exception {
        out.write(s.getBytes("UTF-8"));
        out.write('\n');
        out.flush();
    }

    /** 日志里只留 ID 前 8 位，够认人又不刷屏 */
    private static String shortId8(String id) {
        if (id == null) return "?";
        return id.length() > 8 ? id.substring(0, 8) : id;
    }

    private static int len(String s) {
        try {
            return s.getBytes("UTF-8").length + 1;
        } catch (Exception e) {
            return s.length() + 1;
        }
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
        /** 监听端口，默认 47821；单测里换一个避免与本机服务冲突 */
        public int port = Wire.PORT;

        /** 握手时回给对端自我介绍 */
        public String myId = "";
        public String myPub = "";
        public String myName = "";

        public Server(Sink s) {
            sink = s;
        }

        public boolean isRunning() {
            return running;
        }

        public int peers() {
            return clients.size();
        }

        public String lastError() {
            return lastError;
        }

        public synchronized boolean start() {
            if (running) return true;
            ss = bindDual(port);
            if (ss == null) return false;
            running = true;
            loop = new Thread(new Runnable() {
                public void run() {
                    acceptLoop();
                }
            }, "anzuo-accept");
            loop.start();
            return true;
        }

        /**
         * 双栈监听：先绑 `::`（同时接受 IPv4 与 IPv6），失败才退回通配 IPv4。
         *
         * 为什么必须这样：手机会主动连出 IPv6，但对端的入站包能不能进来，
         * 取决于我们这边有没有在 IPv6 上听。只绑 0.0.0.0 的话，
         * 码里那个 IPv6 地址再正确也没人接——连接会被内核直接 RST。
         */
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
                // 有的 ROM 设了 preferIPv4Stack，或者系统关了 IPv6 栈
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
            if (loop != null) {
                loop.interrupt();
                loop = null;
            }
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
                    try {
                        s.setSoTimeout(0);          // chat 连接可能长时间没有数据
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
                            writeLine(out, bye);
                            up += len(bye);
                            return;
                        }
                        String mode = h.length > 5 ? h[5] : "sync";
                        String peerId = h.length > 6 ? Wire.unesc(h[6]) : "";
                        String peerPub = h.length > 7 ? h[7] : "";
                        String peerName = h.length > 8 ? new String(Base64.decode(h[8]), "UTF-8") : "";
                        // 第 10 字段：对端能力。带 "b" = 会发二进制帧（v0.71+）
                        // 带 "r" = 认识二进制桥转发帧 @RTO/@RFR（v0.72+）
                        boolean peerBin = h.length > 9 && h[9] != null && h[9].indexOf('b') >= 0;
                        boolean peerRelay = h.length > 9 && h[9] != null && h[9].indexOf('r') >= 0;

                        if (!"chat".equals(mode)) s.setSoTimeout(30000);

                        if ("chat".equals(mode) && chat != null) {
                            own = true;
                            // 第 5 个字段是「我看到的你的 IP」——最简版 STUN。
                            // 只回 IP 不回端口：端口恒为 Wire.PORT，回源端口会在局域网里指错。
                            String hi = "HI\t" + myId + "\t" + myPub + "\t"
                                    + Base64.encodeUrl(myName.getBytes("UTF-8"))
                                    + "\t" + s.getInetAddress().getHostAddress()
                                    + "\t" + (peerBin ? CAP_BIN : "")
                                    + (peerRelay ? CAP_RELAY : "");
                            writeLine(out, hi);
                            up += len(hi);

                            link = new Link(s, in, out);
                            link.inbound = true;
                            link.peerId = peerId;
                            link.peerPub = peerPub;
                            link.peerName = peerName;
                            link.peerAddr = s.getInetAddress().getHostAddress() + ":" + Wire.PORT;
                            link.bin = peerBin;      // 对端会发二进制，我也能收能发
                            link.binRelay = peerRelay && peerBin;
                            chat.onChat(link);
                            return;
                        }

                        // —— 账本同步（一次性）——
                        List<Wire.Ev> mine = sink.all();
                        String head = "SNAP\t" + Wire.genesis16() + "\t" + Wire.height(mine)
                                + "\t" + Wire.tip(mine) + "\t" + mine.size();
                        out.write(head.getBytes("UTF-8"));
                        out.write('\n');
                        up += len(head);
                        for (Wire.Ev e : mine) {
                            String l = "EVT\t" + Wire.enc(e);
                            out.write(l.getBytes("UTF-8"));
                            out.write('\n');
                            up += len(l);
                        }
                        out.write("END\n".getBytes("UTF-8"));
                        out.flush();
                        up += len("END");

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
                                writeLine(out, ack);
                                up += len(ack);
                            }
                        }
                    } catch (Exception e) {
                        // 对端走了就直接结束，不重试
                    } finally {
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
            }, "anzuo-peer").start();
        }
    }

    // ================================================================= 客户端
    /** 连上对端，取回它的事件并把自己的推过去（账本一次同步，不保持连接） */
    public static Result sync(String host, int port, List<Wire.Ev> mine, int timeoutMs) {
        Result r = new Result();
        Socket s = new Socket();
        BufferedReader in = null;
        Writer out = null;
        try {
            s.connect(new InetSocketAddress(host, port), Math.min(8000, timeoutMs));
            s.setSoTimeout(timeoutMs);
            s.setTcpNoDelay(true);
            in = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8"));
            out = new OutputStreamWriter(s.getOutputStream(), "UTF-8");

            String hello = "HELLO\t2\t" + Wire.genesis16() + "\t" + Wire.height(mine)
                    + "\t" + Wire.tip(mine) + "\tsync\t\t\t";
            out.write(hello + "\n");
            out.flush();
            r.bytesUp += len(hello);

            String head = in.readLine();
            if (head == null) {
                r.reason = "对方没有应答";
                return r;
            }
            r.bytesDown += len(head);
            String[] h = head.split("\t", -1);
            if (h.length >= 2 && "BYE".equals(h[0])) {
                r.reason = "这不是无聊的链（创世哈希不匹配）";
                return r;
            }
            if (h.length < 5 || !"SNAP".equals(h[0])) {
                r.reason = "握手失败";
                return r;
            }
            if (!Wire.genesis16().equals(h[1])) {
                r.reason = "这不是无聊的链（创世哈希不匹配）";
                return r;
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
            out.write(sb.toString());
            out.flush();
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
            // 包发出去了、没人回：最常见是「不在同一个网」，其次是被防火墙静默丢弃
            r.kind = JoinDiag.K_TIMEOUT;
            r.reason = "连接超时：8 秒内对方没有任何回应";
            return r;
        } catch (java.net.NoRouteToHostException e) {
            r.kind = JoinDiag.K_NO_ROUTE;
            r.reason = "没有到 " + host + " 的路由";
            return r;
        } catch (java.net.ConnectException e) {
            // 能收到 RST：地址可达，只是端口没开 → 对方中继停了
            r.kind = JoinDiag.K_REFUSED;
            r.reason = host + ":" + port + " 拒绝连接";
            return r;
        } catch (Exception e) {
            r.kind = JoinDiag.K_OTHER;
            r.reason = String.valueOf(e.getMessage());
            return r;
        } finally {
            closeQuietly(s);
        }
    }

    /** openChat 的结果：链路 + 失败种类。失败原因必须能说出来，否则界面只能沉默 */
    public static class Open {
        public Link link;
        public int kind = JoinDiag.K_OTHER;
        public String reason = "";
    }

    /** 打开一条常驻的 chat 连接；失败返回 null（不抛异常，连不上是常态） */
    public static Link openChat(String host, int port, String myId, String myPub,
                                String myName, int timeoutMs) {
        return openChat2(host, port, myId, myPub, myName, timeoutMs).link;
    }

    /**
     * 同 openChat，但把失败拆成四类：
     *   K_REFUSED  端口到了、没人接（对方中继停了）
     *   K_TIMEOUT  包发出去没人回（不在一个网 / 防火墙丢包）
     *   K_NO_ROUTE 本机没有到那里的路由
     *   K_OTHER    连上了但握手不对（最常见：对方跑的是旧版，没接 chat 模式）
     *
     * 这个区分是「加好友失败」能不能给出有效建议的关键——
     * 「端口拒绝」的解法是让对方重开应用，「超时」的解法是换网络，完全不同。
     */
    public static Open openChat2(String host, int port, String myId, String myPub,
                                 String myName, int timeoutMs) {
        Open o = new Open();
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            s.setSoTimeout(8000);
            s.setTcpNoDelay(true);
            LineReader in = new LineReader(s.getInputStream());
            OutputStream out = s.getOutputStream();
            String hello = "HELLO\t2\t" + Wire.genesis16() + "\t1\t\tchat\t"
                    + Wire.esc(myId) + "\t" + myPub + "\t"
                    + Base64.encodeUrl(myName.getBytes("UTF-8"))
                    + "\t" + CAP_BIN + CAP_RELAY;  // 第 10 字段：我会发二进制帧 + 认识二进制桥帧
            writeLine(out, hello);
            String hi = in.readLine();
            if (hi == null) {
                closeQuietly(s);
                o.kind = JoinDiag.K_OTHER;
                o.reason = "连上了，但对方没有说话就断开了";
                return o;
            }
            String[] f = hi.split("\t", -1);
            if (f.length < 4 || !"HI".equals(f[0])) {
                closeQuietly(s);
                o.kind = JoinDiag.K_OTHER;
                o.reason = "对方以「账本同步」应答，没有开聊天模式（对方中继没在跑）";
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
            // 第 6 字段：对端能力。老版本只发 5 个字段，这里为 null → false
            link.bin = f.length > 5 && f[5] != null && f[5].indexOf('b') >= 0;
            link.binRelay = f.length > 5 && f[5] != null && f[5].indexOf('r') >= 0;
            // 能力协商结果必须留痕：跨网通话省不省那 25%，全看 binRelay 是否成立。
            // 以前这里一声不响，出问题只能靠猜「到底有没有用上二进制」。
            android.util.Log.i("anzuo", "握手完成 peer=" + shortId8(link.peerId)
                    + " 直连二进制=" + link.bin + " 桥二进制=" + link.binRelay
                    + " 对端能力=" + (f.length > 5 && f[5] != null ? f[5] : "-"));            o.link = link;
            o.kind = JoinDiag.K_OK;
            return o;
        } catch (Exception e) {
            closeQuietly(s);
            o.kind = kindOf(e);
            o.reason = String.valueOf(e.getMessage());
            return o;
        }
    }

    /** 把连不上的异常归到分诊用的几类里 */
    static int kindOf(Exception e) {
        if (e == null) return JoinDiag.K_OTHER;
        if (e instanceof java.net.ConnectException) {
            String m = e.getMessage();
            return m != null && m.toLowerCase().contains("refused")
                    ? JoinDiag.K_REFUSED : JoinDiag.K_TIMEOUT;
        }
        if (e instanceof java.net.NoRouteToHostException) return JoinDiag.K_NO_ROUTE;
        if (e instanceof java.net.UnknownHostException) return JoinDiag.K_OTHER;
        if (e instanceof java.net.SocketTimeoutException) return JoinDiag.K_TIMEOUT;
        String m = String.valueOf(e.getMessage()).toLowerCase();
        if (m.contains("refused")) return JoinDiag.K_REFUSED;
        if (m.contains("unreachable") || m.contains("no route")) return JoinDiag.K_NO_ROUTE;
        return JoinDiag.K_OTHER;
    }

    /**
     * 全部候选地址，**全局 IPv6 排在前面**，然后才是内网 IPv4。
     *
     * 为什么要排这个序：IPv6 没有 NAT，地址全球可路由，理论上对方在任何网络都能连；
     * 内网 IPv4 只在同一个 WiFi 里有效。出码时优先给 v6，能连上就不需要同 WiFi。
     *
     * 但不等于 v6 一定通——家用光猫的 IPv6 防火墙默认拒绝入站，
     * 这一层 NAT 没有、防火墙还在（见 dnews-sim/ipv6_path.py）。
     * 所以码里两个地址都带，连的时候逐个试。
     */
    public static java.util.List<String> localIps() {
        java.util.List<String> v6 = new java.util.ArrayList<String>();
        java.util.List<String> v4 = new java.util.ArrayList<String>();
        try {
            java.util.Enumeration<java.net.NetworkInterface> en =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (en != null && en.hasMoreElements()) {
                java.net.NetworkInterface ni = en.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                String n = ni.getName() == null ? "" : ni.getName();
                // tun 是 VPN，p2p 是 WiFi Direct，拿到的地址对端多半到不了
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
        java.util.List<String> all = new java.util.ArrayList<String>(v6);
        all.addAll(v4);
        return all;
    }

    /** 第一块全局 IPv6，没有返回 null */
    public static String globalV6() {
        for (String ip : localIps()) if (isV6(ip)) return ip;
        return null;
    }

    /** 去掉 fe80::1%wlan0 里的 %scope —— 出码和比对时它没有意义 */
    public static String stripScope(String ip) {
        if (ip == null) return null;
        int p = ip.indexOf('%');
        return p < 0 ? ip : ip.substring(0, p);
    }

    public static boolean isV6(String ip) {
        return ip != null && ip.indexOf(':') >= 0;
    }

    /**
     * 是不是「全球可达」的 IPv6。
     *
     * 排除：回环 (::1)、未指定 (::)、链路本地 (fe80::/10)、
     * 唯一本地 (fc00::/7，等价于 IPv4 的 192.168)、IPv4 映射 (::ffff:)
     *
     * 剩下的才值得写进码里——只有这些地址在别人的网络里可路由。
     */
    public static boolean isGlobalV6(String ip) {
        if (ip == null) return false;
        String s = ip.trim().toLowerCase();
        if (s.indexOf(':') < 0) return false;
        if (s.equals("::") || s.equals("::1")) return false;
        if (s.startsWith("fe80")) return false;          // 链路本地
        if (s.startsWith("fc") || s.startsWith("fd")) return false;  // 唯一本地
        if (s.startsWith("::ffff")) return false;        // v4 映射
        if (s.startsWith("ff")) return false;            // 组播
        return true;
    }

    /** 当前 WiFi 上的 IPv4（拿不到就返回 127.0.0.1，界面上要显示出来） */
    public static String localIp() {
        for (String ip : localIps()) if (!isV6(ip)) return ip;
        return "127.0.0.1";
    }

    static int parseInt(String s, int dflt) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return dflt;
        }
    }

    static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (Exception e) {
        }
    }
}
