package com.anzuo.app;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** 本地持久化：一条 JSON 存在 SharedPreferences 里（原型阶段没有 DHT / 账本层） */
public class Store {

    private static final String PREF = "anzuo";
    private static final String KEY = "state";
    private static final String LEDGER = "ledger";
    private static final String DISCLOSED = "disclosed";
    private final SharedPreferences sp;

    /** 活动与中继服务各有一个 Store 实例，锁必须是进程级的 */
    private static final Object LOCK = new Object();

    public Store(Context c) {
        sp = c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public Model.AppState load() {
        Model.AppState st = new Model.AppState();
        String raw = sp.getString(KEY, null);
        if (raw == null) return st;
        try {
            JSONObject o = new JSONObject(raw);
            JSONObject a = o.optJSONObject("acct");
            if (a != null) st.account = Model.Account.from(a);
            st.poolTotal = o.optDouble("pt", 100.0);
            st.poolPaid = o.optDouble("pp", 0);
            st.forfeited = o.optDouble("fo", 0);
            st.poolYear = o.optLong("py", 2026);
            JSONArray arr = o.optJSONArray("feed");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject c = arr.optJSONObject(i);
                    if (c != null) st.contents.add(Model.Content.from(c));
                }
            }
        } catch (Exception e) {
            // 损坏就重来，原型阶段不做迁移
        }
        return st;
    }

    public void save(Model.AppState st) {
        try {
            JSONObject o = new JSONObject();
            if (st.account != null) o.put("acct", st.account.toJson());
            o.put("pt", st.poolTotal);
            o.put("pp", st.poolPaid);
            o.put("fo", st.forfeited);
            o.put("py", st.poolYear);
            JSONArray arr = new JSONArray();
            for (Model.Content c : st.contents) arr.put(c.toJson());
            o.put("feed", arr);
            sp.edit().putString(KEY, o.toString()).apply();
        } catch (Exception e) {
            // ignore
        }
    }

    public void clear() {
        sp.edit().remove(KEY).remove(LEDGER).apply();
    }

    // —— 账本：事件序列，唯一需要同步的东西 ——
    public List<Wire.Ev> ledger() {
        synchronized (LOCK) {
        String raw = sp.getString(LEDGER, null);
        if (raw == null) return new ArrayList<Wire.Ev>();
        List<String> lines = new ArrayList<String>();
        try {
            JSONArray a = new JSONArray(raw);
            for (int i = 0; i < a.length(); i++) lines.add(a.getString(i));
        } catch (Exception e) {
            return new ArrayList<Wire.Ev>();
        }
        return Ledger.parse(lines);
        }
    }

    public void saveLedger(List<Wire.Ev> evs) {
        synchronized (LOCK) {
        try {
            JSONArray a = new JSONArray();
            for (String l : Ledger.lines(evs)) a.put(l);
            sp.edit().putString(LEDGER, a.toString()).apply();
        } catch (Exception e) {
        }
        }
    }

    /** 追加一条本地事件（读-改-写在同一把锁里，避免和对端合并互相覆盖） */
    public List<Wire.Ev> appendEvent(Wire.Ev e) {
        synchronized (LOCK) {
            List<Wire.Ev> cur = ledger();
            cur.add(e);
            List<Wire.Ev> out = Wire.sorted(cur);
            saveLedger(out);
            return out;
        }
    }

    public List<Wire.Ev> mergeLedger(List<Wire.Ev> incoming) {
        synchronized (LOCK) {
            List<Wire.Ev> out = Wire.merge(ledger(), incoming);
            saveLedger(out);
            return out;
        }
    }

    // —— 首次启动的披露页是否已确认（U111：只披露，不做授权）——
    public boolean disclosed() {
        return sp.getBoolean(DISCLOSED, false);
    }

    public void setDisclosed() {
        sp.edit().putBoolean(DISCLOSED, true).apply();
    }

    // —— 登录失败的退避状态（D39：只在客户端做退避，不上链）——
    public int failCount() {
        return sp.getInt("fail", 0);
    }

    public long lockUntil() {
        return sp.getLong("lock", 0);
    }

    public void onFail() {
        int n = failCount() + 1;
        long wait;
        if (n <= 1) wait = 10_000L;
        else if (n == 2) wait = 60_000L;
        else if (n == 3) wait = 300_000L;
        else wait = 300_000L * (1L << Math.min(4, n - 3));
        sp.edit().putInt("fail", n).putLong("lock", System.currentTimeMillis() + wait).apply();
    }

    public void onSuccess() {
        sp.edit().putInt("fail", 0).putLong("lock", 0).apply();
    }
}
