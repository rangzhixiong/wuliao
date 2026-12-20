package com.anzuo.app;

import java.util.ArrayList;
import java.util.List;

/**
 * 桥转发协议（§17.14 的落地）。
 *
 * 背景：两个互相够不到的节点 A、B（例如 A 在纯移动数据、B 在无 v6 的局域网），
 * 只要网络里存在一台「入站可达」的节点 C，A 和 B 就各自主动连到 C，C 在中间
 * 透传它们之间的帧。C 就是「桥」。
 *
 * 关键设计（对齐需求说明 D44/D45/D46/D48 与 §17.14）：
 *
 *   1. 桥不是特权节点、不是服务器。它就是一台「恰好有公网地址 + 入站可达」
 *      的普通节点。跑同一份代码、同一个身份、同一套握手。唯一区别是它
 *      「恰好能被别人连上」。
 *
 *   2. 桥只透传，不解析、不落盘、看不懂内容。A 发往 B 的帧已经过 A↔B 之间的
 *      端到端处理（签名，将来加密），桥只是把这段字节原样搬过去。桥没有
 *      A↔B 的会话密钥，所以它是「瞎眼」的——只能看到「有人在借我转发」，
 *      看不到「说了什么」。
 *
 *   3. 信令层强制、媒体层自愿（D48）：信令转发默认开（≤50MB/天），媒体转发
 *      默认关、用户自愿开。桥转发计分按「字节数」统一计量（§17.14），
 *      信令与媒体同价。
 *
 *   4. 转发路径自动选，不可人为指定（§17.14.3）：桥由客户端按
 *      「入站可达 + 负载 + 随机」自动选，攻击者无法指定「必须走我自己的桥」。
 *
 * 本类只定义「帧格式 + 纯函数」，不碰 Android、不碰网络、不碰文件，桌面可单测。
 * 真正的收发逻辑在 Comm（安卓）和 Node（PC）里。
 */
public class Relay {

    // ================================================================ 帧命令

    /**
     * 桥宣告：告诉对端「我入站可达，愿意当桥，现在可以替你转发」。
     * 由桥在握手后主动发给每个连上它的节点，让它们知道「这台是桥」。
     *
     * 字段：RRY \t <relayId> \t <ts> \t <sig>
     *   relayId  = 桥的账号 ID（别人据此查它是不是真桥）
     *   ts       = 时间戳（防重放）
     *   sig      = 桥用自己的私钥签 canon，别人用它的公钥验
     */
    public static final String CMD_ANNOUNCE = "RRY";

    /**
     * 转发请求：A 告诉桥「请帮我把下面这条帧转给 B」。
     * 由 A 发给桥，桥收到后拆出 <target> 和 <payload>，把 payload 原样转发给 B。
     *
     * 字段：RTO \t <target> \t <payload...>
     *   target  = 目标账号 ID（桥据此找 B 的连接）
     *   payload = A 发往 B 的原始帧（整条，含命令名），桥不解析、原样搬
     *
     * 注意：payload 里可能含 TAB/换行，桥转发时**不做任何拆分**，而是把
     * 整段 payload 原样写回给 B 的连接。为了安全，payload 在编码时做了
     * 转义（Wire.esc），桥转发前要 unesc 再按原样 send。
     */
    public static final String CMD_TO = "RTO";

    /**
     * 转发请求的二进制形式（v0.72+，能力位 "r"）。
     *
     * 线上：{@code @RTO <target> <n>\n} 紧跟 n 字节原样负载。
     *
     * 为什么要有两种形式：文本形式把整帧 base64 塞进一个字段，6.7 KB 的视频帧
     * 线上就占 8.9 KB——桥白搬 25%，而实时流是每分钟十几 MB。二进制形式里
     * 桥只读行头里的长度，把 n 个字节原封不动搬走，一个字节都不 base64。
     *
     * 桥依然「瞎眼」：它不需要理解 n 个字节里是什么（那是 A→B 的裸帧，
     * 形如 {@code @VFR 12 640x360 5120\n<5120B>}），协议上也没有任何一处
     * 要求它解析。能力位没对齐时退回文本形式，老版本照旧能收到。
     */
    public static final String CMD_TO_BIN = "@RTO";

