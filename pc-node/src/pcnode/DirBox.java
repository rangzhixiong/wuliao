package pcnode;

import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 把通讯录压成一个可以上链的密封包（D69）。与安卓端 DirBox 逐字节同协议。
 *
 * 为什么必须加密：链是「任何扫到码的人都能同步到全量事件」的。
 * 通讯录里写着谁认识谁、我给他起了什么备注、他上次从哪个地址连过来——
 * 这是社交图谱，明文上链等于把它贴在公告栏上。所以链上只放密文，
 * 密钥由 6 个词派生：同一句话在任何设备上都算得出同一把钥匙，
 * 别人拿到整条链也只看到一堆随机字节。
 *
 * 为什么「解不开」就能当成「不是我的」：AES-GCM 带认证标签，
 * 密钥不对、密文被动过一个字节，都会直接抛异常。所以判断归属不用看 who 字段
 * （那玩意儿谁都能填），只看能不能解开——这比任何自报家门都硬。
 *
 * 包格式（全部是二进制，外面再套 base64）：
 *   "ADZ1" (4) | iv (12) | AES-GCM( deflate( 正文 ) )
 * 正文：
 *   ADIR1\n
 *   id \t 昵称 \t 备注 \t 公钥 \t 地址 \t lastSeen \n
 *   …
 */
public class DirBox {

    private static final byte[] MAGIC = new byte[]{'A', 'D', 'Z', '1'};
    private static final String BODY_TAG = "ADIR1";
    private static final byte[] KEY_SALT = utf8("anzuo-dir-v1");

    /** 一个快照：来自哪条事件、什么时候写的、里面有哪些人 */
    public static class Snap {
        public long ts;
        public String hash = "";
        public List<Chat.Friend> list = new ArrayList<Chat.Friend>();

        public int size() {
            return list.size();
        }
    }

    // ================================================================ 正文

    /** 好友表 → 明文正文（不含流量：那是本机计量，换设备本来就该从零算） */
    public static String encode(List<Chat.Friend> fs) {
        StringBuilder sb = new StringBuilder();
        sb.append(BODY_TAG).append('\n');
        if (fs != null) {
            for (Chat.Friend f : fs) {
                if (f == null || f.id == null || f.id.isEmpty()) continue;
                sb.append(Wire.esc(f.id)).append('\t')
                        .append(Wire.esc(f.name)).append('\t')
                        .append(Wire.esc(f.remark)).append('\t')
                        .append(Wire.esc(f.pub)).append('\t')
                        .append(Wire.esc(f.addr)).append('\t')
                        .append(f.lastSeen).append('\n');
            }
        }
        return sb.toString();
    }

    /** 明文正文 → 好友表；不是这个格式就返回 null（坏数据不猜） */
    public static List<Chat.Friend> decode(String body) {
        if (body == null) return null;
        String[] lines = body.split("\n");
        if (lines.length == 0 || !BODY_TAG.equals(lines[0].trim())) return null;
        List<Chat.Friend> out = new ArrayList<Chat.Friend>();
        for (int i = 1; i < lines.length; i++) {
            String l = lines[i];
            if (l == null || l.trim().isEmpty()) continue;
            String[] f = l.split("\t", -1);
            if (f.length < 6) continue;
            Chat.Friend fr = new Chat.Friend();
            fr.id = Wire.unesc(f[0]);
            fr.name = Wire.unesc(f[1]);
            fr.remark = Wire.unesc(f[2]);
            fr.pub = Wire.unesc(f[3]);
            fr.addr = Wire.unesc(f[4]);
            try {
                fr.lastSeen = Long.parseLong(f[5].trim());
            } catch (Exception e) {
                fr.lastSeen = 0;
            }
            // 没有 ID 的行是坏行；没有公钥的行仍然收下（名字也要，但连接会失败）
            if (!fr.id.isEmpty()) out.add(fr);
        }
        return out;
    }

    // ================================================================ 密封

