package com.anzuo.app;

import java.util.ArrayList;
import java.util.List;

/**
 * 拨号候选地址的排序（纯函数，桌面可单测）。
 *
 * 为什么单独抽出来：排序规则全是「先试哪个、后试哪个」的纯判断，放进 Comm 里
 * 就没法进桌面单测（Comm 依赖 Context/Log）。而排错一次顺序的代价是用户多等
 * 十几秒——这种地方必须能被断言住。
 *
 * 排序规则（v1.04 起）：
 *   上次连上的地址 → 同网段 v4 → 【全局 v6】→ 公网 v4 → 其它私网 v4 → 残废 v6 → 兜底
 *
 * 为什么 v6 提到公网 v4 前面：移动网里的手机根本没有公网 v4——它拿到的是
 * 运营商 NAT 后面的 10.x，对方从任何地方都拨不进来。所以「公网 v4」这一类对
 * 蜂窝用户来说多半是别人的地址或早就失效的旧映射，试它纯属白等 3.5 秒。
 * 而 v6 无 NAT、全球可路由，是唯一可能真通的跨网路径。
 *
 * 但 v6 也有「有地址没路由」的网络（换基站后路由没跟上、光猫下发失败）。
 * 所以带自愈：v6 最近一次尝试失败过、且之后没成功过，就在 10 分钟内退回旧顺序。
 * 成功一次立刻恢复优先，不需要用户干预。
 */
public class Dial {

    /** v6 失败后压制多久（毫秒）。失败一次不等于永远失败，10 分钟后重试。 */
    public static final long V6_MUTE_MS = 10 * 60 * 1000L;

    /**
     * 这一轮要不要把全局 v6 排在公网 v4 前面。
     *
     * @param iHaveV6  本机有没有全局 v6
     * @param v6OkAt   最近一次 v6 拨号成功的时刻（0=没成功过）
     * @param v6FailAt 最近一次 v6 拨号失败的时刻（0=没失败过）
     */
    public static boolean preferV6(boolean iHaveV6, long v6OkAt, long v6FailAt, long now) {
        if (!iHaveV6) return false;
        // 失败比成功更近，且还在压制期内 → 说明本机 v6 这条路此刻不通
        if (v6FailAt > v6OkAt && now - v6FailAt < V6_MUTE_MS) return false;
        return true;
    }

    /**
     * 把好友的地址列表按优先级排好，保证一条都不丢。
     *
     * @param addrs    好友表里的地址（addrs[0] 是「上一次连上的」）
     * @param myV4     本机 v4（用来判断同网段）
     * @param iHaveV6  本机有没有全局 v6
     * @param preferV6 这一轮是否 v6 优先（见 {@link #preferV6}）
     */
    public static List<String> order(List<String> addrs, String myV4, boolean iHaveV6, boolean preferV6) {
        List<String> out = new ArrayList<String>();
        if (addrs == null || addrs.isEmpty()) return out;
        String myNet = netOf(myV4);

        List<String> lastGood = new ArrayList<String>();
        List<String> sameV4 = new ArrayList<String>();
        List<String> pubV4 = new ArrayList<String>();
        List<String> v6 = new ArrayList<String>();
        List<String> badV6 = new ArrayList<String>();
        List<String> otherV4 = new ArrayList<String>();

        for (int i = 0; i < addrs.size(); i++) {
            String a = addrs.get(i);
            if (a == null || a.isEmpty()) continue;
            String host = hostOf(a);
            if (host.isEmpty()) continue;
            boolean isV6 = host.indexOf(':') >= 0;

            // addrs[0] 是「上一次真正连上的地址」，按理该排最前省一次试错。
            // 但只有它自己是个有意义的跨网地址（公网 v4，或本机有 v6 时的 v6）才值得；
            // 同一个 WiFi 下的内网地址本来就在 sameV4 里，单独提前没有收益。
            if (i == 0) {
                boolean useful = (!isV6 && isPublicV4(host)) || (isV6 && iHaveV6 && Net.isGlobalV6(host));
                if (useful) {
                    lastGood.add(a);
                    continue;
                }
            }

            if (isV6) {
                // fe80:: / fc00:: 这种永远拨不通的，放到最后，别占 v6 的名额
                if (Net.isGlobalV6(host)) v6.add(a);
                else badV6.add(a);
            } else if (!myNet.isEmpty() && netOf(host).equals(myNet)) {
                sameV4.add(a);                       // 同网段 v4：同一个 WiFi 时最快
            } else if (isPublicV4(host)) {
                pubV4.add(a);                        // 公网 v4：云上的桥、真有端口映射的对端
            } else {
                otherV4.add(a);                      // 其它私网 v4：跨网段基本不通
            }
        }

        addDistinct(out, lastGood);
        addDistinct(out, sameV4);
        if (preferV6) {
            addDistinct(out, v6);
            addDistinct(out, pubV4);
        } else {
            addDistinct(out, pubV4);
            addDistinct(out, v6);
        }
        addDistinct(out, otherV4);
        addDistinct(out, badV6);
        // 兜底：一个都没归类进去的，原序补在最后，绝不丢地址
        for (String a : addrs) {
            if (a != null && !a.isEmpty()) addDistinct(out, java.util.Collections.singletonList(a));
        }
        return out;
    }

    /** 按序并入并去重（保留先到的位置） */
    static void addDistinct(List<String> out, List<String> add) {
        for (String a : add) {
            if (a != null && !a.isEmpty() && !out.contains(a)) out.add(a);
        }
    }

    /** 从 "host:port" 里剥出 host（v6 的方括号也去掉）；解析不了原样返回 */
    public static String hostOf(String addr) {
        if (addr == null || addr.isEmpty()) return "";
        int c = addr.lastIndexOf(':');
        // 只有「冒号后面全数字」才算端口。否则（纯 v6 地址、没有端口）整串就是 host，
        // 不能照 lastIndexOf(':') 硬切——"2408::2fe5" 会被切成 "2408:"。
        if (c <= 0 || !allDigits(addr.substring(c + 1))) return stripBrackets(addr);
        String host = stripBrackets(addr.substring(0, c));
        // "2408::1" 这种以 :: 结尾的纯 v6（被误当成 port 1）：切出来会留个尾巴冒号
        if (host.endsWith(":")) return stripBrackets(addr);
        return host;
    }

    private static boolean allDigits(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch < '0' || ch > '9') return false;
        }
        return true;
    }

    private static String stripBrackets(String host) {
        if (host.startsWith("[") && host.endsWith("]")) return host.substring(1, host.length() - 1);
        return host;
    }

    /** v4 的 /24 网段；v6 或拿不到就返回空串（表示「无法判断同网段」） */
    static String netOf(String ip) {
        if (ip == null || ip.indexOf(':') >= 0) return "";
        int p = ip.lastIndexOf('.');
        return p < 0 ? ip : ip.substring(0, p);
    }

    /** 是不是可路由的公网 v4（CGNAT 100.64/10 不算——那也是运营商 NAT 后面） */
    static boolean isPublicV4(String host) {
        if (host == null || host.indexOf(':') >= 0) return false;
        return Dht.isPublicV4(host);
    }
}