    /**
     * 转发数据：桥发给 B 的帧，表示「这是 A 通过我转给你的」。
     *
     * 字段：RFR \t <from> \t <payload...>
     *   from    = 源账号 ID（B 据此知道这是谁发的，并验签）
     *   payload = A 发往 B 的原始帧（原样）
     *
     * B 收到 RFR 后，把 payload 当作「A 直接发来的帧」处理（验签、落盘、
     * 回 ACK 也通过桥转发回给 A）。这样 A↔B 之间的端到端语义完全不变，
     * 桥只是透明的管道。
     */
    public static final String CMD_FROM = "RFR";

    /**
     * 转发数据的二进制形式（v0.72+，能力位 "r"）。
     *
     * 线上：{@code @RFR <from> <n>
} 紧跟 n 字节原样负载，与 CMD_TO_BIN 一一对应。
     * 桥把 A 托它搬的那 n 个字节原封不动写进 B 的连接；B 拆出行头后，
     * 就当作「A 直连发来的一帧」处理。端到端语义与文本形式完全一致。
     */
    public static final String CMD_FROM_BIN = "@RFR";

    /**
     * 桥转发不了：桥找不到 B、或桥不愿意转（例如媒体转发未开、额度耗尽）。
     * 桥回给 A，让 A 知道这条路不通，换别的桥或降级。
     *
     * 字段：RNAK \t <target> \t <reason>
     *   reason 简码：NO_PEER（没连上 B）/ NO_MEDIA（媒体转发未开）/ QUOTA（额度满）
     */
    public static final String CMD_NAK = "RNAK";

    /**
     * 好友请求（首次联系）：A 想加 B，但两人从来没有直连成功过——也就没有 B 的公钥。
     *
     * 为什么必须单独一个帧：桥只搬 MSG/ACK，而这两种都要拿对方公钥验签；公钥是在
     * 直连握手时交换的，二维码里没有。于是「互相够不到的两个人」永远差这一步。
     * 这一帧把公钥**内嵌**进来，并用它自己的私钥签名，收方靠
     * `ID == SHA-256(公钥)前20字节` 自证——不需要任何已有信任。
     *
     * 字段：HELLO \t <id> \t <pub> \t <nickB64> \t <gen16> \t <ts> \t <sig>
     *   gen16 = 创世前 16 位，跨网络的请求直接拒（同一个应用才有同一个创世）
     *   sig   = 用自己的私钥签 helloCanon(id, ts)
     */
    public static final String CMD_HELLO = "HELLO";

    /**
     * 好友请求的答复（B → A）。字段与 HELLO 相同，末尾多一个 state：
     *   wait（收到了，等我在手机上点同意）/ ok（已同意）/ no（拒绝了）
     *
     * 答复也要自己签名：A 据此确认「这个 pub 确实属于这个 ID」，
     * 拿到之后 A↔B 的消息才能经桥互验。
     */
    public static final String CMD_HACK = "HACK";

    public static final String ST_WAIT = "wait";
    public static final String ST_OK = "ok";
    public static final String ST_NO = "no";

    // ================================================================ 纯函数

    /** 好友请求的签名原文（HELLO 与 HACK 共用，state 不进签名——它随时会变） */
    public static String helloCanon(String id, long ts) {
        return "HELLO\t" + Wire.esc(id) + "\t" + ts;
    }

    /** 构造好友请求帧 */
    public static String helloPayload(String id, String pub, String nickB64, String gen16,
                                      long ts, String sig) {
        return CMD_HELLO + "\t" + Wire.esc(id) + "\t" + Wire.esc(pub) + "\t"
                + nz(nickB64) + "\t" + nz(gen16) + "\t" + ts + "\t" + Wire.esc(sig);
    }

