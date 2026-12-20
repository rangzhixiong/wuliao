package com.anzuo.app;

/**
 * 流量显示（纯逻辑，桌面上可单测）。
 *
 * 口径：只算**他发给你的**这一个方向——从 socket 上真正读到的那部分字节。
 * 为什么只算单向：这是一个没有服务器的直连应用，你自己发出去的那些
 * 记在对方那张表的同一行里，两边各看各的「别人花了我多少」，
 * 加起来正好是这段关系的总流量，而且不会有「我发的一遍算两次」的问题。
 *
 * 单位按 1024 进制，和 Android 系统「已用流量」的口径一致；
 * 不显示 B/kB 之外的精度——这个数字的用途是「发现异常」，不是记账。
 */
public final class Traffic {

    private Traffic() {
    }

    /** 12 B / 1.2 KB / 12.8 MB / 1.2 GB */
    public static String fmt(long b) {
        if (b <= 0) return "0 B";
        if (b < 1024) return b + " B";
        double kb = b / 1024.0;
        if (kb < 1024) return dec(kb) + " KB";
        double mb = kb / 1024.0;
        if (mb < 1024) return dec(mb) + " MB";
        return dec(mb / 1024.0) + " GB";
    }

    /** 表里那一行：方向必须写在数字旁边，否则「12 MB」看不出是谁花的 */
    public static String line(long b) {
        return "收 " + fmt(b);
    }

    /** 展开写清楚（详情/提示用） */
    public static String detail(long b) {
        if (b <= 0) return "他还没发过数据";
        return "他发来 " + fmt(b);
    }

    /**
     * 一位小数，整数不写 .0。
     *
     * 不按位数截断：这个数字的用途是「看出量级对不对」，
     * 123.4 KB 和 123 KB 的差别不重要，但两条规则换来换去会让同一列数字
     * 时而一位小数时而整数，看着像出了 bug。
     */
    private static String dec(double v) {
        String s = String.format(java.util.Locale.US, "%.1f", v);
        if (s.endsWith(".0")) s = s.substring(0, s.length() - 2);
        return s;
    }

    /** 这个量级值不值得提醒——给「流量异常」留的钩子，界面上暂时只用来配色 */
    public static boolean heavy(long b) {
        return b >= 50L * 1024 * 1024;
    }
}
