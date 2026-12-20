package com.anzuo.app;

/**
 * 纯 Java 的 Base64 —— 不依赖 android.util，这样密码学与线格式可以在桌面上单测。
 *
 * URL 变体（- _ 代替 + /，去掉尾部 =）用于二维码字段：
 * 标准 Base64 的 `+` 在查询串里会被某些解析器还原成空格。
 */
public class Base64 {

    private static final char[] STD =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
    private static final char[] URL =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".toCharArray();
    private static final int[] IDX = new int[128];

    static {
        for (int i = 0; i < IDX.length; i++) IDX[i] = -1;
        for (int i = 0; i < STD.length; i++) IDX[STD[i]] = i;
        IDX['-'] = 62;
        IDX['_'] = 63;
    }

    public static String encode(byte[] b) {
        return enc(b, STD, true);
    }

    public static String encodeUrl(byte[] b) {
        return enc(b, URL, false);
    }

    private static String enc(byte[] b, char[] tbl, boolean pad) {
        if (b == null) return "";
        StringBuilder sb = new StringBuilder((b.length + 2) / 3 * 4);
        int i = 0;
        while (i + 3 <= b.length) {
            int n = ((b[i] & 0xFF) << 16) | ((b[i + 1] & 0xFF) << 8) | (b[i + 2] & 0xFF);
            sb.append(tbl[(n >> 18) & 63]).append(tbl[(n >> 12) & 63])
              .append(tbl[(n >> 6) & 63]).append(tbl[n & 63]);
            i += 3;
        }
        int rem = b.length - i;
        if (rem == 1) {
            int n = (b[i] & 0xFF) << 16;
            sb.append(tbl[(n >> 18) & 63]).append(tbl[(n >> 12) & 63]);
            if (pad) sb.append("==");
        } else if (rem == 2) {
            int n = ((b[i] & 0xFF) << 16) | ((b[i + 1] & 0xFF) << 8);
            sb.append(tbl[(n >> 18) & 63]).append(tbl[(n >> 12) & 63]).append(tbl[(n >> 6) & 63]);
            if (pad) sb.append('=');
        }
        return sb.toString();
    }

    public static byte[] decode(String s) {
        if (s == null) return new byte[0];
        int n = s.length();
        while (n > 0 && s.charAt(n - 1) == '=') n--;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(n * 3 / 4 + 3);
        int buf = 0, bits = 0;
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            int v = c < 128 ? IDX[c] : -1;
            if (v < 0) continue;
            buf = (buf << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((buf >> bits) & 0xFF);
            }
        }
        return out.toByteArray();
    }
}
