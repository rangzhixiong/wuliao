import com.anzuo.app.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 拨号候选排序（Dial）的单测。
 *
 * 背景：排序错了用户是能感觉到的——蜂窝网里手机没有公网 v4，若把「公网 v4」
 * 排在全局 v6 前面，每个候选白等 3.5 秒，表现就是「网络明明好的，消息半天出不去」。
 * 反过来，某些网络 v6 有地址没路由，一味 v6 优先同样白等。这两条都得被断言住。
 */
public class DialTest {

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

    static List<String> list(String... a) {
        return new ArrayList<String>(Arrays.asList(a));
    }

    static int idx(List<String> l, String x) {
        return l.indexOf(x);
    }

    public static void main(String[] args) {
        long now = 1_000_000_000_000L;

        System.out.println("== 1. v6 优先：蜂窝网（无公网 v4）的场景 ==");
        List<String> addrs = list(
                "192.168.2.9:47821",              // 旧的内网地址（在别人家 WiFi 时有效）
                "198.51.100.23:47821",             // 旧映射/别人 NAT 出口，拨不通
                "2001:db8:8556:2c17:755b:7481:a7ff:fe6d:fd3e:47821");
        List<String> o = Dial.order(addrs, "10.69.40.72", true, true);
        check("v6 排在最前", idx(o, addrs.get(2)) == 0, o.toString());
        check("公网 v4 在 v6 之后", idx(o, addrs.get(1)) > idx(o, addrs.get(2)), o.toString());
        check("一条不丢", o.size() == 3, o.size() + " 条");

        System.out.println("== 2. 不 v6 优先时回到旧顺序（v6 有地址没路由） ==");
        o = Dial.order(addrs, "10.69.40.72", true, false);
        check("公网 v4 在 v6 之前", idx(o, addrs.get(1)) < idx(o, addrs.get(2)), o.toString());

        System.out.println("== 3. 同网段 v4 永远最先（同一个 WiFi 最快） ==");
        o = Dial.order(list("192.168.2.9:47821", "2001:db8:8556::1:47821"),
                "192.168.2.130", true, true);
        check("同网段 v4 第一", o.get(0).equals("192.168.2.9:47821"), o.toString());

        System.out.println("== 4. 上次连上的地址优先，但只在它有意义时 ==");
        // 上次连的是公网 v4：值得排第一
        o = Dial.order(list("8.8.8.8:47821", "2001:db8:8556::1:47821"), "10.69.40.72", true, true);
        check("上次连上的公网 v4 排第一", o.get(0).equals("8.8.8.8:47821"), o.toString());
        // 上次连的是内网地址：不该抢占第一（它本来就在同网段里）
        o = Dial.order(list("192.168.5.5:47821", "2001:db8:8556::1:47821"), "10.69.40.72", true, true);
        check("上次连上的内网地址不抢第一", o.get(0).equals("2001:db8:8556::1:47821"), o.toString());
        // 最后一格空转：内网地址仍然在候选里
        check("内网地址没被丢掉", idx(o, "192.168.5.5:47821") >= 0, o.toString());

        System.out.println("== 5. 残废 v6（fe80 / ULA）排到最后 ==");
        o = Dial.order(list("fe80::1:47821", "fd00::5:47821", "8.8.8.8:47821"),
                "10.69.40.72", true, true);
        check("公网 v4 在 fe80 之前", idx(o, "8.8.8.8:47821") < idx(o, "fe80::1:47821"), o.toString());
        check("公网 v4 在 ULA 之前", idx(o, "8.8.8.8:47821") < idx(o, "fd00::5:47821"), o.toString());
        check("残废 v6 全在最后", idx(o, "fe80::1:47821") >= 1 && idx(o, "fd00::5:47821") >= 1, o.toString());
        check("残废 v6 也没被丢", o.size() == 3, o.size() + " 条");

        System.out.println("== 6. preferV6 的自愈 ==");
        check("没有 v6 永不优先", !Dial.preferV6(false, 0, 0, now), "应 false");
        check("从没试过 → 优先", Dial.preferV6(true, 0, 0, now), "应 true");
        check("刚失败过 → 不优先", !Dial.preferV6(true, 0, now - 1000, now), "应 false");
        check("失败后成功过 → 恢复优先", Dial.preferV6(true, now - 500, now - 1000, now), "应 true");
        check("失败超过 10 分钟 → 再试", Dial.preferV6(true, 0, now - Dial.V6_MUTE_MS - 1, now), "应 true");

        System.out.println("== 7. host:port 解析（v6 不切错） ==");
        check("普通 v4", Dial.hostOf("192.168.1.5:47821").equals("192.168.1.5"), Dial.hostOf("192.168.1.5:47821"));
        check("v6 带端口", Dial.hostOf("2001:db8:8556::1:47821").equals("2001:db8:8556::1"), Dial.hostOf("2001:db8:8556::1:47821"));
        check("v6 方括号", Dial.hostOf("[2001:db8:8556::1]:47821").equals("2001:db8:8556::1"), Dial.hostOf("[2001:db8:8556::1]:47821"));
        check("纯 v6 无端口", Dial.hostOf("2001:db8:8556::1").equals("2001:db8:8556::1"), Dial.hostOf("2001:db8:8556::1"));

        System.out.println("== 8. CGNAT 不当作公网 v4 ==");
        check("100.64 不是公网", !Dht.isPublicV4("100.64.1.7"), "CGNAT 被当成公网");
        check("100.127 不是公网", !Dht.isPublicV4("100.127.255.1"), "CGNAT 被当成公网");
        check("100.63 仍是公网", Dht.isPublicV4("100.63.1.1"), "100.63 不该被排除");
        check("100.128 仍是公网", Dht.isPublicV4("100.128.1.1"), "100.128 不该被排除");
        // 排序里也不能把 CGNAT 混进「公网 v4」那一档
        o = Dial.order(list("100.64.1.7:47821", "2001:db8:8556::1:47821"), "10.69.40.72", true, true);
        check("CGNAT 排在 v6 之后", idx(o, "100.64.1.7:47821") > idx(o, "2001:db8:8556::1:47821"), o.toString());

        System.out.println("\nDial 测试：" + pass + " 通过，" + fail + " 失败");
        if (fail > 0) System.exit(1);
    }
}
