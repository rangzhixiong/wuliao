package pcnode;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;

/**
 * 内嵌 Web 服务器：把 Node 的状态暴露成 JSON API，并托管网页前端（手机界面 1:1 复刻）。
 *
 * 端点：
 *   GET  /api/state     身份 + 连接 + 桥状态 + 好友数 + 转发字节
 *   GET  /api/friends   好友列表
 *   GET  /api/messages?peer=<id>   与某人的会话历史
 *   GET  /api/ledger    账本（链上事件）
 *   POST /api/dial      body=host:port，拨号
 *   POST /api/say       body=text，给当前对端发消息
 *   GET  /api/qr        引导节点码（文本）
 *   GET  /              网页前端（web/index.html）
 *
 * 用 JDK 自带的 com.sun.net.httpserver，无需第三方依赖。
 */
public class WebServer {

    private final Node node;
    private final HttpServer server;
    private final int port;
    private final File webRoot;
    private final String bindHost;

    /** 登录后颁发的会话 token（内存态）。按「短语就是身份」：token = SHA256(seed)。 */
    private volatile String sessionToken;

    public WebServer(Node node, int port, File webRoot) throws IOException {
        this(node, port, webRoot, "0.0.0.0");
    }

    public WebServer(Node node, int port, File webRoot, String bindHost) throws IOException {
        this.node = node;
        this.port = port;
        this.webRoot = webRoot;
        this.bindHost = bindHost;
        this.server = HttpServer.create(new InetSocketAddress(bindHost, port), 0);
        server.createContext("/api/login", new LoginHandler());
        server.createContext("/api/newphrase", new NewPhraseHandler());
        server.createContext("/api/account", new AccountHandler());
        server.createContext("/api/state", new StateHandler());
        server.createContext("/api/friends", new FriendsHandler());
        server.createContext("/api/req", new ReqHandler());
        server.createContext("/api/chatlist", new ChatListHandler());
        server.createContext("/api/messages", new MessagesHandler());
        server.createContext("/api/ledger", new LedgerHandler());
        server.createContext("/api/moments", new MomentsHandler());
        server.createContext("/api/post", new PostHandler());
        server.createContext("/api/moment", new MomentPostHandler());
        server.createContext("/api/upload", new UploadHandler());
        server.createContext("/api/media", new MediaHandler());
        server.createContext("/api/feed", new FeedHandler());
        server.createContext("/api/vote", new VoteHandler());
        server.createContext("/api/comment", new CommentHandler());
        server.createContext("/api/friend", new FriendOpHandler());
        server.createContext("/api/join", new JoinHandler());
        server.createContext("/api/me", new MeHandler());
        server.createContext("/api/dir", new DirHandler());
        server.createContext("/api/node", new NodeInfoHandler());
        server.createContext("/api/dial", new DialHandler());
        server.createContext("/api/say", new SayHandler());
        server.createContext("/api/call", new CallHandler());
        server.createContext("/api/vframe", new VideoFrameHandler());
        server.createContext("/api/aframe", new AudioFrameHandler());
        server.createContext("/api/qr", new QrHandler());
        server.createContext("/api/qr.png", new QrPngHandler());
        server.createContext("/", new StaticHandler());
    }

