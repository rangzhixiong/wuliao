import com.anzuo.app.*;

import java.io.File;
import java.io.FileWriter;
import java.util.ArrayList;
import java.util.List;

/**
 * 多地址候选（D72）的单测。
 *
 * 背景：之前 Friend 只有一个 addr，「不在一个局域网就聊不了」的根因就是它——
 * 双方手里只有对方的内网 v4，跨网段拨不通，ONLINE 通告也永远传不过去（死锁）。
 * 这里测的是修复的底座：地址不丢、按优先级排、跨重启还在、老文件兼容。
 */
public class AddrTest {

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

    static File freshRoot() {
        File root = new File(System.getProperty("java.io.tmpdir"), "anzuo-addr-" + System.nanoTime());
        root.mkdirs();
        new File(root, "msg").mkdirs();
        return root;
    }

    static void write(File f, String s) throws Exception {
        FileWriter w = new FileWriter(f);
        w.write(s);
        w.close();
    }

    public static void main(String[] args) throws Exception {
        String me = "me000000000000000000000000000000000001";
        String peer = "peer0000000000000000000000000000000002";

        System.out.println("== 1. syncAddrs：addr 永远第一，去重 ==");
        Chat.Friend f = new Chat.Friend();
        f.addr = "192.168.1.9:47821";
        f.addrs.add("192.168.1.9:47821");   // 重复
        f.addrs.add("2001:db8:8207::1:47821");
        int n = f.syncAddrs();
        check("两个地址", n == 2, n + "");
        check("主地址排第一", f.addrs.get(0).equals("192.168.1.9:47821"), f.addrs.get(0));

        System.out.println("== 2. 落盘 + 重开（第 12 列） ==");
        File root = freshRoot();
        MsgStore st = new MsgStore(root, me);
        Chat.Friend fr = new Chat.Friend();
        fr.id = peer;
        fr.name = "老李";
        fr.pub = "PUB";
        fr.addr = "192.168.1.9:47821";
        fr.addrs.add("192.168.1.9:47821");
        fr.addrs.add("2001:db8:8207::1:47821");
        st.upsert(fr);
        st.mergeAddrs(peer, java.util.Arrays.asList("10.0.0.5:47821"));

        MsgStore re = new MsgStore(root, me);
        Chat.Friend back = re.friend(peer);
        check("重开后还在", back != null, "丢了");
        check("三个候选都还在", back != null && back.addrs.size() == 3,
                back == null ? "-" : back.addrs.size() + " " + back.addrs);
        check("主地址仍是最近记的那个", back != null && "192.168.1.9:47821".equals(back.addr), back == null ? "" : back.addr);
        check("v6 也在", back != null && back.addrs.contains("2001:db8:8207::1:47821"), "");

        System.out.println("== 3. 老文件（11 列，无第 12 列）兼容 ==");
        File root2 = freshRoot();
        String old = "old000000000000000000000000000000000003";
        // 8 列（头像前的老格式）也要能读：这里用 11 列 + 缺第 12 列
        StringBuilder line = new StringBuilder();
        line.append(Wire.esc(old)).append("\t").append(Wire.esc("老王")).append("\t").append(Wire.esc("PUB"))
            .append("\t").append(Wire.esc("192.168.2.9:47821")).append("\t").append(500).append("\t").append(0)
            .append("\t").append(Wire.esc("备注"))
            .append("\t").append(0)          // rx
            .append("\t")                    // avatar 空
            .append("\t").append(0)          // avatarTs
            .append("\t").append(0);         // avatarSize
        write(new File(root2, "friends.txt"), line.toString() + "\n");
        MsgStore m2 = new MsgStore(root2, me);
        Chat.Friend of = m2.friend(old);
        check("老记录读得出来", of != null, "读不到");
        check("老记录只有 addr 一个候选", of != null && of.addrs.size() == 1, of == null ? "-" : of.addrs.size() + "");
        check("候选 = addr", of != null && of.addrs.contains("192.168.2.9:47821"), "");

        System.out.println("== 4. 收敛时地址并集 ==");
        File root3 = freshRoot();
        String pubC = "PUB-C";
        String idA = "aaaa000000000000000000000000000000000004";
        String idB = "bbbb000000000000000000000000000000000005";
        // 两条同 pub 的记录，各带不同地址；收敛后应并集
        write(new File(root3, "friends.txt"),
                Wire.esc(idA) + "\t" + Wire.esc("小明") + "\t" + Wire.esc(pubC) + "\t"
                        + Wire.esc("192.168.1.9:47821") + "\t" + 1000 + "\t0\t\t0\t\t0\t0\t"
                        + Wire.esc("2001:db8:8207::9:47821") + "\n"
                        + Wire.esc(idB) + "\t" + Wire.esc("小明") + "\t" + Wire.esc(pubC) + "\t"
                        + Wire.esc("10.0.0.5:47821") + "\t" + 2000 + "\t0\t\t0\t\t0\t0\t\n");
        MsgStore m3 = new MsgStore(root3, me);
        Chat.Friend keep = m3.friend(idB);
        check("收敛后还在", keep != null, "没了");
        check("地址并集（3 个）", keep != null && keep.addrs.size() == 3,
                keep == null ? "-" : keep.addrs.size() + " " + keep.addrs);
        check("v6 地址没被丢掉", keep != null && keep.addrs.contains("2001:db8:8207::9:47821"), "");

        System.out.println();
        System.out.println(pass + " 项通过，" + fail + " 项失败");
        if (fail > 0) System.exit(1);
    }
}
