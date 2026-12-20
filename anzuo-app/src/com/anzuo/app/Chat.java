package com.anzuo.app;

import java.util.ArrayList;
import java.util.List;

/**
 * 通信层的数据模型：消息、朋友圈、好友。
 *
 * 不碰 Android，可以在桌面上单测。
 *
 * 三条规则：
 *  1. 消息是不可变的：id = SHA-256(规范串) 前 16，任何设备算出来都一样。
 *  2. 每条消息都带发送者的 ECDSA 签名；接收方用好友的公钥验，公钥的哈希必须等于好友 ID。
 *     ——这是「好友」这个词唯一有意义的实现方式。
 *  3. 媒体不塞进消息，只放哈希与体积；文件另走 GETF/FIL 通道。
 */
public class Chat {

    public static final int TEXT = 0;
    public static final int IMAGE = 1;
    public static final int VOICE = 2;
    public static final int VIDEO = 3;
    public static final int SYSTEM = 4;     // 本地提示，不签名、不上线

    /** 100 MB 是视频的硬上限；超过直接拒收，不弹「仍要发送」 */
    public static final long MAX_VIDEO = 100L * 1024 * 1024;
    public static final long MAX_IMAGE = 8L * 1024 * 1024;
    public static final long MAX_VOICE = 4L * 1024 * 1024;
    public static final int VOICE_MAX_MS = 60_000;

    // ================================================================ 消息
    public static class Msg {
        /** 待发送：已落盘，还没试过（D55） */
        public static final int ST_DRAFT = 0;
        /** 已发出：写进 socket，等 ACK，最多保持 Delivery.ACK_TIMEOUT */
        public static final int ST_SENT = 1;
        /** 已送达：收到对方的 ACK，唯一的确证 */
        public static final int ST_DELIVERED = 2;
        /** 已暂存：试过，没成；或者根本连不上 */
        public static final int ST_STORED = 3;

        public String id = "";
        public String from = "";
        public String to = "";
        public int kind = TEXT;
        public long ts;
        public String body = "";        // 文字内容 / 图片说明
        public String mh = "";          // 媒体哈希（sha256 前 32 位十六进制）
        public long msize;              // 媒体字节数
        public long mdur;               // 语音/视频时长（毫秒）
        public String sig = "";         // base64(DER)

        // —— 以下只在本地视图里用，不参与编码 ——
        public boolean out;             // 我发的
        public boolean acked;           // 对方已确认收到
        public int progress = -1;       // 媒体传输进度 0..100，-1 表示无
        public int state = ST_DRAFT;    // 送达状态（只有 out 的消息有意义）
        public long sentAt;             // 最后一次成功写进 socket 的时刻

        public boolean hasMedia() {
            return mh != null && !mh.isEmpty();
        }
    }

    /** 规范串：签名与 id 都基于它，字段顺序不许改 */
    public static String canon(Msg m) {
        return "1\t" + Wire.esc(m.from) + "\t" + Wire.esc(m.to) + "\t" + m.kind + "\t"
                + m.ts + "\t" + Wire.esc(m.mh) + "\t" + m.msize + "\t" + m.mdur + "\t"
                + Wire.esc(m.body);
    }

    public static String enc(Msg m) {
        return canon(m) + "\t" + Wire.esc(m.sig);
    }

    /** 解析失败返回 null（坏数据一律丢弃） */
    public static Msg dec(String line) {
        if (line == null) return null;
        String[] f = line.split("\t", -1);
        if (f.length != 10 || !"1".equals(f[0])) return null;
        Msg m = new Msg();
        m.from = Wire.unesc(f[1]);
        m.to = Wire.unesc(f[2]);
        try {
            m.kind = Integer.parseInt(f[3]);
            m.ts = Long.parseLong(f[4]);
            m.msize = Long.parseLong(f[6]);
            m.mdur = Long.parseLong(f[7]);
        } catch (Exception e) {
            return null;
        }
        m.mh = Wire.unesc(f[5]);
        m.body = Wire.unesc(f[8]);
        m.sig = Wire.unesc(f[9]);
        m.id = sha16(canon(m));
        return m;
    }

