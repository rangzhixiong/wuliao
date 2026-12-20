import com.anzuo.app.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** DHT 地址簿 + bencode + 引导节点 的桌面单测。 */
public class DhtTest {

    static int pass = 0, fail = 0;

    static void check(String name, boolean cond, String detail) {
        if (cond) {
            pass++;
        } else {
            fail++;
            System.out.println("  ✗ " + name + "  —— " + detail);
        }
    }

    static byte[] h(char c) {
        byte[] b = new byte[20];
        Arrays.fill(b, (byte) c);
        return b;
    }

    public static void main(String[] args) {
        // ---------- bencode ----------
        check("bencode 整数", Arrays.equals(Bencode.intBytes(42), "i42e".getBytes()), "编码错误");
        check("bencode 整数解码", ((Number) Bencode.decode("i42e")).longValue() == 42, "解码错误");
        check("bencode 负整数", Arrays.equals(Bencode.intBytes(-3), "i-3e".getBytes()), "负数错误");

        byte[] s = Bencode.strBytes("hello");
        check("bencode 字符串", Arrays.equals(s, "5:hello".getBytes()), "应为 5:hello");
        byte[] back = (byte[]) Bencode.decode(s);
        check("bencode 字符串回读", new String(back, java.nio.charset.Charset.forName("UTF-8")).equals("hello"), "回读错误");

        // 20 字节二进制 ID 无损 round-trip
        byte[] rawId = h('x');
        byte[] encId = Bencode.strBytes(rawId);
        byte[] decId = (byte[]) Bencode.decode(encId);
        check("20 字节二进制 ID 无损", Arrays.equals(rawId, decId), "二进制被破坏");

        // 字典
        java.util.Map<String, Object> d = new java.util.LinkedHashMap<String, Object>();
        d.put("y", "q");
        d.put("t", "ab");
        d.put("id", rawId);
        byte[] encD = Bencode.dictBytes(d);
        Object decD = Bencode.decode(encD);
        check("字典 round-trip", decD instanceof java.util.Map, "不是字典");
        java.util.Map<?, ?> dm = (java.util.Map<?, ?>) decD;
        check("字典键 y", "q".equals(new String((byte[]) dm.get("y"), java.nio.charset.Charset.forName("UTF-8"))), "y 丢了");
        check("字典键 id", Arrays.equals(rawId, (byte[]) dm.get("id")), "二进制 id 丢了");

        // 列表
        List<Object> l = new ArrayList<Object>();
        l.add("a");
        l.add(1L);
        byte[] encL = Bencode.listBytes(l);
        Object decL = Bencode.decode(encL);
        check("列表 round-trip", decL instanceof List && ((List<?>) decL).size() == 2, "列表错误");

        // ---------- XOR 距离 ----------
        byte[] a = h('a'), b = h('b');
        check("xor 自身为零", allZero(Dht.xor(a, a)), "xor(a,a) 应为 0");
        check("xor 可交换", Arrays.equals(Dht.xor(a, b), Dht.xor(b, a)), "xor 不对称");
        // 距离比较：a 离 a 比 b 离 a 近
        check("closer 判定", Dht.closer(a, b, a) < 0, "a 应比 b 更靠近 a");

        // ---------- 公网地址判定 ----------
        check("全局 v6 是公网", Dht.hasPublicAddr(Arrays.asList("2409:8a00:1::1")), "v6 判错");
        check("内网 v4 不是公网", !Dht.hasPublicAddr(Arrays.asList("192.168.1.5")), "内网误判");
        check("回环不是公网", !Dht.hasPublicAddr(Arrays.asList("127.0.0.1")), "回环误判");
        check("10.x 不是公网", !Dht.isPublicV4("10.1.2.3"), "10.x 误判");
        check("172.16 不是公网", !Dht.isPublicV4("172.16.0.1"), "172.16 误判");
        check("公网 v4 是公网", Dht.isPublicV4("8.8.8.8"), "8.8.8.8 误判");
        check("fe80 不是公网 v6", !Net.isGlobalV6("fe80::1"), "fe80 误判");
        check("fc00 不是公网 v6", !Net.isGlobalV6("fc00::1"), "fc00 误判");

        // ---------- 节点 ID = SHA-1(公钥) ----------
        byte[] pub = "test-public-key".getBytes();
        byte[] nid = Dht.nodeId(pub);
        check("节点 ID 20 字节", nid.length == 20, "长度应为 20");
        check("节点 ID 确定性", Arrays.equals(nid, Dht.nodeId(pub)), "同输入不同输出");
        check("keyForPub = nodeId", Arrays.equals(Dht.keyForPub(pub), nid), "key 与 nodeId 应一致");

        // ---------- 引导节点持久化（MsgStore） ----------
        java.io.File tmp = null;
        try {
            tmp = java.io.File.createTempFile("anzuo-test", "");
            tmp.delete();
            tmp.mkdirs();
            MsgStore st = new MsgStore(tmp, "me123");
            List<String> bs = new ArrayList<String>();
            bs.add("2409:8a00:1::1:47822");
            bs.add("8.8.8.8:47822");
            bs.add("2409:8a00:1::1:47822"); // 重复，应去重
            st.mergeBootstraps(bs);
            check("引导节点去重持久化", st.bootstraps().size() == 2, "应为 2 条");

            // 重新打开，验证从磁盘读回
            MsgStore st2 = new MsgStore(tmp, "me123");
            check("引导节点重开读回", st2.bootstraps().size() == 2, "重开丢了");
            check("引导节点内容", st2.bootstraps().contains("8.8.8.8:47822"), "内容错误");

            // addSelfBootstrap 跳过回环
            st.addSelfBootstrap("127.0.0.1", 47822);
            check("回环不入引导", st.bootstraps().size() == 2, "回环被记入");
        } catch (Exception e) {
            check("引导节点持久化不抛异常", false, e.getMessage());
        } finally {
            if (tmp != null) deleteRecursive(tmp);
        }

        // ---------- 二维码引导节点字段 round-trip ----------
        String[] boot = {"2409:8a00:1::1:47822", "8.8.8.8:47822"};
        String payload = Qr.payload("192.168.1.5", 47821, "me123", "我",
                new String[]{"2409:8a00:1::1"}, false, boot);
        check("码里带 &b=", payload.contains("&b="), "缺 &b 字段");
        Qr.Join j = Qr.parse(payload);
        check("解析引导节点", j.boot.length == 2, "boot 应为 2 条");
        check("引导节点内容", Arrays.asList(j.boot).contains("8.8.8.8:47822"), "boot 内容错误");

        // 不带 boot 的码也能正常解析（向后兼容）
        String old = Qr.payload("192.168.1.5", 47821, "me123", "我", null);
        Qr.Join j2 = Qr.parse(old);
        check("旧码无 boot 兼容", j2.boot.length == 0, "旧码解析异常");

        // ---------- 回显入站探测（probeInbound） ----------
        try {
            // 用一套独立的「对端」：直接起一个 DatagramSocket 模拟 B 收到 ping 后的回显。
            java.net.DatagramSocket bs = new java.net.DatagramSocket(0);
            int bport = bs.getLocalPort();

            // A 把「对端」当引导节点，发 probeInbound
            Dht nodeA = new Dht("me-node-pub".getBytes());
            nodeA.addBootstrap("127.0.0.1", bport);
            nodeA.start();

            // 用 B 的 socket 回显：读到 ping（带 echo），把「看到的源地址」回给 A
            final java.net.DatagramSocket fbs = bs;
            Thread responder = new Thread(new Runnable() {
                public void run() {
                    try {
                        byte[] buf = new byte[2048];
                        java.net.DatagramPacket in = new java.net.DatagramPacket(buf, buf.length);
                        fbs.receive(in);
                        Object o = Bencode.decode(in.getData());
                        if (o instanceof java.util.Map) {
                            @SuppressWarnings("unchecked")
                            java.util.Map<String, Object> m = (java.util.Map<String, Object>) o;
                            if ("ping".equals(Bencode.str(m, "q"))) {
                                java.util.Map<String, Object> r = new java.util.LinkedHashMap<String, Object>();
                                r.put("y", "r");
                                r.put("t", Bencode.str(m, "t"));
                                java.util.Map<String, Object> rd = new java.util.LinkedHashMap<String, Object>();
                                rd.put("id", new byte[20]);
                                rd.put("src", in.getAddress().getHostAddress().getBytes(
                                        java.nio.charset.Charset.forName("ISO-8859-1")));
                                rd.put("srcport", (long) in.getPort());
                                r.put("r", rd);
                                byte[] body = Bencode.enc(r);
                                fbs.send(new java.net.DatagramPacket(body, body.length, in.getSocketAddress()));
                            }
                        }
                    } catch (Exception e) {
                    }
                }
            });
            responder.start();

            String seen = nodeA.probeInbound();
            check("回显探测返回源地址", seen != null && !seen.isEmpty() && seen.contains(":"),
                    "应返回 host:port，实际 " + seen);
            check("回显地址是本机回环", seen != null && seen.startsWith("127.0.0.1:"),
                    "源地址应为 127.0.0.1，实际 " + seen);

            nodeA.stop();
            bs.close();
        } catch (Exception e) {
            check("回显入站探测不抛异常", false, e.getMessage());
        }

        // ---------- 无引导节点时 probeInbound 返回空 ----------
        Dht solo = new Dht("solo-pub".getBytes());
        solo.start();
        check("无引导节点探测返回空", "".equals(solo.probeInbound()), "应返回空串");
        solo.stop();

        // ---------- 「请你敲我一次」（真实入站验证的底座） ----------
        try {
            Dht kn = new Dht("knock-pub".getBytes());
            kn.start();
            java.net.DatagramSocket tgt = new java.net.DatagramSocket(0);
            tgt.setSoTimeout(2500);
            int tport = tgt.getLocalPort();
            java.net.DatagramSocket asker = new java.net.DatagramSocket(0);
            asker.setSoTimeout(2500);

            long ok1 = askKnockOnce(asker, tport);
            check("替人敲门：应答 ok=1", ok1 == 1, "ok=" + ok1);
            boolean pinged = false;
            try {
                byte[] b2 = new byte[2048];
                java.net.DatagramPacket in2 = new java.net.DatagramPacket(b2, b2.length);
                tgt.receive(in2);
                Object o2 = Bencode.decode(in2.getData());
                if (o2 instanceof java.util.Map) {
                    @SuppressWarnings("unchecked")
                    java.util.Map<String, Object> m2 = (java.util.Map<String, Object>) o2;
                    pinged = "ping".equals(Bencode.str(m2, "q"));
                }
            } catch (java.net.SocketTimeoutException e) {
                pinged = false;
            }
            check("目标真的收到 ping（这才是入站证据）", pinged, "目标没收到");

            long ok2 = askKnockOnce(asker, tport);
            check("5 秒内第二次被限流", ok2 == 0, "ok=" + ok2);
            asker.close();
            tgt.close();
            kn.stop();
        } catch (Exception e) {
            check("敲门流程不抛异常", false, e.getMessage());
        }

        System.out.println("\nDHT 测试：" + pass + " 通过，" + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    /** 向本机 Dht（47822）发一条 knock 请求，返回应答里的 ok（1/0，超时返回 -1） */
    static long askKnockOnce(java.net.DatagramSocket from, int targetPort) {
        try {
            java.util.Map<String, Object> a = new java.util.LinkedHashMap<String, Object>();
            a.put("id", new byte[20]);
            a.put("tgt", "127.0.0.1".getBytes(java.nio.charset.Charset.forName("ISO-8859-1")));
            a.put("port", (long) targetPort);
            java.util.Map<String, Object> m = new java.util.LinkedHashMap<String, Object>();
            m.put("t", "k1");
            m.put("y", "q");
            m.put("q", "knock");
            m.put("a", a);
            byte[] body = Bencode.enc(m);
            from.send(new java.net.DatagramPacket(body, body.length,
                    new java.net.InetSocketAddress("127.0.0.1", Dht.PORT)));
            byte[] buf = new byte[2048];
            java.net.DatagramPacket in = new java.net.DatagramPacket(buf, buf.length);
            from.receive(in);
            Object o = Bencode.decode(in.getData());
            if (o instanceof java.util.Map) {
                @SuppressWarnings("unchecked")
                java.util.Map<String, Object> rr = (java.util.Map<String, Object>) o;
                Object r = rr.get("r");
                if (r instanceof java.util.Map) {
                    @SuppressWarnings("unchecked")
                    java.util.Map<String, Object> rd = (java.util.Map<String, Object>) r;
                    return Bencode.num(rd, "ok");
                }
            }
            return -1;
        } catch (Exception e) {
            return -1;
        }
    }

    static boolean allZero(byte[] b) {
        for (byte x : b) if (x != 0) return false;
        return true;
    }

    static void deleteRecursive(java.io.File f) {
        if (f.isDirectory()) {
            java.io.File[] kids = f.listFiles();
            if (kids != null) for (java.io.File k : kids) deleteRecursive(k);
        }
        f.delete();
    }
}
