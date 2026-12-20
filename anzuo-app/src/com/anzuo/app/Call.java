package com.anzuo.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.Camera;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * 实时语音 / 视频通话。
 *
 * 没有 WebRTC，也不用任何编解码库：
 *   音频 = 8 kHz / 单声道 / 16 bit 裸 PCM，每帧 20 ms（320 字节）
 *   视频 = 相机预览 320×240，逐帧 JPEG（质量 35），每秒 8 帧
 *
 * 为什么这样够用：局域网 5 MB/s，一路通话 16 KB/s（音频）+ 90 KB/s（视频），
 * 只占 2%。牺牲的是质量与效率，换来的是零依赖、可读、可测。
 *
 * 帧走的是与聊天同一条 TCP 长连接（同一条 NAT 孔）。TCP 会重传丢失的帧，
 * 所以画面在丢包时是「卡一下」而不是「花屏」——这对通话是可以接受的取舍。
 */
public class Call {

    public static final int IDLE = 0, DIALING = 1, RINGING = 2, ACTIVE = 3, ENDED = 4;

    /** 呼出/响铃最多等多久，到点自己收尾。与 PC 端 {@code Call.RING_TIMEOUT} 同参。
     *  没有这一条，对方不在线时本端会永远停在「正在呼叫」（见 startRingTimeout 注释）。 */
    public static final long RING_TIMEOUT = 60_000L;
    public static final int VOICE = 1, VIDEO = 2;

    public static final int RATE = 8000;
    public static final int FRAME_SAMPLES = 160;              // 20 ms
    public static final int FRAME_BYTES = FRAME_SAMPLES * 2;
    // 视频：H.264 硬编硬解。
    // 省流量关键：不硬撑 720p，降到 640x360（360p）。同样码率下每像素码率密度
    // 是 720p 的近 3 倍，画面「小但清晰」，绝不马赛克。这是抖音/微信弱网的
    // 核心策略——降分辨率保画质密度，而不是高分辨率糊成马赛克。
    // 640x360 @ 0.6Mbps ≈ 每像素 2.6bit，非常清晰；比 720p 省一半多流量。
    public static final int VIDEO_W = 640, VIDEO_H = 360;
    public static final int VIDEO_FPS = 15;
    public static final int VIDEO_BITRATE = 1_200_000;        // 640x360 的基准码率（原来一刀切 600k，720p 必糊）

    /**
     * 码率必须跟着**实际编码尺寸**走。
     *
     * 之前所有分辨率都写死 600 kbps：640x360 勉强够，一旦相机给的预览是 864x480
     * 或 1280x720，同样的比特数要摊到 2~4 倍的像素上，每像素比特数掉到 1/4，
     * 画面就是「能动，但糊成一片、还伴随大块马赛克」。
     */
    static int videoBitrateFor(int w, int h) {
        long px = (long) w * h;
        if (px <= 640L * 480) return VIDEO_BITRATE;   // 360p / 480p → 1.2 Mbps
        if (px <= 960L * 540) return 2_000_000;       // 540p       → 2 Mbps
        return 2_500_000;                              // 720p 及以上 → 2.5 Mbps
    }

    /** 预览宽超过这个值就先 2× 降采样再编码（720p 的像素量是 360p 的 4 倍） */
    static final int MAX_ENCODE_W = 960;

    public static volatile int state = IDLE;
    public static volatile int kind = VOICE;
    public static volatile String peer = "";
    public static volatile String detail = "";
    public static volatile long startedAt;
    public static volatile Bitmap remoteFrame;
    public static volatile String lastError = "";

    private static Comm comm;
    private static Context ctx;
    private static AudioRecord rec;
    private static AudioTrack play;
    private static Thread micThread, playThread, camThread;
    private static final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<byte[]>(40);
    private static volatile boolean running;

    private static Camera camera;
    private static SurfaceHolder previewHolder;    // 本地小窗：相机预览直接渲到这里
    private static volatile boolean sendVideo;
    private static int cameraId = -1;              // 当前摄像头 id；-1=还没定，默认前置
    private static boolean cameraFront = true;     // 当前是否前置

    // H.264 硬编（发送端）
    private static MediaCodec encoder;
    private static Surface encoderSurface;
    private static byte[] nv21Buf;
    private static long encoderFrameIdx = 0;     // 发送端帧序号（用于接收端判断新旧/乱序）
    private static int encW = 0, encH = 0;       // 当前编码器的实际尺寸（随预览尺寸变）
    // H.264 硬解（接收端）
    private static MediaCodec decoder;
    private static Surface decoderSurface;         // 解码器输出目标（remote 的 Surface）

    public static void init(Comm c, Context context) {
        comm = c;
        ctx = context;
    }

    public static boolean busy() {
        return state == DIALING || state == RINGING || state == ACTIVE;
    }

    // ================================================================ 呼叫
    /**
     * 发起通话。
     *
     * 这里不再「连不上就直接报错」：人已经点了按钮，此刻连接恰好还没建好
     * （8 秒才扫一次）是完全正常的，弹一句「对方未连接」等于把锅甩给用户。
     * 现在的做法是先催一次连接，最多等 10 秒，连上就立刻发 CALL。
     */
    public static boolean dial(final String who, final int type) {
        if (busy() || comm == null) return false;
        kind = type;
        peer = who;
        state = DIALING;
        startedAt = System.currentTimeMillis();
        detail = type == VIDEO ? "正在呼叫（视频）…" : "正在呼叫…";
        // 拨号必须有超时：CALL 帧经桥发出去是「成功」的（返回 true），但对方不在线时
        // 桥只会回一个 NO_PEER，本端什么都不会发生——没有这一条，状态机就永远停在
        // 「正在呼叫」，用户只能自己点挂断，而且这通电话不会留下任何记录。
        startRingTimeout(RING_TIMEOUT);
        // 立刻通知界面一次。界面判断「通话结束」靠的是 onChange 里 busy 从 true 掉到
        // false 的下降沿（MainActivity.wasCallBusy）；如果拨号这一步从不 fire，
        // wasCallBusy 就一直是 false，60 秒超时结束时那个下降沿根本检测不到——
        // 表现是「已经显示对方无应答，却停在通话页不退回聊天」。
        if (comm != null) comm.notifyCall();

        // 直连优先，连不上就经桥——真机↔模拟器这种 NAT 死角只能靠桥建立通话
        if (comm.sendTo(who, "CALL\t" + type + "\t" + comm.myId)) {
            Ring.start(false);
            return true;
        }

        detail = "正在接上对方…";
        Ring.start(false);
        comm.poke(who);

        Thread t = new Thread(new Runnable() {
            public void run() {
                for (int i = 0; i < 25; i++) {          // 25 × 400ms = 10 秒
                    if (state != DIALING) return;
                    sleep(400);
                    if (comm == null) return;
                    if (comm.sendTo(who, "CALL\t" + type + "\t" + comm.myId)) {
                        detail = type == VIDEO ? "正在呼叫（视频）…" : "正在呼叫…";
                        return;
                    }
                    if (i % 2 == 1) comm.poke(who);     // 每两轮再催一次拨号
                }
                if (state == DIALING) {
                    end("接不上对方：对方要在线，且两边的网络能通");
                }
            }
        }, "anzuo-call-dial");
        t.setDaemon(true);
        t.start();
        return true;
    }

    /** 对端发来 CALL —— 只登记状态，接听由界面决定 */
    static void onIncoming(String who, int type, String callId) {
        if (busy()) {
            if (comm != null) comm.sendTo(who, "CREJECT\tbusy\t" + callId);
            return;
        }
        if (comm == null) return;
        peer = who;
        kind = type;
        state = RINGING;
        detail = "来电";
        startedAt = System.currentTimeMillis();
        Ring.start(true);
        startRingTimeout(RING_TIMEOUT);      // 没人接就一直响下去，不合适
        comm.notifyCall();
    }

