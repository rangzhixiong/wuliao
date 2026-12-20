package pcnode;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.SourceDataLine;
import javax.sound.sampled.TargetDataLine;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * PC 端实时语音通话（与安卓 Call 同协议）。
 *
 * 信令帧（与安卓端完全一致）：
 *   CALL \t <type> \t <callId>      发起呼叫（type=1 语音）
 *   CACCEPT \t <callId>             接听
 *   CREJECT \t <why> \t <callId>    拒绝/挂断（busy/cancel/declined/end/noanswer）
 *   AUD \t <Base64(PCM)>            音频帧
 *
 * 音频 = 8 kHz / 单声道 / 16 bit 裸 PCM，每帧 20ms（160 样本 = 320 字节）。
 * 用 javax.sound.sampled 的 TargetDataLine（采集）和 SourceDataLine（播放）。
 *
 * 状态机：IDLE / DIALING / RINGING / ACTIVE / ENDED。
 */
public class Call {

    public static final int IDLE = 0, DIALING = 1, RINGING = 2, ACTIVE = 3, ENDED = 4;
    public static final int VOICE = 1, VIDEO = 2;

    public static final int RATE = 8000;
    public static final int FRAME_SAMPLES = 160;              // 20 ms
    public static final int FRAME_BYTES = FRAME_SAMPLES * 2;  // 320 字节

    /** 供 Node 回调：发帧给当前对端。 */
    public interface Sender {
        boolean send(String frame);
        String peerId();
    }

    private static volatile int state = IDLE;
    private static volatile String peer = "";
    private static volatile String detail = "";
    private static volatile long startedAt;
    /** 这通电话是语音还是视频。视频只是多一条 H.264 通道，信令完全一样。 */
    private static volatile int kind = VOICE;

    private static Sender sender;
    private static TargetDataLine mic;
    private static SourceDataLine spk;
    private static Thread micThread, playThread;
    private static final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<byte[]>(40);
    private static volatile boolean running;

    /** 事件回调（GUI/Web 用）。 */
    public interface Listener {
        void onState(int state, String detail, String peer);
    }
    private static volatile Listener listener;

    public static void setSender(Sender s) { sender = s; }
    public static void setListener(Listener l) { listener = l; }

    public static int state() { return state; }
    public static String peer() { return peer; }
    public static String detail() { return detail; }
    /** 语音(1) 还是视频(2) */
    public static int kind() { return kind; }
    /** 这通电话的开始时间。视频帧按它归属，上一通的残留帧不会被画到这一通。 */
    public static long startedAt() { return startedAt; }
    public static boolean isVideo() { return kind == VIDEO; }
    public static boolean busy() { return state == DIALING || state == RINGING || state == ACTIVE; }

    /**
     * 一条通话记录的正文：<b>类型 · 开始时刻 · 时长</b>。
     *
     * <p>与安卓 {@code Call.recordBody} 同名同参，实际拼串在 {@link CallLog}。
     *
     * @param began **这一通自己的开始时间**，不是上一通的、也不是静态字段的
     *              当前值——连续通话时拿错一次，就会写成好几通都从同一时刻开始。
     */
    public static String recordBody(int callKind, long began, long durMs) {
        return CallLog.body(callKind == VIDEO, began, durMs, CallLog.OK);
    }

    /** 带结果的版本：没接通的也要留一行（`· 未接通` / `· 未接来电` / …）。 */
    public static String recordBody(int callKind, long began, long durMs, int outcome) {
        return CallLog.body(callKind == VIDEO, began, durMs, outcome);
    }

    /** mm:ss / h:mm:ss */
    public static String mmss2(long durMs) {
        return CallLog.mmss(durMs);
    }

    private static void fire() {
        Listener l = listener;
        if (l != null) l.onState(state, detail, peer);
    }

    // ================================================================ 呼叫

    /** 发起通话（type = VOICE / VIDEO）。 */
    public static boolean dial(String who) {
        return dial(who, VOICE);
    }

    public static boolean dial(String who, int type) {
        if (busy() || sender == null) return false;
        peer = who;
        kind = type == VIDEO ? VIDEO : VOICE;
        state = DIALING;
        startedAt = System.currentTimeMillis();
        detail = kind == VIDEO ? "正在呼叫（视频）…" : "正在呼叫…";
        fire();
        if (sender.send("CALL\t" + kind + "\t" + who)) {
            return true;
        }
        end("接不上对方");
        return false;
    }

