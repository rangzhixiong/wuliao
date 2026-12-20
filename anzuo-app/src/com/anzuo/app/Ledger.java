package com.anzuo.app;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * 账本 = 事件序列。内容只是它的投影。
 *
 * 这样做的好处：同步只需要传事件，收到后重算投影，两台设备的数字必然一致。
 * 投影的基底是 Data.seed()（写死在安装包里、时间戳固定），所以基底本身不需要传。
 */
public class Ledger {

    /** 基底内容（确定性），每次投影都重新生成，避免被就地修改污染 */
    public static List<Model.Content> base() {
        return Data.seed();
    }

    /** 把事件应用到基底上，返回新的内容列表 */
    public static List<Model.Content> project(List<Wire.Ev> evs, String myId) {
        List<Model.Content> list = base();
        if (evs == null || evs.isEmpty()) return list;

        List<Wire.Ev> sorted = Wire.sorted(evs);

        // 一账号一内容一票：同一账号的后投覆盖先投
        LinkedHashMap<String, Wire.Ev> votes = new LinkedHashMap<String, Wire.Ev>();
        ArrayList<Wire.Ev> comments = new ArrayList<Wire.Ev>();
        for (Wire.Ev e : sorted) {
            if ("v".equals(e.kind)) votes.put(e.cid + "|" + e.who, e);
            else if ("c".equals(e.kind)) comments.add(e);
        }

        for (Model.Content c : list) {
            int addC = 0, addD = 0, addR = 0;
            for (Wire.Ev e : votes.values()) {
                if (!c.id.equals(e.cid)) continue;
                if (e.v == 0) addC++;
                else if (e.v == 1) addD++;
                else if (e.v == 2) addR++;
                if (myId != null && myId.equals(e.who)) c.myVote = e.v;
            }
            c.confirm += addC;
            c.doubt += addD;
            c.rebut += addR;

            for (Wire.Ev e : comments) {
                if (!c.id.equals(e.cid)) continue;
                String who = (myId != null && myId.equals(e.who)) ? "我" : shorten(e.who);
                c.list.add(new Model.Comment(who, e.text, e.ts, 0));
            }
            c.comments = c.list.size();
        }
        return list;
    }

    static String shorten(String id) {
        if (id == null || id.length() < 8) return "匿名";
        return id.substring(0, 4) + "…" + id.substring(id.length() - 3);
    }

    public static List<Wire.Ev> addVote(List<Wire.Ev> evs, String cid, String who, int v) {
        List<Wire.Ev> out = new ArrayList<Wire.Ev>(evs);
        out.add(Wire.Ev.vote(cid, who, v, System.currentTimeMillis()));
        return Wire.sorted(out);
    }

    public static List<Wire.Ev> addComment(List<Wire.Ev> evs, String cid, String who, String text) {
        List<Wire.Ev> out = new ArrayList<Wire.Ev>(evs);
        out.add(Wire.Ev.comment(cid, who, text, System.currentTimeMillis()));
        return Wire.sorted(out);
    }

    public static List<Wire.Ev> parse(List<String> lines) {
        List<Wire.Ev> out = new ArrayList<Wire.Ev>();
        if (lines == null) return out;
        for (String l : lines) {
            Wire.Ev e = Wire.dec(l);
            if (e != null) out.add(e);
        }
        return Wire.sorted(out);
    }

    public static List<String> lines(List<Wire.Ev> evs) {
        List<String> out = new ArrayList<String>();
        if (evs == null) return out;
        for (Wire.Ev e : Wire.sorted(evs)) out.add(Wire.enc(e));
        return out;
    }
}
