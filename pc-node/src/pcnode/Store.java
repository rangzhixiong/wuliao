package pcnode;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * PC 节点的持久化存储：账本（链上事件）+ 好友表 + 会话 + 朋友圈 + 自己的资料。
 *
 * 文件（一个账号一个 dataDir）：
 *   ledger.txt    每行一个 Wire.enc(Ev)，append-only
 *   friends.txt   每行一个好友（列定义见下）
 *   messages.txt  每行「peerId \t Chat.enc(Msg)」，append-only
 *   moments.txt   每行一个 Chat.enc(Post)，append-only
 *   acked.txt     每行一个「已收到 ACK 的消息 id」
 *   me.txt        name \t avatarHash \t avatarTs \t avatarSize（本机昵称与头像）
 *
 * friends.txt 的列**只追加，不改顺序**（与手机端同一约定）：老版本写的 7 列文件
 * 仍能被读进来，新版本多出来的备注/头像/已读位置在后面。少一列就用默认值，
 * 多一列就忽略——绝不因为一行老数据把整个通讯录读丢。
 *
 *   0 id | 1 name | 2 pub | 3 addr | 4 addrs | 5 lastSeen | 6 rx
 *   7 remark | 8 avatar | 9 avatarTs | 10 avatarSize | 11 readTs
 */
public class Store {

    private final File dir;
    private final File ledgerFile;
    private final File friendsFile;
    private final File messagesFile;
    private final File momentsFile;
    private final File ackedFile;
    private final File meFile;
    private final File dirFile;
    private final File reqFile;

    /**
     * 好友请求（还没被同意的「想加你的人」/「我想加的人」）。
     *
     * 单独一张表，理由和手机端一样：同意之前对方还不算好友——他发来的消息
     * 我这边没有公钥，验不了签，收下就是自欺欺人。
     */
    public static class Req {
        public static final int IN = 1, OUT = 2;
        public static final int PENDING = 0, OK = 1, NO = 2;
        public String id = "";
        public String name = "";
        public String pub = "";
        public String addrs = "";
        public int dir = IN;
        public int state = PENDING;
        public long ts;
    }

    private final java.util.Map<String, Req> reqs = new java.util.LinkedHashMap<String, Req>();
    private final File bootstrapFile;
    /** 已知的去中心化地址簿引导节点（host:port），从扫码和历次连入攒下来 */
    private final List<String> bootstraps = new ArrayList<String>();

    private final List<Wire.Ev> ledger = new ArrayList<Wire.Ev>();
    private final Map<String, Chat.Friend> friends = new LinkedHashMap<String, Chat.Friend>();
    private final List<String[]> messages = new ArrayList<String[]>();  // [peerId, encMsg]
    private final List<Chat.Post> posts = new ArrayList<Chat.Post>();
    private final Set<String> acked = new HashSet<String>();

    /**
     * 「这条消息什么时候真正写进过 socket」「这个好友此刻还连着吗」。
     *
     * 这两件事只有 Node 知道（sentAt 在内存里，重启就没了；连接状态是活的）。
     * Store 只负责把盘上的记录和这两个事实合成一个**可显示的状态**，
     * 所以做成回调注入，而不是让 Store 反过来依赖 Node。
     */
    public interface SentProbe {
        /** 消息 id → 最后一次写进 socket 的时刻；从没发出去过返回 0 */
        long sentAt(String msgId);
        /** 该好友此刻是否连着 */
        boolean connected(String peerId);
    }

    public volatile SentProbe sentProbe;

    /** 本机资料（昵称与头像）——换设备后从 me.txt 读回，不参与任何验证 */
    private String myName = "";
    private String myAvatar = "";
    private long myAvatarTs;
    private long myAvatarSize;

