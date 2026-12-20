package pcnode;

/**
 * 头像协议：一个文件哈希 + 一个版本号 + 一段本人的签名（D71，与手机端逐字节一致）。
 *
 * 三条约束决定了它长这样：
 *  1) 没有服务器：头像只能由本人推给你，或者你连上本人时向他要；
 *  2) 任何人都能连你的端口：所以「这是他本人的头像」必须是对 (id, ts, hash, size)
 *     的 ECDSA 签名，且公钥哈希要等于这个 ID；
 *  3) 头像不在短语里、也不在链上：换机后是空的，只能等好友再报一次——
 *     版本号（ts）就是为此存在，谁新谁覆盖。
 */
public class Avatar {

    /** 坏数据防线：一张 256×256 的 JPEG 只有十几 KB，超过 512 KB 一律不收 */
    public static final long MAX_BYTES = 512L * 1024;
    public static final int MAX_EDGE = 256;

    public static class Frame {
        public String id = "";
        public long ts;
        /** 32 位十六进制；空串的含义是「我把头像撤了，回到首字色块」 */
        public String hash = "";
        public long size;
        public String sig = "";
    }

    /** 签名用的规范串：字段顺序不许改，改了旧版本就验不过 */
    public static String canon(String id, long ts, String hash, long size) {
        return "A\t" + Wire.esc(id) + "\t" + ts + "\t" + Wire.esc(hash) + "\t" + size;
    }

    public static Frame make(String id, long ts, String hash, long size, String sig) {
        Frame f = new Frame();
        f.id = id == null ? "" : id;
        f.ts = ts;
        f.hash = hash == null ? "" : hash;
        f.size = size;
        f.sig = sig == null ? "" : sig;
        return f;
    }

    public static String enc(Frame f) {
        return canon(f.id, f.ts, f.hash, f.size) + "\t" + Wire.esc(f.sig);
    }

    public static Frame dec(String line) {
        if (line == null) return null;
        String[] f = line.split("\t", -1);
        if (f.length != 6 || !"A".equals(f[0])) return null;
        Frame x = new Frame();
        x.id = Wire.unesc(f[1]);
        try {
            x.ts = Long.parseLong(f[2].trim());
            x.size = Long.parseLong(f[4].trim());
        } catch (Exception e) {
            return null;
        }
        x.hash = Wire.unesc(f[3]);
        x.sig = Wire.unesc(f[5]);
        return x;
    }

    public static boolean verify(Frame f, String pubB64) {
        if (f == null || f.sig == null || f.sig.isEmpty()) return false;
        if (pubB64 == null || pubB64.isEmpty()) return false;
        if (f.id == null || f.id.isEmpty() || f.ts <= 0) return false;
        if (!validHash(f.hash)) return false;
        if (f.size < 0 || f.size > MAX_BYTES) return false;
        if (!Crypto.idFromPub(pubB64).equals(f.id)) return false;
        return Crypto.verify(pubB64, canon(f.id, f.ts, f.hash, f.size), f.sig);
    }

    /** 同一秒里连按两次「换头像」也要能分出先后，所以版本号至少 +1 */
    public static long nextTs(long prev, long now) {
        return Math.max(now, prev + 1);
    }

    public static boolean validHash(String h) {
        if (h == null) return false;
        if (h.isEmpty()) return true;
        if (h.length() != 32) return false;
        for (int i = 0; i < 32; i++) {
            char c = h.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) return false;
        }
        return true;
    }

    public static String letter(String name) {
        if (name == null) return "?";
        String s = name.trim();
        if (s.isEmpty()) return "?";
        return s.substring(0, 1).toUpperCase(java.util.Locale.ROOT);
    }

    /** 与手机端同一个调色板和同一个取色算法：同一个人在任何设备同色 */
    private static final int[] PALETTE = {
            0xFF2E8BFF, 0xFF7ED957, 0xFFFFB84D, 0xFF9B8CFF, 0xFFFF5A5F, 0xFF26C6DA
    };

    public static int color(String id) {
        if (id == null || id.isEmpty()) return PALETTE[0];
        return PALETTE[(id.hashCode() & 0x7fffffff) % PALETTE.length];
    }

    /** 给前端用的 #RRGGBB */
    public static String colorHex(String id) {
        int c = color(id);
        return String.format("#%02X%02X%02X", (c >> 16) & 0xFF, (c >> 8) & 0xFF, c & 0xFF);
    }
}
