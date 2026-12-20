# PC 节点（第二设备）

与安卓端「无聊」App 完全同协议的 PC 版节点，用 Java 实现，跑在 PC 上充当「另一台设备」。
用于在只有一台真机的环境里验证「跨网互通」（公网/局域网、v6/v4）。

## 与安卓端的一致性

- 同一个创世哈希（`Wire.genesis16()`）
- 同一套握手：`HELLO` / `HI`（chat 模式）/ `SNAP`/`PUSH`/`ACK`（账本同步）
- 同一套帧：`MSG`/`ACK`/`ONLINE`/`PING`/`PONG`/`NICK`/`HAVE`/`ALL`/`YOU`/`AVA`/`DG`/`DGN`/`DIR`/`RRY`/`RTO`/`RFR`/`RNAK`/`AUD`/`VFR`…
- 同一套密码学：`secp256r1` 手动派生密钥、`SHA256withECDSA` 签名验签、`PBKDF2` 短语派生、DirBox 的 `AES-GCM(deflate)` 通讯录加密
- 同一个端口：`47821`（DHT 用 `47822/UDP`，与安卓端相同）

唯一差异：去掉了 `android.*` 依赖（`Looper` 主线程检测、`Log` 换成 stdout）。

## 加好友要对方确认（v0.86 起）

扫码不再等于「加上了」。扫码方只发一条**好友请求**，对方点「同意」才真正成为好友。

- 请求帧：`HELLO`（谁想加你：内嵌公钥 + 自签）与 `HACK`（答复，`state=wait|ok|no`）。
  签名原文 `HELLO\t<账号ID>\t<时间戳>`，`state` 不进签名（同一个请求可以改主意）。
- 三条身份自证：创世哈希一致 + `ID == SHA-256(公钥)` 前 20 字节 + 时间戳新鲜且签名通过。
- 送达路径：先直连对方地址；直连不通就**同时投给地址簿里所有桥**（任一成功即可），
  接收方沿原路回 `HACK`。所以「都连着桥」时不需要同一个 WiFi。
- 未确认的人**进不了好友表**：他的 `ONLINE`/`NICK`/`MSG`/`MOM` 只更新请求卡片上的名字与地址。
- 命令行：`freq` 看待处理请求，`accept <ID前缀>` 同意，`reject <ID前缀>` 拒绝（拒绝后 30 分钟内不再弹）。
- 网页：通讯录顶部「新的朋友 · N 条请求」卡片，逐条同意/拒绝；接口 `/api/req`。

## 桥转发（v0.61 新增）

PC 节点和安卓端一样，是一个「普通节点」。当它**有公网地址**（全局 v6 或公网 v4）时，
会自动宣告「入站可达 + 可当桥」，并替两个互相够不到的节点转发帧。

- **信令转发强制**：有公网地址就自动当桥、自动替人转发信令（≤50MB/天），无需开关。
- **媒体转发自愿**：加 `--relay` 参数（或运行时输 `relay`）打开，媒体帧才允许经桥转发。
- **桥只透传**：不解析、不落盘、看不懂内容（端到端加密/签名），转发量计入 `relayBytes` 台账。

协议帧：`RRY`（桥宣告）/ `RTO`（A→桥转发请求）/ `RFR`（桥→B 转发数据）/ `RNAK`（转发失败）。

## 去中心化地址簿（DHT）

与安卓端同一套：`Dht.java` 是 Kademlia，节点 ID = `SHA-1(公钥)`，**固定绑 `47822/UDP`**
（不绑固定端口的话，别人拿你的地址永远连不进引导节点）。只交换「公钥 → 地址」，**不转发任何消息**。

