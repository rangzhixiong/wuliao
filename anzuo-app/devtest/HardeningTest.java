import com.anzuo.app.*;

import java.io.File;
import java.util.List;

/**
 * 安全加固回归（v1.05）。
 *
 * 这一组盯的都是「代码里没有、但网上有人发个包就出事」的口子：
 *   ① GETF/FIL 的 hash 不校验 → ../../etc/passwd 当文件名用，服务器任意文件被读走；
 *   ② Bencode 不设防 → 对端说「这个串 2GB」就真分配 2GB（OOM 是 Error，外层
 *      catch(Exception) 接不住），或 5000 层嵌套把栈打穿；
 *   ③ 日志打消息正文 → 桥的日志谁登服务器谁都能读，等于把聊天记录送人；
 *   ④ MsgStore.list() 返回缓存本体 → 界面遍历途中 append，主线程 CME 崩溃；
 *   ⑤ readLine 不限长 → 对端一个不带换行的流把内存吃光。
 *
 * 每条都对应一次真实修复，断言不能删：删了就是把口子重新打开。
 */
public class HardeningTest {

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

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. 媒体 hash 必须是 32 位 hex（挡路径穿越） ==");
        check("正常 hash 通过", Media.validHash("0123456789abcdef0123456789abcdef"), "");
        check("全 f 通过", Media.validHash("ffffffffffffffffffffffffffffffff"), "");
        check("../.. 拒绝", !Media.validHash("../../etc/passwd"), "放行了");
        check(".. 拒绝", !Media.validHash(".."), "放行了");
        check("空串拒绝", !Media.validHash(""), "放行了");
        check("null 拒绝", !Media.validHash(null), "放行了");
        check("大写 hex 拒绝", !Media.validHash("0123456789ABCDEF0123456789ABCDEF"), "放行了");
        check("31 位拒绝", !Media.validHash("0123456789abcdef0123456789abcde"), "放行了");
        check("33 位拒绝", !Media.validHash("0123456789abcdef0123456789abcdef0"), "放行了");
        check("夹斜杠拒绝", !Media.validHash("0123456789abcdef/123456789abcdef"), "放行了");
        check("夹点拒绝", !Media.validHash("0123456789abcdef..23456789abcdef"), "放行了");
        check("空白拒绝", !Media.validHash("0123456789abcdef 123456789abcdef"), "放行了");

        File root = new File(System.getProperty("java.io.tmpdir"), "hard-media-" + System.nanoTime());
        Media media = new Media(root);
        check("file() 对穿越串返回 null", media.file("../../etc/passwd") == null, "拿到了 File 对象");
        check("part() 对穿越串返回 null", media.part("../x") == null, "拿到了 File 对象");
        check("writeChunk 拒绝非法 hash", !media.writeChunk("../../x", 0, new byte[4]), "写进去了");
        check("readRange 对非法 hash 返回 null", media.readRange("..", 0, 8) == null, "读出来了");
        deleteTree(root);

