package com.anzuo.app;

/**
 * G.711 μ-law 语音压缩。
 *
 * 为什么需要它：通话原来发的是 8 kHz / 16 bit 裸 PCM，每 20 ms 320 字节，
 * 折算 128 kbps。但 8 kHz 采样意味着音频带宽只有 4 kHz——电话的频宽。
 * 在这个频宽下，16 bit 的精度完全是浪费：人声根本用不到 96 dB 的动态范围。
 *
 * μ-law 把 16 bit 压成 8 bit（对数量化：小信号细、大信号粗），
 * 听感上电话级语音几乎无损，码率直接减半：
 *
 *   裸 PCM   320 B / 20 ms  → 128 kbps
 *   μ-law    160 B / 20 ms  →  64 kbps
 *
 * 再叠加「二进制帧」不发 Base64，线上从 428 B/帧 降到 160 B/帧，是原来的 37%。
 *
 * 这是国际电话网用了四十年的标准（ITU-T G.711），不是自创的土办法。
 * 纯查表实现，没有依赖，桌面上可单测。
 */
public class G711 {

    /** 分段表：把 14 bit 的线性值映射到 3 bit 的指数（标准 G.711 μ-law 实现） */
    private static final int[] EXP_LUT = new int[256];

    /** 解码表：一个 μ-law 字节 → 一个 16 bit 采样 */
    private static final short[] DECODE = new short[256];

    static {
        // 标准分段：0..1 → 0，2..3 → 1，4..7 → 2 …… 128..255 → 7
        for (int i = 0; i < 256; i++) {
            int e;
            if (i < 2) e = 0;
            else if (i < 4) e = 1;
            else if (i < 8) e = 2;
            else if (i < 16) e = 3;
            else if (i < 32) e = 4;
            else if (i < 64) e = 5;
            else if (i < 128) e = 6;
            else e = 7;
            EXP_LUT[i] = e;
        }

        for (int i = 0; i < 256; i++) {
            int u = (~i) & 0xFF;            // μ-law 是取反存储的
            int sign = u & 0x80;
            int exponent = (u >> 4) & 0x07;
            int mantissa = u & 0x0F;
            int magnitude = ((mantissa << 3) + 0x84) << exponent;
            magnitude -= 0x84;
            DECODE[i] = (short) (sign != 0 ? -magnitude : magnitude);
        }
    }

    /** 单个采样：16 bit 有符号 → μ-law 字节 */
    public static byte encodeSample(int sample) {
        final int BIAS = 0x84;              // 132
        final int CLIP = 32635;
        int sign = (sample >> 8) & 0x80;
        if (sign != 0) sample = -sample;
        if (sample > CLIP) sample = CLIP;
        sample += BIAS;
        int exponent = EXP_LUT[(sample >> 7) & 0xFF];
        int mantissa = (sample >> (exponent + 3)) & 0x0F;
        return (byte) ~(sign | (exponent << 4) | mantissa);
    }

    /**
     * 整块编码：PCM16 小端 → μ-law。
     * @param pcm 至少 n 字节的 PCM16 数据
     * @param n   有效字节数（偶数）
     * @return 长度 n/2 的 μ-law 数组
     */
    public static byte[] encode(byte[] pcm, int n) {
        int count = n / 2;
        byte[] out = new byte[count];
        for (int i = 0; i < count; i++) {
            int lo = pcm[i * 2] & 0xFF;
            int hi = pcm[i * 2 + 1];        // 保留符号
            int s = (hi << 8) | lo;
            out[i] = encodeSample(s);
        }
        return out;
    }

    /** 整块解码：μ-law → PCM16 小端（长度 ×2） */
    public static byte[] decode(byte[] ulaw) {
        if (ulaw == null) return new byte[0];
        byte[] out = new byte[ulaw.length * 2];
        for (int i = 0; i < ulaw.length; i++) {
            short s = DECODE[ulaw[i] & 0xFF];
            out[i * 2] = (byte) (s & 0xFF);
            out[i * 2 + 1] = (byte) ((s >> 8) & 0xFF);
        }
        return out;
    }

    /** 单字节解码成 16 bit 采样（接收端逐样本喂给 AudioTrack 时用） */
    public static short decodeSample(byte b) {
        return DECODE[b & 0xFF];
    }
}
