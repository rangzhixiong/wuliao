package com.anzuo.app;

/**
 * 头像协议：一个文件哈希 + 一个版本号 + 一段本人的签名（D71）。
 *
 * 三条约束决定了它长这样：
 *
 * 1) 没有服务器。头像只能由本人推给你，或者你连上本人时向他要。
 *    所以「换头像」是一次广播，「上线后补一次」是每人连接建立时的例行公事。
 *
 * 2) 任何人都能连你（端口就开在那儿）。所以「这是他本人的头像」不能靠
 *    连接自报，必须是本人对 (id, ts, hash, size) 的 ECDSA 签名——
 *    和消息验签同一套规矩，公钥的哈希还得等于这个 ID。
 *
 * 3) 头像不在短语里、也不在链上（链上只放加密通讯录）。换手机之后
 *    头像是空的，只能等连上好友、他把自己的版本再报一次（或者你向他要）。
 *    版本号（ts）就是为此存在的：谁新谁覆盖，晚到的旧推送不能把新头像顶掉。
 */
public class Avatar {

    /** 坏数据防线：一张 256×256 的 JPEG 只有十几 KB，超过 512 KB 一律不收 */
    public static final long MAX_BYTES = 512L * 1024;
    /** 缩到这个边长再压。再大在手机上也看不出来，纯粹是花好友的流量 */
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

    /** 解析失败返回 null（坏数据一律丢弃，不猜） */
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

    /**
     * 验签。四条缺一不可：
     *  · 公钥的哈希必须等于帧里的 id（否则谁都能自签一把钥匙冒充好友）
     *  · 签名必须对得上规范串
     *  · hash 必须是 32 位小写十六进制（或者空 = 撤掉头像）
     *  · 版本号必须为正
     */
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

    /** 32 位小写十六进制；空串合法（表示撤掉头像） */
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

    /** 没有头像时的首字：比默认灰人像好认，而且两端算出来一样 */
    public static String letter(String name) {
        if (name == null) return "?";
        String s = name.trim();
        if (s.isEmpty()) return "?";
        return s.substring(0, 1).toUpperCase(java.util.Locale.ROOT);
    }

    private static final int[] PALETTE = {
            0xFF2E8BFF, 0xFF7ED957, 0xFFFFB84D, 0xFF9B8CFF, 0xFFFF5A5F, 0xFF26C6DA
    };

    public static int paletteSize() {
        return PALETTE.length;
    }

    /** 由 ID 决定的固定颜色：同一个人在任何设备上都是同一个色块 */
    public static int color(String id) {
        if (id == null || id.isEmpty()) return PALETTE[0];
        // 用掩码不用 abs：hashCode 可能是 Integer.MIN_VALUE，abs 之后还是负数
        return PALETTE[(id.hashCode() & 0x7fffffff) % PALETTE.length];
    }
}