    /** 收到对端 CALL。 */
    public static void onIncoming(String who, int type) {
        if (busy()) {
            if (sender != null) sender.send("CREJECT\tbusy\t" + who);
            return;
        }
        peer = who;
        kind = type == VIDEO ? VIDEO : VOICE;
        state = RINGING;
        detail = kind == VIDEO ? "来电（视频）" : "来电";
        startedAt = System.currentTimeMillis();
        fire();
    }

    /** 接听。 */
    public static void accept() {
        if (state != RINGING) return;
        if (sender != null && sender.send("CACCEPT\t" + peer)) {
            startMedia();
        } else {
            end("接听失败");
        }
    }

    /** 拒绝/取消。 */
    public static void reject() {
        if (state == RINGING || state == DIALING) {
            if (sender != null) sender.send("CREJECT\t" + (state == DIALING ? "cancel" : "declined") + "\t" + peer);
        }
        end("已取消");
    }

    /** 通话中挂断。 */
    public static void hangup() {
        if (state == ACTIVE) {
            if (sender != null) sender.send("CREJECT\tend\t" + peer);
        } else {
            reject();
            return;
        }
        end("已挂断");
    }

    /** 收到对方接听。 */
    public static void onAccept() {
        if (state == DIALING) startMedia();
    }

    /** 收到对方拒绝/挂断。 */
    public static void onReject(String why) {
        if (state == DIALING) {
            if ("busy".equals(why)) end("对方正在通话中");
            else if ("cancel".equals(why)) end("对方取消了呼叫");
            else end("对方拒绝了");
        } else if (state == RINGING) {
            end("对方已挂断");
        } else if (state == ACTIVE) {
            end("end".equals(why) ? "对方已挂断" : "通话已结束");
        }
    }

    /** 呼出/响铃最多等 60 秒。超时必须自己收尾——
     *  否则状态机会永久卡在 DIALING/RINGING，之后每一次来电都被 busy() 直接拒掉，
     *  表现为「手机显示正在通话，网页却一直弹不出窗口」。与安卓端 noanswer 对齐。 */
    public static final long RING_TIMEOUT = 60_000L;

    /** 维护线程每 5 秒调一次。 */
    public static void tick() {
        int s = state;
        if (s != DIALING && s != RINGING) return;
        long waited = System.currentTimeMillis() - startedAt;
        if (waited < RING_TIMEOUT) return;
        Sender sn = sender;
        if (sn != null) {
            if (s == DIALING) sn.send("CREJECT\tcancel\t" + peer);
            else sn.send("CREJECT\tnoanswer\t" + peer);
        }
        end(s == DIALING ? "对方无应答" : "无人接听");
    }

    /** 与对端的连接断了：正在通话就直接收尾，别让界面停在「通话中」。 */
    public static void onLinkLost() {
        int s = state;
        if (s == IDLE || s == ENDED) return;
        end(s == ACTIVE ? "连接已断开" : "对方已离线");
    }

    /** 通话真的发生过（无论接没接通），挂断后回调一次——用来在聊天记录里留一行。 */
    public interface Recorder {
        void onCallEnded(String peer, int callKind, long began, long durMs, int outcome);
    }
    private static volatile Recorder recorder;

    public static void setRecorder(Recorder r) { recorder = r; }

    /** end() 的重入闸：本端挂断、对方挂断、链路断开可能几乎同时从不同线程进来，
     *  state 的读-判断-写不是原子的，不加闸会写出两条一模一样的通话记录。 */
    private static final java.util.concurrent.atomic.AtomicBoolean endGate =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** 结束通话（任意状态）。 */
    public static void end(String why) {
        if (!endGate.compareAndSet(false, true)) return;
        try {
            endLocked(why);
        } finally {
            endGate.set(false);
        }
    }