    /** 目录密钥 = SHA-256("anzuo-dir-v1" ‖ seed)。由短语派生，不落盘、不上链 */
    public static byte[] key(byte[] seed) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(KEY_SALT);
            md.update(seed == null ? new byte[0] : seed);
            byte[] d = md.digest();
            byte[] k = new byte[32];
            System.arraycopy(d, 0, k, 0, 32);
            return k;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * 密封成可以直接塞进链事件的 base64。
     * 空通讯录也允许密封（但发布时会被挡住，见 Node.publishDir）。
     */
    public static String seal(byte[] seed, List<Chat.Friend> fs) {
        try {
            byte[] plain = deflate(utf8(encode(fs)));
            byte[] iv = Crypto.random(12);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key(seed), "AES"),
                    new GCMParameterSpec(128, iv));
            byte[] ct = c.doFinal(plain);
            byte[] out = new byte[MAGIC.length + 12 + ct.length];
            System.arraycopy(MAGIC, 0, out, 0, MAGIC.length);
            System.arraycopy(iv, 0, out, MAGIC.length, 12);
            System.arraycopy(ct, 0, out, MAGIC.length + 12, ct.length);
            return Base64.encode(out);
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 解开。返回 null 的含义很明确：**这不是用我的短语加的密**（或者坏了）。
     * 链上别人的目录包全都走这条路被丢掉，不需要任何白名单。
     */
    public static List<Chat.Friend> open(byte[] seed, String blobB64) {
        if (seed == null || blobB64 == null || blobB64.length() < 8) return null;
        try {
            byte[] all = Base64.decode(blobB64);
            if (all.length < MAGIC.length + 12 + 16) return null;
            for (int i = 0; i < MAGIC.length; i++) {
                if (all[i] != MAGIC[i]) return null;
            }
            byte[] iv = new byte[12];
            System.arraycopy(all, MAGIC.length, iv, 0, 12);
            byte[] ct = new byte[all.length - MAGIC.length - 12];
            System.arraycopy(all, MAGIC.length + 12, ct, 0, ct.length);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key(seed), "AES"),
                    new GCMParameterSpec(128, iv));
            return decode(new String(inflate(c.doFinal(ct)), "UTF-8"));
        } catch (Exception e) {
            return null;
        }
    }

    // ================================================================ 事件

    /** 打成一个链事件。kind="d"，text 是密文，谁都能转发、谁都读不懂 */
    public static Wire.Ev toEvent(byte[] seed, String myId, List<Chat.Friend> fs, long ts) {
        String blob = seal(seed, fs);
        if (blob.isEmpty()) return null;
        Wire.Ev e = new Wire.Ev();
        e.kind = Wire.KIND_DIR;
        e.cid = myId == null ? "" : myId;
        e.who = myId == null ? "" : myId;
        e.v = 0;
        e.text = blob;
        e.ts = ts;
        e.seal();
        return e;
    }

    /**
     * 从整条链里挑出我的最新一份通讯录。
     *
     * 从新到旧试，第一个能解开的就是。为什么必须是「能解开」而不是
     * 「who 等于我」：who 是自报的，任何人都能写一条 who=我的事件；
     * 而 GCM 的认证标签只有拿着我的目录密钥的人才造得出来。
     */
    public static Snap latest(List<Wire.Ev> evs, byte[] seed) {
        if (evs == null || seed == null) return null;
        List<Wire.Ev> cand = new ArrayList<Wire.Ev>();
        for (Wire.Ev e : evs) {
            if (e != null && Wire.KIND_DIR.equals(e.kind)) cand.add(e);
        }
        Collections.sort(cand, new Comparator<Wire.Ev>() {
            public int compare(Wire.Ev a, Wire.Ev b) {
                if (a.ts != b.ts) return a.ts > b.ts ? -1 : 1;      // 新的在前
                return b.hash.compareTo(a.hash);
            }
        });
        for (Wire.Ev e : cand) {
            List<Chat.Friend> fs = open(seed, e.text);
            if (fs == null) continue;                               // 别人的，跳过
            Snap s = new Snap();
            s.ts = e.ts;
            s.hash = e.hash;
            s.list = fs;
            return s;
        }
        return null;
    }

    /** 这条链里有没有我的目录（只判断存在，不解全部） */
    public static boolean hasMine(List<Wire.Ev> evs, byte[] seed) {
        if (evs == null || seed == null) return false;
        for (Wire.Ev e : evs) {
            if (e != null && Wire.KIND_DIR.equals(e.kind) && open(seed, e.text) != null) return true;
        }
        return false;
    }

    // ================================================================ 工具

    private static byte[] deflate(byte[] in) {
        Deflater d = new Deflater(Deflater.BEST_COMPRESSION);
        try {
            d.setInput(in);
            d.finish();
            ByteArrayOutputStream bo = new ByteArrayOutputStream(Math.max(64, in.length / 3));
            byte[] buf = new byte[4096];
            while (!d.finished()) {
                int n = d.deflate(buf);
                if (n <= 0) break;
                bo.write(buf, 0, n);
            }
            return bo.toByteArray();
        } finally {
            d.end();
        }
    }

    private static byte[] inflate(byte[] in) throws Exception {
        Inflater f = new Inflater();
        try {
            f.setInput(in);
            ByteArrayOutputStream bo = new ByteArrayOutputStream(Math.max(64, in.length * 3));
            byte[] buf = new byte[4096];
            while (!f.finished()) {
                int n = f.inflate(buf);
                if (n <= 0) {
                    if (f.needsInput() || f.needsDictionary()) break;
                }
                bo.write(buf, 0, n);
            }
            return bo.toByteArray();
        } finally {
            f.end();
        }
    }

    private static byte[] utf8(String s) {
        try {
            return s.getBytes("UTF-8");
        } catch (Exception e) {
            return new byte[0];
        }
    }

    /** 「多久以前」。只给界面用，但放在这里方便单测——时间文案最容易写错 */
    public static String ago(long ts, long now) {
        if (ts <= 0) return "还没有";
        long d = now - ts;
        if (d < 0) d = 0;
        if (d < 60_000L) return "刚刚";
        if (d < 3_600_000L) return (d / 60_000L) + " 分钟前";
        if (d < 86_400_000L) return (d / 3_600_000L) + " 小时前";
        return (d / 86_400_000L) + " 天前";
    }
}
