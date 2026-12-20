package com.anzuo.app;

import java.util.ArrayList;
import java.util.List;

/**
 * 「待加的好友」——扫了码、但本机还没有账号时先把这次介绍存下来。
 *
 * 为什么需要它（D64）：欢迎页明确鼓励「第一次用先扫别人的码」，
 * 但那一刻 Comm 还没身份（ready() == false），加好友那一步只能放弃。
 * 而码是一次性的——不存下来，注册完就再也没有第二次机会加了。
 *
 * 编码用 Wire.esc 转义，纯字符串，桌面上可以单测。
 */
public class Pending {

    public String ref = "";                       // 对方的账号 ID（自证身份，不会冒名）
    public String name = "";                      // 码里带的昵称，可能为空
    public int port = Wire.PORT;
    public List<String> addrs = new ArrayList<String>();

    public boolean ok() {
        return ref != null && !ref.isEmpty() && addrs != null && !addrs.isEmpty();
    }

    /** v1 \t ref \t name \t port \t a,b,c */
    public static String encode(Pending p) {
        if (p == null || p.ref == null || p.ref.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("v1\t").append(Wire.esc(p.ref)).append("\t").append(Wire.esc(p.name))
                .append("\t").append(p.port).append("\t");
        boolean first = true;
        if (p.addrs != null) {
            for (String h : p.addrs) {
                if (h == null || h.isEmpty()) continue;
                if (!first) sb.append(',');
                sb.append(Wire.esc(h));
                first = false;
            }
        }
        return sb.toString();
    }

    /** 坏数据返回 null，绝不抛——存坏了就当没存过 */
    public static Pending decode(String s) {
        if (s == null || s.trim().isEmpty()) return null;
        String[] f = s.split("\t", -1);
        if (f.length < 5 || !"v1".equals(f[0])) return null;
        Pending p = new Pending();
        p.ref = Wire.unesc(f[1]);
        p.name = Wire.unesc(f[2]);
        try {
            p.port = Integer.parseInt(f[3].trim());
        } catch (Exception e) {
            p.port = Wire.PORT;
        }
        if (p.port <= 0 || p.port > 65535) p.port = Wire.PORT;
        for (String one : f[4].split(",")) {
            String h = Wire.unesc(one).trim();
            if (!h.isEmpty() && !p.addrs.contains(h)) p.addrs.add(h);
        }
        return p.ok() ? p : null;
    }

    public String addrLine() {
        StringBuilder sb = new StringBuilder();
        for (String h : addrs) {
            if (sb.length() > 0) sb.append(" / ");
            sb.append(Qr.bracket(h)).append(":").append(port);
        }
        return sb.toString();
    }
}