    /**
     * 通讯录上链（D69）的三个状态量，落盘在 dir.txt 第一行：ts \t hash \t 账号 ID。
     *
     *   dirTs   = 我最后一次成功发布到链上的快照时间（0 = 从没发过）
     *   dirHash = 那条事件的 hash，用来判断「跟链上最新的那条是不是同一条」
     *   dirDirty = 本地好友表改过、还没发布。dirty 期间不接受链上快照覆盖，
     *              否则刚在本地加的备注会被一台旧设备上的旧快照冲掉。
     */
    private long dirTs;
    private String dirHash = "";
    private boolean dirDirty;
    /** 上一次 applySnapshot 为什么没采纳（空串 = 采纳了）。界面要如实说明，不能一律说「已经是最新的」 */
    private String dirSkip = "";
    private long dirPublishedAt;
    /** 正在从链上导入——这段时间的好友表变动不算「本地改过」 */
    private boolean applyingDir;

    public Store(File dataDir) {
        this.dir = dataDir;
        this.ledgerFile = new File(dataDir, "ledger.txt");
        this.friendsFile = new File(dataDir, "friends.txt");
        this.messagesFile = new File(dataDir, "messages.txt");
        this.momentsFile = new File(dataDir, "moments.txt");
        this.ackedFile = new File(dataDir, "acked.txt");
        this.meFile = new File(dataDir, "me.txt");
        this.dirFile = new File(dataDir, "dir.txt");
        this.bootstrapFile = new File(dataDir, "bootstrap.txt");
        this.reqFile = new File(dataDir, "requests.txt");
    }

    public File dir() { return dir; }

    public Store load() {
        dir.mkdirs();
        for (String l : readLines(ledgerFile)) {
            if (l.trim().isEmpty()) continue;
            Wire.Ev e = Wire.dec(l);
            if (e != null) ledger.add(e);
        }
        List<Wire.Ev> sorted = Wire.sorted(new ArrayList<Wire.Ev>(ledger));
        ledger.clear();
        ledger.addAll(sorted);

        for (String l : readLines(friendsFile)) {
            if (l.trim().isEmpty()) continue;
            String[] f = l.split("\t", -1);
            if (f.length < 4 || f[0].trim().isEmpty()) continue;
            Chat.Friend fr = new Chat.Friend();
            fr.id = f[0].trim();
            fr.name = f.length > 1 ? f[1] : "";
            fr.pub = f.length > 2 ? f[2] : "";
            fr.addr = f.length > 3 ? f[3] : "";
            if (f.length > 4 && !f[4].isEmpty()) {
                for (String a : f[4].split(",")) {
                    if (!a.trim().isEmpty() && !fr.addrs.contains(a.trim())) fr.addrs.add(a.trim());
                }
            }
            if (f.length > 5) fr.lastSeen = parseLong(f[5], 0);
            if (f.length > 6) fr.rx = parseLong(f[6], 0);
            if (f.length > 7) fr.remark = f[7];
            if (f.length > 8) fr.avatar = f[8];
            if (f.length > 9) fr.avatarTs = parseLong(f[9], 0);
            if (f.length > 10) fr.avatarSize = parseLong(f[10], 0);
            if (f.length > 11) fr.lastReadTs = parseLong(f[11], 0);
            friends.put(fr.id, fr);
        }

        for (String l : readLines(messagesFile)) {
            if (l.trim().isEmpty()) continue;
            int tab = l.indexOf('\t');
            if (tab <= 0) continue;
            messages.add(new String[]{l.substring(0, tab), l.substring(tab + 1)});
        }

        for (String l : readLines(momentsFile)) {
            if (l.trim().isEmpty()) continue;
            Chat.Post p = Chat.decPost(l);
            if (p != null && !containsPost(p.id)) posts.add(p);
        }

        for (String l : readLines(ackedFile)) {
            String id = l.trim();
            if (!id.isEmpty()) acked.add(id);
        }

        List<String> me = readLines(meFile);
        if (!me.isEmpty()) {
            String[] f = me.get(0).split("\t", -1);
            if (f.length > 0) myName = f[0];
            if (f.length > 1) myAvatar = f[1];
            if (f.length > 2) myAvatarTs = parseLong(f[2], 0);
            if (f.length > 3) myAvatarSize = parseLong(f[3], 0);
        }

        // bootstrap.txt：每行一个 host:port。扫描来的引导节点重启后还要在，
        // 否则每次启动都从零自举，跨网永远连不上。
        for (String l : readLines(bootstrapFile)) {
            String t = l.trim();
            if (!t.isEmpty() && !bootstraps.contains(t)) bootstraps.add(t);
        }

        // dir.txt：第三列是账号 ID。同一个目录换账号之后，上一位的 dirTs 不能拿来用——
        // 否则新账号会以为「我已经发过了」，还会拒绝自己在链上的那份快照。
        List<String> dm = readLines(dirFile);
        if (!dm.isEmpty()) {
            String[] f = dm.get(0).split("\t", -1);
            // ownerId 在 load 之后才注入，这时为空 → 先按「同一个账号」读；
            // 真正的账号切换走的是另一个子目录，不会共用这个文件。
            boolean sameAccount = f.length < 3 || f[2].trim().isEmpty()
                    || ownerId == null || ownerId.isEmpty()
                    || f[2].trim().equals(ownerId);
            if (sameAccount) {
                if (f.length > 0) dirTs = parseLong(f[0], 0);
                if (f.length > 1) dirHash = f[1].trim();
            }
        }

        // requests.txt：好友请求。列与手机端一致（id/dir/state/ts/nameB64/pub/addrs）
        for (String l : readLines(reqFile)) {
            if (l.trim().isEmpty()) continue;
            String[] f = l.split("\t", -1);
            if (f.length < 6 || f[0].trim().isEmpty()) continue;
            Req r = new Req();
            r.id = f[0].trim();
            r.dir = (int) parseLong(f[1], Req.IN);
            r.state = (int) parseLong(f[2], Req.PENDING);
            r.ts = parseLong(f[3], 0);
            try {
                r.name = new String(Base64.decode(f[4]), "UTF-8");
            } catch (Exception e) {
                r.name = "";
            }
            r.pub = f[5];
            if (f.length > 6) r.addrs = f[6];
            reqs.put(r.id, r);
        }
        return this;
    }

