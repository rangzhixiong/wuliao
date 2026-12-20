package com.anzuo.app;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;

/**
 * IPv6 / 公网地址的「入站可达性」自检。
 *
 * 背景：IPv6 没有 NAT，但有防火墙。一台手机拿到全局 IPv6 地址，不代表
 * 别人能主动连进来——家用光猫默认可能 deny 所有入站 IPv6。所以「有全局 v6」
 * 和「能当引导节点」之间还差一步：确认入站端口真的开放。
 *
 * 自检分三层，逐层收紧结论：
 *   1. 有没有公网地址（全局 IPv6 / 公网 IPv4）——决定「跨网有没有戏」。
 *   2. 能不能在引导端口（Dht.PORT）上起 UDP 监听——决定「本机敢不敢接」。
 *   3. 有没有被外部真正敲到过（DHT 里的对端 ping 回来）——决定「光猫放不放行」。
 *
 * 没有服务器，所以第 3 层必须依赖「网络里已经存在的别的节点」来敲门：
 * 冷启动第一台（你就是全网第一个引导节点）时，没有谁能 ping 你，此时只能
 * 停在第 2 层，如实告诉用户「入站还没被验证过，请手动确认光猫放行了端口」。
 *
 * 只依赖 java.net，桌面可单测。
 */
public class NatProbe {

    /** 自检结论：没公网地址 */
    public static final int NO_PUBLIC = 0;
    /** 自检结论：有公网地址，但端口监听没起来 */
    public static final int LISTEN_FAIL = 1;
    /** 自检结论：有公网地址 + 端口已监听，入站尚未被外部验证 */
    public static final int LISTENING = 2;
    /** 自检结论：有公网地址 + 端口已监听 + 被外部敲到过（入站可达） */
    public static final int REACHABLE = 3;

    /** 本机公网地址（第一个全局 IPv6，其次公网 IPv4），没有返回 null */
    public static String publicAddr(List<String> ips) {
        if (ips == null) return null;
        String v4 = null;
        for (String ip : ips) {
            if (ip == null) continue;
            if (Net.isV6(ip) && Net.isGlobalV6(ip)) return ip;
            if (!Net.isV6(ip) && Dht.isPublicV4(ip) && v4 == null) v4 = ip;
        }
        return v4;
    }

    /** 有没有任何公网地址 */
    public static boolean hasPublic(List<String> ips) {
        return publicAddr(ips) != null;
    }

    /**
     * 起一个 UDP 监听，测「本机能不能在引导端口上接包」。
     *
     * 这是自检的第 2 层：只证明本机 socket 能开、端口没被别的进程占。
     * 它证明不了光猫放行——那个必须靠外部敲门（第 3 层）。
     *
     * @return 监听成功返回 true；端口被占/权限被拒返回 false
     */
    public static boolean canListen(int port) {
        DatagramSocket s = null;
        try {
            s = new DatagramSocket(null);
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(port));
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (s != null) {
                try {
                    s.close();
                } catch (Exception e) {
                }
            }
        }
    }

    /**
     * 汇总自检：返回三层结论之一（NO_PUBLIC / LISTEN_FAIL / LISTENING）。
     *
     * REACHABLE 这一层不由本方法返回——它需要「真的收到过外部敲门」，
     * 由上层（Comm/Dht）在收到对端 ping 后把状态推进到 REACHABLE。
     */
    public static int probe(List<String> ips, int port) {
        if (!hasPublic(ips)) return NO_PUBLIC;
        if (!canListen(port)) return LISTEN_FAIL;
        return LISTENING;
    }

    /** 把结论码翻成给人看的一句话（不含技术细节，技术细节由界面补） */
    public static String describe(int code) {
        switch (code) {
            case NO_PUBLIC:
                return "没有公网地址，只能在同一 WiFi 里直连";
            case LISTEN_FAIL:
                return "有公网地址，但引导端口打不开（可能被占用）";
            case LISTENING:
                return "有公网地址，端口已开，入站尚未被验证";
            case REACHABLE:
                return "有公网地址，入站已确认可达，可以当引导节点";
            default:
                return "未知状态";
        }
    }

    /**
     * 这个地址是不是「来自公网」。
     *
     * 入站可达的唯一硬证据是「外部节点主动敲到我的端口」，而这里的「外部」必须
     * 真的是公网——同一个 WiFi 里的 192.168.x.x 敲我，证明的是局域网通，跟光猫
     * 放不放行半点关系没有。以前不过滤来源，局域网上随便一个 ping 就能把状态
     * 顶成「入站可达」，那是自欺欺人。
     */
    public static boolean isPublicSource(String host) {
        if (host == null || host.isEmpty()) return false;
        if (Net.isV6(host)) return Net.isGlobalV6(host);   // fe80/fc00 不算
        return Dht.isPublicV4(host);                       // 含 100.64/10 排除
    }

    /** 把本机全部公网地址列出来（全局 v6 在前，公网 v4 在后），供界面展示 */
    public static List<String> publicAddrs(List<String> ips) {
        List<String> out = new ArrayList<String>();
        if (ips == null) return out;
        for (String ip : ips) {
            if (ip == null) continue;
            if (Net.isV6(ip) && Net.isGlobalV6(ip) && !out.contains(ip)) out.add(ip);
        }
        for (String ip : ips) {
            if (ip == null || Net.isV6(ip)) continue;
            if (Dht.isPublicV4(ip) && !out.contains(ip)) out.add(ip);
        }
        return out;
    }

    // ================================================================ 敲门（供对端使用）

    /** 向某个公网地址发一个 UDP 敲门包。用于「帮别人验证入站」这一侧 */
    public static void knock(String host, int port) {
        DatagramSocket s = null;
        try {
            s = new DatagramSocket();
            byte[] b = Bencode.enc(knockMsg());
            s.send(new DatagramPacket(b, b.length, new InetSocketAddress(host, port)));
        } catch (Exception e) {
        } finally {
            if (s != null) s.close();
        }
    }

    /** 敲门包体：一条极简的 bencode 请求，标成 ping */
    private static java.util.Map<String, Object> knockMsg() {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<String, Object>();
        m.put("t", new byte[]{0, 0});
        m.put("y", "q");
        m.put("q", "ping");
        java.util.Map<String, Object> a = new java.util.LinkedHashMap<String, Object>();
        a.put("id", new byte[20]);
        m.put("a", a);
        return m;
    }
}