    private static void endLocked(String why) {
        // 快照必须在这里取：下面几行会清掉 peer / kind，startedAt 也会被下一通覆盖
        // 结束**之前**的状态决定怎么记：ACTIVE 写时长；DIALING = 我呼出没通；
        // RINGING = 别人呼进来我没接。
        final int before = state;
        final boolean wasActive = before == ACTIVE;
        final String who = peer;
        final int k = kind;
        final long began = startedAt;
        final long dur = wasActive ? (System.currentTimeMillis() - began) : 0;

        final int outcome;
        boolean cancelled = "已取消".equals(why);
        if (wasActive) outcome = CallLog.OK;
        else if (before == DIALING) outcome = cancelled ? CallLog.CANCELED : CallLog.MISS_OUT;
        else if (before == RINGING) outcome = cancelled ? CallLog.REJECTED : CallLog.MISS_IN;
        else outcome = -1;

        running = false;
        stopMedia();
        resetWebAudio();
        state = IDLE;
        detail = why == null ? "" : why;
        peer = "";
        kind = VOICE;
        Recorder r = recorder;
        if (outcome >= 0 && r != null && who != null && !who.isEmpty()) {
            r.onCallEnded(who, k, began, dur, outcome);
        }
        fire();
    }

    // ================================================================ 媒体

    private static void startMedia() {
        state = ACTIVE;
        startedAt = System.currentTimeMillis();
        detail = kind == VIDEO ? "视频通话中" : "语音通话中";
        running = true;
        resetWebAudio();
        startAudio();
        fire();
    }