        System.out.println("== 2. Bencode：恶意输入必须是可控异常，不是 OOM/爆栈 ==");
        // 2.1 嵌套过深（12 层 > MAX_DEPTH 8）
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 12; i++) deep.append('l');
        for (int i = 0; i < 12; i++) deep.append('e');
        boolean threw = false, isException = false;
        try {
            Bencode.decode(deep.toString());
        } catch (Throwable t) {
            threw = true;
            isException = t instanceof Exception;
        }
        check("12 层嵌套被拒", threw, "解析成功了");
        check("12 层嵌套抛的是 Exception 不是 Error", isException, "抛了 Error");

        // 2.2 巨大长度前缀：以前会 new byte[999999999] 直接 OOM
        threw = false; isException = false;
        try {
            Bencode.decode("999999999:abc");
        } catch (Throwable t) {
            threw = true;
            isException = t instanceof Exception;
        }
        check("10 亿长度前缀被拒（不分配内存）", threw, "解析成功了");
        check("巨大长度抛的是 Exception 不是 Error", isException, "抛了 Error");

        // 2.3 负数长度
        threw = false;
        try {
            Bencode.decode("-5:abc");
        } catch (Throwable t) {
            threw = t instanceof Exception;
        }
        check("负数长度被拒", threw, "解析成功了");

        // 2.4 截断输入：说好 5 字节只给 2 字节
        threw = false;
        try {
            Bencode.decode("5:ab");
        } catch (Throwable t) {
            threw = t instanceof Exception;
        }
        check("截断的字节串被拒", threw, "解析成功了");

        // 2.5 没闭合的列表
        threw = false;
        try {
            Bencode.decode("li1e");
        } catch (Throwable t) {
            threw = t instanceof Exception;
        }
        check("没闭合的列表被拒", threw, "解析成功了");

        // 2.6 正常输入必须仍然解析得出（不能把门焊死）
        Object ok = Bencode.decode("d1:ai1e1:b1:xe");
        check("正常字典照常解析", ok instanceof java.util.Map, "解析失败");

        System.out.println("== 3. 日志摘要不含正文 ==");
        Chat.Msg txt = Chat.make("aaa", "bbb", Chat.TEXT, "今晚八点老地方见", "", 0, 0, 1000);
        String lp = Chat.logPreview(txt);
        check("文本正文不出现在日志摘要里", !lp.contains("今晚八点") && !lp.contains("老地方"), lp);
        check("日志摘要只报长度", lp.contains("字"), lp);
        Chat.Msg img = Chat.make("aaa", "bbb", Chat.IMAGE, "这是配文",
                "0123456789abcdef0123456789abcdef", 1234, 0, 1000);
        String li = Chat.logPreview(img);
        check("图片配文不出现在日志摘要里", !li.contains("这是配文"), li);
        Chat.Msg voice = Chat.make("aaa", "bbb", Chat.VOICE, "",
                "0123456789abcdef0123456789abcdef", 1234, 5000, 1000);
        check("语音摘要只带时长", Chat.logPreview(voice).contains("5″"), Chat.logPreview(voice));
        check("preview() 仍给界面原文（没被误伤）",
                Chat.preview(txt).equals("今晚八点老地方见"), Chat.preview(txt));

        System.out.println("== 4. list() 返回快照，append 不会改旧列表 ==");
        File sroot = new File(System.getProperty("java.io.tmpdir"), "hard-store-" + System.nanoTime());
        MsgStore st = new MsgStore(sroot, "me-me");
        Chat.Msg m1 = Chat.make("me-me", "peer", Chat.TEXT, "1", "", 0, 0, 1000);
        Chat.Msg m2 = Chat.make("me-me", "peer", Chat.TEXT, "2", "", 0, 0, 2000);
        st.append("peer", m1);
        st.append("peer", m2);
        List<Chat.Msg> snap = st.list("peer");
        check("快照两条", snap.size() == 2, snap.size() + " 条");
        // 拿着旧快照的同时往存储里加：以前这里是 ConcurrentModificationException
        boolean cme = false;
        try {
            st.append("peer", Chat.make("me-me", "peer", Chat.TEXT, "3", "", 0, 0, 3000));
            int seen = 0;
            for (Chat.Msg m : snap) if (m != null) seen++;     // 遍历旧快照
            check("旧快照仍是 2 条（append 不会污染它）", snap.size() == 2 && seen == 2,
                    snap.size() + " 条");
        } catch (java.util.ConcurrentModificationException e) {
            cme = true;
        }
        check("遍历快照时 append 不抛 CME", !cme, "抛了 ConcurrentModificationException");
        check("存储里是 3 条", st.list("peer").size() == 3, st.list("peer").size() + " 条");
        deleteTree(sroot);

        System.out.println("== 5. readLine 超长行会被切断连接 ==");
        int over = Net.LineReader.MAX_LINE + 64;
        byte[] flood = new byte[over];
        java.util.Arrays.fill(flood, (byte) 'x');
        java.io.ByteArrayInputStream bin = new java.io.ByteArrayInputStream(flood);
        Net.LineReader lr = new Net.LineReader(bin);
        threw = false;
        try {
            lr.readLine();
        } catch (Throwable t) {
            threw = t instanceof java.io.IOException;
        }
        check("超过 MAX_LINE 的行抛 IOException", threw, "没有报错（内存会被吃光）");
        // 正常行照旧
        java.io.ByteArrayInputStream okIn = new java.io.ByteArrayInputStream("hello\n".getBytes("UTF-8"));
        Net.LineReader lr2 = new Net.LineReader(okIn);
        check("正常行照常读出", "hello".equals(lr2.readLine()), "读失败");

        System.out.println();
        System.out.println("通过 " + pass + " 项，失败 " + fail + " 项");
        if (fail > 0) System.exit(1);
    }

    static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] fs = f.listFiles();
        if (fs != null) for (File x : fs) deleteTree(x);
        f.delete();
    }
}
