package com.anzuo.app;

/**
 * 入链失败分诊：把「连不上」翻译成人能看懂的原因 + 下一步该干什么。
 *
 * 纯逻辑，不碰 Android，桌面上能逐条断言。
 *
 * 为什么值得单独写一个类：`e.getMessage()` 的原话是
 *   "failed to connect to /192.168.1.5 (port 47821) after 8000ms"
 * 这句话对用户等于没说——他不知道是自己不在 WiFi 上、对方没开中继，
 * 还是两台手机根本不在一个网里。这三种情况的解法完全不同。
 */
public class JoinDiag {

    // —— 传输层失败的种类（Net.sync 填进 Result.kind）——
    public static final int K_OK = 0;
    public static final int K_TIMEOUT = 1;      // 包发出去了，没人回
    public static final int K_REFUSED = 2;      // 地址到了，端口没人监听
    public static final int K_NO_ROUTE = 3;     // 本机没有到该地址的路由
    public static final int K_OTHER = 9;

    // —— 分诊结果 ——
    public static final int BAD_CODE = 1;        // 码本身坏了
    public static final int SELF_LOOPBACK = 2;   // 码里是 127.x，谁连都到不了
    public static final int NOT_WIFI = 3;        // 本机不在 WiFi 上
    public static final int REFUSED = 4;         // 对方端口没开（中继停了）
    public static final int PUBLIC_DIRECT = 5;   // 对方是公网 v4，要打洞
    public static final int SAME_LAN_DEAD = 6;   // 同网段但没人应答
    public static final int DIFF_LAN = 7;        // 两个不同的内网
    public static final int V6_BLOCKED = 8;      // 码里是全局 IPv6，包到不了（防火墙）
    public static final int NO_V6 = 9;           // 本机没有 IPv6 出口
    public static final int EMULATOR_PEER = 10;  // 码来自模拟器：地址在虚拟网络里

    /**
     * @param host    码里的地址
     * @param myIp    本机局域网地址（{@link Net#localIp()}，拿不到时是 127.0.0.1）
     * @param errKind 传输层失败种类
     */
    public static int classify(String host, String myIp, int errKind) {
        return classify(host, myIp, null, errKind, false);
    }

    /**
     * @param myV6 本机的全局 IPv6（{@link Net#globalV6()}），没有传 null
     *
     * IPv6 要单独一条分支，因为它和 IPv4 的失败原因完全不同：
     * 没有 NAT，所以不存在「不在一个网」；只剩「对端防火墙不放进站」。
     * 用 IPv4 的判据去解释 IPv6 的失败，会得出完全错误的建议。
     */
    public static int classify(String host, String myIp, String myV6, int errKind) {
        return classify(host, myIp, myV6, errKind, false);
    }

    /**
     * @param peerEmu 码里的 {@code &e=1}：出码那台是模拟器
     *
     * 模拟器（雷电、MuMu、BlueStacks）默认 NAT：虚拟网卡 10.0.x.x，
     * 出站能通、入站不通。所以「它的地址连不上」不是网络配置错了，
     * 是结构上就不可能——建议必须是「换方向」，而不是「检查 WiFi」。
     * 端口拒绝（RST）说明包已经到了，仍然优先按 REFUSED 解释。
     */
    public static int classify(String host, String myIp, String myV6, int errKind, boolean peerEmu) {
        if (host == null || host.trim().isEmpty()) return BAD_CODE;
        if (isLoopback(host)) return SELF_LOOPBACK;
        // 「能到但端口关着」比什么都精确：包到了说明网络通，差在对端
        if (errKind == K_REFUSED) return REFUSED;
        if (peerEmu) return EMULATOR_PEER;
        if (isV6(host)) {
            if (errKind == K_NO_ROUTE) return NO_V6;
            if (myV6 == null || myV6.trim().isEmpty()) return NO_V6;
            return V6_BLOCKED;
        }
        if (isLoopback(myIp)) return NOT_WIFI;
        if (!isPrivate(host)) return PUBLIC_DIRECT;
        if (same24(host, myIp)) return SAME_LAN_DEAD;
        return DIFF_LAN;
    }

