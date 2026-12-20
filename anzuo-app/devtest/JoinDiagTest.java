import com.anzuo.app.*;

/**
 * 入链失败分诊的桌面单测。
 *
 * 这套测的不是「能不能连上」，而是「连不上时说的是不是人话」——
 * 把「不在一个网」「对方没开中继」「跨公网」这三种混在一起的失败拆开，
 * 是这一版唯一新增的判据。
 */
public class JoinDiagTest {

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

    static void eq(String name, int want, int got) {
        check(name, want == got, "期望 " + want + "，实际 " + got);
    }

    /** 只带 v6 当主地址时，解析是否完整（模拟纯移动数据、没有内网 v4 的情况） */
    static boolean v6Primary() {
        final String V6 = "2001:db8:8207:7a5b:1c30:1a2b:3c4d:5e6f:7788";
        Qr.Join j = Qr.parse(Qr.payload(V6, 47821, "x"));
        return V6.equals(j.host) && j.port == 47821 && Wire.genesis16().equals(j.gen16);
    }

    public static void main(String[] args) {
        System.out.println("== 1. 地址分类 ==");
        check("192.168.1.5 是内网", JoinDiag.isPrivate("192.168.1.5"), "");
        check("10.0.0.7 是内网", JoinDiag.isPrivate("10.0.0.7"), "");
        check("172.16.0.1 是内网", JoinDiag.isPrivate("172.16.0.1"), "");
        check("172.31.255.254 是内网", JoinDiag.isPrivate("172.31.255.254"), "");
        check("172.32.0.1 不是内网（172.16/12 的上界之外）", !JoinDiag.isPrivate("172.32.0.1"), "");
        check("172.15.0.1 不是内网（下界之外）", !JoinDiag.isPrivate("172.15.0.1"), "");
        check("169.254.3.4 是链路本地", JoinDiag.isPrivate("169.254.3.4"), "");
        check("8.8.8.8 不是内网", !JoinDiag.isPrivate("8.8.8.8"), "");
        check("127.0.0.1 不是内网（另有专门分支）", !JoinDiag.isPrivate("127.0.0.1"), "");

        check("127.0.0.1 是回环", JoinDiag.isLoopback("127.0.0.1"), "");
        check("127.1.2.3 是回环", JoinDiag.isLoopback("127.1.2.3"), "");
        check("localhost 是回环", JoinDiag.isLoopback("localhost"), "");
        check("192.168.0.1 不是回环", !JoinDiag.isLoopback("192.168.0.1"), "");

        System.out.println();
        System.out.println("== 2. 同 /24 判定 ==");
        check("192.168.1.5 与 192.168.1.200 同网", JoinDiag.same24("192.168.1.5", "192.168.1.200"), "");
        check("192.168.1.5 与 192.168.2.5 不同网", !JoinDiag.same24("192.168.1.5", "192.168.2.5"), "");
        check("10.0.0.5 与 10.0.0.9 同网", JoinDiag.same24("10.0.0.5", "10.0.0.9"), "");
        check("10.0.1.5 与 10.0.2.5 不同网", !JoinDiag.same24("10.0.1.5", "10.0.2.5"), "");
        check("非法地址不判同网", !JoinDiag.same24("192.168.1", "192.168.1.1"), "");

        System.out.println();
        System.out.println("== 3. 非法输入 ==");
        check("三段地址解析失败", JoinDiag.octets("192.168.1") == null, "");
        check("越界八位组解析失败", JoinDiag.octets("192.168.1.999") == null, "");
        check("非数字解析失败", JoinDiag.octets("a.b.c.d") == null, "");
        check("空串解析失败", JoinDiag.octets("") == null, "");
        eq("空地址 → 码坏了", JoinDiag.BAD_CODE, JoinDiag.classify("", "192.168.1.5", JoinDiag.K_TIMEOUT));

        System.out.println();
        System.out.println("== 4. 分诊：六种失败各走各的 ==");
        eq("码里是 127 → 无效地址",
                JoinDiag.SELF_LOOPBACK,
                JoinDiag.classify("127.0.0.1", "192.168.31.42", JoinDiag.K_TIMEOUT));

        eq("本机没 WiFi（127）+ 对方内网 → 你不在 WiFi 上",
                JoinDiag.NOT_WIFI,
                JoinDiag.classify("192.168.1.5", "127.0.0.1", JoinDiag.K_TIMEOUT));

        eq("192.168.31.42 打 192.168.1.5 → 不同局域网",
                JoinDiag.DIFF_LAN,
                JoinDiag.classify("192.168.1.5", "192.168.31.42", JoinDiag.K_TIMEOUT));

        eq("同 /24 但超时 → 同网没人应答",
                JoinDiag.SAME_LAN_DEAD,
                JoinDiag.classify("192.168.31.7", "192.168.31.42", JoinDiag.K_TIMEOUT));

        eq("同 /24 且端口拒绝 → 对方中继停了（比「没人应答」更准）",
                JoinDiag.REFUSED,
                JoinDiag.classify("192.168.31.7", "192.168.31.42", JoinDiag.K_REFUSED));

        eq("跨网段但端口拒绝 → 也是中继停了（说明网络其实通）",
                JoinDiag.REFUSED,
                JoinDiag.classify("192.168.1.5", "192.168.31.42", JoinDiag.K_REFUSED));

        eq("对方是公网地址 → 跨公网直连",
                JoinDiag.PUBLIC_DIRECT,
                JoinDiag.classify("1.2.3.4", "192.168.31.42", JoinDiag.K_TIMEOUT));

        eq("本机热点模式 192.168.43.1 打别的网 → 不同局域网",
                JoinDiag.DIFF_LAN,
                JoinDiag.classify("192.168.1.5", "192.168.43.1", JoinDiag.K_TIMEOUT));

        eq("172.20.10.x（iPhone 热点）打 192.168.1.5 → 不同局域网",
                JoinDiag.DIFF_LAN,
                JoinDiag.classify("192.168.1.5", "172.20.10.2", JoinDiag.K_TIMEOUT));

        System.out.println();
        System.out.println("== 4b. IPv6：只剩防火墙这一道关 ==");
        final String V6 = "2001:db8:8207:7a5b:1c30:1a2b:3c4d:5e6f:7788";

        eq("两边都有 v6，包到不了 → 是防火墙，不是「不在一个网」",
                JoinDiag.V6_BLOCKED,
                JoinDiag.classify(V6, "192.168.31.42", V6, JoinDiag.K_TIMEOUT));
        eq("码里是 v6，本机没有 v6 出口 → 报「没有 IPv6」",
                JoinDiag.NO_V6,
                JoinDiag.classify(V6, "192.168.31.42", null, JoinDiag.K_TIMEOUT));
        eq("本机路由不到该 v6 → 报「没有 IPv6」",
                JoinDiag.NO_V6,
                JoinDiag.classify(V6, "192.168.31.42", V6, JoinDiag.K_NO_ROUTE));
        eq("v6 收到 RST → 端口没开（说明 v6 其实是通的，别误报防火墙）",
                JoinDiag.REFUSED,
                JoinDiag.classify(V6, "192.168.31.42", V6, JoinDiag.K_REFUSED));
        eq("v6 的判定不能被 v4 那套「是否私网」抢走",
                JoinDiag.V6_BLOCKED,
                JoinDiag.classify("2001:db8::1", "10.0.0.2", "2001:db8::2", JoinDiag.K_TIMEOUT));

        // 回归：加好友失败时，传输层 K_OTHER(=9) 曾被直接当分诊码用，而分诊码 NO_V6 也=9，
        // 于是「内网 IPv4 握手失败」被错报成「本机没有 IPv6」。下面两条钉死这个值域撞车。
        eq("内网 v4 握手失败（K_OTHER）→ 同网没人应答，绝不是 NO_V6",
                JoinDiag.SAME_LAN_DEAD,
                JoinDiag.classify("192.168.2.240", "192.168.2.100", null, JoinDiag.K_OTHER));
        eq("内网 v4 握手失败（K_OTHER）跨网段 → 不同局域网，绝不是 NO_V6",
                JoinDiag.DIFF_LAN,
                JoinDiag.classify("192.168.2.240", "192.168.31.42", null, JoinDiag.K_OTHER));
        check("192.168.2.240 是内网 v4、不是 v6",
                JoinDiag.isPrivate("192.168.2.240") && !JoinDiag.isV6("192.168.2.240"), "");

        check("带冒号判定为 v6", JoinDiag.isV6("2001:db8::1") && !JoinDiag.isV6("192.168.1.5"), "");
        check("IPv4 不会因为 isGlobalV6 被当成 v6", !Net.isGlobalV6("192.168.1.5"), "");
        check("全局 v6 判定为真", Net.isGlobalV6("2001:db8:8207:7a5b::1"), "");
        check("链路本地不算全局", !Net.isGlobalV6("fe80::1"), "");
        check("唯一本地（fc/fd）不算全局", !Net.isGlobalV6("fd00::1") && !Net.isGlobalV6("fc00::1"), "");
        check("回环与未指定不算全局", !Net.isGlobalV6("::1") && !Net.isGlobalV6("::"), "");
        check("v4 映射地址不算全局", !Net.isGlobalV6("::ffff:192.168.1.5"), "");
        check("带 %scope 的后缀能被剥掉",
                "fe80::1".equals(Net.stripScope("fe80::1%wlan0")), Net.stripScope("fe80::1%wlan0"));

        check("v6 失败的解释里提到「防火墙」",
                JoinDiag.detail(JoinDiag.V6_BLOCKED, V6, 47821, "192.168.31.42").contains("防火墙"), "");
        check("v6 失败的解释里不出现「不在同一个局域网」这种 v4 说法",
                !JoinDiag.detail(JoinDiag.V6_BLOCKED, V6, 47821, "192.168.31.42").contains("局域网"), "");
        boolean swapDir = false;
        for (String s : JoinDiag.actions(JoinDiag.V6_BLOCKED)) {
            if (s.contains("也扫一次") || s.contains("换方向")) swapDir = true;
        }
        check("v6 被拦时给出「换方向」这条——门槛从 41.6% 降到 23.5%", swapDir, "");

        System.out.println();
        System.out.println("== 4c. 一张码带多个地址 ==");
        String multi = Qr.payload("192.168.31.42", 47821, "acc-1", "小明", new String[]{V6});
        Qr.Join mj = Qr.parse(multi);

        check("主地址仍是 v4", "192.168.31.42".equals(mj.host), String.valueOf(mj.host));
        check("备用地址带上了 v6", mj.alts.length == 1 && V6.equals(mj.alts[0]),
                mj.alts.length + " 个");
        check("码文本里确实有 &a=", multi.contains("&a="), multi);
        check("v6 备用地址在码里用方括号包起来了", multi.contains("[" + V6 + "]"), multi);
        check("candidates 顺序：先 v4 后 v6",
                mj.candidates().size() == 2 && "192.168.31.42".equals(mj.candidates().get(0))
                        && V6.equals(mj.candidates().get(1)), String.valueOf(mj.candidates()));
        check("老码（没有 a=）解析出 0 个备用地址",
                Qr.parse(Qr.payload("192.168.1.5", 47821, "x")).alts.length == 0, "");
        check("备用地址重复主地址时会被丢掉",
                Qr.parse(Qr.payload("192.168.1.5", 47821, "x", null,
                        new String[]{"192.168.1.5"})).alts.length == 0, "");
        check("只带 v6 时主地址就是 v6，且能解析出端口",
                v6Primary(), "");
        check("extractHost 认 [v6] 形式", V6.equals(Qr.extractHost("[" + V6 + "]")), "");
        check("extractHost 认裸 v6（多冒号不切）", V6.equals(Qr.extractHost(V6)), "");
        check("extractHost 认 host:port", "192.168.1.5".equals(Qr.extractHost("192.168.1.5:47821")), "");
        check("extractHost 认裸 v4", "192.168.1.5".equals(Qr.extractHost("192.168.1.5")), "");
        check("bracket 只给 v6 加括号",
                ("[" + V6 + "]").equals(Qr.bracket(V6)) && "1.2.3.4".equals(Qr.bracket("1.2.3.4")), "");

        System.out.println();
        System.out.println("== 5. 每种分诊都要有标题、说明、可执行动作 ==");
        int[] all = {
                JoinDiag.BAD_CODE, JoinDiag.SELF_LOOPBACK, JoinDiag.NOT_WIFI, JoinDiag.REFUSED,
                JoinDiag.PUBLIC_DIRECT, JoinDiag.SAME_LAN_DEAD, JoinDiag.DIFF_LAN,
                JoinDiag.V6_BLOCKED, JoinDiag.NO_V6
        };
        for (int k : all) {
            String title = JoinDiag.title(k);
            String detail = JoinDiag.detail(k, "192.168.1.5", 47821, "192.168.31.42");
            String[] acts = JoinDiag.actions(k);
            check("k=" + k + " 有标题", title != null && !title.isEmpty(), "");
            check("k=" + k + " 的说明带上了具体地址",
                    k == JoinDiag.BAD_CODE || detail.contains("192.168.1.5"), detail);
            check("k=" + k + " 至少给一条下一步", acts != null && acts.length >= 1, "");
            boolean hasHotspot = false;
            for (String s : acts) if (s.contains("热点")) hasHotspot = true;
            check("k=" + k + " 提到了热点这条零成本出路", hasHotspot
                            || k == JoinDiag.BAD_CODE || k == JoinDiag.REFUSED,
                    "动作里没有「热点」");
        }

        System.out.println();
        System.out.println("通过 " + pass + " / 失败 " + fail);
        if (fail > 0) System.exit(1);
    }
}
