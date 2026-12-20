import com.anzuo.app.Data;
import com.anzuo.app.Ledger;
import com.anzuo.app.Model;
import com.anzuo.app.Wire;

import java.util.ArrayList;
import java.util.List;

/** 桌面单测：事件 → 内容投影。两台设备拿到同一批事件，数字必须一致。 */
public class LedgerTest {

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

    static Model.Content find(List<Model.Content> l, String id) {
        for (Model.Content c : l) if (id.equals(c.id)) return c;
        return null;
    }

    public static void main(String[] a) {
        System.out.println("[1] 基底必须确定");
        List<Model.Content> b1 = Data.seed();
        List<Model.Content> b2 = Data.seed();
        check("两次生成第一条时间相同", b1.get(0).time == b2.get(0).time,
                b1.get(0).time + " vs " + b2.get(0).time);
        check("第一条基线计数 148/12/3",
                b1.get(0).confirm == 148 && b1.get(0).doubt == 12 && b1.get(0).rebut == 3,
                b1.get(0).confirm + "/" + b1.get(0).doubt + "/" + b1.get(0).rebut);
        check("共 12 条", b1.size() == 12, "" + b1.size());

        System.out.println("[2] 投影：A 投确认、B 投反驳 + 评论");
        String A = "accA", B = "accB";
        List<Wire.Ev> evs = new ArrayList<Wire.Ev>();
        evs.add(Wire.Ev.vote("c001", A, 0, 1700000001000L));
        evs.add(Wire.Ev.vote("c002", B, 2, 1700000002000L));
        evs.add(Wire.Ev.comment("c001", B, "补一个来源", 1700000003000L));

        List<Model.Content> pa = Ledger.project(evs, A);
        List<Model.Content> pb = Ledger.project(evs, B);

        Model.Content a1 = find(pa, "c001"), b1c = find(pb, "c001");
        check("A 看到确认 149", a1.confirm == 149, "" + a1.confirm);
        check("B 看到确认也是 149", b1c.confirm == 149, "" + b1c.confirm);
        check("两边评论数一致", a1.list.size() == b1c.list.size(), a1.list.size() + " vs " + b1c.list.size());
        check("A 的 myVote=确认", a1.myVote == 0, "" + a1.myVote);
        check("A 在 c002 上未投票", find(pa, "c002").myVote == -1, "" + find(pa, "c002").myVote);
        check("B 的 myVote=反驳(c002)", find(pb, "c002").myVote == 2, "" + find(pb, "c002").myVote);
        check("B 在 c001 上未投票", b1c.myVote == -1, "" + b1c.myVote);

        System.out.println("[3] 改票：不能重复计数");
        List<Wire.Ev> evs2 = new ArrayList<Wire.Ev>(evs);
        evs2.add(Wire.Ev.vote("c001", A, 1, 1700000004000L));
        Model.Content a2 = find(Ledger.project(evs2, A), "c001");
        check("确认回到 148", a2.confirm == 148, "" + a2.confirm);
        check("存疑 12→13", a2.doubt == 13, "" + a2.doubt);
        check("myVote 变成存疑", a2.myVote == 1, "" + a2.myVote);

        System.out.println("[4] 两台设备合并同一批事件后完全一致");
        List<Wire.Ev> devA = new ArrayList<Wire.Ev>();
        devA.add(Wire.Ev.vote("c003", A, 0, 1700000005000L));
        List<Wire.Ev> devB = new ArrayList<Wire.Ev>();
        devB.add(Wire.Ev.vote("c004", B, 1, 1700000006000L));
        devB.add(Wire.Ev.comment("c003", B, "我也看到这条了", 1700000007000L));

        List<Wire.Ev> mergedOnA = Wire.merge(devA, devB);
        List<Wire.Ev> mergedOnB = Wire.merge(devB, devA);
        check("链尖一致", Wire.tip(mergedOnA).equals(Wire.tip(mergedOnB)),
                Wire.tip(mergedOnA) + " vs " + Wire.tip(mergedOnB));
        check("高度一致", Wire.height(mergedOnA) == Wire.height(mergedOnB), "");

        List<Model.Content> sa = Ledger.project(mergedOnA, A);
        List<Model.Content> sb = Ledger.project(mergedOnB, B);
        boolean same = true;
        for (int i = 0; i < sa.size(); i++) {
            Model.Content x = sa.get(i), y = sb.get(i);
            if (x.confirm != y.confirm || x.doubt != y.doubt || x.rebut != y.rebut
                    || x.list.size() != y.list.size()) {
                same = false;
                System.out.println("      不一致: " + x.id + " " + x.confirm + "/" + x.doubt + "/" + x.rebut
                        + " vs " + y.confirm + "/" + y.doubt + "/" + y.rebut);
            }
        }
        check("两端投影逐条一致", same, "见上");
        // c003 的基底自带 1 条评论，加上 B 的 1 条应为 2
        check("c003 收到 B 的评论（基底 1 + 新 1）", find(sa, "c003").list.size() == 2,
                "" + find(sa, "c003").list.size());
        check("新评论内容正确", find(sa, "c003").list.get(1).text.equals("我也看到这条了"),
                find(sa, "c003").list.get(1).text);

        System.out.println("[5] 空账本 = 基线");
        List<Model.Content> empty = Ledger.project(new ArrayList<Wire.Ev>(), A);
        check("空账本下计数即基线", find(empty, "c001").confirm == 148, "" + find(empty, "c001").confirm);

        System.out.println("\n通过 " + pass + " / 失败 " + fail);
        if (fail > 0) System.exit(1);
    }
}