    // ================================================================ 好友请求

    public synchronized Req req(String id) {
        return id == null ? null : reqs.get(id);
    }

    public synchronized List<Req> reqs() {
        List<Req> out = new ArrayList<Req>(reqs.values());
        java.util.Collections.sort(out, new java.util.Comparator<Req>() {
            public int compare(Req a, Req b) {
                return Long.compare(b.ts, a.ts);
            }
        });
        return out;
    }

    /** 等我处理的（别人要加我） */
    public synchronized List<Req> reqsWaiting() {
        List<Req> out = new ArrayList<Req>();
        for (Req r : reqs()) if (r.dir == Req.IN && r.state == Req.PENDING) out.add(r);
        return out;
    }

    /** 我发出、还没被答复的 */
    public synchronized List<Req> reqsSent() {
        List<Req> out = new ArrayList<Req>();
        for (Req r : reqs()) if (r.dir == Req.OUT && r.state == Req.PENDING) out.add(r);
        return out;
    }

    public synchronized void putReq(Req r) {
        if (r == null || r.id == null || r.id.isEmpty()) return;
        reqs.put(r.id, r);
        saveReqs();
    }

    public synchronized void removeReq(String id) {
        if (id == null) return;
        if (reqs.remove(id) != null) saveReqs();
    }

    private synchronized void saveReqs() {
        try {
            Writer w = new OutputStreamWriter(new FileOutputStream(reqFile), StandardCharsets.UTF_8);
            for (Req r : reqs.values()) {
                StringBuilder sb = new StringBuilder();
                sb.append(r.id).append('\t').append(r.dir).append('\t').append(r.state)
                  .append('\t').append(r.ts).append('\t')
                  .append(Base64.encodeUrl((r.name == null ? "" : r.name).getBytes())).append('\t')
                  .append(r.pub == null ? "" : r.pub).append('\t')
                  .append(r.addrs == null ? "" : r.addrs);
                w.write(sb.toString());
                w.write("\n");
            }
            w.close();
        } catch (Exception e) {
            // 写不进去只影响重启后的记忆，不影响本次会话，别把加好友流程打断
        }
    }