- 引导节点不写死公共服务器，而是从扫码串的 `&b=` 字段交换来；有公网地址的用户自动升级为引导节点。
- 已知引导节点存在 `bootstrap.txt`，扫码后立刻 `mergeBootstraps` 喂给运行中的 DHT 并重新 announce。
- 拨号时会 `dhtLookup` 查对方地址，拼在 `dialCandidates` 末尾（同网段 v4 → 全局 v6 → 其它 v4 → DHT）。
- **防火墙要放行 UDP 47822**，否则你 announce 得出去、别人敲不进来。
- 节点页显示「入站敲门：尚无 / X 分钟前」。**只有被外部节点真的敲过一次，才算「入站可达」**——
  自己 listen 成功不等于公网能进（IPv6 光猫默认 deny 入站很常见）。

对称 NAT 组合（两端都只能出不能进）仍然物理无解，PC 端和手机端一样不当中继替人转发消息。

## 通讯录加密上链（DirBox）

`DirBox.java` 与安卓逐字节同构：

```
"ADZ1"(4) | iv(12) | AES-GCM( deflate( "ADIR1\n" + 每行 6 列的 friends.txt ) )
密钥 = SHA-256("anzuo-dir-v1" ‖ seed)
```

- 归属**只看 GCM 能不能解开**，绝不信事件里的 `who`（认证标签就是证明）。
- 好友表任何改动（加/删/改备注）标 `dirDirty`，20 秒去抖后自动上链；期间拒绝链上快照覆盖，
  否则刚改的备注会被旧快照冲回去。
- 与手机端互相补齐：`DG` 问对方有哪些 `kind=d` 事件，`DGN n` 先报条数再逐条 `DIR` 推过来。
- 网页「我的」页有「立即备份」「从链上取回」。**已经最新时直接回 `already:true`，不无谓新增账本事件**。

## 视频通话怎么在「Java 没摄像头」的情况下做成的

采集和编码都交给浏览器（`VideoEncoder`，`avc1.42E01E`，`avc:{format:'annexb'}` → H.264 Annex-B），
Java 端只搬裸字节，手机 `MediaCodec` 直接认这个格式。

- 发：`POST /api/vframe?peer=&w=&h=` 带一帧裸流（上限 512 KB）。
- 收：`GET /api/vframe?after=<seq>` 短轮询取至多 8 帧。
  （JDK 内置 `HttpServer` 没法升级 WebSocket，所以用短轮询；队列上限 40 帧 ≈ 2.5 秒，落后就丢旧帧，不堵带宽。）
- 信令：`CALL\t<type>\t<who>`，`type=1` 语音 / `2` 视频，与手机端同协议。

### 手机端黑屏时先看这一行（v0.89 修）

安卓端每 30 帧在 logcat 打一行：

```
[视频] 收到 690 帧 / 渲染 687 / 丢序号 0 尺寸=864x480 NAL=1168B
```

- **收到帧在涨、渲染帧也是涨的** → 解码没问题，黑屏是视图层级（`SurfaceView` 被别的 View 盖住）。
- **收到帧在涨、渲染帧是 0** → 画布或解码器的问题，不是网络问题。v0.88 及以前就栽在这里：
  通话界面重建时旧 `SurfaceView` 的 `surfaceDestroyed` **晚于**新界面的 `surfaceCreated` 到达，
  把刚接上的 `decoderSurface` 抹成 `null`，之后每帧都在入口被丢掉；而解码器 `configure()` 时
  已把旧画布记死，重新赋字段也救不回来。现在用代次号只认最新一次装配的回调，换画布走
  `setOutputSurface()`，并加了「喂满 60 帧一帧没出就重建解码器」的自愈。
- **丢序号一直涨** → 帧序号跨通话没复位（已修）或链路乱序丢包。

## 目录

