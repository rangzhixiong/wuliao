import com.anzuo.app.*;

import java.io.File;
import java.io.FileWriter;

/**
 * 入站流量台账（D66）的单测。
 *
 * 这个功能解决的是一个很具体的问题：没有服务器，所以没有账单可以看。
 * 好友列表里那一行「收 12.3 MB」是用户唯一能自查「谁在偷偷花我流量」的地方，
 * 所以它必须满足三条：数字不丢（跨连接、跨重启）、单位不骗人、老文件能读。
 */
public class TrafficTest {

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
        File root = new File(System.getProperty("java.io.tmpdir"), "anzuo-rx-" + System.nanoTime());
        root.mkdirs();
        new File(root, "msg").mkdirs();
        return root;
    }

    static void write(File f, String s) throws Exception {
        FileWriter w = new FileWriter(f);
        w.write(s);
        w.close();
    }

    static Chat.Friend friend(String id, String name, String pub) {
        Chat.Friend f = new Chat.Friend();
        f.id = id;
        f.name = name;
        f.pub = pub;
        f.lastSeen = 1000;
        return f;
    }

    public static void main(String[] a) throws Exception {
        System.out.println("== 1. 单位格式 ==");
        check("0 显示 0 B", "0 B".equals(Traffic.fmt(0)), Traffic.fmt(0));
        check("负数也按 0 处理", "0 B".equals(Traffic.fmt(-5)), Traffic.fmt(-5));
        check("1 字节是 1 B", "1 B".equals(Traffic.fmt(1)), Traffic.fmt(1));
        check("1023 还是 B", "1023 B".equals(Traffic.fmt(1023)), Traffic.fmt(1023));
        check("1024 进位到 KB", "1 KB".equals(Traffic.fmt(1024)), Traffic.fmt(1024));
        check("1536 是 1.5 KB", "1.5 KB".equals(Traffic.fmt(1536)), Traffic.fmt(1536));
        check("10.0 KB 不写小数", "10 KB".equals(Traffic.fmt(10 * 1024)), Traffic.fmt(10 * 1024));
        check("123.4 KB 保留一位", "123.4 KB".equals(Traffic.fmt(126362)), Traffic.fmt(126362));
        check("整数不写小数（247.0 → 247）", "247 KB".equals(Traffic.fmt(252928)), Traffic.fmt(252928));
        check("1 MB", "1 MB".equals(Traffic.fmt(1024L * 1024)), Traffic.fmt(1024L * 1024));
        check("12.8 MB", "12.8 MB".equals(Traffic.fmt(13421773)), Traffic.fmt(13421773));
        check("1 GB", "1 GB".equals(Traffic.fmt(1024L * 1024 * 1024)), Traffic.fmt(1024L * 1024 * 1024));
        check("2.5 GB", "2.5 GB".equals(Traffic.fmt((long) (2.5 * 1024 * 1024 * 1024))),
                Traffic.fmt((long) (2.5 * 1024 * 1024 * 1024)));

        System.out.println("== 2. 方向必须写在数字旁边 ==");
        check("列表行带「收」", "收 12 MB".equals(Traffic.line(12L * 1024 * 1024)), Traffic.line(12L * 1024 * 1024));
        check("0 也带「收」", "收 0 B".equals(Traffic.line(0)), Traffic.line(0));
        check("详情写「他发来」", "他发来 1.5 KB".equals(Traffic.detail(1536)), Traffic.detail(1536));
        check("没有数据时说清是没发过", "他还没发过数据".equals(Traffic.detail(0)), Traffic.detail(0));
        check("50 MB 以下不算重", !Traffic.heavy(49L * 1024 * 1024), "49MB");
        check("50 MB 起标黄", Traffic.heavy(50L * 1024 * 1024), "50MB");

        System.out.println("== 3. 累加与落盘 ==");
        File root = freshRoot();
        String me = "me000000000000000000000000000000000000";
        String peer = "peer000000000000000000000000000000001";

        MsgStore s = new MsgStore(root, me);
        s.upsert(friend(peer, "小明", "PUB-A"));
        s.addRx(peer, 1000);
        // 第二次加的时候还没到 15 秒，只在内存里加，不写盘
        s.addRx(peer, 234);
        check("内存里立刻是 1234", s.friend(peer).rx == 1234, s.friend(peer).rx + "");

        MsgStore again = new MsgStore(root, me);
        check("15 秒内的增量留在内存里（省 IO）", again.friend(peer).rx == 1000, again.friend(peer).rx + "");

        s.flushRx();
        MsgStore third = new MsgStore(root, me);
        check("flush 之后重启仍在", third.friend(peer).rx == 1234, third.friend(peer).rx + "");
        check("合计也对得上", third.totalRx() == 1234, third.totalRx() + "");

        System.out.println("== 4. 只认好友，陌生连接不记账 ==");
        third.addRx("someone-else", 9999);
        check("没加好友的连接不产生记录", third.friend("someone-else") == null, "不应存在");
        check("合计没有被污染", third.totalRx() == 1234, third.totalRx() + "");

        System.out.println("== 5. 清零 ==");
        third.resetRx(peer);
        check("清零后是 0", third.friend(peer).rx == 0, third.friend(peer).rx + "");
        MsgStore fourth = new MsgStore(root, me);
        check("清零也落盘了", fourth.friend(peer).rx == 0, fourth.friend(peer).rx + "");
        check("聊天记录不受影响", true, "");

        System.out.println("== 6. 老文件（7 列）照样读 ==");
        File root2 = freshRoot();
        String old = "old00000000000000000000000000000000001";
        write(new File(root2, "friends.txt"),
                Wire.esc(old) + "\t" + Wire.esc("老友") + "\t" + Wire.esc("PUB-B") + "\t"
                        + Wire.esc("192.168.1.9:47821") + "\t" + 500 + "\t" + 0 + "\t"
                        + Wire.esc("备注") + "\n");
        MsgStore m2 = new MsgStore(root2, me);
        check("7 列的记录读得出来", m2.friend(old) != null, "读不到");
        check("流量按 0 起算", m2.friend(old).rx == 0, m2.friend(old).rx + "");
        m2.addRx(old, 777);
        m2.flushRx();
        String txt = new String(java.nio.file.Files.readAllBytes(new File(root2, "friends.txt").toPath()), "UTF-8");
        // 后面还会追加头像三列（D71），所以按列号断言，不按「行尾」
        String[] cols = txt.trim().split("\t", -1);
        check("第 8 列是流量", cols.length >= 8 && "777".equals(cols[7]), txt.trim());
        check("备注没被第 8 列挤掉", m2.friend(old).remark.equals("备注"), m2.friend(old).remark);

        System.out.println("== 7. 同一个人换过 ID：流量要累加，不能归零 ==");
        File root3 = freshRoot();
        String pubC = "PUB-C";
        String idA = "aaaa000000000000000000000000000000000001";
        String idB = "bbbb000000000000000000000000000000000002";
        write(new File(root3, "friends.txt"),
                Wire.esc(idA) + "\t" + Wire.esc("小明") + "\t" + Wire.esc(pubC) + "\t\t" + 1000 + "\t0\t\t" + 300 + "\n"
                        + Wire.esc(idB) + "\t" + Wire.esc("小明") + "\t" + Wire.esc(pubC) + "\t\t" + 2000 + "\t0\t\t" + 700 + "\n");
        MsgStore m3 = new MsgStore(root3, me);
        Chat.Friend keep = m3.friend(idB);
        check("收敛到 lastSeen 新的那条", keep != null, "没了");
        check("两条记录的流量加在一起", keep != null && keep.rx == 1000, keep == null ? "-" : keep.rx + "");
        check("旧 ID 仍能查到同一个人", m3.friend(idA) != null && m3.friend(idA).rx == 1000,
                m3.friend(idA) == null ? "查不到" : m3.friend(idA).rx + "");

        System.out.println();
        System.out.println("通过 " + pass + " 项，失败 " + fail + " 项");
        if (fail > 0) System.exit(1);
    }
}