    public static Msg make(String from, String to, int kind, String body,
                           String mh, long msize, long mdur, long ts) {
        Msg m = new Msg();
        m.from = from;
        m.to = to;
        m.kind = kind;
        m.body = body == null ? "" : body;
        m.mh = mh == null ? "" : mh;
        m.msize = msize;
        m.mdur = mdur;
        m.ts = ts;
        m.id = sha16(canon(m));
        return m;
    }

    public static String sha16(String s) {
        return Wire.sha(s).substring(0, 16);
    }

    /**
     * 这条消息能不能上线传输。
     *
     * 两道闸，缺一不可：
     *
     *   1. SYSTEM（通话记录、本地提示）**永远不上线**。它是「本机发生的事实」，
     *      不签名、没有 sig，对方收下也验不过；更糟的是发送方会一直等一个永远
     *      不会来的 ACK，于是每 20 秒重发一次，永不停止。v0.74 之前真实发生过：
     *      两台设备各攒了 31 条通话记录，互相重发了一整夜。
     *
     *   2. 没有签名的消息也不发。没有 sig 的 MSG 到达对端只会被验签拒绝，
     *      等同于「发出去必然失败」，留在本机比发出去更诚实。
     */
    public static boolean transmittable(Msg m) {
        if (m == null) return false;
        if (m.kind == SYSTEM) return false;
        return m.sig != null && !m.sig.isEmpty();
    }

    /** 校验签名；pubB64 为空表示没有对方公钥，一律不通过 */
    public static boolean verify(Msg m, String pubB64) {
        if (m == null || m.sig == null || m.sig.isEmpty()) return false;
        if (pubB64 == null || pubB64.isEmpty()) return false;
        // 先确认公钥确实属于这个 ID——否则任何人都能自签一段公钥冒充别人
        if (!Crypto.idFromPub(pubB64).equals(m.from)) return false;
        return Crypto.verify(pubB64, canon(m), m.sig);
    }

    // ================================================================ 朋友圈
    /** 一条朋友圈最多几张图。和微信一样是 9——再多就不是「九宫格」了 */
    public static final int MAX_POST_IMAGES = 9;

    public static class Post {
        public String id = "";
        public String author = "";
        public String name = "";
        public String text = "";
        /**
         * 第一张图。老格式（单图）只认这两个字段，所以它们必须一直有效；
         * 多图时才额外带上完整的 mhs/msz，见 canon()。
         */
        public String mh = "";
        public long msize;
        /** 全部图片，按发布时的顺序；空表示纯文字 */
        public List<String> mhs = new ArrayList<String>();
        public List<Long> msz = new ArrayList<Long>();
        public long ts;
        public String sig = "";

        public boolean hasMedia() {
            return mediaCount() > 0;
        }

        /**
         * 张数。以 mhs 为准，但**空的 mhs + 有 mh** 也算一张：
         * 老数据、手工构造的对象（只在测试和恢复路径里出现）都可能是这样，
         * 让它们退回「单图」比返回 0 张安全——不会把图整条弄丢。
         */
        public int mediaCount() {
            int n = mhs == null ? 0 : mhs.size();
            if (n == 0 && mh != null && !mh.isEmpty()) return 1;
            return n;
        }

        public String hashAt(int i) {
            if (mhs == null || mhs.isEmpty()) return i == 0 && mh != null ? mh : "";
            return i < 0 || i >= mhs.size() ? "" : mhs.get(i);
        }

        public long sizeAt(int i) {
            if (msz == null || msz.isEmpty()) return i == 0 ? msize : 0;
            return i < 0 || i >= msz.size() ? 0 : msz.get(i);
        }
    }

    /** 多图的附加段：版本号 + 每张一个 "hash:size"，逗号分隔 */
    static String album(Post p) {
        StringBuilder b = new StringBuilder("1");
        for (int i = 0; i < p.mhs.size(); i++) {
            b.append(',').append(p.mhs.get(i)).append(':').append(p.sizeAt(i));
        }
        return b.toString();
    }

    /**
     * 规范串（签名的原文）。
     *
     * 单图/纯文字**必须**和旧版一字不差：老好友还在用旧版，改了它，
     * 他们那边验签就全红。多图才追加一段 ALBUM，老版本读到不认识的
     * 列会当成坏消息丢掉——丢一条多图朋友圈，总好过整条链路报假警。
     */
    public static String canon(Post p) {
        String base = "P\t" + Wire.esc(p.author) + "\t" + p.ts + "\t" + Wire.esc(p.mh) + "\t"
                + p.msize + "\t" + Wire.esc(p.text);
        if (p.mhs != null && p.mhs.size() > 1) return base + "\tALBUM\t" + album(p);
        return base;
    }