```
pc-node/
├── src/pcnode/
│   ├── Wire.java        线格式（复制自安卓，包名改 pcnode）
│   ├── Chat.java        消息/朋友圈/好友模型（复制，Avatar.validHash 内联）
│   ├── Base64.java      纯 Java Base64（复制）
│   ├── Delivery.java    送达/保活/ONLINE 判定（复制）
│   ├── Crypto.java      密码学（复制，去掉 Context/init）
│   ├── Net.java         传输层（去掉 android.* 依赖）
│   ├── Relay.java       桥转发协议帧（复制，纯函数，无 Android 依赖）
│   ├── Media.java       内容寻址媒体库（与安卓逐字节同构，64KB 分块 / 哈希即文件名）
│   ├── Avatar.java      头像协议（签名 canEnc/版本号防回退/首字与配色）
│   ├── Feed.java        资讯投影（12 条基底内容 + 链上投票/评论 → 五档标签）
│   ├── DirBox.java      通讯录加密上链（与安卓逐字节同构：ADZ1|iv|AES-GCM(deflate)）
│   ├── Qr.java          扫码串解析（anzuo://join?…，与安卓同语义）
│   ├── Bencode.java     BitTorrent 序列化（DHT 用，复制）
│   ├── Dht.java         Kademlia DHT（节点 ID = SHA-1(公钥)，`get_peers`/`announce_peer`/`find_node`）
│   ├── Nat.java         UDP 打洞探测（只探测不转发）
│   ├── Store.java       持久化：账本 + 好友表 + 消息 + 朋友圈 + 已送达 + 本机资料 + 引导节点
│   ├── Call.java        实时语音/视频通话（8kHz PCM；视频走 WebCodecs ↔ `@VFR`）
│   ├── Node.java        主程序（监听 + 拨号 + 收发 + 保活 + ONLINE + 桥转发 + 媒体 + DHT + 通讯录上链）
│   ├── WebServer.java   内嵌 HTTP：REST API + 托管网页（手机端同款界面）
│   ├── Gui.java         Swing 图形客户端（好友列表 + 聊天 + 日志）
│   └── TestDrive.java   端到端自动化测试驱动
├── web/
│   ├── index.html       网页前端（1:1 复刻手机四页签 + 聊天 + 朋友圈 + 资讯 + 通话 + 扫码）
│   └── jsQR.js          QR 解码兜底（桌面 Chrome/Edge 没有 BarcodeDetector 时用）
└── pc-node.jar          可执行产物（main = pcnode.Node）
```

## 编译

需要 JDK 17（`JAVA_HOME`，或把 JDK 放到仓库根的 `tools/jdk`）。在仓库根目录执行：

```bash
bash pc-node/build.sh     # 产物：pc-node/pc-node.jar
```

## 运行（网页界面，手机端同款，Linux/任何浏览器都能用）

```bash
java -Dfile.encoding=UTF-8 -cp pc-node.jar pcnode.Node <短语或seed> --name 昵称 --public 公网IP --relay --web 8080
```

- `--web N`：启动网页界面，监听 N 端口（绑 0.0.0.0，公网可访问）。
  任何设备浏览器打开 `http://<服务器IP>:N` 就能用，界面和手机「无聊」App 一致。
- **登录**：输入节点的 6 词短语。短语就是身份——只有知道这个短语的人才能操作这个节点。
  登录后发一个内存态 token（= SHA256(seed)），后续 API 带 `?token=` 校验。
  也支持深链 `http://<IP>:N/?token=<64位hex>` 直接进主界面。
- **网页功能**（与手机端页面一一对应）：
  - 消息：文字 / 图片（客户端压缩后上传，服务端内容寻址落盘）/ 语音（按住说话，`MediaRecorder` 录 60 秒上限）/ 送达四态 / 5 分钟分隔条
  - 通讯录：备注（1~24 字，只存本机）、删除好友（台账 x 墓碑）、入站流量、右键菜单、**相机扫码 / 选本地图片 / 粘贴码，三种方式加好友**
  - 发现：朋友圈（1~9 张图，1 张单图 66%、2/4 张两列、其余三列）、资讯（五档可信度 + 抽样投票 + 评论）
  - 我的：改昵称 / 换头像（签名广播）/ 我的码（二维码）/ **通讯录加密备份（上链 + 从链上取回）** / 节点与账本详情 / 心跳
  - 通话：语音（`javax.sound.sampled` 采集播放）/ **视频（浏览器 WebCodecs 编 H.264，Java 只搬裸字节）**
