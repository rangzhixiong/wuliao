import com.anzuo.app.Qr;
import com.anzuo.app.Wire;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import java.util.EnumMap;
import java.util.Map;

/** 桌面单测：入网码的生成、解析、以及"相机帧→解码"这条路径。 */
public class QrTest {

    static int pass = 0, fail = 0;

    static void check(String name, boolean cond, String detail) {
        if (cond) {
            pass++;
            System.out.println("  ✓ " + name);
        } else {
            fail++;
            System.out.println("  ✗ " + name + "  →  " + detail);
        }
    }

    /** BitMatrix → 假装的相机 NV21 帧（Y 平面 + 中性色度），四周留白 */
    static byte[] toNv21(BitMatrix m, int side, int margin) {
        int scale = Math.max(1, side / (m.getWidth() + margin * 2));
        byte[] y = new byte[side * side];
        java.util.Arrays.fill(y, (byte) 0xFF);
        int off = (side - m.getWidth() * scale) / 2;
        for (int row = 0; row < m.getHeight(); row++) {
            for (int col = 0; col < m.getWidth(); col++) {
                if (!m.get(row, col)) continue;
                for (int dy = 0; dy < scale; dy++) {
                    int py = off + row * scale + dy;
                    if (py < 0 || py >= side) continue;
                    for (int dx = 0; dx < scale; dx++) {
                        int px = off + col * scale + dx;
                        if (px < 0 || px >= side) continue;
                        y[py * side + px] = 0x00;
                    }
                }
            }
        }
        byte[] nv21 = new byte[side * side * 3 / 2];
        System.arraycopy(y, 0, nv21, 0, y.length);
        java.util.Arrays.fill(nv21, side * side, nv21.length, (byte) 0x80);
        return nv21;
    }

    static BitMatrix encode(String text, int px) throws Exception {
        Map<EncodeHintType, Object> hints = new EnumMap<EncodeHintType, Object>(EncodeHintType.class);
        hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
        hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
        hints.put(EncodeHintType.MARGIN, 1);
        return new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, px, px, hints);
    }

    public static void main(String[] a) throws Exception {
        System.out.println("[1] 入网码的字段");
        String p = Qr.payload("192.168.1.23", 47821, "a1b2c3d4e5f6a7b8c9d0");
        System.out.println("    " + p);
        check("含创世前 16 位", p.contains("g=" + Wire.genesis16()), p);
        check("含地址", p.contains("r=192.168.1.23:47821"), p);
        // 40 位账号 ID 是完整标识，不截断；81 字符落在 QR v5（37 模块）
        check("长度 ≤ 85 字符（v5 容量内）", p.length() <= 85, p.length() + " 字符");
        System.out.println("    长度 " + p.length() + " 字符");

        System.out.println("[2] 解析");
        Qr.Join j = Qr.parse(p);
        check("host 正确", "192.168.1.23".equals(j.host), String.valueOf(j.host));
        check("port 正确", j.port == 47821, "" + j.port);
        check("引荐人保留", "a1b2c3d4e5f6a7b8c9d0".equals(j.ref), j.ref);

        Qr.Join noRef = Qr.parse(Qr.payload("10.0.0.5", 47821, ""));
        check("无引荐人也能解析", "10.0.0.5".equals(noRef.host) && noRef.port == 47821, noRef.raw);

        String v6 = "anzuo://join?v=1&g=" + Wire.genesis16() + "&r=[2001:db8:8207:1f3a::1]:47821";
        Qr.Join j6 = Qr.parse(v6);
        check("IPv6 方括号地址", "2001:db8:8207:1f3a::1".equals(j6.host) && j6.port == 47821,
                j6.host + ":" + j6.port);

        System.out.println("[3] 假码必须拒绝");
        String fakeGen = p.replace(Wire.genesis16(), "0000000000000000");
        Qr.Join bad = Qr.parse(fakeGen);
        check("创世不匹配 → genesis", "genesis".equals(bad.gen16), bad.gen16);
        check("拒绝理由说人话", Qr.reason(bad.gen16, fakeGen).contains("同一条链"),
                Qr.reason(bad.gen16, fakeGen));
        check("非安坐的码 → not-anzuo", "not-anzuo".equals(Qr.parse("https://x.cn").gen16), "");
        check("缺端口 → addr", "addr".equals(Qr.parse("anzuo://join?v=1&g=" + Wire.genesis16() + "&r=1.2.3.4").gen16), "");

        System.out.println("[4] 相机帧 → 解码（真实字节）");
        BitMatrix m = encode(p, 400);
        check("渲染尺寸为请求值", m.getWidth() == 400, "" + m.getWidth());
        byte[] frame = toNv21(m, 640, 4);
        String got = Qr.decode(frame, 640, 640);
        check("能解回原文", p.equals(got), String.valueOf(got));

        System.out.println("[5] 空白帧不应误报");
        byte[] blank = new byte[640 * 640 * 3 / 2];
        java.util.Arrays.fill(blank, (byte) 0xFF);
        check("空白帧返回 null", Qr.decode(blank, 640, 640) == null, "居然解出了一个码");

        System.out.println("\n通过 " + pass + " / 失败 " + fail);
        if (fail > 0) System.exit(1);
    }
}
