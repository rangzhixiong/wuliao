package pcnode;

import java.util.Calendar;

/**
 * 通话记录的正文格式。
 *
 * <p>与安卓 {@code com.anzuo.app.CallLog} 逐字一致——两端的聊天框长得一样，
 * 同一次通话在手机和网页上不该有两种写法。两边各留一份而不是共享，是因为
 * 安卓与 PC 是两个独立构建；格式一旦改，两边必须同日改（单测都对同一组
 * 样例断言，改错一边立刻红）。
 *
 * <p>正文带开始时刻，是因为聊天框的时间分隔条只在「距上一条超过 5 分钟」
 * 或「跨天」时才插：连续几通电话会共用第一个分隔条的时间，看起来像
 * 「只记了第一次的开始时间」。
 *
 * <p><b>没接通的也记</b>：用户点了一次视频，界面上什么都不留，一分钟后就
 * 分不清"我到底拨过没有、对方是不是没接"。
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

    public static String body(boolean video, long began, long durMs) {
        return body(video, began, durMs, OK);
    }

    /**
     * 通了：`视频通话 · 21:44 开始 · 时长 00:12`<br>
     * 没通：`视频通话 · 21:47 未接通` / `· 未接来电` / `· 已拒绝` / `· 已取消`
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

    /** 只取 HH:mm；跨天由聊天框的分隔条说日期 */
    public static String hhmm(long t) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(t);
        return String.format("%02d:%02d", c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE));
    }

    /** mm:ss（不足 1 小时）/ h:mm:ss（1 小时以上） */
    public static String mmss(long durMs) {
        long d = Math.max(0, durMs) / 1000;
        if (d >= 3600) return String.format("%d:%02d:%02d", d / 3600, (d % 3600) / 60, d % 60);
        return String.format("%02d:%02d", d / 60, d % 60);
    }
}
