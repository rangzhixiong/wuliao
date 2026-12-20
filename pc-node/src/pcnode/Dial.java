package pcnode;

import java.util.ArrayList;
import java.util.List;

/**
 * 拨号候选地址的排序（与手机端 Dial 同规则，两端行为必须一致）。
 *
 *   上次连上的地址 → 同网段 v4 → 【全局 v6】→ 公网 v4 → 其它私网 v4 → 残废 v6 → 兜底
 *
 * 为什么把 v6 提到公网 v4 前面：手机在蜂窝网里只有 CGNAT 的 10.x/100.64.x，
 * 它根本没有公网 v4；对方手里那条「公网 v4」要么是人家 NAT 的出口、要么是早就
 * 失效的旧映射，试它纯属白等。v6 无 NAT、全球可路由，才是可能真通的跨网路径。
 *
 * v6 也可能「有地址没路由」，所以带自愈：最近一次 v6 失败比成功更近，就在
 * {@link #V6_MUTE_MS} 内退回旧顺序；成功一次立刻恢复优先。
 */
public class Dial {

    /** v6 失败后压制多久（毫秒） */
    public static final long V6_MUTE_MS = 10 * 60 * 1000L;

    /** 这一轮要不要把全局 v6 排在公网 v4 前面 */
    public static boolean preferV6(boolean iHaveV6, long v6OkAt, long v6FailAt, long now) {
        if (!iHaveV6) return false;
        if (v6FailAt > v6OkAt && now - v6FailAt < V6_MUTE_MS) return false;
        return true;
    }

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

            if (i == 0) {
                boolean useful = (!isV6 && Dht.isPublicV4(host)) || (isV6 && iHaveV6 && Net.isGlobalV6(host));
                if (useful) {
                    lastGood.add(a);
                    continue;
                }
            }

            if (isV6) {
                if (Net.isGlobalV6(host)) v6.add(a);
                else badV6.add(a);
            } else if (!myNet.isEmpty() && netOf(host).equals(myNet)) {
                sameV4.add(a);
            } else if (Dht.isPublicV4(host)) {
                pubV4.add(a);
            } else {
                otherV4.add(a);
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
        for (String a : addrs) {
            if (a != null && !a.isEmpty()) addDistinct(out, java.util.Collections.singletonList(a));
        }
        return out;
    }

    static void addDistinct(List<String> out, List<String> add) {
        for (String a : add) {
            if (a != null && !a.isEmpty() && !out.contains(a)) out.add(a);
        }
    }

    /** 从 "host:port" 里剥出 host（v6 的方括号也去掉）；解析不了原样返回 */
    public static String hostOf(String addr) {
        if (addr == null || addr.isEmpty()) return "";
        int c = addr.lastIndexOf(':');
        if (c <= 0 || !allDigits(addr.substring(c + 1))) return stripBrackets(addr);
        String host = stripBrackets(addr.substring(0, c));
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

    /** v4 的 /24 网段；v6 或拿不到返回空串 */
    static String netOf(String ip) {
        if (ip == null || ip.indexOf(':') >= 0) return "";
        int p = ip.lastIndexOf('.');
        return p < 0 ? ip : ip.substring(0, p);
    }
}