    // ================================================================ 引导节点（DHT 自举）

    public synchronized List<String> bootstraps() {
        return new ArrayList<String>(bootstraps);
    }

    /** 合并进一批引导节点（去重、落盘），返回新增条数 */
    public synchronized int mergeBootstraps(List<String> hosts) {
        if (hosts == null || hosts.isEmpty()) return 0;
        int added = 0;
        for (String h : hosts) {
            if (h == null || h.trim().isEmpty()) continue;
            String t = h.trim();
            if (!bootstraps.contains(t)) { bootstraps.add(t); added++; }
        }
        if (added > 0) saveBootstraps();
        return added;
    }

    /** 有公网地址就把自己记成引导节点，让后来的人有入口 */
    public synchronized void addSelfBootstrap(String host, int port) {
        mergeBootstraps(java.util.Collections.singletonList(host + ":" + port));
    }

    private void saveBootstraps() {
        try {
            Writer w = new OutputStreamWriter(new FileOutputStream(bootstrapFile), StandardCharsets.UTF_8);
            for (String b : bootstraps) { w.write(b); w.write("\n"); }
            w.close();
        } catch (Exception e) {
        }
    }

    // ================================================================ 账本

    public synchronized List<Wire.Ev> ledger() {
        return new ArrayList<Wire.Ev>(ledger);
    }

    public synchronized List<Wire.Ev> appendEvent(Wire.Ev e) {
        if (e != null) {
            boolean seen = false;
            for (Wire.Ev x : ledger) if (x.hash.equals(e.hash)) { seen = true; break; }
            if (!seen) {
                // 先拷一份再 clear：直接 `clear()` 之后 `new ArrayList(ledger)` 拿到的是空表，
                // 会把整本账抹掉（只留下刚追加的这条，重启后靠文件才「自愈」）。
                List<Wire.Ev> next = new ArrayList<Wire.Ev>(ledger);
                next.add(e);
                List<Wire.Ev> sortedList = Wire.sorted(next);
                ledger.clear();
                ledger.addAll(sortedList);
                appendLine(ledgerFile, Wire.enc(e));
            }
        }
        return ledger();
    }

    public synchronized List<Wire.Ev> mergeLedger(List<Wire.Ev> incoming) {
        List<Wire.Ev> out = Wire.merge(ledger, incoming);
        ledger.clear();
        ledger.addAll(out);
        saveLedger();
        return ledger();
    }

    private void saveLedger() {
        try {
            Writer w = new OutputStreamWriter(new FileOutputStream(ledgerFile), StandardCharsets.UTF_8);
            for (Wire.Ev e : ledger) {
                w.write(Wire.enc(e));
                w.write("\n");
            }
            w.close();
        } catch (Exception e) {
        }
    }

    // ================================================================ 好友

    public synchronized List<Chat.Friend> friends() {
        return new ArrayList<Chat.Friend>(friends.values());
    }

    public synchronized Chat.Friend friend(String id) {
        if (id == null) return null;
        Chat.Friend f = friends.get(id);
        if (f != null) return f;
        // 按公钥归一：同一人换 ID 也能对上
        for (Chat.Friend x : friends.values()) {
            if (!x.pub.isEmpty() && x.pub.equals(id)) return x;
        }
        return null;
    }

    /**
     * 按 ID 前缀找好友/请求：命令行里 `msg 45a436b1 …`、`accept 969891` 都只打几位。
     * 前缀必须唯一——两边都命中就返回 null，宁可让用户多打几位，也不要发错人。
     */
    public synchronized Chat.Friend friendByPrefix(String pre) {
        if (pre == null || pre.isEmpty()) return null;
        Chat.Friend exact = friend(pre);
        if (exact != null) return exact;
        String p = pre.toLowerCase();
        Chat.Friend hit = null;
        for (Chat.Friend x : friends.values()) {
            if (x.id == null) continue;
            if (x.id.toLowerCase().startsWith(p)) {
                if (hit != null && !hit.id.equals(x.id)) return null;
                hit = x;
            }
        }
        return hit;
    }

