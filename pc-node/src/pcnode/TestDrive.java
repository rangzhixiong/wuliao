package pcnode;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * 自动化端到端测试驱动：PC 节点拨真机 → 发消息 → 等待对方回应 → 打印结果 → 退出。
 *
 * 用法：java -cp pc-node.jar pcnode.TestDrive <seed> <真机地址 host:port> [消息文本]
 */
public class TestDrive {

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法: TestDrive <seed> <host:port> [消息]");
            return;
        }
        String seedHex = args[0];
        String target = args[1];
        String msg = args.length > 2 ? args[2] : "你好，我是 PC 节点";

        byte[] seed = new byte[32];
        for (int i = 0; i < 32; i++) {
            seed[i] = (byte) Integer.parseInt(seedHex.substring(i * 2, i * 2 + 2), 16);
        }

        final Node node = new Node(seed, "PC测试节点", Wire.PORT);
        node.start();
        System.out.println(">>> 本机 ID = " + node.id());
        System.out.println(">>> 拨号 " + target);
        node.dial(target);

        // 等 2 秒让连接稳定 + ONLINE 通告发出
        Thread.sleep(2000);

        System.out.println(">>> 发消息: " + msg);
        node.say(msg);

        // 保持 10 秒，接收对方可能回的消息
        System.out.println(">>> 等待 10 秒接收消息...");
        long end = System.currentTimeMillis() + 10000;
        while (System.currentTimeMillis() < end) {
            Thread.sleep(500);
        }

        System.out.println(">>> 测试结束");
        System.exit(0);
    }
}
