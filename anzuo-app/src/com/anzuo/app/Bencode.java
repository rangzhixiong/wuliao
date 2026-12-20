package com.anzuo.app;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * bencode —— BitTorrent DHT 的序列化格式（RFC 不正式，但事实标准）。
 *
 * 只依赖 java.*，不碰 Android，方便桌面上单测。
 *
 * 四种类型：
 *   字符串  "5:hello"
 *   整数    "i42e"           （负数 i-3e，不允许前导零）
 *   列表    "l...e"
 *   字典    "d...e"          （键必须是按字节序排序的字符串）
 *
 * DHT 的 value 里混着「字符串」和「字节串」两种东西：节点 ID、infohash、
 * token 都是 20 字节的二进制，直接当字符串存（key 用 UTF-8，value 用 ISO-8859-1
 * 逐字节映射，保证任意字节都能 round-trip）。
 *
 * 为什么不用现成的 JSON/库：DHT 节点只认 bencode，而且这里要的就是
 * 「20 字节二进制 ID」能无损编码，JSON 做不到（得先转义）。
 */
public class Bencode {

    // 字节串用 ISO-8859-1 做 1:1 字节映射（0x00-0xFF 逐字节对应），
    // 这样二进制 ID 能无损 round-trip。
    private static final Charset BYTES = Charset.forName("ISO-8859-1");
    private static final Charset UTF8 = Charset.forName("UTF-8");

