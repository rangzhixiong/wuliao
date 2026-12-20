package com.anzuo.app;

import java.io.UnsupportedEncodingException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * 线格式：只依赖 java.*，不碰 Android —— 这样可以在桌面上单测。
 *
 * 一行一个事件，字段用 TAB 分隔，文本里的 TAB/换行/反斜杠做转义。
 * 事件本身是不可变的：hash = SHA-256(内容) 前 16 个十六进制字符，
 * 合并时按 hash 去重，所以同一个事件走多少台设备都只会存在一份。
 */
public class Wire {

    /** 创世：写死在安装包里，改它等于换一条链（D41） */
    private static final String GENESIS_TEXT = "anzuo/genesis/2026-11-22|rules=1|proto=1";

    public static final int PORT = 47821;
    public static final int DAILY_CAP = 50 * 1024 * 1024;

    /**
     * 目录事件的类型标记。text 里是**密文**（见 DirBox），链上没人读得懂。
     *
     * 老版本（< v0.15）的 dec 只认 v/c，会把这种事件当作坏数据丢掉 ——
     * 于是也不会转发。所以「从链上取回通讯录」要求至少有一个 v0.15+ 的节点
     * 手里留着这条链。这是唯一的前置条件，写在交付说明里。
     */
    public static final String KIND_DIR = "d";
    /** 删除/墓碑事件：谁（who）在 ts 删掉了 cid 指向的东西（好友或内容）。 */
    public static final String KIND_DEL = "x";

    public static class Ev {
        public String kind;   // "v" 投票，"c" 评论，"d" 加密的通讯录快照，"x" 删除墓碑
        public String cid;
        public String who;    // 账号 ID
        public int v = -1;    // 投票值：0 确认 / 1 存疑 / 2 反驳
        public String text = "";
        public long ts;
        public String hash;

        public static Ev vote(String cid, String who, int v, long ts) {
            Ev e = new Ev();
            e.kind = "v";
            e.cid = cid;
            e.who = who;
            e.v = v;
            e.ts = ts;
            e.seal();
            return e;
        }

        public static Ev comment(String cid, String who, String text, long ts) {
            Ev e = new Ev();
            e.kind = "c";
            e.cid = cid;
            e.who = who;
            e.text = text;
            e.ts = ts;
            e.seal();
            return e;
        }

        /** 删除墓碑：who 删掉了 cid。text 可存被删对象的人类可读标识（如昵称），仅供展示。 */
        public static Ev del(String cid, String who, long ts) {
            Ev e = new Ev();
            e.kind = KIND_DEL;
            e.cid = cid;
            e.who = who;
            e.text = "";
            e.ts = ts;
            e.seal();
            return e;
        }

        void seal() {
            hash = Wire.sha(enc(this)).substring(0, 16);
        }
    }

    public static String sha(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (UnsupportedEncodingException e) {
            throw new RuntimeException(e);
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    public static String genesis() {
        return sha(GENESIS_TEXT);
    }

    public static String genesis16() {
        return genesis().substring(0, 16);
    }

    // —— 转义 ——
    public static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '\t': sb.append("\\t"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                default: sb.append(c);
            }
        }
        return sb.toString();
    }

    public static String unesc(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) {
                sb.append(c);
                continue;
            }
            char n = s.charAt(++i);
            if (n == 't') sb.append('\t');
            else if (n == 'n') sb.append('\n');
            else if (n == 'r') sb.append('\r');
            else if (n == '\\') sb.append('\\');
            else {
                sb.append('\\');
                sb.append(n);
            }
        }
        return sb.toString();
    }

    /** kind \t cid \t who \t v \t text \t ts */
    public static String enc(Ev e) {
        return e.kind + "\t" + esc(e.cid) + "\t" + esc(e.who) + "\t"
                + e.v + "\t" + esc(e.text) + "\t" + e.ts;
    }

    /** 解析失败返回 null（坏数据一律丢弃，不猜） */
    public static Ev dec(String line) {
        if (line == null) return null;
        String[] f = line.split("\t", -1);
        if (f.length != 6) return null;
        if (!"v".equals(f[0]) && !"c".equals(f[0]) && !KIND_DIR.equals(f[0]) && !KIND_DEL.equals(f[0])) return null;
        Ev e = new Ev();
        e.kind = f[0];
        e.cid = unesc(f[1]);
        e.who = unesc(f[2]);
        try {
            e.v = Integer.parseInt(f[3]);
            e.ts = Long.parseLong(f[5]);
        } catch (Exception x) {
            return null;
        }
        e.text = unesc(f[4]);
        e.hash = sha(enc(e)).substring(0, 16);
        return e;
    }

    // —— 链高与链尖：纯函数，任何设备算出来都一样 ——
    public static int height(List<Ev> evs) {
        return 1 + (evs == null ? 0 : evs.size());
    }

    /**
     * 确定性全序：先按时间，再按 hash。
     * 没有这一步，两台设备合并顺序不同就会算出不同的链尖——它们明明是同一批事件。
     */
    public static List<Ev> sorted(List<Ev> evs) {
        List<Ev> out = new ArrayList<Ev>();
        if (evs != null) for (Ev e : evs) if (e != null) out.add(e);
        java.util.Collections.sort(out, new java.util.Comparator<Ev>() {
            public int compare(Ev a, Ev b) {
                if (a.ts != b.ts) return a.ts < b.ts ? -1 : 1;
                return a.hash.compareTo(b.hash);
            }
        });
        return out;
    }

    public static String tip(List<Ev> evs) {
        String h = genesis();
        for (Ev e : sorted(evs)) h = sha(h + e.hash);
        return h.substring(0, 16);
    }

    /** 按 hash 去重合并，输出已排序 */
    public static List<Ev> merge(List<Ev> mine, List<Ev> incoming) {
        List<Ev> out = new ArrayList<Ev>();
        java.util.HashSet<String> seen = new java.util.HashSet<String>();
        if (mine != null) {
            for (Ev e : mine) {
                if (e != null && seen.add(e.hash)) out.add(e);
            }
        }
        if (incoming != null) {
            for (Ev e : incoming) {
                if (e != null && seen.add(e.hash)) out.add(e);
            }
        }
        return sorted(out);
    }

    public static String bytes(long b) {
        if (b < 1024) return b + " B";
        if (b < 1024 * 1024) return String.format("%.1f KB", b / 1024.0);
        return String.format("%.1f MB", b / 1048576.0);
    }
}
