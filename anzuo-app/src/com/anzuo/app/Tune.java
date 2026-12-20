package com.anzuo.app;

/**
 * 铃声的乐谱与波形合成。
 *
 * 没有打包任何音频文件：一段 mp3 至少几十 KB，还得管版权。
 * 「致爱丽丝」早就进入公有领域，用几个音名加一个正弦波就能合成，
 * 整个类不到 10 KB，而且改个音符就换一首曲子。
 *
 * 纯计算，不碰 Android —— 桌面上可以直接验频率、验采样数。
 * 播放那一侧在 {@link Ring}。
 */
public class Tune {

    /** 采一个八分音符的时长。116 bpm 左右，是这首曲子最常见的速度 */
    public static final double UNIT_MS = 155;

    /**
     * 致爱丽丝主题（A 小调，右手旋律）。
     *
     * 记法：音名[八度]:拍数。D#5 表示升 D 的第五八度；拍数省略即 1。
     * 只取大家一听就认得的那四句，太长反而像彩铃。
     */
    public static final String FUR_ELISE =
            "E5:1 D#5:1 E5:1 D#5:1 E5:1 B4:1 D5:1 C5:1 A4:2 "
                    + "C4:1 E4:1 A4:1 B4:2 "
                    + "E4:1 G#4:1 B4:1 C5:2 "
                    + "E4:1 E5:1 D#5:1 E5:1 D#5:1 E5:1 B4:1 D5:1 C5:1 A4:2";

    /** 音名 → 频率（十二平均律，A4 = 440 Hz）。认不出来返回 0 */
    public static double freq(String note) {
        if (note == null || note.length() < 2) return 0;
        int semi;
        char c = note.charAt(0);
        switch (c) {
            case 'C': semi = 0; break;
            case 'D': semi = 2; break;
            case 'E': semi = 4; break;
            case 'F': semi = 5; break;
            case 'G': semi = 7; break;
            case 'A': semi = 9; break;
            case 'B': semi = 11; break;
            default: return 0;
        }
        int i = 1;
        while (i < note.length() && (note.charAt(i) == '#' || note.charAt(i) == 'b')) {
            semi += note.charAt(i) == '#' ? 1 : -1;
            i++;
        }
        if (i >= note.length()) return 0;
        int octave;
        try {
            octave = Integer.parseInt(note.substring(i));
        } catch (Exception e) {
            return 0;
        }
        int midi = (octave + 1) * 12 + semi;
        return 440.0 * Math.pow(2, (midi - 69) / 12.0);
    }

    /**
     * 把乐谱合成为 16 bit 单声道 PCM。
     *
     * 音色很简单：基频 + 0.25 的二次谐波，再套一个「快起慢落」的包络。
     * 这不是钢琴，但听得出是这首曲子，而且没有一丁点外部依赖。
     */
    public static short[] pcm(int rate, double unitMs, double gain) {
        String[] toks = FUR_ELISE.split(" ");
        java.util.List<short[]> parts = new java.util.ArrayList<short[]>();
        int total = 0;
        for (String tok : toks) {
            if (tok == null || tok.isEmpty()) continue;
            String[] p = tok.split(":");
            double f = freq(p[0]);
            if (f <= 0) continue;
            int units = 1;
            if (p.length > 1) {
                try {
                    units = Math.max(1, Integer.parseInt(p[1].trim()));
                } catch (Exception e) {
                    units = 1;
                }
            }
            int n = (int) (rate * unitMs * units / 1000.0);
            if (n <= 0) continue;
            short[] seg = new short[n];
            int attack = Math.max(1, (int) (rate * 0.006));
            int release = Math.max(1, n / 3);
            for (int i = 0; i < n; i++) {
                double env;
                if (i < attack) env = (double) i / attack;
                else if (i > n - release) env = (double) (n - i) / release;
                else env = 1.0;
                double t = (double) i / rate;
                double v = Math.sin(2 * Math.PI * f * t) + 0.25 * Math.sin(4 * Math.PI * f * t);
                seg[i] = (short) (v / 1.25 * env * gain * 32000);
            }
            parts.add(seg);
            total += n;
        }
        short[] out = new short[Math.max(total, 1)];
        int o = 0;
        for (short[] s : parts) {
            System.arraycopy(s, 0, out, o, s.length);
            o += s.length;
        }
        return out;
    }

    /** 这首曲子有多少个音符——单测用 */
    public static int noteCount() {
        int n = 0;
        for (String tok : FUR_ELISE.split(" ")) {
            if (tok != null && !tok.isEmpty()) n++;
        }
        return n;
    }
}