    public static void accept() {
        if (state != RINGING) return;
        Ring.stop();
        if (comm != null && comm.sendTo(peer, "CACCEPT\t" + comm.myId)) {
            startMedia();
            return;
        }
        // 铃响的这几秒里连接断了：别立刻说「已断开」，先试着接回来
        detail = "正在接通…";
        if (comm != null) comm.poke(peer);
        Thread t = new Thread(new Runnable() {
            public void run() {
                for (int i = 0; i < 12; i++) {          // 12 × 300ms = 3.6 秒
                    if (state != RINGING) return;
                    sleep(300);
                    if (comm == null) return;
                    if (comm.sendTo(peer, "CACCEPT\t" + comm.myId)) {
                        startMedia();
                        return;
                    }
                    if (i % 2 == 1) comm.poke(peer);
                }
                if (state == RINGING) end("接听失败：和对方的连接已经断了");
            }
        }, "anzuo-call-accept");
        t.setDaemon(true);
        t.start();
    }

    public static void reject() {
        if (state == RINGING || state == DIALING) {
            if (comm != null) {
                comm.sendTo(peer, "CREJECT\t" + (state == DIALING ? "cancel" : "declined") + "\t" + comm.myId);
            }
        }
        end("已取消");
    }

    /**
     * 通话中（ACTIVE）主动挂断：必须给对方发一个终止信号，否则对方不知道、
     * 通话界面永远不退出。之前挂断按钮不分状态都走 reject()，而 reject() 只在
     * RINGING/DIALING 发 CREJECT，ACTIVE 挂断时静默 end，对方毫无感知。
     */
    public static void hangup() {
        if (state == ACTIVE) {
            if (comm != null) {
                comm.sendTo(peer, "CREJECT\tend\t" + comm.myId);
            }
        } else {
            reject();
            return;
        }
        end("已挂断");
    }

    static void onAccept(String callId) {
        if (state == DIALING) startMedia();
    }

    static void onReject(String why) {
        if (state == DIALING) {
            if ("busy".equals(why)) end("对方正在通话中");
            else if ("cancel".equals(why)) end("对方取消了呼叫");
            else end("对方拒绝了");
        } else if (state == RINGING) {
            // 主叫挂断时发的是 CREJECT cancel：这边也要停铃并退出
            end("对方已挂断");
        } else if (state == ACTIVE) {
            // 通话中被对方挂断（hangup 发的是 CREJECT end），这边要立即退出
            end("end".equals(why) ? "对方已挂断" : "通话已结束");
        }
    }

    /** end() 的重入闸。
     *  本端挂断、对方挂断、链路断开（onLinkLost）可能几乎同时到达三个不同的线程；
     *  state 是 volatile int，读-判断-写不是原子的，两边都会看到 ACTIVE，
     *  于是同一通电话会在聊天里写出**两条**记录（连时长都一样）。 */
    private static final java.util.concurrent.atomic.AtomicBoolean endGate =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    public static void end(String why) {
        if (!endGate.compareAndSet(false, true)) return;
        try {
            endLocked(why);
        } finally {
            endGate.set(false);
        }
    }

    private static void endLocked(String why) {
        boolean was = busy();
        // 结束**之前**的状态决定这一通该怎么记：
        //   ACTIVE  → 通了，写时长
        //   DIALING → 我呼出去但没接通（被拒/无人接/根本连不上）
        //   RINGING → 别人呼进来但我没接（超时、对方挂断、我点拒绝）
        //   IDLE    → 这一通根本没开始（busy 被弹掉等），不留记录
        final int before = state;
        final boolean wasActive = before == ACTIVE;
        final String who = peer;
        final int k = kind;
        // 开始时刻必须在这里取一份快照再往下走：后面 stopMedia()/清 peer 都会动
        // 静态状态，而且 end() 有可能被两边的线程同时走到（本端挂断 + 对方挂断），
        // 拿"当前"的 startedAt 去算时长，第二通就会把第一通的开始时间算进去。
        final long began = startedAt;
        final long dur = wasActive ? (System.currentTimeMillis() - began) : 0;

        // 没接通的也要记录：用户点了一次视频，界面上什么都不留，
        // 过一会儿就分不清「我拨过没有 / 对方是不是没接」。
        final int outcome;
        boolean cancelled = "已取消".equals(why);
        if (wasActive) outcome = CallLog.OK;
        else if (before == DIALING) outcome = cancelled ? CallLog.CANCELED : CallLog.MISS_OUT;
        else if (before == RINGING) outcome = cancelled ? CallLog.REJECTED : CallLog.MISS_IN;
        else outcome = -1;

        running = false;
        // playThread 阻塞在 queue.take() 上，只把 running 置 false 唤不醒它：
        // 它会一直睡到下一通有音频入队，然后和新一通的线程抢同一个队列——
        // 轻则声音断续，重则线程一通一个永久累积。interrupt 让 take() 抛异常退出。
        Thread pt = playThread, mt = micThread, ct = camThread;
        playThread = null; micThread = null; camThread = null;
        if (pt != null) pt.interrupt();
        if (mt != null) mt.interrupt();
        if (ct != null) ct.interrupt();
        Ring.stop();
        stopMedia();
        state = IDLE;
        detail = why == null ? "" : why;
        peer = was ? peer : "";
        // 先写通话记录，再通知界面刷新：onChange 会弹栈退回聊天页并重新渲染，
        // 若记录写在 notifyCall 之后，退回的那一瞬还看不到这条通话记录。
        if (outcome >= 0 && comm != null && who != null && !who.isEmpty()) {
            comm.recordCall(who, k, began, dur, outcome);
        }
        if (comm != null) comm.notifyCall();
    }

