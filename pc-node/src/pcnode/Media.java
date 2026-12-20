package pcnode;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.security.MessageDigest;
import java.util.Set;

/**
 * 媒体仓库：内容寻址，哈希就是文件名（与安卓端 com.anzuo.app.Media 逐字节同构）。
 *
 * 一条消息/帖子只带 32 位哈希，文件本身走 GETF/FIL 分块通道。
 * 收的一半先落在 &lt;hash&gt;.part，收齐且哈希核对通过才改名——否则删掉重来。
 *
 * 为什么两端要一模一样：哈希算法差一位，同一张图在两台设备上就是两个文件，
 * 于是「好友那边有、我这边永远要不到」，九宫格会一直停在占位格。
 */
public class Media {

    /** 一块 64 KB：base64 之后约 87 KB，一行装得下，也不至于把写队列撑爆 */
    public static final int CHUNK = 64 * 1024;

    private final File dir;

    public Media(File root) {
        dir = new File(root, "media");
        if (!dir.exists()) dir.mkdirs();
    }

    public File dir() {
        return dir;
    }

    private File sub(String hash) {
        File d = new File(dir, hash.substring(0, 2));
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /**
     * 哈希必须是 32 位小写 hex——这是媒体文件名的唯一合法形状。
     *
     * 这道闸同时挡掉路径穿越：GETF/FIL 帧里的 hash 是对端给的，不校验的话
     * 「../../etc/passwd」会被当成相对路径解析，把服务器任意文件当媒体读出来。
     * 长度、字符集一起验，别的一概不认（与 Chat.validHash 同一判据）。
     */
    public static boolean validHash(String h) {
        if (h == null || h.length() != 32) return false;
        for (int i = 0; i < 32; i++) {
            char c = h.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    public File file(String hash) {
        if (!validHash(hash)) return null;
        return new File(sub(hash), hash);
    }

    public File part(String hash) {
        if (!validHash(hash)) return null;
        return new File(sub(hash), hash + ".part");
    }

    public boolean has(String hash) {
        File f = file(hash);
        return f != null && f.exists() && f.length() > 0;
    }

    public long size(String hash) {
        File f = file(hash);
        return f != null && f.exists() ? f.length() : 0;
    }

    public long partSize(String hash) {
        File f = part(hash);
        return f != null && f.exists() ? f.length() : 0;
    }

    public static String hash(byte[] b) {
        try {
            return hex16(MessageDigest.getInstance("SHA-256").digest(b));
        } catch (Exception e) {
            return Integer.toHexString(b.length);
        }
    }

    /** 从文件拷入，边拷边算哈希（100 MB 不整块读进内存） */
    public String put(File src) {
        File tmp;
        try {
            tmp = File.createTempFile("up-", ".tmp", dir);
        } catch (Exception e) {
            return "";
        }
        InputStream in = null;
        OutputStream out = null;
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            return "";
        }
        try {
            in = new FileInputStream(src);
            out = new FileOutputStream(tmp, false);
            byte[] buf = new byte[CHUNK];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                md.update(buf, 0, n);
            }
            out.flush();
        } catch (Exception e) {
            tmp.delete();
            return "";
        } finally {
            close(in);
            close(out);
        }
        String h = hex16(md.digest());
        File dest = file(h);
        if (dest.exists()) {
            tmp.delete();
            return h;
        }
        if (!tmp.renameTo(dest)) {
            tmp.delete();
            return "";
        }
        return h;
    }

    public String putBytes(byte[] b) {
        String h = hash(b);
        File dest = file(h);
        if (dest.exists()) return h;
        OutputStream out = null;
        try {
            out = new FileOutputStream(dest, false);
            out.write(b);
            out.flush();
        } catch (Exception e) {
            return "";
        } finally {
            close(out);
        }
        return has(h) ? h : "";
    }

    public byte[] readRange(String hash, long off, int len) {
        File f = file(hash);
        if (f == null || !f.exists()) return null;
        RandomAccessFile r = null;
        try {
            r = new RandomAccessFile(f, "r");
            if (off >= r.length()) return new byte[0];
            int n = (int) Math.min(len, r.length() - off);
            byte[] b = new byte[n];
            r.seek(off);
            r.readFully(b);
            return b;
        } catch (Exception e) {
            return null;
        } finally {
            close(r);
        }
    }

    /** 收块：追加到 .part；off 必须等于当前长度（乱序直接丢弃，重发即可） */
    public boolean writeChunk(String hash, long off, byte[] data) {
        if (!validHash(hash) || data == null) return false;
        if (off < 0 || (off > 0 && off != partSize(hash))) return false;
        RandomAccessFile r = null;
        try {
            r = new RandomAccessFile(part(hash), "rw");
            r.seek(off);
            r.write(data);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            close(r);
        }
    }

    /** 收齐后校验并转正；哈希不符返回 false 并删除残缺文件 */
    public boolean finish(String hash) {
        File p = part(hash);
        if (p == null || !p.exists()) return has(hash);
        if (has(hash)) {
            p.delete();
            return true;
        }
        InputStream in = null;
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            return false;
        }
        try {
            in = new FileInputStream(p);
            byte[] buf = new byte[CHUNK];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        } catch (Exception e) {
            p.delete();
            return false;
        } finally {
            close(in);
        }
        if (!hex16(md.digest()).equals(hash)) {
            p.delete();
            return false;
        }
        return p.renameTo(file(hash));
    }

    /** 媒体库占用的字节数（「我的」页展示） */
    public long used() {
        long n = 0;
        File[] subs = dir.listFiles();
        if (subs == null) return 0;
        for (File s : subs) {
            File[] fs = s.listFiles();
            if (fs == null) continue;
            for (File f : fs) n += f.length();
        }
        return n;
    }

    /** 90 天过期：只删媒体，消息与文字永久（与手机端一致） */
    public long sweep(long keepMs, Set<String> keep) {
        File[] subs = dir.listFiles();
        if (subs == null) return 0;
        long now = System.currentTimeMillis();
        long freed = 0;
        for (File s : subs) {
            File[] fs = s.listFiles();
            if (fs == null) continue;
            for (File f : fs) {
                if (keep != null && keep.contains(baseName(f.getName()))) continue;
                if (now - f.lastModified() > keepMs) {
                    freed += f.length();
                    f.delete();
                }
            }
        }
        return freed;
    }

    private static String baseName(String n) {
        if (n == null) return "";
        if (n.endsWith(".part")) return n.substring(0, n.length() - 5);
        return n;
    }

    private static String hex16(byte[] d) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 16; i++) sb.append(String.format("%02x", d[i]));
        return sb.toString();
    }

    private static void close(java.io.Closeable c) {
        if (c == null) return;
        try { c.close(); } catch (Exception e) { }
    }
}