    /** 任意字节 → bencode 字符串（用于节点 ID、token、infohash 这类 20 字节二进制） */
    public static byte[] strBytes(byte[] raw) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] len = Integer.toString(raw.length).getBytes(UTF8);
        o.write(len, 0, len.length);
        o.write(':');
        o.write(raw, 0, raw.length);
        return o.toByteArray();
    }

    public static byte[] strBytes(String s) {
        return strBytes(s.getBytes(UTF8));
    }

    public static byte[] intBytes(long v) {
        return ("i" + v + "e").getBytes(UTF8);
    }

    /** 字典：键按字节序排序后再写（bencode 规范要求） */
    public static byte[] dictBytes(Map<String, Object> m) {
        List<String> keys = new ArrayList<String>(m.keySet());
        java.util.Collections.sort(keys, new java.util.Comparator<String>() {
            public int compare(String a, String b) {
                byte[] x = a.getBytes(UTF8);
                byte[] y = b.getBytes(UTF8);
                int n = Math.min(x.length, y.length);
                for (int i = 0; i < n; i++) {
                    int d = (x[i] & 0xff) - (y[i] & 0xff);
                    if (d != 0) return d;
                }
                return x.length - y.length;
            }
        });
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write('d');
        for (String k : keys) {
            byte[] kb = strBytes(k);
            o.write(kb, 0, kb.length);
            byte[] vb = enc(m.get(k));
            o.write(vb, 0, vb.length);
        }
        o.write('e');
        return o.toByteArray();
    }

    public static byte[] listBytes(List<Object> l) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write('l');
        for (Object x : l) {
            byte[] b = enc(x);
            o.write(b, 0, b.length);
        }
        o.write('e');
        return o.toByteArray();
    }

    /** 把任意 Java 对象编码成 bencode 字节 */
    public static byte[] enc(Object x) {
        if (x instanceof byte[]) return strBytes((byte[]) x);
        if (x instanceof String) return strBytes((String) x);
        if (x instanceof Long) return intBytes(((Long) x).longValue());
        if (x instanceof Integer) return intBytes(((Integer) x).longValue());
        if (x instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) x;
            return dictBytes(m);
        }
        if (x instanceof List) {
            @SuppressWarnings("unchecked")
            List<Object> l = (List<Object>) x;
            return listBytes(l);
        }
        throw new IllegalArgumentException("不支持的类型: " + x.getClass());
    }

    // ================================================================ 解码

    public static class D {
        /** 嵌套上限。协议里最深是 d{r:d{...}} 这种两三层；8 层封顶，再深就是来打人的 */
        static final int MAX_DEPTH = 8;
        /** 单个字节串上限。DHT 包本身是 UDP ≤64KB，256KB 是宽松到家的天花板 */
        static final int MAX_STR = 256 * 1024;

        final byte[] buf;
        int pos;
        int depth;

        D(byte[] b) {
            buf = b;
        }

        public Object decode() {
            if (pos >= buf.length) throw new RuntimeException("空输入");
            byte c = buf[pos];
            if (c == 'i') return decodeInt();
            if (c == 'l') return decodeList();
            if (c == 'd') return decodeDict();
            if (c >= '0' && c <= '9') return decodeString();
            throw new RuntimeException("坏字节 @" + pos + ": " + (char) c);
        }

        Object decodeInt() {
            pos++; // 跳过 i
            int end = indexOf('e');
            if (end - pos > 20) throw new RuntimeException("整数太长 @" + pos);
            long v = Long.parseLong(new String(buf, pos, end - pos, UTF8));
            pos = end + 1;
            return v;
        }

        Object decodeString() {
            int colon = indexOf(':');
            if (colon - pos > 9) throw new RuntimeException("长度前缀太长 @" + pos);
            int len = Integer.parseInt(new String(buf, pos, colon - pos, UTF8));
            pos = colon + 1;
            // 三道闸：不能是负数、不能超过单串上限、更不能超过剩下的输入。
            // 以前只做 arraycopy 的越界兜底，`new byte[len]` 会先按对端说的数字
            // 分配——说 2GB 就真分配 2GB，OOM 是 Error，外面 catch(Exception) 接不住。
            if (len < 0 || len > MAX_STR || len > buf.length - pos) {
                throw new RuntimeException("字节串长度非法 " + len + " @" + pos);
            }
            byte[] raw = new byte[len];
            System.arraycopy(buf, pos, raw, 0, len);
            pos += len;
            return raw;
        }

        Object decodeList() {
            if (++depth > MAX_DEPTH) throw new RuntimeException("嵌套过深（>" + MAX_DEPTH + "）");
            pos++; // 跳过 l
            List<Object> l = new ArrayList<Object>();
            while (pos < buf.length && buf[pos] != 'e') l.add(decode());
            if (pos >= buf.length) throw new RuntimeException("列表没闭合");
            pos++; // 跳过 e
            depth--;
            return l;
        }

        Object decodeDict() {
            if (++depth > MAX_DEPTH) throw new RuntimeException("嵌套过深（>" + MAX_DEPTH + "）");
            pos++; // 跳过 d
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            while (pos < buf.length && buf[pos] != 'e') {
                byte[] k = (byte[]) decodeString();
                Object v = decode();
                m.put(new String(k, UTF8), v);
            }
            if (pos >= buf.length) throw new RuntimeException("字典没闭合");
            pos++; // 跳过 e
            depth--;
            return m;
        }

        int indexOf(char c) {
            for (int i = pos; i < buf.length; i++) if (buf[i] == c) return i;
            throw new RuntimeException("找不到 " + c);
        }
    }

    public static Object decode(byte[] b) {
        return new D(b).decode();
    }

    public static Object decode(String s) {
        return decode(s.getBytes(UTF8));
    }

    // ================================================================ 取值辅助

    /** 字典里取一个字节串字段，转成 ISO-8859-1 字符串（逐字节映射，便于比对） */
    public static String bstr(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (!(v instanceof byte[])) return "";
        return new String((byte[]) v, BYTES);
    }

    /** 字典里取一个 UTF-8 文本字段 */
    public static String str(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (!(v instanceof byte[])) return "";
        return new String((byte[]) v, UTF8);
    }

    /** 字典里有没有这个键 */
    public static boolean has(Map<String, Object> m, String key) {
        return m != null && m.containsKey(key);
    }

    public static long num(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (v instanceof Long) return ((Long) v).longValue();
        if (v instanceof Integer) return ((Integer) v).longValue();
        return 0;
    }

    /** ISO-8859-1 字符串 → 原始字节（和 strBytes 配套） */
    public static byte[] raw(String s) {
        return s.getBytes(BYTES);
    }
}
