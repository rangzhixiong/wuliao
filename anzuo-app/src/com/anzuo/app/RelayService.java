package com.anzuo.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;

/**
 * 中继：插电 + WiFi 时替邻居转发，**没有开关**（D48）。
 *
 * 用户能停的只有两件事：拔掉充电线、断开 WiFi。剩下的保护是硬上限
 * （50 MB/天、不落盘、不解析），以及一条始终可见的常驻通知。
 */
public class RelayService extends Service implements Net.Sink, Net.Traffic {

    public static final String CH = "relay";
    public static final int NID = 4771;

    // 供界面读取（同进程）
    public static volatile boolean running;
    public static volatile boolean charging;
    public static volatile boolean wifi;
    public static volatile boolean capReached;
    public static volatile int peers;
    public static volatile int sessions;
    public static volatile long todayBytes;
    public static volatile String state = "未启动";
    public static volatile long startedAt;
    /** 应用在前台时也保持监听：这一版通信是主功能，不能等插电才可用（D50） */
    public static volatile boolean foreground;

    private Net.Server server;
    private Comm comm;
    private List<Wire.Ev> evs = new ArrayList<Wire.Ev>();
    private SharedPreferences sp;
    private Handler ui;
    /** 上次本机 IP 集合指纹，用于检测网络切换（WiFi↔移动数据 / IP 漂移） */
    private String lastIpFinger = "";
    private BroadcastReceiver power;
    /** 让 CPU 别在锁屏后睡死的锁，见 {@link #holdWake(boolean)} */
    private android.os.PowerManager.WakeLock wake;

    @Override
    public void onCreate() {
        super.onCreate();
        sp = getSharedPreferences("relay", Context.MODE_PRIVATE);
        ui = new Handler(Looper.getMainLooper());
        evs = new Store(this).ledger();
        comm = Comm.get(this);

        createChannel();
        startForeground(NID, build());

        power = new BroadcastReceiver() {
            public void onReceive(Context c, Intent i) {
                evaluate();
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_POWER_CONNECTED);
        f.addAction(Intent.ACTION_POWER_DISCONNECTED);
        f.addAction(ConnectivityManager.CONNECTIVITY_ACTION);
        registerReceiver(power, f);

        evaluate();
        ui.postDelayed(tick, 4000);
    }

    private final Runnable tick = new Runnable() {
        public void run() {
            evaluate();
            notifyNow();
            ui.postDelayed(this, 4000);
        }
    };

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        evaluate();
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent i) {
        return null;
    }

    @Override
    public void onDestroy() {
        ui.removeCallbacks(tick);
        try {
            unregisterReceiver(power);
        } catch (Exception e) {
        }
        if (server != null) server.stop();
        server = null;
        holdWake(false);
        running = false;
        state = "已停止";
        super.onDestroy();
    }

