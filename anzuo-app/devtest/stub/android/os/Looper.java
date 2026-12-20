package android.os;

/**
 * 桌面单测用的最小 Looper 桩。
 *
 * 被测代码用它判断「当前是否主线程」：
 *
 *     if (Looper.myLooper() == Looper.getMainLooper()) { 走写队列 } else { 直接写 }
 *
 * 桌面 JVM 里没有主线程这个概念，也不该往 Handler 里投递——所以这里让
 * `myLooper()` 返回 null、`getMainLooper()` 返回一个非 null 的实例，
 * 两者恒不相等，被测代码就走「直接写 socket」那条分支，正是单测想要的行为。
 *
 * 反面写法（让两个方法都返回 null）也是「不相等」，但会在任何
 * `if (getMainLooper() != null)` 的代码里走进错误分支，所以不这么做。
 */
public final class Looper {

    private static final Looper MAIN = new Looper();

    private Looper() { }

    /** 桌面单测里永远「不是主线程」。 */
    public static Looper myLooper() { return null; }

    /** 恒返回同一个实例，供与 myLooper() 比较。 */
    public static Looper getMainLooper() { return MAIN; }

    public static void prepare() { }

    public static void loop() { }

    public void quit() { }
}
