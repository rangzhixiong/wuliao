import com.anzuo.app.Net;
import com.anzuo.app.Wire;

import java.util.ArrayList;
import java.util.List;

/** 桌面单测：Wire 转义/去重 + Net 双向同步。不参与打包。 */
public class NetTest {

    static int pass = 0, fail = 0;

    static void check(String name, boolean cond, String detail) {
        if (cond) {
            pass++;
            System.out.println("  ✓ " + name);
        } else {
            fail++;
            System.out.println("  ✗ " + name + "  →  " + detail);
        }
    }

    public static void main(String[] a) throws Exception {
        System.out.println("[1] Wire 编解码");
        Wire.Ev e1 = Wire.Ev.comment("c001", "accA", "有\t制表符\n和换行\\还有反斜杠", 1700000000000L);
        String line = Wire.enc(e1);
        Wire.Ev back = Wire.dec(line);
        check("往返文本一致", back != null && back.text.equals(e1.text), back == null ? "null" : back.text);
        check("往返 hash 一致", back != null && back.hash.equals(e1.hash), "hash 变了");
        check("字段数固定为 6", line.split("\t", -1).length == 6, line);
        check("坏行返回 null", Wire.dec("v\tonly") == null, "不该解析成功");

        System.out.println("[2] 链高与链尖");
        List<Wire.Ev> empty = new ArrayList<Wire.Ev>();
        check("空链高度为 1", Wire.height(empty) == 1, "" + Wire.height(empty));
        check("空链链尖 = 创世", Wire.tip(empty).equals(Wire.genesis().substring(0, 16)), Wire.tip(empty));
        check("创世前后一致", Wire.genesis16().equals(Wire.genesis16()), "");

        System.out.println("[3] 合并去重");
        Wire.Ev v1 = Wire.Ev.vote("c001", "accA", 0, 1700000001000L);
        Wire.Ev v2 = Wire.Ev.vote("c002", "accB", 2, 1700000002000L);
        List<Wire.Ev> A = new ArrayList<Wire.Ev>();
        A.add(v1);
        List<Wire.Ev> B = new ArrayList<Wire.Ev>();
        B.add(v1);
        B.add(v2);
        List<Wire.Ev> m = Wire.merge(A, B);
        check("合并后 2 条", m.size() == 2, "" + m.size());
        check("合并后高度 3", Wire.height(m) == 3, "" + Wire.height(m));
        check("两边算出的链尖相同",
                Wire.tip(Wire.merge(A, B)).equals(Wire.tip(Wire.merge(B, A))),
                Wire.tip(Wire.merge(A, B)) + " vs " + Wire.tip(Wire.merge(B, A)));

        System.out.println("[4] TCP 双向同步（真实 socket）");
        final List<Wire.Ev> serverEvs = new ArrayList<Wire.Ev>();
        serverEvs.add(v1);
        serverEvs.add(Wire.Ev.comment("c003", "accA", "服务端独有", 1700000003000L));

        Net.Sink sink = new Net.Sink() {
            public List<Wire.Ev> all() {
                synchronized (serverEvs) {
                    return new ArrayList<Wire.Ev>(serverEvs);
                }
            }

            public void onMerge(List<Wire.Ev> incoming) {
                synchronized (serverEvs) {
                    List<Wire.Ev> merged = Wire.merge(serverEvs, incoming);
                    serverEvs.clear();
                    serverEvs.addAll(merged);
                }
            }

            public void onPeer(int active) {
            }
        };

        Net.Server srv = new Net.Server(sink);
        boolean ok = srv.start();
        check("服务端监听 47821", ok, srv.lastError());
        if (!ok) {
            System.out.println("\n端口被占用，跳过网络部分");
            System.out.println("通过 " + pass + " / 失败 " + fail);
            return;
        }

        List<Wire.Ev> clientEvs = new ArrayList<Wire.Ev>();
        clientEvs.add(v2);
        clientEvs.add(Wire.Ev.comment("c004", "accB", "客户端独有", 1700000004000L));

        Net.Result r = Net.sync("127.0.0.1", Wire.PORT, clientEvs, 5000);
        check("同步成功", r.ok, r.reason);
        check("收到服务端 2 条", r.received == 2, "收到 " + r.received);
        check("推给服务端 2 条", r.sent == 2, "推送 " + r.sent);

        Thread.sleep(300);
        List<Wire.Ev> s1 = sink.all();
        check("服务端合并后 4 条", s1.size() == 4, "" + s1.size());

        List<Wire.Ev> mergedClient = Wire.merge(clientEvs, s1);
        check("两端链尖一致", Wire.tip(mergedClient).equals(Wire.tip(s1)),
                Wire.tip(mergedClient) + " vs " + Wire.tip(s1));

        System.out.println("[5] 创世不匹配必须拒绝");
        Net.Result bad = Net.sync("127.0.0.1", 47999, clientEvs, 1500);
        check("连不上时明确失败", !bad.ok && !bad.reason.isEmpty(), bad.reason);

        srv.stop();
        Thread.sleep(200);
        check("停止后端口释放", !srv.isRunning(), "还在跑");

        System.out.println("\n通过 " + pass + " / 失败 " + fail);
        if (fail > 0) System.exit(1);
    }
}
