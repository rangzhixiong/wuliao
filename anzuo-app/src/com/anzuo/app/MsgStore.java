package com.anzuo.app;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 消息与好友的本地存储。
 *
 * 只依赖 java.io —— 桌面上可以拿临时目录跑单测，不需要 Android。
 *
 * 布局（root 通常是 getFilesDir()/chat）：
 *   msg/<peerId>.jsonl   与这个好友的整段会话（收 + 发都在里面）
 *   media/<ab>/<hash>    媒体原件，内容寻址
 *   friends.txt          好友表（一行一人，TAB 分隔）
 *   acked.txt            已被对方确认的自己的消息 id
 *   moments.jsonl        朋友圈（自己的 + 好友的，都是已签名的帖子）
 *
 * 「消息只存在两端」在这里就是字面意思：这个目录是唯一的副本。
 */
public class MsgStore {

    private final File root;
    private final File msgDir;
    private final String myId;

    private final Map<String, List<Chat.Msg>> cache = new HashMap<String, List<Chat.Msg>>();
    private final Set<String> acked = new HashSet<String>();
    private final Map<String, Chat.Friend> friends = new LinkedHashMap<String, Chat.Friend>();
    private final List<Chat.Post> posts = new ArrayList<Chat.Post>();
    private long momentsReadTs;

    /**
     * 别名表：一个旧 ID → 现在的主 ID。
     *
     * 为什么需要：账号 ID 是「公钥的哈希」。同一个 seed 在不同版本的派生路径
     * （或者某次 KeyPair 生成失败走了备用分支）可能算出不同的 ID，于是同一个人
     * 在好友表里长出好几条——用户看到的就是「一个好友出现了三次」。
     * 公钥是不变的，所以按公钥认出「这俩是同一个人」，再把旧 ID 记成别名，
     * 消息与设置统一落到主 ID 下。
     */
    private final Map<String, String> alias = new HashMap<String, String>();
    private final File aliasFile;

    /** 去中心化地址簿（DHT）的引导节点，host:port 一行一个 */
    private final File bootstrapFile;
    private final List<String> bootstraps = new ArrayList<String>();

    /** 流量数字待落盘的标记；两次写盘至少隔 RX_SAVE_MS（见 addRx） */
    private boolean rxDirty;
    private long rxSavedAt;
    private static final long RX_SAVE_MS = 15_000L;

    /**
     * 通讯录上链的状态（D69）。
     *
     * dirTs  = 我最后一次成功发布到链上的快照时间（0 = 从没发过）
     * dirHash= 那条事件的 hash，用来判断「跟链上最新的那条是不是同一条」
     * dirDirty = 本地好友表改过、还没发布。dirty 期间不接受链上快照覆盖，
     *            否则刚在本地加的备注会被一台旧设备上的旧快照冲掉。
     */
    private long dirTs;
    private String dirHash = "";
    private boolean dirDirty;
    /** 上一次取回为什么没采纳（空串 = 采纳了）。界面要如实说明，不能一律说「已经是最新的」 */
    private String dirSkip = "";
    private final File dirFile;
    private static final long DIR_SAVE_MS = 20_000L;
    private long dirPublishedAt;

    private final Object lock = new Object();

    public MsgStore(File root, String myId) {
        this.root = root;
        this.myId = myId;
        this.msgDir = new File(root, "msg");
        this.aliasFile = new File(root, "alias.txt");
        this.dirFile = new File(root, "dir.txt");
        this.bootstrapFile = new File(root, "bootstrap.txt");
        if (!msgDir.exists()) msgDir.mkdirs();
        new File(root, "media").mkdirs();
        load();
    }

    public File root() {
        return root;
    }

    public File mediaDir() {
        return new File(root, "media");
    }

    /**
     * 诊断：把「消息文件」和「好友表」的实际状态拼成几行字。
     *
     * 用在聊天详情页空态时——用户报告「点进去没有历史消息」，最快的定位
     * 手段不是猜，而是把盘上到底有什么摊开给他看：
     *   · msg/ 目录下每个文件对应谁、有几条
     *   · 好友表里现在记着谁
     * 一看就知道是「消息在另一个 ID 名下」还是「根本没消息」。
     */
    public String dumpChats() {
        synchronized (lock) {
            StringBuilder sb = new StringBuilder();
            File[] kids = msgDir.listFiles();
            int files = 0;
            if (kids != null) {
                for (File f : kids) {
                    String n = f.getName();
                    if (!n.endsWith(".jsonl")) continue;
                    files++;
                    String peer = n.substring(0, n.length() - 6);
                    int cnt = 0;
                    for (String l : readLines(f)) if (Chat.dec(l) != null) cnt++;
                    String who = friends.containsKey(resolve(peer)) ? "有好友" : "无好友";
                    sb.append("msg/").append(n).append("  ").append(cnt).append(" 条，").append(who)
                            .append("\n");
                }
            }
            if (files == 0) sb.append("msg/ 目录里没有任何会话文件\n");
            sb.append("好友表 ").append(friends.size()).append(" 人：");
            for (Chat.Friend f : friends.values()) {
                sb.append("\n  · ").append(shortId(f.id)).append("（").append(f.name).append("）");
            }
            return sb.toString();
        }
    }

    private static String shortId(String id) {
        if (id == null || id.isEmpty()) return "?";
        return id.length() <= 8 ? id : id.substring(0, 8);
    }

    // ================================================================ 引导节点（DHT）

    /** 已知的引导节点（host:port），去重后的只读副本 */
    public List<String> bootstraps() {
        synchronized (lock) {
            return new ArrayList<String>(bootstraps);
        }
    }

    /** 合并进一批引导节点（去重、持久化），返回是否新增了 */
    public boolean mergeBootstraps(List<String> hosts) {
        if (hosts == null || hosts.isEmpty()) return false;
        boolean changed = false;
        synchronized (lock) {
            for (String h : hosts) {
                if (h == null || h.trim().isEmpty()) continue;
                String t = h.trim();
                if (!bootstraps.contains(t)) {
                    bootstraps.add(t);
                    changed = true;
                }
            }
            if (changed) rewrite(bootstrapFile, bootstraps);
        }
        return changed;
    }

    /** 把自己（有公网地址时）也记进引导节点列表 */
    public void addSelfBootstrap(String host, int port) {
        if (host == null || host.isEmpty() || host.startsWith("127.") || host.startsWith("::1")) return;
        List<String> one = new ArrayList<String>();
        one.add(host + ":" + port);
        mergeBootstraps(one);
    }

