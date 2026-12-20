import com.anzuo.app.Chat;
import com.anzuo.app.CodeInfo;
import com.anzuo.app.Crypto;
import com.anzuo.app.Env;
import com.anzuo.app.JoinDiag;
import com.anzuo.app.MsgStore;
import com.anzuo.app.Pending;
import com.anzuo.app.Qr;
import com.anzuo.app.Wire;

import java.io.File;

import java.util.ArrayList;
import java.util.List;

/**
 * 「我的码」上那张信息卡的逻辑，以及「扫了码但还没账号时把要加谁存下来」。
 *
 * 这两件事以前都没有出口：码里有什么看不见，扫码加好友失败也不出声。
 */
public class CodeCardTest {

    static int pass = 0, fail = 0;

    static void check(String name, boolean ok, String detail) {
        if (ok) {
            pass++;
            System.out.println("  ✓ " + name);
        } else {
            fail++;
            System.out.println("  ✗ " + name + (detail == null || detail.isEmpty() ? "" : "  → " + detail));
        }
    }

    static void eq(String name, String want, String got) {
        check(name, want.equals(got), "期望「" + want + "」，实际「" + got + "」");
    }

    public static void main(String[] a) throws Exception {
        pending();
        rows();
        selfCheck();
        emulator();
        nick();
        System.out.println();
        if (fail == 0) System.out.println("通过 " + pass + " 项");
        else System.out.println("失败 " + fail + " 项，通过 " + pass + " 项");
        if (fail > 0) System.exit(1);
    }

    // ================================================================ 待加好友
    static void pending() {
        System.out.println("== 1. 待加的好友（扫了码但还没账号） ==");

        Pending p = new Pending();
        p.ref = "a1b2c3d4e5f60718293a4b5c6d7e8f9012345678";
        p.name = "老张";
        p.port = 47821;
        p.addrs.add("192.168.1.7");
        p.addrs.add("2001:db8:8207:8f2a:1234:5678:9abc:def0:1");

        String s = Pending.encode(p);
        check("编码不是空串", s != null && !s.isEmpty(), s);
        check("中文昵称不会被截断", s.contains("老张"), s);

        Pending d = Pending.decode(s);
        check("能解回来", d != null, "null");
        if (d != null) {
            eq("账号 ID 一致", p.ref, d.ref);
            eq("昵称一致", "老张", d.name);
            check("端口一致", d.port == 47821, d.port + "");
            check("两个地址都在", d.addrs.size() == 2, d.addrs.size() + "");
            check("IPv6 那个地址没错位", d.addrs.get(1).equals(p.addrs.get(1)), d.addrs.get(1));
            check("地址展示给 v6 加了方括号",
                    d.addrLine().contains("[2001:db8:8207"), d.addrLine());
        }

        check("空串解不出东西", Pending.decode("") == null, "");
        check("乱码解不出东西", Pending.decode("hello\tworld") == null, "");
        check("旧版本格式被拒绝", Pending.decode("v0\tid\tname\t1\t1.2.3.4") == null, "");

        Pending noRef = new Pending();
        noRef.name = "没账号";
        noRef.addrs.add("10.0.0.2");
        eq("没有账号 ID 的待加项不写入", "", Pending.encode(noRef));

        Pending badPort = Pending.decode("v1\tid1\t张三\t99999\t1.2.3.4");
        check("端口越界回退到默认端口", badPort != null && badPort.port == Wire.PORT,
                badPort == null ? "null" : badPort.port + "");

        Pending emptyAddr = Pending.decode("v1\tid1\t张三\t47821\t");
        check("没有地址的待加项视为无效", emptyAddr == null, "");

        Pending tabName = new Pending();
        tabName.ref = "id2";
        tabName.name = "带\t制表符\t的名字";
        tabName.addrs.add("10.0.0.3");
        Pending td = Pending.decode(Pending.encode(tabName));
        check("昵称里的制表符不会把字段冲散", td != null && td.name.equals(tabName.name),
                td == null ? "null" : td.name);
    }

