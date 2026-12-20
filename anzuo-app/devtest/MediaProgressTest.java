import com.anzuo.app.*;

import java.util.ArrayList;
import java.util.List;

/**
 * 媒体进度的分母（D70）的单测。
 *
 * 用户看到的是「朋友圈里的图一直显示 0%」。根因有两层：
 *   ① 收到帖子后从来没发过 GETF —— 一个字节都没请求过；
 *   ② 就算请求了，进度也算不出来：分母只从聊天消息里找，朋友圈的图不在会话里。
 * 这里测的是第 ② 层：一张图不管出现在哪，都得能算出总字节数。
 */
public class MediaProgressTest {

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

    static Chat.Msg img(String mh, long size) {
        Chat.Msg m = new Chat.Msg();
        m.id = "m-" + mh;
        m.mh = mh;
        m.msize = size;
        m.kind = Chat.IMAGE;
        return m;
    }

    static Chat.Post post(String mh, long size) {
        Chat.Post p = new Chat.Post();
        p.id = "p-" + mh;
        p.mh = mh;
        p.msize = size;
        return p;
    }

    public static void main(String[] a) {
        System.out.println("== 媒体进度分母 ==");

        List<Chat.Msg> msgs = new ArrayList<Chat.Msg>();
        List<Chat.Post> posts = new ArrayList<Chat.Post>();

        msgs.add(img("h1", 87_000));
        posts.add(post("h2", 45_000));

        check("会话里的图能算出来", Chat.mediaTotal(msgs, posts, "h1") == 87_000,
                Chat.mediaTotal(msgs, posts, "h1") + "");
        check("朋友圈的图也能算出来", Chat.mediaTotal(msgs, posts, "h2") == 45_000,
                Chat.mediaTotal(msgs, posts, "h2") + "");

        // 同一张图既在会话又在朋友圈：两边的尺寸应当一致，取到哪个都对
        posts.add(post("h1", 87_000));
        check("两边都有时取哪个都一样", Chat.mediaTotal(msgs, posts, "h1") == 87_000,
                Chat.mediaTotal(msgs, posts, "h1") + "");

        check("没见过的图返回 0", Chat.mediaTotal(msgs, posts, "nope") == 0,
                Chat.mediaTotal(msgs, posts, "nope") + "");
        check("空 hash 返回 0", Chat.mediaTotal(msgs, posts, "") == 0, "非 0");
        check("null 列表不崩", Chat.mediaTotal(null, null, "h1") == 0, "非 0");

        // 尺寸为 0 的条目不能当成「已知总量」，否则进度会除以 0
        posts.add(post("h3", 0));
        check("尺寸未知的当作没找到", Chat.mediaTotal(msgs, posts, "h3") == 0,
                Chat.mediaTotal(msgs, posts, "h3") + "");

        // 纯朋友圈场景：会话为空时也必须能算
        check("会话为空时朋友圈仍可算", Chat.mediaTotal(new ArrayList<Chat.Msg>(), posts, "h2") == 45_000,
                Chat.mediaTotal(new ArrayList<Chat.Msg>(), posts, "h2") + "");

        // 帖子的 msize 要能过协议往返（否则对方发过来就是 0）
        Chat.Post p = post("h9", 123_456);
        p.author = "id-a";
        p.ts = 1000;
        p.sig = "sig";
        p.text = "图";
        Chat.Post back = Chat.decPost(Chat.enc(p));
        check("帖子的尺寸能往返", back != null && back.msize == 123_456,
                back == null ? "null" : back.msize + "");
        check("帖子的媒体 hash 能往返", back != null && "h9".equals(back.mh),
                back == null ? "null" : back.mh);

        System.out.println(pass + " 项通过，" + fail + " 项失败");
        if (fail > 0) System.exit(1);
    }
}
