package com.anzuo.app;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;

/**
 * 来电 / 回铃提示音：《致爱丽丝》。
 *
 * 为什么自己合成：这个应用连一张图片都没打包，为了一段铃声塞一个 mp3
 * 不合算；而且铃声要能在「对方刚点完拨打」的那一刻就响，不能等资源解码。
 *
 * 两种模式听感上要能分辨：
 *   来电（incoming）—— 响、快、循环间隔短
 *   回铃（outgoing）—— 轻一些、慢一些，间隔长，就是「嘟——嘟——」的位置
 *
 * 用媒体音量通道：静音模式下通话铃声会跟着静音，用户会以为「点了没反应」，
 * 而这正是这一版要修的问题。
 */
public class Ring {

    public static final int RATE = 16000;

    private static volatile boolean on;
    private static Thread thread;
    private static AudioTrack track;

    /** incoming=true 是来电铃声，false 是拨号回铃音 */
    public static synchronized void start(boolean incoming) {
        if (on) return;                 // 已经在响，别叠两层
        on = true;
        final boolean in = incoming;
        thread = new Thread(new Runnable() {
            public void run() {
                loop(in);
            }
        }, "anzuo-ring");
        thread.setDaemon(true);
        thread.start();
    }

    public static synchronized void stop() {
        on = false;
        AudioTrack a = track;
        track = null;
        if (a != null) {
            try {
                a.pause();
                a.flush();
            } catch (Exception e) {
            }
            try {
                a.stop();
            } catch (Exception e) {
            }
            try {
                a.release();
            } catch (Exception e) {
            }
        }
        Thread t = thread;
        thread = null;
        if (t != null) t.interrupt();
    }

    public static boolean playing() {
        return on;
    }

    private static void loop(boolean incoming) {
        AudioTrack at = null;
        try {
            short[] pcm = Tune.pcm(RATE, incoming ? Tune.UNIT_MS : Tune.UNIT_MS * 1.25,
                    incoming ? 0.72 : 0.42);
            if (pcm.length < 2) return;
            int minBuf = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            int buf = Math.max(minBuf, pcm.length * 4);
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
            at = new AudioTrack(attrs, new AudioFormat.Builder()
                    .setSampleRate(RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(), buf, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE);
            synchronized (Ring.class) {
                if (!on) {
                    at.release();
                    return;
                }
                track = at;
            }
            at.play();
            while (on) {
                at.write(pcm, 0, pcm.length);
                if (!on) break;
                try {
                    Thread.sleep(incoming ? 1200 : 2000);   // 循环之间的空档
                } catch (InterruptedException ie) {
                    break;
                }
            }
        } catch (Throwable e) {
            // 播不出来就算了：通话本身不能因为铃声失败而受牵连
        } finally {
            if (at != null) {
                try {
                    at.stop();
                } catch (Exception e) {
                }
                try {
                    at.release();
                } catch (Exception e) {
                }
            }
        }
    }
}