    // ================================================================ 信息卡
    static void rows() {
        System.out.println();
        System.out.println("== 2. 码里装了什么（IPv6 没有就写「无」） ==");

        Qr.Join v4 = Qr.parse(Qr.payload("192.168.1.7", 47821,
                "a1b2c3d4e5f60718293a4b5c6d7e8f9012345678", "老张", null));
        List<CodeInfo.Row> r1 = CodeInfo.rows(v4, 42, 96);
        check("有主地址行", has(r1, "主地址 (IPv4)", "192.168.1.7"), dump(r1));
        check("端口单独一行", has(r1, "端口", "47821"), dump(r1));
        check("IPv6 没有时写「无」", has(r1, "IPv6", "无"), dump(r1));
        check("「无」被标记为 none（界面才好上色）", row(r1, "IPv6").none, "");
        check("账号显示成短 ID", row(r1, "账号").v.contains("…"), row(r1, "账号").v);
        check("昵称在卡里", has(r1, "昵称", "老张"), dump(r1));
        check("链高在卡里", has(r1, "链高", "#42"), dump(r1));
        check("码长度在卡里", has(r1, "码长度", "96 字符"), dump(r1));

        String[] alts = {"2001:db8:8207:8f2a:1234:5678:9abc:def0:1"};
        Qr.Join both = Qr.parse(Qr.payload("192.168.1.7", 47821, "id9", "老张", alts));
        List<CodeInfo.Row> r2 = CodeInfo.rows(both, 42, 120);
        check("有 IPv6 时写出完整地址", has(r2, "IPv6", alts[0]), dump(r2));
        check("有 IPv6 时不算 none", !row(r2, "IPv6").none, "");
        eq("firstV6 取到备用地址", alts[0], CodeInfo.firstV6(both));

        Qr.Join only6 = Qr.parse(Qr.payload(alts[0], 47821, "id9", "老张", null));
        List<CodeInfo.Row> r3 = CodeInfo.rows(only6, 1, 80);
        check("主地址是 v6 时标签改口", has(r3, "主地址 (IPv6)", alts[0]), dump(r3));
        check("主地址就是 v6 时不再重复一行", row(r3, "IPv6").v.equals(alts[0]), dump(r3));

        check("只有 v4 时 firstV6 是 null", CodeInfo.firstV6(v4) == null, "");
        check("本地地址不算全局 IPv6", CodeInfo.firstV6(
                Qr.parse(Qr.payload("fe80::1", 47821, "", "", null))) == null, "");

        Qr.Join empty = Qr.parse("");
        List<CodeInfo.Row> r4 = CodeInfo.rows(empty, 0, 0);
        check("坏码不抛异常，逐行都写「无」",
                r4.size() >= 1 && row(r4, "主地址 (IPv4)").none, dump(r4));
    }

    // ================================================================ 自检
    static void selfCheck() {
        System.out.println();
        System.out.println("== 3. 出码自检（先排除「码本身写错」） ==");

        String ref = "a1b2c3d4e5f60718293a4b5c6d7e8f9012345678";
        String p1 = Qr.payload("192.168.1.7", 47821, ref, "老张", null);
        eq("正常码自检通过", "", CodeInfo.selfCheck(p1, "192.168.1.7", 47821, ref));

        String v6 = "2001:db8:8207:8f2a:1234:5678:9abc:def0:1";
        String p2 = Qr.payload(v6, 47821, ref, "老张", null);
        eq("IPv6 主地址自检通过（方括号没丢）", "", CodeInfo.selfCheck(p2, v6, 47821, ref));

        String p3 = Qr.payload("10.0.0.9", 47821, ref, "", null);
        check("地址对不上会报出来",
                CodeInfo.selfCheck(p3, "10.0.0.8", 47821, ref).startsWith("自检失败"), "");

        String p4 = Qr.payload("10.0.0.9", 47821, "", "", null);
        check("账号 ID 没写进码里会报出来",
                CodeInfo.selfCheck(p4, "10.0.0.9", 47821, ref).contains("账号 ID"), "");

        String p5 = "anzuo://join?v=1&g=" + Wire.genesis16() + "&r=" + v6 + ":47821&ref=" + ref;
        check("IPv6 没加方括号会被拦下",
                CodeInfo.selfCheck(p5, v6, 47821, ref).contains("方括号"), "");

        check("空码自检失败而不是抛异常",
                CodeInfo.selfCheck("", "10.0.0.9", 47821, ref).startsWith("自检失败"), "");
    }

