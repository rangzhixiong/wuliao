package com.anzuo.app;

import android.graphics.Bitmap;
import android.graphics.Color;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.EncodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.NotFoundException;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;

/** 二维码：编一个「入网凭证」，解一个「入网凭证」。 */
public class Qr {

    /** anzuo://join?v=1&g=<创世前16>&r=<host:port>[&a=<备用host>,<...>][&ref=<账号ID>][&e=1] */
    public static class Join {
        public String host;
        public int port;
        /** 备选地址（同一个端口），按优先级排；扫码方会逐个尝试 */
        public String[] alts = new String[0];
        public String gen16 = "";
        public String ref = "";
        public String name = "";
        /** 出码的是模拟器：它的地址在虚拟网络里，从外面连不进来 */
        public boolean emu;
        public String raw = "";
        /** 出码人已知的去中心化引导节点（host:port），扫码方存下来用于自举 */
        public String[] boot = new String[0];
        /** 纯引导节点码：只有 b=、没有 r=。扫码方只存引导节点，不做好友/账本同步。 */
        public boolean bootOnly;

        /** 主地址 + 备选，去重后按顺序尝试 */
        public java.util.List<String> candidates() {
            java.util.List<String> out = new java.util.ArrayList<String>();
            if (host != null && !host.isEmpty()) out.add(host);
            for (String h : alts) if (h != null && !h.isEmpty() && !out.contains(h)) out.add(h);
            return out;
        }
    }

    /**
     * 一个码，两个用途：入链 + 加好友。
     *
     *   g   创世前 16 字符（防假码）
     *   r   主地址（IPv4 内网，同一个 WiFi 时最快）
     *   a   备用地址（全局 IPv6，跨网络时才有机会）
     *   ref 出码人的账号 ID（就是好友身份）
     *   n   昵称（URL-safe base64，可省）
     *
     * 为什么两个都带而不是只带 IPv6：IPv6 没有 NAT 但**有防火墙**，
     * 家用光猫默认拒绝入站。只带 v6 会把「同 WiFi 一定能通」这个场景也输掉。
     */
    public static String payload(String host, int port, String ref, String name, String[] alts) {
        return payload(host, port, ref, name, alts, false, null);
    }

    public static String payload(String host, int port, String ref, String name, String[] alts,
                                 boolean emu) {
        return payload(host, port, ref, name, alts, emu, null);
    }

    /**
     * @param emu 出码这台是模拟器。写进码里（&e=1），扫码方就能直接说
     *            「对方的地址在虚拟网络里，谁都进不去，让他来扫你」，
     *            而不是笼统地说「不在同一个局域网」。旧版本会忽略这个参数。
     * @param boot 出码人已知的去中心化引导节点（host:port），写进 &b= 字段。
     *             扫码方存下来，作为自举私有 DHT 的入口。旧版本忽略。
     */
    public static String payload(String host, int port, String ref, String name, String[] alts,
                                 boolean emu, String[] boot) {
        StringBuilder sb = new StringBuilder();
        sb.append("anzuo://join?v=1&g=").append(Wire.genesis16());
        sb.append("&r=").append(bracket(host)).append(":").append(port);
        if (alts != null) {
            StringBuilder a = new StringBuilder();
            for (String h : alts) {
                if (h == null || h.isEmpty() || h.equals(host)) continue;
                if (a.length() > 0) a.append(',');
                a.append(bracket(h));
            }
            if (a.length() > 0) sb.append("&a=").append(a);
        }
        if (boot != null && boot.length > 0) {
            StringBuilder b = new StringBuilder();
            for (String h : boot) {
                if (h == null || h.isEmpty()) continue;
                // host:port → 放进 &b，逗号分隔；IPv6 用方括号包 host
                if (b.length() > 0) b.append(',');
                b.append(bracketHostPort(h));
            }
            if (b.length() > 0) sb.append("&b=").append(b);
        }
        if (ref != null && !ref.isEmpty()) sb.append("&ref=").append(ref);
        if (name != null && !name.isEmpty()) {
            try {
                sb.append("&n=").append(Base64.encodeUrl(name.getBytes("UTF-8")));
            } catch (Exception e) {
            }
        }
        if (emu) sb.append("&e=1");
        return sb.toString();
    }

    /** host:port → [host]:port（IPv6 用方括号），已是方括号形式则原样返回 */
    private static String bracketHostPort(String hp) {
        String t = hp.trim();
        if (t.startsWith("[")) return t;               // 已经是 [v6]:port
        int c = t.lastIndexOf(':');
        if (c <= 0) return t;                          // 没有端口，原样
        String host = t.substring(0, c);
        return bracket(host) + t.substring(c);
    }

    public static String payload(String host, int port, String ref, String name) {
        return payload(host, port, ref, name, null);
    }

    public static String payload(String host, int port, String ref) {
        return payload(host, port, ref, null, null);
    }

    /** IPv6 字面量必须用方括号包起来，否则里面的冒号会和端口分隔符混淆 */
    public static String bracket(String host) {
        if (host == null) return "";
        return host.indexOf(':') >= 0 ? "[" + host + "]" : host;
    }