    /** 按 ID 前缀找一条请求（同上，前缀必须唯一） */
    public synchronized Req reqByPrefix(String pre) {
        if (pre == null || pre.isEmpty()) return null;
        Req exact = req(pre);
        if (exact != null) return exact;
        String p = pre.toLowerCase();
        Req hit = null;
        for (Req r : reqs.values()) {
            if (r.id == null) continue;
            if (r.id.toLowerCase().startsWith(p)) {
                if (hit != null && !hit.id.equals(r.id)) return null;
                hit = r;
            }
        }
        return hit;
    }

    public synchronized Chat.Friend upsert(String id, String name, String pub, String addr) {
        if (id == null || id.isEmpty()) return null;
        Chat.Friend f = friends.get(id);
        if (f == null) {
            f = new Chat.Friend();
            f.id = id;
            friends.put(id, f);
        }
        if (name != null && !name.isEmpty()) f.name = name;
        if (pub != null && !pub.isEmpty()) f.pub = pub;
        if (addr != null && !addr.isEmpty()) {
            f.addr = addr;
            if (!f.addrs.contains(addr)) f.addrs.add(0, addr);
        }
        f.lastSeen = System.currentTimeMillis();
        saveFriends();
        markDirDirty();
        return f;
    }

    /**
     * 把一组候选地址并进好友表（扫码拿到的码里可能带 a= 备用地址）。
     * 只增不减：旧地址留着，对端换个网络时也许还能用上。
     */
    public synchronized int addAddrs(String id, List<String> addrs) {
        Chat.Friend f = friend(id);
        if (f == null || addrs == null) return 0;
        int added = 0;
        for (String a : addrs) {
            if (a == null || a.trim().isEmpty()) continue;
            String hp = a.trim();
            if (f.addrs.contains(hp)) continue;
            f.addrs.add(hp);
            if (f.addr == null || f.addr.isEmpty()) f.addr = hp;
            added++;
        }
        if (added > 0) { saveFriends(); markDirDirty(); }
        return added;
    }

    /** 改备注：只在本机生效，不上链、不告诉对方（备注是「我怎么称呼他」） */
    public synchronized boolean setRemark(String id, String remark) {
        Chat.Friend f = friend(id);
        if (f == null) return false;
        String r = remark == null ? "" : remark.trim();
        if (r.length() > 24) r = r.substring(0, 24);
        f.remark = r;
        saveFriends();
        markDirDirty();
        return true;
    }

    public synchronized boolean setAvatar(String id, String hash, long ts, long size) {
        Chat.Friend f = friend(id);
        if (f == null) return false;
        f.avatar = hash == null ? "" : hash;
        f.avatarTs = ts;
        f.avatarSize = size;
        saveFriends();
        return true;
    }

    public synchronized boolean setReadTs(String id, long ts) {
        Chat.Friend f = friend(id);
        if (f == null) return false;
        if (ts <= f.lastReadTs) return false;
        f.lastReadTs = ts;
        saveFriends();
        return true;
    }

    /** 删除好友：连它的会话一起删（否则「删了还在消息里」更让人困惑） */
    public synchronized boolean removeFriend(String id) {
        if (id == null || friends.remove(id) == null) return false;
        saveFriends();
        markDirDirty();
        List<String[]> keep = new ArrayList<String[]>();
        for (String[] m : messages) if (!id.equals(m[0])) keep.add(m);
        if (keep.size() != messages.size()) {
            messages.clear();
            messages.addAll(keep);
            saveMessages();
        }
        return true;
    }

