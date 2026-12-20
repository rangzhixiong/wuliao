import com.anzuo.app.*;

import java.util.Calendar;

/**
 * 通话记录正文的单测（v1.00）。
 *
 * 现场：连续打好几通电话，聊天框里看着像"只记了第一次的开始时间"。
 * 两层原因，这一组断言盯的是第二层：
 *   ① 聊天框的时间分隔条只在「距上一条超过 5 分钟」或「跨天」时才插一条，
 *      连续通话会共用第一个分隔条 —— 这是界面规则，不该动；
 *   ② 记录正文里压根没有开始时间，只有「视频通话 · 时长 00:05」。
 *
 * 所以正文必须自带 HH:mm，并且**每一条都用这一通自己的开始时刻**。
 */
public class CallLogTest {

    static int pass = 0, fail = 0;

    static void check(String name, boolean ok, String detail) {
        if (ok) {
            pass++;
            System.out.println("  ✓ " + name);
        } else {
            fail++;
            System.out.println("  ✗ " + name + "   → " + detail);
        }
    }

    static void eq(String name, String want, String got) {
        check(name, want.equals(got), "期望「" + want + "」实际「" + got + "」");
    }

    /** 造一个本地时间戳，避免依赖运行机器的时区 */
    static long at(int h, int m) {
        Calendar c = Calendar.getInstance();
        c.set(2026, Calendar.NOVEMBER, 29, h, m, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    public static void main(String[] args) {
        System.out.println("== 1. 正文格式 ==");
        eq("视频通话", "视频通话 · 14:32 开始 · 时长 00:42",
                CallLog.body(true, at(14, 32), 42_000));
        eq("语音通话", "语音通话 · 09:05 开始 · 时长 01:30",
                CallLog.body(false, at(9, 5), 90_000));

        System.out.println("== 2. 连续通话：每条必须带自己的开始时间 ==");
        // 这是本轮 bug 的正面回归：三通电话，间隔都在 5 分钟内
        // （聊天框只会插一个分隔条），正文必须三行三个不同的时刻。
        String c1 = CallLog.body(true, at(14, 32), 42_000);
        String c2 = CallLog.body(true, at(14, 35), 8_000);
        String c3 = CallLog.body(false, at(14, 38), 3_000);
        check("第一通带 14:32", c1.contains("14:32"), c1);
        check("第二通带 14:35（不是第一通的 14:32）", c2.contains("14:35"), c2);
        check("第三通带 14:38（且是语音）", c3.contains("14:38") && c3.contains("语音通话"), c3);
        check("三条正文互不相同", !c1.equals(c2) && !c2.equals(c3) && !c1.equals(c3),
                c1 + " / " + c2 + " / " + c3);

        System.out.println("== 3. 时长的边界 ==");
        eq("刚接通就挂断", "00:00", CallLog.mmss(0));
        eq("不足一秒按 0 算", "00:00", CallLog.mmss(999));
        eq("59 秒", "00:59", CallLog.mmss(59_000));
        eq("61 秒", "01:01", CallLog.mmss(61_000));
        eq("59 分 59 秒", "59:59", CallLog.mmss(3_599_000));
        eq("整 1 小时折成 h:mm:ss", "1:00:00", CallLog.mmss(3_600_000));
        eq("1 小时 2 分 3 秒", "1:02:03", CallLog.mmss(3_723_000));
        eq("负数当场归零（时钟回拨时可能出现）", "00:00", CallLog.mmss(-5_000));

        System.out.println("== 4. 开始时刻缺失时的兜底 ==");
        // began <= 0 说明调用方没拿到（旧调用点/异常路径）：按「现在 - 时长」倒推，
        // 绝不能让正文里出现 1970 年或一个负数时间。这里断言格式与"时刻在今天"。
        String fallback = CallLog.body(false, 0, 60_000);
        check("兜底仍是「类型 · HH:mm 开始 · 时长」的格式",
                fallback.matches("语音通话 · \\d{2}:\\d{2} 开始 · 时长 01:00"), fallback);
        String nowHm = CallLog.hhmm(System.currentTimeMillis());
        String prevHm = CallLog.hhmm(System.currentTimeMillis() - 60_000);
        check("兜底时刻就是「刚刚」（允许跨分钟）",
                fallback.contains(" " + nowHm + " ") || fallback.contains(" " + prevHm + " "),
                fallback + "  now=" + nowHm + " prev=" + prevHm);

        System.out.println("== 5. 跨天：正文只管时刻，日期交给分隔条 ==");
        // 23:59 开始、0 点后挂断：正文写开始时刻 23:59，时长照实算
        String midnight = CallLog.body(true, at(23, 59), 120_000);
        check("跨天记录写的是开始时刻", midnight.contains("23:59"), midnight);
        check("跨天时长仍是 02:00", midnight.endsWith("时长 02:00"), midnight);

        System.out.println("== 6. 旧记录在显示时补开始时刻（不动历史文件） ==");
        // v1.00 之前写进会话文件的正文只有「视频通话 · 时长 00:42」。
        // ts 是挂断时刻、mdur 是长度，相减就是开始时刻。
        long endAt = at(14, 32) + 90_000;                       // 14:32 开始，聊了 90 秒
        eq("旧格式补出开始时刻", "语音通话 · 14:32 开始 · 时长 01:30",
                CallLog.upgrade("语音通话 · 时长 01:30", endAt, 90_000));
        eq("已经是新格式就原样返回", "视频通话 · 14:32 开始 · 时长 00:42",
                CallLog.upgrade("视频通话 · 14:32 开始 · 时长 00:42", endAt, 42_000));
        eq("不是通话记录就别碰", "你已添加对方为好友",
                CallLog.upgrade("你已添加对方为好友", endAt, 0));
        eq("时长未知时不敢瞎猜", "视频通话 · 时长 00:00",
                CallLog.upgrade("视频通话 · 时长 00:00", endAt, 0));
        eq("认不出来的格式保持原样", "视频通话 很久",
                CallLog.upgrade("视频通话 很久", endAt, 30_000));

        System.out.println("== 7. 没接通的也要留一行 ==");
        // 用户点了视频、对方没接——界面上必须留痕，否则一分钟后就分不清
        // "我到底拨过没有、对方是不是没接"。
        eq("我呼出没接通", "视频通话 · 21:47 未接通",
                CallLog.body(true, at(21, 47), 0, CallLog.MISS_OUT));
        eq("别人呼进来没接", "语音通话 · 21:48 未接来电",
                CallLog.body(false, at(21, 48), 0, CallLog.MISS_IN));
        eq("我拒接", "视频通话 · 21:49 已拒绝",
                CallLog.body(true, at(21, 49), 0, CallLog.REJECTED));
        eq("我取消了自己的呼叫", "语音通话 · 21:50 已取消",
                CallLog.body(false, at(21, 50), 0, CallLog.CANCELED));
        check("未接通的记录里不出现「时长」",
                !CallLog.body(true, at(21, 47), 0, CallLog.MISS_OUT).contains("时长"),
                CallLog.body(true, at(21, 47), 0, CallLog.MISS_OUT));
        check("未接通/接通的正文能区分开",
                !CallLog.body(true, at(21, 47), 0, CallLog.MISS_OUT)
                        .equals(CallLog.body(true, at(21, 47), 5_000, CallLog.OK)), "");

        System.out.println(pass + " 项通过，" + fail + " 项失败");
        if (fail > 0) System.exit(1);
    }
}
