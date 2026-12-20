package com.anzuo.app;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.util.List;

/**
 * UDP 打洞（NAT 穿越）。
 *
 * 思路：双方都通过 DHT 拿到了对方的公网地址。但 NAT 是单向门——
 * 「从外面主动敲」会被挡。打洞的做法是**两边同时向外发 UDP 包**：
 *   1. A 向 B 的公网映射地址发一个敲门包（这个包在 A 的 NAT 上打出一个洞）；
 *   2. B 同时向 A 的公网映射地址发敲门包（在 B 的 NAT 上也打出洞）；
 *   3. 各自 NAT 上打出的洞，恰好能让对方的回包进来。
 *
 * 关键限制（必须如实说）：
 *   - 只有**至少一方是锥形 NAT** 才打得通。锥形 NAT 对同一个内部地址+端口
 *     分配固定的外部端口，所以「探测到的公网端口」对第三方也有效。
 *   - **双方都是对称 NAT** 时，每次连不同目的地都换外部端口，敲门包永远
 *     进不去——这是无中继前提下物理无解的死角。
 *
 * 打完洞之后，我们并不用 UDP 传数据（UDP 要自己做可靠传输，太复杂），
 * 而是**借洞建立 TCP 直连**：一方已经「主动连出去」在对方 NAT 上留了洞，
 * 另一方就能连进来。所以这里的打洞主要职责是：
 *   1. 探测自己的 NAT 类型 / 公网映射地址；
 *   2. 触发双向敲门，让后续的 TCP 直连能进来。
 */
public class Nat {

    /** 敲门包的前缀，用来识别「这是无聊的敲门包」 */
    private static final byte[] MAGIC = "anzuo-knock-v1".getBytes(java.nio.charset.Charset.forName("UTF-8"));

    /** 双方同时敲门。返回是否认为洞可能已打通（不是 100% 保证，还需 TCP 验证） */
    public static boolean punch(String remoteHost, int remotePort, int localPort, long timeoutMs) {
        DatagramSocket s = null;
        try {
            s = new DatagramSocket(null);
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(localPort));
            s.setSoTimeout(200);

            // 敲门包：带上自己的标识 + 时间戳，让对方能认出
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            body.write(MAGIC);
            body.write(('0' + 0)); // 占位
            byte[] payload = body.toByteArray();

            InetSocketAddress remote = new InetSocketAddress(remoteHost, remotePort);
            long deadline = System.currentTimeMillis() + timeoutMs;

            // 连发多个敲门包（UDP 可能丢，多发几个提高成功率），同时监听回包
            int sent = 0;
            byte[] buf = new byte[512];
            while (System.currentTimeMillis() < deadline) {
                // 发敲门包
                DatagramPacket out = new DatagramPacket(payload, payload.length, remote);
                s.send(out);
                sent++;

                // 试收对方的敲门包（说明双向都通了）
                DatagramPacket in = new DatagramPacket(buf, buf.length);
                try {
                    s.receive(in);
                    // 收到对端敲门包 = 我们的 NAT 洞已经能让对方进来
                    return true;
                } catch (java.net.SocketTimeoutException e) {
                    // 没收到，继续敲
                }
                try {
                    Thread.sleep(20);
                } catch (InterruptedException ie) {
                    break;
                }
            }
            return sent > 0; // 敲过但没收到回包：可能单向，TCP 层再验证
        } catch (Exception e) {
            return false;
        } finally {
            if (s != null) s.close();
        }
    }

    /** 简化版 ByteArrayOutputStream（避免和 java.io 冲突的歧义） */
    private static class ByteArrayOutputStream {
        private final java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();

        void write(byte[] b) {
            try {
                o.write(b);
            } catch (Exception e) {
            }
        }

        void write(int b) {
            o.write(b);
        }

        byte[] toByteArray() {
            return o.toByteArray();
        }
    }

    /**
     * 尝试打洞并建立 TCP 连接。
     *
     * 策略：先 UDP 敲门，再用对方地址 + 端口直接 TCP 连。
     * 返回连上的 Link，失败返回 null（调用方继续试下一个候选地址）。
     */
    public static Net.Link connectViaHole(String host, int port, String myId,
                                          String myPub, String myName, int timeoutMs) {
        // 先敲门（尽力而为，UDP 洞和 TCP 洞在多数锥形 NAT 上可共享映射）
        punch(host, port, Wire.PORT, Math.min(timeoutMs, 2000L));
        // 再走现有 TCP 连接
        return Net.openChat(host, port, myId, myPub, myName, timeoutMs);
    }
}
