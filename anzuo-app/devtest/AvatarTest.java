import com.anzuo.app.*;

import java.io.File;
import java.io.FileWriter;

/**
 * 头像协议（D71）的单测。
 *
 * 这个功能要同时满足三件互相拉扯的事：
 *   1) 谁都能连你的端口 → 头像是谁给的必须能验，不能只看连接自报；
 *   2) 推送会丢（对方离线那一刻）→ 每次连上都要能补一次，而且不能把新的顶回旧的；
 *   3) 换手机之后头像只剩一个哈希 → 界面要能老实退回色块，而不是白等一张永远不来的图。
 * 所以测的重点不是「能画出来」，而是签名、版本号、老文件兼容这三条。
 */
public class AvatarTest {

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
        File root = new File(System.getProperty("java.io.tmpdir"), "anzuo-ava-" + System.nanoTime());
        root.mkdirs();
        new File(root, "msg").mkdirs();
        return root;
    }

    static void write(File f, String s) throws Exception {
        FileWriter w = new FileWriter(f);
        w.write(s);
        w.close();
    }

    static Chat.Friend friend(String id, String name, String pub, long seen) {
        Chat.Friend f = new Chat.Friend();
        f.id = id;
        f.name = name;
        f.pub = pub;
        f.lastSeen = seen;
        return f;
    }

    public static void main(String[] a) throws Exception {
        String H1 = "0123456789abcdef0123456789abcdef";
        String H2 = "fedcba9876543210fedcba9876543210";

        System.out.println("== 1. 哈希格式 ==");
        check("32 位小写十六进制合法", Avatar.validHash(H1), H1);
        check("空串合法（表示撤掉头像）", Avatar.validHash(""), "");
        check("31 位不合法", !Avatar.validHash(H1.substring(1)), "长度差一");
        check("33 位不合法", !Avatar.validHash(H1 + "0"), "长度多一");
        check("大写不合法（两端必须一样才算同一个文件）", !Avatar.validHash(H1.toUpperCase()), "大写");
        check("中间有别的字符不合法", !Avatar.validHash("0123456789abcdefg123456789abcdef0"), "g");
        check("null 不合法", !Avatar.validHash(null), "null");

        System.out.println("== 2. 签名：只认本人的头像 ==");
        byte[] seed = Crypto.random(32);
        String id = Crypto.accountId(seed);
        String pub = Crypto.pubB64(seed);
        Avatar.Frame f = Avatar.make(id, 1000, H1, 20480, Crypto.sign(seed, Avatar.canon(id, 1000, H1, 20480)));
        check("本人签名能验过", Avatar.verify(f, pub), "验不过");
        check("签名非空", f.sig != null && !f.sig.isEmpty(), "签名是空的");

        Avatar.Frame copy = Avatar.dec(Avatar.enc(f));
        check("编码/解析往返不丢字段", copy != null && copy.id.equals(id) && copy.ts == 1000
                && copy.hash.equals(H1) && copy.size == 20480, "往返失败");
        check("往返之后签名仍然有效", copy != null && Avatar.verify(copy, pub), "往返后验不过");

        Avatar.Frame tamper = Avatar.dec(Avatar.enc(f));
        tamper.hash = H2;
        check("改了哈希就验不过（不能拿旧签名冒充新图）", !Avatar.verify(tamper, pub), "被验过了");

        Avatar.Frame tamper2 = Avatar.dec(Avatar.enc(f));
        tamper2.ts = 2000;
        check("改了版本号就验不过", !Avatar.verify(tamper2, pub), "被验过了");

        byte[] other = Crypto.random(32);
        check("别人用自己的公钥验不过（冒充不了）", !Avatar.verify(f, Crypto.pubB64(other)), "被冒充了");

        Avatar.Frame noSig = Avatar.make(id, 1000, H1, 20480, "");
        check("没有签名一律不过", !Avatar.verify(noSig, pub), "空签名被接受");

        Avatar.Frame badSize = Avatar.make(id, 1000, H1, Avatar.MAX_BYTES + 1,
                Crypto.sign(seed, Avatar.canon(id, 1000, H1, Avatar.MAX_BYTES + 1)));
        check("超过 512 KB 不收", !Avatar.verify(badSize, pub), "超大被接受");

        Avatar.Frame zero = Avatar.make(id, 0, H1, 20480, Crypto.sign(seed, Avatar.canon(id, 0, H1, 20480)));
        check("版本号必须为正", !Avatar.verify(zero, pub), "0 被接受");

        check("坏数据解析成 null（不是抛异常）", Avatar.dec("garbage") == null, "没返回 null");
        check("少一列解析成 null", Avatar.dec("A\tid\t1\thash") == null, "没返回 null");

        System.out.println("== 3. 版本号：新的覆盖旧的 ==");
        check("第一次就是当前时间", Avatar.nextTs(0, 1000) == 1000, Avatar.nextTs(0, 1000) + "");
        check("同一毫秒连按两次也要 +1", Avatar.nextTs(1000, 1000) == 1001, Avatar.nextTs(1000, 1000) + "");
        // 时钟倒退时既不降版本、也不卡在同一个号上：永远比上一版大
        check("时钟倒退时仍然只往上加", Avatar.nextTs(5000, 300) == 5001, Avatar.nextTs(5000, 300) + "");
        check("正常前进", Avatar.nextTs(1000, 2000) == 2000, Avatar.nextTs(1000, 2000) + "");

        System.out.println("== 4. 没有头像时的色块 ==");
        check("取首字", "小".equals(Avatar.letter("小明")), Avatar.letter("小明"));
        check("英文首字母大写", "A".equals(Avatar.letter("alice")), Avatar.letter("alice"));
        check("空名字给问号", "?".equals(Avatar.letter("")), Avatar.letter(""));
        check("null 给问号", "?".equals(Avatar.letter(null)), Avatar.letter(null));
        check("同一个 ID 永远同一个颜色", Avatar.color(id) == Avatar.color(id), "不稳定");
        check("颜色落在调色板里", (Avatar.color(id) & 0x00FFFFFF) != 0, Avatar.color(id) + "");
        for (int i = 0; i < 64; i++) {
            int c = Avatar.color("id" + i);
            if ((c & 0xFF000000) != 0xFF000000) {
                check("颜色必须不透明", false, "id" + i + " → " + Integer.toHexString(c));
                break;
            }
        }

        System.out.println("== 5. 好友表里的头像版本 ==");
        File root = freshRoot();
        String me = "me000000000000000000000000000000000000";
        String peer = "peer000000000000000000000000000000001";
        MsgStore s = new MsgStore(root, me);
        s.upsert(friend(peer, "小明", "PUB-A", 100));

        check("陌生人不记账", s.setAvatar("who", H1, 1000, 100) == null, "给陌生人记上了");

        Chat.Friend got = s.setAvatar(peer, H1, 1000, 20480);
        check("头像落到好友行", got != null && H1.equals(got.avatar), got == null ? "null" : got.avatar);
        check("版本与字节数一起记", got != null && got.avatarTs == 1000 && got.avatarSize == 20480,
                got == null ? "null" : got.avatarTs + "/" + got.avatarSize);

        s.setAvatar(peer, H2, 900, 999);
        check("旧版本推过来不覆盖新头像", H1.equals(s.friend(peer).avatar), s.friend(peer).avatar);
        check("旧版本也不会把版本号改小", s.friend(peer).avatarTs == 1000, s.friend(peer).avatarTs + "");

        s.setAvatar(peer, H2, 1000, 30000);
        check("同版本的重复推送不折腾（保留先到的）", H1.equals(s.friend(peer).avatar), s.friend(peer).avatar);

        MsgStore again = new MsgStore(root, me);
        check("重启后还记得头像", H1.equals(again.friend(peer).avatar), again.friend(peer).avatar);
        check("重启后版本号还在", again.friend(peer).avatarTs == 1000, again.friend(peer).avatarTs + "");

        again.setAvatar(peer, "", 2000, 0);
        check("空哈希 = 撤掉头像", "".equals(again.friend(peer).avatar), again.friend(peer).avatar);
        check("撤掉也是一次版本推进", again.friend(peer).avatarTs == 2000, again.friend(peer).avatarTs + "");

        System.out.println("== 6. 老文件兼容 ==");
        File root2 = freshRoot();
        // v0.16 及以前：只有 8 列（备注 + 流量），没有头像
        write(new File(root2, "friends.txt"),
                "old-peer\t小明\tPUB-B\t1.2.3.4:47821\t5000\t0\t阿明\t4096\n");
        MsgStore old = new MsgStore(root2, me);
        Chat.Friend of = old.friend("old-peer");
        check("老 8 列文件能读出来", of != null, "读不出来");
        check("老记录没有头像（退回色块）", of != null && "".equals(of.avatar), of == null ? "null" : of.avatar);
        check("老记录的备注和流量没被弄坏", of != null && "阿明".equals(of.remark) && of.rx == 4096,
                of == null ? "null" : of.remark + "/" + of.rx);

        old.setAvatar("old-peer", H1, 3000, 20480);
        MsgStore old2 = new MsgStore(root2, me);
        check("补上头像之后是 11 列且能读回", H1.equals(old2.friend("old-peer").avatar),
                old2.friend("old-peer").avatar);

        System.out.println("== 7. 收敛时头像跟着版本走 ==");
        File root3 = freshRoot();
        MsgStore c = new MsgStore(root3, me);
        Chat.Friend a1 = friend("aaa", "小明", "PUB-SAME", 100);
        a1.avatar = H1;
        a1.avatarTs = 500;
        a1.avatarSize = 20480;
        c.upsert(a1);
        c.upsert(friend("bbb", "小明", "PUB-SAME", 200));      // 新记录，没头像
        MsgStore c2 = new MsgStore(root3, me);
        Chat.Friend kept = c2.friend("bbb");
        check("收敛后只留一条", c2.friends().size() == 1, c2.friends().size() + " 条");
        check("较新的头像没被丢掉", kept != null && H1.equals(kept.avatar), kept == null ? "null" : kept.avatar);
        check("版本号也一起继承", kept != null && kept.avatarTs == 500, kept == null ? "null" : kept.avatarTs + "");

        System.out.println();
        System.out.println(pass + " 项通过，" + fail + " 项失败");
        if (fail > 0) System.exit(1);
    }
}
