import com.anzuo.app.*;

import java.io.File;

/**
 * 「从好友那里取回历史」的单测（D68）。
 *
 * 逻辑只有三条，但每一条错了都会变成安静的数据错误：
 *   ① 好友把我自己发的消息传回来时，要能用我自己的公钥验签（否则整段历史被丢）
 *   ② 同一条消息重复收到只能存一份（恢复会重放整段会话）
 *   ③ 占位昵称才能被好友纠正（否则谁连上来都能改我的名字）
 */
public class RestoreTest {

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
        File root = new File(System.getProperty("java.io.tmpdir"), "anzuo-restore-" + System.nanoTime());
        root.mkdirs();
        new File(root, "msg").mkdirs();
        return root;
    }

    public static void main(String[] a) throws Exception {
        byte[] mySeed = new byte[32];
        byte[] hisSeed = new byte[32];
        for (int i = 0; i < 32; i++) {
            mySeed[i] = (byte) (i * 3 + 1);
            hisSeed[i] = (byte) (i * 5 + 7);
        }
        String me = Crypto.accountId(mySeed);
        String him = Crypto.accountId(hisSeed);
        String myPub = Crypto.pubB64(mySeed);
        String hisPub = Crypto.pubB64(hisSeed);

        System.out.println("== 1. 好友手里「我发的消息」也要能验签 ==");
        Chat.Msg mine = Chat.make(me, him, Chat.TEXT, "三年前我说的那句", "", 0, 0, 1000);
        mine.sig = Crypto.sign(mySeed, Chat.canon(mine));
        check("用自己的公钥验得过", Chat.verify(mine, myPub), "验不过就整段历史丢失");
        check("用对方的公钥验不过（作者不同）", !Chat.verify(mine, hisPub), "不该通过");

        Chat.Msg forged = Chat.make(me, him, Chat.TEXT, "伪造的一句话", "", 0, 0, 1001);
        forged.sig = Crypto.sign(hisSeed, Chat.canon(forged));     // 他拿自己的钥匙签我的名
        check("伪造「我发的」被拒绝", !Chat.verify(forged, myPub), "竟然通过了");

        Chat.Msg his = Chat.make(him, me, Chat.TEXT, "他发的那句", "", 0, 0, 1002);
        his.sig = Crypto.sign(hisSeed, Chat.canon(his));
        check("他发的用他的公钥验得过", Chat.verify(his, hisPub), "");

        System.out.println("== 2. 重复灌进来只能存一份 ==");
        File root = freshRoot();
        MsgStore s = new MsgStore(root, me);
        Chat.Friend f = new Chat.Friend();
        f.id = him;
        f.name = "小明";
        f.pub = hisPub;
        s.upsert(f);

        s.append(him, mine);
        s.append(him, mine);                 // 恢复时会重放
        s.append(him, his);
        check("两条不同消息", s.list(him).size() == 2, s.list(him).size() + "");
        check("同一条不会重复写盘", s.list(him).get(0).id.equals(mine.id)
                || s.list(him).get(1).id.equals(mine.id), "");

        System.out.println("== 3. 自己发的那些标成「发出」，不算未读 ==");
        Chat.Msg back = s.list(him).get(0).from.equals(me) ? s.list(him).get(0) : s.list(him).get(1);
        check("out 标记正确", back.out, "恢复回来的自己的消息必须靠右显示");
        check("未读只算他发的", s.unread(him) <= 1, s.unread(him) + "");

        s.markRead(him);
        check("标已读之后未读是 0", s.unread(him) == 0, s.unread(him) + "");

        System.out.println("== 4. 朋友圈：我和他的贴子都能收，第三方的收不了 ==");
        Chat.Post p1 = new Chat.Post();
        p1.author = him;
        p1.text = "他发的朋友圈";
        p1.ts = 2000;
        p1.id = Chat.sha16(Chat.canon(p1));
        p1.sig = Crypto.sign(hisSeed, Chat.canon(p1));
        check("他的帖子验得过", Chat.verify(p1, hisPub), "");

        Chat.Post p2 = new Chat.Post();
        p2.author = me;
        p2.text = "我发过的朋友圈";
        p2.ts = 2001;
        p2.id = Chat.sha16(Chat.canon(p2));
        p2.sig = Crypto.sign(mySeed, Chat.canon(p2));
        check("我自己的帖子用自己的公钥验得过", Chat.verify(p2, myPub), "");
        check("我自己的帖子用他的公钥验不过", !Chat.verify(p2, hisPub), "");

        boolean a1 = s.addPost(p1);
        boolean a2 = s.addPost(p2);
        boolean a3 = s.addPost(p2);          // 再从另一个好友那里收到同一条
        check("两条帖子都进来了", a1 && a2, a1 + "/" + a2);
        check("重复的帖子被忽略", !a3, "重复导致朋友圈刷屏");
        check("朋友圈里只有两条", s.posts().size() == 2, s.posts().size() + "");

        System.out.println("== 5. 占位昵称才能被好友纠正 ==");
        check("用户1a2b 是占位名", Chat.isPlaceholder("用户1a2b"), "");
        check("用户ABCD 大写不算（ID 是小写十六进制）", !Chat.isPlaceholder("用户ABCD"), "");
        check("用户海风 是真名", !Chat.isPlaceholder("用户海风"), "");
        check("海风 是真名", !Chat.isPlaceholder("海风"), "");
        check("用户12345 长度不对，不是占位", !Chat.isPlaceholder("用户12345"), "");
        check("null 视为占位", Chat.isPlaceholder(null), "");

        System.out.println();
        System.out.println("通过 " + pass + " 项，失败 " + fail + " 项");
        if (fail > 0) System.exit(1);
    }
}
