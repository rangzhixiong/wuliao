package com.anzuo.app;

import java.util.ArrayList;
import java.util.List;

/**
 * 「码里装了什么」——把二维码内容原样摊开给人看。
 *
 * 存在的理由：出码的人看不到自己的码里到底写了什么，
 * 连不上时只能猜。所以这里把解析结果逐行列出，
 * **空值一律显示「无」**，而不是干脆不显示那一行——
 * 少一行会让人以为是「没检查」，显示「无」才是明确的事实。
 *
 * 纯字符串逻辑，桌面上可以单测。
 */
public class CodeInfo {

    public static class Row {
        public final String k;
        public final String v;
        public final boolean none;     // 值为「无」

        public Row(String k, String v, boolean none) {
            this.k = k;
            this.v = v;
            this.none = none;
        }
    }

    public static final String NONE = "无";

    private static Row row(String k, String v) {
        boolean none = v == null || v.trim().isEmpty();
        return new Row(k, none ? NONE : v, none);
    }

    /**
     * @param j      码解析结果
     * @param height 本机链高（码本身不带链高，这里只是顺带告诉出码人当前状态）
     * @param chars  码的字符数
     */
    public static List<Row> rows(Qr.Join j, int height, int chars) {
        List<Row> out = new ArrayList<Row>();
        if (j == null) {
            out.add(row("内容", ""));
            return out;
        }
        boolean v6Host = Net.isV6(j.host);
        out.add(row(v6Host ? "主地址 (IPv6)" : "主地址 (IPv4)", j.host));
        out.add(row("端口", j.port > 0 ? String.valueOf(j.port) : ""));

        // IPv6 单独一行：这是「跨网络还能不能连」的唯一依据，必须一眼看到
        String v6 = firstV6(j);
        out.add(row("IPv6", v6));

        out.add(row("账号", j.ref.isEmpty() ? "" : Crypto.shortId(j.ref)));
        out.add(row("昵称", j.name));
        out.add(row("创世前缀", j.gen16));
        out.add(row("链高", "#" + height));
        out.add(row("码长度", chars > 0 ? chars + " 字符" : ""));

        if (j.alts != null && j.alts.length > 0 && v6 == null) {
            out.add(row("备用地址", j.alts[0]));
        }
        return out;
    }

    /** 码里第一个全局 IPv6；没有返回 null（不要返回空串，调用方要靠 null 判断「无」） */
    public static String firstV6(Qr.Join j) {
        if (j == null) return null;
        if (Net.isGlobalV6(j.host)) return j.host;
        if (j.alts != null) {
            for (String h : j.alts) if (Net.isGlobalV6(h)) return h;
        }
        return null;
    }

    /**
     * 自检：把刚生成的码解析回来，看关键字段有没有在拼接/转义里丢掉。
     *
     * 返回空串表示正常；否则返回一句人话。
     * 这一条是为「码看着正常但对方扫了连不上」准备的——先排除码本身写错。
     */
    public static String selfCheck(String payload, String host, int port, String ref) {
        Qr.Join j = Qr.parse(payload == null ? "" : payload);
        if (j.host == null || j.host.isEmpty()) return "自检失败：码里没有地址";
        if (j.port <= 0) return "自检失败：码里端口无效";
        if (host != null && !host.isEmpty() && !host.equals(j.host)) {
            return "自检失败：地址写进去是 " + host + "，读出来却是 " + j.host;
        }
        if (port > 0 && port != j.port) {
            return "自检失败：端口写进去是 " + port + "，读出来却是 " + j.port;
        }
        if (ref != null && !ref.isEmpty() && !ref.equals(j.ref)) {
            return "自检失败：账号 ID 没有完整写进码里（加好友会失败）";
        }
        if (payload != null && Net.isV6(j.host) && payload.indexOf("r=[") < 0) {
            return "自检失败：IPv6 地址没有用方括号包起来，端口会被切错";
        }
        return "";
    }
}