    // ============================================================ 状态判定
    /**
     * 让 CPU 别在锁屏后睡死。
     *
     * 前台服务只保证「进程不被杀」，**不保证 CPU 不被挂起**：屏幕一黑，系统很快
     * 进 Doze，8 秒一轮的维护线程（探活、补发、重拨）全部停摆，PING 发不出去。
     * 移动数据的 CGNAT 表项 30 秒就过期，云上那台桥于是把我们判死——这就是
     * 「手机一锁屏，桥端就掉线」的直接原因。
     *
     * 只拿 PARTIAL_WAKE_LOCK（不点屏，只按住 CPU）；有网就持、彻底断网才放。
     * 代价是待机功耗略增，换来的是连接不再莫名其妙消失。
     */
    private void holdWake(boolean on) {
        try {
            android.os.PowerManager pm =
                    (android.os.PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null) return;
            if (wake == null) {
                wake = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "anzuo:link");
                wake.setReferenceCounted(false);
            }
            if (on && !wake.isHeld()) {
                wake.acquire();
            } else if (!on && wake.isHeld()) {
                wake.release();
            }
        } catch (Exception e) {
            // 拿不到锁不该让服务起不来：最坏退化成「锁屏后可能掉线」，不能变成「完全不能用」
        }
    }

    private boolean isCharging() {
        try {
            Intent i = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i == null) return false;
            int st = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            int plug = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            return st == BatteryManager.BATTERY_STATUS_CHARGING
                    || st == BatteryManager.BATTERY_STATUS_FULL
                    || plug != 0;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isNetwork() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network n = cm.getActiveNetwork();
            if (n == null) return false;
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            return c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isWifi() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network n = cm.getActiveNetwork();
            if (n == null) return false;
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            return c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        } catch (Exception e) {
            return false;
        }
    }

    private long loadTodayBytes() {
        int day = today();
        if (sp.getInt("day", 0) != day) {
            sp.edit().putInt("day", day).putLong("bytes", 0).apply();
            return 0;
        }
        return sp.getLong("bytes", 0);
    }

    private int today() {
        java.util.Calendar c = java.util.Calendar.getInstance();
        return c.get(java.util.Calendar.YEAR) * 1000 + c.get(java.util.Calendar.DAY_OF_YEAR);
    }

    private void addBytes(long n) {
        todayBytes += n;
        sp.edit().putInt("day", today()).putLong("bytes", todayBytes).apply();
    }

    synchronized void evaluate() {
        charging = isCharging();
        boolean wasWifi = wifi;
        wifi = isWifi();
        todayBytes = loadTodayBytes();
        capReached = todayBytes >= Wire.DAILY_CAP;

        // 网络指纹：WiFi 状态 + 本机 IP 集合。变了说明「我换了网络」（切 WiFi/移动
        // 数据、换了热点、IP 漂移），此时旧地址全作废，必须重新 announce 到 DHT，
        // 否则对端手里还是旧地址，永远拨不通。这是跨网「在线」的关键一环。
        String ipFinger = String.valueOf(Net.localIps());
        boolean netChanged = (wasWifi != wifi) || !ipFinger.equals(lastIpFinger);
        lastIpFinger = ipFinger;

        // 常驻模型：只要联网就监听。插电与否只影响「是否愿意替陌生人转发」，不影响自己收发。
        boolean ok = isNetwork() && !capReached;
        holdWake(ok);      // 有网就按住 CPU：锁屏后心跳还得继续发，否则桥那边会判死
        if (ok) {
            if (server == null) {
                server = new Net.Server(this);
                server.traffic = this;
                server.chat = new Net.ChatHandler() {
                    public void onChat(Net.Link link) {
                        if (comm != null) comm.onChat(link);
                    }
                };
            }
            if (comm != null) comm.bind(server);
            boolean wasUp = server.isRunning();
            if (!wasUp && !server.start()) {
                running = false;
                state = "监听失败 · " + server.lastError();
                return;
            }
            running = true;
            if (startedAt == 0) startedAt = System.currentTimeMillis();
            state = "运行中 · 端口 " + Wire.PORT;
            // 从「没在监听」变成「在监听」，才算一次真正的上线：换个地址通告（D57）
            if (!wasUp && comm != null) comm.announce();
            // 网络切换（WiFi↔移动数据 / IP 变化）也要重新通告 + 重新喂引导节点
            if (netChanged && comm != null) {
                comm.refreshBootstraps();
                comm.announce();
            }
        } else {
            if (server != null && server.isRunning()) server.stop();
            running = false;
            state = !isNetwork() ? "已暂停 · 没有网络" : "已暂停 · 今日额度已用尽";
        }
    }

    // ============================================================ Net.Sink
    public List<Wire.Ev> all() {
        return evs;
    }

    public void onMerge(List<Wire.Ev> incoming) {
        Store s = new Store(this);
        s.mergeLedger(incoming);
        evs = s.ledger();
        sessions++;
        state = "刚刚服务了 1 位邻居";
    }

    public void onPeer(int active) {
        peers = active;
    }

    public void onTraffic(long up, long down, boolean own) {
        if (own) return;           // 自己的通信不计入中继额度（D49）
        addBytes(up + down);
        if (todayBytes >= Wire.DAILY_CAP) {
            capReached = true;
            evaluate();
        }
    }

    // ============================================================ 通知
    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel c = new NotificationChannel(CH, "中继", NotificationManager.IMPORTANCE_LOW);
        c.setDescription("插电与 WiFi 时替邻居转发控制面消息");
        c.setShowBadge(false);
        nm.createNotificationChannel(c);
    }

    private Notification build() {
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class),
                Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);

        int online = comm == null ? 0 : comm.onlineCount();
        String text = running
                ? "在线 · " + online + " 位好友 · 为 " + peers + " 位邻居转发 · 今日 " + Wire.bytes(todayBytes)
                : state + " · 今日 " + Wire.bytes(todayBytes);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CH);
        } else {
            b = new Notification.Builder(this);
        }
        b.setContentTitle("无聊 · 中继")
                .setContentText(text)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pi)
                .setShowWhen(false);
        if (Build.VERSION.SDK_INT >= 21) b.setCategory(Notification.CATEGORY_SERVICE);
        return b.build();
    }

    private void notifyNow() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NID, build());
        } catch (Exception e) {
        }
    }

    public static void start(Context c) {
        try {
            Intent i = new Intent(c, RelayService.class);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Exception e) {
        }
    }
}
