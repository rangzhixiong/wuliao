package android.util;

/**
 * 桌面单测用的最小 Log 桩。
 *
 * 为什么需要它：单测直接拿 build-tools 里的 `android.jar` 当 classpath，
 * 而那个 jar 里的每个方法体都是 `throw new RuntimeException("Stub!")`。
 * 被测代码里只要出现一句 `android.util.Log.i(...)`，整套单测就崩在那，
 * 与业务逻辑对不对完全无关——2026-11-29 就是这样：`MsgStore.collapse`
 * 加了三行日志，`ChatTest` 立刻挂在第 4 节，而「346 项全绿」的结论
 * 从那天起就已经不成立了。
 *
 * 这个桩把日志打到标准输出，既能跑通，又能在失败时看到被测代码自己说了什么。
 * 只实现常用的几个签名，缺哪个补哪个——**不要**改成吞掉异常的空实现，
 * 那会把「日志里写过什么」这条排查线索一起丢掉。
 */
public final class Log {

    private Log() { }

    public static int v(String tag, String msg) { return print("V", tag, msg, null); }
    public static int d(String tag, String msg) { return print("D", tag, msg, null); }
    public static int i(String tag, String msg) { return print("I", tag, msg, null); }
    public static int w(String tag, String msg) { return print("W", tag, msg, null); }
    public static int e(String tag, String msg) { return print("E", tag, msg, null); }

    public static int v(String tag, String msg, Throwable tr) { return print("V", tag, msg, tr); }
    public static int d(String tag, String msg, Throwable tr) { return print("D", tag, msg, tr); }
    public static int i(String tag, String msg, Throwable tr) { return print("I", tag, msg, tr); }
    public static int w(String tag, String msg, Throwable tr) { return print("W", tag, msg, tr); }
    public static int e(String tag, String msg, Throwable tr) { return print("E", tag, msg, tr); }

    public static int w(String tag, Throwable tr) { return print("W", tag, "", tr); }

    public static int wtf(String tag, String msg) { return print("F", tag, msg, null); }
    public static int wtf(String tag, String msg, Throwable tr) { return print("F", tag, msg, tr); }

    /** 桌面端不做级别过滤，一律放行。 */
    public static boolean isLoggable(String tag, int level) { return true; }

    public static String getStackTraceString(Throwable tr) {
        if (tr == null) return "";
        java.io.StringWriter sw = new java.io.StringWriter();
        tr.printStackTrace(new java.io.PrintWriter(sw));
        return sw.toString();
    }

    public static int println(int priority, String tag, String msg) {
        return print(String.valueOf(priority), tag, msg, null);
    }

    private static int print(String level, String tag, String msg, Throwable tr) {
        System.out.println("[" + level + "/" + tag + "] " + msg);
        if (tr != null) System.out.println(getStackTraceString(tr));
        return 0;
    }
}
