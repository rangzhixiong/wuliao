package com.anzuo.app;

import java.util.Calendar;

/**
 * 通话记录的正文格式：<b>类型 · HH:mm 开始 · 时长 mm:ss</b>。
 *
 * <p>为什么单独一个类：这段字符串必须在桌面单测里能直接断言。{@code Call} 依赖
 * MediaCodec / Context / 相机，跑不进 JVM；把格式写在 Call 里，就意味着它只能
 * 靠"上机看一眼"来验证——而这一轮的问题恰恰是"连续几通电话只记了第一次的
 * 开始时间"，属于肉眼未必能当场发现的那类错误。
 *
 * <p><b>开始时间必须写进正文。</b>聊天框里的时间分隔条只在「距上一条消息超过
 * 5 分钟」或「跨天」时才插一条；连续几通电话的间隔常常只有几秒到几分钟，于是
 * 整屏只有第一个分隔条带时间，看起来就像"连着打好几次，却只记了第一次"。
 * 每条记录自己带 HH:mm 才没有这个歧义。
 *
 * <p>PC 端 {@code pcnode.CallLog} 与本类逐字一致：两端的聊天框长得一样，
 * 同一次通话不该有两种写法。
 */
public final class CallLog {

    public static final String T_VIDEO = "视频通话";
    public static final String T_VOICE = "语音通话";

    /** 通了 */
    public static final int OK = 0;
    /** 我呼出去，对方没接/接不上/被拒绝 */
    public static final int MISS_OUT = 1;
    /** 别人呼进来，我没接（响铃超时、对方挂断、连接断了） */
    public static final int MISS_IN = 2;
    /** 别人呼进来，我点了拒绝 */
    public static final int REJECTED = 3;
    /** 我呼出去，自己又取消了 */
    public static final int CANCELED = 4;

    private CallLog() {
    }

    /**
     * @param video  true = 视频通话，false = 语音通话
     * @param began  开始时刻（毫秒时间戳）；&le;0 时按「现在 - 时长」倒推
     * @param durMs  通话时长（毫秒），只在 {@link #OK} 时有意义
     */
    public static String body(boolean video, long began, long durMs) {
        return body(video, began, durMs, OK);
    }

    /**
     * 一条通话记录的正文。
     *
     * <p>通了：`视频通话 · 21:44 开始 · 时长 00:12`<br>
     * 没通：`视频通话 · 21:47 未接通` / `· 未接来电` / `· 已拒绝` / `· 已取消`
     *
     * <p>**没接通的也要记**。用户点了一次视频，屏幕上什么都没有发生，一分钟后就
     * 分不清"我到底拨过没有、对方是不是没接"——这比多一行灰字更让人困惑。
     */
    public static String body(boolean video, long began, long durMs, int outcome) {
        long b = began > 0 ? began : System.currentTimeMillis() - Math.max(0, durMs);
        String head = (video ? T_VIDEO : T_VOICE) + " · " + hhmm(b);
        if (outcome == OK) return head + " 开始 · 时长 " + mmss(durMs);
        String tail;
        if (outcome == MISS_OUT) tail = "未接通";
        else if (outcome == MISS_IN) tail = "未接来电";
        else if (outcome == REJECTED) tail = "已拒绝";
        else tail = "已取消";
        return head + " " + tail;      // 「21:47 未接通」与「21:44 开始」对齐
    }

    /** 这条正文是不是一次"没接通"的记录（界面/统计用） */
    public static boolean isMissed(int outcome) {
        return outcome != OK;
    }

    /** 只取 HH:mm；跨天由聊天框的分隔条说日期，正文不重复 */
    public static String hhmm(long t) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(t);
        return String.format("%02d:%02d", c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE));
    }

    /**
     * 把 v1.00 之前的旧通话记录正文补上开始时刻。
     *
     * <p>旧格式只有「视频通话 · 时长 00:42」。**不重写历史文件**——那是不可逆的
     * 写操作，旧记录的价值恰恰在于别动它——而是在显示时补：`ts` 是挂断那一刻，
     * `mdur` 是这一通的长度，相减就是开始时刻，误差最多几十毫秒，落到分钟上
     * 几乎不会错。已经是新格式、或者认不出来的文本，一律原样返回。
     */
    public static String upgrade(String body, long ts, long durMs) {
        String s = body == null ? "" : body;
        if (s.isEmpty() || s.contains(" 开始")) return s;      // 新记录
        if (!s.contains("通话") || durMs <= 0) return s;        // 不是通话记录
        int at = s.indexOf(" · 时长 ");
        if (at <= 0) return s;                                  // 认不出来的格式，别乱改
        return s.substring(0, at) + " · " + hhmm(Math.max(0, ts - durMs))
                + " 开始" + s.substring(at);
    }

    /** mm:ss（不足 1 小时）/ h:mm:ss（1 小时以上）。通话真的可能打过一个小时。 */
    public static String mmss(long durMs) {
        long d = Math.max(0, durMs) / 1000;
        if (d >= 3600) {
            return String.format("%d:%02d:%02d", d / 3600, (d % 3600) / 60, d % 60);
        }
        return String.format("%02d:%02d", d / 60, d % 60);
    }
}