    /** 构造好友请求的答复帧 */
    public static String hackPayload(String id, String pub, String nickB64, String gen16,
                                     String state, long ts, String sig) {
        return CMD_HACK + "\t" + Wire.esc(id) + "\t" + Wire.esc(pub) + "\t"
                + nz(nickB64) + "\t" + nz(gen16) + "\t" + nz(state) + "\t" + ts
                + "\t" + Wire.esc(sig);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** 解析出的一条好友请求 / 答复 */
    public static class Hello {
        public boolean ack;
        public String id = "";
        public String pub = "";
        public String nickB64 = "";
        public String gen16 = "";
        public String state = "";
        public String sig = "";
        public long ts;

        public String nick() {
            try {
                return new String(Base64.decode(nickB64), "UTF-8");
            } catch (Exception e) {
                return "";
            }
        }
    }

    /** 解析 HELLO / HACK 的 payload（不含命令那一列之外的部分要传 prest） */
    public static Hello parseHello(String payload) {
        if (payload == null) return null;
        int tab = payload.indexOf('\t');
        String cmd = tab < 0 ? payload : payload.substring(0, tab);
        String rest = tab < 0 ? "" : payload.substring(tab + 1);
        boolean ack;
        if (CMD_HELLO.equals(cmd)) ack = false;
        else if (CMD_HACK.equals(cmd)) ack = true;
        else return null;
        String[] p = rest.split("\t", -1);
        if (p.length < 6) return null;
        Hello h = new Hello();
        h.ack = ack;
        h.id = Wire.unesc(p[0]);
        h.pub = Wire.unesc(p[1]);
        h.nickB64 = p[2];
        h.gen16 = p[3];
        if (ack) {
            h.state = p[4];
            h.ts = parseLong(p[5], 0);
            h.sig = Wire.unesc(p.length > 6 ? p[6] : "");
        } else {
            h.ts = parseLong(p[4], 0);
            h.sig = Wire.unesc(p[5]);
        }
        return h;
    }

    /** 桥宣告帧的规范串（签名原文），字段顺序不许改 */
    public static String announceCanon(String relayId, long ts) {
        return "RRY\t" + Wire.esc(relayId) + "\t" + ts;
    }

    /** 构造桥宣告帧。sig 由调用方用桥的私钥签 announceCanon 得到 */
    public static String announceFrame(String relayId, long ts, String sig) {
        return CMD_ANNOUNCE + "\t" + Wire.esc(relayId) + "\t" + ts + "\t" + Wire.esc(sig);
    }

    /** 构造转发请求帧（A → 桥）。payload 是 A 发往 B 的原始帧，这里整体转义 */
    public static String toFrame(String target, String payload) {
        return CMD_TO + "\t" + Wire.esc(target) + "\t" + Wire.esc(payload);
    }

    /** 构造转发数据帧（桥 → B）。from 是源账号 ID，payload 原样 */
    public static String fromFrame(String from, String payload) {
        return fromFrame(from, payload, "");
    }

    /**
     * 带源公钥的转发数据帧（v0.98）。
     *
     * 为什么必须带：接收方要按「真正发送者的公钥」验签，而它手里那把公钥可能
     * 压根不存在——扫码加好友只落了 ID，公钥要等第一次直连握手才补上；真机
     * 在移动网、模拟器在 NAT 后面，两边永远直连不上，于是那一栏一直是空的。
     * 结果是：消息收得到（发送方有接收方公钥），ACK 却回不去（接收方的
     * `fr.pub 为空 → return` 把 ACK 静默丢了），发送方永远停在「发送中」。
     *
     * 桥在转发时把发送方握手用的公钥一起带上（桥本来就验过 idFromPub(pub)==from），
     * 接收方用同一句自证就能放心把它写进好友表，不需要额外往返。
     *
     * 老版本读到第 4 段会忽略（它只看前两段），所以这个字段是纯增量，不带也行。
     */
    public static String fromFrame(String from, String payload, String fromPub) {
        String base = CMD_FROM + "\t" + Wire.esc(from) + "\t" + Wire.esc(payload);
        if (fromPub == null || fromPub.isEmpty()) return base;
        return base + "\t" + Wire.esc(fromPub);
    }

    /** 构造转发失败帧（桥 → A） */
    public static String nakFrame(String target, String reason) {
        return CMD_NAK + "\t" + Wire.esc(target) + "\t" + Wire.esc(reason);
    }

    /**
     * 解析一条桥转发相关的帧，返回一个 Relay.Frame 描述对象。
     * 不认识的命令返回 null（调用方忽略）。
     */
    public static Frame parse(String line) {
        if (line == null) return null;
        int tab = line.indexOf('\t');
        String cmd = tab < 0 ? line : line.substring(0, tab);
        String rest = tab < 0 ? "" : line.substring(tab + 1);
        if (!CMD_ANNOUNCE.equals(cmd) && !CMD_TO.equals(cmd)
                && !CMD_FROM.equals(cmd) && !CMD_NAK.equals(cmd)) return null;
        Frame f = new Frame();
        f.cmd = cmd;
        f.raw = line;
        // 用「保留尾部空字段」的方式拆，转义字段内部不会再有裸 TAB
        String[] parts = rest.split("\t", -1);
        if (CMD_ANNOUNCE.equals(cmd)) {
            if (parts.length < 3) return null;
            f.relayId = Wire.unesc(parts[0]);
            f.ts = parseLong(parts[1], 0);
            f.sig = Wire.unesc(parts[2]);
        } else if (CMD_TO.equals(cmd)) {
            if (parts.length < 2) return null;
            f.target = Wire.unesc(parts[0]);
            f.payload = Wire.unesc(parts[1]);
        } else if (CMD_FROM.equals(cmd)) {
            if (parts.length < 2) return null;
            f.from = Wire.unesc(parts[0]);
            f.payload = Wire.unesc(parts[1]);
            // 第 3 段（v0.98 起）：源账号公钥。老桥不带 → 空串，接收方按「没拿到」处理
            if (parts.length >= 3) f.fromPub = Wire.unesc(parts[2]);
        } else if (CMD_NAK.equals(cmd)) {
            if (parts.length < 2) return null;
            f.target = Wire.unesc(parts[0]);
            f.reason = Wire.unesc(parts[1]);
        }
        return f;
    }

    /** 一条桥转发帧的描述对象 */
    public static class Frame {
        public String cmd = "";
        public String raw = "";
        public String relayId = "";   // RRY
        public long ts;               // RRY
        public String sig = "";       // RRY
        public String target = "";    // RTO / RNAK
        public String from = "";      // RFR
        public String fromPub = "";   // RFR（v0.98 起）：源账号公钥，用于接收方补全好友表
        public String payload = "";   // RTO / RFR
        public String reason = "";    // RNAK
    }

    private static long parseLong(String s, long dflt) {
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return dflt;
        }
    }