- **浏览器要求**：视频通话需要 WebCodecs（Chrome/Edge 94+、Safari 16.4+）；相机扫码需要 `getUserMedia`
  （`http://localhost` 或 https 才给权限）。桌面 Chrome/Edge 没有 `BarcodeDetector`，所以内置了 `jsQR` 纯 JS 兜底。
- **扫不上怎么办**：扫码页底部有「从本地图片识别」——选一张相册里的图或对方发来的截图即可。
  这条**不依赖摄像头**（`http` 局域网地址、没装摄像头、相机被占用都能用），
  正反色都试（深色模式截图是深底浅码），大图先缩到长边 1600 再解。
  手机端同样的入口在「扫对方的码入链」页底部：「从相册选一张二维码图片」。
- **Linux 用户直接用**：桥跑在 Linux 服务器上，任何有浏览器的人打开网页就能操作，
  无需装客户端、无需图形环境。
- 网页需要的静态资源全部打进 jar（`web/index.html`），部署时只换 `pc-node.jar` 一个文件。

## 运行（图形界面，Swing 桌面客户端）

```bash
java -Dfile.encoding=UTF-8 -cp pc-node.jar pcnode.Node <短语或seed> --name 昵称 --gui
```

## 运行（交互式 / 命令行，服务器桥无人值守用）

```bash
java -Dfile.encoding=UTF-8 -cp pc-node.jar pcnode.Node <短语或seed> [--name 昵称] [--dial host:port] [--port 47821] [--public 公网IP] [--relay]
```

- 短语：6 个英文单词（与安卓端短语一致）；seed：64 位十六进制。
- **`--new`：不用给短语，随机生成 6 词新身份**，与手机端「创建新账号」完全等价。
  生成的短语写到 `.pcnode-data/phrase.txt`（权限 600），**下次启动读到就沿用，所以重启不掉身份**；
  想换人就把这个文件删掉再来一次。首次生成会在日志里打印一次，务必抄下来。
  注意：`.pcnode-data` 目录要是空的才干净——里面已有旧好友表却没有 `phrase.txt` 时，
  程序会警告「新身份会与旧数据混用」，此时先把目录改名。
- `--dht-port N`：DHT 的 UDP 端口，默认 47822。**同一台机器跑第二个桥必须换**（见下节）。
- `--public`：手动指定对外公网地址（轻量服务器 NAT 场景必填，如 `--public 203.0.113.10`）。
- `--relay`：开启媒体转发（自愿档）；信令转发强制、无需开关。
- 交互命令：`dial <host:port>` / `say <文本>` / `online` / `info` / `ips` / `qr` / `relay` / `quit`
- `qr`：打印本机码（`anzuo://join?…&r=地址:端口&ref=账号ID&n=昵称`），与网页「我的码」是同一个串。
  没有公网地址时会用内网地址——同一局域网照样能扫。**跑着 DHT 且有公网地址时会追加 `&b=<host>:47822`**，
  并带上最多 3 个已知引导节点，扫码方拿到就把它们写进 `bootstrap.txt`。
- v6 地址用 `[ ]` 包裹：`dial [2408:…]:47821`

## 一座桥一个身份：跑第二个桥怎么办

**铁律：一个短语 = 一个身份，绝不能拿同一串短语启动两个进程。** 两个进程会得到同一个
账号 ID 和公钥，但各自维护一份 `.pcnode-data`（好友表、账本分叉），对端也分不清该连哪个，
消息会一半走 A 一半走 B，聊天记录再也拼不回来。

要第二个桥，就给它一组**新的 6 词**（`--new` 最省事），并让端口全都不撞：

| 参数 | 桥 1（默认） | 桥 2（同机） |
|---|---|---|
| 身份 | `--new` 或指定短语 | **另一组** `--new`（不同 `.pcnode-data` 目录） |
| 主端口 | `--port 47821` | `--port 47831` |
| DHT 端口 | 47822（默认） | **`--dht-port 47823`（必须换）** |
| 网页端口 | `--web 8080` | `--web 8081` |