    /**
     * 呼出/响铃最多等 60 秒，到点自己收尾。与 PC 端 `Call.RING_TIMEOUT` 同参。
     *
     * <p>两个状态都要管：
     * <ul>
     *   <li>RINGING（别人呼进来，我不接）—— 不管就一直响到没电；</li>
     *   <li>DIALING（我呼出去）—— CALL 帧经桥发出去是"成功"的，对方不在线时桥只回
     *       一个 NO_PEER，本端毫无反应，状态机就永久停在「正在呼叫」，只能手动挂断，
     *       而且这通电话不会留下任何记录。这条是 2026-11-29 实测出来的：拨给离线
     *       设备，2 分钟还在转圈。</li>
     * </ul>
     *
     * <p>必须带代次守卫：上一通的超时线程可能还在睡，若不比对 {@code startedAt}，
     * 它会醒过来把**下一通**正在响铃的电话挂掉。
     */
    private static void startRingTimeout(final long ms) {
        final long myGen = startedAt;
        Thread t = new Thread(new Runnable() {
            public void run() {
                long until = System.currentTimeMillis() + ms;
                while ((state == RINGING || state == DIALING)
                        && System.currentTimeMillis() < until) {
                    sleep(500);
                }
                if (startedAt != myGen) return;          // 已经是另一通了
                int s = state;
                if (s != RINGING && s != DIALING) return;
                if (comm != null) {
                    // 呼出超时发 cancel（对方若已响铃，等于"我这边先挂了"）；
                    // 来电超时发 noanswer（告诉主叫：没人接，不是被拒）。
                    comm.sendTo(peer, s == DIALING
                            ? "CREJECT\tcancel\t" + comm.myId
                            : "CREJECT\tnoanswer\t" + comm.myId);
                }
                end(s == DIALING ? "对方无应答" : "无人接听");
            }
        }, "anzuo-call-timeout");
        t.setDaemon(true);
        t.start();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ================================================================ 媒体
    private static void startMedia() {
        Ring.stop();                 // 接通的一瞬间必须停铃，否则会被自己的铃声录进去
        state = ACTIVE;
        startedAt = System.currentTimeMillis();
        detail = kind == VIDEO ? "视频通话中" : "语音通话中";
        running = true;
        // 语音走听筒（避免扬声器回声），视频走扬声器（否则等于看不见）
        try {
            android.media.AudioManager am =
                    (android.media.AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) am.setSpeakerphoneOn(kind == VIDEO);
        } catch (Exception e) {
        }
        // 帧序号是「发送方自增」的，上一通留下的最大值必须清零：
        // 否则第二通对方从 0 重新编号，这边每条都被判成「落后、重复」全丢 —— 整场黑屏。
        lastRcvSeq = -1;
        rcvFrames = rcvDroppedSeq = renderedFrames = encFrames = 0;
        fedNoOutput = droppedNoSurface = 0;
        synchronized (vdecLock) { vdecQ.clear(); vdecDropped = 0; }
        awaitKey = true;
        awaitKeyDropped = 0;
        loggedImgPlanes = false;
        loggedFallback = false;
        loggedFirstOut = false;
        csdBytes = null;
        // 先起发送队列再开采集：否则麦克风第一帧进来时队列还没跑，那一帧直接丢
        if (comm != null) comm.startCallQueues();
        startAudio();
        if (kind == VIDEO) startVideo();
        if (comm != null) comm.notifyCall();
    }

    private static void startAudio() {
        try {
            int minRec = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            int bufBytes = Math.max(minRec, FRAME_BYTES * 8);
            rec = new AudioRecord(MediaRecorder.AudioSource.MIC, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes);
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                lastError = "麦克风不可用（检查录音权限）";
                end(lastError);
                return;
            }
            rec.startRecording();
        } catch (Exception e) {
            lastError = "麦克风打不开：" + e.getMessage();
            end(lastError);
            return;
        }

        micThread = new Thread(new Runnable() {
            public void run() {
                byte[] buf = new byte[FRAME_BYTES];
                int fail = 0;
                while (running) {
                    if (comm == null) {
                        end("连接已断开");
                        break;
                    }
                    int n;
                    try {
                        n = rec.read(buf, 0, FRAME_BYTES);
                    } catch (Exception e) {
                        break;
                    }
                    if (n <= 0) continue;
                    byte[] out = new byte[n];
                    System.arraycopy(buf, 0, out, 0, n);
                    // μ-law 压缩：8 kHz / 16 bit 的 PCM 一帧 320 字节，压成 160 字节。
                    // 8 kHz 采样本来只有 4 kHz 频宽（电话带宽），16 bit 的精度是纯浪费；
                    // μ-law 是国际电话网用了四十年的标准，听感几乎无差别，码率直接减半。
                    // 入队而不是直接写 socket：发送阻塞不能拖住麦克风采集，否则声音会积压。
                    if (comm.queueCallAudio(G711.encode(out, n))) {
                        fail = 0;
                    } else if (++fail >= 100) {
                        // 连续 2 秒（100 帧 × 20 ms）既无直连也无桥，才判死
                        end("连接已断开");
                        break;
                    }
                }
            }
        }, "anzuo-mic");
        micThread.setDaemon(true);
        micThread.start();

        try {
            int minTrk = AudioTrack.getMinBufferSize(RATE,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            play = new AudioTrack(AudioManager.STREAM_VOICE_CALL, RATE,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minTrk, FRAME_BYTES * 16), AudioTrack.MODE_STREAM);
            play.play();
        } catch (Exception e) {
            play = null;
        }

        playThread = new Thread(new Runnable() {
            public void run() {
                while (running) {
                    byte[] b;
                    try {
                        b = queue.take();
                    } catch (Exception e) {
                        return;
                    }
                    if (play != null && b.length > 0) {
                        try {
                            play.write(b, 0, b.length);
                        } catch (Exception e) {
                        }
                    }
                }
            }
        }, "anzuo-spk");
        playThread.setDaemon(true);
        playThread.start();
    }

    /** 收到一帧音频（旧格式：base64 编码的裸 PCM）——只入队，绝不在这里播放，否则会把聊天帧一起堵住 */
    static void onAudio(String b64) {
        if (state != ACTIVE) return;
        playPcm(Base64.decode(b64));
    }

    /**
     * 收到一帧音频（文本通道的 μ-law：base64(μ-law)）。
     *
     * 为什么不复用 onAudio：`AUD` 这个命令名从 v0.1 起就是「裸 PCM」，
     * 老版本收到 μ-law 会当成 PCM 播出来——一片电流噪声。v0.71 换编码时
     * 没有区分命令名，是个真 bug：两台新机之间走文本通道（例如经桥）时，
     * 声音会变成噪音。现在文本通道用 `AULD` 单独表示 μ-law，
     * 老版本不认识它就当未知帧丢掉（不响，但也不吵），新版本正确解码。
     */
    static void onAudioUlaw(String b64) {
        if (state != ACTIVE) return;
        byte[] ulaw = Base64.decode(b64);
        if (ulaw.length == 0) return;
        playPcm(G711.decode(ulaw));
    }

    /** 收到一帧音频（新格式：二进制 μ-law，每字节一个采样） */
    static void onAudioBin(byte[] ulaw) {
        if (state != ACTIVE || ulaw == null || ulaw.length == 0) return;
        playPcm(G711.decode(ulaw));
    }

    private static void playPcm(byte[] pcm) {
        if (pcm == null || pcm.length == 0) return;
        if (!queue.offer(pcm)) {
            queue.poll();          // 满了就丢最旧的一帧：宁可丢 20 ms，也不要越积越延迟
            queue.offer(pcm);
        }
    }

    // ================================================================ 视频
    /**
     * 本地预览小窗：相机预览直接渲染到这个 Surface（不经编码），
     * 编码只走 setPreviewCallback 拿 NV21 喂 MediaCodec。两条路互不干扰，
     * 也彻底摆脱「预览方向/比例不对导致空白」这类问题——预览走系统渲染。
     */
    public static void attachPreview(SurfaceView sv) {
        if (sv == null) return;
        SurfaceHolder h = sv.getHolder();
        h.addCallback(new SurfaceHolder.Callback() {
            public void surfaceCreated(SurfaceHolder holder) {
                previewHolder = holder;
                // 只有「通话确实还在进行」才去动相机。end() 后 running 已置 false、
                // 相机已 release，此时 surface 重建（退回聊天页再进来）若还去重挂预览，
                // 会抛「Camera is being used after release」并反复开相机。
                if (state == ACTIVE && kind == VIDEO && running) {
                    // 相机可能已经被 camThread 打开过（那时 previewHolder 还是 null，
                    // setPreviewDisplay 被跳过，startPreview 到了一个空 surface）。
                    // 这里补一次：重新把预览挂到新 surface 并重启预览，否则本地小窗永远空白。
                    if (camera != null) {
                        try {
                            camera.stopPreview();
                            camera.setPreviewDisplay(holder);
                            camera.startPreview();
                        } catch (Exception e) {
                            android.util.Log.i("anzuo", "预览重挂失败: " + e.getMessage());
                        }
                    } else {
                        openCamera();
                    }
                }
            }

            public void surfaceChanged(SurfaceHolder holder, int f, int w, int hh) {
                previewHolder = holder;
            }

            public void surfaceDestroyed(SurfaceHolder holder) {
                previewHolder = null;
            }
        });
    }

    /** 远端画面：解码器输出到这个 Surface */
    public static void attachRemote(SurfaceView sv) {
        if (sv == null) return;
        final SurfaceHolder h = sv.getHolder();
        // 每次装配通话界面都会 attach 一个新的 SurfaceView。旧界面销毁时它的回调
        // 往往**晚于**新界面的 created 到达（异步），无条件把 decoderSurface 清空
        // 就等于把刚接上的新画面又抹掉 —— 屏幕上全黑，而「收到 N 帧」还在涨。
        // 用代次号只认最新那一次装配的回调。
        final int gen = ++remoteGen;
        h.addCallback(new SurfaceHolder.Callback() {
            public void surfaceCreated(SurfaceHolder holder) {
                if (gen != remoteGen) return;       // 旧界面迟到的回调，忽略
                bindRemoteSurface(holder);
            }

            public void surfaceChanged(SurfaceHolder holder, int f, int w, int hh) {
                if (gen != remoteGen) return;
                bindRemoteSurface(holder);
            }

            public void surfaceDestroyed(SurfaceHolder holder) {
                if (gen != remoteGen) return;       // 新界面已经接上了，别动它的 Surface
                decoderSurface = null;
                releaseDecoder("远端 Surface 销毁");
                vlog("远端 Surface 销毁");
            }
        });
    }