    // ================================================================ 自动选路

    /**
     * 从「候选桥」里自动选一个（§17.14.3 转发路径自动选，不可人为指定）。
     *
     * 选路依据：入站可达（REACHABLE）+ 负载（当前转发中的连接越少越好）+ 随机抖动。
     * 负载和随机让攻击者无法预判「这次会选到哪台桥」，从而无法指定自己的桥刷分。
     *
     * @param candidates 候选桥列表（已按某种顺序排过）
     * @return 选中的桥，空列表返回 null
     */
    public static String pickBridge(List<Bridge> candidates) {
        if (candidates == null || candidates.isEmpty()) return null;
        // 先按「入站可达优先 + 负载低优先」排，再在最好的几个里随机挑一个，
        // 避免所有人都死磕同一台桥把它压垮。
        List<Bridge> sorted = new ArrayList<Bridge>(candidates);
        java.util.Collections.sort(sorted, new java.util.Comparator<Bridge>() {
            public int compare(Bridge a, Bridge b) {
                if (a.reachable != b.reachable) return a.reachable ? -1 : 1;
                return a.load - b.load;
            }
        });
        // 从最好的前 3 台里随机挑一台
        int top = Math.min(3, sorted.size());
        int idx = (int) (Math.random() * top);
        return sorted.get(idx).id;
    }

    /** 候选桥的描述：账号 ID + 是否入站可达 + 当前负载（转发中的连接数） */
    public static class Bridge {
        public String id = "";
        public boolean reachable;
        public int load;
    }
}