    // ================================================================ 载入
    private void load() {
        synchronized (lock) {
            for (String l : readLines(aliasFile)) {
                String[] f = l.split("\t", -1);
                if (f.length >= 2 && !f[0].trim().isEmpty() && !f[1].trim().isEmpty()) {
                    alias.put(f[0].trim(), f[1].trim());
                }
            }
            for (String l : readLines(new File(root, "acked.txt"))) {
                if (!l.trim().isEmpty()) acked.add(l.trim());
            }
            // 去中心化地址簿的引导节点：从扫码/历次连入里攒下来的「在公网的锚点」
            for (String l : readLines(bootstrapFile)) {
                if (!l.trim().isEmpty() && !bootstraps.contains(l.trim())) bootstraps.add(l.trim());
            }
            // 目录发布状态：ts \t hash \t 账号 ID。读不到就是「这台机器从没往链上写过通讯录」。
            // 第三列必须核对：同一个手机换账号之后，上一位的 dirTs 不能拿来用——
            // 否则新账号会以为「我已经发过了」，还会拒绝自己在链上的那份快照。
            for (String l : readLines(dirFile)) {
                String[] f = l.split("\t", -1);
                if (f.length >= 3 && !f[2].trim().isEmpty() && !f[2].trim().equals(myId)) break;
                if (f.length >= 1 && !f[0].trim().isEmpty()) {
                    try {
                        dirTs = Long.parseLong(f[0].trim());
                    } catch (Exception e) {
                        dirTs = 0;
                    }
                }
                if (f.length >= 2) dirHash = f[1].trim();
                break;      // 只认第一行
            }
            for (String l : readLines(new File(root, "friends.txt"))) {
                String[] f = l.split("\t", -1);
                if (f.length < 6) continue;
                Chat.Friend fr = new Chat.Friend();
                fr.id = Wire.unesc(f[0]).trim();
                fr.name = Wire.unesc(f[1]);
                fr.pub = Wire.unesc(f[2]);
                fr.addr = Wire.unesc(f[3]);
                try {
                    fr.lastSeen = Long.parseLong(f[4]);
                    fr.lastReadTs = Long.parseLong(f[5]);
                } catch (Exception e) {
                }
                // 第 7 列是备注，老版本没有这一列——读不到就是空，不用迁移
                if (f.length >= 7) fr.remark = Wire.unesc(f[6]);
                // 第 8 列是他发来的累计字节数；老文件没有，读到 0 就是 0
                if (f.length >= 8) {
                    try {
                        fr.rx = Long.parseLong(f[7].trim());
                    } catch (Exception e) {
                        fr.rx = 0;
                    }
                }
                // 第 9~11 列是头像的三件套（哈希 / 版本 / 字节数）。老文件读到空就是没有头像
                if (f.length >= 9) fr.avatar = Wire.unesc(f[8]);
                if (f.length >= 10) {
                    try {
                        fr.avatarTs = Long.parseLong(f[9].trim());
                    } catch (Exception e) {
                        fr.avatarTs = 0;
                    }
                }
                if (f.length >= 11) {
                    try {
                        fr.avatarSize = Long.parseLong(f[10].trim());
                    } catch (Exception e) {
                        fr.avatarSize = 0;
                    }
                }
                if (!Avatar.validHash(fr.avatar)) fr.avatar = "";
                // 第 12 列：全部候选地址（逗号分隔，含主地址）。老文件没有 → 只有 addr 一个。
                if (f.length >= 12) {
                    for (String a : Wire.unesc(f[11]).split(",", -1)) {
                        if (!a.trim().isEmpty()) fr.addrs.add(a.trim());
                    }
                }
                fr.syncAddrs();
                if (fr.id.isEmpty()) continue;
                String k = resolve(fr.id);
                if (k.equals(fr.id)) {
                    // 主 ID 与记录 ID 一致才放进表里；同公钥的旧记录不覆盖，
                    // 交给 collapse() 统一收敛
                    if (!friends.containsKey(k)) friends.put(k, fr);
                } else {
                    mergeMsgs(fr.id, k);
                }
            }
            for (String l : readLines(new File(root, "moments.jsonl"))) {
                Chat.Post p = Chat.decPost(l);
                if (p != null) posts.add(p);
            }
            repairIdentity();     // 先按公钥把被错并的记录拆回来，再收敛重复
            collapse();
            rehomeOrphans();
            Chat.sorted(new ArrayList<Chat.Msg>());   // 保持类加载顺序无关
        }
    }

    /**
     * 通讯录自愈：ID 必须是公钥的派生物（ID = SHA-256(公钥) 的前 20 字节）。
     *
     * 两者对不上只有一种可能：这条记录被「弱归并」合并错了。v0.76 的
     * {@link #collapse()} 第二轮只看地址、不看公钥，于是桥换了账号之后，
     * 新账号从同一个出口 203.0.113.10:47821 连过来，就被并进了老账号：
     * 通讯录里剩下老 ID，公钥和昵称却换成了新账号的。
     *
     * 修复方式不是「改名」，而是**把一条错并的记录拆成两条**：
     *   1. 按公钥重建一个新的正确记录（公钥是身份，ID 只是它的哈希）；
     *   2. 老 ID 留一条「公钥未知」的占位，原会话文件原地不动。
     * 这样两个身份都还在：老的聊天记录照样能打开，新账号也不会再顶着老名字。
     * 谁先连上来，谁就把自己那份记录补全（upsert 会填公钥）。
     * 正常记录永远不会命中这段逻辑。
     */
    private void repairIdentity() {
        Set<String> badOld = new HashSet<String>();
        List<Chat.Friend> bad = new ArrayList<Chat.Friend>();
        for (Chat.Friend f : friends.values()) {
            if (f.pub == null || f.pub.isEmpty()) continue;
            // 公钥必须是**能解析成真 EC 公钥**的那把，否则 idFromPub 算出来的只是
            // 「一串字节的哈希」，拿它当身份去拆记录会把好数据改坏
            // （坏公钥的典型来源：传输截断、老版本写残、手工改过）。
            if (!Crypto.realPub(f.pub)) continue;
            String trueId = Crypto.idFromPub(f.pub);
            if (trueId == null || trueId.isEmpty() || trueId.equals(f.id)) continue;
            badOld.add(f.id);
            bad.add(f);
        }
        if (bad.isEmpty()) return;

        // 先拆掉所有和坏记录有关的别名，否则改完会和旧边成环
        for (String k : new ArrayList<String>(alias.keySet())) {
            String v = alias.get(k);
            if (badOld.contains(k) || (v != null && badOld.contains(v))) alias.remove(k);
        }

        for (Chat.Friend f : bad) {
            String oldId = f.id;
            String trueId = Crypto.idFromPub(f.pub);
            friends.remove(oldId);

            // ① 公钥对应的真实记录
            Chat.Friend twin = friends.get(trueId);
            if (twin == null) {
                Chat.Friend nu = new Chat.Friend();
                nu.id = trueId;
                nu.pub = f.pub;
                nu.name = f.name;
                nu.remark = f.remark;
                nu.addr = f.addr;
                for (String a : f.addrs) if (a != null && !a.isEmpty()) nu.addrs.add(a);
                nu.syncAddrs();
                nu.lastSeen = f.lastSeen;
                friends.put(trueId, nu);
            } else {
                if (twin.pub == null || twin.pub.isEmpty()) twin.pub = f.pub;
                if (twin.name == null || twin.name.isEmpty()) twin.name = f.name;
                for (String a : f.addrs) if (a != null && !a.isEmpty() && !twin.addrs.contains(a)) twin.addrs.add(a);
                twin.syncAddrs();
            }

            // ② 老 ID 留个占位，公钥置空等它自己回来认领；会话文件不动，历史照旧能看
            Chat.Friend ph = new Chat.Friend();
            ph.id = oldId;
            ph.pub = "";
            ph.name = "用户" + short8(oldId).substring(0, 4);
            ph.addr = f.addr;
            for (String a : f.addrs) if (a != null && !a.isEmpty()) ph.addrs.add(a);
            ph.syncAddrs();
            ph.rx = f.rx;              // 花掉的流量记在这条老记录上
            ph.lastSeen = f.lastSeen;
            friends.put(oldId, ph);

            android.util.Log.i("anzuo", "通讯录自愈 拆开 " + short8(oldId) + "（公钥未知，保留历史）与 "
                    + short8(trueId) + "（公钥对应）");
        }

        // 指向「已不在好友表里」的别名只会把新消息吸进空会话，清掉
        List<String> dead = new ArrayList<String>();
        for (String k : new ArrayList<String>(alias.keySet())) {
            if (!friends.containsKey(resolve(alias.get(k)))) dead.add(k);
        }
        for (String k : dead) alias.remove(k);

        saveFriends();
        saveAlias();
    }