    public static String enc(Post p) {
        return canon(p) + "\t" + Wire.esc(p.name) + "\t" + Wire.esc(p.sig);
    }

    public static Post decPost(String line) {
        if (line == null) return null;
        String[] f = line.split("\t", -1);
        // 8 列 = 老格式（单图/纯文字）；10 列 = 多图（多了一段 ALBUM 和哈希）
        boolean multi = f.length == 10 && "ALBUM".equals(f[6]);
        if (!multi && f.length != 8) return null;
        if (!"P".equals(f[0])) return null;
        Post p = new Post();
        p.author = Wire.unesc(f[1]);
        try {
            p.ts = Long.parseLong(f[2]);
            p.msize = Long.parseLong(f[4]);
        } catch (Exception e) {
            return null;
        }
        p.mh = Wire.unesc(f[3]);
        p.text = Wire.unesc(f[5]);
        if (multi) {
            if (!unalbum(p, f[7])) return null;
            p.name = Wire.unesc(f[8]);
            p.sig = Wire.unesc(f[9]);
        } else {
            p.name = Wire.unesc(f[6]);
            p.sig = Wire.unesc(f[7]);
            if (!p.mh.isEmpty()) {
                p.mhs.add(p.mh);
                p.msz.add(p.msize);
            }
        }
        p.id = sha16(canon(p));
        return p;
    }

    /** 解析 "1,h:s,h:s…"。任何一处不合法就整条作废，不猜 */
    private static boolean unalbum(Post p, String s) {
        String[] parts = s == null ? new String[0] : s.split(",", -1);
        if (parts.length < 2 || !"1".equals(parts[0])) return false;
        if (parts.length - 1 > MAX_POST_IMAGES) return false;
        for (int i = 1; i < parts.length; i++) {
            int c = parts[i].lastIndexOf(':');
            if (c <= 0) return false;
            String h = parts[i].substring(0, c);
            if (!Avatar.validHash(h) || h.isEmpty()) return false;
            long sz;
            try {
                sz = Long.parseLong(parts[i].substring(c + 1).trim());
            } catch (Exception e) {
                return false;
            }
            if (sz < 0) return false;
            p.mhs.add(h);
            p.msz.add(sz);
        }
        // 第 4/5 列必须和相册里的第一张一致，否则就是被改过的数据
        if (!p.mhs.get(0).equals(p.mh) || p.msz.get(0).longValue() != p.msize) return false;
        return true;
    }

    public static Post makePost(String author, String name, String text,
                                String mh, long msize, long ts) {
        List<String> hs = new ArrayList<String>();
        List<Long> ss = new ArrayList<Long>();
        if (mh != null && !mh.isEmpty()) {
            hs.add(mh);
            ss.add(msize);
        }
        return makePost(author, name, text, hs, ss, ts);
    }

    public static Post makePost(String author, String name, String text,
                                List<String> hashes, List<Long> sizes, long ts) {
        Post p = new Post();
        p.author = author;
        p.name = name == null ? "" : name;
        p.text = text == null ? "" : text;
        p.ts = ts;
        if (hashes != null) {
            for (int i = 0; i < hashes.size() && i < MAX_POST_IMAGES; i++) {
                String h = hashes.get(i);
                if (h == null || h.isEmpty()) continue;
                p.mhs.add(h);
                p.msz.add(sizes != null && i < sizes.size() && sizes.get(i) != null
                        ? sizes.get(i) : 0L);
            }
        }
        if (!p.mhs.isEmpty()) {
            p.mh = p.mhs.get(0);
            p.msize = p.msz.get(0);
        }
        p.id = sha16(canon(p));
        return p;
    }

    public static boolean verify(Post p, String pubB64) {
        if (p == null || p.sig == null || p.sig.isEmpty()) return false;
        if (pubB64 == null || pubB64.isEmpty()) return false;
        if (!Crypto.idFromPub(pubB64).equals(p.author)) return false;
        return Crypto.verify(pubB64, canon(p), p.sig);
    }

