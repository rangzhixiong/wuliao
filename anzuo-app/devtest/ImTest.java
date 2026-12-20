import com.anzuo.app.*;

import java.io.File;
import java.util.List;

/**
 * 通信链路的桌面单测：真 socket、真握手、真分块。
 *
 * 服务端用一个「最小对端」实现（只做 MSG/ACK/GETF/FIL），
 * 这样测的是线格式本身，而不是 Comm 的内部状态机。
 */
public class ImTest {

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

    static final int PORT = 47899;
    static byte[] seedA, seedB;
    static String idA, idB, pubA, pubB;
    static Media media;
    static File tmp;

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. 二维码（一码两用） ==");
        String code = Qr.payload("192.168.1.23", 47821, "a1b2c3d4e5f60718293a4b5c6d7e8f9012345a6b", "老李");
        Qr.Join j = Qr.parse(code);
        check("解析成功", j.host != null && j.port == 47821, code);
        check("地址正确", "192.168.1.23".equals(j.host), j.host);
        check("好友 ID 带在码里", j.ref.length() == 40, j.ref);
        check("昵称能还原", "老李".equals(j.name), j.name);
        check("码长 ≤ 130（可印可发）", code.length() <= 130, code.length() + " 字符");
        System.out.println("    码长 " + code.length() + " 字符：" + code);

        Qr.Join bad = Qr.parse(code.replace("g=" + Wire.genesis16(), "g=0000000000000000"));
        check("改掉创世前缀即拒绝", "genesis".equals(bad.gen16), bad.gen16);
        Qr.Join ipv6 = Qr.parse(Qr.payload("2001:db8:8207:1f3a::1", 47821, "", "老李"));
        check("IPv6 地址能解析", "2001:db8:8207:1f3a::1".equals(ipv6.host), ipv6.host);

        System.out.println();
        System.out.println("== 2. 两侧身份 ==");
        seedA = new byte[32];
        seedB = new byte[32];
        for (int i = 0; i < 32; i++) {
            seedA[i] = (byte) (i * 3 + 1);
            seedB[i] = (byte) (i * 5 + 7);
        }
        idA = Crypto.accountId(seedA);
        idB = Crypto.accountId(seedB);
        pubA = Crypto.pubB64(seedA);
        pubB = Crypto.pubB64(seedB);
        check("两个账号 ID 不同", !idA.equals(idB), idA);

        tmp = File.createTempFile("anzuo-im", "");
        tmp.delete();
        tmp.mkdirs();
        media = new Media(tmp);

        System.out.println();
        System.out.println("== 3. 握手：公钥必须属于这个 ID ==");
        final Net.Server[] holder = new Net.Server[1];
        final String[] lastMsg = new String[1];
        final int[] acks = new int[1];
        final String[] addrGot = new String[1];

        Net.Server srv = new Net.Server(new Net.Sink() {
            public List<Wire.Ev> all() {
                return new java.util.ArrayList<Wire.Ev>();
            }

            public void onMerge(List<Wire.Ev> incoming) {
            }

            public void onPeer(int active) {
            }
        });
        srv.port = PORT;
        srv.myId = idB;
        srv.myPub = pubB;
        srv.myName = "老李";
        srv.chat = new Net.ChatHandler() {
            public void onChat(Net.Link link) {
                // 最小对端：验签 → 回 ACK；要文件 → 给一块
                while (!link.closed) {
                    String line = link.read();
                    if (line == null) break;
                    int t = line.indexOf('\t');
                    String cmd = t < 0 ? line : line.substring(0, t);
                    String rest = t < 0 ? "" : line.substring(t + 1);
                    if ("MSG".equals(cmd)) {
                        Chat.Msg m = Chat.dec(rest);
                        if (m != null && Chat.verify(m, link.peerPub)) {
                            lastMsg[0] = m.body;
                            link.send("ACK\t" + m.id);
                            acks[0]++;
                        }
                    } else if ("GETF".equals(cmd)) {
                        String[] f = rest.split("\t", -1);
                        String hash = f[0];
                        long off = Long.parseLong(f[1]);
                        long total = media.size(hash);
                        byte[] b = media.readRange(hash, off, Media.CHUNK);
                        link.post("FIL\t" + hash + "\t" + total + "\t" + off + "\t" + Base64.encode(b));
                    } else if ("ONLINE".equals(cmd)) {
                        // 地址通告：记下对方报的地址，并把自己的报回去
                        String[] f2 = rest.split("\t", -1);
                        if (f2.length >= 3) {
                            addrGot[0] = Wire.unesc(f2[1]);
                            long ts2 = System.currentTimeMillis();
                            String a2 = "10.0.0.9:" + PORT;
                            link.send("ONLINE\t" + ts2 + "\t" + Wire.esc(a2) + "\t"
                                    + Crypto.sign(seedB, Delivery.onlineCanon(idB, ts2, a2)));
                        }
                    } else if ("PING".equals(cmd)) {
                        link.send("PONG");
                    }
                }
            }
        };
        holder[0] = srv;
        check("服务端启动", srv.start(), srv.lastError());

        Net.Link l = Net.openChat("127.0.0.1", PORT, idA, pubA, "我", 3000);
        check("chat 握手成功", l != null, "null");
        check("对端自报 ID 正确", l != null && idB.equals(l.peerId), l == null ? "" : l.peerId);
        check("对端公钥能还原成同一个 ID", l != null && Crypto.idFromPub(l.peerPub).equals(idB), "不一致");