**为什么 DHT 端口必须换**：`Dht` 早期开了 `SO_REUSEADDR`，两个进程能同时 bind 47822 且
**都不报错**，但 UDP 包只投给其中一个——两座桥的 DHT 一起静默劣化，表现为「打洞时好时坏」，
极难排查。现在已改为不开 `SO_REUSEADDR`：端口被占会直接失败并退回随机端口，日志明确写
「非公布端口，不能当引导节点」，同时**不会**把自己登记进别人的引导列表（否则就是发一个连不上的地址）。

代价要说清楚：退回随机端口的那个实例**当不了引导节点**，只能主动查别人。所以同机第二桥
适合「有公网地址、能被直连」的场景；真要两个都能被当入口，就用**两台机器**，各自绑 47822。

部署脚本已支持：`DHTPORT=47823 bash deploy-bridge.sh`（短语用 `--new` 时随机生成）。

## 端到端测试（已验证通过）

```bash
SEED=$(printf '42%.0s' {1..32})
java -Dfile.encoding=UTF-8 -cp pc-node.jar pcnode.TestDrive "$SEED" "[真机v6地址]:47821" "你好"
```

实测（2026-11-28）：PC 拨真机热点网关的 v6 地址成功，
身份识别、ONLINE 双向通告、消息发送 + 真机回 ACK 全部打通。
真机日志：`onChat 归一 peerId=f7e75833... friend(mainId)=true`、`recv ← MSG(...)`、`down=465 up=1198`。

## 公网桥节点部署（实测通过）

桥节点跑在一台云服务器上（下面用 `203.0.113.10` 这个示例地址），作为「公网锚点 + 转发桥」。

- **轻量服务器常是 NAT 模式**：公网 IP 不配在网卡上，`ip addr` 只看到内网地址（如 `172.17.x.x`）。
  所以必须用 `--public <你的公网IP>` 手动告知桥它的对外地址，否则桥判定「无公网地址」不宣告。
- **防火墙放行**：云控制台「防火墙」标签加 TCP 47821 + UDP 47822（有的云厂商安全组对轻量服务器无效）。
- **启动命令**（示例短语，换成你自己的 6 词）：
  ```bash
  java -Dfile.encoding=UTF-8 -cp pc-node.jar pcnode.Node "apple banana cherry echo tiger river" --name wuliao-bridge --public 203.0.113.10 --relay --web 8080
  ```
- **验证**：`Test-NetConnection 203.0.113.10 -Port 47821` → `TcpTestSucceeded: True`；
  本机拨号 `dial 203.0.113.10:47821` 握手成功、收到桥宣告 `RRY`、消息收发 + ACK 全通。

### 修复过的两个关键 bug

1. **chat 长连接秒断**：`Net.Server.handle()` 的 `finally` 块在 `chat.onChat()` 返回后立刻 `link.close()`，
   导致握手后连接被服务端自己关掉（客户端报 `SocketException`）。已加 `chatMode` 标志跳过 close，
   连接生命周期交给 `onChat` 的 readLoop 线程。
2. **NAT 桥不宣告**：见上，`--public` 参数解决。

### 怎么判断线上桥是新版还是旧版

长期以来只能靠猜：HI 帧各版长得一模一样（能力位从 v0.72 起一直是 `br`），
握手根本分不出新旧。现在 `Node` 认一个只读探针帧 `VER`：

- **新版**回 `VER <构建戳>`。构建戳 = 构建时间 + 源码指纹，由 `build.sh` 写进 jar 根目录的 `build-stamp.txt`，
  启动日志里也会打印「程序版本」。
- **旧版**把 `VER` 当未知帧丢掉，**一声不响**——所以「沉默」就是「旧版」的证据。

```bash
bash probe-bridge.sh                    # 探 203.0.113.10:47821
bash probe-bridge.sh 192.168.2.130 47821  # 探本机/别的节点
```

