import pcnode.Crypto;
import pcnode.Net;

/**
 * 桥二进制透传的端到端自测。
 *
 * 起一台本地桥节点 S，让 A、B 两个客户端各连上去，A 用 `@RTO <B> <n>` 把一段
 * 任意字节（这里故意放入 0x00 / 0x0A / 0xFF）托桥搬给 B，检查 B 收到的
 * `@RFR <A> <n>` 是否逐字节一致。桥全程不看内容，只按长度搬。
 */
public class BinRelayTest {

    public static void main(String[] args) throws Exception {
        int port = 47899;
        byte[] seedS = Crypto.seedFromPhrase("test bridge alpha beta gamma delta");
        pcnode.Node s = new pcnode.Node(seedS, "桥S", port, "127.0.0.1");
        s.start();
        Thread.sleep(600);
        System.out.println("[test] 桥 ID = " + s.id() + " relayReady=" + s.relayReady());
        if (!s.relayReady()) throw new RuntimeException("桥没进入 relayReady");

        byte[] seedA = Crypto.seedFromPhrase("test client aaa one two three four");
        byte[] seedB = Crypto.seedFromPhrase("test client bbb five six seven eight");
        String pubA = Crypto.pubB64(seedA), pubB = Crypto.pubB64(seedB);
        String idA = Crypto.accountId(seedA), idB = Crypto.accountId(seedB);

        Net.Link la = connect(port, idA, pubA, "A");
        Net.Link lb = connect(port, idB, pubB, "B");
        System.out.println("[test] A=" + idA.substring(0, 8) + " B=" + idB.substring(0, 8)
                + " la.binRelay=" + la.binRelay + " lb.binRelay=" + lb.binRelay);
        Thread.sleep(300);

        // 构造一帧「内层直连帧」：行头 + 含 \n、0x00、0xFF 的负载
        byte[] body = new byte[5000];
        for (int i = 0; i < body.length; i++) body[i] = (byte) (i * 37 + (i % 3 == 0 ? 0x0A : 0));
        body[0] = 0x00;
        body[1] = (byte) 0xFF;
        String innerHead = "@VFR 42 640x360 " + body.length;
        byte[] inner = join((innerHead + "\n").getBytes("UTF-8"), body);

        // A → 桥：@RTO <B> <n>\n<n 字节>
        boolean sent = la.sendBin("@RTO " + idB, inner);
        System.out.println("[test] A sendBin(RTO)=" + sent + " n=" + inner.length);

        // B 侧读：可能是 ONLINE/其它帧，跳过直到拿到 @RFR
        long deadline = System.currentTimeMillis() + 5000;
        byte[] got = null;
        String from = null;
        while (System.currentTimeMillis() < deadline) {
            String line = lb.read();
            if (line == null) break;
            if (line.isEmpty()) continue;
            if (line.startsWith("@RFR")) {
                String[] f = line.split(" ");
                from = f[1];
                int n = Integer.parseInt(f[2]);
                got = lb.readChunk(n);
                break;
            }
            System.out.println("[test] B 跳过一帧: " + (line.length() > 40 ? line.substring(0, 40) : line));
        }
        if (got == null) throw new RuntimeException("B 没收到 @RFR");
        System.out.println("[test] B 收到 from=" + from.substring(0, 8) + " len=" + got.length);
        if (!idA.equals(from)) throw new RuntimeException("from 不对");
        if (got.length != inner.length) throw new RuntimeException("长度不一致 " + got.length + " vs " + inner.length);
        for (int i = 0; i < got.length; i++) {
            if (got[i] != inner[i]) throw new RuntimeException("第 " + i + " 字节不一致");
        }
        // 内层帧也核对一遍：B 应当能拆出行头
        String headBack = new String(got, 0, innerHead.length(), "UTF-8");
        System.out.println("[test] 内层行头 = " + headBack);
        System.out.println("[test] 桥累计转发字节 = " + s.relayBytes());
        System.out.println("[test] 通过：二进制桥转发逐字节一致");
        la.close();
        lb.close();
        System.exit(0);
    }

    private static Net.Link connect(int port, String id, String pub, String name) {
        Net.Open o = Net.openChat2("127.0.0.1", port, id, pub, name, 5000);
        if (o.link == null) throw new RuntimeException("连不上：" + o.reason);
        new Thread(new Runnable() {
            public void run() { }
        }).start();
        return o.link;
    }

    private static byte[] join(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