    /** 从 `[v6]` / `v4` / `host:port` 里取出裸 host */
    public static String extractHost(String token) {
        if (token == null) return null;
        String t = token.trim();
        if (t.isEmpty()) return null;
        if (t.startsWith("[")) {
            int c = t.indexOf(']');
            return c > 0 ? t.substring(1, c) : null;
        }
        int first = t.indexOf(':');
        if (first < 0) return t;                       // 裸 v4 或主机名
        if (first != t.lastIndexOf(':')) return t;     // 多个冒号 = 裸 v6，原样返回
        return t.substring(0, first);                  // 恰好一个冒号 = host:port
    }

    /** 解析失败返回带 reason 的对象，不抛异常——扫码失败是常态，不是异常 */
    public static Join parse(String s) {
        Join j = new Join();
        j.raw = s == null ? "" : s.trim();
        if (j.raw.isEmpty()) {
            j.gen16 = "empty";
            return j;
        }
        if (!j.raw.startsWith("anzuo://join?")) {
            j.gen16 = "not-anzuo";
            return j;
        }
        String q = j.raw.substring("anzuo://join?".length());
        String[] parts = q.split("&");
        String v = "", g = "", r = "", n = "", alt = "", boot = "";
        for (String p : parts) {
            int i = p.indexOf('=');
            if (i <= 0) continue;
            String k = p.substring(0, i);
            String val = p.substring(i + 1);
            if ("v".equals(k)) v = val;
            else if ("g".equals(k)) g = val;
            else if ("r".equals(k)) r = val;
            else if ("a".equals(k)) alt = val;
            else if ("b".equals(k)) boot = val;
            else if ("ref".equals(k)) j.ref = val;
            else if ("n".equals(k)) n = val;
            else if ("e".equals(k)) j.emu = "1".equals(val);
        }
        if (!n.isEmpty()) {
            try {
                j.name = new String(Base64.decode(n), "UTF-8");
            } catch (Exception e) {
            }
        }
        if (!"1".equals(v)) {
            j.gen16 = "version";
            return j;
        }
        if (!Wire.genesis16().equals(g)) {
            j.gen16 = "genesis";
            return j;
        }
        j.gen16 = g;

        // 纯引导节点码：只有 b=（引导节点）、没有 r=（好友主地址）。
        // 这种码来自「桥节点出码」——它没有「好友」概念，只有「我是公网锚点」。
        // 扫码方只把引导节点存下来，不做账本同步、不做好友。
        if ((r == null || r.isEmpty()) && !boot.isEmpty()) {
            j.bootOnly = true;
            java.util.List<String> bs = new java.util.ArrayList<String>();
            for (String one : boot.split(",")) {
                String t = one.trim();
                if (t.isEmpty()) continue;
                if (!bs.contains(t)) bs.add(t);
            }
            j.boot = bs.toArray(new String[0]);
            return j;
        }

        // host:port，IPv6 用 [..]:port
        int colon;
        if (r.startsWith("[")) {
            int close = r.indexOf(']');
            if (close < 0) {
                j.gen16 = "addr";
                return j;
            }
            j.host = r.substring(1, close);
            colon = r.indexOf(':', close);
        } else {
            colon = r.lastIndexOf(':');
            if (colon > 0) j.host = r.substring(0, colon);
        }
        if (j.host == null || j.host.isEmpty() || colon < 0) {
            j.gen16 = "addr";
            return j;
        }
        try {
            j.port = Integer.parseInt(r.substring(colon + 1));
        } catch (Exception e) {
            j.gen16 = "addr";
            return j;
        }
        if (j.port <= 0 || j.port > 65535) {
            j.gen16 = "addr";
            return j;
        }
        // 备用地址：坏掉的单个条目直接跳过，不让它拖垮整张码
        if (!alt.isEmpty()) {
            java.util.List<String> hs = new java.util.ArrayList<String>();
            for (String one : alt.split(",")) {
                String h = extractHost(one);
                if (h == null || h.isEmpty() || h.equals(j.host)) continue;
                if (!hs.contains(h)) hs.add(h);
            }
            j.alts = hs.toArray(new String[0]);
        }
        // 引导节点（去中心化地址簿的入口）：坏条目跳过，不影响加好友
        if (!boot.isEmpty()) {
            java.util.List<String> bs = new java.util.ArrayList<String>();
            for (String one : boot.split(",")) {
                String t = one.trim();
                if (t.isEmpty()) continue;
                if (!bs.contains(t)) bs.add(t);
            }
            j.boot = bs.toArray(new String[0]);
        }
        return j;
    }

    public static String reason(String code, String raw) {
        if ("empty".equals(code)) return "码是空的";
        if ("not-anzuo".equals(code)) return "这不是无聊的码";
        if ("version".equals(code)) return "码的版本不受支持，请升级应用";
        if ("genesis".equals(code)) return "这不是同一条链的码（创世哈希不匹配）";
        if ("addr".equals(code)) return "码里的地址不完整，请让分享者重新生成";
        return "无法识别的码";
    }