    private static int remoteGen;

    /**
     * 把一个可用的 Surface 接到解码器上。
     *
     * 只改 decoderSurface 是不够的：解码器在 configure() 时就把输出目标记死了。
     * 界面重建后即使字段指向新 Surface，解码器仍在往旧（已销毁）的画布上画，
     * 结果就是「解码器有输出、屏幕永远黑」。API 23+ 的 setOutputSurface 能直接换。
     */
    private static void bindRemoteSurface(SurfaceHolder holder) {
        Surface s = holder.getSurface();
        if (s == null || !s.isValid()) return;
        Surface old = decoderSurface;
        decoderSurface = s;
        vlog("远端 Surface 就绪 尺寸=" + holder.getSurfaceFrame().width()
                + "x" + holder.getSurfaceFrame().height()
                + (old == s ? "（未变）" : "（换新）"));
        if (decoder != null && old != s) {
            try {
                decoder.setOutputSurface(s);
                vlog("解码器输出已改绑到新 Surface");
                fedNoOutput = 0;
            } catch (Exception e) {
                // 有的软解不支持中途换画布：放掉，等下一帧按新尺寸重建
                releaseDecoder("换 Surface 失败：" + e);
            }
        }
    }

    private static void releaseDecoder(String why) {
        if (decoder == null) return;
        try { decoder.stop(); } catch (Exception e) { }
        try { decoder.release(); } catch (Exception e) { }
        decoder = null;
        decW = decH = 0;
        renderSinceDecoder = 0;
        fedNoOutput = 0;
        awaitKey = true;
        vlog("解码器已释放：" + why);
    }

    private static void startVideo() {
        sendVideo = true;
        camThread = new Thread(new Runnable() {
            public void run() {
                while (running && sendVideo) {
                    if (previewHolder != null) {
                        openCamera();
                        if (camera != null) break;
                    }
                    try {
                        Thread.sleep(300);
                    } catch (Exception e) {
                        return;
                    }
                }
            }
        }, "anzuo-cam");
        camThread.setDaemon(true);
        camThread.start();
    }

    /** 找指定朝向的摄像头 id（找不到返回 -1） */
    private static int findCameraId(boolean front) {
        int n = Camera.getNumberOfCameras();
        Camera.CameraInfo info = new Camera.CameraInfo();
        for (int i = 0; i < n; i++) {
            try {
                Camera.getCameraInfo(i, info);
                if (front && info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) return i;
                if (!front && info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) return i;
            } catch (Exception e) {
            }
        }
        return front ? 0 : 0;   // 找不到就退回默认
    }

    /** 前后翻转：换一个摄像头重开。只有一台摄像头的设备忽略 */
    public static void switchCamera() {
        if (Camera.getNumberOfCameras() < 2) return;
        cameraFront = !cameraFront;
        cameraId = -1;
        // 关掉旧的，让下一次 openCamera 用新的 id 重开
        try {
            if (camera != null) {
                camera.setPreviewCallback(null);
                camera.stopPreview();
                camera.release();
            }
        } catch (Exception e) {
        }
        camera = null;
        if (state == ACTIVE && kind == VIDEO) openCamera();
    }

    private static void openCamera() {
        if (camera != null) return;
        if (cameraId < 0) cameraId = findCameraId(cameraFront);
        try {
            camera = Camera.open(cameraId);
            Camera.Parameters p = camera.getParameters();

            // 预览尺寸：必须选「横屏」（宽 > 高）。优先 640x360（省流量、够清晰），
            // 不支持就退到最接近 16:9 的横屏尺寸。编码尺寸会随帧头传给解码端动态适配。
            java.util.List<Camera.Size> sizes = p.getSupportedPreviewSizes();
            if (sizes != null && !sizes.isEmpty()) {
                // 选择规则（确定性，不再打分）：
                //   1. 有 640x360 就用它；
                //   2. 否则在「宽 >= 640」的横屏尺寸里挑宽度最接近 640 的（同宽优先 16:9）；
                //   3. 实在没有 >= 640 的，退到其中最大的一个。
                // 为什么不再用「打分」：旧打分把比例误差权重放到 10 倍，1280x720 稳赢；
                // 反过来把面积惩罚调轻，320x240 又会因为「面积小于目标只罚一点」而胜出——
                // 实测真机就掉进了 320x240。这种「既要又要」的连续打分很容易两头翻车，
                // 直接写清楚优先级更可靠。
                Camera.Size pick = null;
                Camera.Size fallback = null;
                for (Camera.Size s : sizes) {
                    if (s.width <= s.height) continue;   // 竖屏尺寸直接跳过
                    if (s.width == 640 && s.height == 360) { pick = s; break; }
                    if (s.width < 640) {
                        if (fallback == null
                                || s.width * s.height > fallback.width * fallback.height) {
                            fallback = s;
                        }
                        continue;
                    }
                    if (pick == null || s.width < pick.width
                            || (s.width == pick.width && ratio169(s) < ratio169(pick))) {
                        pick = s;
                    }
                }
                Camera.Size chosen = pick != null ? pick : fallback;
                if (chosen != null) p.setPreviewSize(chosen.width, chosen.height);
                else android.util.Log.i("anzuo", "没有横屏预览尺寸，保持相机默认");
            }
            p.setPreviewFormat(ImageFormat.NV21);

            // 帧率：15fps（15000）足够流畅，再高只是徒增编码/传输负担
            try {
                java.util.List<int[]> fps = p.getSupportedPreviewFpsRange();
                if (fps != null && !fps.isEmpty()) {
                    int[] want = null;
                    for (int[] r : fps) {
                        if (r[0] <= 15000 && r[1] >= 15000) { want = r; break; }
                    }
                    if (want == null) want = fps.get(0);
                    p.setPreviewFpsRange(want[0], want[1]);
                }
            } catch (Exception ignore) {
            }

            camera.setParameters(p);
            // 缓存实际预览尺寸：绝不能在 onPreviewFrame 回调里调 cam.getParameters()——
            // 部分设备（尤其高通）在回调线程里 getParameters 会返回 null 或抛异常，
            // 被 feedEncoder 的 catch 吞掉后编码器永远收不到输入，双向都黑屏。
            final int pw = p.getPreviewSize().width;
            final int ph = p.getPreviewSize().height;
            // 按屏幕方向和摄像头朝向动态算旋转角，不再写死 90
            camera.setDisplayOrientation(calcDisplayOrientation(cameraId));
            // 本地预览走系统渲染（不编码），所以预览永远正常显示，不再有「空白」
            if (previewHolder != null) camera.setPreviewDisplay(previewHolder);
            camera.setPreviewCallback(new Camera.PreviewCallback() {
                public void onPreviewFrame(byte[] data, Camera cam) {
                    if (!running || !sendVideo || data == null) return;
                    feedEncoder(data, pw, ph);
                }
            });
            camera.startPreview();
            vlog("相机已开 id=" + cameraId + " 预览=" + pw + "x" + ph
                    + " 朝向=" + (cameraFront ? "前置" : "后置") + " 摄像头数=" + Camera.getNumberOfCameras());
        } catch (Exception e) {
            camera = null;
            lastError = "相机打不开：" + e.getMessage();
            vlog("相机打不开 id=" + cameraId + "：" + e);
        }
    }

