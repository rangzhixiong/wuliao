import pcnode.Wire;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * 给「阿里云桥」出一张加好友二维码。
 *
 * 用途：桥是无人值守的，交互控制台又因为 </dev/null 读不到 stdin，
 * 没法在服务器上敲 qr 命令。这个工具按手机端 Qr.payload 的格式在本地离线拼出同一串，
 * 再画成 PNG——扫出来的效果和桥自己出码逐字节一致。
 *
 * 用法：
 *   java -cp "pc-node.jar;build/qr" MakeQr <ref> <昵称> <host> <port> [dhtPort] [输出png]
 */
public class MakeQr {

    public static void main(String[] a) throws Exception {
        if (a.length < 4) {
            System.out.println("用法: MakeQr <ref> <昵称> <host> <port> [dhtPort] [out.png]");
            return;
        }
        String ref = a[0];
        String name = a[1];
        String host = a[2];
        int port = Integer.parseInt(a[3]);
        int dhtPort = a.length > 4 && !a[4].isEmpty() ? Integer.parseInt(a[4]) : 0;
        String out = a.length > 5 ? a[5] : "bridge-qr.png";

        StringBuilder sb = new StringBuilder();
        sb.append("anzuo://join?v=1&g=").append(Wire.genesis16());
        sb.append("&r=").append(host).append(":").append(port);
        if (dhtPort > 0) sb.append("&b=").append(host).append(":").append(dhtPort);
        sb.append("&ref=").append(ref);
        sb.append("&n=").append(Base64.getUrlEncoder().withoutPadding()
                .encodeToString(name.getBytes(StandardCharsets.UTF_8)));
        String payload = sb.toString();

        System.out.println("载荷: " + payload);
        System.out.println("长度: " + payload.length());

        byte[] png = qrPng(payload);
        if (png == null) { System.out.println("生成失败"); return; }
        FileOutputStream fo = new FileOutputStream(new File(out));
        fo.write(png);
        fo.close();
        System.out.println("已写出: " + new File(out).getAbsolutePath() + " (" + png.length + " B)");
    }

    /** 与 WebServer.qrPng 同一套画法：5px/模块 + 4 模块静区，不交给 zxing 缩放 */
    static byte[] qrPng(String text) throws Exception {
        java.util.Map<com.google.zxing.EncodeHintType, Object> hints =
                new java.util.EnumMap<com.google.zxing.EncodeHintType, Object>(com.google.zxing.EncodeHintType.class);
        hints.put(com.google.zxing.EncodeHintType.CHARACTER_SET, "UTF-8");
        com.google.zxing.qrcode.encoder.QRCode code =
                com.google.zxing.qrcode.encoder.Encoder.encode(
                        text, com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.M, hints);
        com.google.zxing.qrcode.encoder.ByteMatrix bm = code.getMatrix();
        int n = bm.getWidth();
        final int quiet = 4, scale = 6;
        int px = (n + quiet * 2) * scale;
        BufferedImage img = new BufferedImage(px, px, BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = img.createGraphics();
        g.setColor(new java.awt.Color(0xFFFFFF));
        g.fillRect(0, 0, px, px);
        g.setColor(new java.awt.Color(0x0B1220));
        for (int y = 0; y < n; y++)
            for (int x = 0; x < n; x++)
                if (bm.get(x, y) == 1)
                    g.fillRect((x + quiet) * scale, (y + quiet) * scale, scale, scale);
        g.dispose();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", bos);
        return bos.toByteArray();
    }
}