    public static String title(int k) {
        switch (k) {
            case BAD_CODE:       return "码读不出来";
            case SELF_LOOPBACK:  return "这张码是无效地址";
            case NOT_WIFI:       return "你现在不在 WiFi 上";
            case REFUSED:        return "对方那个端口没开";
            case PUBLIC_DIRECT:  return "跨公网直连，大概率打不通";
            case SAME_LAN_DEAD:  return "同一个网段，但没人应答";
            case DIFF_LAN:       return "不在同一个局域网";
            case V6_BLOCKED:     return "IPv6 地址在，但对端没开门";
            case NO_V6:          return "你这边没有 IPv6";
            case EMULATOR_PEER:  return "对方的码来自模拟器";
            default:             return "没连上";
        }
    }

    public static String detail(int k, String host, int port, String myIp) {
        String peer = host + ":" + port;
        switch (k) {
            case BAD_CODE:
                return "这段文本不是有效的入链码，可能在复制时被截断了。";
            case SELF_LOOPBACK:
                return "码里的地址是 " + peer + "——回环地址，只有手机自己内部能访问，"
                        + "任何别的设备都到不了它。\n\n"
                        + "这说明对方生成这张码的时候没连上 WiFi，或者没拿到 IP。";
            case NOT_WIFI:
                return "这台手机现在没有局域网地址（在用移动数据，或者 WiFi 没连上）。\n\n"
                        + "码里写的是 " + peer + "，这是内网地址，只在同一个 WiFi 里有效，"
                        + "从移动数据出去是找不到的。";
            case REFUSED:
                return "包已经到了 " + host + "，但 " + port + " 端口上没有程序在听。\n\n"
                        + "对方的中继停了：可能锁屏被系统杀掉、断了 WiFi、或者应用根本没打开过。\n"
                        + "这一条和「不在同一个网」不同——网络是通的，是对方那一头没在听。";
            case PUBLIC_DIRECT:
                return "码里是公网地址 " + peer + "。\n\n"
                        + "两台手机都在运营商 NAT 后面，直连成功率约 37.5%——需要两边同时打洞，"
                        + "而一张静态的码做不到「同时」。所以这条路靠运气。";
            case SAME_LAN_DEAD:
                return "你在这台设备上的地址是 " + myIp + "，码里指向 " + peer + "，"
                        + "属于同一个子网，但 " + port + " 没有任何响应。\n\n"
                        + "三种常见原因：\n"
                        + "① 对方的中继没在跑（锁屏被杀 / 省电 / 应用没在前台）；\n"
                        + "② 对方的地址过期了——他重连 WiFi 后换了个 IP，这张码还是旧地址；\n"
                        + "③ 路由器开了「AP 隔离」，同一个 WiFi 里客户端之间不许互访。";
            case DIFF_LAN:
                return "你的地址是 " + myIp + "，码里指向 " + peer + "——不在同一个子网里。\n\n"
                        + "同一个 WiFi 名字不代表同一个网：2.4G 和 5G 可能是两张网、"
                        + "「访客网络」默认隔离、Mesh 的不同节点也可能各自做 NAT。";
            case V6_BLOCKED:
                return "码里是 IPv6 地址 " + peer + "。\n\n"
                        + "IPv6 没有 NAT，这个地址本来就是全球可路由的——这一层比 IPv4 强。"
                        + "但家用光猫和路由器通常还有一道「IPv6 防火墙」，默认拒绝所有入站连接，"
                        + "包在门口就被丢了，所以现象和「不在一个网」一模一样。\n\n"
                        + "这一层挤不进去：防火墙规则是静态的，多试几次不会让端口变通。"
                        + "能做的是**换方向**——让你去连对方，因为两台设备的防火墙策略往往不一样。";
            case NO_V6:
                return "码里是 IPv6 地址 " + peer + "，但这台手机现在没有 IPv6 出口。\n\n"
                        + "可能是这个 WiFi 没下发 IPv6（公司网络、公共 WiFi、老路由器常见），"
                        + "也可能是系统把 IPv6 关了。";
            case EMULATOR_PEER:
                return "码里指向 " + peer + "，而这张码是模拟器（雷电 / MuMu / BlueStacks 之类）生成的。\n\n"
                        + "模拟器默认跑在宿主机的虚拟网络里（通常 10.0.x.x），"
                        + "它能出去，外面进不来——这不是「没连好」，是结构上就进不去。"
                        + "它的虚拟网卡通常也不承载 IPv6，所以那条备用路也没有。\n\n"
                        + "换句话说：这一台现在只能当「主动方」，不能当「被连方」。";
            default:
                return "连不上 " + peer + "。";
        }
    }

