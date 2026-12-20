package com.anzuo.app;

/**
 * 送达确认与在线检测的判定逻辑（D55 / D56 / D57）。
 *
 * 全部是纯函数，不碰 Android、不碰文件、不碰网络——桌面上可以直接跑单测。
 * 把这些阈值集中在一处，是因为它们出现在三个地方（UI 显示、pump 扫描、测试），
 * 散开写必然对不上。
 */
public class Delivery {

    /** 「已发出」最多保持这么久，收不到 ACK 就回落成「已暂存」（D55） */
    public static final long ACK_TIMEOUT = 10_000L;

    /** 已建立的连接超过这么久没有入站字节，发一个 PING（D56）。
     *
     * 为什么从 4 分钟压到 30 秒、再压到 20 秒：IPv6 没有 NAT，但光猫/运营商的
     * 防火墙 conntrack 表项照样会过期；而**移动数据（4G/5G）的 CGNAT 表项更短**，
     * 普遍是 30 秒上下，信号弱的基站甚至 20 秒就回收。心跳必须明显快于它，
     * 否则「手机锁屏五分钟，云上那台桥已经把我当成死人了」——这正是移动网
     * 下「桥端总是掉线」的直接来源。WiFi 下多几个心跳包的成本可以忽略。 */
    public static final long KEEPALIVE_PING = 20_000L;       // 20 秒

    /** 超过这么久没有入站字节，判定连接已死并关闭（D56）。
     *
     * 从 180 秒压到 75 秒：半开连接上发出去的消息**不会报错，只会默默丢**。
     * 等三分钟才重连，用户看到的就是「消息发出去半天，对面才收到」。
     * 75 秒 = 3 个心跳周期，弱网抖动下不会误杀，又比原来快一倍以上。 */
    public static final long KEEPALIVE_DEAD = 75_000L;       // 75 秒

    /** 发出 PING 后等这么久还没有任何入站字节，就认定这条链路已经死了（D56）。
     *
     * 这一条专治移动网络的「假在线」：换基站 / CGNAT 重绑定之后，旧 socket
     * 的包对端已经收不到了，但本端 {@code write} 不报错——数据躺在内核发送
     * 队列里反复重传，要等十几次重试（分钟级）才失败。应用层自己等 15 秒，
     * 比内核快一个数量级，重连完用户几乎无感。
     *
     * 15 秒是宽松值：移动网 RTT 通常 30～150 毫秒，最差一两秒，15 秒足够
     * 排除「只是慢」，又远小于 75 秒的判死线。 */
    public static final long PING_WAIT = 15_000L;            // 15 秒

    /** ONLINE 帧的时间戳离现在超过这么久就当作重放丢弃（D57） */
    public static final long ONLINE_FRESH = 300_000L;        // 5 分钟

    /** 单次上线最多通告给多少个好友（D57：全量广播是 O(N) 次连接） */
    public static final int ANNOUNCE_MAX = 10;

    /**
     * 一条「我发的」消息当前该显示什么状态。
     *
     * 只接受可观测的事实，不做乐观推断：
     *   acked   —— 收到过对方的 ACK，这是唯一的确证
     *   sent    —— 曾经成功写进 socket（弱信号，只能证明本机内核收下了字节）
     *   connected —— 此刻还连着对方
     */
    public static int stateOf(boolean acked, boolean sent, long sentAt,
                              boolean connected, long now) {
        if (acked) return Chat.Msg.ST_DELIVERED;
        if (sent && connected && now - sentAt <= ACK_TIMEOUT) return Chat.Msg.ST_SENT;
        if (sent || !connected) return Chat.Msg.ST_STORED;
        return Chat.Msg.ST_DRAFT;
    }

    /** 连接空闲太久，该探活了 */
    public static boolean needPing(long lastIn, long now) {
        long idle = now - lastIn;
        return idle >= KEEPALIVE_PING && idle < KEEPALIVE_DEAD;
    }

    /** 该发 PING 了吗：空闲够久，且当前没有在等上一次的 PONG。
     *
     * 为什么要带 {@code pingAt}：原来的 {@link #needPing} 只看 {@code lastIn}，
     * 发完 PING 之后 {@code lastIn} 不会变，于是下一轮扫描又一条件成立，
     * 变成了**每轮都发一个 PING**（8 秒一轮）。移动网下这是白白耗流量和电，
     * 也让「等 PONG 超时」这条规则无法成立。
     */
    public static boolean probeDue(long lastIn, long pingAt, long now) {
        if (pingAt > 0) return false;            // 已经问过了，等它回
        long idle = now - lastIn;
        return idle >= KEEPALIVE_PING && idle < KEEPALIVE_DEAD;
    }

    /** 等 PONG 等超时了：发出之后一个字节都没回来，这条链路已经不可用。
     *
     * 收到任何入站字节都会把 {@code pingAt} 清零，所以这里成立就等于
     * 「这 15 秒里对端什么都没发过来」——比 {@code KEEPALIVE_DEAD} 快得多。
     */
    public static boolean probeTimeout(long pingAt, long now) {
        return pingAt > 0 && now - pingAt >= PING_WAIT;
    }

    /** 连接空闲到判死。半开连接靠这一条才能被发现 */
    public static boolean isDead(long lastIn, long now) {
        return now - lastIn >= KEEPALIVE_DEAD;
    }

    /**
     * ONLINE 的签名串。字段顺序不许改——两端算不出来同一个串就验不过。
     *
     * 里面刻意没有「在线时长」「会话数」：那属于作息，不属于可达性（20.13.6）。
     */
    public static String onlineCanon(String id, long ts, String addr) {
        return "O\t" + Wire.esc(id) + "\t" + ts + "\t" + Wire.esc(addr);
    }

    /** 时间戳偏离太大就丢弃，防止把一年前的帧拿来重放 */
    public static boolean fresh(long ts, long now) {
        long d = now - ts;
        return d <= ONLINE_FRESH && d >= -ONLINE_FRESH;
    }
}