    private void saveFriends() {
        try {
            Writer w = new OutputStreamWriter(new FileOutputStream(friendsFile), StandardCharsets.UTF_8);
            for (Chat.Friend f : friends.values()) {
                StringBuilder sb = new StringBuilder();
                sb.append(f.id).append('\t').append(f.name == null ? "" : f.name).append('\t')
                  .append(f.pub == null ? "" : f.pub).append('\t').append(f.addr == null ? "" : f.addr)
                  .append('\t');
                StringBuilder as = new StringBuilder();
                for (String a : f.addrs) {
                    if (as.length() > 0) as.append(',');
                    as.append(a);
                }
                sb.append(as).append('\t').append(f.lastSeen).append('\t').append(f.rx)
                  .append('\t').append(f.remark == null ? "" : f.remark)
                  .append('\t').append(f.avatar == null ? "" : f.avatar)
                  .append('\t').append(f.avatarTs)
                  .append('\t').append(f.avatarSize)
                  .append('\t').append(f.lastReadTs);
                w.write(sb.toString());
                w.write("\n");
            }
            w.close();
        } catch (Exception e) {
        }
    }

    /** 他发来的、我还没看的条数（只看入站，自己发的不算） */
    public synchronized int unread(String peer) {
        Chat.Friend f = friend(peer);
        long since = f == null ? 0 : f.lastReadTs;
        int n = 0;
        for (String[] p : messages) {
            if (!peer.equals(p[0])) continue;
            Chat.Msg m = Chat.dec(p[1]);
            if (m == null) continue;
            if (myId() != null && myId().equals(m.from)) continue;
            if (m.ts > since) n++;
        }
        return n;
    }

    public synchronized long totalRx() {
        long n = 0;
        for (Chat.Friend f : friends.values()) n += f.rx;
        return n;
    }

    // ================================================================ 消息

    public synchronized void appendMessage(String peer, Chat.Msg m) {
        if (peer == null || m == null) return;
        String enc = Chat.enc(m);
        messages.add(new String[]{peer, enc});
        appendLine(messagesFile, peer + "\t" + enc);
    }

    public synchronized List<Chat.Msg> messages(String peer) {
        List<Chat.Msg> out = new ArrayList<Chat.Msg>();
        for (String[] p : messages) {
            if (peer.equals(p[0])) {
                Chat.Msg m = Chat.dec(p[1]);
                if (m != null) out.add(m);
            }
        }
        // 对齐手机端 D55：ACK 才算「已送达」；写进 socket 且还连着、10 秒内 = 「发送中」；
        // 其余（发失败 / 根本没连上 / 超时没回音）一律「待发送-其实已暂存」。
        // 这条推导每次读盘都重算，所以界面不会出现「写进 socket 就当送达」的假象。
        long now = System.currentTimeMillis();
        SentProbe probe = sentProbe;
        for (Chat.Msg m : out) {
            if (m.from != null && myId() != null && m.from.equals(myId())) {
                m.out = true;
                m.acked = acked.contains(m.id);
                long at = probe == null ? 0L : probe.sentAt(m.id);
                boolean conn = probe != null && probe.connected(peer);
                m.sentAt = at;
                m.state = Delivery.stateOf(m.acked, at > 0, at, conn, now);
            }
        }
        return Chat.sorted(out);
    }

    public synchronized long lastTs(String peer) {
        long t = 0;
        for (Chat.Msg m : messages(peer)) if (m.ts > t) t = m.ts;
        return t;
    }

    public synchronized Chat.Msg lastMsg(String peer) {
        List<Chat.Msg> l = messages(peer);
        return l.isEmpty() ? null : l.get(l.size() - 1);
    }

    /** 记下「这条消息对方确认收到了」。落盘，重启后仍然显示已送达。 */
    public synchronized void ack(String id) {
        if (id == null || id.isEmpty()) return;
        if (acked.add(id)) appendLine(ackedFile, id);
    }

    public synchronized boolean isAcked(String id) {
        return acked.contains(id);
    }

    private void saveMessages() {
        try {
            Writer w = new OutputStreamWriter(new FileOutputStream(messagesFile), StandardCharsets.UTF_8);
            for (String[] p : messages) {
                w.write(p[0] + "\t" + p[1]);
                w.write("\n");
            }
            w.close();
        } catch (Exception e) {
        }
    }

    private volatile String ownerId;
    public String myId() { return ownerId; }
    public void setOwnerId(String id) { this.ownerId = id; }

    // ================================================================ 朋友圈

    private boolean containsPost(String id) {
        for (Chat.Post p : posts) if (p.id.equals(id)) return true;
        return false;
    }

