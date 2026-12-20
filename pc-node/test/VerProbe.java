import pcnode.Crypto;
import pcnode.Wire;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * 判断「对面那台机器跑的是哪一版」——不看 HI（那玩意儿各版都一样），
 * 看它认不认只有新版才实现的帧。
 *
 * 探针序列：
 *   1) PING        —— 各版都有，确认通道活着（PONG）
 *   2) DG 0        —— v0.85 才有（DirBox 通讯录上链）。老版当作未知帧丢弃，一声不响。
 *   3) AVQ         —— 中期版本就有，可作为「比最老版本新」的对照（AVP/AMA 之类的回帧）
 *
 * 判定：
 *   只有 PONG            → 老版（无 DirBox）
 *   PONG + DGN           → 有 DirBox（≥ 本轮 PC 全功能版）
 */
public class VerProbe {

    public static void main(String[] a) throws Exception {
        String host = a.length > 0 ? a[0] : "203.0.113.10";
        int port = a.length > 1 ? Integer.parseInt(a[1]) : 47821;
        byte[] seed = Crypto.seedFromPhrase("probe alpha bravo charlie delta");
        String myId = Crypto.idFromPub(Crypto.pubB64(seed));
        String myPub = Crypto.pubB64(seed);

        Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), 8000);
        s.setSoTimeout(4000);
        s.setTcpNoDelay(true);
        OutputStream out = s.getOutputStream();
        InputStream in = s.getInputStream();

        String hello = "HELLO\t2\t" + Wire.genesis16() + "\t1\t\tchat\t"
                + Wire.esc(myId) + "\t" + myPub + "\t"
                + java.util.Base64.getUrlEncoder().withoutPadding()
                        .encodeToString("verprobe".getBytes("UTF-8"))
                + "\tbr";
        out.write((hello + "\n").getBytes("UTF-8"));
        out.flush();
        String hi = readLine(in);
        System.out.println("[ver] HI: " + hi);

        // 帧是 TAB 分隔的：写成 "DG 0" 会被对端当成一个名叫「DG 0」的未知帧（踩过）。
        String[] probes = {"VER", "DG\t0"};
        for (String p : probes) {
            out.write((p + "\n").getBytes("UTF-8"));
            out.flush();
            System.out.println("[ver] → " + p);
            long until = System.currentTimeMillis() + 2500;
            boolean got = false;
            while (System.currentTimeMillis() < until) {
                String line;
                try {
                    line = readLine(in);
                } catch (java.net.SocketTimeoutException te) {
                    break;
                }
                if (line == null) { System.out.println("[ver] 连接被关闭"); break; }
                System.out.println("[ver] ← " + line);
                got = true;
                if ("VER".equals(p) && line.startsWith("VER\t")) break;
                if (p.startsWith("DG") && (line.startsWith("DGN") || line.startsWith("DIR"))) break;
            }
            if (!got) System.out.println("[ver] （无回应）");
        }
        s.close();
    }

    static String readLine(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        while (true) {
            int c = in.read();
            if (c < 0) return sb.length() == 0 ? null : sb.toString();
            if (c == '\n') return sb.toString();
            sb.append((char) c);
        }
    }
}
