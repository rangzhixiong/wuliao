package com.anzuo.app;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 好友请求表（requests.txt）。
 *
 * 为什么单独一张表、不塞进 friends.txt：好友表和「还没成为好友的人」是两种东西。
 * 混在一起的话，每个「已发出、等对方点同意」的请求都会在通讯录里长出一个空对话框，
 * 而对方一条消息都发不过来（我也没有他的公钥，验签必失败）。
 *
 * 状态机：
 *   我发出（OUT）：PENDING --对方 ok--> 落好友表；--对方 no--> NO
 *   我收到（IN） ：PENDING --我点同意--> 落好友表并回 ok；--我点拒绝--> NO 并回 no
 *
 * 文件格式（TAB 分隔，一行一条，追加安全）：
 *   <账号ID> \t <dir> \t <state> \t <ts> \t <nameB64> \t <pub>
 * name 用 Base64 是因为昵称可能含空格/中文，直接放进 TAB 分隔的行里会串列。
 */
public class Req {

    public static final int IN = 1;      // 别人请求加我
    public static final int OUT = 2;     // 我请求加别人

    public static final int PENDING = 0;
    public static final int OK = 1;
    public static final int NO = 2;

    public String id = "";
    public String name = "";
    public String pub = "";
    /** 我发出的请求里记着「码上的候选地址」，对方一同意就能据此落好友表（逗号分隔） */
    public String addrs = "";
    public int dir = IN;
    public int state = PENDING;
    public long ts;

    private static File file;
    private static final Map<String, Req> MAP = new LinkedHashMap<String, Req>();

    public static synchronized void init(File root) {
        file = new File(root, "requests.txt");
        MAP.clear();
        for (String l : lines(file)) {
            String[] f = l.split("\t", -1);
            if (f.length < 6) continue;
            Req r = new Req();
            r.id = f[0];
            r.dir = (int) num(f[1], IN);
            r.state = (int) num(f[2], PENDING);
            r.ts = num(f[3], 0);
            try {
                r.name = new String(Base64.decode(f[4]), "UTF-8");
            } catch (Exception e) {
                r.name = "";
            }
            r.pub = f[5];
            if (f.length > 6) r.addrs = f[6];
            if (!r.id.isEmpty()) MAP.put(r.id, r);
        }
    }

    public static synchronized Req get(String id) {
        if (id == null) return null;
        return MAP.get(id);
    }

    /** 记一条请求；同一个 ID 只保留一条（后来的覆盖前面的） */
    public static synchronized void put(Req r) {
        if (r == null || r.id == null || r.id.isEmpty()) return;
        MAP.put(r.id, r);
        save();
    }

    public static synchronized void setState(String id, int state) {
        Req r = MAP.get(id);
        if (r == null) return;
        r.state = state;
        save();
    }

    public static synchronized void remove(String id) {
        if (id == null) return;
        MAP.remove(id);
        save();
    }

    /** 全部（新请求在前） */
    public static synchronized List<Req> all() {
        List<Req> out = new ArrayList<Req>(MAP.values());
        java.util.Collections.sort(out, new java.util.Comparator<Req>() {
            public int compare(Req a, Req b) {
                return Long.compare(b.ts, a.ts);
            }
        });
        return out;
    }

    /** 等我处理的（别人请求加我、还没答复） */
    public static synchronized List<Req> waiting() {
        List<Req> out = new ArrayList<Req>();
        for (Req r : all()) if (r.dir == IN && r.state == PENDING) out.add(r);
        return out;
    }

    /** 我发出去、还没被答复的 */
    public static synchronized List<Req> sentWaiting() {
        List<Req> out = new ArrayList<Req>();
        for (Req r : all()) if (r.dir == OUT && r.state == PENDING) out.add(r);
        return out;
    }

    private static synchronized void save() {
        if (file == null) return;
        StringBuilder sb = new StringBuilder();
        for (Req r : MAP.values()) {
            sb.append(r.id).append('\t').append(r.dir).append('\t').append(r.state)
                    .append('\t').append(r.ts).append('\t')
                    .append(Base64.encodeUrl(r.name.getBytes())).append('\t')
                    .append(r.pub == null ? "" : r.pub).append('\t')
                    .append(r.addrs == null ? "" : r.addrs).append('\n');
        }
        FileOutputStream fo = null;
        try {
            fo = new FileOutputStream(file);
            fo.write(sb.toString().getBytes("UTF-8"));
            fo.flush();
        } catch (Exception e) {
            // 写不进去不影响本次会话，只是重启后会丢——不抛，免得把加好友流程打断
        } finally {
            try {
                if (fo != null) fo.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static List<String> lines(File f) {
        List<String> out = new ArrayList<String>();
        if (f == null || !f.exists()) return out;
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String l;
            while ((l = br.readLine()) != null) if (!l.trim().isEmpty()) out.add(l);
        } catch (Exception e) {
            // 读失败就当没有：宁可让请求列表空着，也不要因此崩在启动路径上
        } finally {
            try {
                if (br != null) br.close();
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static long num(String s, long d) {
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return d;
        }
    }
}