    // ================================================================ 好友
    public static class Friend {
        public String id = "";
        /** 对方自己填的昵称。可以重复、可以改，也随时可能是空的 */
        public String name = "";
        /** 我给他起的备注。只存在我这一端，优先于 name 显示（D65） */
        public String remark = "";
        public String pub = "";
        public String addr = "";        // host:port，最近一次已知（主地址）
        /**
         * 全部已知地址（含 addr），按优先级排。为什么要有它而不只用 addr：
         * 同一个人在不同网络里的地址是不同的——同一个 WiFi 是内网 v4，
         * 换到流量/别的 WiFi 就变成全局 v6 或另一个 v4。只留一个 addr，
         * 「不在一个局域网」就永远拨不通，因为手里只有对方的内网地址。
         * 多地址才能让跨网场景有机会连上（D72）。
         */
        public final java.util.List<String> addrs = new java.util.ArrayList<String>();
        public long lastSeen;
        public boolean online;
        public long lastReadTs;         // 本地已读位置
        /**
         * 他发给我的累计字节数（只算入站，D66）。
         *
         * 为什么要逐人记：这个应用没有服务器，流量全是你自己的。
         * 一个好友不停地重连、重发、推媒体，账单上不会写是谁花的，
         * 只能自己数——所以就数在这里，通讯录里一行一个。
         * 跨连接累加、跨重启保留（friends.txt 第 8 列），清零走 friendMenu。
         */
        public long rx;

        /**
         * 他头像的媒体哈希（D71）。空 = 没有头像，界面退回首字色块。
         * 文件本身走 GETF/FIL 分块，和图片消息是同一条路——头像只是一张很小的图。
         */
        public String avatar = "";
        /** 头像版本：本人签名时用的时间戳。只有更大的才允许覆盖 */
        public long avatarTs;
        /** 头像字节数，给「还没到」时的进度用 */
        public long avatarSize;

        /**
         * 界面上该显示什么：备注 > 对方昵称 > ID 前六位。
         *
         * 这三层各有各的道理：备注是我自己起的名（最可信、最不容易重名）；
         * 昵称是对方自己写的（会变，也可能和别人一样）；ID 是唯一但没法看。
         */
        public String display() {
            if (remark != null && !remark.trim().isEmpty()) return remark.trim();
            return shortName();
        }

        public String shortName() {
            if (name != null && !name.isEmpty()) return name;
            return id.length() >= 6 ? id.substring(0, 6) : id;
        }

        /** 有备注时，把对方原来叫什么也带出来，避免「这个人是谁」 */
        public String subName() {
            if (remark == null || remark.trim().isEmpty()) return "";
            return shortName();
        }

        /** 把 addr 并进候选列表（去重、addr 永远排第一），返回候选个数 */
        public int syncAddrs() {
            java.util.List<String> out = new java.util.ArrayList<String>();
            if (addr != null && !addr.isEmpty()) out.add(addr);
            for (String a : addrs) {
                if (a != null && !a.isEmpty() && !out.contains(a)) out.add(a);
            }
            addrs.clear();
            addrs.addAll(out);
            return addrs.size();
        }
    }

