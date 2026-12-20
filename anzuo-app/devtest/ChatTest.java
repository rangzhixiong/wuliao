import com.anzuo.app.*;

import java.io.File;
import java.io.FileOutputStream;
import java.util.List;

/** 通信层的桌面单测：签名、编码、存储、分块媒体。不需要 Android。 */
public class ChatTest {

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

    public static void main(String[] a) throws Exception {
        System.out.println("== 1. 密钥与身份 ==");
        byte[] seed = new byte[32];
        for (int i = 0; i < 32; i++) seed[i] = (byte) (i * 7 + 3);

        String pub1 = Crypto.pubB64(seed);
        String pub2 = Crypto.pubB64(seed);
        check("同一 seed 派生同一公钥", pub1.equals(pub2) && !pub1.isEmpty(), pub1.length() + "");

        String id1 = Crypto.accountId(seed);
        String id2 = Crypto.accountId(seed);
        check("账号 ID 可复现", id1.equals(id2), id1 + " vs " + id2);
        check("账号 ID 长度 40（20 字节 hex）", id1.length() == 40, id1.length() + "");
        check("ID 就是公钥的哈希", Crypto.idFromPub(pub1).equals(id1), Crypto.idFromPub(pub1));

        byte[] seed2 = new byte[32];
        for (int i = 0; i < 32; i++) seed2[i] = (byte) (i * 11 + 5);
        String idB = Crypto.accountId(seed2);
        String pubB = Crypto.pubB64(seed2);
        check("不同 seed 得到不同 ID", !id1.equals(idB), id1 + "/" + idB);

        System.out.println();
        System.out.println("== 2. 消息签名 ==");
        long ts = 1764300000000L;
        Chat.Msg m = Chat.make(id1, idB, Chat.TEXT, "晚上八点老地方", "", 0, 0, ts);
        m.sig = Crypto.sign(seed, Chat.canon(m));
        check("签名非空", !m.sig.isEmpty(), "空");
        check("自己签的名能验过", Crypto.verify(pub1, Chat.canon(m), m.sig), "验签失败");

        Chat.Msg tampered = Chat.make(id1, idB, Chat.TEXT, "晚上九点老地方", "", 0, 0, ts);
        check("改了正文则验签失败", !Crypto.verify(pub1, Chat.canon(tampered), m.sig), "篡改被接受");
        check("用别人的公钥验不过", !Crypto.verify(pubB, Chat.canon(m), m.sig), "冒名被接受");

        Chat.Msg forged = Chat.make(id1, idB, Chat.TEXT, "我是 A", "", 0, 0, ts);
        forged.sig = Crypto.sign(seed2, Chat.canon(forged));   // B 冒充 A
        check("B 冒充 A 会被拒", !Chat.verify(forged, pubB), "冒充被接受");

        Chat.Msg good = Chat.make(id1, idB, Chat.TEXT, "我是 A", "", 0, 0, ts);
        good.sig = Crypto.sign(seed, Chat.canon(good));
        check("Chat.verify 正常放行", Chat.verify(good, pub1), "被误拒");

        System.out.println();
        System.out.println("== 3. 消息编解码 ==");
        Chat.Msg weird = Chat.make(id1, idB, Chat.TEXT, "带\t制表符\n和换行\\反斜杠", "", 0, 0, ts);
        weird.sig = Crypto.sign(seed, Chat.canon(weird));
        String line = Chat.enc(weird);
        check("编码后不含裸换行", line.indexOf('\n') < 0, line);
        Chat.Msg back = Chat.dec(line);
        check("解码成功", back != null, "null");
        check("正文原样还原", back != null && back.body.equals(weird.body), back == null ? "" : back.body);
        check("id 与原消息一致", back != null && back.id.equals(weird.id), "id 变了");
        check("解码后签名仍有效", back != null && Chat.verify(back, pub1), "验签失败");

        check("字段数不对的行被丢弃", Chat.dec("1\ta\tb") == null, "被接受");
        check("版本号不对被丢弃", Chat.dec("9\t" + "x\t") == null, "被接受");
        check("空行不抛异常", Chat.dec(null) == null && Chat.dec("") == null, "抛异常");

        System.out.println();
        System.out.println("== 4. 消息存储 ==");
        File tmp = File.createTempFile("anzuo-chat", "");
        tmp.delete();
        tmp.mkdirs();
        MsgStore st = new MsgStore(tmp, id1);

        Chat.Friend fb = new Chat.Friend();
        fb.id = idB;
        fb.name = "老李";
        fb.pub = pubB;
        fb.addr = "192.168.1.9:47821";
        st.upsert(fb);
        check("好友写入后能读回", st.friend(idB) != null && st.friend(idB).name.equals("老李"), "丢失");

        Chat.Msg m1 = Chat.make(id1, idB, Chat.TEXT, "第一条", "", 0, 0, ts);
        m1.sig = Crypto.sign(seed, Chat.canon(m1));
        st.append(idB, m1);
        st.append(idB, m1);          // 重复写入
        check("重复消息按 id 去重", st.list(idB).size() == 1, st.list(idB).size() + " 条");
        check("自己发的标记为 out", st.list(idB).get(0).out, "out=false");
        check("未确认的消息进待发队列", st.pending(idB).size() == 1, st.pending(idB).size() + "");

        st.ack(m1.id);
        check("确认后移出待发队列", st.pending(idB).isEmpty(), st.pending(idB).size() + "");
        check("确认状态持久化", st.isAcked(m1.id), "false");

        Chat.Msg m2 = Chat.make(idB, id1, Chat.TEXT, "收到", "", 0, 0, ts + 1000);
        m2.sig = Crypto.sign(seed2, Chat.canon(m2));
        st.append(idB, m2);
        check("未读数为 1", st.unread(idB) == 1, st.unread(idB) + "");
        st.markRead(idB);
        check("标记已读后归零", st.unread(idB) == 0, st.unread(idB) + "");
        check("消息按时间排序", st.list(idB).get(0).ts < st.list(idB).get(1).ts, "顺序错");

        // 重开一个实例，验证落盘
        MsgStore re = new MsgStore(tmp, id1);
        check("重开后消息仍在", re.list(idB).size() == 2, re.list(idB).size() + "");
        check("重开后好友仍在", re.friend(idB) != null, "丢失");
        check("重开后 ack 状态仍在", re.isAcked(m1.id), "丢失");
        check("maxTsFrom 只算对方发的", re.maxTsFrom(idB) == ts + 1000, re.maxTsFrom(idB) + "");

        System.out.println();
        System.out.println("== 5. 朋友圈 ==");
        Chat.Post p = Chat.makePost(id1, "我", "今天试了试新版本", "", 0, ts);
        p.sig = Crypto.sign(seed, Chat.canon(p));
        check("帖子验签通过", Chat.verify(p, pub1), "失败");
        check("帖子入库", st.addPost(p), "失败");
        check("重复帖子被忽略", !st.addPost(p), "重复入库");
        Chat.Post fake = Chat.makePost(id1, "我", "删掉一句", "", 0, ts);
        fake.sig = Crypto.sign(seed2, Chat.canon(fake));
        check("别人伪造我的帖子被拒", !Chat.verify(fake, pubB), "被接受");

        System.out.println();
        System.out.println("== 6. 媒体分块 ==");
        Media md = new Media(tmp);
        byte[] blob = new byte[200 * 1024];
        for (int i = 0; i < blob.length; i++) blob[i] = (byte) (i * 31);
        String h = md.putBytes(blob);
        check("媒体入库并返回哈希", !h.isEmpty() && md.has(h), h);
        check("体积正确", md.size(h) == blob.length, md.size(h) + "");
        byte[] mid = md.readRange(h, 1000, 500);
        check("按偏移读取正确", mid != null && mid.length == 500 && mid[0] == blob[1000], "偏移错");

        // 模拟接收端：分块写入另一个仓库
        File tmp2 = File.createTempFile("anzuo-media", "");
        tmp2.delete();
        tmp2.mkdirs();
        Media rx = new Media(tmp2);
        int off = 0;
        while (off < blob.length) {
            int n = Math.min(Media.CHUNK, blob.length - off);
            byte[] chunk = new byte[n];
            System.arraycopy(blob, off, chunk, 0, n);
            rx.writeChunk(h, off, chunk);
            off += n;
        }
        check("分块收齐后校验通过", rx.finish(h), "校验失败");
        check("收完的文件可读且一致", rx.has(h) && rx.size(h) == blob.length, rx.size(h) + "");

        // 损坏一块
        Media bad = new Media(tmp2);
        bad.writeChunk("deadbeefdeadbeefdeadbeefdeadbeef", 0, new byte[]{1, 2, 3});
        check("哈希不符时 finish 失败并清理", !bad.finish("deadbeefdeadbeefdeadbeefdeadbeef"), "被接受");

        System.out.println();
        System.out.println("== 7. 预览文案与上限 ==");
        Chat.Msg img = Chat.make(id1, idB, Chat.IMAGE, "", "ab", 1024, 0, ts);
        check("图片预览", Chat.preview(img).startsWith("[图片]"), Chat.preview(img));
        Chat.Msg voice = Chat.make(id1, idB, Chat.VOICE, "", "cd", 4096, 7300, ts);
        check("语音预览含秒数", Chat.preview(voice).contains("7″"), Chat.preview(voice));
        check("视频上限是 100 MB", Chat.MAX_VIDEO == 100L * 1024 * 1024, Chat.MAX_VIDEO + "");

        System.out.println();
        System.out.println("通过 " + pass + " 项，失败 " + fail + " 项");
        if (fail > 0) System.exit(1);
    }
}