    /**
     * 打开本机音频设备。**失败绝不能终止通话**——
     * 桥跑在阿里云 ECS 上，那里没有任何声卡，getLine 必然抛 LineUnavailableException。
     * 以前这里直接 end()，表现就是「接起来一瞬间自动挂断」：
     * 前端 pollCall 2.5 秒一轮询，state 从 3 掉回 0，视频连 startVideoCall 都没赶上。
     */
    private static void startAudio() {
        try {
            AudioFormat fmt = new AudioFormat(RATE, 16, 1, true, false);
            DataLine.Info micInfo = new DataLine.Info(TargetDataLine.class, fmt);
            mic = (TargetDataLine) AudioSystem.getLine(micInfo);
            mic.open(fmt, FRAME_BYTES * 8);
            mic.start();
        } catch (Exception e) {
            mic = null;
            detail = (kind == VIDEO ? "视频通话中" : "通话中") + "（本机无麦克风）";
        }

        if (mic != null) {
            micThread = new Thread(new Runnable() {
                public void run() {
                    byte[] buf = new byte[FRAME_BYTES];
                    while (running) {
                        if (sender == null) { end("连接已断开"); break; }
                        int n = mic.read(buf, 0, FRAME_BYTES);
                        if (n <= 0) continue;
                        byte[] out = new byte[n];
                        System.arraycopy(buf, 0, out, 0, n);
                        // 发 μ-law（64kbps）而不是裸 PCM（128kbps）：听感电话级，
                        // 上行减半。文本通道用 AULD 标明编码，AUD 仍是老版的裸 PCM。
                        sender.send("AULD\t" + Base64.encode(G711.encode(out, n)));
                    }
                }
            }, "pcnode-mic");
            micThread.setDaemon(true);
            micThread.start();
        }

        try {
            AudioFormat fmt = new AudioFormat(RATE, 16, 1, true, false);
            DataLine.Info spkInfo = new DataLine.Info(SourceDataLine.class, fmt);
            spk = (SourceDataLine) AudioSystem.getLine(spkInfo);
            spk.open(fmt, FRAME_BYTES * 16);
            spk.start();
        } catch (Exception e) {
            spk = null;
        }

        playThread = new Thread(new Runnable() {
            public void run() {
                while (running) {
                    byte[] b;
                    try {
                        b = queue.take();
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (spk != null && b.length > 0) {
                        try { spk.write(b, 0, b.length); } catch (Exception e) { }
                    }
                }
            }
        }, "pcnode-spk");
        playThread.setDaemon(true);
        playThread.start();
    }

    /** 收到一帧音频（旧格式：base64 裸 PCM）——只入队，不在此播放。 */
    public static void onAudio(String b64) {
        if (state != ACTIVE) return;
        byte[] b = Base64.decode(b64);
        if (b.length == 0) return;
        if (!queue.offer(b)) {
            queue.poll();
            queue.offer(b);
        }
    }

    /** 收到一帧音频（文本通道的 μ-law） */
    public static void onAudioUlaw(String b64) {
        if (state != ACTIVE) return;
        byte[] u = Base64.decode(b64);
        if (u.length == 0) return;
        onAudioBin(u);
    }

    /** 收到一帧音频（二进制通道：裸 μ-law 字节） */
    public static void onAudioBin(byte[] ulaw) {
        if (state != ACTIVE || ulaw == null || ulaw.length == 0) return;
        pushWeb(ulaw);                                  // 浏览器那一路也要能听到
        byte[] pcm = G711.decode(ulaw);
        if (!queue.offer(pcm)) {
            queue.poll();
            queue.offer(pcm);
        }
    }

    // ============================================================ 网页音频通路
    /*
     * 网页通话的声音不能走 Java 声卡：
     *   · 桥跑在云服务器上，那里没有麦克风也没有扬声器，getLine 必然失败；
     *   · 就算有声卡，声音也该在用户的浏览器里放，不是服务器机房。
     * 所以音频在这里只做「搬运」：浏览器采集 → POST 上来 → 用 sender 发给对端；
     * 对端发来的帧 → 进下面这个队列 → 浏览器轮询取走自己解码播放。
     */

    /** 浏览器待播放的音频帧（μ-law 原始字节），带递增序号供前端做 after 游标。 */
    public static final class AFrame {
        public final long seq;
        public final byte[] data;
        AFrame(long seq, byte[] data) { this.seq = seq; this.data = data; }
    }

    private static final Object WEB_LOCK = new Object();
    private static final java.util.ArrayDeque<AFrame> webQ = new java.util.ArrayDeque<AFrame>();
    private static long webSeq = 0;
    /** 0.6 秒的缓冲。前端 100 ms 一轮询，留 6 轮的余量，再多就是延迟。 */
    private static final int WEB_Q_MAX = 30;

    private static void pushWeb(byte[] ulaw) {
        synchronized (WEB_LOCK) {
            webQ.addLast(new AFrame(++webSeq, ulaw));
            while (webQ.size() > WEB_Q_MAX) webQ.pollFirst();
            WEB_LOCK.notifyAll();
        }
    }

    /** 取 after 之后的帧（最多 max 条）。前端拿 seq 做游标，不会重复播放。 */
    public static java.util.List<AFrame> webAudioAfter(long after, int max) {
        java.util.List<AFrame> out = new java.util.ArrayList<AFrame>();
        synchronized (WEB_LOCK) {
            for (AFrame f : webQ) {
                if (f.seq > after) {
                    out.add(f);
                    if (out.size() >= max) break;
                }
            }
            // 清掉已经取走的（前端游标之前的），避免队列被旧帧占满
            while (!webQ.isEmpty() && webQ.peekFirst().seq <= after) webQ.pollFirst();
        }
        return out;
    }

    /** 当前音频游标上限，前端第一次拉时用来对齐（避免把上一通的声音放出来）。 */
    public static long webAudioSeq() {
        synchronized (WEB_LOCK) { return webSeq; }
    }

    /** 浏览器采集到的一帧 μ-law：直接转给对端。 */
    public static boolean webUp(byte[] ulaw) {
        if (state != ACTIVE || ulaw == null || ulaw.length == 0) return false;
        Sender s = sender;
        if (s == null) return false;
        return s.send("AULD\t" + Base64.encode(ulaw));
    }

    /** 通话开始/结束时清空网页音频队列，别让上一通的声音漏进来。 */
    private static void resetWebAudio() {
        synchronized (WEB_LOCK) {
            webQ.clear();
            webSeq = 0;
        }
    }

    private static void stopMedia() {
        running = false;
        // playThread 阻塞在 queue.take() 上，光置 running=false 唤不醒它：
        // 下一通它会和新线程抢同一个队列，线程一通一个永久累积。interrupt 让它退出。
        Thread pt = playThread, mt = micThread;
        playThread = null; micThread = null;
        if (pt != null) pt.interrupt();
        if (mt != null) mt.interrupt();
        if (mic != null) { try { mic.stop(); mic.close(); } catch (Exception e) { } mic = null; }
        if (spk != null) { try { spk.stop(); spk.close(); } catch (Exception e) { } spk = null; }
        queue.clear();
    }
}
