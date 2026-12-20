package pcnode;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.SecureRandom;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 密码学层。
 * 生产规格要求 Argon2id（需求说明 10.2）；原型用系统自带的 PBKDF2-HMAC-SHA256 代替，
 * 迭代次数 12 万，仅作演示——两者都只是"抬高单次猜测成本"，不改变熵决定一切的结论。
 */
public class Crypto {

    private static final List<String> WORDS = new ArrayList<String>();
    private static final SecureRandom RNG = new SecureRandom();
    public static final int PBKDF2_ITER = 120000;

    /**
     * 加载 BIP39 英文词表（与安卓端 assets/words.txt 逐字节一致）。
     * 短语派生依赖这份词表——两边不一致，同一短语会算出不同账号。
     * 优先从外部文件 words.txt 读（可替换），其次 classpath（打进 jar），最后兜底。
     */
    public static synchronized void initWords() {
        if (!WORDS.isEmpty()) return;
        InputStream in = null;
        // 1) 工作目录 / jar 同级目录的 words.txt
        File f = new File("words.txt");
        if (f.exists()) {
            try { in = new FileInputStream(f); } catch (Exception e) { }
        }
        // 2) classpath（打进 jar 里的 /words.txt）
        if (in == null) in = Crypto.class.getResourceAsStream("/words.txt");
        if (in != null) {
            try {
                BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
                String line;
                while ((line = r.readLine()) != null) {
                    line = line.trim();
                    if (!line.isEmpty()) WORDS.add(line);
                }
                r.close();
            } catch (Exception e) { }
        }
        if (!WORDS.isEmpty()) return;
        // 兜底：至少能启动（仅 22 词，够测试，不够正式用）
        //
        // 这个兜底曾经静默生效过一次：重新打包 jar 时忘了把 words.txt 打进去，
        // 结果 wordCount 只有 22，newPhrase() 生成的新账号熵只剩 ~28 位，
        // 而用户用词表里的词输短语又全被判「不在词表」——登录页永远说短语不对。
        // 现在它必须吵出来，不能再悄悄降级。
        String[] fb = {"abandon", "ability", "able", "about", "above", "absent", "absorb",
                "abstract", "absurd", "abuse", "access", "accident", "account", "accuse",
                "achieve", "acid", "acoustic", "acquire", "across", "act", "action", "actor"};
        WORDS.addAll(Arrays.asList(fb));
        System.err.println("[词表] 严重：找不到 words.txt，已退回 22 词兜底。"
                + "新生成的短语熵极低，且大部分真实短语会被判为非法。请把 words.txt 放进 jar 或工作目录。");
    }

    public static int wordCount() {
        initWords();
        return WORDS.size();
    }

