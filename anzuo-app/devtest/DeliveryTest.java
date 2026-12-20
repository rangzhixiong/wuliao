import com.anzuo.app.*;

import java.io.File;
import java.util.List;

/**
 * 送达确认与在线检测的桌面单测（D55 / D56 / D57）。
 *
 * 这里测的是判定逻辑，不是「能不能发出去」——后者在 ImTest 里用真 socket 测。
 * 之所以要单独一套：四态、保活、通告这三件事的错法都是「看起来对但边界错」，
 * 只有把时间当作参数喂进去才能覆盖。
 */
public class DeliveryTest {

    static int pass = 0, fail = 0;

    static void check(String name, boolean ok, String detail) {
        if (ok) {
            pass++;
            System.out.println("  ✓ " + name);
        } else {
            fail++;
            System.out.println("  ✗ " + name + "   → " + detail);
        }
    }

    public static void main(String[] args) throws Exception {
        long T = 1764300000000L;

        System.out.println("== 1. 四态判定（D55）==");
        // 收到 ACK → 唯一的确证，压倒一切
        check("有 ACK 就是已送达（即使连接断了）",
                Delivery.stateOf(true, true, T, false, T + 60_000) == Chat.Msg.ST_DELIVERED, "");
        check("有 ACK 就是已送达（即使从没发出过）",
                Delivery.stateOf(true, false, 0, false, T) == Chat.Msg.ST_DELIVERED, "");

        // 写进 socket 且还连着，10 秒内 → 已发出
        check("刚写进去 0 秒 → 已发出",
                Delivery.stateOf(false, true, T, true, T) == Chat.Msg.ST_SENT, "");
        check("已发出 9.9 秒仍是已发出",
                Delivery.stateOf(false, true, T, true, T + 9_900) == Chat.Msg.ST_SENT, "");
        check("已发出正好 10 秒仍是已发出（边界含等号）",
                Delivery.stateOf(false, true, T, true, T + 10_000) == Chat.Msg.ST_SENT, "");
        check("已发出 10.1 秒回落成已暂存",
                Delivery.stateOf(false, true, T, true, T + 10_100) == Chat.Msg.ST_STORED, "");

        // 连接断了，无论多久都是已暂存
        check("写过但连接已断 → 已暂存",
                Delivery.stateOf(false, true, T, false, T + 1_000) == Chat.Msg.ST_STORED, "");
        check("从没发过又没连接 → 已暂存（不该显示「发送中」）",
                Delivery.stateOf(false, false, 0, false, T) == Chat.Msg.ST_STORED, "");
        check("从没发过但有连接 → 待发送",
                Delivery.stateOf(false, false, 0, true, T) == Chat.Msg.ST_DRAFT, "");

        System.out.println();
        System.out.println("== 2. 链路保活（D56）==");
        check("刚收到数据不探活", !Delivery.needPing(T, T + 1_000), "");
        check("20 秒整开始探活", Delivery.needPing(T, T + 20_000), "");
        check("19 秒不探活", !Delivery.needPing(T, T + 19_000), "");
        check("1 分钟仍在探活区间", Delivery.needPing(T, T + 60_000), "");
        check("74 秒不判死", !Delivery.isDead(T, T + 74_000), "");
        check("75 秒整判死", Delivery.isDead(T, T + 75_000), "");
        check("判死之后不再探活（先关掉，别对着死连接发 PING）",
                !Delivery.needPing(T, T + 75_000), "");

        // 探活「只问一次」与「等不到回应就判死」：这两条是移动网假在线的唯一解药
        check("没问过 + 空闲够了 → 该问", Delivery.probeDue(T, 0, T + 20_000), "");
        check("已经问过、还没回 → 不重复问", !Delivery.probeDue(T, T + 20_000, T + 24_000), "");
        check("问出去 14 秒还在等", !Delivery.probeTimeout(T + 20_000, T + 34_000), "");
        check("问出去 15 秒没回 → 判死", Delivery.probeTimeout(T + 20_000, T + 35_000), "");
        check("没在等的时候不会超时", !Delivery.probeTimeout(0, T + 999_000), "");

        System.out.println();
        System.out.println("== 3. 地址通告（D57）==");
        byte[] seed = new byte[32];
        for (int i = 0; i < 32; i++) seed[i] = (byte) (i * 13 + 7);
        String myId = Crypto.accountId(seed);
        String myPub = Crypto.pubB64(seed);
        String addr = "192.168.1.7:47821";

        String canon = Delivery.onlineCanon(myId, T, addr);
        String sig = Crypto.sign(seed, canon);
        check("签名非空", !sig.isEmpty(), "");
        check("自己的通告能验过", Crypto.verify(myPub, canon, sig), "验签失败");
        check("canon 可复现", Delivery.onlineCanon(myId, T, addr).equals(canon), "");

        // 篡改地址 —— 这是最要命的一种攻击：把消息引到攻击者的机器上
        String evil = Delivery.onlineCanon(myId, T, "10.0.0.1:47821");
        check("改地址验不过", !Crypto.verify(myPub, evil, sig), "篡改地址居然验过了");
        // 篡改时间戳 —— 重放旧通告
        String old = Delivery.onlineCanon(myId, T - 86_400_000L, addr);
        check("改时间戳验不过", !Crypto.verify(myPub, old, sig), "篡改时间居然验过了");
        // 换个人签名
        byte[] seed2 = new byte[32];
        for (int i = 0; i < 32; i++) seed2[i] = (byte) (i * 5 + 1);
        String otherSig = Crypto.sign(seed2, canon);
        check("别人代签的通告验不过", !Crypto.verify(myPub, canon, otherSig), "居然验过了");

        System.out.println();
        System.out.println("== 4. 通告的新鲜度 ==");
        check("刚发的通告是新鲜的", Delivery.fresh(T, T + 1_000), "");
        check("5 分钟内算新鲜", Delivery.fresh(T, T + 299_000), "");
        check("5 分 1 秒算过期", !Delivery.fresh(T, T + 301_000), "");
        check("一天前的通告丢弃", !Delivery.fresh(T, T + 86_400_000L), "");
        check("未来 1 分钟的时钟偏差容忍", Delivery.fresh(T + 60_000L, T), "");
        check("未来 6 分钟外的时钟偏差拒绝", !Delivery.fresh(T + 360_000L, T), "");

        System.out.println();
        System.out.println("== 5. 广播上限 ==");
        check("ANNOUNCE_MAX 是 10（不是全部好友）", Delivery.ANNOUNCE_MAX == 10,
                Delivery.ANNOUNCE_MAX + "");
        check("ACK 超时 10 秒", Delivery.ACK_TIMEOUT == 10_000L, Delivery.ACK_TIMEOUT + "");
        check("探活间隔 < 判死线（不然问都来不及问就关了）",
                Delivery.KEEPALIVE_PING < Delivery.KEEPALIVE_DEAD,
                Delivery.KEEPALIVE_PING + "/" + Delivery.KEEPALIVE_DEAD);
        check("判死线 ≤ 90 秒（移动网换基站后不能让人等三分钟）",
                Delivery.KEEPALIVE_DEAD <= 90_000L, Delivery.KEEPALIVE_DEAD + "");
        check("探活超时 + 判死线 < 100 秒（重连成本要低）",
                Delivery.PING_WAIT + Delivery.KEEPALIVE_PING < 100_000L, "");
        check("ACK 超时远小于判死（否则消息会显示「已发出」十分钟）",
                Delivery.ACK_TIMEOUT < Delivery.KEEPALIVE_DEAD, "");

        System.out.println();
        System.out.println("== 6. 状态真的会写进存储 ==");
        File root = new File(System.getProperty("java.io.tmpdir"),
                "anzuo-delivery-" + System.currentTimeMillis());
        root.mkdirs();
        MsgStore st = new MsgStore(root, myId);
        Chat.Msg m1 = Chat.make(myId, "peer-aaaa", Chat.TEXT, "在吗", "", 0, 0, T);
        m1.sig = Crypto.sign(seed, Chat.canon(m1));
        st.append("peer-aaaa", m1);

        List<Chat.Msg> got = st.list("peer-aaaa");
        check("刚追加、还没尝试 → 待发送（不是已送达）",
                got.size() == 1 && got.get(0).state == Chat.Msg.ST_DRAFT,
                got.isEmpty() ? "空" : got.get(0).state + "");

        st.ack(m1.id);
        check("收到 ACK 后 → 已送达",
                st.list("peer-aaaa").get(0).state == Chat.Msg.ST_DELIVERED, "");
        check("acked 标记也同步了",
                st.list("peer-aaaa").get(0).acked, "");

        // 重建一个 store（模拟进程重启）：ACK 过的仍然是已送达，没 ACK 的降级
        Chat.Msg m2 = Chat.make(myId, "peer-aaaa", Chat.TEXT, "第二条", "", 0, 0, T + 1);
        m2.sig = Crypto.sign(seed, Chat.canon(m2));
        st.append("peer-aaaa", m2);

        MsgStore st2 = new MsgStore(root, myId);        // 重新 load
        List<Chat.Msg> after = st2.list("peer-aaaa");
        check("重启后两条都在", after.size() == 2, after.size() + "");
        boolean ackedKept = false, unackedDowngraded = false;
        for (Chat.Msg x : after) {
            if (x.id.equals(m1.id) && x.state == Chat.Msg.ST_DELIVERED) ackedKept = true;
            if (x.id.equals(m2.id) && x.state == Chat.Msg.ST_STORED) unackedDowngraded = true;
        }
        check("重启后已送达的不变", ackedKept, "");
        check("重启后未确认的降级成已暂存（连接一定断了）", unackedDowngraded, "");

        System.out.println();
        System.out.println("通过 " + pass + " / 失败 " + fail);
        if (fail > 0) System.exit(1);
    }
}