    public void start() {
        // 必须显式给线程池。JDK HttpServer 默认「不设 executor 就在唯一的分发线程里跑 handler」，
        // 于是一个阻塞请求（拨号等 10 秒、发消息顺带拨号、读大盘文件）会把所有请求堵在后面——
        // 表现就是网页图片/接口随机裂掉、转圈，等那个动作结束又「自动好了」。
        server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(8, new java.util.concurrent.ThreadFactory() {
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "web-http");
                t.setDaemon(true);
                return t;
            }
        }));
        server.start();
        System.out.println("[web] 网页界面已启动：http://" + (bindHost.equals("0.0.0.0") ? "<服务器IP>" : bindHost) + ":" + port + "  （任何浏览器都能打开，手机端同款界面）");
    }

    public void stop() {
        server.stop(0);
    }

    /** 校验会话 token。token 为空或错 → false。 */
    private boolean authorized(HttpExchange ex) {
        String q = ex.getRequestURI().getQuery();
        if (q == null) return false;
        for (String kv : q.split("&")) {
            if (kv.startsWith("token=")) {
                String t = kv.substring(6);
                String cur = sessionToken;
                return cur != null && cur.equals(t);
            }
        }
        return false;
    }

    // ================================================================ 工具

    private void json(HttpExchange ex, int code, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.sendResponseHeaders(code, b.length);
        OutputStream os = ex.getResponseBody();
        os.write(b);
        os.close();
    }

    private void text(HttpExchange ex, int code, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        ex.sendResponseHeaders(code, b.length);
        OutputStream os = ex.getResponseBody();
        os.write(b);
        os.close();
    }

    /**
     * 从请求体里取一个字符串字段。只用于我们自己发的固定格式 JSON
     * （{"id":"…","action":"accept"}），不做完整 JSON 解析——PC 端不引第三方库。
     */
    private static String field(String json, String key) {
        if (json == null || key == null) return "";
        int i = json.indexOf("\"" + key + "\"");
        if (i < 0) return "";
        int c = json.indexOf(':', i + key.length() + 2);
        if (c < 0) return "";
        int q1 = json.indexOf('"', c + 1);
        if (q1 < 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int p = q1 + 1; p < json.length(); p++) {
            char ch = json.charAt(p);
            if (ch == '\\' && p + 1 < json.length()) {
                char n = json.charAt(++p);
                sb.append(n == 'n' ? '\n' : n == 't' ? '\t' : n);
            } else if (ch == '"') {
                break;
            } else {
                sb.append(ch);
            }
        }
        return sb.toString().trim();
    }

    private String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.toString();
    }

    private String bodyOf(HttpExchange ex) throws IOException {
        return new String(bodyBytes(ex), StandardCharsets.UTF_8);
    }

    /**
     * 一次读完请求体。
     *
     * 不能用 {@code available()} 当长度：它只是「现在能读多少」，大图上传时
     * 往往只报几 KB，剩下的会被截断——表现就是「图发出去是半张、哈希对不上」。
     */
    private byte[] bodyBytes(HttpExchange ex) throws IOException {
        java.io.InputStream in = ex.getRequestBody();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    /** 取查询参数（已做 URL 解码）。 */
    private static String qparam(HttpExchange ex, String key) {
        String q = ex.getRequestURI().getQuery();
        if (q == null) return null;
        for (String kv : q.split("&")) {
            if (kv.startsWith(key + "=")) {
                String v = kv.substring(key.length() + 1);
                try {
                    return java.net.URLDecoder.decode(v, "UTF-8");
                } catch (Exception e) {
                    return v;
                }
            }
        }
        return null;
    }

    private static String qparam(HttpExchange ex, String key, String dflt) {
        String v = qparam(ex, key);
        return v == null ? dflt : v;
    }

    /** 解析失败一律当 0：参数是浏览器给的，坏值不该让请求 500 */
    private static long parseLongSafe(String s) {
        try { return Long.parseLong(s == null ? "" : s.trim()); } catch (Exception e) { return 0L; }
    }

    /** 极简 JSON 里的字符串数组：{"hashes":["a","b"]} 或 "a,b" 两种都认 */
    private static List<String> jsonList(String json, String key) {
        List<String> out = new java.util.ArrayList<String>();
        int i = json.indexOf("\"" + key + "\"");
        if (i < 0) return out;
        int c = json.indexOf(':', i);
        if (c < 0) return out;
        int p = c + 1;
        while (p < json.length() && Character.isWhitespace(json.charAt(p))) p++;
        if (p < json.length() && json.charAt(p) == '[') {
            int end = json.indexOf(']', p);
            if (end < 0) return out;
            String seg = json.substring(p + 1, end);
            for (String s : seg.split(",")) {
                String t = s.trim();
                if (t.startsWith("\"") && t.endsWith("\"") && t.length() >= 2) {
                    t = t.substring(1, t.length() - 1);
                }
                if (!t.isEmpty()) out.add(t);
            }
        } else if (p < json.length() && json.charAt(p) == '"') {
            int e = json.indexOf('"', p + 1);
            if (e > p) {
                for (String s : json.substring(p + 1, e).split(",")) {
                    if (!s.trim().isEmpty()) out.add(s.trim());
                }
            }
        }
        return out;
    }

    /** 内容寻址的缓存策略：同一个哈希永远是同一份字节，可以让浏览器长期缓存。 */
    private void media(HttpExchange ex, byte[] b, String hash) throws IOException {
        String ct = "application/octet-stream";
        if (b.length > 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) ct = "image/jpeg";
        else if (b.length > 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') ct = "image/png";
        else if (b.length > 6 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F') ct = "image/gif";
        else if (b.length > 12 && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') ct = "image/webp";
        else if (b.length > 12 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') ct = "video/mp4";
        ex.getResponseHeaders().set("Content-Type", ct);
        ex.getResponseHeaders().set("Cache-Control", "public, max-age=31536000, immutable");
        ex.sendResponseHeaders(200, b.length);
        OutputStream os = ex.getResponseBody();
        os.write(b);
        os.close();
    }

    // ================================================================ handlers

    /** 登录：body = 6 词短语，可选 "短语|昵称"。短语就是身份——派生身份并切换过去，发 token。 */
    class LoginHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!"POST".equals(ex.getRequestMethod())) { json(ex, 405, "{\"ok\":false}"); return; }
            String body = bodyOf(ex).trim();
            if (body.isEmpty()) { json(ex, 400, "{\"ok\":false,\"msg\":\"短语不能为空\"}"); return; }
            String phrase = body;
            String nick = "";
            int bar = body.indexOf('|');
            if (bar >= 0) {
                phrase = body.substring(0, bar).trim();
                nick = body.substring(bar + 1).trim();
            }
            if (!Node.restorablePhrase(phrase)) {
                json(ex, 400, "{\"ok\":false,\"msg\":\"短语是 6 个词，用空格分开，每个词只能是英文字母。\"}");
                return;
            }
            byte[] seed = Crypto.seedFromPhrase(phrase);
            // 这台机器正在当桥时，登录另一个账号等于让桥换身份——好友那边会认不出它。
            // 照旧允许（短语即身份），但必须警告。
            String before = node.id();
            boolean wasBridge = node.relayReady();
            // 短语即身份：切换到（或新建）这个账号，不再要求它等于启动时的桥账号。
            String actual = node.createOrRestoreAccount(phrase, nick);
            if (actual == null || actual.isEmpty()) {
                json(ex, 500, "{\"ok\":false,\"msg\":\"派生账号失败\"}");
                return;
            }
            // token = SHA256(seed)，只有知道短语的人才算得出
            String token = Wire.sha(new String(seed, StandardCharsets.UTF_8));
            sessionToken = token;
            // 有词不在词表里：不拦人，但要如实说——拼错一个字母就会登进一个空账号。
            String unk = Node.unknownWords(phrase);
            StringBuilder wn = new StringBuilder();
            if (!unk.isEmpty()) wn.append("这些词不在词表里：").append(unk)
                    .append("。如果你只是拼错了，现在进去的会是一个全新的空账号。");
            if (wasBridge && before != null && !before.isEmpty() && !before.equals(actual)) {
                if (wn.length() > 0) wn.append(' ');
                wn.append("这台机器正在当桥，刚把它切到了另一个账号（")
                  .append(esc(actual.substring(0, Math.min(6, actual.length()))))
                  .append("…），好友那边会把它当陌生人。要恢复原身份，用原来那 6 个词登录。");
            }
            json(ex, 200, "{\"ok\":true,\"token\":\"" + token + "\",\"id\":\"" + esc(actual) + "\",\"name\":\"" + esc(node.name())
                    + "\",\"warn\":\"" + esc(wn.toString()) + "\"}");
        }
    }

    /** 生成一个全新的随机 6 词短语（注册页用，与手机端 Crypto.newPhrase 一致）。 */
    class NewPhraseHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!"GET".equals(ex.getRequestMethod())) { json(ex, 405, "{}"); return; }
            String p = Node.newPhrase();
            json(ex, 200, "{\"phrase\":\"" + esc(p) + "\"}");
        }
    }

    /** 当前账号信息（id / 昵称 / 短语）。需 token。 */
    class AccountHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!"GET".equals(ex.getRequestMethod())) { json(ex, 405, "{}"); return; }
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            String ph = node.accountPhrase();
            json(ex, 200, "{\"id\":\"" + esc(node.id()) + "\",\"name\":\"" + esc(node.name())
                    + "\",\"phrase\":\"" + (ph == null ? "" : esc(ph)) + "\"}");
        }
    }

    class StateHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!"GET".equals(ex.getRequestMethod())) { json(ex, 405, "{}"); return; }
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            List<Wire.Ev> evs = node.store() == null ? new java.util.ArrayList<Wire.Ev>() : node.store().ledger();
            int unread = 0, friends = 0, posts = 0;
            if (node.store() != null) {
                friends = node.store().friends().size();
                posts = node.store().moments().size();
                for (Chat.Friend f : node.store().friends()) unread += node.store().unread(f.id);
            }
            StringBuilder sb = new StringBuilder();
            sb.append("{");
            sb.append("\"id\":\"").append(esc(node.id())).append("\",");
            sb.append("\"name\":\"").append(esc(node.name())).append("\",");
            sb.append("\"pub\":\"").append(esc(node.pub())).append("\",");
            sb.append("\"connected\":").append(node.connected()).append(",");
            sb.append("\"peerId\":\"").append(esc(node.peerId())).append("\",");
            sb.append("\"peerName\":\"").append(esc(node.peerName())).append("\",");
            sb.append("\"relayReady\":").append(node.relayReady()).append(",");
            sb.append("\"relayBytes\":").append(node.relayBytes()).append(",");
            sb.append("\"friends\":").append(friends).append(",");
            sb.append("\"unread\":").append(unread).append(",");
            sb.append("\"posts\":").append(posts).append(",");
            sb.append("\"height\":").append(Wire.height(evs)).append(",");
            sb.append("\"tip\":\"").append(Wire.tip(evs)).append("\",");
            sb.append("\"genesis\":\"").append(Wire.genesis16()).append("\",");
            sb.append("\"avatar\":\"").append(esc(node.avatarHash())).append("\",");
            sb.append("\"mediaBytes\":").append(node.media() == null ? 0 : node.media().used()).append(",");
            // 通讯录加密备份的状态：链上有几份、最新那份是什么时候、有没有改动还没写
            sb.append("\"dirCount\":").append(node.chainDirCount()).append(",");
            sb.append("\"dirTs\":").append(node.chainDirTs()).append(",");
            sb.append("\"dirDirty\":")
              .append(node.store() != null && node.store().dirDirty()).append(",");
            // 报实际监听端口：--port 改过时，写死 Wire.PORT 会让人以为还在 47821 上。
            sb.append("\"port\":").append(node.port());
            sb.append("}");
            json(ex, 200, sb.toString());
        }
    }

    /**
     * 好友列表。
     *
     * 多给三样东西，界面才不用猜：
     *   · remark / subName —— 备注与「他本来叫什么」，避免改了备注就忘了是谁；
     *   · unread / lastTs / lastPreview —— 消息页要按「谁刚找过我」排，不能按 ID 排；
     *   · avatar —— 内容寻址的哈希，前端自己去 /api/media?hash= 取，取不到退回首字色块。
     */
    class FriendsHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!"GET".equals(ex.getRequestMethod())) { json(ex, 405, "[]"); return; }
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            if (node.store() != null) {
                for (Chat.Friend f : node.store().friends()) {
                    if (!first) sb.append(",");
                    first = false;
                    Chat.Msg last = node.store().lastMsg(f.id);
                    String disp = (f.display() == null || f.display().isEmpty()) ? f.shortName() : f.display();
                    sb.append("{\"id\":\"").append(esc(f.id)).append("\",");
                    sb.append("\"name\":\"").append(esc(disp)).append("\",");
                    sb.append("\"nick\":\"").append(esc(f.shortName())).append("\",");
                    sb.append("\"remark\":\"").append(esc(f.remark)).append("\",");
                    sb.append("\"sub\":\"").append(esc(f.subName())).append("\",");
                    sb.append("\"addr\":\"").append(esc(f.addr)).append("\",");
                    sb.append("\"online\":").append(node.online(f.id)).append(",");
                    sb.append("\"lastSeen\":").append(f.lastSeen).append(",");
                    sb.append("\"rx\":").append(f.rx).append(",");
                    sb.append("\"avatar\":\"").append(esc(f.avatar)).append("\",");
                    sb.append("\"avatarTs\":").append(f.avatarTs).append(",");
                    sb.append("\"unread\":").append(node.store().unread(f.id)).append(",");
                    sb.append("\"lastTs\":").append(last == null ? 0 : last.ts).append(",");
                    sb.append("\"lastPreview\":\"").append(esc(last == null ? "" : Chat.preview(last))).append("\",");
                    sb.append("\"lastMine\":").append(last != null && node.id().equals(last.from));
                    sb.append("}");
                }
            }
            sb.append("]");
            json(ex, 200, sb.toString());
        }
    }

    /**
     * 好友请求。
     *   GET  /api/req        → 全部请求（含我发出的、等对方确认的）
     *   POST /api/req        → {"id":"…","action":"accept"|"reject"}
     *
     * 为什么要有这一步：加好友改成双向确认之后，别人扫了我的码只是「发出请求」，
     * 我在这里点同意才写进好友表——也才有他的公钥，之后他发的消息才验得过签。
     */
    class ReqHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            if (node.store() == null) { json(ex, 200, "[]"); return; }
            if ("GET".equals(ex.getRequestMethod())) {
                StringBuilder sb = new StringBuilder("[");
                boolean first = true;
                for (Store.Req r : node.store().reqs()) {
                    if (!first) sb.append(",");
                    first = false;
                    sb.append("{\"id\":\"").append(esc(r.id)).append("\",");
                    sb.append("\"name\":\"").append(esc(r.name)).append("\",");
                    sb.append("\"dir\":").append(r.dir).append(",");
                    sb.append("\"state\":").append(r.state).append(",");
                    sb.append("\"ts\":").append(r.ts).append(",");
                    sb.append("\"hasPub\":").append(r.pub != null && !r.pub.isEmpty()).append("}");
                }
                sb.append("]");
                json(ex, 200, sb.toString());
                return;
            }
            if (!"POST".equals(ex.getRequestMethod())) { json(ex, 405, "{\"ok\":false}"); return; }
            String body = bodyOf(ex).trim();
            String id = field(body, "id");
            String action = field(body, "action");
            if (id.isEmpty()) { json(ex, 200, "{\"ok\":false,\"msg\":\"缺少 id\"}"); return; }
            String msg = "accept".equals(action) ? node.acceptRequest(id)
                    : "reject".equals(action) ? node.rejectRequest(id) : "未知操作";
            json(ex, 200, "{\"ok\":true,\"msg\":\"" + esc(msg) + "\"}");
        }
    }

    /** 消息页：按「最近说过话」排，没说过话的按 lastSeen 垫底（与手机端 ScreenChats 一致）。 */
    class ChatListHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            if (node.store() != null) {
                List<Chat.Friend> fs = node.store().friends();
                final java.util.Map<String, Long> ts = new java.util.HashMap<String, Long>();
                for (Chat.Friend f : fs) ts.put(f.id, node.store().lastTs(f.id));
                java.util.Collections.sort(fs, new java.util.Comparator<Chat.Friend>() {
                    public int compare(Chat.Friend x, Chat.Friend y) {
                        long a = ts.get(x.id) == null ? 0 : ts.get(x.id);
                        long b = ts.get(y.id) == null ? 0 : ts.get(y.id);
                        if (a != b) return a > b ? -1 : 1;
                        return x.lastSeen > y.lastSeen ? -1 : 1;
                    }
                });
                for (Chat.Friend f : fs) {
                    if (!first) sb.append(",");
                    first = false;
                    Chat.Msg last = node.store().lastMsg(f.id);
                    sb.append("{\"id\":\"").append(esc(f.id)).append("\",");
                    sb.append("\"name\":\"").append(esc(f.display())).append("\",");
                    sb.append("\"online\":").append(node.online(f.id)).append(",");
                    sb.append("\"avatar\":\"").append(esc(f.avatar)).append("\",");
                    sb.append("\"unread\":").append(node.store().unread(f.id)).append(",");
                    sb.append("\"ts\":").append(last == null ? f.lastSeen : last.ts).append(",");
                    sb.append("\"preview\":\"").append(esc(last == null ? "打个招呼吧" : Chat.preview(last))).append("\"");
                    sb.append("}");
                }
            }
            sb.append("]");
            json(ex, 200, sb.toString());
        }
    }

    class MessagesHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!"GET".equals(ex.getRequestMethod())) { json(ex, 405, "[]"); return; }
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            String peer = null;
            String q = ex.getRequestURI().getQuery();
            if (q != null) {
                for (String kv : q.split("&")) {
                    if (kv.startsWith("peer=")) {
                        try { peer = java.net.URLDecoder.decode(kv.substring(5), "UTF-8"); }
                        catch (Exception e) { peer = kv.substring(5); }
                    }
                }
            }
            if (peer == null || peer.isEmpty() || node.store() == null) { json(ex, 200, "[]"); return; }
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            long maxTs = 0;
            for (Chat.Msg m : node.store().messages(peer)) {
                if (!first) sb.append(",");
                first = false;
                boolean mine = node.id().equals(m.from);
                if (!mine && m.ts > maxTs) maxTs = m.ts;
                sb.append("{\"id\":\"").append(esc(m.id)).append("\",");
                sb.append("\"from\":\"").append(esc(m.from)).append("\",");
                sb.append("\"to\":\"").append(esc(m.to)).append("\",");
                sb.append("\"body\":\"").append(esc(m.body)).append("\",");
                sb.append("\"kind\":").append(m.kind).append(",");
                sb.append("\"ts\":").append(m.ts).append(",");
                sb.append("\"out\":").append(mine).append(",");
                sb.append("\"mh\":\"").append(esc(m.mh)).append("\",");
                sb.append("\"msize\":").append(m.msize).append(",");
                sb.append("\"mdur\":").append(m.mdur).append(",");
                sb.append("\"progress\":").append(m.hasMedia() ? node.progress(m.mh) : -1).append(",");
                sb.append("\"state\":").append(m.state).append("}");
            }
            sb.append("]");
            // 打开会话 = 读到最新：否则消息页的红点会一直挂着
            if (maxTs > 0) node.store().setReadTs(peer, maxTs);
            json(ex, 200, sb.toString());
        }
    }

    class LedgerHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!"GET".equals(ex.getRequestMethod())) { json(ex, 405, "[]"); return; }
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            if (node.store() != null) {
                for (Wire.Ev e : node.store().ledger()) {
                    if (!first) sb.append(",");
                    first = false;
                    sb.append("{\"kind\":\"").append(esc(e.kind)).append("\",");
                    sb.append("\"who\":\"").append(esc(e.who)).append("\",");
                    sb.append("\"text\":\"").append(esc(e.text)).append("\",");
                    sb.append("\"ts\":").append(e.ts).append("}");
                }
            }
            sb.append("]");
            json(ex, 200, sb.toString());
        }
    }

    class MomentsHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!"GET".equals(ex.getRequestMethod())) { json(ex, 405, "[]"); return; }
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            if (node.store() != null) {
                for (Chat.Post p : node.store().moments()) {
                    if (!first) sb.append(",");
                    first = false;
                    boolean mine = node.id().equals(p.author);
                    Chat.Friend f = node.store().friend(p.author);
                    String disp = f != null ? f.display() : (p.name == null || p.name.isEmpty() ? "好友" : p.name);
                    String avatar = f != null ? f.avatar : "";
                    sb.append("{\"id\":\"").append(esc(p.id)).append("\",");
                    sb.append("\"author\":\"").append(esc(p.author)).append("\",");
                    sb.append("\"name\":\"").append(esc(mine ? node.name() : disp)).append("\",");
                    sb.append("\"avatar\":\"").append(esc(mine ? node.avatarHash() : avatar)).append("\",");
                    sb.append("\"text\":\"").append(esc(p.text)).append("\",");
                    sb.append("\"ts\":").append(p.ts).append(",");
                    sb.append("\"media\":").append(p.mediaCount()).append(",");
                    // 哈希清单给前端：它要按张渲染九宫格，缺的那张显示百分比
                    sb.append("\"hashes\":[");
                    for (int i = 0; i < p.mediaCount(); i++) {
                        if (i > 0) sb.append(",");
                        String h = p.hashAt(i);
                        sb.append("{\"h\":\"").append(esc(h)).append("\",");
                        sb.append("\"size\":").append(p.sizeAt(i)).append(",");
                        sb.append("\"progress\":").append(node.progress(h)).append("}");
                    }
                    sb.append("],");
                    sb.append("\"mine\":").append(mine).append("}");
                }
            }
            sb.append("]");
            json(ex, 200, sb.toString());
        }
    }

    /** 纯文字发帖（兼容旧接口）。 */
    class PostHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!"POST".equals(ex.getRequestMethod())) { json(ex, 405, "{}"); return; }
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            String text = bodyOf(ex);
            Chat.Post p = node.post(text);
            json(ex, 200, p == null ? "{\"ok\":false}" : "{\"ok\":true,\"id\":\"" + esc(p.id) + "\"}");
        }
    }

    /**
     * 发朋友圈（可带图）：body = {"text":"…","hashes":["h1","h2"]}。
     *
     * 图是先 POST /api/upload?kind=moment 一张张传上来的，这里只收哈希。
     * 不把图片和文字塞进同一个 multipart 请求：浏览器端手写 multipart 容易
     * 在边界、编码上出错，而「先传图拿哈希、再发帖」这条路径每一步都能单独重试。
     */
    class MomentPostHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!"POST".equals(ex.getRequestMethod())) { json(ex, 405, "{\"ok\":false}"); return; }
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            String body = bodyOf(ex);
            String text = jsonField(body, "text");
            List<String> hashes = jsonList(body, "hashes");
            List<String> files = new java.util.ArrayList<String>();
            if (node.media() != null) {
                for (String h : hashes) {
                    if (node.media().has(h)) files.add(h);
                }
            }
            Chat.Post p = node.postWithHashes(text == null ? "" : text, files);
            json(ex, 200, p == null ? "{\"ok\":false}" : "{\"ok\":true,\"id\":\"" + esc(p.id) + "\"}");
        }
    }

    /**
     * 上传一张图。
     *
     *   ?kind=moment          只入库，返回 {hash,size}（发朋友圈时再带上哈希）
     *   ?peer=<id>&caption=…   入库并立刻作为图片消息发给这个人
     *
     * 体积上限跟手机端一致（图片 8 MB）：超了就直接拒，别先收完再报错。
     */
    class UploadHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!"POST".equals(ex.getRequestMethod())) { json(ex, 405, "{\"ok\":false}"); return; }
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            if (node.media() == null) { json(ex, 500, "{\"ok\":false,\"msg\":\"没有媒体库\"}"); return; }
            byte[] b = bodyBytes(ex);
            if (b.length == 0) { json(ex, 400, "{\"ok\":false,\"msg\":\"空文件\"}"); return; }
            // 语音也走这条路（?kind=voice&dur=毫秒）。上限按类型分：
            // 语音 4 MB（60 秒 opus 不到 500 KB，给足余量），图 8 MB。
            String kindParam = qparam(ex, "kind", "");
            boolean voice = "voice".equals(kindParam);
            long cap = voice ? Chat.MAX_VOICE : Chat.MAX_IMAGE;
            if (b.length > cap) {
                json(ex, 413, "{\"ok\":false,\"msg\":\"" + (voice ? "语音太长（上限 4 MB）" : "图片太大（上限 8 MB）") + "\"}");
                return;
            }
            String h = node.media().putBytes(b);
            if (h.isEmpty()) { json(ex, 500, "{\"ok\":false,\"msg\":\"存盘失败\"}"); return; }
            String peer = qparam(ex, "peer");
            if (peer != null && !peer.isEmpty()) {
                // 用媒体库里那份文件发，保证「发出去的哈希」与「我本地有的文件」是同一份
                Chat.Msg m = voice
                        ? node.sendMedia(peer, Chat.VOICE, node.media().file(h), "",
                                Math.max(0, parseLongSafe(qparam(ex, "dur", "0"))))
                        : node.sendImage(peer, node.media().file(h), qparam(ex, "caption", ""));
                json(ex, 200, "{\"ok\":" + (m != null) + ",\"hash\":\"" + h + "\",\"size\":" + node.media().size(h) + "}");
                return;
            }
            json(ex, 200, "{\"ok\":true,\"hash\":\"" + h + "\",\"size\":" + node.media().size(h) + "}");
        }
    }

    /** 取媒体（图片/语音/视频/头像）。内容寻址，所以可以长期缓存。 */
    class MediaHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!"GET".equals(ex.getRequestMethod())) { text(ex, 405, ""); return; }
            if (!authorized(ex)) { text(ex, 401, "auth required"); return; }
            String h = qparam(ex, "hash");
            if (h == null || h.isEmpty() || !Avatar.validHash(h) || node.media() == null) {
                text(ex, 400, "bad hash");
                return;
            }
            if (!node.media().has(h)) {
                // 还没收到：说清楚是「在路上」还是「对方也没有」，别给一个 404 裂图
                int p = node.progress(h);
                text(ex, p == -2 ? 410 : 404, p == -2 ? "对方也没有这份文件" : "还没收到（" + Math.max(0, p) + "%）");
                return;
            }
            media(ex, node.media().readRange(h, 0, (int) Math.min(Integer.MAX_VALUE, node.media().size(h))), h);
        }
    }

    /** 资讯：账本投影出来的 12 条基底内容 + 本机与好友的投票/评论。 */
    class FeedHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!"GET".equals(ex.getRequestMethod())) { json(ex, 405, "[]"); return; }
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            List<Feed.Content> list = node.feed();
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (Feed.Content c : list) {
                if (!first) sb.append(",");
                first = false;
                sb.append("{\"id\":\"").append(esc(c.id)).append("\",");
                sb.append("\"title\":\"").append(esc(c.title)).append("\",");
                sb.append("\"source\":\"").append(esc(c.source)).append("\",");
                sb.append("\"body\":\"").append(esc(c.body)).append("\",");
                sb.append("\"label\":").append(c.label).append(",");
                sb.append("\"labelName\":\"").append(esc(Feed.LABELS[Math.max(0, Math.min(Feed.LABELS.length - 1, c.label))])).append("\",");
                sb.append("\"labelColor\":\"").append(Feed.LABEL_COLORS[Math.max(0, Math.min(Feed.LABEL_COLORS.length - 1, c.label))]).append("\",");
                sb.append("\"ts\":").append(c.time).append(",");
                sb.append("\"confirm\":").append(c.confirm).append(",");
                sb.append("\"doubt\":").append(c.doubt).append(",");
                sb.append("\"rebut\":").append(c.rebut).append(",");
                sb.append("\"sample\":").append(c.sample).append(",");
                sb.append("\"myVote\":").append(c.myVote).append(",");
                sb.append("\"caught\":").append(c.caught).append(",");
                sb.append("\"comments\":[");
                for (int i = 0; i < c.list.size(); i++) {
                    if (i > 0) sb.append(",");
                    Feed.Comment cm = c.list.get(i);
                    sb.append("{\"who\":\"").append(esc(cm.author)).append("\",");
                    sb.append("\"text\":\"").append(esc(cm.text)).append("\",");
                    sb.append("\"ts\":").append(cm.time).append("}");
                }
                sb.append("]}");
            }
            sb.append("]");
            json(ex, 200, sb.toString());
        }
    }

    /** 投票：?cid=&v=（0 确认 / 1 存疑 / 2 反驳）。事件进账本，下次同步带给好友。 */
    class VoteHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!"POST".equals(ex.getRequestMethod())) { json(ex, 405, "{\"ok\":false}"); return; }
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            String cid = qparam(ex, "cid");
            int v = -1;
            try { v = Integer.parseInt(qparam(ex, "v", "-1").trim()); } catch (Exception e) { v = -1; }
            boolean ok = node.vote(cid, v);
            json(ex, 200, "{\"ok\":" + ok + "}");
        }
    }

    class CommentHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!"POST".equals(ex.getRequestMethod())) { json(ex, 405, "{\"ok\":false}"); return; }
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            String cid = qparam(ex, "cid");
            String body = bodyOf(ex);
            String text = body.startsWith("{") ? jsonField(body, "text") : body;
            boolean ok = node.comment(cid, text);
            json(ex, 200, "{\"ok\":" + ok + "}");
        }
    }

    /**
     * 用引导码加好友：body 就是那张码（anzuo://join?...）。
     *
     * 扫码（相机识别出来）和「粘贴码」走同一个接口——两条路的结果必须一样，
     * 否则用户会发现「扫能加、粘不能加」这种莫名其妙的不一致。
     */
    class JoinHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!"POST".equals(ex.getRequestMethod())) { json(ex, 405, "{\"ok\":false}"); return; }
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            String code = bodyOf(ex).trim();
            if (code.isEmpty()) { json(ex, 400, "{\"ok\":false,\"msg\":\"码是空的\"}"); return; }
            String msg = node.addByQr(code);
            boolean ok = msg != null && (msg.startsWith("已添加") || msg.startsWith("已记下"));
            json(ex, 200, "{\"ok\":" + ok + ",\"msg\":\"" + esc(msg == null ? "码不合法" : msg) + "\"}");
        }
    }

    /** 好友操作：op=remark|delete 。备注只在本机生效，删除只删本机这一份。 */
    class FriendOpHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!"POST".equals(ex.getRequestMethod())) { json(ex, 405, "{\"ok\":false}"); return; }
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            String op = qparam(ex, "op", "");
            String id = qparam(ex, "id", "");
            String body = bodyOf(ex);
            if ("remark".equals(op)) {
                String r = body.startsWith("{") ? jsonField(body, "remark") : body;
                json(ex, 200, "{\"ok\":" + node.remark(id, r) + "}");
            } else if ("delete".equals(op)) {
                json(ex, 200, "{\"ok\":" + node.deleteFriend(id) + "}");
            } else if ("read".equals(op)) {
                boolean ok = node.store() != null && node.store().setReadTs(id, System.currentTimeMillis());
                json(ex, 200, "{\"ok\":" + ok + "}");
            } else {
                json(ex, 400, "{\"ok\":false,\"msg\":\"未知 op\"}");
            }
        }
    }

    /**
     * 我的资料：op=nick|avatar|clearavatar
     *
     *   nick         body = 新昵称（纯文本）
     *   avatar       body = 图片字节（JS 端已经缩到 256px 再传）
     *   clearavatar  回到首字色块
     */
    class MeHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!"POST".equals(ex.getRequestMethod())) { json(ex, 405, "{\"ok\":false}"); return; }
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            String op = qparam(ex, "op", "");
            if ("nick".equals(op)) {
                String body = bodyOf(ex);
                String n = body.startsWith("{") ? jsonField(body, "name") : body;
                boolean ok = node.rename(n);
                json(ex, 200, "{\"ok\":" + ok + ",\"name\":\"" + esc(node.name()) + "\"}");
            } else if ("avatar".equals(op)) {
                byte[] b = bodyBytes(ex);
                if (b.length == 0 || b.length > Avatar.MAX_BYTES) {
                    json(ex, 413, "{\"ok\":false,\"msg\":\"头像要在 512 KB 以内\"}");
                    return;
                }
                if (node.media() == null) { json(ex, 500, "{\"ok\":false}"); return; }
                String h = node.media().putBytes(b);
                boolean ok = !h.isEmpty() && node.changeAvatar(node.media().file(h));
                json(ex, 200, "{\"ok\":" + ok + ",\"avatar\":\"" + esc(node.avatarHash()) + "\"}");
            } else if ("clearavatar".equals(op)) {
                json(ex, 200, "{\"ok\":" + node.clearAvatar() + "}");
            } else {
                json(ex, 400, "{\"ok\":false,\"msg\":\"未知 op\"}");
            }
        }
    }

    /**
     * 通讯录加密备份（D69）。
     *
     *   GET              → 链上有几份、最新一份的时间、有没有改动还没写
     *   POST ?op=backup  → 立刻写一份（不等 20 秒去抖）
     *   POST ?op=restore → 试着从链上取回一次（换机/重装后的补救入口）
     *
     * 为什么要有手动入口：去抖是 20 秒，用户改完备注就想关页面走人，
     * 这时候不给他一个「现在就备份」，他会以为白改了。
     */
    class DirHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            String op = qparam(ex, "op", "");
            boolean post = "POST".equals(ex.getRequestMethod());
            if (post && "backup".equals(op)) {
                if (node.store() == null) {
                    json(ex, 200, "{\"ok\":false,\"empty\":true,\"msg\":\"本机还没有账号\"}");
                    return;
                }
                // 「没有好友」和「已经是最新的」是两件事，不能都回 already:true
                // —— 否则全新账号点「立即备份」会被告知「已经是最新的」，而链上其实一份都没有。
                if (node.store().friends().isEmpty()) {
                    json(ex, 200, "{\"ok\":false,\"empty\":true,\"msg\":\"还没有好友，暂无可备份的通讯录\"}");
                    return;
                }
                String hashBefore = node.store().dirHash();
                String h = node.backupDirNow();
                boolean ok = !h.isEmpty();
                // already 只该在「一条新事件都没写」时为真。
                // 拿操作前后的 hash 比：返回的 hash 和操作前一样 = 没动链。
                // 不能用「调用前是否 dirty」推导——从旧版本升级上来的用户 dirTs=0、
                // 不 dirty，却真的需要补写一份，那样会被误报成「已经是最新的」。
                boolean already = ok && !h.isEmpty() && h.equals(hashBefore);
                json(ex, 200, "{\"ok\":" + ok + ",\"hash\":\"" + esc(h)
                        + "\",\"already\":" + already + ",\"empty\":false,\"ts\":" + node.chainDirTs() + "}");
                return;
            }
            if (post && "restore".equals(op)) {
                int n = node.tryApplyDir();
                // 「取回 0 人」有四种原因，逐个如实回。原来一律说「链上没有更新的」，
                // 其中「本机有未发布改动」那种会让用户以为不必取回，正好反了。
                String why = node.dirSkip();
                json(ex, 200, "{\"ok\":true,\"added\":" + n + ",\"reason\":\"" + esc(why == null ? "" : why) + "\"}");
                return;
            }
            StringBuilder sb = new StringBuilder();
            sb.append("{");
            sb.append("\"count\":").append(node.chainDirCount()).append(",");
            sb.append("\"ts\":").append(node.chainDirTs()).append(",");
            sb.append("\"dirty\":")
              .append(node.store() != null && node.store().dirDirty()).append(",");
            sb.append("\"friends\":").append(node.store() == null ? 0 : node.store().friends().size());
            sb.append("}");
            json(ex, 200, sb.toString());
        }
    }

    /** 节点与账本详情（「我的」页里那张卡的展开）。 */
    class NodeInfoHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            List<Wire.Ev> evs = node.store() == null ? new java.util.ArrayList<Wire.Ev>() : node.store().ledger();
            StringBuilder sb = new StringBuilder();
            sb.append("{");
            sb.append("\"id\":\"").append(esc(node.id())).append("\",");
            sb.append("\"name\":\"").append(esc(node.name())).append("\",");
            sb.append("\"publicAddr\":\"").append(esc(node.publicAddressForQr())).append("\",");
            sb.append("\"port\":").append(node.port()).append(",");
            // DHT 现在真的在跑了：报真实端口。跑不起来（端口被占）时报 0，
            // 界面显示「未启用」——绝不报一个没人监听的端口。
            sb.append("\"dhtPort\":").append(node.dhtRunning() ? Dht.PORT : 0).append(",");
            sb.append("\"dhtBootstraps\":").append(node.store() == null ? 0 : node.store().bootstraps().size()).append(",");
            sb.append("\"inboundKnockedAt\":").append(node.inboundKnockedAt()).append(",");
            sb.append("\"height\":").append(Wire.height(evs)).append(",");
            sb.append("\"tip\":\"").append(Wire.tip(evs)).append("\",");
            sb.append("\"genesis\":\"").append(Wire.genesis16()).append("\",");
            sb.append("\"events\":").append(evs.size()).append(",");
            sb.append("\"relayReady\":").append(node.relayReady()).append(",");
            sb.append("\"relayBytes\":").append(node.relayBytes()).append(",");
            sb.append("\"mediaBytes\":").append(node.media() == null ? 0 : node.media().used()).append(",");
            sb.append("\"friends\":").append(node.store() == null ? 0 : node.store().friends().size()).append(",");
            sb.append("\"posts\":").append(node.store() == null ? 0 : node.store().moments().size());
            sb.append("}");
            json(ex, 200, sb.toString());
        }
    }

    class DialHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!"POST".equals(ex.getRequestMethod())) { json(ex, 405, "{}"); return; }
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            final String hp = bodyOf(ex).trim();
            new Thread(new Runnable() {
                public void run() { node.dial(hp); }
            }, "web-dial").start();
            json(ex, 200, "{\"ok\":true}");
        }
    }

    class SayHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!"POST".equals(ex.getRequestMethod())) { json(ex, 405, "{}"); return; }
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            String body = bodyOf(ex).trim();
            // 支持两种：JSON {"peer":"..","text":".."}，或「peerId\t文本」
            String peer = null, text = body;
            if (body.startsWith("{")) {
                try {
                    // 极简 JSON 解析：只取 peer 和 text 字段
                    peer = jsonField(body, "peer");
                    text = jsonField(body, "text");
                } catch (Exception e) { peer = null; }
            } else {
                int tab = body.indexOf('\t');
                if (tab > 0) { peer = body.substring(0, tab).trim(); text = body.substring(tab + 1); }
            }
            if (peer == null || peer.isEmpty() || text == null || text.trim().isEmpty()) {
                json(ex, 400, "{\"ok\":false,\"msg\":\"peer 或 text 缺失\"}");
                return;
            }
            // sayTo 在没连接时会顺带拨号（可能几秒）。消息在拨号之前就已落盘，
            // 所以这里异步发，立刻回 ok——不要为了等一个布尔值把整站堵住。
            final String fPeer = peer, fText = text;
            new Thread(new Runnable() {
                public void run() { node.sayTo(fPeer, fText); }
            }, "web-say").start();
            json(ex, 200, "{\"ok\":true}");
        }
    }

    /** 从形如 {"a":"x","b":"y"} 的 JSON 里取字符串字段（极简，够用即可）。 */
    private static String jsonField(String json, String key) {
        int i = json.indexOf("\"" + key + "\"");
        if (i < 0) return null;
        int c = json.indexOf(':', i);
        if (c < 0) return null;
        int q = json.indexOf('"', c + 1);
        if (q < 0) return null;
        int e = json.indexOf('"', q + 1);
        if (e < 0) return null;
        return json.substring(q + 1, e);
    }

    /** 通话控制：action=state(查)/dial(呼)/accept(接)/reject(拒)/hangup(挂)。 */
    /**
     * 视频帧通道。浏览器是唯一的编解码方（WebCodecs），这里只搬字节。
     *
     *   POST ?w=640&h=360   body = H.264 Annex-B 裸流 → 打成 @VFR 发给对端
     *   GET  ?after=<seq>   → {"frames":[{seq,w,h,b64}…]}，没有新帧返回空数组
     *
     * 为什么用短轮询而不是 WebSocket：JDK 自带的 com.sun.net.httpserver 没法
     * 把连接升级成 WebSocket，只能用另一个端口自己写一套握手——部署时多一个
     * 要开放的端口，是实打实的成本。15fps 下每次轮询几 KB，本机/局域网完全够。
     */
    class VideoFrameHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            if ("POST".equals(ex.getRequestMethod())) {
                byte[] nal = bodyBytes(ex);
                if (nal.length == 0) { json(ex, 400, "{\"ok\":false}"); return; }
                if (nal.length > 512 * 1024) { json(ex, 413, "{\"ok\":false,\"msg\":\"帧太大\"}"); return; }
                int w = (int) parseLongSafe(qparam(ex, "w", "0"));
                int h = (int) parseLongSafe(qparam(ex, "h", "0"));
                boolean ok = node.sendVideoFrame(nal, w, h);
                json(ex, 200, "{\"ok\":" + ok + "}");
                return;
            }
            long after = parseLongSafe(qparam(ex, "after", "0"));
            List<Node.VFrame> frames = node.videoFramesAfter(after, 8);
            StringBuilder sb = new StringBuilder("{\"frames\":[");
            boolean first = true;
            for (Node.VFrame f : frames) {
                if (!first) sb.append(",");
                first = false;
                sb.append("{\"seq\":").append(f.seq)
                  .append(",\"w\":").append(f.w)
                  .append(",\"h\":").append(f.h)
                  .append(",\"b64\":\"").append(Base64.encode(f.nal)).append("\"}");
            }
            sb.append("],\"kind\":").append(Call.kind())
              .append(",\"state\":").append(Call.state()).append("}");
            json(ex, 200, sb.toString());
        }
    }

    /**
     * 网页音频通道。声音不经过服务器声卡——桥跑在云上，没有麦克风也没有音箱。
     *
     *   POST  body = μ-law 裸字节（8 kHz 单声道）→ 发给对端
     *   GET  ?after=<seq>                        → {"frames":[{seq,b64}…],"state":n}
     *
     * 上行一帧 160 字节（20 ms），下行同样；60 ms 轮询一次完全够 8 kHz 语音。
     */
    class AudioFrameHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            if ("POST".equals(ex.getRequestMethod())) {
                byte[] ulaw = bodyBytes(ex);
                if (ulaw.length == 0 || ulaw.length > 4096) { json(ex, 400, "{\"ok\":false}"); return; }
                json(ex, 200, "{\"ok\":" + Call.webUp(ulaw) + "}");
                return;
            }
            long after = parseLongSafe(qparam(ex, "after", "-1"));
            // after<0 表示「我刚接通，从当前游标开始」——不回放接通前的声音
            if (after < 0) after = Call.webAudioSeq();
            List<Call.AFrame> frames = Call.webAudioAfter(after, 16);
            StringBuilder sb = new StringBuilder("{\"frames\":[");
            boolean first = true;
            for (Call.AFrame f : frames) {
                if (!first) sb.append(",");
                first = false;
                sb.append("{\"seq\":").append(f.seq)
                  .append(",\"b64\":\"").append(Base64.encode(f.data)).append("\"}");
            }
            sb.append("],\"state\":").append(Call.state()).append("}");
            json(ex, 200, sb.toString());
        }
    }

    class CallHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!authorized(ex)) { json(ex, 401, "{\"auth\":false}"); return; }
            String q = ex.getRequestURI().getQuery();
            String action = "state";
            if (q != null) {
                for (String kv : q.split("&")) {
                    if (kv.startsWith("action=")) { action = kv.substring(7); break; }
                }
            }
            if ("state".equals(action)) {
                StringBuilder sb = new StringBuilder();
                sb.append("{\"state\":").append(Call.state())
                  .append(",\"kind\":").append(Call.kind())
                  .append(",\"detail\":\"").append(esc(Call.detail()))
                  .append("\",\"peer\":\"").append(esc(Call.peer())).append("\"}");
                json(ex, 200, sb.toString());
            } else if ("dial".equals(action)) {
                final String who = bodyOf(ex).trim();
                final int type = (int) parseLongSafe(qparam(ex, "type", "1"));
                if (who.isEmpty()) { json(ex, 400, "{\"ok\":false}"); return; }
                // 拨号要等最多 10 秒，绝不能占着 HTTP 线程——否则整站（含二维码图片）跟着卡住。
                new Thread(new Runnable() {
                    public void run() { Call.dial(who, type); }
                }, "web-call-dial").start();
                json(ex, 200, "{\"ok\":true}");
            } else if ("accept".equals(action)) {
                Call.accept();
                json(ex, 200, "{\"ok\":true}");
            } else if ("reject".equals(action)) {
                Call.reject();
                json(ex, 200, "{\"ok\":true}");
            } else if ("hangup".equals(action)) {
                Call.hangup();
                json(ex, 200, "{\"ok\":true}");
            } else {
                json(ex, 400, "{\"ok\":false,\"msg\":\"未知 action\"}");
            }
        }
    }

    /** 构建「我的码」payload——完整好友码，与手机端 ScreenShare/Qr.payload 完全一致。 */
    private String qrPayload() {
        // 统一由 Node 生成：命令行 qr 和网页「我的码」必须是同一个串，
        // 否则线上排查时两边看到的码不一样，会浪费一整轮排查。
        return node.qrCode();
    }

    /** IPv6 加方括号，v4/主机名原样。 */
    private static String bracket(String host) {
        return host.indexOf(':') >= 0 ? "[" + host + "]" : host;
    }

    class QrHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!"GET".equals(ex.getRequestMethod())) { text(ex, 405, ""); return; }
            if (!authorized(ex)) { text(ex, 401, "auth required"); return; }
            String payload = qrPayload();
            if (payload == null) { text(ex, 200, "(这台机器没有可用地址：先连上网络再出示)"); return; }
            text(ex, 200, payload);
        }
    }

    /** 二维码 PNG。自己按「整数模块 + 4 模块静区」画，不交给 zxing 缩放。 */
    class QrPngHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!"GET".equals(ex.getRequestMethod())) { text(ex, 405, ""); return; }
            if (!authorized(ex)) { text(ex, 401, "auth required"); return; }
            String payload = qrPayload();
            if (payload == null) {
                // 不能返回 500——浏览器只会显示一个裂图，用户看不出原因。
                text(ex, 503, "(这台机器没有可用地址：先连上网络再出示)");
                return;
            }
            byte[] png = qrPng(payload);
            if (png == null) { text(ex, 500, "qr encode failed"); return; }
            ex.getResponseHeaders().set("Content-Type", "image/png");
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.sendResponseHeaders(200, png.length);
            OutputStream os = ex.getResponseBody();
            os.write(png);
            os.close();
        }
    }

    /**
     * 文本 → PNG 字节。
     *
     * 不用 QRCodeWriter().encode(text, ..., px, px)：它把整个码按「尽可能大的整数倍」塞进
     * px 里，剩下的空间留白，模块边长会变成 5 或 6 像素混着；前端再给一个 220px 的固定宽高
     * 做非整数缩放，模块就彻底不齐了——屏幕上的码看着正常，手机却对不上焦。
     *
     * 这里直接取模块矩阵（Encoder.encode → ByteMatrix），自己按固定 scale 画，静区留 4 个模块
     * （规范值；原来的 1 个模块太窄，贴在白卡片上还勉强，一旦卡片是深色就废）。
     */
    private byte[] qrPng(String text) {
        if (text == null || text.isEmpty()) return null;
        try {
            Map<EncodeHintType, Object> hints = new EnumMap<EncodeHintType, Object>(EncodeHintType.class);
            hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
            com.google.zxing.qrcode.encoder.QRCode code =
                    com.google.zxing.qrcode.encoder.Encoder.encode(text, ErrorCorrectionLevel.M, hints);
            com.google.zxing.qrcode.encoder.ByteMatrix bm = code.getMatrix();
            int n = bm.getWidth();
            final int quiet = 4, scale = 5;          // 5px/模块：375 宽的网页刚好放得下，又不必缩放
            int px = (n + quiet * 2) * scale;
            BufferedImage img = new BufferedImage(px, px, BufferedImage.TYPE_INT_RGB);
            java.awt.Graphics2D g = img.createGraphics();
            g.setColor(new java.awt.Color(0xFFFFFF));
            g.fillRect(0, 0, px, px);
            g.setColor(new java.awt.Color(0x0B1220));
            for (int y = 0; y < n; y++)
                for (int x = 0; x < n; x++)
                    if (bm.get(x, y) == 1)
                        g.fillRect((x + quiet) * scale, (y + quiet) * scale, scale, scale);
            g.dispose();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            ImageIO.write(img, "png", bos);
            return bos.toByteArray();
        } catch (Exception e) {
            System.out.println("[web] 二维码生成失败：" + e);
            return null;
        }
    }

    /**
     * 静态文件：**先取 jar 里的 /web/，找不到再看磁盘上的 web/**。
     *
     * 顺序是故意的。以前网页是单独一个文件，部署时只换 jar 不换 index.html（或者反过来）
     * 就会出现「后端新版、前端旧版」的错配——按钮点了没反应、图片取不到，而且每次都得
     * 靠人记得两个文件一起传。打进 jar 之后，「一个 jar = 一个完整版本」，服务器上残留的
     * 旧 web/ 目录也不会再盖住它。磁盘目录只在 jar 里没有该文件时兜底（本地调试用）。
     */
    class StaticHandler implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            String path = ex.getRequestURI().getPath();
            if (path == null || path.equals("/") || path.isEmpty()) path = "/index.html";
            if (path.contains("..")) { text(ex, 400, "bad path"); return; }

            byte[] b = classpathBytes(path);
            if (b == null) {
                File f = new File(webRoot, path);
                if (f.isFile()) b = Files.readAllBytes(f.toPath());
            }
            // 单页应用：认不出的路径一律回 index.html
            if (b == null && !path.equals("/index.html")) b = classpathBytes("/index.html");
            if (b == null) {
                File f = new File(webRoot, "index.html");
                if (f.isFile()) b = Files.readAllBytes(f.toPath());
            }
            if (b == null) { text(ex, 404, "not found"); return; }
            sendBytes(ex, path.endsWith(".html") || path.endsWith("/") ? "/index.html" : path, b);
        }

        private byte[] classpathBytes(String path) throws IOException {
            java.io.InputStream in = WebServer.class.getResourceAsStream("/web" + path);
            if (in == null) return null;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return bos.toByteArray();
        }
    }

    private void sendBytes(HttpExchange ex, String path, byte[] b) throws IOException {
        String ct = "text/html; charset=utf-8";
        if (path.endsWith(".css")) ct = "text/css; charset=utf-8";
        else if (path.endsWith(".js")) ct = "application/javascript; charset=utf-8";
        else if (path.endsWith(".png")) ct = "image/png";
        else if (path.endsWith(".svg")) ct = "image/svg+xml";
        ex.getResponseHeaders().set("Content-Type", ct);
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, b.length);
        OutputStream os = ex.getResponseBody();
        os.write(b);
        os.close();
    }
}