    public synchronized boolean addPost(Chat.Post p) {
        if (p == null || p.id == null || p.id.isEmpty()) return false;
        if (containsPost(p.id)) return false;
        posts.add(p);
        appendLine(momentsFile, Chat.enc(p));
        return true;
    }

    public synchronized List<Chat.Post> moments() {
        List<Chat.Post> out = new ArrayList<Chat.Post>(posts);
        Collections.sort(out, new java.util.Comparator<Chat.Post>() {
            public int compare(Chat.Post a, Chat.Post b) {
                return a.ts < b.ts ? 1 : (a.ts > b.ts ? -1 : 0);
            }
        });
        return out;
    }

    public synchronized long maxPostTs() {
        long m = 0;
        for (Chat.Post p : posts) if (p.ts > m) m = p.ts;
        return m;
    }

    /** 所有帖子里出现过的哈希（头像/媒体清理时要放过它们） */
    public synchronized Set<String> postHashes() {
        Set<String> s = new HashSet<String>();
        for (Chat.Post p : posts)
            for (int i = 0; i < p.mediaCount(); i++) {
                String h = p.hashAt(i);
                if (h != null && !h.isEmpty()) s.add(h);
            }
        return s;
    }

    // ================================================================ 本机资料

    public synchronized String myName() { return myName; }
    public synchronized String myAvatar() { return myAvatar; }
    public synchronized long myAvatarTs() { return myAvatarTs; }
    public synchronized long myAvatarSize() { return myAvatarSize; }

    public synchronized void setMyProfile(String name, String avatar, long ts, long size) {
        if (name != null) myName = name;
        if (avatar != null) myAvatar = avatar;
        myAvatarTs = ts;
        myAvatarSize = size;
        try {
            Writer w = new OutputStreamWriter(new FileOutputStream(meFile), StandardCharsets.UTF_8);
            w.write((myName == null ? "" : myName) + "\t" + (myAvatar == null ? "" : myAvatar)
                    + "\t" + myAvatarTs + "\t" + myAvatarSize + "\n");
            w.close();
        } catch (Exception e) {
        }
    }

    // ================================================================ 通讯录上链（D69）

    public synchronized long dirTs() { return dirTs; }
    public synchronized String dirHash() { return dirHash == null ? "" : dirHash; }
    /** 本地好友表改过、还没发布 */
    public synchronized boolean dirDirty() { return dirDirty; }

    /** 好友表有任何变化都要叫一声。不叫的话，改了的备注永远上不了链 */
    synchronized void markDirDirty() {
        if (applyingDir) return;        // 从链上导入的过程不算「本地改过」
        dirDirty = true;
    }

    /**
     * 到点该不该发一次。没有变化不发；有变化但 20 秒内已经发过，就再等等。
     * 为什么去抖：加一个好友会连着触发 upsert + 保存 + 界面刷新，
     * 每次都往链上塞一份新的几 KB 密文，账本就再也瘦不下来了。
     *
     * force = 立刻发，不等那 20 秒。用在「刚改完备注就关页面」这种一转身就回不来的时刻。
     */
    public synchronized boolean shouldPublish(long now, boolean force) {
        if (!dirDirty) return false;
        if (friends.isEmpty()) return false;        // 空表不发布，免得覆盖掉真表
        if (force) return true;
        return now - dirPublishedAt >= DIR_SAVE_MS;
    }

    private static final long DIR_SAVE_MS = 20_000L;

    /** 记录「我刚刚用 ts 把当前这张表发上链了」，顺手清掉 dirty */
    public synchronized void markPublished(long ts, String hash) {
        dirTs = ts;
        dirHash = hash == null ? "" : hash;
        dirDirty = false;
        dirPublishedAt = System.currentTimeMillis();
        saveDirMeta();
    }

