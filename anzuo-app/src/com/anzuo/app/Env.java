package com.anzuo.app;

/**
 * 「我是不是跑在模拟器/虚拟机里」。
 *
 * 为什么这个判断值得写：模拟器的网络是单向的。
 * 雷电、MuMu、BlueStacks 默认走 NAT，虚拟网卡是一个独立网段（常见 10.0.x.x），
 * 出站能通（它能连外面的手机），入站不通（外面的手机连不到它），
 * 而且虚拟网卡基本不承载 IPv6。
 *
 * 于是「谁扫谁」变得决定性：模拟器扫手机能成，手机扫模拟器必然失败。
 * 不把这件事说出来，用户只会看到「连不上」四个字，然后怀疑整个应用。
 *
 * 只做提示，绝不阻断——判断靠的是 Build 字符串，本来就可能误判。
 */
public class Env {

    /** 纯函数：桌面上可单测。传进来的都是小写或原样字符串都行 */
    public static boolean looksVirtual(String fingerprint, String model, String hardware,
                                       String product, String manufacturer) {
        StringBuilder sb = new StringBuilder();
        if (fingerprint != null) sb.append(fingerprint).append(' ');
        if (model != null) sb.append(model).append(' ');
        if (hardware != null) sb.append(hardware).append(' ');
        if (product != null) sb.append(product).append(' ');
        if (manufacturer != null) sb.append(manufacturer).append(' ');
        String s = sb.toString().toLowerCase();

        if (s.contains("goldfish") || s.contains("ranchu")) return true;   // AOSP / QEMU
        if (s.contains("vbox") || s.contains("virtualbox")) return true;
        if (s.contains("qemu") || s.contains("bochs")) return true;
        if (s.contains("ldplayer") || s.contains("leidian")) return true;  // 雷电
        if (s.contains("bluestacks") || s.contains("nox") || s.contains("memu")) return true;
        if (s.contains("genymotion") || s.contains("andy") || s.contains("mumu")) return true;
        if (s.contains("sdk_gphone") || s.contains("emulator")) return true;
        // 「sdk」+「x86」组合基本只有模拟器会给：真机不会两者同时出现
        if (s.contains("sdk") && s.contains("x86")) return true;
        return false;
    }

    public static boolean emulator() {
        try {
            return looksVirtual(android.os.Build.FINGERPRINT, android.os.Build.MODEL,
                    android.os.Build.HARDWARE, android.os.Build.PRODUCT,
                    android.os.Build.MANUFACTURER);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * QEMU 系 NAT 的经典网段（10.0.2.0/24）。
     *
     * 这个判断是给「Build 字符串没认出来」的模拟器兜底的：
     * 一个设备只有 10.0.2.x 而没有 IPv6，几乎不可能是真机在正常上网。
     * 只用 /24，不敢放大到 10.0.0.0/8——企业网大量使用 10.x，误判代价太高。
     */
    public static boolean qemuNat(String ip) {
        if (ip == null) return false;
        return ip.startsWith("10.0.2.");
    }

    /** 这台设备能否被别人连进来（只有它能当出码方） */
    public static boolean reachableAsHost(String myV4, String myV6, boolean emu) {
        if (emu) return false;                       // NAT 后面，入站基本不通
        if (myV6 != null && !myV6.isEmpty()) return true;
        return myV4 != null && !myV4.isEmpty() && !myV4.startsWith("127.");
    }
}
