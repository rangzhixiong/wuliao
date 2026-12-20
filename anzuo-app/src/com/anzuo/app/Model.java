package com.anzuo.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** 数据模型 + 序列化（org.json，系统自带） */
public class Model {

    public static final String[] LABELS = {"多方证实", "单一来源", "存在争议", "已被反驳", "信息不足"};
    public static final int[] LABEL_COLORS = {UI.GREEN, UI.BLUE, UI.AMBER, UI.RED, UI.MUTED};

    public static class Comment {
        public String author;
        public String text;
        public long time;
        public int agree;

        public Comment(String author, String text, long time, int agree) {
            this.author = author;
            this.text = text;
            this.time = time;
            this.agree = agree;
        }
    }

    public static class Content {
        public String id;
        public String title;
        public String source;
        public String body;
        public int label;
        public long time;
        public int confirm;
        public int doubt;
        public int rebut;
        public int sample;          // 抽样人数
        public int myVote = -1;     // -1 未投，0 确认，1 存疑，2 反驳
        public int comments;
        public List<Comment> list = new ArrayList<Comment>();
        public boolean caught;      // 本轮是否被抽中（20%）
        public int year;

        public int answered() {
            return confirm + doubt + rebut;
        }

        public JSONObject toJson() throws JSONException {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("t", title);
            o.put("s", source);
            o.put("b", body);
            o.put("l", label);
            o.put("ts", time);
            o.put("c", confirm);
            o.put("d", doubt);
            o.put("r", rebut);
            o.put("n", sample);
            o.put("v", myVote);
            o.put("y", year);
            JSONArray arr = new JSONArray();
            for (Comment c : list) {
                JSONObject co = new JSONObject();
                co.put("a", c.author);
                co.put("x", c.text);
                co.put("ts", c.time);
                co.put("g", c.agree);
                arr.put(co);
            }
            o.put("cm", arr);
            return o;
        }

        public static Content from(JSONObject o) {
            Content c = new Content();
            c.id = o.optString("id");
            c.title = o.optString("t");
            c.source = o.optString("s");
            c.body = o.optString("b");
            c.label = o.optInt("l");
            c.time = o.optLong("ts");
            c.confirm = o.optInt("c");
            c.doubt = o.optInt("d");
            c.rebut = o.optInt("r");
            c.sample = o.optInt("n");
            c.myVote = o.optInt("v", -1);
            c.year = o.optInt("y", 2026);
            JSONArray arr = o.optJSONArray("cm");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject co = arr.optJSONObject(i);
                    if (co == null) continue;
                    c.list.add(new Comment(co.optString("a"), co.optString("x"),
                            co.optLong("ts"), co.optInt("g")));
                }
            }
            c.comments = c.list.size();
            return c;
        }
    }

    public static class Account {
        public String id;          // 账号 ID（H(公钥)）
        public String name;
        public String salt;        // base64
        public String env;         // base64 信封
        public String seed;        // base64（本地落盘，D40）
        /**
         * 种子是从短语派生出来的（true），还是旧版本随机生成、只被短语加密的（false）。
         *
         * 差别只有一个，但很致命：派生出来的种子，任何设备输入同样 6 个词都是
         * 同一个账号；随机种子的账号一旦信封丢失（卸载/换机），短语就再也解不开，
         * 账号找不回来。界面上要如实区分，不能让旧账号用户以为换个手机就能登。
         */
        public boolean derived;
        public long registeredAt;
        public long lastActive;
        /**
         * 我自己的头像（D71）：媒体哈希 + 版本 + 字节数。
         *
         * 存进账号 JSON 而不是通讯录，是因为它不是「某个好友的东西」，
         * 而是「我是谁」。换设备时它跟 seed 一起没了——所以每次连上好友，
         * 对方都会把他的那份报给你，再补回来。
         */
        public String avatar;
        public long avatarTs;
        public long avatarSize;
        public double balance;
        public double todayEarn;
        public long dayStamp;

        public JSONObject toJson() throws JSONException {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("nm", name);
            o.put("sa", salt);
            o.put("ev", env);
            o.put("sd", seed);
            o.put("dv", derived);
            o.put("ra", registeredAt);
            o.put("la", lastActive);
            o.put("ba", balance);
            o.put("te", todayEarn);
            o.put("ds", dayStamp);
            o.put("av", avatar == null ? "" : avatar);
            o.put("avt", avatarTs);
            o.put("avs", avatarSize);
            return o;
        }

        public static Account from(JSONObject o) {
            Account a = new Account();
            a.id = o.optString("id");
            a.name = o.optString("nm");
            a.salt = o.optString("sa");
            a.env = o.optString("ev");
            a.seed = o.optString("sd");
            // 老账号没有这个字段：读不到就是 false（随机种子），不能默认成 true
            a.derived = o.optBoolean("dv", false);
            a.registeredAt = o.optLong("ra");
            a.lastActive = o.optLong("la");
            a.balance = o.optDouble("ba", 0);
            a.todayEarn = o.optDouble("te", 0);
            a.dayStamp = o.optLong("ds");
            a.avatar = o.optString("av");
            a.avatarTs = o.optLong("avt");
            a.avatarSize = o.optLong("avs");
            return a;
        }

        public int daysIdle(long now) {
            return (int) Math.max(0, (now - lastActive) / 86400000L);
        }

        public int state(long now) {
            int d = daysIdle(now);
            if (d >= 365) return 2;     // 死账户
            if (d >= 90) return 1;      // 非活跃
            return 0;                   // 活跃
        }

        public String stateName(long now) {
            int s = state(now);
            return s == 0 ? "活跃" : (s == 1 ? "非活跃" : "死账户");
        }
    }

    public static class AppState {
        public Account account;
        public List<Content> contents = new ArrayList<Content>();
        public double poolTotal = 100.0;
        public double poolPaid = 0.0;
        public double forfeited = 0.0;
        public long poolYear = 2026;
        public String phraseHint = "";   // 只用于注册后一次性展示
    }
}
