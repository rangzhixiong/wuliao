import com.anzuo.app.*;

import java.util.ArrayList;
import java.util.List;

/**
 * 入站自检（NatProbe）的单测：公网地址判定、端口监听、结论分层。
 */
public class NatProbeTest {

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

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. 公网地址判定 ==");
        List<String> none = new ArrayList<String>();
        check("空列表无公网", !NatProbe.hasPublic(none), "误判");

        List<String> onlyLan = new ArrayList<String>();
        onlyLan.add("192.168.1.5");
        onlyLan.add("10.0.0.2");
        check("纯内网无公网", !NatProbe.hasPublic(onlyLan), "误判");

        List<String> withV6 = new ArrayList<String>();
        withV6.add("192.168.1.5");
        withV6.add("2001:db8:8207:1f3a::1");
        check("有全局 v6 即有公网", NatProbe.hasPublic(withV6), "漏判");

        List<String> linkLocal = new ArrayList<String>();
        linkLocal.add("fe80::1234");
        check("链路本地 v6 不算公网", !NatProbe.hasPublic(linkLocal), "误判");

        List<String> uniqueLocal = new ArrayList<String>();
        uniqueLocal.add("fd00::1");
        check("唯一本地 fd00 不算公网", !NatProbe.hasPublic(uniqueLocal), "误判");

        List<String> pubV4 = new ArrayList<String>();
        pubV4.add("8.8.8.8");
        check("公网 v4 也算公网", NatProbe.hasPublic(pubV4), "漏判");

        List<String> cgnat = new ArrayList<String>();
        cgnat.add("100.64.0.1");
        // v1.04 改了：100.64/10 是运营商级 NAT，对端连到的只是它的"出口"，
        // 拿它当公网地址会让 announce 发出去一个永远拨不通的地址。
        check("CGNAT 100.64 不再算公网", !NatProbe.hasPublic(cgnat), "仍被当成公网");
        List<String> realPub = new ArrayList<String>();
        realPub.add("198.51.100.23");
        check("真公网 v4 仍算公网", NatProbe.hasPublic(realPub), "误判为非公网");

        System.out.println();
        System.out.println("== 2. 首选地址 ==");
        List<String> mixed = new ArrayList<String>();
        mixed.add("192.168.1.5");
        mixed.add("2001:db8:8207:1f3a::1");
        mixed.add("8.8.8.8");
        check("全局 v6 优先于公网 v4",
                NatProbe.publicAddr(mixed).equals("2001:db8:8207:1f3a::1"),
                NatProbe.publicAddr(mixed));

        List<String> onlyV4 = new ArrayList<String>();
        onlyV4.add("192.168.1.5");
        onlyV4.add("1.2.3.4");
        check("无 v6 时退回公网 v4", NatProbe.publicAddr(onlyV4).equals("1.2.3.4"),
                NatProbe.publicAddr(onlyV4));

        System.out.println();
        System.out.println("== 3. publicAddrs 顺序 ==");
        List<String> all = new ArrayList<String>();
        all.add("8.8.8.8");
        all.add("2001:db8:8207:1f3a::1");
        all.add("192.168.1.5");
        List<String> out = NatProbe.publicAddrs(all);
        check("v6 排最前", out.size() >= 2 && Net.isV6(out.get(0)), out.toString());
        check("内网被排除", !out.contains("192.168.1.5"), out.toString());
        check("公网 v4 被保留", out.contains("8.8.8.8"), out.toString());

        System.out.println();
        System.out.println("== 4. 端口监听 ==");
        int port = 47822;
        check("端口能监听", NatProbe.canListen(port), "失败");
        // 占用端口后再测：起一个真 socket 占住
        java.net.DatagramSocket holder = new java.net.DatagramSocket(port);
        check("端口被占后监听失败", !NatProbe.canListen(port), "居然成功");
        holder.close();
        check("释放后又能监听", NatProbe.canListen(port), "失败");

        System.out.println();
        System.out.println("== 5. 结论分层 ==");
        check("无公网 → NO_PUBLIC", NatProbe.probe(onlyLan, port) == NatProbe.NO_PUBLIC, "");
        check("有公网可监听 → LISTENING", NatProbe.probe(withV6, port) == NatProbe.LISTENING, "");
        check("描述非空", !NatProbe.describe(NatProbe.LISTENING).isEmpty(), "");
        check("REACHABLE 描述含引导节点", NatProbe.describe(NatProbe.REACHABLE).indexOf("引导") >= 0, "");

        System.out.println();
        System.out.println("== 6. 敲门包 ==");
        // 起一个监听，向它敲门，确认能收到（证明 knock 发得出合法包）
        java.net.DatagramSocket rx = new java.net.DatagramSocket(0);
        int rp = rx.getLocalPort();
        rx.setSoTimeout(2000);
        NatProbe.knock("127.0.0.1", rp);
        byte[] buf = new byte[2048];
        java.net.DatagramPacket p = new java.net.DatagramPacket(buf, buf.length);
        boolean got = false;
        try {
            rx.receive(p);
            Object o = Bencode.decode(p.getData());
            if (o instanceof java.util.Map) {
                @SuppressWarnings("unchecked")
                java.util.Map<String, Object> m = (java.util.Map<String, Object>) o;
                got = "ping".equals(Bencode.str(m, "q"));
            }
        } catch (java.net.SocketTimeoutException e) {
            got = false;
        }
        rx.close();
        check("敲门包能被收到且是 ping", got, "没收到或不是 ping");

        System.out.println();
        System.out.println("== 7. 只认公网来源（局域网的 ping 不算入站证据） ==");
        check("127.0.0.1 不算公网来源", !NatProbe.isPublicSource("127.0.0.1"), "");
        check("192.168.x 不算公网来源", !NatProbe.isPublicSource("192.168.2.9"), "");
        check("10.x 不算公网来源", !NatProbe.isPublicSource("10.69.40.72"), "");
        check("100.64（CGNAT）不算公网来源", !NatProbe.isPublicSource("100.64.1.7"), "");
        check("fe80 不算公网来源", !NatProbe.isPublicSource("fe80::1"), "");
        check("fc00（ULA）不算公网来源", !NatProbe.isPublicSource("fc00::1"), "");
        check("8.8.8.8 算公网来源", NatProbe.isPublicSource("8.8.8.8"), "");
        check("2408 全局 v6 算公网来源", NatProbe.isPublicSource("2001:db8:8556:2c17:755b:7481:a7ff:fe6d:fd3e"), "");
        check("空串不算公网来源", !NatProbe.isPublicSource(""), "");

        System.out.println();
        System.out.println("通过 " + pass + " 项，失败 " + fail + " 项");
        if (fail > 0) System.exit(1);
        System.exit(0);
    }
}
