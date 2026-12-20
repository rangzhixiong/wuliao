package pcnode;

import javax.swing.*;
import javax.swing.text.DefaultCaret;
import java.awt.*;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.util.List;

/**
 * PC 图形客户端（Swing）。与手机「无聊」App 对等的桌面界面：
 * 左侧好友列表 + 中间聊天区 + 底部日志区，顶部是身份与拨号。
 *
 * 复用 Node 的全部网络/加密/桥转发能力，通过 Listener 接收事件。
 */
public class Gui {

    private final Node node;
    private final JFrame frame;

    private final JTextArea chat = new JTextArea();
    private final JTextArea logArea = new JTextArea();
    private final DefaultListModel<String> friendModel = new DefaultListModel<String>();
    private final JList<String> friendList = new JList<String>(friendModel);
    private final JLabel idLabel = new JLabel();
    private final JLabel statusLabel = new JLabel("未连接");

    private final java.util.Map<String, Chat.Friend> friendById = new java.util.LinkedHashMap<String, Chat.Friend>();
    private String activePeer = "";

    public Gui(Node node) {
        this.node = node;
        this.frame = new JFrame("无聊 · PC 节点");
        build();
        node.setListener(new Node.Listener() {
            public void onLog(String line) {
                SwingUtilities.invokeLater(new Runnable() {
                    public void run() { appendLog(line); }
                });
            }
            public void onPeer(final String peerId, final String peerName, final boolean connected) {
                SwingUtilities.invokeLater(new Runnable() {
                    public void run() {
                        if (connected) {
                            Chat.Friend f = node.store() == null ? null : node.store().friend(peerId);
                            String disp = peerName == null || peerName.isEmpty()
                                    ? shortId(peerId) : peerName;
                            if (f != null && !f.id.equals(peerId)) {
                                // 按公钥归一过了，用 f.id
                            }
                            addFriend(peerId, disp);
                            statusLabel.setText("已连接 " + disp);
                        } else {
                            statusLabel.setText("未连接");
                        }
                    }
                });
            }
            public void onMessage(final String peerId, final String who, final String text, final long ts, final boolean mine) {
                SwingUtilities.invokeLater(new Runnable() {
                    public void run() {
                        appendChat(who, text, ts, mine);
                    }
                });
            }
        });
    }