    public static String[] actions(int k) {
        switch (k) {
            case BAD_CODE:
                return new String[]{"重新扫一次", "让对方把那段 anzuo:// 文本完整复制给你，粘贴进来"};
            case SELF_LOOPBACK:
                return new String[]{"让对方连上 WiFi，重新打开「我的码」再扫",
                        "让对方开热点，你连他的热点"};
            case NOT_WIFI:
                return new String[]{"连上和对方相同的那个 WiFi",
                        "让对方开热点，你连他的热点——这条最稳"};
            case REFUSED:
                return new String[]{"让对方打开应用，等首页显示「运行中」再扫",
                        "让对方插上充电线（中继在充电 + WiFi 时才常驻）",
                        "让对方关掉省电模式"};
            case PUBLIC_DIRECT:
                return new String[]{"换成同一个 WiFi 再扫（局域网内 100% 通）",
                        "让对方开热点，你连他的热点",
                        "真要跨公网，得有一台公网中继——这是另一件事，不是扫码能解决的"};
            case SAME_LAN_DEAD:
                return new String[]{"让对方重新打开「我的码」再扫一次——新码带的是他现在的地址",
                        "让对方确认应用还活着，首页的「中继」显示「运行中」",
                        "换一个 WiFi 试（公共 WiFi、酒店网络常开 AP 隔离）",
                        "让对方开热点，你连他的热点——能绕开路由器隔离"};
            case DIFF_LAN:
                return new String[]{"核对两台手机连的是不是同一个 WiFi（别连到「访客」）",
                        "让对方开热点，你连他的热点——最快也最稳",
                        "两边都有 IPv6 的话，让对方也扫你的码：两个方向各试一次，成功率接近翻倍",
                        "关掉「随机 MAC」再连一次（有的路由器按 MAC 隔离）"};
            case V6_BLOCKED:
                return new String[]{"让对方也扫一次你的码——换方向，只要一边放行就能通",
                        "让对方在路由器里把「IPv6 防火墙」改成允许入站",
                        "让对方开热点你连它——立刻变成同一个局域网，100% 通"};
            case NO_V6:
                return new String[]{"让对方开热点你连它——热点下通常有 IPv6 且没有入站防火墙",
                        "换一个支持 IPv6 的 WiFi（家庭宽带基本都支持）",
                        "同一个 WiFi 下扫，走局域网 IPv4 就够"};
            case EMULATOR_PEER:
                return new String[]{"**换方向**：让模拟器来扫你的码——它出站是通的，你连它不通",
                        "在模拟器设置里把网络改成「桥接模式」，它就会拿到局域网里的真实地址（要重启模拟器）",
                        "把模拟器的 47821 端口映射到宿主机，再用宿主机的局域网地址出码",
                        "只是在测试的话，把应用装到第二台真机上最省事"};
            default:
                return new String[]{"再扫一次"};
        }
    }

    // ================================================================ 地址判断

    public static boolean isLoopback(String ip) {
        return ip != null && (ip.startsWith("127.") || "localhost".equalsIgnoreCase(ip.trim()));
    }

    /** 带冒号就是 IPv6 字面量（可能是 `[..]` 形式，也可能是裸的） */
    public static boolean isV6(String ip) {
        return ip != null && ip.indexOf(':') >= 0;
    }

    /** 10/8、172.16/12、192.168/16、169.254/16 */
    public static boolean isPrivate(String ip) {
        int[] o = octets(ip);
        if (o == null) return false;
        if (o[0] == 10) return true;
        if (o[0] == 172 && o[1] >= 16 && o[1] <= 31) return true;
        if (o[0] == 192 && o[1] == 168) return true;
        if (o[0] == 169 && o[1] == 254) return true;
        return false;
    }

    /** 前三段相同才算同一个 /24 —— 家用路由器绝大多数按 /24 划子网 */
    public static boolean same24(String a, String b) {
        int[] x = octets(a), y = octets(b);
        if (x == null || y == null) return false;
        return x[0] == y[0] && x[1] == y[1] && x[2] == y[2];
    }

    /** 解析成四段；不合法返回 null（桌面单测直接调它） */
    public static int[] octets(String ip) {
        if (ip == null) return null;
        String[] p = ip.trim().split("\\.");
        if (p.length != 4) return null;
        int[] o = new int[4];
        for (int i = 0; i < 4; i++) {
            int v;
            try {
                v = Integer.parseInt(p[i]);
            } catch (Exception e) {
                return null;
            }
            if (v < 0 || v > 255) return null;
            o[i] = v;
        }
        return o;
    }
}