    /**
     * 把链上取回来的快照并进本地好友表。
     *
     * 返回真正新增的条数；返回 0 有两种情况，都要说清楚：
     *  · 链上那份比本地旧（新设备刚恢复完，老设备又上线了）
     *  · 本地有未发布的改动（我刚改的备注不能被他三小时前的快照冲掉）
     *
     * 合并语义是「并」不是「替换」：本地多出来的人不会被删。原因很简单——
     * 没服务器，谁都说不准本地这个人是不是刚加的、还没来得及上链。
     */
    public synchronized int applySnapshot(DirBox.Snap s) {
        if (s == null || s.list == null || s.list.isEmpty()) {
            dirSkip = "链上还没有你的通讯录副本";
            return 0;
        }
        // ts 不大于本机就一律不采纳；同 ts 不同 hash 只可能是我自己在同一毫秒写了两份，让本机那份赢。
        if (s.ts <= dirTs) {
            dirSkip = (s.ts == dirTs && !dirHash.isEmpty() && dirHash.equals(s.hash))
                    ? "链上和本机是同一份，没有更新的"
                    : "链上那份比你本机的旧";
            return 0;
        }
        // 这一种必须单独说：链上明明有更新的，是本机自己的未发布改动把它挡住了。
        if (dirDirty) {
            dirSkip = "本机有还没写进链上的改动，取回会被它挡住";
            return 0;
        }
        applyingDir = true;
        int n = 0;
        try {
            for (Chat.Friend x : s.list) {
                if (x == null || x.id == null || x.id.isEmpty()) continue;
                Chat.Friend before = friend(x.id);
                boolean isNew = before == null;
                Chat.Friend r = mergeFriend(x);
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

    /** 上一次取回为什么没成（空串 = 取到了，或还没试过）。 */
    public synchronized String dirSkip() {
        return dirSkip;
    }

    /**
     * 把一份别处来的好友记录并进来（链上快照 / 换机恢复都走这里）。
     *
     * 与 upsert(id,name,pub,addr) 的区别：那个是「连接时更新三条事实」，
     * 这个是「整条记录合并」——备注、头像版本、最后在线都要按各自规则合。
     */
    private Chat.Friend mergeFriend(Chat.Friend x) {
        Chat.Friend old = friend(x.id);
        if (old == null) {
            Chat.Friend f = new Chat.Friend();
            f.id = x.id;
            f.name = x.name == null ? "" : x.name;
            f.remark = x.remark == null ? "" : x.remark;
            f.pub = x.pub == null ? "" : x.pub;
            f.addr = x.addr == null ? "" : x.addr;
            if (!f.addr.isEmpty()) f.addrs.add(f.addr);
            f.lastSeen = x.lastSeen;
            friends.put(f.id, f);
            saveFriends();
            return f;
        }
        if (x.name != null && !x.name.isEmpty()) old.name = x.name;
        if (x.remark != null && !x.remark.isEmpty()) old.remark = x.remark;
        if (x.pub != null && !x.pub.isEmpty()) old.pub = x.pub;
        if (x.addr != null && !x.addr.isEmpty()) {
            old.addr = x.addr;
            if (!old.addrs.contains(x.addr)) old.addrs.add(0, x.addr);
        }
        old.lastSeen = Math.max(old.lastSeen, x.lastSeen);
        saveFriends();
        return old;
    }

    private void saveDirMeta() {
        try {
            Writer w = new OutputStreamWriter(new FileOutputStream(dirFile), StandardCharsets.UTF_8);
            w.write(dirTs + "\t" + (dirHash == null ? "" : dirHash) + "\t"
                    + (ownerId == null ? "" : ownerId) + "\n");
            w.close();
        } catch (Exception e) {
        }
    }

    // ================================================================ 工具

    private static List<String> readLines(File f) {
        List<String> out = new ArrayList<String>();
        try {
            if (f.exists()) out = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
        } catch (Exception e) {
        }
        return out;
    }

    private static long parseLong(String s, long dflt) {
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return dflt; }
    }

    private static void appendLine(File f, String line) {
        try {
            FileOutputStream fo = new FileOutputStream(f, true);
            fo.write(line.getBytes(StandardCharsets.UTF_8));
            fo.write('\n');
            fo.close();
        } catch (Exception e) {
        }
    }
}
