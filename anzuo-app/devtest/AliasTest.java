import com.anzuo.app.*;

import java.io.File;
import java.io.FileWriter;
import java.util.List;

/**
 * 好友表收敛的单测：一个好友长出三条记录时，打开应用之后必须只剩一条。
 *
 * 场景不是编的：账号 ID = 公钥的哈希，派生路径变过一次、或者某次 KeyPair
 * 生成失败走了备用分支，同一个人就会算出不同的 ID，于是好友表里越攒越多。
 * 公钥不变，所以按公钥认人。
 */
public class AliasTest {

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
        File root = new File(System.getProperty("java.io.tmpdir"), "anzuo-alias-" + System.nanoTime());
        root.mkdirs();
        new File(root, "msg").mkdirs();
        return root;
    }

    static void write(File f, String s) throws Exception {
        FileWriter w = new FileWriter(f);
        w.write(s);
        w.close();
    }

    static String line(String id, String name, String pub, String addr, long seen, String remark) {
        return Wire.esc(id) + "\t" + Wire.esc(name) + "\t" + Wire.esc(pub) + "\t"
                + Wire.esc(addr) + "\t" + seen + "\t" + 0 + "\t" + Wire.esc(remark) + "\n";
    }

    public static void main(String[] a) throws Exception {
        byte[] seed = new byte[32];
        for (int i = 0; i < 32; i++) seed[i] = (byte) (i * 7 + 3);
        String me = Crypto.accountId(seed);

        String pub = "SAME-PUBLIC-KEY";
        String idOld = "aaaa000000000000000000000000000000000001";
        String idMid = "bbbb000000000000000000000000000000000002";
        String idNew = "cccc000000000000000000000000000000000003";

        System.out.println("== 1. 三条同公钥记录收敛成一条 ==");
        File root = freshRoot();
        write(new File(root, "friends.txt"),
                line(idOld, "小明", pub, "192.168.1.5:47821", 1000, "老明")
                        + line(idMid, "小明", pub, "", 2000, "")
                        + line(idNew, "小明", pub, "192.168.1.9:47821", 3000, ""));

        // 三条各自有一段会话，合并后一条都不能丢
        write(new File(new File(root, "msg"), idOld + ".jsonl"),
                Chat.enc(Chat.make(me, idOld, Chat.TEXT, "第一条", "", 0, 0, 1000)) + "\n");
        write(new File(new File(root, "msg"), idMid + ".jsonl"),
                Chat.enc(Chat.make(me, idMid, Chat.TEXT, "第二条", "", 0, 0, 2000)) + "\n");
        write(new File(new File(root, "msg"), idNew + ".jsonl"),
                Chat.enc(Chat.make(me, idNew, Chat.TEXT, "第三条", "", 0, 0, 3000)) + "\n");

        MsgStore st = new MsgStore(root, me);
        List<Chat.Friend> fs = st.friends();
        check("只剩 1 个好友", fs.size() == 1, fs.size() + " 个");
        String keep = fs.isEmpty() ? "" : fs.get(0).id;
        check("留下的是最近见过的那条", idNew.equals(keep), keep);
        check("备注没丢", fs.isEmpty() ? false : "老明".equals(fs.get(0).remark),
                fs.isEmpty() ? "无" : fs.get(0).remark);
        check("地址取到了有值的那条", fs.isEmpty() ? false : "192.168.1.9:47821".equals(fs.get(0).addr),
                fs.isEmpty() ? "无" : fs.get(0).addr);

        List<Chat.Msg> msgs = st.list(idNew);
        check("三段会话合并成 3 条", msgs.size() == 3, msgs.size() + " 条");
        check("按时间排好序", msgs.size() == 3 && msgs.get(0).ts == 1000 && msgs.get(2).ts == 3000,
                msgs.isEmpty() ? "空" : msgs.get(0).ts + ".." + msgs.get(msgs.size() - 1).ts);

        check("旧 ID 现在指向主 ID", idNew.equals(st.mainId(idOld)), st.mainId(idOld));
        check("旧 ID 也能查到好友", st.friend(idOld) != null, "null");
        check("旧 ID 的会话读得到", st.list(idOld).size() == 3, st.list(idOld).size() + "");

        System.out.println();
        System.out.println("== 2. 别名是持久的 ==");
        MsgStore st2 = new MsgStore(root, me);
        check("重启后还是 1 个好友", st2.friends().size() == 1, st2.friends().size() + " 个");
        check("重启后别名还在", idNew.equals(st2.mainId(idMid)), st2.mainId(idMid));

        System.out.println();
        System.out.println("== 3. 再连上旧 ID 不会长出新好友 ==");
        Chat.Friend again = new Chat.Friend();
        again.id = idOld;
        again.pub = pub;
        again.name = "小明";
        again.lastSeen = 4000;
        st2.upsert(again);
        check("好友数没变", st2.friends().size() == 1, st2.friends().size() + " 个");
        check("落到主 ID 上", st2.friend(idOld) != null && st2.friend(idOld).id.equals(idNew),
                st2.friend(idOld) == null ? "null" : st2.friend(idOld).id);

        System.out.println();
        System.out.println("== 4. 不同公钥不会被误合并 ==");
        File root2 = freshRoot();
        String idA = "dddd000000000000000000000000000000000004";
        String idB = "eeee000000000000000000000000000000000005";
        write(new File(root2, "friends.txt"),
                line(idA, "甲", "PUB-A", "", 1000, "")
                        + line(idB, "乙", "PUB-B", "", 2000, ""));
        MsgStore st3 = new MsgStore(root2, me);
        check("两个人还是两个", st3.friends().size() == 2, st3.friends().size() + " 个");

        System.out.println();
        System.out.println("== 5. 没有公钥时不猜 ==");
        File root3 = freshRoot();
        String idC = "ffff000000000000000000000000000000000006";
        String idD = "1111000000000000000000000000000000000007";
        write(new File(root3, "friends.txt"),
                line(idC, "丙", "", "", 1000, "")
                        + line(idD, "丁", "", "", 2000, ""));
        MsgStore st4 = new MsgStore(root3, me);
        check("没有公钥就各自保留", st4.friends().size() == 2, st4.friends().size() + " 个");

        System.out.println();
        System.out.println("== 6. 删除好友 ==");
        boolean ok = st2.removeFriend(idNew);
        check("删除返回成功", ok, "false");
        check("好友没了", st2.friends().isEmpty(), st2.friends().size() + " 个");
        check("会话没了", st2.list(idNew).isEmpty(), st2.list(idNew).size() + " 条");
        check("别名也清了", st2.mainId(idOld).equals(idOld), st2.mainId(idOld));
        check("删不存在的返回 false", !st2.removeFriend("nobody"), "true");

        System.out.println();
        System.out.println("== 7. ID 首尾空白不会长出假好友 ==");
        File root4 = freshRoot();
        write(new File(root4, "friends.txt"),
                Wire.esc(idA) + "\t" + Wire.esc("甲") + "\t\t\t1000\t0\t\n");
        MsgStore st5 = new MsgStore(root4, me);
        check("正常读入", st5.friends().size() == 1, st5.friends().size() + " 个");
        Chat.Friend pad = new Chat.Friend();
        pad.id = "  " + idA + "  ";
        pad.pub = "";
        st5.upsert(pad);
        check("带空白的同一个 ID 不新增", st5.friends().size() == 1, st5.friends().size() + " 个");

        System.out.println();
        System.out.println("== 8. 没有公钥的重复记录（扫了码但没连上）==");
        // 现实里的样子：对方账号 ID 变过一次，我扫了两次码，两次都没当场连上，
        // 于是留下两条 pub 为空的记录 —— 消息页就是两个同名对话框。
        File root5 = freshRoot();
        String addr = "192.168.1.9:47821";
        write(new File(root5, "friends.txt"),
                line("old-id-1", "小明", "", addr, 1000, "")
                        + line("old-id-2", "小明", "", addr, 2000, ""));
        MsgStore st6 = new MsgStore(root5, me);
        check("同地址的两条合成一条", st6.friends().size() == 1, st6.friends().size() + " 个");

        // 一个空一个有公钥：合并之后公钥必须留下，否则以后验签全废
        File root6 = freshRoot();
        write(new File(root6, "friends.txt"),
                line("id-x", "小明", "", addr, 3000, "")
                        + line("id-y", "小明", "PUB-XYZ", addr, 1000, ""));
        MsgStore st7 = new MsgStore(root6, me);
        check("空公钥的并进有公钥的那条", st7.friends().size() == 1, st7.friends().size() + " 个");
        check("公钥没丢", st7.friends().size() == 1
                        && "PUB-XYZ".equals(st7.friends().get(0).pub),
                st7.friends().isEmpty() ? "空" : st7.friends().get(0).pub);

        // 地址不同：可能是两个真的不同的人（或同一台机器上的两个实例），不合并
        File root7 = freshRoot();
        write(new File(root7, "friends.txt"),
                line("id-p", "小明", "", "192.168.1.9:47821", 1000, "")
                        + line("id-q", "小明", "", "192.168.1.10:47821", 2000, ""));
        MsgStore st8 = new MsgStore(root7, me);
        check("地址不同不合并", st8.friends().size() == 2, st8.friends().size() + " 个");

        // 没有地址：宁可多一条，也不要把两个同名人揉成一个
        File root8 = freshRoot();
        write(new File(root8, "friends.txt"),
                line("id-m", "小明", "", "", 1000, "")
                        + line("id-n", "小明", "", "", 2000, ""));
        MsgStore st9 = new MsgStore(root8, me);
        check("没有地址的不猜（保留两条）", st9.friends().size() == 2, st9.friends().size() + " 个");

        System.out.println();
        System.out.println("== 9. 同名同址弱归并（换设备建了新号）==");
        // Noby 重装时没走恢复、建了新号：公钥和 ID 都变了，但名字还是 Noby、地址还是那台机器
        File root9 = freshRoot();
        String nobyOld = "aaaa0000000000000000000000000000000000aa";
        String nobyNew = "bbbb0000000000000000000000000000000000bb";
        write(new File(root9, "friends.txt"),
                line(nobyOld, "Noby", "OLD-PUB", addr, 1000, ""));
        MsgStore stN = new MsgStore(root9, me);
        Chat.Friend twin = stN.findTwinByNameAddr(nobyNew, "Noby", addr);
        check("同名同址能认出是同一个人", twin != null && nobyOld.equals(twin.id),
                twin == null ? "null" : twin.id);
        Chat.Friend none = stN.findTwinByNameAddr(nobyNew, "Noby", "192.168.9.9:47821");
        check("地址对不上就不认", none == null, none == null ? "null" : none.id);
        Chat.Friend none2 = stN.findTwinByNameAddr(nobyNew, "别人", addr);
        check("名字对不上就不认", none2 == null, none2 == null ? "null" : none2.id);

        System.out.println();
        System.out.println("== 10. 手动合并两个同名好友 ==");
        File rootA = freshRoot();
        // 两个 Noby 地址不同（换网络之后地址变了），collapse 的按地址弱归并合不了，
        // 公钥也不同（换设备建了新号）——只有人能判定这俩是同一个，需要手动合并
        write(new File(rootA, "friends.txt"),
                line(nobyOld, "Noby", "OLD-PUB", "192.168.1.5:47821", 1000, "")
                        + line(nobyNew, "Noby", "NEW-PUB", "192.168.2.9:47821", 2000, ""));
        write(new File(new File(rootA, "msg"), nobyOld + ".jsonl"),
                Chat.enc(Chat.make(me, nobyOld, Chat.TEXT, "旧消息", "", 0, 0, 1000)) + "\n");
        write(new File(new File(rootA, "msg"), nobyNew + ".jsonl"),
                Chat.enc(Chat.make(me, nobyNew, Chat.TEXT, "新消息", "", 0, 0, 2000)) + "\n");
        MsgStore stM = new MsgStore(rootA, me);
        check("合并前两个好友", stM.friends().size() == 2, stM.friends().size() + " 个");
        check("能列出同名好友", stM.sameNameFriends(nobyOld).size() == 1, "应为 1");
        boolean merged = stM.mergeFriend(nobyNew, nobyOld);
        check("合并成功", merged, "false");
        check("合并后剩一个好友", stM.friends().size() == 1, stM.friends().size() + " 个");
        List<Chat.Msg> all = stM.list(nobyOld);
        check("两段会话合到一起", all.size() == 2, all.size() + " 条");
        check("消息按时间排好", all.size() == 2 && all.get(0).body.equals("旧消息")
                        && all.get(1).body.equals("新消息"),
                all.isEmpty() ? "空" : all.get(0).body + "," + all.get(1).body);

        System.out.println();
        System.out.println("== 11. 候选地址有交集、主地址不同（重复扫同一个码）==");
        // 同一个码，两次扫码之间对方 IPv6 地址变了（或候选顺序不同），
        // 两条记录的「主地址 addr」碰巧不同，但候选列表 addrs 里有交集——
        // 这时候也必须合成一条，否则就是「重复扫同一个码却冒出两个好友」。
        File rootB = freshRoot();
        String v4 = "192.168.2.240:47821";
        String v6old = "2001:db8:8207::1:47821";
        String v6new = "2001:db8:8207::2:47821";
        // 第一次扫码：主地址 v4，候选里带着 v6old
        // 第二次扫码：主地址变成 v6new（v6 变了），候选里还带着 v4
        // 两者共有 v4 这个交集，应该合上
        write(new File(rootB, "friends.txt"),
                line("scan-id-1", "test1", "", v4, 1000, "")
                        + line("scan-id-2", "test1", "", v6new, 2000, ""));
        MsgStore stS = new MsgStore(rootB, me);
        // 手工把候选列表塞进去（friends.txt 第 12 列是候选地址）
        // 直接通过 upsert 补候选，验证 collapse 按交集合并
        Chat.Friend f1 = stS.friend("scan-id-1");
        Chat.Friend f2 = stS.friend("scan-id-2");
        if (f1 != null) { f1.addrs.add(v6old); stS.upsert(f1); }
        if (f2 != null) { f2.addrs.add(v4); stS.upsert(f2); }
        stS.collapseNow();
        check("主地址不同但候选有交集 → 合成一条", stS.friends().size() == 1,
                stS.friends().size() + " 个");

        System.out.println();
        System.out.println("== 12. 候选地址无交集 → 不合并（两个真的不同的人）==");
        File rootC = freshRoot();
        write(new File(rootC, "friends.txt"),
                line("p1", "甲", "", "192.168.1.9:47821", 1000, "")
                        + line("p2", "乙", "", "192.168.1.10:47821", 2000, ""));
        MsgStore stT = new MsgStore(rootC, me);
        Chat.Friend g1 = stT.friend("p1");
        Chat.Friend g2 = stT.friend("p2");
        if (g1 != null) { g1.addrs.add("10.0.0.1:47821"); stT.upsert(g1); }
        if (g2 != null) { g2.addrs.add("10.0.0.2:47821"); stT.upsert(g2); }
        stT.collapseNow();
        check("地址完全无交集不合并", stT.friends().size() == 2, stT.friends().size() + " 个");

        System.out.println();
        System.out.println(pass + " 项通过，" + fail + " 项失败");
        if (fail > 0) System.exit(1);
    }
}