2026-11-29 09:30 实测线上桥：`VER` 无回应、`DG	0` 也无回应（没有 DirBox），
HI 里仍是老账号 `db1816ce` → **跑的是旧 jar**。

### 更新到最新版

> 服务器是用**宝塔面板**管理的，图形化步骤（文件上传 + 终端粘贴）见 **[DEPLOY-BAOTA.md](DEPLOY-BAOTA.md)**，那里是主路线。

```bash
bash build.sh                               # 先出包（会打印 sha256）
HOST=203.0.113.10 bash deploy-bridge.sh     # 上传 → 校验 → 备份 → 重启 → 外网探版本
```

**第一次要先配公钥**（服务器关掉了口令登录，只认 publickey，`ssh ubuntu@…` 直接
`Permission denied (publickey)`）：

```bash
cat ~/.ssh/wuliao_bridge.pub      # 本机已有部署密钥；没有就 ssh-keygen -t ed25519 -f ~/.ssh/wuliao_bridge
```
把这一行粘到服务器 `~/.ssh/authorized_keys`（用云厂商控制台的「远程连接 / Workbench」粘一次即可），
之后 `deploy-bridge.sh` 就能一条命令跑完。没配公钥也行：走控制台网页终端，
把 `pc-node.jar` 用面板的「文件上传」传到 `/home/ubuntu/`、改名 `pc-node.jar.upload`，再执行：

```bash
cd /home/ubuntu
sha256sum pc-node.jar.upload          # 必须等于本机算出来的那个值
ls -d .pcnode-data                    # 必须在！不在就别启动
cp -f pc-node.jar pc-node.jar.$(date +%Y%m%d-%H%M).bak
pkill -f '[p]cnode.Node' ; sleep 1
mv -f pc-node.jar.upload pc-node.jar
setsid nohup java -Dfile.encoding=UTF-8 -cp pc-node.jar pcnode.Node \
  --new --name wuliao-bridge --public 203.0.113.10 --relay --web 8080 </dev/null >> bridge.log 2>&1 &
sleep 3; ss -lntup | grep -E '47821|47822|8080'; tail -n 20 bridge.log
```

**`--web 8080` 别漏**：网页界面是可选功能，启动命令里没有它就只跑命令行——
47821 照常通、中继照常工作，网页却打不开，而且日志里看不出「少了个参数」。
原来用的哪个端口：`grep 网页界面已启动 bridge.log | tail -3`。

`deploy-bridge.sh` 做的事：scp 上传成 `pc-node.jar.upload` → 服务器端比对 sha256
（不一致直接中止，旧进程不动）→ 备份旧 jar 成 `pc-node.jar.<时间>.bak` →
有 systemd 时 `systemctl restart anzuo-bridge.service`（没有则 `pkill` 后用 `--new` 重启，
短语从服务器 `.pcnode-data/phrase.txt` 读，不进命令行）→ 打印监听端口与日志尾 → 跑 `VER` 探针。

**两个必须注意的点：**

1. **必须在原工作目录启动**（`/home/ubuntu`）。`Store` 用的是相对路径 `.pcnode-data`，
   换目录启动等于新机器：好友表、账本、消息全空，桥跟所有人失联。脚本会检查这个目录并告警。
2. **短语决定身份，而且每个词都必须取自 2048 词表**。手机端「恢复账号」页硬编码 6 个格子、
   逐词校验词表，词表外的词根本打不进去——所以含词表外单词的旧 7 词短语在手机端永远无法复现。
   现在统一为 **6 词短语**（本仓库示例 `apple banana cherry echo tiger river`），
   六个词全部在词表内，手机端可以逐字输入复现。
   换短语 = 换人：每台设备都要删掉旧桥、重新扫码。只想升级版本时别顺手换。
   自查某串词是否合法：`grep -qx 词名 pc-node/words.txt`，有输出即合法。

回滚：服务器上留着 `pc-node.jar.<时间>.bak`，停进程换回去、按原命令重启即可。