    // ================================================================ 模拟器
    static void emulator() {
        System.out.println();
        System.out.println("== 4. 模拟器：只有出站，没有入站 ==");

        check("AOSP/QEMU 认得出", Env.looksVirtual("generic/sdk/generic:7.1/xyz:eng/test",
                "sdk", "ranchu", "sdk", "unknown"), "");
        check("雷电认得出", Env.looksVirtual("LDPlayer/v9/xyz", "LDPlayer", "android_x86",
                "ldplayer", "LDPlayer"), "");
        check("BlueStacks 认得出", Env.looksVirtual("bluestacks/x", "BlueStacks", "vbox86p",
                "bluestacks", "BlueStacks"), "");
        check("真机不被误判", !Env.looksVirtual("Xiaomi/redmi/x", "Redmi K60", "qcom",
                "redmi", "Xiaomi"), "");
        check("华为不被误判", !Env.looksVirtual("HUAWEI/ALN-AL00/x", "ALN-AL00", "kirin9000",
                "ALN-AL00", "HUAWEI"), "");
        check("空值不抛", !Env.looksVirtual(null, null, null, null, null), "");

        check("10.0.2.x 判为 QEMU NAT", Env.qemuNat("10.0.2.15"), "");
        check("10.0.3.x 不误判", !Env.qemuNat("10.0.3.15"), "");
        check("家用网段不误判", !Env.qemuNat("192.168.1.5"), "");

        check("模拟器即使有 v6 也不能当被连方", !Env.reachableAsHost("10.0.2.15", "2001:db8::1", true), "");
        check("真机有 v6 可以当被连方", Env.reachableAsHost("192.168.1.5", "2001:db8::1", false), "");
        check("真机只有内网 v4 也能当被连方", Env.reachableAsHost("192.168.1.5", null, false), "");
        check("没网的真机不能当被连方", !Env.reachableAsHost("127.0.0.1", null, false), "");

        String ref = "a1b2c3d4e5f60718293a4b5c6d7e8f9012345678";
        String p = Qr.payload("10.0.2.15", 47821, ref, "模拟器", null, true);
        check("模拟器的码带 &e=1", p.contains("&e=1"), p);
        check("解回来知道这是模拟器", Qr.parse(p).emu, "");
        String p2 = Qr.payload("192.168.1.7", 47821, ref, "真机", null, false);
        check("真机的码不带 &e=", !p2.contains("&e="), p2);
        check("老码解出来 emu 是 false", !Qr.parse(
                "anzuo://join?v=1&g=" + Wire.genesis16() + "&r=192.168.1.7:47821").emu, "");

        int k = JoinDiag.classify("10.0.2.15", "192.168.1.7", null, JoinDiag.K_TIMEOUT, true);
        check("模拟器的码连不上 → 单独一类", k == JoinDiag.EMULATOR_PEER, k + "");
        int k2 = JoinDiag.classify("10.0.2.15", "192.168.1.7", null, JoinDiag.K_REFUSED, true);
        check("端口拒绝仍然优先（包已经到了，说明网络通）", k2 == JoinDiag.REFUSED, k2 + "");
        check("这一类有标题、有说明、有动作",
                JoinDiag.title(k).contains("模拟器")
                        && JoinDiag.detail(k, "10.0.2.15", 47821, "192.168.1.7").contains("10.0.2.15")
                        && JoinDiag.actions(k)[0].contains("换方向"),
                JoinDiag.title(k));
        check("建议里必须有「桥接模式」这条硬办法",
                contains(JoinDiag.actions(k), "桥接"), "");
    }

