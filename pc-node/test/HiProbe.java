import pcnode.Crypto;
import pcnode.Wire;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * 只做一件事：按 chat 模式握一次手，把对端回的 HI 原样打出来。
 *
 * 用途：判断「203.0.113.10 上跑的到底是哪一版桥」。HI 的第 6 个字段是能力位
 * （b = 直连二进制帧，r = 二进制桥转发帧）。旧 jar 没有这个字段，新 jar 一定有。
 */
public class HiProbe {

    public static void main(String[] a) throws Exception {
        String host = a.length > 0 ? a[0] : "203.0.113.10";
        int port = a.length > 1 ? Integer.parseInt(a[1]) : 47821;
        byte[] seed = Crypto.seedFromPhrase("probe alpha bravo charlie delta");
        String myId = Crypto.idFromPub(Crypto.pubB64(seed));
        String myPub = Crypto.pubB64(seed);

        Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), 8000);
        s.setSoTimeout(8000);
        s.setTcpNoDelay(true);
        OutputStream out = s.getOutputStream();
        InputStream in = s.getInputStream();

        String hello = "HELLO\t2\t" + Wire.genesis16() + "\t1\t\tchat\t"
                + Wire.esc(myId) + "\t" + myPub + "\t"
                + java.util.Base64.getUrlEncoder().withoutPadding()
                        .encodeToString("probe".getBytes("UTF-8"))
                + "\t" + "br";     // 第 10 字段：我支持直连二进制 + 二进制桥转发
        out.write((hello + "\n").getBytes("UTF-8"));
        out.flush();
        System.out.println("[probe] 已发 HELLO，等待 HI ...");

        StringBuilder sb = new StringBuilder();
        while (true) {
            int c = in.read();
            if (c < 0) break;
            if (c == '\n') break;
            sb.append((char) c);
        }
        String line = sb.toString();
        System.out.println("[probe] 收到: " + line);
        String[] f = line.split("\t", -1);
        System.out.println("[probe] 字段数=" + f.length);
        System.out.println("[probe] 第6字段(能力)=" + (f.length > 5 ? "\"" + f[5] + "\"" : "(不存在)"));
        System.out.println(f.length > 5 && f[5].indexOf('r') >= 0
                ? "[probe] 结论：桥支持二进制透传（新 jar）"
                : "[probe] 结论：桥是旧版，没有二进制透传能力");
        s.close();
    }
}
