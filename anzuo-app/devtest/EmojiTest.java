import com.anzuo.app.*;

import java.io.File;
import java.util.List;

/** 表情与铃声的桌面单测：不碰 Android，只验纯逻辑 */
public class EmojiTest {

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
        System.out.println("== 1. 表情表 ==");
        check("分组数与名字对得上", Emoji.groupCount() == Emoji.NAMES.length,
                Emoji.groupCount() + " vs " + Emoji.NAMES.length);

        boolean sizeOk = true, emptyOk = true;
        java.util.Set<String> seen = new java.util.HashSet<String>();
        int dup = 0;
        for (int i = 0; i < Emoji.groupCount(); i++) {
            String[] g = Emoji.group(i);
            if (g.length != 40) sizeOk = false;
            for (String s : g) {
                if (s == null || s.trim().isEmpty()) emptyOk = false;
                if (s != null && !seen.add(s)) dup++;
            }
        }
        check("每组 40 个（8 列 × 5 行）", sizeOk, "有组长度不对");
        check("没有空项", emptyOk, "有空字符串");
        check("没有跨组重复", dup == 0, dup + " 个重复");

        System.out.println();
        System.out.println("== 2. 纯表情判定 ==");
        check("单个笑脸是纯表情", Emoji.isEmojiOnly("😀"), "false");
        check("多个笑脸是纯表情", Emoji.isEmojiOnly("😀😀😀"), "false");
        check("带空格仍是纯表情", Emoji.isEmojiOnly("😀 😀"), "false");
        check("带变体选择符仍是纯表情", Emoji.isEmojiOnly("❤\uFE0F"), "false");
        check("夹汉字就不是", !Emoji.isEmojiOnly("你好😀"), "true");
        check("夹数字就不是", !Emoji.isEmojiOnly("😀1"), "true");
        check("空串不是", !Emoji.isEmojiOnly(""), "true");
        check("null 不是", !Emoji.isEmojiOnly(null), "true");
        check("超过 12 个不当纯表情", !Emoji.isEmojiOnly("😀😀😀😀😀😀😀😀😀😀😀😀😀"), "true");

        System.out.println();
        System.out.println("== 3. 字号分级 ==");
        check("1 个最大", Emoji.bubbleSp("😀") > Emoji.bubbleSp("😀😀"), "没有分级");
        check("很多个回落中间档", Emoji.bubbleSp("😀😀😀😀😀") == 22f, Emoji.bubbleSp("😀😀😀😀😀") + "");
        check("文字走常规", Emoji.bubbleSp("晚上八点老地方") == 14.5f, "不是 14.5");

        System.out.println();
        System.out.println("== 4. 表情能过协议 ==");
        byte[] seed = new byte[32];
        for (int i = 0; i < 32; i++) seed[i] = (byte) (i * 7 + 3);
        String me = Crypto.accountId(seed);
        byte[] seedB = new byte[32];
        for (int i = 0; i < 32; i++) seedB[i] = (byte) (i * 11 + 5);
        String peer = Crypto.accountId(seedB);

        Chat.Msg m = Chat.make(me, peer, Chat.TEXT, "晚安 🌙❤\uFE0F", "", 0, 0, 1764300000000L);
        m.sig = Crypto.sign(seed, Chat.canon(m));
        Chat.Msg back = Chat.dec(Chat.enc(m));
        check("编码往返后表情还在", back != null && "晚安 🌙❤\uFE0F".equals(back.body),
                back == null ? "解析成 null" : back.body);
        check("往返后 id 不变", back != null && back.id.equals(m.id),
                back == null ? "null" : (back.id + " vs " + m.id));

        File root = new File(System.getProperty("java.io.tmpdir"), "anzuo-emoji-" + System.nanoTime());
        root.mkdirs();
        MsgStore st = new MsgStore(root, me);
        st.append(peer, m);
        List<Chat.Msg> l = st.list(peer);
        check("落盘后还能读回来", l.size() == 1 && "晚安 🌙❤\uFE0F".equals(l.get(0).body),
                l.isEmpty() ? "0 条" : l.get(0).body);

        System.out.println();
        System.out.println("== 5. 致爱丽丝 ==");
        check("A4 = 440Hz", Math.abs(Tune.freq("A4") - 440.0) < 0.01, Tune.freq("A4") + "");
        check("E5 ≈ 659.26Hz", Math.abs(Tune.freq("E5") - 659.26) < 0.05, Tune.freq("E5") + "");
        check("D#5 ≈ 622.25Hz", Math.abs(Tune.freq("D#5") - 622.25) < 0.05, Tune.freq("D#5") + "");
        check("A3 是 A4 的一半", Math.abs(Tune.freq("A3") - 220.0) < 0.01, Tune.freq("A3") + "");
        check("认不出的返回 0", Tune.freq("XYZ") == 0, Tune.freq("XYZ") + "");
        check("乐谱有 27 个音符", Tune.noteCount() == 27, Tune.noteCount() + "");

        short[] pcm = Tune.pcm(16000, Tune.UNIT_MS, 0.7);
        check("合成了波形", pcm.length > 16000, pcm.length + " 采样");
        int peak = 0;
        boolean allZero = true;
        for (short s : pcm) {
            peak = Math.max(peak, Math.abs(s));
            if (s != 0) allZero = false;
        }
        check("不是静音", !allZero, "全零");
        check("峰值不削顶", peak > 1000 && peak < 32767, "peak=" + peak);

        // 同一个音重复合成必须一模一样：铃声每次不同会显得像 bug
        short[] pcm2 = Tune.pcm(16000, Tune.UNIT_MS, 0.7);
        boolean same = pcm.length == pcm2.length;
        if (same) for (int i = 0; i < pcm.length; i++) if (pcm[i] != pcm2[i]) { same = false; break; }
        check("合成结果可复现", same, "两次不一样");

        System.out.println();
        System.out.println(pass + " 项通过，" + fail + " 项失败");
        if (fail > 0) System.exit(1);
    }
}