    /** 系统生成 6 词短语：2048^6 = 2^66 */
    public static String newPhrase() {
        initWords();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            if (i > 0) sb.append(' ');
            sb.append(WORDS.get(RNG.nextInt(WORDS.size())));
        }
        return sb.toString();
    }

    public static boolean validWord(String w) {
        initWords();
        return WORDS.contains(w.toLowerCase());
    }

    public static String normalize(String phrase) {
        return phrase.trim().toLowerCase().replaceAll("[^a-z ]", "").replaceAll("\\s+", " ");
    }

    public static byte[] random(int n) {
        byte[] b = new byte[n];
        RNG.nextBytes(b);
        return b;
    }

    public static byte[] derive(String phrase, byte[] salt, int iter) {
        try {
            char[] pw = normalize(phrase).toCharArray();
            SecretKeyFactory f;
            try {
                f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            } catch (Exception e) {
                f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1");
            }
            PBEKeySpec spec = new PBEKeySpec(pw, salt, iter, 256);
            SecretKey k = f.generateSecret(spec);
            return k.getEncoded();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * 由短语确定性派生 seed —— 「短语就是身份」的实现（D67）。
     *
     * 之前 seed 是 random(32)，短语只用来把它**加密**存进本地信封。
     * 那等于：信封丢了（卸载、换机、应用数据被清），短语就什么也解不开，
     * 账号彻底找不回来——而界面上写的是「短语是唯一凭据」，名不副实。
     *
     * 现在改成 PBKDF2(短语, 固定盐)。固定盐让任何设备算出来的都是同一串，
     * 于是「输入 6 个词 → 得到同一个账号 ID」在数学上成立，不需要任何服务器
     * 或本地残留。信封仍然保留：它同时充当「这句话对不对」的校验器
     * （AES-GCM 解不开就是错的），也让同机解锁不必重新走派生。
     *
     * 代价写在明处：谁拿到这 6 个词，谁就是这个账号。这正是设计意图
     * （66 位熵、不可找回、不可改），但也意味着短语不能截图、不能发聊天记录。
     */
    public static byte[] seedFromPhrase(String phrase) {
        return derive(phrase, ID_SALT, PBKDF2_ITER);
    }

    /** 派生身份用的固定盐。**一旦发布就不能改**：改了所有账号都会变成新号 */
    private static final byte[] ID_SALT = saltOf("anzuo-id-v1");

    private static byte[] saltOf(String s) {
        try {
            return s.getBytes("UTF-8");
        } catch (Exception e) {
            return new byte[]{'a', 'n', 'z', 'u', 'o'};
        }
    }

    /** 信封：AES-GCM( k = PBKDF2(短语, salt),  明文 = seed ‖ 名字 ) */
    public static String seal(String phrase, byte[] seed, String name) {        try {
            byte[] salt = random(16);
            byte[] key = derive(phrase, salt, PBKDF2_ITER);
            byte[] iv = random(12);
            byte[] plain = (hex(seed) + "|" + name).getBytes("UTF-8");
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            byte[] ct = c.doFinal(plain);
            byte[] out = new byte[16 + 12 + ct.length];
            System.arraycopy(salt, 0, out, 0, 16);
            System.arraycopy(iv, 0, out, 16, 12);
            System.arraycopy(ct, 0, out, 28, ct.length);
            return Base64.encode(out);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** 返回 {seedHex, name}，失败返回 null */
    public static String[] open(String phrase, String envB64) {
        try {
            byte[] all = Base64.decode(envB64);
            byte[] salt = Arrays.copyOfRange(all, 0, 16);
            byte[] iv = Arrays.copyOfRange(all, 16, 28);
            byte[] ct = Arrays.copyOfRange(all, 28, all.length);
            byte[] key = derive(phrase, salt, PBKDF2_ITER);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            String plain = new String(c.doFinal(ct), "UTF-8");
            int i = plain.indexOf('|');
            if (i < 0) return null;
            return new String[]{plain.substring(0, i), plain.substring(i + 1)};
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 由 seed 确定性地派生签名密钥。
     *
     * 必须确定性：同一个 seed 在同一台设备上每次都要得到同一把密钥，
     * 否则解锁之后签出来的名对不上，历史消息全部验签失败。
     * 实际派生逻辑在 keyPair()（手动 EC 标量乘法），这里不再需要 SecureRandom。
     */
    private static KeyPair cachedKp;
    private static String cachedSeedHex = "";

    /**
     * 由 seed 确定性派生签名密钥对。
     *
     * 为什么不能走 KeyPairGenerator + SecureRandom：Android 上的 EC 密钥生成
     * （Conscrypt）会忽略 initialize 传入的 SecureRandom，改用系统熵源，
     * 于是同一个 seed 每次生成不同的密钥、不同的账号 ID——「每次启动 myId 都变」。
     * 这里改成纯确定性的方案：私钥标量 d = SHA-256(seed ‖ 域分隔符) mod n，
     * 公钥 Q = d·G 用 double-and-add 手算。任何设备、任何时刻、任何版本，
     * 同一个 seed 必然得到同一对密钥。
     */
    public static synchronized KeyPair keyPair(byte[] seed) {
        String h = hex(seed);
        if (cachedKp != null && h.equals(cachedSeedHex)) return cachedKp;
        try {
            KeyFactory kf = KeyFactory.getInstance("EC");
            java.security.spec.ECParameterSpec params = secp256r1();
            // 私钥标量：确定性哈希 + 计数器，理论上不会超界，但取模兜底
            BigInteger d = deriveScalar(seed, "anzuo-ec-v1");
            java.security.spec.ECPoint q = mulG(d);
            PrivateKey priv = kf.generatePrivate(new java.security.spec.ECPrivateKeySpec(d, params));
            PublicKey pub = kf.generatePublic(new java.security.spec.ECPublicKeySpec(q, params));
            KeyPair kp = new KeyPair(pub, priv);
            cachedKp = kp;
            cachedSeedHex = h;
            return kp;
        } catch (Exception e) {
            return null;
        }
    }

    /** secp256r1 曲线参数（NIST P-256），一次算好复用 */
    private static final BigInteger P = new BigInteger(
            "FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF", 16);
    private static final BigInteger N = new BigInteger(
            "FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16);
    private static final BigInteger A = new BigInteger(
            "FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFC", 16);
    private static final BigInteger B = new BigInteger(
            "5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B", 16);
    private static final BigInteger GX = new BigInteger(
            "6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296", 16);
    private static final BigInteger GY = new BigInteger(
            "4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5", 16);
    private static java.security.spec.ECParameterSpec paramsCache;

    private static java.security.spec.ECParameterSpec secp256r1() {
        if (paramsCache != null) return paramsCache;
        java.security.spec.EllipticCurve curve = new java.security.spec.EllipticCurve(
                new java.security.spec.ECFieldFp(P), A, B);
        paramsCache = new java.security.spec.ECParameterSpec(
                curve, new java.security.spec.ECPoint(GX, GY), N, 1);
        return paramsCache;
    }

    /** d = SHA-256(seed ‖ label) mod n，返回 [1, n-1] 之间的非零标量 */
    private static BigInteger deriveScalar(byte[] seed, String label) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(seed == null ? new byte[0] : seed);
            md.update(label.getBytes("UTF-8"));
            BigInteger d = new BigInteger(1, md.digest());
            d = d.mod(N.subtract(BigInteger.ONE)).add(BigInteger.ONE);
            return d;
        } catch (Exception e) {
            return BigInteger.ONE;
        }
    }

    /** Q = d·G，double-and-add，全用 mod p 的域运算 */
    private static java.security.spec.ECPoint mulG(BigInteger d) {
        BigInteger x = GX, y = GY;
        BigInteger rx = null, ry = null;       // 结果点（无穷远 = null）
        for (int i = d.bitLength() - 1; i >= 0; i--) {
            // 倍点
            if (rx != null) {
                BigInteger[] p2 = pointDouble(rx, ry);
                rx = p2[0];
                ry = p2[1];
            }
            // 加 G（当前位为 1）
            if (d.testBit(i)) {
                if (rx == null) {
                    rx = x;
                    ry = y;
                } else {
                    BigInteger[] p3 = pointAdd(rx, ry, x, y);
                    rx = p3[0];
                    ry = p3[1];
                }
            }
        }
        return new java.security.spec.ECPoint(rx, ry);
    }

    private static BigInteger[] pointDouble(BigInteger x, BigInteger y) {
        // m = (3x² + a) / (2y)  mod p
        BigInteger num = x.multiply(x).multiply(BigInteger.valueOf(3)).add(A).mod(P);
        BigInteger den = y.multiply(BigInteger.valueOf(2)).mod(P);
        BigInteger m = num.multiply(den.modInverse(P)).mod(P);
        BigInteger x3 = m.multiply(m).subtract(x).subtract(x).mod(P);
        BigInteger y3 = m.multiply(x.subtract(x3)).subtract(y).mod(P);
        return new BigInteger[]{x3, y3};
    }

    private static BigInteger[] pointAdd(BigInteger x1, BigInteger y1, BigInteger x2, BigInteger y2) {
        if (x1.equals(x2)) {
            if (y1.equals(y2)) return pointDouble(x1, y1);
            return new BigInteger[]{null, null};   // 互为相反数 → 无穷远
        }
        BigInteger num = y2.subtract(y1).mod(P);
        BigInteger den = x2.subtract(x1).mod(P);
        BigInteger m = num.multiply(den.modInverse(P)).mod(P);
        BigInteger x3 = m.multiply(m).subtract(x1).subtract(x2).mod(P);
        BigInteger y3 = m.multiply(x1.subtract(x3)).subtract(y1).mod(P);
        return new BigInteger[]{x3, y3};
    }

    /** X.509 公钥，base64 —— 随握手发给对方，对方用它验签 */
    public static String pubB64(byte[] seed) {
        KeyPair kp = keyPair(seed);
        return kp == null ? "" : Base64.encode(kp.getPublic().getEncoded());
    }

    /** ID = SHA-256(公钥) 取前 20 字节。哈希即身份，不需要证书链 */
    public static String idFromPub(String pubB64) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(Base64.decode(pubB64));
            return hex(Arrays.copyOf(h, 20));
        } catch (Exception e) {
            return "";
        }
    }

    /** 账号 ID = 签名公钥的哈希。签名密钥与身份必须是同一把，否则无法验证 */
    public static String accountId(byte[] seed) {
        KeyPair kp = keyPair(seed);
        if (kp != null) {
            String id = idFromPub(Base64.encode(kp.getPublic().getEncoded()));
            if (!id.isEmpty()) return id;
        }
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(seed);
            return hex(Arrays.copyOf(h, 20));
        } catch (Exception e) {
            return hex(seed).substring(0, 40);
        }
    }

    public static String sign(byte[] seed, String canon) {
        try {
            KeyPair kp = keyPair(seed);
            if (kp == null) return "";
            Signature s = Signature.getInstance("SHA256withECDSA");
            s.initSign(kp.getPrivate());
            s.update(canon.getBytes("UTF-8"));
            return Base64.encode(s.sign());
        } catch (Exception e) {
            return "";
        }
    }

    public static boolean verify(String pubB64, String canon, String sigB64) {
        if (pubB64 == null || pubB64.isEmpty() || sigB64 == null || sigB64.isEmpty()) return false;
        try {
            KeyFactory kf = KeyFactory.getInstance("EC");
            PublicKey pk = kf.generatePublic(new X509EncodedKeySpec(Base64.decode(pubB64)));
            Signature s = Signature.getInstance("SHA256withECDSA");
            s.initVerify(pk);
            s.update(canon.getBytes("UTF-8"));
            return s.verify(Base64.decode(sigB64));
        } catch (Exception e) {
            return false;
        }
    }

    public static String sha256(String s) {
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8")));
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    /** 确定性抽样：账号 + 内容 → 是否落在 20% 里 */
    public static boolean sampled(String accountId, String contentId) {
        String h = sha256(accountId + ":" + contentId);
        int v = Integer.parseInt(h.substring(0, 4), 16);
        return v % 100 < 20;
    }

    public static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    public static String shortId(String id) {
        if (id == null || id.length() < 12) return id;
        return id.substring(0, 6) + "…" + id.substring(id.length() - 6);
    }
}
