import com.anzuo.app.*;

import java.util.Arrays;

/**
 * 「短语就是身份」的单测（D67）。
 *
 * 这一条以前是假的：seed 随机生成，短语只把它加密保存在本机。
 * 结果就是卸载重装之后，界面上写着「短语是唯一凭据」，实际却什么都解不开，
 * 只能创建一个新账号——用户看到的现象就是「装完不能登录」。
 *
 * 现在 seed = PBKDF2(短语, 固定盐)，于是下面这几条必须成立，
 * 否则「换台手机输 6 个词就能回来」这句承诺仍然是空的。
 */
public class PhraseTest {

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

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    public static void main(String[] a) throws Exception {
        String phrase = "abandon ability able about above absent";

        System.out.println("== 1. 同一句话，任何设备派生同一串 ==");
        byte[] s1 = Crypto.seedFromPhrase(phrase);
        byte[] s2 = Crypto.seedFromPhrase(phrase);
        check("两次派生完全相同", Arrays.equals(s1, s2), hex(s1) + " vs " + hex(s2));
        check("长度是 32 字节（AES-256 的种子）", s1.length == 32, s1.length + "");
        check("不是全零（PBKDF2 真的跑了）", !hex(s1).matches("0+"), hex(s1));
        check("ID 由 seed 决定，也相同",
                Crypto.accountId(s1).equals(Crypto.accountId(s2)),
                Crypto.accountId(s1));

        System.out.println("== 2. 大小写、多余空格不影响身份 ==");
        byte[] up = Crypto.seedFromPhrase("  ABANDON   Ability able about above ABSENT  ");
        check("大小写与空格被归一化", Arrays.equals(s1, up), hex(up));

        System.out.println("== 3. 换一个词就是另一个人 ==");
        byte[] other = Crypto.seedFromPhrase("abandon ability able about above absurd");
        check("seed 不同", !Arrays.equals(s1, other), "不该相同");
        check("ID 不同", !Crypto.accountId(s1).equals(Crypto.accountId(other)),
                Crypto.accountId(other));

        System.out.println("== 4. 新设备靠派生拿回同一把钥匙（信封只是缓存） ==");
        // 注册那台设备做的事：派生 seed → 存一份加密信封
        String env = Crypto.seal(phrase, s1, "海风");
        // 新设备只有短语：派生出来的必须就是信封里那一把
        byte[] fresh = Crypto.seedFromPhrase(phrase);
        check("派生结果 == 信封里的 seed", Arrays.equals(s1, fresh), hex(fresh));

        String[] opened = Crypto.open(phrase, env);
        check("信封也还能解开（同机解锁照旧）", opened != null && opened[0].equals(hex(s1)),
                opened == null ? "解不开" : opened[0]);
        check("名字跟着信封走", opened != null && opened[1].equals("海风"),
                opened == null ? "解不开" : opened[1]);

        System.out.println("== 5. 错的短语不会悄悄变成另一个账号 ==");
        String[] bad = Crypto.open("abandon ability able about above absurd", env);
        check("别的短语解不开这个信封", bad == null, bad == null ? "" : "竟然解开了");
        byte[] wrong = Crypto.seedFromPhrase("abandon ability able about above absurd");
        check("误输入的派生 ID 与原账号不同（界面据此拒绝）",
                !Crypto.accountId(wrong).equals(Crypto.accountId(s1)),
                "两个 ID 相同就糟了");

        System.out.println("== 6. 派生耗时可以接受 ==");
        long t0 = System.currentTimeMillis();
        for (int i = 0; i < 3; i++) Crypto.seedFromPhrase(phrase + " " + i);
        long dt = System.currentTimeMillis() - t0;
        // 这条不是性能基准，是「防止有人把 PBKDF2 的迭代次数悄悄抬一个数量级」的护栏。
        // 绝对耗时取决于机器：同一份代码在一台开发机上三次约 1.2 s，在另一台跑到过 6.3 s，
        // 卡 6 s 会变成「换台电脑就红」的假警报。20 s 仍能在迭代数被改成 120 万时报警。
        check("三次派生 < 20000 ms（护栏：迭代数别被改成天文数字）", dt < 20000, dt + " ms");
        System.out.println("     三次 " + dt + " ms，平均 " + (dt / 3) + " ms");

        System.out.println();
        System.out.println("通过 " + pass + " 项，失败 " + fail + " 项");
        if (fail > 0) System.exit(1);
    }
}