    private void build() {
        frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        frame.addWindowListener(new WindowAdapter() {
            public void windowClosing(WindowEvent e) {
                frame.dispose();
                System.exit(0);
            }
        });
        frame.setSize(880, 620);
        frame.setLocationRelativeTo(null);

        // 顶部：身份 + 拨号
        JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT));
        idLabel.setText("ID " + shortId(node.id()) + " · " + node.name());
        top.add(idLabel);
        final JTextField dialField = new JTextField(20);
        dialField.setToolTipText("输入 host:port 拨号，例如 203.0.113.10:47821");
        JButton dialBtn = new JButton("拨号");
        dialBtn.addActionListener(new java.awt.event.ActionListener() {
            public void actionPerformed(java.awt.event.ActionEvent e) {
                String hp = dialField.getText().trim();
                if (!hp.isEmpty()) new Thread(new Runnable() {
                    public void run() { node.dial(hp); }
                }).start();
            }
        });
        JButton qrBtn = new JButton("引导码");
        qrBtn.addActionListener(new java.awt.event.ActionListener() {
            public void actionPerformed(java.awt.event.ActionEvent e) { node.qr(); }
        });
        top.add(dialField);
        top.add(dialBtn);
        top.add(qrBtn);
        top.add(statusLabel);

        // 左侧：好友列表
        friendList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        friendList.addListSelectionListener(new javax.swing.event.ListSelectionListener() {
            public void valueChanged(javax.swing.event.ListSelectionEvent e) {
                if (e.getValueIsAdjusting()) return;
                String sel = friendList.getSelectedValue();
                if (sel != null) {
                    int idx = sel.indexOf(' ');
                    activePeer = idx > 0 ? sel.substring(0, idx) : sel;
                }
            }
        });
        JScrollPane friendScroll = new JScrollPane(friendList);
        friendScroll.setPreferredSize(new Dimension(180, 0));

        // 中间：聊天区
        chat.setEditable(false);
        chat.setLineWrap(true);
        chat.setWrapStyleWord(true);
        DefaultCaret cc = (DefaultCaret) chat.getCaret();
        cc.setUpdatePolicy(DefaultCaret.ALWAYS_UPDATE);
        JScrollPane chatScroll = new JScrollPane(chat);

        // 底部：输入 + 日志
        final JTextField input = new JTextField();
        input.addActionListener(new java.awt.event.ActionListener() {
            public void actionPerformed(java.awt.event.ActionEvent e) {
                String text = input.getText().trim();
                if (text.isEmpty()) return;
                input.setText("");
                node.say(text);
            }
        });

        logArea.setEditable(false);
        logArea.setRows(6);
        DefaultCaret lc = (DefaultCaret) logArea.getCaret();
        lc.setUpdatePolicy(DefaultCaret.ALWAYS_UPDATE);
        JScrollPane logScroll = new JScrollPane(logArea);

        // 中部：聊天 + 输入
        JPanel center = new JPanel(new BorderLayout());
        center.add(chatScroll, BorderLayout.CENTER);
        center.add(input, BorderLayout.SOUTH);

        // 布局：顶部 / (左:好友 + 中:聊天) / 底部:日志
        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, friendScroll, center);
        split.setDividerLocation(200);
        split.setResizeWeight(0.0);

        JSplitPane vSplit = new JSplitPane(JSplitPane.VERTICAL_SPLIT, split, logScroll);
        vSplit.setDividerLocation(420);
        vSplit.setResizeWeight(1.0);

        frame.setLayout(new BorderLayout());
        frame.add(top, BorderLayout.NORTH);
        frame.add(vSplit, BorderLayout.CENTER);

        // 载入已有好友
        if (node.store() != null) {
            for (Chat.Friend f : node.store().friends()) {
                addFriend(f.id, f.display().isEmpty() ? shortId(f.id) : f.display());
            }
        }
    }

    private void addFriend(String id, String disp) {
        friendById.put(id, null);
        String item = id + " " + disp;
        if (!friendModel.contains(item)) friendModel.addElement(item);
    }

    private void appendChat(String who, String text, long ts, boolean mine) {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("HH:mm");
        String time = f.format(new java.util.Date(ts));
        chat.append((mine ? "我" : who) + " [" + time + "]\n" + text + "\n\n");
    }

    private void appendLog(String line) {
        logArea.append(line + "\n");
    }

    private static String shortId(String id) {
        if (id == null || id.length() < 12) return id;
        return id.substring(0, 6) + "…" + id.substring(id.length() - 6);
    }

    public void show() {
        SwingUtilities.invokeLater(new Runnable() {
            public void run() {
                frame.setVisible(true);
            }
        });
    }

    // ================================================================ 入口

    /** 启动 GUI。参数同命令行：<短语或seed> [--name ...] [--port ...] [--public ...] [--relay] */
    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.out.println("用法: java -cp pc-node.jar pcnode.Gui <短语或seed> [--name 昵称] [--port 47821] [--public 公网IP] [--relay]");
            return;
        }
        String phraseOrSeed = args[0];
        String name = "PC节点";
        int port = Wire.PORT;
        String publicAddr = null;
        boolean mediaRelay = false;
        for (int i = 1; i < args.length; i++) {
            if ("--name".equals(args[i]) && i + 1 < args.length) name = args[++i];
            else if ("--port".equals(args[i]) && i + 1 < args.length) port = Integer.parseInt(args[++i]);
            else if ("--public".equals(args[i]) && i + 1 < args.length) publicAddr = args[++i];
            else if ("--relay".equals(args[i])) mediaRelay = true;
        }

        byte[] seed;
        if (phraseOrSeed.matches("[0-9a-fA-F]{64}")) {
            seed = new byte[32];
            for (int i = 0; i < 32; i++)
                seed[i] = (byte) Integer.parseInt(phraseOrSeed.substring(i * 2, i * 2 + 2), 16);
        } else {
            seed = Crypto.seedFromPhrase(phraseOrSeed);
        }

        // 持久化到本机数据目录（相对当前目录 .pcnode-data）
        File dataDir = new File(".pcnode-data");
        Store store = new Store(dataDir).load();

        final Node node = new Node(seed, name, port, publicAddr, store);
        if (mediaRelay) node.enableMediaRelay();

        // GUI 要在 EDT 上创建，Node.start 可在后台线程
        SwingUtilities.invokeLater(new Runnable() {
            public void run() {
                new Gui(node).show();
            }
        });
        new Thread(new Runnable() {
            public void run() { node.start(); }
        }, "pcnode-gui-start").start();
    }
}