    /** 按摄像头朝向 + 屏幕方向计算预览旋转角（前置需要镜像） */
    private static int calcDisplayOrientation(int camId) {
        try {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(camId, info);
            int degrees = 0;
            try {
                android.view.WindowManager wm =
                        (android.view.WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
                switch (wm.getDefaultDisplay().getRotation()) {
                    case Surface.ROTATION_90:  degrees = 90;  break;
                    case Surface.ROTATION_180: degrees = 180; break;
                    case Surface.ROTATION_270: degrees = 270; break;
                    default:                   degrees = 0;   break;
                }
            } catch (Exception e) {
            }
            if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
                return (360 - (info.orientation + degrees) % 360) % 360;
            }
            return (info.orientation - degrees + 360) % 360;
        } catch (Exception e) {
            return 90;
        }
    }

    // ================================================================ 诊断（v0.88）
    // 视频黑屏最难查的一点：解码路径上到处是 catch(Exception)，出错=静默丢帧。
    // 这里把「收到几帧 / 丢了几帧 / 解码器在不在 / 异常原文」记下来，正常时每 30 帧一行。
    private static int rcvFrames, rcvDroppedSeq, renderedFrames, encFrames;
    private static int fedNoOutput, droppedNoSurface;   // 喂进解码器/被丢掉的帧数（诊断 + 自愈）
    private static volatile boolean awaitKey;             // 新解码器必须先见到 IDR 才能出画
    private static int awaitKeyDropped;
    private static int renderSinceDecoder;              // 这个解码器实例出过多少帧（自愈判据）
    private static void vlog(String s) {
        android.util.Log.i("anzuo", "[视频] " + s);
    }

    // ================================================================ H.264 硬编（发送）
    /** 只用来「同宽度时优先 16:9」，不作为主要判据 */
    private static double ratio169(Camera.Size s) {
        return Math.abs((double) s.width / s.height - 16.0 / 9.0);
    }