    static boolean contains(String[] arr, String s) {
        for (String x : arr) if (x != null && x.contains(s)) return true;
        return false;
    }

    // ================================================================ 昵称与备注
    static void nick() throws Exception {
        System.out.println();
        System.out.println("== 5. 昵称（可重复可改）与好友备注（只在本地） ==");

        eq("去掉首尾空格", "老张", Chat.cleanNick("  老张  "));
        eq("折叠中间的空格", "老 张", Chat.cleanNick("老   张"));
        // 制表符/换行统一折叠成一个空格：要么是词间分隔，要么就是误输入，都不该原样留在名字里
        eq("制表符折叠成空格", "老 张", Chat.cleanNick("老\t张"));
        eq("换行折叠成空格", "老 张", Chat.cleanNick("老\n张"));
        eq("控制字符被剔掉", "ab", Chat.cleanNick("a\u0001b"));
        eq("空值安全", "", Chat.cleanNick(null));
        eq("超长截到 12 个字", "12", Chat.cleanNick("一二三四五六七八九十十一十二十三").length() + "");
        eq("中文原样保留", "张三丰", Chat.cleanNick("张三丰"));
        check("昵称可以重名——不做唯一性检查",
                Chat.cleanNick("小明").equals(Chat.cleanNick("小明")), "");
        eq("备注上限 24 个字", "24",
                Chat.cleanRemark("一二三四五六七八九十十一十二十三十四十五十六十七十八十九二十").length() + "");

        Chat.Friend f = new Chat.Friend();
        f.id = "a1b2c3d4e5f60718293a4b5c6d7e8f9012345678";
        f.name = "小明";
        eq("没备注时显示对方昵称", "小明", f.display());
        f.remark = "楼下便利店老板";
        eq("有备注时显示备注", "楼下便利店老板", f.display());
        eq("备注旁边还能看到对方昵称", "小明", f.subName());
        f.remark = "   ";
        eq("空白备注当作没有", "小明", f.display());
        eq("空白备注不显示副标题", "", f.subName());
        f.name = "";
        eq("没有昵称时退回 ID 前六位", "a1b2c3", f.display());

        // —— 落盘：备注必须活得比进程久 ——
        File tmp = File.createTempFile("anzuo-nick", "");
        tmp.delete();
        tmp.mkdirs();
        String peer = "ffeeddccbbaa99887766554433221100ffeeddcc";
        MsgStore st = new MsgStore(tmp, f.id);
        Chat.Friend fr = new Chat.Friend();
        fr.id = peer;
        fr.name = "原来的昵称";
        st.upsert(fr);
        st.setRemark(peer, "  我给他起的名字  ");
        eq("备注写进内存", "我给他起的名字", st.friend(peer).display());

        MsgStore re = new MsgStore(tmp, f.id);
        eq("重启后备注还在", "我给他起的名字", re.friend(peer).display());
        eq("重启后对方昵称也还在", "原来的昵称", re.friend(peer).name);

        re.setRemark(peer, "");
        eq("清掉备注就回到昵称", "原来的昵称", new MsgStore(tmp, f.id).friend(peer).display());

        // —— ACK 之后界面为什么必须重画（v0.98）——
        // 守住一个真实事故：ACK 只改 state、不改条数。界面以前只看条数，
        // 于是「发送中」永远不翻成「已送达」——对方早就收到了、ACK 也落盘了，
        // 屏幕上却一直写着在发。指纹一变，onChange 才会重建整屏。
        Chat.Msg mine = Chat.make(f.id, peer, Chat.TEXT, "hello", "", 0, 0, 1700000000000L);
        re.append(peer, mine);
        mine.state = Chat.Msg.ST_SENT;
        String sigBefore = re.stateSigOf(peer);
        check("发出的消息在指纹里是「发送中」",
                sigBefore.contains(mine.id + ":" + Chat.Msg.ST_SENT), sigBefore);
        re.ack(mine.id);
        String sigAfter = re.stateSigOf(peer);
        check("ACK 之后指纹变成「已送达」",
                sigAfter.contains(mine.id + ":" + Chat.Msg.ST_DELIVERED), sigAfter);
        check("状态变了指纹就跟着变（界面据此重建）",
                !sigBefore.equals(sigAfter), sigBefore + " → " + sigAfter);

        // 别人的消息不进指纹：它们没有状态文字，进来只会造成无意义的重建
        Chat.Msg fromPeer = Chat.make(peer, f.id, Chat.TEXT, "hi", "", 0, 0, 1700000005000L);
        re.append(peer, fromPeer);
        check("对方的消息不参与指纹", !re.stateSigOf(peer).contains(fromPeer.id),
                re.stateSigOf(peer));

        // 老版本写的 friends.txt 只有 6 列，不能因此读不出来
        //
        // 注意：这一行的 pub 必须是**真能解出来的公钥**，且 ID 必须等于它的哈希。
        // 最早这里随手写了字面量 "pubkey"，结果触发 repairIdentity()（ID≠哈希(公钥)
        // 会被当成「被弱归并合并错了」而拆成两条：真 ID 那条记昵称，老 ID 那条记
        // 占位名「用户ffee」），于是断言拿到的是占位名。这不是产品 bug，是样本
        // 造得不真实——真实 friends.txt 里 ID 永远由公钥算出，两者不可能不一致。
        String legacyPub = "YWJjZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXo0NTY3ODkwMTI=";
        String legacyId = Crypto.idFromPub(legacyPub);
        File old = File.createTempFile("anzuo-old", "");
        old.delete();
        old.mkdirs();
        java.io.Writer w = new java.io.OutputStreamWriter(
                new java.io.FileOutputStream(new File(old, "friends.txt")), "UTF-8");
        // 6 列：id / 昵称 / 公钥 / 主地址 / lastSeen / rx
        w.write(legacyId + "\t老版本好友\t" + legacyPub + "\t192.168.1.9:47821\t1700000000000\t0\n");
        w.close();
        MsgStore oldStore = new MsgStore(old, f.id);
        check("老格式（6 列）仍能读出来", oldStore.friend(legacyId) != null, "读不到");
        if (oldStore.friend(legacyId) != null) {
            eq("老格式里没有备注", "", oldStore.friend(legacyId).remark);
            eq("老格式的昵称正常", "老版本好友", oldStore.friend(legacyId).display());
            eq("老格式读出来的公钥还在", legacyPub, oldStore.friend(legacyId).pub);
        }

        // 备注里带制表符也不能把文件冲散
        oldStore.setRemark(legacyId, "带\t制表符");
        MsgStore reload = new MsgStore(old, f.id);
        check("备注里的制表符不会破坏文件", reload.friend(legacyId) != null, "读不到");
        if (reload.friend(legacyId) != null) {
            check("备注内容完整", reload.friend(legacyId).remark.contains("制表符"),
                    reload.friend(legacyId).remark);
        }
    }

    // ================================================================ 小工具
    static CodeInfo.Row row(List<CodeInfo.Row> rows, String k) {
        for (CodeInfo.Row r : rows) if (r.k.equals(k)) return r;
        return new CodeInfo.Row(k, "", false);
    }

    static boolean has(List<CodeInfo.Row> rows, String k, String v) {
        return row(rows, k).v.equals(v);
    }

    static String dump(List<CodeInfo.Row> rows) {
        StringBuilder sb = new StringBuilder();
        for (CodeInfo.Row r : rows) sb.append(r.k).append('=').append(r.v).append("  ");
        return sb.toString();
    }
}
