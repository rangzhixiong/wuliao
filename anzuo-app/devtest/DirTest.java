import com.anzuo.app.*;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 通讯录上链（D69）的单测。
 *
 * 这一轮的核心承诺是两句话，测试也围绕这两句：
 *   ① 「通讯录能离开这台手机」——密封包能往返，链上的多条事件里能取出最新那份；
 *   ② 「别人读不懂」——密钥不对、密文被动过，都必须解不开，而不是解出一堆垃圾。
 *
 * 还有一条容易被忽略的：**判断归属不能靠 who 字段**。who 是自报的，
 * 谁都能写一条 who=我的事件。所以测试里专门造了一条「别人用我的 ID 写的假事件」，
 * 要求它被跳过、而不是把真通讯录覆盖掉。
 */
public class DirTest {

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
        File root = new File(System.getProperty("java.io.tmpdir"), "anzuo-dir-" + System.nanoTime());
        root.mkdirs();
        new File(root, "msg").mkdirs();
        return root;
    }

    static Chat.Friend friend(String id, String name, String remark, String pub, String addr, long seen) {
        Chat.Friend f = new Chat.Friend();
        f.id = id;
        f.name = name;
        f.remark = remark;
        f.pub = pub;
        f.addr = addr;
        f.lastSeen = seen;
        return f;
    }

    static List<Chat.Friend> two() {
        List<Chat.Friend> fs = new ArrayList<Chat.Friend>();
        fs.add(friend("id-a", "小明", "楼下老王", "PUB-A", "192.168.1.7:47821", 1700000000000L));
        fs.add(friend("id-b", "阿May", "", "PUB-B", "[2001:db8:8207::1]:47821", 1700000001000L));
        return fs;
    }

    public static void main(String[] args) {
        System.out.println("== 通讯录上链 ==");

        byte[] seed1 = new byte[]{1, 2, 3, 4, 5};
        byte[] seed2 = new byte[]{9, 9, 9, 9, 9};

        // ——————————————————————————————— 正文往返
        String body = DirBox.encode(two());
        List<Chat.Friend> back = DirBox.decode(body);
        check("正文往返人数一致", back != null && back.size() == 2,
                back == null ? "null" : back.size() + "");
        check("备注带得回来", back != null && "楼下老王".equals(back.get(0).remark),
                back == null ? "null" : back.get(0).remark);
        check("IPv6 地址带得回来", back != null && back.get(1).addr.startsWith("[2001:db8:"),
                back == null ? "null" : back.get(1).addr);
        check("lastSeen 带得回来", back != null && back.get(0).lastSeen == 1700000000000L,
                back == null ? "null" : back.get(0).lastSeen + "");

        // 特殊字符：TAB、换行、反斜杠、引号
        List<Chat.Friend> weird = new ArrayList<Chat.Friend>();
        weird.add(friend("id\tx", "带\t制表", "换\n行", "P\tB", "a\\b", 1));
        List<Chat.Friend> wb = DirBox.decode(DirBox.encode(weird));
        check("TAB / 换行 / 反斜杠都能往返",
                wb != null && "带\t制表".equals(wb.get(0).name)
                        && "换\n行".equals(wb.get(0).remark)
                        && "a\\b".equals(wb.get(0).addr),
                wb == null ? "null" : wb.get(0).name + "|" + wb.get(0).addr);

        check("空表也能编解码", DirBox.decode(DirBox.encode(new ArrayList<Chat.Friend>())) != null,
                "空表解码失败");
        check("坏数据不猜（null）", DirBox.decode("hello") == null, "把垃圾当成了通讯录");
        check("少了表头不认", DirBox.decode("id\tname\t\tpub\taddr\t1") == null, "接受了一行无表头数据");

        // ——————————————————————————————— 密封
        String blob = DirBox.seal(seed1, two());
        check("密封出来是 base64 且不为空", blob != null && blob.length() > 40, String.valueOf(blob == null ? "null" : blob.length()));

        List<Chat.Friend> opened = DirBox.open(seed1, blob);
        check("同一把 seed 解得开", opened != null && opened.size() == 2,
                opened == null ? "null" : opened.size() + "");
        check("解出来的备注没丢", opened != null && "楼下老王".equals(opened.get(0).remark),
                opened == null ? "null" : opened.get(0).remark);

        check("别的 seed 解不开（null，不是垃圾）", DirBox.open(seed2, blob) == null, "被别的 seed 解开了");

        // 篡改一个字节：GCM 必须整体拒绝
        String tampered = flipOne(blob);
        check("改过一个字节就解不开", DirBox.open(seed1, tampered) == null, "篡改后仍然解得开");
        check("截断也解不开", DirBox.open(seed1, blob.substring(0, blob.length() / 2)) == null, "截断后仍然解得开");

        // 密钥本身
        check("key 是确定性的", java.util.Arrays.equals(DirBox.key(seed1), DirBox.key(seed1)), "两次不同");
        check("不同 seed 不同 key", !java.util.Arrays.equals(DirBox.key(seed1), DirBox.key(seed2)), "撞了");
        check("key 是 32 字节", DirBox.key(seed1).length == 32, DirBox.key(seed1).length + "");

        // 密文里不能出现明文
        check("密文里看不到名字", !blob.contains("小明") && !blob.contains("楼下"), "明文泄露");
        check("密文里看不到地址", !blob.contains("192.168"), "地址明文泄露");

        // ——————————————————————————————— 事件
        Wire.Ev e1 = DirBox.toEvent(seed1, "me", two(), 1000L);
        check("事件类型是 d", e1 != null && Wire.KIND_DIR.equals(e1.kind),
                e1 == null ? "null" : e1.kind);
        check("事件能过线格式往返", e1 != null && Wire.dec(Wire.enc(e1)) != null, "dec 不认 kind=d");

        Wire.Ev e2 = DirBox.toEvent(seed1, "me", two(), 2000L);
        List<Wire.Ev> chain = new ArrayList<Wire.Ev>();
        chain.add(e1);
        chain.add(e2);

        DirBox.Snap s = DirBox.latest(chain, seed1);
        check("取出最新那份", s != null && s.ts == 2000L, s == null ? "null" : s.ts + "");
        check("取出的是我的（人数对）", s != null && s.size() == 2, s == null ? "null" : s.size() + "");

        // 别人的事件混进来
        Wire.Ev other = DirBox.toEvent(seed2, "him", two(), 9000L);
        chain.add(other);
        DirBox.Snap s2 = DirBox.latest(chain, seed1);
        check("别人的更新也不误取", s2 != null && s2.ts == 2000L, s2 == null ? "null" : s2.ts + "");

        // 用我的 ID 伪造的假事件：内容解不开 → 必须跳过
        List<Chat.Friend> fake = new ArrayList<Chat.Friend>();
        fake.add(friend("evil", "骗子", "", "PUB-E", "", 0));
        Wire.Ev forged = DirBox.toEvent(seed2, "me", fake, 9999L);   // who=me，但用他的 key
        chain.add(forged);
        DirBox.Snap s3 = DirBox.latest(chain, seed1);
        check("带我的 ID 的伪造事件被识破", s3 != null && s3.ts == 2000L,
                s3 == null ? "null" : s3.ts + "（取到了伪造的 " + s3.size() + " 人）");
        check("伪造者的名字没进结果", s3 != null && !"骗子".equals(s3.list.get(0).name),
                "伪造内容被采纳");

        check("链上没有我的目录时返回 null", DirBox.latest(new ArrayList<Wire.Ev>(), seed1) == null, "空链有返回值");
        check("hasMine 认得出来", DirBox.hasMine(chain, seed1), "说有却没有");
        check("hasMine 对别人是 false", !DirBox.hasMine(chain, new byte[]{7, 7}), "把别人的当成我的");

        // 本地账本重建后仍然认得
        List<Wire.Ev> re = Ledger.parse(Ledger.lines(chain));
        check("整条链过一遍序列化还在", re.size() == chain.size(), chain.size() + " → " + re.size());
        check("序列化之后还能取出", DirBox.latest(re, seed1) != null, "丢了");

        // ——————————————————————————————— 时间文案
        long now = 1_700_000_000_000L;
        check("刚刚", "刚刚".equals(DirBox.ago(now - 5_000, now)), DirBox.ago(now - 5_000, now));
        check("分钟", "3 分钟前".equals(DirBox.ago(now - 180_000, now)), DirBox.ago(now - 180_000, now));
        check("小时", "5 小时前".equals(DirBox.ago(now - 5 * 3_600_000L, now)), DirBox.ago(now - 5 * 3_600_000L, now));
        check("天", "3 天前".equals(DirBox.ago(now - 3 * 86_400_000L, now)), DirBox.ago(now - 3 * 86_400_000L, now));
        check("从没写过", "还没有".equals(DirBox.ago(0, now)), DirBox.ago(0, now));
        check("时间在未来也不出错", "刚刚".equals(DirBox.ago(now + 60_000, now)), DirBox.ago(now + 60_000, now));

        // ——————————————————————————————— 并进好友表
        File root = freshRoot();
        MsgStore local = new MsgStore(root, "me");
        check("新设备一开始是空的", local.friends().isEmpty(), local.friends().size() + "");

        DirBox.Snap snap = DirBox.latest(chain, seed1);
        int n = local.applySnapshot(snap);
        check("并进来 2 个人", n == 2, n + "");
        check("好友表真的有了", local.friends().size() == 2, local.friends().size() + "");
        check("备注也进来了", "楼下老王".equals(local.friend("id-a").remark), local.friend("id-a").remark);
        check("导入后记下 ts", local.dirTs() == 2000L, local.dirTs() + "");
        check("导入不算「本地改过」", !local.dirDirty(), "dirty 被置上了");

        // 再并一次同样的快照：不应重复
        int n2 = local.applySnapshot(snap);
        check("同一份不重复导", n2 == 0 && local.friends().size() == 2, n2 + " / " + local.friends().size());

        // 更旧的快照不覆盖
        DirBox.Snap older = new DirBox.Snap();
        older.ts = 500L;
        older.hash = "old";
        older.list = new ArrayList<Chat.Friend>();
        older.list.add(friend("id-zzz", "老数据", "", "PUB-Z", "", 1));
        check("旧快照不覆盖", local.applySnapshot(older) == 0 && local.friend("id-zzz") == null, "被覆盖了");

        // 本地有未发布改动时，链上快照不许覆盖
        local.setRemark("id-a", "刚改的备注");
        check("改备注之后 dirty", local.dirDirty(), "没置 dirty");
        DirBox.Snap newer = new DirBox.Snap();
        newer.ts = 8000L;
        newer.hash = "newer";
        newer.list = new ArrayList<Chat.Friend>();
        newer.list.add(friend("id-a", "小明", "旧备注", "PUB-A", "", 1));
        int n3 = local.applySnapshot(newer);
        check("dirty 时拒绝覆盖", n3 == 0 && "刚改的备注".equals(local.friend("id-a").remark),
                n3 + " / " + local.friend("id-a").remark);

        // 发布
        check("有改动 + 有好友 → 该发", local.shouldPublish(System.currentTimeMillis()), "不发");
        local.markPublished(9000L, "h9000");
        check("发完之后不再 dirty", !local.dirDirty(), "还是 dirty");
        check("不再重复发", !local.shouldPublish(System.currentTimeMillis(), true), "又发了一次");
        check("记下了 ts", local.dirTs() == 9000L, local.dirTs() + "");

        // 重建：dir.txt 要能读回来
        MsgStore again = new MsgStore(root, "me");
        check("重启后仍记得上链时间", again.dirTs() == 9000L, again.dirTs() + "");
        check("重启后不算 dirty", !again.dirDirty(), "重启后变 dirty 了");

        // 同一个手机换账号：不能继承上一位的上链时间
        MsgStore otherAcc = new MsgStore(root, "another-id");
        check("换账号后不认上一位的上链时间", otherAcc.dirTs() == 0, otherAcc.dirTs() + "");

        // 空表不发布
        MsgStore empty = new MsgStore(freshRoot(), "me2");
        empty.touchDir();
        check("空表不发（免得覆盖真表）", !empty.shouldPublish(System.currentTimeMillis(), true), "空表也发了");

        // 并进来的人不被删：本地独有的保留
        MsgStore mix = new MsgStore(freshRoot(), "me");
        mix.upsert(friend("id-local", "本地新加的", "", "PUB-L", "", 1));
        mix.markPublished(1L, "x");     // 假装已经发布过，清掉 dirty
        DirBox.Snap s4 = new DirBox.Snap();
        s4.ts = 5000L;
        s4.hash = "h4";
        s4.list = new ArrayList<Chat.Friend>();
        s4.list.add(friend("id-a", "小明", "", "PUB-A", "", 1));
        mix.applySnapshot(s4);
        check("本地独有的人不被链上快照删掉",
                mix.friends().size() == 2 && mix.friend("id-local") != null,
                mix.friends().size() + "");

        System.out.println(fail == 0
                ? "  → " + pass + " 项通过"
                : "  → " + pass + " 项通过，" + fail + " 项失败");
        if (fail > 0) System.exit(1);
    }

    /** 把 base64 中间某个字符换掉，模拟传输中被改了一个字节 */
    static String flipOne(String b64) {
        char[] cs = b64.toCharArray();
        int i = cs.length / 2;
        cs[i] = cs[i] == 'A' ? 'B' : 'A';
        return new String(cs);
    }
}