    private static void initEncoder(int w, int h) {
        try {
            MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", w, h);
            // COLOR_FormatYUV420Flexible：表示「任意 YUV420 排列都行」，最兼容，
            // 避免 SemiPlanar 在部分编码器上不被支持导致 configure 直接失败。
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, videoBitrateFor(w, h));
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, VIDEO_FPS);
            // 关键帧间隔 1 秒（原 4 秒）。丢一帧之后，所有依赖它的 P 帧都解不出来，
            // 得等下一个 IDR 才能恢复——4 秒就是「画面卡死四五秒再跳一下」的来源。
            // 局域网带宽从来不是瓶颈，用 1 秒换「最坏只顿 1 秒」完全值得。
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            // 注意：这里**不能**设 KEY_PREPEND_HEADER_TO_SYNC_FRAMES。
            // 默认编码器只在第一帧带一次 SPS/PPS，对端中途重建解码器后就没有参数集了
            // （表现为「有画面没颜色」或整场空白），所以确实需要每个 IDR 都带。
            // 但模拟器的 OMX.google.h264.encoder 不支持这个开关，ACodec 直接让
            // configure() 失败（err -1010），编码器永远起不来、一帧也发不出——
            // v0.93 就是这么把模拟器的画面彻底弄没的。
            // 正确做法是自己补：见 drainEncoder 里从输出格式取 csd 再拼到 IDR 前面。
            // VBR 可变码率：复杂画面多给码率、静止画面省码率。这是「低带宽高画质」的关键，
            // 比 CBR 固定码率在同等带宽下画质明显更好。
            if (android.os.Build.VERSION.SDK_INT >= 21) {
                try {
                    fmt.setInteger(MediaFormat.KEY_BITRATE_MODE,
                            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
                } catch (Exception ignore) {
                }
            }
            encoder = MediaCodec.createEncoderByType("video/avc");
            encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();
            csdBytes = null;          // 上一个编码器的参数集不能带到新编码器
            loggedImgPlanes = false;
        } catch (Exception e) {
            encoder = null;
            lastError = "硬编打不开：" + e.getMessage();
            encoderInitFails++;
            // 只在头几次和每 300 次说一句：这个函数在失败时会被每帧重试
            if (encoderInitFails <= 3 || encoderInitFails % 300 == 0) {
                vlog("编码器打不开（第 " + encoderInitFails + " 次）" + w + "x" + h + "：" + e);
            }
        }
    }

    /** 把相机回调的 NV21 转成 NV12（转半平面），再喂给编码器 */
    private static void feedEncoder(byte[] nv21, int w, int h) {
        // 编码尺寸与预览尺寸解耦：预览是 720p / 1080p 时先降一半再编码。
        // 不是为了省流量，而是编码器码率有限——边长减半、像素减到 1/4，
        // 同样码率下每像素比特数翻 4 倍，画面立刻从「糊成一片」变清楚。
        // 顺带把 NV21→NV12 的转换量也降到 1/4，相机回调线程不再被拖住。
        int ew = w, eh = h;
        if (w > MAX_ENCODE_W) { ew = (w / 2) & ~1; eh = (h / 2) & ~1; }
        if (encoder == null || encW != ew || encH != eh) {
            boolean sizeChanged = (encW != ew || encH != eh);
            initEncoder(ew, eh);
            encW = ew;
            encH = eh;
            // 失败时这个分支每帧都会进（encoder 仍是 null），日志不能跟着刷屏
            if (encoder != null && sizeChanged) {
                vlog("编码尺寸 " + ew + "x" + eh + "（预览 " + w + "x" + h
                        + "，码率 " + videoBitrateFor(ew, eh) / 1000 + " kbps，"
                        + VIDEO_FPS + " fps）");
            }
        }
        if (encoder == null) return;
        try {
            // 编码器输入：给 10ms 超时（微秒）。0 超时太激进——编码器刚 start()
            // 还没 ready 时 dequeueInputBuffer(0) 会一直返回 -1，第一帧永远进不去，
            // 编码器永远不产出 → 双向黑屏。10ms 足够让编码器初始化，又不阻塞相机线程。
            int inIdx = encoder.dequeueInputBuffer(10_000);
            if (inIdx >= 0) {
                byte[] src = (ew != w) ? downscale2x(nv21, w, h) : nv21;
                int sz = -1;
                if (android.os.Build.VERSION.SDK_INT >= 21) {
                    try {
                        Image img = encoder.getInputImage(inIdx);
                        if (img != null && writeImage(img, src, ew, eh)) {
                            // 必须报「一帧 YUV420 的真实字节数」，不能报缓冲区 capacity：
                            // 部分编码器按 stride 对齐后 capacity 比帧大，多报的部分是垃圾数据。
                            sz = ew * eh * 3 / 2;
                        }
                    } catch (Exception ignore) {
                        sz = -1;
                    }
                }
                if (sz < 0) {
                    // 兜底：老路径（NV21→NV12 后整块塞进去）。只在 getInputImage 不可用时走
                    if (!loggedFallback) {
                        loggedFallback = true;
                        vlog("getInputImage 不可用，退回 NV21→NV12 整块写入（模拟器软编可能需要 I420，颜色可能错）");
                    }
                    ByteBuffer in = encoder.getInputBuffer(inIdx);
                    in.clear();
                    byte[] nv12 = nv21ToNv12(src, ew, eh);
                    in.put(nv12);
                    sz = nv12.length;
                }
                encoder.queueInputBuffer(inIdx, 0, sz, 0, 0);
            }
            // 无论入队成功与否都要 drain 输出：否则入队失败的那几帧会把已编码好
            // 的关键帧（SPS/PPS/I 帧）也憋在输出缓冲里发不出去，导致对端黑屏。
            drainEncoder();
        } catch (Exception e) {
            // 单帧编码失败不致命，但一声不响就永远查不出「对方看不到我」
            if (encFrames % 15 == 0) vlog("编码失败：" + e);
        }
    }

    /**
     * NV21 预览 → 一半尺寸的 NV12（直接给编码器）。
     *
     * 2×2 块取平均而不是抽点：抽点会让细线闪烁（摩尔纹），平均在 15fps
     * 下观感明显更好，代价只是一次加法。UV 在 2×2 降采样后正好是
     * 「源 2×2 个 UV 对取一个」，顺手把 NV21 的 VU 顺序换成 NV12 的 UV。
     */
    private static byte[] scaleCache;
    private static byte[] downscale2x(byte[] nv21, int sw, int sh) {
        int dw = sw / 2, dh = sh / 2;
        int dY = dw * dh;
        int need = dY * 3 / 2;
        if (scaleCache == null || scaleCache.length != need) scaleCache = new byte[need];
        for (int y = 0; y < dh; y++) {
            int si = (y * 2) * sw;
            int di = y * dw;
            for (int x = 0; x < dw; x++) {
                int a = nv21[si + x * 2] & 0xFF;
                int b = nv21[si + x * 2 + 1] & 0xFF;
                int c = nv21[si + sw + x * 2] & 0xFF;
                int d = nv21[si + sw + x * 2 + 1] & 0xFF;
                scaleCache[di + x] = (byte) ((a + b + c + d) >> 2);
            }
        }
        int sBase = sw * sh;
        int dBase = dY;
        for (int y = 0; y < dh / 2; y++) {
            int si = sBase + (y * 2) * sw;
            int di = dBase + y * dw;
            for (int x = 0; x < dw / 2; x++) {
                int k = si + x * 4;
                scaleCache[di + x * 2] = nv21[k];          // V（保持 NV21 的 VU 顺序）
                scaleCache[di + x * 2 + 1] = nv21[k + 1];  // U
            }
        }
        return scaleCache;
    }

    private static boolean loggedImgPlanes, loggedFallback, loggedFirstOut;

    /**
     * 把 NV21 写进编码器真实的输入平面。
     *
     * 以前是「猜」：假定颜色格式一定是 NV12，把整块字节按 NV12 塞进去。
     * 这在真机（硬编）上碰巧对，但模拟器的软编（OMX.google.h264.encoder）
     * 吃的是 I420（U 平面、V 平面分开），于是色度全错位——**画面有、但没颜色**。
     *
     * getInputImage 把 codec 实际的 planes/rowStride/pixelStride 摊开给我们，
     * 按它写就不可能猜错：pixelStride==2 是 NV12 那种交错，==1 是 I420 那种分离。
     */
    private static boolean writeImage(Image img, byte[] nv21, int w, int h) {
        Image.Plane[] ps = img.getPlanes();
        if (ps == null || ps.length < 3) return false;
        int size = w * h;
        Image.Plane py = ps[0];
        if (py.getPixelStride() != 1) return false;
        int yRow = py.getRowStride();
        ByteBuffer yb = py.getBuffer();
        yb.clear();
        if (yRow == w) {
            yb.put(nv21, 0, size);
        } else {
            for (int r = 0; r < h; r++) {
                yb.position(r * yRow);
                yb.put(nv21, r * w, w);
            }
        }
        Image.Plane pu = ps[1], pv = ps[2];
        int uPix = pu.getPixelStride();
        int cw = w / 2, ch = h / 2;
        if (uPix == 2) {
            // 半平面（NV12）：U/V 交错在同一块内存，只写 U 平面就覆盖两者
            ByteBuffer ub = pu.getBuffer();
            int uRow = pu.getRowStride();
            for (int r = 0; r < ch; r++) {
                int so = size + r * w;
                int dof = r * uRow;
                for (int c = 0; c < cw; c++) {
                    ub.put(dof + c * 2, nv21[so + c * 2 + 1]);       // U
                    ub.put(dof + c * 2 + 1, nv21[so + c * 2]);       // V
                }
            }
        } else {
            // 平面（I420）：U、V 各自独立
            ByteBuffer ub = pu.getBuffer(), vb = pv.getBuffer();
            int uRow = pu.getRowStride(), vRow = pv.getRowStride();
            int vPix = pv.getPixelStride();
            for (int r = 0; r < ch; r++) {
                int so = size + r * w;
                for (int c = 0; c < cw; c++) {
                    ub.put(r * uRow + c * uPix, nv21[so + c * 2 + 1]);   // U
                    vb.put(r * vRow + c * vPix, nv21[so + c * 2]);       // V
                }
            }
        }
        if (!loggedImgPlanes) {
            loggedImgPlanes = true;
            // 顺带量一下源画面本身是不是灰的：色度全在 128 附近 = 相机给的就是灰度，
            // 那「对方看到灰度」就不是编码或传输的问题，别再去改颜色格式。
            int cmin = 255, cmax = 0;
            int end = Math.min(size + 2000, nv21.length);
            for (int i = size; i < end; i += 7) {
                int v = nv21[i] & 0xFF;
                if (v < cmin) cmin = v;
                if (v > cmax) cmax = v;
            }
            vlog("编码输入按 Image 平面写：色度 pixelStride=" + uPix
                    + "（2=NV12 交错 / 1=I420 分离）Y行宽=" + yRow
                    + " 源色度范围=" + cmin + "~" + cmax + "（128 附近=灰度源）");
        }
        return true;
    }

    /** NV21（Y + VU 交错）→ NV12（Y + UV 交错）：只交换 UV 分量顺序。复用缓冲，避免每帧 1.4MB 的 GC 压力 */
    private static byte[] nv12Cache;   // 复用缓冲
    private static byte[] nv21ToNv12(byte[] nv21, int w, int h) {
        int size = w * h;
        if (nv12Cache == null || nv12Cache.length != nv21.length) nv12Cache = new byte[nv21.length];
        System.arraycopy(nv21, 0, nv12Cache, 0, size);        // Y 平面照搬
        for (int i = 0; i < size / 2; i += 2) {
            nv12Cache[size + i] = nv21[size + i + 1];          // U
            nv12Cache[size + i + 1] = nv21[size + i];          // V
        }
        return nv12Cache;
    }

    /** 编码器给出的 SPS/PPS（Annex-B），在输出格式变更时抓一次，之后自己贴到每个 IDR 前 */
    private static byte[] csdBytes;
    private static int encoderInitFails;

    private static void drainEncoder() {
        if (encoder == null) return;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            int outIdx = encoder.dequeueOutputBuffer(info, 0);
            // INFO_OUTPUT_FORMAT_CHANGED 是 -2，INFO_TRY_AGAIN_LATER 是 -1：
            // 先判 <0 再判 FORMAT_CHANGED，等于永远取不到 csd（抓不到参数集）。
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                grabCsd();
                continue;
            }
            if (outIdx < 0) break;
            ByteBuffer out = encoder.getOutputBuffer(outIdx);
            if (out != null && info.size > 0) {
                byte[] nal = new byte[info.size];
                out.position(info.offset);
                out.get(nal);
                // 关键帧补参数集：对端任何时刻重建解码器，都能从下一个 IDR 独立接上。
                // 不依赖 KEY_PREPEND_HEADER_TO_SYNC_FRAMES（部分编码器 configure 会失败）。
                boolean keyFrame = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 || isIdr(nal);
                if (!loggedFirstOut) {
                    loggedFirstOut = true;
                    vlog("首帧输出 " + nal.length + "B flags=" + info.flags
                            + " 关键帧=" + keyFrame + " 头16字节=" + hex16(nal)
                            + " csd=" + (csdBytes == null ? 0 : csdBytes.length) + "B");
                }
                if (csdBytes != null && keyFrame && !hasNalType(nal, 7)) {
                    byte[] merged = new byte[csdBytes.length + nal.length];
                    System.arraycopy(csdBytes, 0, merged, 0, csdBytes.length);
                    System.arraycopy(nal, 0, merged, csdBytes.length, nal.length);
                    nal = merged;
                }
                // 帧序号 + 实际尺寸 + NAL。尺寸随帧带过去，让解码端按真实尺寸
                // configure，避免「编码 720x1280、解码按 1280x720」这种尺寸错配
                // 导致软解码器解不出画面（模拟器看不到真机画面的根因）。
                long seq = encoderFrameIdx++;
                // 直连且对端支持二进制时发裸 NAL（不膨胀 33%）；否则退回 base64 文本帧。
                // 入队而不是直接写：视频帧 6.7 KB，写阻塞不能拖住编码线程。
                if (comm != null) comm.queueCallVideo(nal, seq, encW, encH);
                encFrames++;
                if (encFrames % 30 == 0) {
                    vlog("已编码 " + encFrames + " 帧（" + encW + "x" + encH + " 本帧 " + nal.length + "B）");
                }
            }
            encoder.releaseOutputBuffer(outIdx, false);
        }
    }

    private static void grabCsd() {
        try {
            MediaFormat of = encoder.getOutputFormat();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            for (String k : new String[]{"csd-0", "csd-1", "csd-2"}) {
                if (!of.containsKey(k)) continue;
                ByteBuffer bb0 = of.getByteBuffer(k);
                if (bb0 == null) continue;
                ByteBuffer bb = bb0.duplicate();
                byte[] t = new byte[bb.remaining()];
                bb.get(t);
                bo.write(t, 0, t.length);
            }
            byte[] all = bo.toByteArray();
            if (all.length > 0) {
                csdBytes = all;
                vlog("抓到参数集 " + all.length + "B（每个关键帧都会补上）");
            }
        } catch (Exception e) {
            vlog("取参数集失败：" + e);
        }
    }

    private static String hex16(byte[] b) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(16, b.length);
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(' ');
            sb.append(Character.forDigit((b[i] >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b[i] & 0xF, 16));
        }
        return sb.toString();
    }

    private static boolean isIdr(byte[] nal) {
        return hasNalType(nal, 5);
    }

    // ================================================================ H.264 硬解（接收）
    private static long lastRcvSeq = -1;         // 收到的最大帧序号，判断是否落后
    private static int decW = 0, decH = 0;       // 当前解码器的尺寸（随对端编码尺寸变）

    static void onVideo(String b64) {
        if (state != ACTIVE || kind != VIDEO) return;
        try {
            // 协议：VFR\t<seq>\t<w>x<h>\t<base64>
            //   （带帧序号 + 实际编码尺寸；兼容旧版无序号 / 无尺寸格式）
            String[] seg = b64.split("\t", -1);
            long seq = -1;
            int w = 0, h = 0;
            String payload;
            if (seg.length >= 3) {
                // 新格式：seq \t wxh \t base64
                try { seq = Long.parseLong(seg[0]); } catch (NumberFormatException e) { seq = -1; }
                int x = seg[1].indexOf('x');
                if (x > 0) {
                    try {
                        w = Integer.parseInt(seg[1].substring(0, x));
                        h = Integer.parseInt(seg[1].substring(x + 1));
                    } catch (NumberFormatException e) { w = 0; h = 0; }
                }
                payload = seg[2];
            } else if (seg.length == 2) {
                // 旧格式：seq \t base64
                try { seq = Long.parseLong(seg[0]); } catch (NumberFormatException e) { seq = -1; }
                payload = seg[1];
            } else {
                payload = b64;   // 更旧的纯 base64
            }
            byte[] nal = Base64.decode(payload);
            if (nal.length == 0) return;
            deliverVideo(seq, w, h, nal);
        } catch (Exception e) {
        }
    }

    /** 收到一帧视频（新格式：二进制裸 NAL，省掉 base64 的 33% 膨胀） */
    static void onVideoBin(long seq, int w, int h, byte[] nal) {
        if (state != ACTIVE || kind != VIDEO) return;
        if (nal == null || nal.length == 0) return;
        deliverVideo(seq, w, h, nal);
    }

    private static void deliverVideo(long seq, int w, int h, byte[] nal) {
        try {
            // 延迟控制：只靠帧序号（seq 是发送端自增的，跨设备有意义）。
            // 注意：绝不能用 pts 和本机 nanoTime 比「绝对延迟」——两台设备的
            // 时钟基准完全不同，相减出来的是无意义的巨大随机数，会把每帧都误丢
            // 导致黑屏。延迟真正靠「编码器/解码器输入非阻塞丢帧」来压。
            if (seq >= 0) {
                if (lastRcvSeq >= 0 && seq <= lastRcvSeq) {
                    rcvDroppedSeq++;
                    if (rcvDroppedSeq == 1 || rcvDroppedSeq % 60 == 0) {
                        vlog("帧序号落后，丢弃累计 " + rcvDroppedSeq + " 帧（seq=" + seq
                                + " lastRcvSeq=" + lastRcvSeq + "）");
                    }
                    return;  // 乱序/重复，丢
                }
                lastRcvSeq = seq;
            }
            rcvFrames++;
            if (rcvFrames % 30 == 0) {
                vlog("收到 " + rcvFrames + " 帧 / 渲染 " + renderedFrames + " / 丢序号 "
                        + rcvDroppedSeq + " 尺寸=" + w + "x" + h + " NAL=" + nal.length + "B");
            }
            enqueueFrame(nal, w, h);
        } catch (Exception e) {
        }
    }

    // ================================================================ 解码线程
    // 解码原来跑在**读线程**里（readLoop → handle → onVideoBin → feedDecoder）。
    // 软解一帧 720p 要几十毫秒，读线程一被占住，TCP 接收窗口就填满，对端
    // write 阻塞 → 对端视频队列（只有 4 帧）立刻满 → 继续丢帧 → 后面的 P 帧
    // 全都没有参考帧。表现出来就是「卡死」，而且连文字消息、语音都一起卡。
    // 现在读线程只负责「收 + 校验帧序号」，解码/渲染交给这条独占线程。
    private static final ArrayDeque<Object[]> vdecQ = new ArrayDeque<Object[]>();
    private static final Object vdecLock = new Object();
    private static Thread vdecThread;
    private static int vdecDropped;

    private static void startDecoderThread() {
        if (vdecThread != null && vdecThread.isAlive()) return;
        vdecThread = new Thread(new Runnable() {
            public void run() {
                while (true) {
                    Object[] f;
                    synchronized (vdecLock) {
                        while (vdecQ.isEmpty()) {
                            try {
                                vdecLock.wait(500);
                            } catch (InterruptedException e) {
                                return;
                            }
                            if (state != ACTIVE) return;   // 通话结束，线程退出
                        }
                        f = vdecQ.pollFirst();
                    }
                    if (f == null) continue;
                    try {
                        feedDecoder((byte[]) f[0], (Integer) f[1], (Integer) f[2]);
                    } catch (Exception e) {
                        vlog("解码线程异常：" + e);
                    }
                }
            }
        }, "anzuo-vdec");
        vdecThread.setDaemon(true);
        vdecThread.start();
    }

    private static void enqueueFrame(byte[] nal, int w, int h) {
        startDecoderThread();
        boolean key = isKeyFrame(nal);
        synchronized (vdecLock) {
            if (vdecQ.size() >= 3) {
                // 满了丢最旧的一帧，但**关键帧优先保留**：丢 IDR/SPS 等于直接黑屏
                boolean dropped = false;
                for (Iterator<Object[]> it = vdecQ.iterator(); it.hasNext();) {
                    Object[] o = it.next();
                    if (!(Boolean) o[3]) { it.remove(); dropped = true; break; }
                }
                if (!dropped) vdecQ.pollFirst();
                vdecDropped++;
                if (vdecDropped == 1 || vdecDropped % 60 == 0) {
                    vlog("解码排队积压，丢帧累计 " + vdecDropped + " 帧");
                }
            }
            vdecQ.addLast(new Object[]{nal, w, h, key});
            vdecLock.notifyAll();
        }
    }

    /** Annex-B 里找 NAL 类型：5=IDR 7=SPS 8=PPS 1=普通 P 帧 */
    private static boolean hasNalType(byte[] nal, int want) {
        int n = Math.min(nal.length - 4, 128);
        for (int i = 0; i <= n; i++) {
            if (nal[i] != 0 || nal[i + 1] != 0) continue;
            int off;
            if (nal[i + 2] == 1) off = i + 3;
            else if (nal[i + 2] == 0 && nal[i + 3] == 1) off = i + 4;
            else continue;
            if (off < nal.length && (nal[off] & 0x1F) == want) return true;
        }
        return false;
    }

    /** 含参数集或 IDR 的帧：这些丢了就解不出东西，排队时优先保留 */
    private static boolean isKeyFrame(byte[] nal) {
        return hasNalType(nal, 5) || hasNalType(nal, 7) || hasNalType(nal, 8);
    }

    private static void initDecoder(int w, int h) {
        if (decoderSurface == null) return;   // remote 的 Surface 还没就绪，等下一帧再试
        try {
            MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", w, h);
            decoder = MediaCodec.createDecoderByType("video/avc");
            decoder.configure(fmt, decoderSurface, null, 0);
            decoder.start();
            decW = w;
            decH = h;
            renderSinceDecoder = 0;
            fedNoOutput = 0;
            awaitKey = true;      // 新解码器必须从 IDR + 参数集开始
            awaitKeyDropped = 0;
            vlog("解码器已启动 " + w + "x" + h + " codec=" + (decoder.getName() == null ? "?" : decoder.getName()));
        } catch (Exception e) {
            decoder = null;
            lastError = "硬解打不开：" + e.getMessage();
            vlog("解码器打不开 " + w + "x" + h + "：" + e);
        }
    }

    private static void feedDecoder(byte[] nal, int w, int h) {
        // 尺寸变了（对端换了摄像头/分辨率）就重建解码器；没给尺寸就用默认 720p。
        int wantW = w > 0 ? w : VIDEO_W;
        int wantH = h > 0 ? h : VIDEO_H;
        if (decoder == null || (w > 0 && (decW != w || decH != h))) {
            if (decoder != null) {
                try { decoder.stop(); decoder.release(); } catch (Exception e) {}
                decoder = null;
            }
            initDecoder(wantW, wantH);
        }
        if (decoderSurface == null) {
            // 画布还没就绪：这一帧只能丢，但要说出来 —— 静默丢弃正是「黑屏查不出原因」的根源
            droppedNoSurface++;
            if (droppedNoSurface == 1 || droppedNoSurface % 60 == 0) {
                vlog("还没有远端 Surface，已丢弃 " + droppedNoSurface + " 帧");
            }
            return;
        }
        if (decoder == null) return;
        // 自愈：喂了这么久一帧都没解出来，说明这个解码器已经废了（绑错画布/丢了关键帧）。
        // 与其黑到底，不如重建一个从下一个关键帧接上。
        if (!awaitKey && fedNoOutput >= 60 && renderSinceDecoder == 0) {
            vlog("喂了 " + fedNoOutput + " 帧仍无输出，重建解码器");
            releaseDecoder("长时间无输出");
            fedNoOutput = 0;
            return;
        }
        // 等关键帧：新建/重建出来的解码器手上没有 SPS/PPS，喂 P 帧永远不出画。
        // 以前没有这道闸，自愈会变成「重建 → 喂 60 帧 P → 又重建」的无限循环：
        // 屏幕一直空白，日志里只有一句「喂了 60 帧仍无输出」，看不出真因。
        if (awaitKey) {
            if (!hasNalType(nal, 5)) {
                awaitKeyDropped++;
                if (awaitKeyDropped == 1) {
                    vlog("等关键帧中，首帧 " + nal.length + "B 头16字节=" + hex16(nal));
                }
                // 最多等 3 秒（45 帧）。等不到就照喂：漏判关键帧的代价是「黑一整场」，
                // 而硬喂的代价只是几帧解不出来——绝不能因为一个判据失灵就让人看不到画面。
                if (awaitKeyDropped < 45) return;
                vlog("等了 " + awaitKeyDropped + " 帧仍没认出关键帧，改为照常投喂");
                awaitKey = false;
                awaitKeyDropped = 0;
            } else {
                awaitKey = false;
                awaitKeyDropped = 0;
                vlog("收到关键帧，开始出画");
            }
        }
        try {
            int inIdx = decoder.dequeueInputBuffer(10_000);   // 10ms，同编码器，别用 0 超时
            if (inIdx < 0) return;   // 解码器输入满了，丢这一帧（延迟控制靠输入端丢帧）
            ByteBuffer in = decoder.getInputBuffer(inIdx);
            in.clear();
            in.put(nal);
            decoder.queueInputBuffer(inIdx, 0, nal.length, 0, 0);
            fedNoOutput++;
            // 每帧都渲染：延迟控制已由 onVideo 的 seq 预算在输入端完成，
            // 这里不做「只渲染最新」——那会丢掉 SPS/PPS 或未解码完的关键帧，导致黑屏。
            drainDecoder();
        } catch (Exception e) {
            // 以前这里是空 catch：输入缓冲装不下（关键帧 300KB 很常见）会被静默吞掉
            if (rcvFrames % 15 == 0) vlog("喂解码器失败（" + nal.length + "B）：" + e);
        }
    }

    private static void drainDecoder() {
        if (decoder == null) return;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            int outIdx = decoder.dequeueOutputBuffer(info, 0);
            if (outIdx < 0) break;
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
            decoder.releaseOutputBuffer(outIdx, true);   // 渲染到 decoderSurface
            renderedFrames++;
            renderSinceDecoder++;
            fedNoOutput = 0;                             // 有画出来了，自愈计时归零
        }
    }

    // ================================================================ 收尾
    private static void stopMedia() {
        running = false;
        sendVideo = false;
        if (comm != null) comm.stopCallQueues();
        try {
            if (rec != null) {
                rec.stop();
                rec.release();
            }
        } catch (Exception e) {
        }
        rec = null;
        try {
            if (play != null) {
                play.stop();
                play.release();
            }
        } catch (Exception e) {
        }
        play = null;
        try {
            if (camera != null) {
                camera.setPreviewCallback(null);
                camera.stopPreview();
                camera.release();
            }
        } catch (Exception e) {
        }
        camera = null;
        cameraId = -1;       // 下次通话重新按默认（前置）选，别残留上次翻转的状态
        try {
            if (encoder != null) {
                encoder.stop();
                encoder.release();
            }
        } catch (Exception e) {
        }
        encoder = null;
        encoderSurface = null;
        try {
            if (decoder != null) {
                decoder.stop();
                decoder.release();
            }
        } catch (Exception e) {
        }
        decoder = null;
        decoderSurface = null;
        queue.clear();
    }

    public static String mmss() {
        long d = (System.currentTimeMillis() - startedAt) / 1000;
        return String.format("%02d:%02d", d / 60, d % 60);
    }

    /** 把一段毫秒时长格式化成 mm:ss / h:mm:ss。实现见 {@link CallLog#mmss}，
     *  单独留这个方法是为了兼容既有调用点。 */
    public static String mmss2(long durMs) {
        return CallLog.mmss(durMs);
    }

    /**
     * 一条通话记录的正文：<b>类型 · 开始时刻 · 时长</b>。
     *
     * <p>真正拼字符串的是 {@link CallLog#body}——那边不依赖 Android，能在桌面
     * 单测里直接断言。这里只保留一个转发，让两端的调用点同名同参。
     *
     * @param began 开始时刻。**必须是这一通自己的开始时间**，不是"上一次通话"
     *              或"通话模块静态字段的当前值"：连续通话时拿错一次，记录就会
     *              写成好几通都从同一个时刻开始。
     */
    public static String recordBody(int callKind, long began, long durMs) {
        return CallLog.body(callKind == VIDEO, began, durMs, CallLog.OK);
    }

    /** 带结果的版本：没接通的也要留一行（`· 未接通` / `· 未接来电` / …）。 */
    public static String recordBody(int callKind, long began, long durMs, int outcome) {
        return CallLog.body(callKind == VIDEO, began, durMs, outcome);
    }

    /** 连接断了：把通话一起收掉，别让界面停在「通话中」而实际没人听 */
    public static void onPeerGone(String who) {
        if (busy() && who != null && who.equals(peer)) end("对方已断开");
    }
}
