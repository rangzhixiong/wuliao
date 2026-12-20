package pcnode;

import java.util.ArrayList;
import java.util.List;

/**
 * 二维码：编一个「入网凭证」，解一个「入网凭证」。与安卓端 Qr 的码格式完全一致。
 *
 * anzuo://join?v=1&g=＜创世前16＞&r=＜host:port＞[&a=备用host,...][&b=引导节点,...][&ref=账号ID][&n=昵称]
 *
 *   g   创世前 16 字符（防假码：别的链的码在这里就被挡住）
 *   r   主地址（同一 WiFi 时最快）
 *   a   备用地址（全局 IPv6，跨网络时才有机会）
 *   b   去中心化地址簿的引导节点（host:port），可选
 *   ref 出码人的账号 ID（就是好友身份）
 *   n   昵称（URL-safe base64，可省）
 *
 * PC 端的「编码」走 zxing（WebServer 里出 PNG），这里只有解析。
 */
public class Qr {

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

        public String addr() {
            return host == null ? "" : bracket(host) + ":" + port;
        }

        /** 主地址 + 备选（都带端口），去重后按顺序尝试 */
        public List<String> candidates() {
            List<String> out = new ArrayList<String>();
            if (host != null && !host.isEmpty()) out.add(addr());
            for (String h : alts) {
                if (h == null || h.isEmpty()) continue;
                String hp = bracket(h) + ":" + port;
                if (!out.contains(hp)) out.add(hp);
            }
            return out;
        }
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
        // 扫码方只把引导节点存下来，不做账本同步、不做好友。
        if ((r == null || r.isEmpty()) && !boot.isEmpty()) {
            j.bootOnly = true;
            List<String> bs = new ArrayList<String>();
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
            List<String> hs = new ArrayList<String>();
            for (String one : alt.split(",")) {
                String h = extractHost(one);
                if (h == null || h.isEmpty() || h.equals(j.host)) continue;
                if (!hs.contains(h)) hs.add(h);
            }
            j.alts = hs.toArray(new String[0]);
        }
        // 引导节点（去中心化地址簿的入口）：坏条目跳过，不影响加好友
        if (!boot.isEmpty()) {
            List<String> bs = new ArrayList<String>();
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
}