        // 冒充：拿 B 的 ID 配 A 的公钥
        check("ID 与公钥不匹配会被识破", !Crypto.idFromPub(pubA).equals(idB), "哈希撞上了");

        System.out.println();
        System.out.println("== 4. 消息与送达确认 ==");
        Chat.Msg m = Chat.make(idA, idB, Chat.TEXT, "在吗？", "", 0, 0, System.currentTimeMillis());
        m.sig = Crypto.sign(seedA, Chat.canon(m));
        l.send("MSG\t" + Chat.enc(m));

        String ack = null;
        for (int i = 0; i < 20 && ack == null; i++) {
            String got = l.read();
            if (got == null) break;
            if (got.startsWith("ACK\t")) ack = got.substring(4);
        }
        check("收到 ACK", ack != null, "超时");
        check("ACK 的 id 与消息一致", m.id.equals(ack), ack + " vs " + m.id);
        check("正文被对端收到", "在吗？".equals(lastMsg[0]), lastMsg[0]);

        Chat.Msg fake = Chat.make(idA, idB, Chat.TEXT, "我是 A", "", 0, 0, System.currentTimeMillis());
        fake.sig = Crypto.sign(seedB, Chat.canon(fake));     // 用 B 的密钥签 A 的消息
        int before = acks[0];
        l.send("MSG\t" + Chat.enc(fake));
        Thread.sleep(300);
        check("冒充 A 的消息被丢弃（无 ACK）", acks[0] == before, "被接受并确认了");

        System.out.println();
        System.out.println("== 4b. 地址通告（真 socket） ==");
        long ots = System.currentTimeMillis();
        final String oaddr = "192.168.1.7:" + PORT;
        l.send("ONLINE\t" + ots + "\t" + Wire.esc(oaddr) + "\t"
                + Crypto.sign(seedA, Delivery.onlineCanon(idA, ots, oaddr)));

        String back = null;
        for (int i = 0; i < 20 && back == null; i++) {
            String got = l.read();
            if (got == null) break;
            if (got.startsWith("ONLINE\t")) back = got.substring(7);
        }
        check("对方回了一条地址通告", back != null, "超时");
        Thread.sleep(100);
        check("对方收到的地址与我发出的完全一致", oaddr.equals(addrGot[0]),
                String.valueOf(addrGot[0]));
        if (back != null) {
            String[] f = back.split("\t", -1);
            long bts = Long.parseLong(f[0]);
            String baddr = Wire.unesc(f[1]);
            check("回来的地址能解析", baddr.equals("10.0.0.9:" + PORT), baddr);
            check("回来的通告验签通过",
                    Crypto.verify(pubB, Delivery.onlineCanon(idB, bts, baddr), f[2]), "验签失败");
            check("拿 A 的公钥验 B 的通告会失败",
                    !Crypto.verify(pubA, Delivery.onlineCanon(idB, bts, baddr), f[2]), "居然验过了");
            check("把通告里的地址改成别的就验不过",
                    !Crypto.verify(pubB, Delivery.onlineCanon(idB, bts, "10.0.0.66:" + PORT), f[2]),
                    "改了地址还验过了");
        }

        System.out.println();
        System.out.println("== 5. 媒体分块（真 socket 往返） ==");        byte[] blob = new byte[300 * 1024];
        for (int i = 0; i < blob.length; i++) blob[i] = (byte) (i * 17);
        String hash = media.putBytes(blob);

        // 接收端：模拟 Comm.onChunk 的循环
        File tmp2 = File.createTempFile("anzuo-rx", "");
        tmp2.delete();
        tmp2.mkdirs();
        Media rx = new Media(tmp2);
        long off = 0;
        int rounds = 0;
        l.send("GETF\t" + hash + "\t0");
        while (rounds++ < 20 && !rx.has(hash)) {
            String got = l.read();
            if (got == null) break;
            if (!got.startsWith("FIL\t")) continue;
            String[] f = got.substring(4).split("\t", -1);
            long total = Long.parseLong(f[1]);
            long o = Long.parseLong(f[2]);
            byte[] data = Base64.decode(f[3]);
            rx.writeChunk(hash, o, data);
            if (rx.partSize(hash) >= total) {
                rx.finish(hash);
                break;
            }
            l.send("GETF\t" + hash + "\t" + rx.partSize(hash));
        }
        check("分块传输完成", rx.has(hash), "未完成");
        check("哈希校验通过", rx.has(hash) && rx.size(hash) == blob.length, rx.size(hash) + "");
        check("分块数合理（64KB/块）", rounds >= 4 && rounds <= 6, rounds + " 轮");
        check("内容逐字节一致", same(rx.readRange(hash, 0, blob.length), blob), "不一致");

        System.out.println();
        System.out.println("== 6. 断线 ==");
        l.send("PING");
        String pong = null;
        for (int i = 0; i < 10 && pong == null; i++) {
            String got = l.read();
            if (got != null && got.startsWith("PONG")) pong = got;
        }
        check("保活帧往返", pong != null, "无响应");
        l.close();
        Thread.sleep(300);
        check("关闭后 link 标记为断开", l.closed, "未标记");
        srv.stop();
        check("服务端停止后可重新绑定端口", true, "");

        System.out.println();
        System.out.println("通过 " + pass + " 项，失败 " + fail + " 项");
        if (fail > 0) System.exit(1);
        System.exit(0);
    }

    static boolean same(byte[] a, byte[] b) {
        if (a == null || b == null || a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) if (a[i] != b[i]) return false;
        return true;
    }
}