    // ================================================================ 工具
    /**
     * 是不是「还叫不出名字」的占位昵称：用户 + 4 位十六进制。
     *
     * 换设备恢复时昵称拿不回来（它不在短语里，也不在链上），只能先占位；
     * 好友连上来会告诉我们「在我这儿你叫什么」，这时才把真名换回去。
     * 判据必须严格——宽松一点，任何人都能借一次连接改掉你的显示名。
     */
    public static boolean isPlaceholder(String name) {
        if (name == null) return true;
        String s = name.trim();
        if (!s.startsWith("用户") || s.length() != 6) return false;
        for (int i = 2; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) return false;
        }
        return true;
    }

    /**
     * 还没名字的人先叫「用户 + 4 位十六进制」。
     *
     * 必须和 isPlaceholder 的判据完全对齐（用户 + 4 位小写十六进制，共 6 字）：
     * 一边生成、一边校验，格式差一个字就会被判成「真名」，以后再也换不回来。
     */
    public static String placeholderName(String id) {
        String h = (id == null) ? "" : id.replaceAll("[^0-9a-f]", "");
        if (h.length() < 4) h = (h + "0000");
        return "用户" + h.substring(0, 4);
    }

    /**
     * 昵称清洗：去掉控制字符、折叠空格、截断。
     *
     * 昵称是唯一允许重复的字段，所以这里不做任何唯一性检查——
     * 它只影响「别人怎么看你」，不影响「你是谁」（那是 account ID）。
     */
    public static String cleanNick(String s) {
        return clean(s, 12);
    }

    /** 备注清洗：比昵称宽一点，24 个字符 */
    public static String cleanRemark(String s) {
        return clean(s, 24);
    }

    private static String clean(String s, int max) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        boolean space = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\t' || c == '\n' || c == '\r' || c == ' ') {
                space = true;
                continue;
            }
            if (c < 0x20) continue;
            if (space && sb.length() > 0) sb.append(' ');
            space = false;
            sb.append(c);
        }
        String v = sb.toString().trim();
        return v.length() > max ? v.substring(0, max) : v;
    }

    public static String preview(Msg m) {
        if (m == null) return "";
        if (m.kind == IMAGE) return "[图片]" + (m.body.isEmpty() ? "" : " " + m.body);
        if (m.kind == VOICE) return "[语音] " + (m.mdur / 1000) + "″";
        if (m.kind == VIDEO) return "[视频] " + (m.mdur / 1000) + "″ · " + Wire.bytes(m.msize);
        return m.body;
    }

    /**
     * 只给日志用的摘要——**永远不含正文**。
     *
     * 日志（logcat / bridge.log）任何能碰到设备或服务器的人都看得见，
     * 正文进了日志就等于把聊天记录送出去，签名挡不住「被看见」。
     * 界面要正文用 preview()；打日志一律用这个（与 PC 端 Chat.logPreview 同构）。
     */
    public static String logPreview(Msg m) {
        if (m == null) return "";
        if (m.kind == IMAGE) return "[图片" + (m.mh.isEmpty() ? "" : " " + m.mh.substring(0, 8)) + "]"
                + (m.body.isEmpty() ? "" : " 附言" + m.body.length() + "字");
        if (m.kind == VOICE) return "[语音] " + (m.mdur / 1000) + "″";
        if (m.kind == VIDEO) return "[视频] " + (m.mdur / 1000) + "″ · " + Wire.bytes(m.msize);
        return "<正文 " + (m.body == null ? 0 : m.body.length()) + " 字>";
    }

    /** 按 (ts, id) 排的确定性全序——两端合并后顺序必须一样 */
    public static List<Msg> sorted(List<Msg> in) {
        List<Msg> out = new ArrayList<Msg>();
        if (in != null) for (Msg m : in) if (m != null) out.add(m);
        java.util.Collections.sort(out, new java.util.Comparator<Msg>() {
            public int compare(Msg a, Msg b) {
                if (a.ts != b.ts) return a.ts < b.ts ? -1 : 1;
                return a.id.compareTo(b.id);
            }
        });
        return out;
    }

    public static long maxTs(List<Msg> msgs, String from) {
        long t = 0;
        if (msgs != null) for (Msg m : msgs) {
            if (from == null || from.equals(m.from)) t = Math.max(t, m.ts);
        }
        return t;
    }

    /**
     * 一份媒体的总字节数——进度条的分母。
     *
     * 必须同时翻会话和朋友圈：图可能先出现在聊天里，也可能只出现在朋友圈。
     * 早先只翻了会话，于是朋友圈的图算不出分母，进度永远 0%，
     * 界面上就是那句「图片接收中 0%」永远不动。
     */
    public static long mediaTotal(java.util.List<Msg> msgs, java.util.List<Post> posts, String hash) {
        if (hash == null || hash.isEmpty()) return 0;
        if (msgs != null) {
            for (Msg m : msgs) {
                if (m != null && hash.equals(m.mh) && m.msize > 0) return m.msize;
            }
        }
        if (posts != null) {
            for (Post p : posts) {
                if (p == null) continue;
                for (int i = 0; i < p.mediaCount(); i++) {
                    if (hash.equals(p.hashAt(i)) && p.sizeAt(i) > 0) return p.sizeAt(i);
                }
            }
        }
        return 0;
    }
}