    private static String short8(String id) {
        if (id == null) return "-";
        return id.substring(0, Math.min(8, id.length()));
    }

    /** 弱归并判「同名」：忽略大小写与首尾空白（历史数据可能没有名字，空对空算同名）。 */
    private static boolean sameWeakName(String a, String b) {
        String x = a == null ? "" : a.trim();
        String y = b == null ? "" : b.trim();
        return x.equalsIgnoreCase(y);
    }

    /**
     * 把「孤儿会话」归位。
     *
     * 什么时候会产生孤儿：账号 ID 变过（签名密钥派生路径改过、或 KeyPair
     * 失败走了备用分支），消息文件还是旧 ID 命名的，而好友表已经换成新 ID、
     * 又没有建立别名——于是 msg/<旧ID>.jsonl 静静地躺在那里，打开会话却是空的。
     * 用户看到的就是「点进去没有历史消息」，可消息一行都没丢。
     *
     * 归位的依据是消息自己的 from/to：那是签名过的、可信的，比文件名可靠。
     * 对每一份消息文件，找出「另一端」是谁（from 或 to 里不是我自己的那个），
     * 若它和我已知的好友对不上，就把这份会话并进按消息内容能认出来的主 ID；
     * 认不出来就留着文件名不动（宁可留孤儿，也不把消息塞给一个错误的人）。
     */
    private void rehomeOrphans() {
        File[] kids = msgDir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            String name = f.getName();
            if (!name.endsWith(".jsonl")) continue;
            String peer = name.substring(0, name.length() - 6);
            if (peer.isEmpty()) continue;
            String root2 = resolve(peer);
            // 已经能对上好友、或者本身就是某个好友的主 ID，都不是孤儿
            if (friends.containsKey(root2)) continue;
            if (root2.equals(peer) && friends.containsKey(peer)) continue;

            // 从消息内容里找「真正的另一端」：优先对方发的（from），其次我发的（to）
            String other = null;
            for (String l : readLines(f)) {
                Chat.Msg m = Chat.dec(l);
                if (m == null) continue;
                String cand = myId.equals(m.from) ? m.to : m.from;
                if (cand == null || cand.isEmpty()) continue;
                // 两个候选里，只要能归到一个已知好友，就是它
                String r = resolve(cand);
                if (friends.containsKey(r)) {
                    other = r;
                    break;
                }
                // 还没有确定对象时先记住第一个候选（可能是旧 ID，再解析一次）
                if (other == null) other = cand;
            }
            if (other == null || other.isEmpty() || other.equals(peer)) continue;
            // 记录别名：以后再按旧 ID 找，都会落到这个主 ID
            String target = resolve(other);
            if (!target.equals(peer)) {
                setAlias(peer, target);
                mergeMsgs(peer, target);
            }
        }
    }

    /**
     * 收敛：公钥相同就是同一个人，只留一条。
     *
     * 老数据里「一个好友三条记录」多半就是这么来的：账号 ID 变过，
     * 但公钥没变。这里按 lastSeen 留最新的一条，其余记成别名，
     * 会话统一搬过去——下次打开通讯录就只剩一个人。
     */
    private void collapse() {
        StringBuilder sb = new StringBuilder();
        for (Chat.Friend x : friends.values()) {
            sb.append(x.id == null ? "?" : x.id.substring(0, Math.min(8, x.id.length())))
              .append("[nm=").append(x.name == null ? "-" : x.name)
              .append(",pub=").append(x.pub == null || x.pub.isEmpty() ? "-" : x.pub.substring(0, Math.min(44, x.pub.length())))
              .append(",addr=").append(x.addr == null ? "-" : x.addr)
              .append("] ");
        }
        android.util.Log.i("anzuo", "collapse 好友数=" + friends.size() + " " + sb);
        Map<String, Chat.Friend> byPub = new HashMap<String, Chat.Friend>();
        List<String> drop = new ArrayList<String>();
        for (Chat.Friend f : friends.values()) {
            if (f.pub == null || f.pub.isEmpty()) continue;
            Chat.Friend keep = byPub.get(f.pub);
            if (keep == null) {
                byPub.put(f.pub, f);
                continue;
            }
            // 谁的 lastSeen 新就留谁；一样新就留先出现的（排序稳定）
            Chat.Friend winner = f.lastSeen > keep.lastSeen ? f : keep;
            Chat.Friend loser = winner == f ? keep : f;
            byPub.put(f.pub, winner);
            drop.add(loser.id);
            // 备注与地址尽量别丢
            if (winner.remark == null || winner.remark.isEmpty()) winner.remark = loser.remark;
            if (winner.addr == null || winner.addr.isEmpty()) winner.addr = loser.addr;
            // 头像跟着版本走：两条记录里较新的那个头像才是他现在用的
            if (!loser.avatar.isEmpty() && loser.avatarTs > winner.avatarTs) {
                winner.avatar = loser.avatar;
                winner.avatarTs = loser.avatarTs;
                winner.avatarSize = loser.avatarSize;
            }
            // 地址候选也并进来：loser 手里可能握着 winner 没记过的地址（D72）
            for (String a : loser.addrs) {
                if (a != null && !a.isEmpty() && !winner.addrs.contains(a)) winner.addrs.add(a);
            }
            // 同一个人身上记的流量要加起来，不能因为换过 ID 就把花掉的流量一笔勾销
            winner.rx += loser.rx;
            setAlias(loser.id, winner.id);
        }

        // 第二轮：没有公钥的那些（扫了码但一次都没连上过），按「昵称 + 地址」认。
        //
        // 为什么还要认：公钥是连上之后才补的，而「加好友」现在不以当场连上为前提（D64）。
        // 于是同一个人扫了三次码、三次都没连上，就会留下三条 pub 为空的记录，
        // 界面上就是三个同名的对话框。它们没有任何硬证据可对齐，只能用弱证据。
        // 地址必须非空才认：只有名字相同就合并，等于把两个真同名的人揉成一个。
        // 地址 → 目前归到的那条记录。每条记录的「所有候选地址」（addr + addrs 全集）
        // 都注册进来：同一个人扫过两次码，两次码里的候选地址（v4 + v6）可能顺序不同、
        // 或者某次 v6 地址变了，但只要两批地址有任何一个交集，就该认成同一个人，
        // 别因为「主地址 addr 碰巧不同」就漏合、长出两个对话框。
        Map<String, Chat.Friend> byWeak = new HashMap<String, Chat.Friend>();

        // 第 2.0 轮：先把**有公钥**的记录登记成「吸收方」。
        //
        // 为什么要分出来：加好友不再以「当场连上」为前提（D64），于是同一个人很容易
        // 留下两条记录——连上过的那条有公钥，后来又扫了一次码没连上的那条 pub 是空的。
        // 空的那条若无处可去，通讯录里就多出一个同名对话框，而且它永远收不到消息
        // （消息全走有公钥那条）。所以空公钥的记录要能被并进这条真身份里。
        //
        // 但**有公钥的记录之间绝不靠地址合并**（v0.77 血的教训）：桥换账号后，新账号
        // 从同一个出口 203.0.113.10:47821 连过来，地址与老记录一模一样，按地址合并
        // 就会把新账号揉进老账号——通讯录剩下老 ID，公钥昵称却换成新账号的。
        // 公钥是身份，地址只是「他现在在哪」，同一个 NAT 后面可以站着一万人。
        for (Chat.Friend f : friends.values()) {
            if (f.pub == null || f.pub.isEmpty()) continue;
            for (String a : f.addrs) {
                if (a != null && !a.isEmpty() && !byWeak.containsKey(a)) byWeak.put(a, f);
            }
            if (f.addr != null && !f.addr.isEmpty() && !byWeak.containsKey(f.addr)) {
                byWeak.put(f.addr, f);
            }
        }

        for (Chat.Friend f : friends.values()) {
            // 有公钥的记录在上一轮登记完就退出：它们只当吸收方，不做被吸收方
            if (f.pub != null && !f.pub.isEmpty()) continue;
            // 这条记录自己带的全套地址（候选 + 主地址），去重
            java.util.List<String> myAddrs = new ArrayList<String>();
            for (String a : f.addrs) if (a != null && !a.isEmpty() && !myAddrs.contains(a)) myAddrs.add(a);
            if ((f.addr != null && !f.addr.isEmpty()) && !myAddrs.contains(f.addr)) myAddrs.add(0, f.addr);
            if (myAddrs.isEmpty()) continue;

            // 找到一个已经见过这些地址的「代表」
            Chat.Friend rep = null;
            for (String a : myAddrs) {
                Chat.Friend hit = byWeak.get(a);
                if (hit != null) { rep = hit; break; }
            }
            // 名字对不上就不是同一个人：地址只能当佐证，昵称也得站得住
            if (rep != null && !sameWeakName(rep.name, f.name)) rep = null;

            if (rep == null) {
                // 全新的一批地址：把这条记录的全部地址都指到它自己（已有的映射不抢）
                for (String a : myAddrs) if (!byWeak.containsKey(a)) byWeak.put(a, f);
                continue;
            }

            // 命中已有记录：合并，且把这条记录带来但代表还没有的地址也补进去
            // 选主记录：**有公钥的一方优先**。
            // 公钥是身份根（ID 由它算出），昵称只是跟着身份走的标签；
            // 而 pub 为空的那条是「扫码时只拿到 ref/name、还没握手」的占位记录，
            // 它的名字往往是 ID 片段（「用户ffee」）。按 lastSeen 选主会让占位名
            // 覆盖真名，表现是「刚加的好友名字突然变成一串代号」。
            // 只在两边公钥状态一致时，才用最后见到时间挑新的那条。
            boolean fHasPub = f.pub != null && !f.pub.isEmpty();
            boolean rHasPub = rep.pub != null && !rep.pub.isEmpty();
            // 注意：这里必须写成单一表达式，不能用 `winner/loser; if(...) 分支赋值` ——
            // javac 的确定赋值分析不认「两个变量在 if/else 里成对赋值」这种形式，
            // 会报「可能尚未初始化变量 loser」。曾经踩过一次，别再改回分支赋值。
            Chat.Friend winner = (fHasPub != rHasPub)
                    ? (fHasPub ? f : rep)
                    : (f.lastSeen > rep.lastSeen ? f : rep);
            Chat.Friend loser = (winner == f) ? rep : f;
            drop.add(loser.id);
            if (winner.remark == null || winner.remark.isEmpty()) winner.remark = loser.remark;
            // 昵称同理：主记录自己没名字时才借对方的。
            // 字段名是 name（不是 nm）——Friend 里所有字符串字段默认 ""，不会为 null，
            // 所以这里只需判 isEmpty，别写 null 判断去误导下一个人。
            if (winner.name == null || winner.name.isEmpty()) winner.name = loser.name;
            if (winner.addr == null || winner.addr.isEmpty()) winner.addr = loser.addr;
            // 头像跟着版本走：两条记录里较新的那个头像才是他现在用的
            if (!loser.avatar.isEmpty() && loser.avatarTs > winner.avatarTs) {
                winner.avatar = loser.avatar;
                winner.avatarTs = loser.avatarTs;
                winner.avatarSize = loser.avatarSize;
            }
            for (String a : loser.addrs) {
                if (a != null && !a.isEmpty() && !winner.addrs.contains(a)) winner.addrs.add(a);
            }
            for (String a : myAddrs) {
                if (a != null && !a.isEmpty() && !winner.addrs.contains(a)) winner.addrs.add(a);
            }
            // 有公钥的那条要是被判成「旧的」，公钥必须留下来——那是后面验签的根
            if (winner.pub == null || winner.pub.isEmpty()) winner.pub = loser.pub;
            winner.rx += loser.rx;
            setAlias(loser.id, winner.id);
            // 代表变了：把 winner 的全部地址都重新指向它，让后续记录接着对上
            java.util.List<String> wall = new ArrayList<String>();
            for (String a : winner.addrs) if (a != null && !a.isEmpty()) wall.add(a);
            if (winner.addr != null && !winner.addr.isEmpty() && !wall.contains(winner.addr)) wall.add(0, winner.addr);
            for (String a : wall) byWeak.put(a, winner);
        }

        if (drop.isEmpty()) return;
        for (String id : drop) friends.remove(id);
        saveFriends();
        saveAlias();
        android.util.Log.i("anzuo", "collapse 合并 " + drop.size() + " 条: "
                + (drop.isEmpty() ? "" : drop.get(0))
                + " → 剩余好友 " + friends.size());
    }

    /**
     * 现在就收敛一次。
     *
     * 只在「加了一个新好友」之后调：重复记录是那时候长出来的，
     * 而 collapse 要扫全表 + 写两个文件，挂在每条消息上不值。
     */
    public void collapseNow() {
        synchronized (lock) {
            collapse();
        }
    }

    /** 沿别名链走到主 ID。最多 8 跳，防手改文件造出的环 */
    String resolve(String id) {
        if (id == null) return "";
        String cur = id.trim();
        for (int i = 0; i < 8; i++) {
            String nx = alias.get(cur);
            if (nx == null || nx.equals(cur)) return cur;
            cur = nx;
        }
        return cur;
    }

    public String mainId(String id) {
        synchronized (lock) {
            return resolve(id);
        }
    }

    /** 找一个「公钥相同、ID 不同」的老熟人 */
    private String twinByPub(String pub, String exceptId) {
        if (pub == null || pub.isEmpty()) return null;
        for (Chat.Friend x : friends.values()) {
            if (x.pub != null && pub.equals(x.pub) && !x.id.equals(exceptId)) return x.id;
        }
        return null;
    }

    /**
     * 找一个「昵称相同、地址对得上」的老熟人，返回那条记录（找不到返回 null）。
     *
     * 什么时候用：对方换了设备/重装时没走恢复、而是建了新账号——公钥和 ID 都变了，
     * 按公钥（twinByPub）认不出来，但昵称还是那个名、地址（IP:port）也还是那台机器。
     * 这时硬把它当成「另一个人」去建新记录，界面上就冒出第二个同名对话框，
     * 消息还散到两份文件里。用「名字 + 地址」这条弱证据把它归到老熟人，
     * 是唯一能救「两个 Noby」的办法——和 collapse() 第二轮用的是同一套弱证据。
     *
     * 必须两个条件同时满足才认：只同名不认（会揉掉两个真同名的人），
     * 只同地址不认（同一 IP 可能是 NAT 后面不同的人）。
     */
    public Chat.Friend findTwinByNameAddr(String id, String name, String addr) {
        synchronized (lock) {
            if (name == null || name.isEmpty()) return null;
            for (Chat.Friend x : friends.values()) {
                if (x.id.equals(id)) continue;
                // 名字对得上：备注或昵称任一个等于新来的名字
                boolean sameName = name.equals(x.name) || name.equals(x.remark);
                if (!sameName) continue;
                // 地址对得上：任何一条候选地址与新来的地址一致（或新来地址为空时
                // 只靠名字认——但那太弱，宁可不认）
                if (addr == null || addr.isEmpty()) continue;
                if (addr.equals(x.addr) || x.addrs.contains(addr)) return x;
            }
            return null;
        }
    }

    /**
     * 把一个「后来才知道的 ID」记为老熟人的别名（onChat 归一用）。
     *
     * 场景：对方 v0.34 密钥派生修正后，真实 ID 变了（f8b0…），但好友表里
     * 还留着旧漂移 ID（a807…）。findTwinByNameAddr 靠「昵称+地址」认出了
     * 是同一人，但如果不把新 ID 记成别名，下次连上 mainId() 又会返回新 ID、
     * friend() 又是 null，归一白做、每 8 秒刷一次屏、列表还长出两个同名。
     * 所以这里要把「新 ID → 老熟人 ID」这条边落进 alias.txt。
     */
    public void aliasTo(String id, String to) {
        synchronized (lock) {
            setAlias(id, to);
        }
    }

    private void setAlias(String from, String to) {
        if (from == null || to == null) return;
        String root2 = resolve(to);
        if (from.equals(root2)) return;
        if (root2.equals(alias.get(from))) return;      // 已经指过去了
        alias.put(from, root2);
        appendLine(aliasFile, from + "\t" + root2);
        mergeMsgs(from, root2);
    }

    /** 把 from 的会话并进 to，按消息 id 去重；原始行原样搬运，签名不会坏 */
    private void mergeMsgs(String from, String to) {
        if (from == null || to == null || from.equals(to)) return;
        File a = fileFor(from);
        if (!a.exists()) return;
        Set<String> have = new HashSet<String>();
        for (String l : readLines(fileFor(to))) {
            Chat.Msg m = Chat.dec(l);
            if (m != null) have.add(m.id);
        }
        for (String l : readLines(a)) {
            Chat.Msg m = Chat.dec(l);
            if (m == null) continue;
            if (have.add(m.id)) appendLine(fileFor(to), l);
        }
        a.delete();
        cache.remove(from);
        cache.remove(to);
    }

    /** 把别名表整份重写（删好友之后要清掉指向它的别名） */
    private void saveAlias() {
        List<String> lines = new ArrayList<String>();
        for (Map.Entry<String, String> e : alias.entrySet()) {
            lines.add(e.getKey() + "\t" + e.getValue());
        }
        rewrite(aliasFile, lines);
    }

    private List<String> readLines(File f) {
        List<String> out = new ArrayList<String>();
        if (!f.exists()) return out;
        BufferedReader r = null;
        try {
            r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String l;
            while ((l = r.readLine()) != null) if (!l.isEmpty()) out.add(l);
        } catch (Exception e) {
        } finally {
            close(r);
        }
        return out;
    }

    private void appendLine(File f, String line) {
        Writer w = null;
        try {
            w = new OutputStreamWriter(new FileOutputStream(f, true), "UTF-8");
            w.write(line);
            w.write("\n");
            w.flush();
        } catch (Exception e) {
        } finally {
            close(w);
        }
    }

    private void rewrite(File f, List<String> lines) {
        File tmp = new File(f.getAbsolutePath() + ".tmp");
        Writer w = null;
        boolean ok = false;
        try {
            w = new OutputStreamWriter(new FileOutputStream(tmp, false), "UTF-8");
            for (String l : lines) {
                w.write(l);
                w.write("\n");
            }
            w.flush();
            ok = true;
        } catch (Exception e) {
            ok = false;
        } finally {
            close(w);
        }
        // 写完整了才允许转正。以前只看 tmp 存不存在——写到一半失败（磁盘满最常见）
        // 留下的残缺 tmp 会把原文件 f.delete() 顶掉，数据就这么没了。
        if (!ok) {
            tmp.delete();
            return;
        }
        if (tmp.exists()) {
            f.delete();
            tmp.renameTo(f);
        }
    }

    private static void close(java.io.Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (Exception e) {
        }
    }

    // ================================================================ 消息
    private File fileFor(String peer) {
        return new File(msgDir, peer + ".jsonl");
    }

    public List<Chat.Msg> list(String peer) {
        synchronized (lock) {
            peer = resolve(peer);
            List<Chat.Msg> got = cache.get(peer);
            // 返回快照而不是缓存本体：append() 会在锁内 cur.add() 改同一个 ArrayList，
            // 界面正在遍历它时抛 ConcurrentModificationException、崩主线程。
            // 浅拷贝够用——元素（Chat.Msg）仍是同一批对象，ack()/降级改字段照样可见，
            // 只是列表结构在离开锁的那一刻就定格了。
            if (got != null) return new ArrayList<Chat.Msg>(got);
            List<Chat.Msg> out = new ArrayList<Chat.Msg>();
            for (String l : readLines(fileFor(peer))) {
                Chat.Msg m = Chat.dec(l);
                if (m == null) continue;
                m.out = myId.equals(m.from);
                m.acked = acked.contains(m.id);
                // 进程重启意味着所有连接都断了：没收到 ACK 的一律算「已暂存」，
                // 不能因为上次写过 socket 就沿用「已发出」（D55）
                if (m.out) m.state = m.acked ? Chat.Msg.ST_DELIVERED : Chat.Msg.ST_STORED;
                out.add(m);
            }
            out = Chat.sorted(out);
            cache.put(peer, out);
            return new ArrayList<Chat.Msg>(out);
        }
    }

    /** 已存在则返回已有的那条（按 id 去重），否则追加 */
    public Chat.Msg append(String peer, Chat.Msg m) {
        synchronized (lock) {
            peer = resolve(peer);
            List<Chat.Msg> cur = list(peer);
            for (Chat.Msg x : cur) if (x.id.equals(m.id)) return x;
            // SYSTEM 的 out 由调用方决定，这里不能按 from 重算：
            // 通话记录是「我本机发生的事」，from 一定等于 myId，按 from 重算会把它
            // 错判成「我发出去的消息」，进而进 pending、被无限重发（v0.74 修）。
            if (m.kind != Chat.SYSTEM) m.out = myId.equals(m.from);
            m.acked = acked.contains(m.id);
            cur.add(m);
            List<Chat.Msg> sorted = Chat.sorted(cur);
            cache.put(peer, sorted);
            appendLine(fileFor(peer), Chat.enc(m));
            return m;
        }
    }

    public void ack(String id) {
        synchronized (lock) {
            if (!acked.add(id)) return;
            appendLine(new File(root, "acked.txt"), id);
            for (List<Chat.Msg> l : cache.values())
                for (Chat.Msg m : l)
                    if (m.id.equals(id)) {
                        m.acked = true;
                        m.state = Chat.Msg.ST_DELIVERED;   // 唯一的确证（D55）
                    }
        }
    }

    public boolean isAcked(String id) {
        synchronized (lock) {
            return acked.contains(id);
        }
    }

    /**
     * 我发的每条消息的状态指纹（`id:state;`）。
     *
     * 为什么放在这里而不是界面层：指纹必须和条数出自同一份一致视图。
     * {@link #list} 现在返回快照（v1.05），界面自己遍历也不会 CME 了；
     * 但把指纹留在这里，界面只需比两个字符串，判据集中在一处，
     * 将来状态机再加维度也不用改界面。
     */
    public String stateSigOf(String peer) {
        synchronized (lock) {
            List<Chat.Msg> l = list(peer);
            StringBuilder sb = new StringBuilder(l.size() * 8);
            for (Chat.Msg m : l) {
                if (m == null || !m.out) continue;
                sb.append(m.id).append(':').append(m.state).append(';');
            }
            return sb.toString();
        }
    }

    /** 我发的、对方还没确认的 —— 重连后要重发 */
    public List<Chat.Msg> pending(String peer) {
        List<Chat.Msg> out = new ArrayList<Chat.Msg>();
        for (Chat.Msg m : list(peer)) {
            if (!m.out || m.acked) continue;
            if (!Chat.transmittable(m)) continue;   // SYSTEM / 无签名：发出去也只会被拒
            out.add(m);
        }
        return out;
    }

    public long maxTsFrom(String peer) {
        synchronized (lock) {
            return Chat.maxTs(list(peer), peer);
        }
    }

    public int unread(String peer) {
        synchronized (lock) {
            peer = resolve(peer);
            Chat.Friend f = friends.get(peer);
            long since = f == null ? 0 : f.lastReadTs;
            int n = 0;
            for (Chat.Msg m : list(peer)) if (!m.out && m.ts > since) n++;
            return n;
        }
    }

    public void markRead(String peer) {
        synchronized (lock) {
            peer = resolve(peer);
            Chat.Friend f = friends.get(peer);
            if (f == null) return;
            f.lastReadTs = System.currentTimeMillis();
            saveFriends();
        }
    }

    public int totalUnread() {
        int n = 0;
        for (String id : friends.keySet()) n += unread(id);
        return n;
    }

    // ================================================================ 好友
    public Chat.Friend friend(String id) {
        synchronized (lock) {
            return friends.get(resolve(id));
        }
    }

    public List<Chat.Friend> friends() {
        synchronized (lock) {
            return new ArrayList<Chat.Friend>(friends.values());
        }
    }

    // ======================================================== 通讯录上链（D69）
    public long dirTs() {
        synchronized (lock) {
            return dirTs;
        }
    }

    public String dirHash() {
        synchronized (lock) {
            return dirHash == null ? "" : dirHash;
        }
    }

    /** 本地好友表改过、还没发布 */
    public boolean dirDirty() {
        synchronized (lock) {
            return dirDirty;
        }
    }

    /** 好友表有任何变化都要叫一声。不叫的话，改了的备注永远上不了链 */
    void markDirDirty() {
        synchronized (lock) {
            if (applyingDir) return;        // 从链上导入的过程不算「本地改过」
            dirDirty = true;
        }
    }

    /** 给单测与「从备份文件导入」这类外部入口用 */
    public void touchDir() {
        markDirDirty();
    }

    private boolean applyingDir;

    /**
     * 到点该不该发一次。没有变化不发；有变化但 20 秒内已经发过，就再等等。
     * 为什么去抖：加一个好友会连着触发 upsert + 保存 + 界面刷新，
     * 每次都往链上塞一份新的几 KB 密文，账本就再也瘦不下来了。
     */
    public boolean shouldPublish(long now) {
        return shouldPublish(now, false);
    }

    /**
     * force = 立刻发，不等那 20 秒。用在「刚改完备注就退到后台」这种
     * 一转身就再也回不来的时刻：不强制的话，用户以为存了，其实还在这台手机里。
     */
    public boolean shouldPublish(long now, boolean force) {
        synchronized (lock) {
            if (!dirDirty) return false;
            if (friends.isEmpty()) return false;        // 空表不发布，免得覆盖掉真表
            if (force) return true;
            return now - dirPublishedAt >= DIR_SAVE_MS;
        }
    }

    /** 记录「我刚刚用 ts 把当前这张表发上链了」，顺手清掉 dirty */
    public void markPublished(long ts, String hash) {
        synchronized (lock) {
            dirTs = ts;
            dirHash = hash == null ? "" : hash;
            dirDirty = false;
            dirPublishedAt = System.currentTimeMillis();
            saveDirMeta();
        }
    }

    /**
     * 把链上取回来的快照并进本地好友表。
     *
     * 返回真正新增/更新的条数；返回 0 有两种情况，都要说清楚：
     *  · 链上那份比本地旧（新设备刚恢复完，老设备又上线了）
     *  · 本地有未发布的改动（我刚改的备注不能被他三小时前的快照冲掉）
     *
     * 合并语义是「并」不是「替换」：本地多出来的人不会被删。原因很简单——
     * 没服务器，谁都说不准本地这个人是不是刚加的、还没来得及上链。
     */
    public int applySnapshot(DirBox.Snap s) {
        if (s == null || s.list == null || s.list.isEmpty()) {
            dirSkip = "链上还没有你的通讯录副本";
            return 0;
        }
        synchronized (lock) {
            // 注意这里是 <=，不是 <：ts 不大于本机就一律不采纳。
            // 同 ts 不同 hash 只可能是我自己在同一毫秒写了两份，让本机那份赢。
            if (s.ts <= dirTs) {
                dirSkip = (s.ts == dirTs && !dirHash.isEmpty() && dirHash.equals(s.hash))
                        ? "链上和本机是同一份，没有更新的"
                        : "链上那份比你本机的旧";
                return 0;
            }
            // 这一条必须单独说：链上明明有更新的，是本机自己的未发布改动把它挡住了。
            // 以前和「链上没有更新的」共用一句「已经是最新的」，用户会以为不必取回，
            // 而真相是「先把本机改动写上去，再取回」。
            if (dirDirty) {
                dirSkip = "本机有还没写进链上的改动，取回会被它挡住";
                return 0;
            }
            applyingDir = true;
            int n = 0;
            try {
                for (Chat.Friend x : s.list) {
                    if (x == null || x.id == null || x.id.isEmpty()) continue;
                    Chat.Friend before = friends.get(resolve(x.id));
                    boolean isNew = before == null;
                    Chat.Friend r = upsert(x);
                    if (isNew && r != null) n++;
                }
            } finally {
                applyingDir = false;
            }
            dirTs = s.ts;
            dirHash = s.hash == null ? "" : s.hash;
            dirDirty = false;
            dirSkip = "";
            saveDirMeta();
            return n;
        }
    }

    /** 上一次 applySnapshot 为什么没采纳（空串 = 采纳了）。给界面如实说明用，别再一律说「已经是最新的」。 */
    public String dirSkip() {
        synchronized (lock) {
            return dirSkip;
        }
    }

    private void saveDirMeta() {
        try {
            Writer w = new OutputStreamWriter(new FileOutputStream(dirFile), "UTF-8");
            w.write(dirTs + "\t" + (dirHash == null ? "" : dirHash) + "\t" + myId + "\n");
            w.close();
        } catch (Exception e) {
        }
    }

    public Chat.Friend upsert(Chat.Friend f) {
        synchronized (lock) {
            if (f == null || f.id == null) return null;
            f.id = resolve(f.id);
            if (f.id.isEmpty()) return null;
            // 同一个人换了 ID（账号 ID 由公钥算出，派生路径变过就会变）：
            // 按公钥认出来，记成别名，别再长出一条新的
            String twin = twinByPub(f.pub, f.id);
            if (twin != null) {
                setAlias(f.id, twin);
                f.id = resolve(twin);
            }
            Chat.Friend old = friends.get(f.id);
            if (old == null) {
                friends.put(f.id, f);
            } else {
                if (f.name != null && !f.name.isEmpty()) old.name = f.name;
                if (f.remark != null && !f.remark.isEmpty()) old.remark = f.remark;
                if (f.pub != null && !f.pub.isEmpty()) old.pub = f.pub;
                if (f.addr != null && !f.addr.isEmpty()) old.addr = f.addr;
                // 头像按版本号合并：谁新听谁的，别让「另建一份」把新头像写成旧的
                if (f.avatarTs > old.avatarTs || (f.avatarTs == old.avatarTs
                        && old.avatar.isEmpty() && f.avatar != null && !f.avatar.isEmpty())) {
                    old.avatar = f.avatar == null ? "" : f.avatar;
                    old.avatarTs = f.avatarTs;
                    old.avatarSize = f.avatarSize;
                }
                old.lastSeen = Math.max(old.lastSeen, f.lastSeen);
                // 传进来的是另一个对象、且带着流量数字（比如从磁盘另建了一份），
                // 就把它并进来；同一个对象（f == old）不能再加，否则自己加自己
                if (f != old && f.rx > 0) old.rx += f.rx;
                f = old;
            }
            markDirDirty();          // 通讯录变了：等 20 秒就该往链上写一份新的（D69）
            saveFriends();
            return f;
        }
    }

    /**
     * 改备注。空串 = 清掉备注，恢复显示对方自己的昵称。
     * 备注只写在本机的 friends.txt 里，永远不上链、也不发给对方（D65）。
     */
    /**
     * 把一组新地址并进某个好友的候选列表（D72）。
     *
     * 顺序不在这里定，这里只负责「不丢」：任何一条到达路径
     * （扫码、握手自报、地址通告、对方回我）带来的地址都记下，
     * 拨号时再按网段排优先级。addr 保持为「最近一次已知」，addrs 是全集。
     */
    public Chat.Friend mergeAddrs(String peer, java.util.List<String> newAddrs) {
        synchronized (lock) {
            Chat.Friend f = friends.get(resolve(peer));
            if (f == null) return null;
            boolean changed = false;
            if (newAddrs != null) {
                for (String a : newAddrs) {
                    if (a == null || a.isEmpty()) continue;
                    if (!f.addrs.contains(a)) {
                        f.addrs.add(a);
                        changed = true;
                    }
                }
            }
            if (f.addr != null && !f.addr.isEmpty() && !f.addrs.contains(f.addr)) {
                f.addrs.add(0, f.addr);
                changed = true;
            }
            if (changed) saveFriends();
            return f;
        }
    }

    public Chat.Friend setRemark(String peer, String remark) {
        synchronized (lock) {
            Chat.Friend f = friends.get(resolve(peer));
            if (f == null) return null;
            f.remark = Chat.cleanRemark(remark);
            markDirDirty();
            saveFriends();
            return f;
        }
    }

    /**
     * 记下对方的头像版本（D71）。
     *
     * 只有一条规则：**版本号更大才覆盖**。头像有两条到达路径——
     * 对方改完立刻推一次、每次连上再报一次——两条路都可能先到，
     * 比较 ts 才能保证「晚到的旧推送不会把新头像顶回去」。
     *
     * 不 markDirDirty：头像不属于通讯录（不上链），换设备时只能向好友要。
     */
    public Chat.Friend setAvatar(String peer, String hash, long ts, long size) {
        synchronized (lock) {
            Chat.Friend f = friends.get(resolve(peer));
            if (f == null) return null;
            // 同版本不覆盖：版本号就是这份头像的身份，同一个版本对应两张图只可能是
            // 坏数据或重复推送。保留先到的那张，界面不会来回闪。
            if (ts <= f.avatarTs) return f;
            f.avatar = Avatar.validHash(hash) ? (hash == null ? "" : hash) : f.avatar;
            f.avatarTs = ts;
            f.avatarSize = size < 0 ? 0 : size;
            saveFriends();
            return f;
        }
    }

    /**
     * 记一笔「他发给我的」字节数（D66）。
     *
     * 只在内存里加、攒着落盘：一条连接上每读到一帧都写一次 friends.txt，
     * 等于用一个 IO 换一个数字，比流量本身还贵。所以策略是
     * 「内存立刻对（界面马上能看到），磁盘最多 15 秒一次，断开时补一次」。
     *
     * 顺便说明为什么只有入站：出站那部分记在对方手机的同名表里，
     * 谁花你的流量，就看这一行。
     */
    public void addRx(String peer, long bytes) {
        if (bytes <= 0) return;
        synchronized (lock) {
            Chat.Friend f = friends.get(resolve(peer));
            if (f == null) return;              // 陌生连接（还没加好友）不记账
            f.rx += bytes;
            rxDirty = true;
            long now = System.currentTimeMillis();
            if (now - rxSavedAt >= RX_SAVE_MS) {
                saveFriends();
                rxSavedAt = now;
                rxDirty = false;
            }
        }
    }

    /** 把攒着的流量数字落盘（断开连接、退到后台、进程要死之前调） */
    public void flushRx() {
        synchronized (lock) {
            if (!rxDirty) return;
            saveFriends();
            rxSavedAt = System.currentTimeMillis();
            rxDirty = false;
        }
    }

    /** 清零：想知道「从今天起他花了多少」，清一次再看着走 */
    public Chat.Friend resetRx(String peer) {
        synchronized (lock) {
            Chat.Friend f = friends.get(resolve(peer));
            if (f == null) return null;
            f.rx = 0;
            rxSavedAt = System.currentTimeMillis();
            rxDirty = false;
            saveFriends();
            return f;
        }
    }

    /** 全部好友的入站流量合计 */
    public long totalRx() {
        synchronized (lock) {
            long n = 0;
            for (Chat.Friend f : friends.values()) n += f.rx;
            return n;
        }
    }

    /**
     * 删掉一个好友：关系、会话、别名一起清掉。
     *
     * 必须提供这个入口——万一好友表里还是留下了两条同一人的记录
     * （比如对方两台设备用了同一个号），用户得有能力自己收拾干净。
     */
    public boolean removeFriend(String id) {
        synchronized (lock) {
            String k = resolve(id);
            Chat.Friend f = friends.remove(k);
            if (f == null) return false;
            fileFor(k).delete();
            cache.remove(k);
            markDirDirty();
            // 别名可能是链式的（旧→中→新），所以要按「最终指向谁」来清，
            // 只删直接指向 k 的那一层会留下一条指向已删好友的链
            java.util.List<String> dead = new ArrayList<String>();
            for (String key : alias.keySet()) {
                if (resolve(key).equals(k)) dead.add(key);
            }
            for (String key : dead) alias.remove(key);
            if (!dead.isEmpty()) saveAlias();
            saveFriends();
            return true;
        }
    }

    /**
     * 把 from 这个好友整体并进 to：会话搬过去、from 记成别名、删掉 from 的记录。
     *
     * 给「两个同名好友」这种历史遗留提供的手动收拾入口——机器按公钥认不出来
     * （公钥变了），按名字+地址也只是弱证据，最终该不该并，得由人拍板。
     * 用户看到列表里两个「Noby」，选「合并」，把其中一个并进另一个。
     */
    public boolean mergeFriend(String fromId, String toId) {
        synchronized (lock) {
            if (fromId == null || toId == null) return false;
            String from = resolve(fromId);
            String to = resolve(toId);
            if (from.isEmpty() || to.isEmpty() || from.equals(to)) return false;
            Chat.Friend src = friends.get(from);
            Chat.Friend dst = friends.get(to);
            if (src == null || dst == null) return false;
            // 会话、备注、地址、流量、头像都并进 dst，src 记成别名后删掉
            if (dst.remark == null || dst.remark.isEmpty()) dst.remark = src.remark;
            if (dst.addr == null || dst.addr.isEmpty()) dst.addr = src.addr;
            if (!src.avatar.isEmpty() && src.avatarTs > dst.avatarTs) {
                dst.avatar = src.avatar;
                dst.avatarTs = src.avatarTs;
                dst.avatarSize = src.avatarSize;
            }
            for (String a : src.addrs) {
                if (a != null && !a.isEmpty() && !dst.addrs.contains(a)) dst.addrs.add(a);
            }
            dst.rx += src.rx;
            dst.lastSeen = Math.max(dst.lastSeen, src.lastSeen);
            // 有公钥的一方优先保留（验签的根），src 有而 dst 没有就补上
            if ((dst.pub == null || dst.pub.isEmpty()) && src.pub != null && !src.pub.isEmpty()) {
                dst.pub = src.pub;
            }
            setAlias(from, to);
            mergeMsgs(from, to);
            friends.remove(from);
            markDirDirty();
            saveFriends();
            saveAlias();
            return true;
        }
    }

    /** 名字相同（昵称或备注）的其它好友，供「合并」菜单列出候选 */
    public List<Chat.Friend> sameNameFriends(String id) {
        synchronized (lock) {
            String me = resolve(id);
            Chat.Friend self = friends.get(me);
            String name = self == null ? null : self.display();
            List<Chat.Friend> out = new ArrayList<Chat.Friend>();
            if (name == null || name.isEmpty()) return out;
            for (Chat.Friend f : friends.values()) {
                if (f.id.equals(me)) continue;
                if (name.equals(f.display()) || name.equals(f.name)) out.add(f);
            }
            return out;
        }
    }

    public void saveFriends() {
        synchronized (lock) {
            List<String> lines = new ArrayList<String>();
            for (Chat.Friend f : friends.values()) {
                f.syncAddrs();
                StringBuilder addrs = new StringBuilder();
                for (String a : f.addrs) {
                    if (a == null || a.isEmpty()) continue;
                    if (addrs.length() > 0) addrs.append(',');
                    addrs.append(a);
                }
                lines.add(Wire.esc(f.id) + "\t" + Wire.esc(f.name) + "\t" + Wire.esc(f.pub) + "\t"
                        + Wire.esc(f.addr) + "\t" + f.lastSeen + "\t" + f.lastReadTs
                        + "\t" + Wire.esc(f.remark)
                        + "\t" + f.rx                      // 第 8 列：他发来的累计字节（老版本忽略）
                        + "\t" + Wire.esc(f.avatar)        // 第 9 列：头像哈希（D71）
                        + "\t" + f.avatarTs                // 第 10 列：头像版本
                        + "\t" + f.avatarSize              // 第 11 列：头像字节数
                        + "\t" + Wire.esc(addrs.toString())); // 第 12 列：候选地址（D72）
            }
            rewrite(new File(root, "friends.txt"), lines);
        }
    }

    // ================================================================ 朋友圈
    public List<Chat.Post> posts() {
        synchronized (lock) {
            List<Chat.Post> out = new ArrayList<Chat.Post>(posts);
            java.util.Collections.sort(out, new java.util.Comparator<Chat.Post>() {
                public int compare(Chat.Post a, Chat.Post b) {
                    if (a.ts != b.ts) return a.ts < b.ts ? 1 : -1;   // 新的在前
                    return a.id.compareTo(b.id);
                }
            });
            return out;
        }
    }

    public boolean addPost(Chat.Post p) {
        synchronized (lock) {
            for (Chat.Post x : posts) if (x.id.equals(p.id)) return false;
            posts.add(p);
            appendLine(new File(root, "moments.jsonl"), Chat.enc(p));
            return true;
        }
    }

    public long maxPostTs() {
        long t = 0;
        synchronized (lock) {
            for (Chat.Post p : posts) t = Math.max(t, p.ts);
        }
        return t;
    }

    public void markMomentsRead() {
        momentsReadTs = System.currentTimeMillis();
    }

    public void clearAll() {
        synchronized (lock) {
            cache.clear();
            acked.clear();
            friends.clear();
            posts.clear();
            deleteTree(msgDir);
            deleteTree(mediaDir());
            new File(root, "acked.txt").delete();
            new File(root, "friends.txt").delete();
            new File(root, "moments.jsonl").delete();
            aliasFile.delete();
            alias.clear();
            msgDir.mkdirs();
        }
    }

    private void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) {
            if (k.isDirectory()) deleteTree(k);
            else k.delete();
        }
    }
}
