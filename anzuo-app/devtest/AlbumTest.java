import com.anzuo.app.*;

import java.util.ArrayList;
import java.util.List;

/**
 * 朋友圈九宫格（多图帖子）的线上格式单测。
 *
 * 这里测的不是「能画几张」，而是**新旧格式能不能共存**：
 *  · 单图/纯文字必须逐字节还是老样子 —— 否则用旧版的好友验签全红；
 *  · 多图要多带一段 ALBUM，签名必须覆盖到它 —— 否则谁都能往别人的帖子里塞图；
 *  · 顺序、体积、张数上限都要跟发布时一致 —— 九宫格错位比少一张更难受。
 */
public class AlbumTest {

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

    /** 造一个形如 32 位十六进制的假哈希 */
    static String h(char c) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 32; i++) b.append(c);
        return b.toString();
    }

    public static void main(String[] args) throws Exception {
        byte[] seed = Crypto.random(32);
        String pub = Crypto.pubB64(seed);
        String id = Crypto.idFromPub(pub);
        long ts = 1700000000000L;

        System.out.println("== 1. 老格式：单图 / 纯文字一个字都不许变 ==");
        Chat.Post one = Chat.makePost(id, "我", "一张图", h('a'), 1000, ts);
        check("单图只有一张", one.mediaCount() == 1, "count=" + one.mediaCount());
        String oldCanon = "P\t" + Wire.esc(id) + "\t" + ts + "\t" + Wire.esc(h('a'))
                + "\t" + 1000 + "\t" + Wire.esc("一张图");
        check("单图的规范串与旧版一致", oldCanon.equals(Chat.canon(one)), Chat.canon(one));
        String oneLine = Chat.enc(one);
        check("单图仍是 8 列", oneLine.split("\t", -1).length == 8,
                "列数 " + oneLine.split("\t", -1).length);

        Chat.Post txt = Chat.makePost(id, "我", "纯文字", "", 0, ts);
        check("纯文字没有图", !txt.hasMedia(), "count=" + txt.mediaCount());
        check("纯文字 8 列", Chat.enc(txt).split("\t", -1).length == 8, "");

        System.out.println("== 2. 八列老数据仍然能读（线上已经有这些行） ==");
        Chat.Post back = Chat.decPost(oneLine);
        check("读得回来", back != null, "null");
        check("图还在", back != null && h('a').equals(back.hashAt(0)), "");
        check("体积还在", back != null && back.sizeAt(0) == 1000, "");
        check("id 一致", back != null && back.id.equals(one.id), "");

        System.out.println("== 3. 多图：顺序、体积、列数 ==");
        List<String> hs = new ArrayList<String>();
        List<Long> ss = new ArrayList<Long>();
        for (int i = 0; i < 5; i++) {
            hs.add(h((char) ('a' + i)));
            ss.add(1000L + i);
        }
        Chat.Post five = Chat.makePost(id, "我", "五张", hs, ss, ts);
        check("五张都记下了", five.mediaCount() == 5, "count=" + five.mediaCount());
        check("第一张同步到老字段", h('a').equals(five.mh) && five.msize == 1000, "");
        String fiveLine = Chat.enc(five);
        check("多图是 10 列", fiveLine.split("\t", -1).length == 10,
                "列数 " + fiveLine.split("\t", -1).length);
        Chat.Post f2 = Chat.decPost(fiveLine);
        check("读得回来", f2 != null, "null");
        boolean same = f2 != null && f2.mediaCount() == 5;
        for (int i = 0; same && i < 5; i++) {
            same = h((char) ('a' + i)).equals(f2.hashAt(i)) && f2.sizeAt(i) == 1000 + i;
        }
        check("顺序与体积一致", same, "顺序错了");

        System.out.println("== 4. 签名覆盖 ALBUM（塞图 / 换序都验不过） ==");
        five.sig = Crypto.sign(seed, Chat.canon(five));
        Chat.Post signed = Chat.decPost(Chat.enc(five));
        check("正常的多图帖验签通过", Chat.verify(signed, pub), "验签失败");

        String tampered = fiveLine.replace(h('c') + ":1002", h('f') + ":1002");
        Chat.Post evil = Chat.decPost(tampered);
        check("被换掉一张图之后验签失败", evil == null || !Chat.verify(evil, pub), "竟然验过了");

        String[] cols = fiveLine.split("\t", -1);
        String swapped = cols[0] + "\t" + cols[1] + "\t" + cols[2] + "\t" + cols[3] + "\t"
                + cols[4] + "\t" + cols[5] + "\tALBUM\t1," + h('b') + ":1001," + h('a')
                + ":1000\t" + cols[8] + "\t" + cols[9];
        Chat.Post sw = Chat.decPost(swapped);
        check("换序之后验签失败", sw == null || !Chat.verify(sw, pub), "竟然验过了");

        System.out.println("== 5. 上限 9 张 ==");
        List<String> many = new ArrayList<String>();
        List<Long> manySz = new ArrayList<Long>();
        for (int i = 0; i < 12; i++) {
            many.add(h((char) (i < 10 ? 'a' + i : 'a' + i - 10)));
            manySz.add(100L);
        }
        // 用 12 个互不相同的哈希（a..j 只够 10 个，补两个别的）
        for (int i = 10; i < 12; i++) many.set(i, h((char) ('k' + i - 10)));
        Chat.Post capped = Chat.makePost(id, "我", "太多", many, manySz, ts);
        check("超过 9 张只留 9 张", capped.mediaCount() == 9, "count=" + capped.mediaCount());
        String capLine = Chat.enc(capped);
        String[] cc = capLine.split("\t", -1);
        // 手工拼一条 10 张的，模拟别人塞进来的坏数据（必须带上名字和签名两列，否则那是八列老格式）
        String tooMany = cc[0] + "\t" + cc[1] + "\t" + cc[2] + "\t" + cc[3] + "\t" + cc[4]
                + "\t" + cc[5] + "\tALBUM\t" + cc[7].substring(0, 2) + h('a') + ":1,"
                + h('b') + ":1," + h('c') + ":1," + h('d') + ":1," + h('e') + ":1,"
                + h('f') + ":1," + h('g') + ":1," + h('h') + ":1," + h('i') + ":1,"
                + h('j') + ":1" + "\t" + cc[8] + "\t" + cc[9];
        check("十张的帖子整条作废", Chat.decPost(tooMany) == null, "居然收下了");
        // 上面那条第一张与第 4 列不一致，也要作废
        check("首图与相册首项不一致就作废",
                Chat.decPost(cc[0] + "\t" + cc[1] + "\t" + cc[2] + "\t" + h('z') + "\t" + cc[4]
                        + "\t" + cc[5] + "\tALBUM\t" + cc[7] + "\t" + cc[8] + "\t" + cc[9]) == null,
                "居然收下了");

        System.out.println("== 6. 坏数据一律丢，不抛异常 ==");
        check("空串", Chat.decPost("") == null, "");
        check("少列", Chat.decPost("P\ta\t1") == null, "");
        check("ALBUM 没有版本号", Chat.decPost("P\ta\t1\t" + h('a') + "\t1\tt\tALBUM\t" + h('a') + ":1\tn\ts") == null, "");
        check("哈希不是十六进制", Chat.decPost("P\ta\t1\t" + h('a') + "\t1\tt\tALBUM\t1,zz:1\tn\ts") == null, "");
        check("九列（半截）", Chat.decPost("P\ta\t1\t" + h('a') + "\t1\tt\tn\ts\tx") == null, "");

        System.out.println("== 7. 进度分母：九张图每张都能算出总量 ==");
        List<Chat.Post> posts = new ArrayList<Chat.Post>();
        posts.add(five);
        check("第二张的总量查得到", Chat.mediaTotal(null, posts, h('b')) == 1001,
                "" + Chat.mediaTotal(null, posts, h('b')));
        check("不存在的那张是 0", Chat.mediaTotal(null, posts, h('z')) == 0, "");

        System.out.println();
        System.out.println(pass + " 项通过，" + fail + " 项失败");
        if (fail > 0) System.exit(1);
    }
}