    public static Bitmap encode(String text, int px) {
        try {
            Map<EncodeHintType, Object> hints = new EnumMap<EncodeHintType, Object>(EncodeHintType.class);
            hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
            hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
            hints.put(EncodeHintType.MARGIN, 1);
            com.google.zxing.common.BitMatrix m = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, px, px, hints);
            int w = m.getWidth(), h = m.getHeight();
            int[] pix = new int[w * h];
            for (int y = 0; y < h; y++) {
                int off = y * w;
                for (int x = 0; x < w; x++) pix[off + x] = m.get(x, y) ? 0xFF0B1220 : 0xFFFFFFFF;
            }
            Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            b.setPixels(pix, 0, w, 0, 0, w, h);
            return b;
        } catch (Exception e) {
            return null;
        }
    }

    private static MultiFormatReader reader;

    /** 解码器只建一次；hints 决定「只找 QR + 遇到难关也硬试」 */
    private static synchronized MultiFormatReader reader() {
        if (reader == null) {
            reader = new MultiFormatReader();
            Map<DecodeHintType, Object> hints = new HashMap<DecodeHintType, Object>();
            hints.put(DecodeHintType.POSSIBLE_FORMATS, EnumSet.of(BarcodeFormat.QR_CODE));
            hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
            reader.setHints(hints);
        }
        return reader;
    }

    /** NV21 帧 → 文本；解不出返回 null */
    public static String decode(byte[] nv21, int w, int h) {
        try {
            PlanarYUVLuminanceSource src = new PlanarYUVLuminanceSource(nv21, w, h, 0, 0, w, h, false);
            BinaryBitmap bmp = new BinaryBitmap(new HybridBinarizer(src));
            Result r;
            // 相机线程和「相册选图」可能同时进来，reader 有内部状态，必须串行
            synchronized (Qr.class) {
                r = reader().decodeWithState(bmp);
            }
            return r == null ? null : r.getText();
        } catch (NotFoundException e) {
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 一张图片（相册里选的）→ 文本；解不出返回 null。
     *
     * 和相机帧的区别只在亮度源：相机给的是 YUV，图片给的是 RGB，
     * 所以这里走 RGBLuminanceSource，后面的二值化/定位完全同一套。
     *
     * 超大图先等比缩到长边 1600：手机相册动辄 4000×3000，直接 getPixels 要 ~48 MB，
     * 低端机必 OOM；而二维码本身只有几百像素，缩了照样能解。
     */
    public static String decodeImage(Bitmap bmp) {
        if (bmp == null) return null;
        int w = bmp.getWidth(), h = bmp.getHeight();
        if (w <= 0 || h <= 0) return null;
        int longSide = Math.max(w, h);
        if (longSide > 1600) {
            float s = 1600f / longSide;
            int nw = Math.max(1, Math.round(w * s));
            int nh = Math.max(1, Math.round(h * s));
            try {
                bmp = Bitmap.createScaledBitmap(bmp, nw, nh, true);
                w = nw;
                h = nh;
            } catch (Exception e) {
                // 缩不了就拿原图硬试，慢一点但别直接放弃
            }
        }
        int[] pix = new int[w * h];
        try {
            bmp.getPixels(pix, 0, w, 0, 0, w, h);
        } catch (Exception e) {
            return null;
        }
        String t = decodePixels(pix, w, h);
        if (t != null) return t;

        // 深色模式的截图是「深底浅码」，和正常码正好反相，直接解必失败。
        // 反相后再解一次——只多花几十毫秒，但省掉用户「明明有码却识别不了」的困惑。
        int[] inv = new int[pix.length];
        for (int i = 0; i < pix.length; i++) {
            int p = pix[i];
            inv[i] = ((p >>> 24) & 0xff) << 24;
            inv[i] |= (255 - ((p >> 16) & 0xff)) << 16;
            inv[i] |= (255 - ((p >> 8) & 0xff)) << 8;
            inv[i] |= 255 - (p & 0xff);
        }
        return decodePixels(inv, w, h);
    }

    /** 一组 ARGB 像素 → 二维码文本；解不出返回 null */
    private static String decodePixels(int[] pix, int w, int h) {
        try {
            LuminanceSource src = new RGBLuminanceSource(w, h, pix);
            BinaryBitmap bb = new BinaryBitmap(new HybridBinarizer(src));
            Result r;
            synchronized (Qr.class) {
                r = reader().decodeWithState(bb);
            }
            return r == null ? null : r.getText();
        } catch (Exception e) {
            return null;
        }
    }

    public static int luminance(byte[] nv21, int w, int h) {
        long sum = 0;
        int n = Math.min(nv21.length, w * h);
        for (int i = 0; i < n; i += 7) sum += (nv21[i] & 0xFF);
        return (int) (sum / Math.max(1, n / 7));
    }

    public static int dark(int rgb) {
        return Color.alpha(rgb);
    }
}
