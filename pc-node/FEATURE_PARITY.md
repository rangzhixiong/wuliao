# PC 网页端 ↔ 手机端「无聊」全量对齐基准

> 目的：以手机端 `com.anzuo.app` 为准，逐项对齐 PC 网页端（`pc-node`）。
> 每轮做完更新「状态」列。**改任何一项前先回来对这张表，避免片面、跑偏。**
>
> 状态约定：✅ 已实现并实测 · 🔶 部分实现（写清缺什么）· ❌ 未实现 · ⛔ 受环境限制不做

## 0. 账号与身份

| 功能 | 手机端 | PC 端 | 状态 |
|------|--------|-------|------|
| 短语→seed 派生 | `Crypto.seedFromPhrase` = PBKDF2(短语,盐`anzuo-id-v1`,120000) | 同算法、同参数（`Crypto.java`） | ✅ |
| 账号 ID | `accountId = SHA-256(公钥)` 前 20 字节 | 同 | ✅ |
| 创建账号 | newPhrase → 抄写 → 抽查 2 词 → 派生 | 前端三态齐全（显示短语→抄写确认→进主界面） | ✅ |
| 恢复账号（新设备） | 输 6 词 → 派生 → 认领链上记录 | 登录页「在新设备上恢复账号」 | ✅ |
| 多账号隔离 | 单设备单账号 | `Store` 按 `acct-<id8>` 子目录隔离 | ✅ |
| 深链登录 | — | `?token=<SHA256(seed)>` 免二次输入 | ✅ |

## 1. 消息（tab 0）

| 功能 | 手机端 | PC 端 | 状态 |
|------|--------|-------|------|
| 会话列表 | ScreenChats：头像+名+最后一条+时间+未读 | 同（`/api/chatlist`） | ✅ |
| 文本消息 | `Chat.Msg` TEXT + 签名 | `/api/say`，签名与落盘同协议 | ✅ |
| 图片消息 | IMAGE + `GETF/FIL` 64KB 分块 | 同协议；发送端 canvas 压到 1600px/0.85 再上传 | ✅ |
| 语音消息 | VOICE 录制 60s 上限，落媒体库 | `MediaRecorder` 录 webm/opus（Safari 自动落 mp4/aac）→ `/api/upload?kind=voice&dur=`；手机 `MediaPlayer` 两种容器都认。按住说话 / 松手发送 / 拖出取消，60 秒自动收尾 | ✅ |
| 视频消息 | VIDEO + 首帧 + 播放 | 无编解码（视频通话已做，视频**文件**消息未做） | ⛔ |
| 送达四态 | DRAFT/SENT/DELIVERED/STORED（D55） | `Delivery.stateOf` 同规则：收到 ACK 才「已送达」，写进 socket 且 10s 内「发送中」 | ✅ |
| 媒体补拉 | `MHAVE/MALL` + `GETF` 续要 | 上线即广播，缺的串行续要（`askNextPostImage`） | ✅ |
| 「对方也没有」 | `NOF` | 同（`noFile` 集合，界面如实写） | ✅ |

## 2. 通讯录（tab 1）

| 功能 | 手机端 | PC 端 | 状态 |
|------|--------|-------|------|
| 好友列表 | 显示名/在线/流量 rx | 同 + 备注/流量 | ✅ |
| 加好友 | ScreenScan：相机 + **相册选图**（`Qr.decodeImage(Bitmap)`：读图按 2 的幂采样、长边缩到 1600，解失败自动**反色重试**——深色模式截图是深底浅码）+ 粘贴兜底 | 相机扫码（`getUserMedia` + `BarcodeDetector`，没有就退 `jsQR` 纯 JS 解码）+ **本地图片识别**（同样两路解码、`attemptBoth` 正反色都试，无摄像头也能用）+ 粘贴兜底，所有入口都走 `Node.addByQr`（**先记请求、不写好友表**） | ✅ |
| 加好友要对方确认（v0.86） | 扫码方记 `Req` 并发 `HELLO`（直连优先，直连不通就**同时投给所有桥**）；接收方只看到「新的朋友」请求，点「同意」才进通讯录；`HACK` 带回 `wait/ok/no` | 同（命令行 `freq` / `accept <id>` / `reject <id>`，网页通讯录顶部同一张请求卡片） | ✅ |
| 「新的朋友」请求页 | 通讯录顶部蓝色卡片「新的朋友 · N 条请求 → 查看」，逐条「拒绝 / 同意」；另有「等待对方确认」列表 | 网页同款卡片 + `/api/req`（GET 列表 / POST accept\|reject） | ✅ |
| 未确认者不得进入好友表 | 陌生人的 `ONLINE` / `NICK` / `MSG` / `MOM` 一律不落好友、不入会话（只更新请求卡片上的名字与地址） | 同（`onMsg`/`onMom`/`NICK` 三处同一条闸） | ✅ |
| 备注 | editRemark 1~24 字，只存本机 | 同（右键好友 → 改备注） | ✅ |
| 改昵称 | NICK 帧同步 | `/api/me?op=nick` + NICK 广播 | ✅ |
| 删除好友 | 追加 `kind=x` 墓碑 + 本地删 | 同（右键 → 删除好友） | ✅ |
| 流量台账 rx | 只记入站，逐人累加 | `friends.txt` 第 6 列 | ✅ |
| 加密上链备份 | DirBox → `kind=d` 事件 | `DirBox.java` 逐字节同构（`"ADZ1"|iv|AES-GCM(deflate)`，key=`SHA-256("anzuo-dir-v1"‖seed)`）；改好友表 20 秒去抖自动上链，`DG`/`DGN`/`DIR` 增量同步补齐，`/api/dir` 可手动备份/取回 | ✅ |

## 3. 发现（tab 2）

| 功能 | 手机端 | PC 端 | 状态 |
|------|--------|-------|------|
| 朋友圈列表 | ScreenMoments | 同（`/api/moments`） | ✅ |
| 发朋友圈（文字） | `post(text)` | 同 | ✅ |
| 发朋友圈（九宫格） | 最多 9 张，1 张/2 张/多张三种排布 | 同：1 张 `max-width:66%`、2/4 张两列、其余三列 | ✅ |
| 资讯 feed | ScreenHome.feed | 同（`/api/feed`，12 条基底 + 链上投影） | ✅ |
| 五档可信度 | 多方证实/单一来源/存在争议/已被反驳/信息不足 | 同标签与配色 | ✅ |
| 投票（抽样 20%） | `sampled()` + 一账号一票 | 同（`/api/vote`，后投覆盖先投） | ✅ |
| 评论 | `kind=c` 事件 | 同（`/api/comment`） | ✅ |
| 资讯详情 | ScreenDetail：分布 + 评论列表 | 同 | ✅ |

## 4. 通话

| 功能 | 手机端 | PC 端 | 状态 |
|------|--------|-------|------|
| 语音通话 | Call：8kHz/16bit PCM，320B/帧，`CALL/CACCEPT/CREJECT/AUD` | `Call.java` 用 `javax.sound.sampled` 采集+播放，信令同协议 | ✅ |
| 来电/振铃 UI | 全屏来电页 + 铃声 | 浮层按真实状态显示（正在呼叫/来电/通话中），来电才给接听键 | ✅ |
| 视频通话 | 相机 SurfaceView + H264 | WebCodecs 编 H.264 Annex-B（`avc1.42E01E`）→ `@VFR` 逐帧发；前端短轮询 `/api/vframe` 取帧解码。`CALL` 第 2 字节带类型（1 语音 / 2 视频），协议与手机端一致 | ✅ **已与真机双向实测**（见 7.3） |
| 铃声 | Tune→Ring 合成 | 无（网页端暂不合成） | 🔶 |

## 5. 我的（tab 3）

| 功能 | 手机端 | PC 端 | 状态 |
|------|--------|-------|------|
| 账号 ID / 昵称 | mine | 有（ID 单行省略，完整值在节点页） | ✅ |
| 改昵称 | NICK 同步 | 有 | ✅ |
| 头像（设置/同步） | avatar 签名广播 | 有（canvas 压到 256px） | ✅ |
| 我的码 | 二维码 + 明文 | 有；**没有公网地址也能出码**（走内网地址，同 WiFi 可扫）；跑 DHT 且有公网地址时追加 `&b=<host>:47822` 及最多 3 个已知引导节点 | ✅ |
| 通讯录备份 | DirBox 自动上链 | 「我的」页卡片：「已上链 · 加密后写在账本里 N 份，最新一份 X 前」+「立即备份」「从链上取回」 | ✅ |
| 节点状态 | NatProbe 三层结论 | 节点与账本页（监听/桥状态/媒体占用/链高/链尖/创世/DHT 端口/引导节点数/入站敲门时间） | ✅ |
| 心跳 / 365 天余额 | 本地活跃时间 + 倒计时 | 只记录活动，余额逻辑未搬 | 🔶 |

## 6. 确实做不到的（如实降级，不做假）

上一版这里列了 5 条「环境限制」，其中 4 条已被推翻——原来以为是网页做不到，实际是没去找正确的浏览器 API。留此记录，别再拿「环境限制」当借口。

| 原来的判断 | 实际情况 |
|-----------|---------|
| 相机扫码：网页无原生相机 | **错**。`getUserMedia` 早就有。桌面 Chrome/Edge 确实没有 `BarcodeDetector`（实测 `'BarcodeDetector' in window === false`），所以必须带 `jsQR` 纯 JS 兜底，两条解码路并存。 |
| 视频通话：Java 无跨平台摄像头采集 | **对，但绕得过去**。采集/编码放浏览器（WebCodecs 的 `VideoEncoder` 出 H.264 Annex-B），Java 只搬裸字节，手机 `MediaCodec` 直接认——不需要 Java 碰摄像头。 |
| 语音消息：无稳定 PCM 录制链路 | **错**。`MediaRecorder` + webm/opus 就够，手机 `MediaPlayer` 认这个容器；Safari 不支持 webm 自动落 mp4/aac，也认。 |
| DHT：`Dht`/`Nat` 未移植 | **已移植**。`Dht.java`/`Nat.java`/`Bencode.java` 改包名即用，绑 47822/UDP，二维码带 `&b=`。 |
| 通讯录加密上链：DirBox 未移植 | **已移植**。`DirBox.java` 逐字节同构，`kind=d` 事件与手机端互相可解。 |

仍然做不到 / 暂不做的：

| 能力 | 限制 | 降级方式 |
|------|------|---------|
| 视频**消息**（发一段录好的视频给对方） | 只做了实时视频通话，没做录像落媒体库 + 首帧预览那条链路 | 界面上没有这个入口，不做假按钮 |
| 来电铃声 | 网页端不合成音频 | 只有浮层提示，不响铃 |
| 365 天余额 | 只记录活动时间，倒计时逻辑未搬 | 「我的」页不显示余额 |
| DHT 打洞的物理死角 | 两端都「只能出不能进」（CGNAT v4 + 无 v6）时，打洞必失败。PC 端不转发消息（与手机端同策略） | 节点页如实显示 `入站敲门：尚无` |

## 7. 接口清单（网页 ↔ 后端）

```
POST /api/login            body=短语|昵称         → {token,id,name}
GET  /api/newphrase                              → {phrase:[6词]}
GET  /api/state                                  → 连接/好友数/未读/链高/媒体占用…
GET  /api/friends                                → 好友表（含备注/头像/未读/最后消息）
GET  /api/chatlist                               → 会话列表
GET  /api/messages?peer=                          → 会话消息（含 mh/msize/mdur/progress/state）
POST /api/say              body={"peer","text"}   → 发文字
POST /api/upload?peer=     body=原始图片字节       → {hash}（聊天发图）
POST /api/upload?kind=voice&dur=N  body=音频字节 → {hash}（语音消息，上限 4 MB）
GET  /api/media?hash=                            → 图片/视频字节（immutable 缓存）
POST /api/moment           body={"text","hashes"} → 发朋友圈（1~9 张图）
GET  /api/moments                                → 朋友圈（含每张图的 progress）
GET  /api/feed                                   → 资讯投影（标签/票数/评论）
POST /api/vote             body={"id","v"}        → 投票
POST /api/comment          body={"id","text"}     → 评论
GET  /api/friend?op=…                             → 备注/删除/加好友
POST /api/me?op=nick|avatar                       → 改昵称/换头像
GET  /api/node                                   → 节点与账本详情（含 dhtPort/dhtBootstraps/inboundKnockedAt）
GET  /api/qr  · /api/qr.png                       → 引导码（文本 / PNG）
POST /api/join             body=完整扫码串         → 加好友（等价于扫码；先落表再拨号）
GET  /api/dir                                    → {count,ts,dirty,friends}
POST /api/dir?op=backup|restore                   → 手动上链 / 从链上取回
      backup 返回 {ok,hash,already,empty,ts}：没有好友时 {ok:false,empty:true}；
      有好友且已最新时 {ok:true,already:true}；真正写入时 {ok:true,already:false} 且 ts 前进
POST /api/dial             body=host:port         → 主动拨号
POST /api/call?action=dial|accept|reject|hangup|state[&type=2]  → 语音/视频（type=2）
POST /api/vframe?peer=&w=&h=  body=H.264 裸流      → 送一帧视频（上限 512 KB）
GET  /api/vframe?after=<seq>                      → 取 seq 之后的至多 8 帧（短轮询）
```

## 8. 实测结论（双节点回归）

- 直连：A(47993) dial B(47994) → `connected True peer 乙机`
- 文字：A→B 秒达，`state 2`（已送达，收到 ACK）
- 图片：A 发 96,670 字节 PNG → B `progress 100`，落盘字节 `cmp` 一致
- 朋友圈：B 发带图动态 → A 收到并拉全图（`progress 100`）
- 头像：A 换头像 → B 好友表 `avatar de7fc96b…`，本地已有该文件
- 二维码：PNG 可被 zxing 解出 `anzuo://join?…&r=192.168.2.130:47993&ref=…&n=…`
- 资讯：投票/评论写入 `ledger.txt`，重载后投影一致（标签、票数、我的投票）
- **通讯录上链**（A:8095/47993，B:8094/47994）：A 改备注 → `dirty:true` → 7 秒内自动写入 → `dirty:false`；22 秒无改动不重复写；账本 `kind=d` 共 9 条；「立即备份」已最新时返回 `already:true` 不新增事件
- **语音消息**：`/api/upload?kind=voice&dur=2000` 传 32,044 B WAV → B 收到 `kind 2 dur 2000 prog 100`，落盘 `cmp` 字节一致
- **扫码加好友**：`POST /api/join` 用 B 的码 → `{"ok":true,"msg":"已添加 乙机，正在后台连接"}` → 3 秒后 `online True`
- **jsQR 兜底**：桌面 Edge 里 `'BarcodeDetector' in window === false`，改用 `window.jsQR` 解本机 265×265 二维码 PNG，成功解出 `anzuo://join?v=1&g=…&r=192.168.2.130:47993&ref=…`
- **DHT**：A/B 双节点起在 47822/UDP，节点 ID `3d29a601`/`e5f90a92`；带 `&b=127.0.0.1:47822` 的码写入 `bootstrap.txt`，`/api/node` 报 `dhtPort 47822 bootstraps 1`；`inboundKnockedAt 0`（确实没人从外面敲过，如实显示）
- **视频通话**：`action=dial&type=2` → A `state 1 kind 2`、B `state 2 kind 2`；接听后双端 `state 3 kind 2 detail 视频通话中`。浏览器实跑 A 5 秒编 76 帧（`encState configured`），B `/api/vframe` 队列 8 帧、NAL 头 `0000000161e0`，B 解码 `decW 640 decH 360`，canvas 像素非黑，截图确认「对方画面 + 右下本地小窗」
- **通讯录备份三态**（最终版）：0 好友 → `{ok:false,empty:true,msg:"还没有好友，暂无可备份的通讯录"}`；已最新 → `{ok:true,already:true,hash:"3680550d…",ts:…}`；改备注后 → `{ok:true,already:false,hash:"90b8adaf…"}` 且 `count 1→2`、`dirty→false`；再点一次 → `already:true`、`count` 不变
- **扫自己的码** → `{ok:false,msg:"这是你自己的码"}`，好友数仍 0；乱串 → `{ok:false,msg:"这不是无聊的码"}`
- **视频帧搬运**：A 推 5 帧 126 B（`0000000161e0` + 填充）→ B `/api/vframe` 取到 5 帧，`w 640 h 360`，b64 解出 126 字节、帧头 `0000000161` 逐字节一致

### 8.1 与真实安卓设备的互通（v0.80，2026-11-29 补测）

上面全是 PC↔PC。这一轮接上真机（Android 15，4G）与模拟器（Android 9，`192.168.2.33`），
和 PC 节点（`192.168.2.130:47821`）做跨端验证：

- **加好友**：模拟器粘贴 PC 的码 → 会话列表出现「用户e194」，「刚刚 · 在线」，标题变「2 位好友已连接」
- **文字（手机→PC）**：`body: hello-from-android-080`
- **文字（PC→手机）**：`你好手机，我是 PC 节点，v0.80 双向互通测试 ✅`，手机端中文与 emoji 正常，PC 侧 `state 2`
- **视频信令**：PC `dial&type=2` → 手机弹「**来电 · 视频**」→ 接听 → 双端 `state 3 kind 2 视频通话中`
- **视频帧（手机→PC）**：`/api/vframe` 收到 8 帧、1280×720，帧头 `0000000161e0`
- **视频帧（PC→手机）**：手机主画面出现 PC 浏览器假摄像头的绿色旋转图案（通话 00:25）

最后一条是这轮最关键的证据：**安卓 MediaCodec 能直接解 PC 端 WebCodecs 编出来的 H.264 Annex-B**，
两端编码格式天然一致，不需要中间转码。在这之前只验过 PC↔PC 和「手机的帧能到 PC」，
`PC → 手机` 这个方向从来没证明过。

## 9. 本轮修掉的缺陷（别再犯）

1. **「发送中」永远不出现**：`Store.messages` 只按 `acked` 判 2/3，`Delivery.stateOf` 从没被调用。
   现在 `SentProbe` 把「写进 socket 的时刻」「此刻是否连着」两个事实注入，四态才完整。
2. **账本被自己抹掉**：`appendEvent` 先 `clear()` 再 `addAll(拷贝)`，拷到空表，整本只剩一条（`height` 恒为 1）。
3. **没公网地址就出不了码**：`publicAddressForQr` 把内网地址全滤掉 → 二维码位显示一句
   「(无公网地址，不能当引导节点)」。同 WiFi 完全能扫，现在退回内网 v4。
4. **二维码写死端口**：`r=` 用 `Wire.PORT`（47821），`--port` 改过端口时对方永远连不上。改用 `node.port()`。
5. **链路本地 v6 冒充公网 v6**：`Net.globalV6` 取第一个 v6（可能是 `fe80::`），写进码里谁也连不上。
6. **`&b=` 指向不存在的 DHT**：PC 端不跑 DHT，却写一个 47822/UDP 出去，扫码方白 ping。
7. **时间显示成「11月21日2025年」**：年份拼在了月日后面。
8. **视频按钮偷偷降级成语音**：点「视频」实际打的是语音电话。现在明说没有。（本轮已真正实现，见第 4 节）
9. **通话浮层状态文案错**：只用「peer 有没有值」判断，拨号中/来电都显示「通话中」。

### 本轮（补齐 5 项）新踩的坑

10. **`publishDir(true)` 在「已经最新」时返回 false**：`shouldPublish` 看到 `dirDirty=false` 就拒绝写，界面当失败。
    现在 `backupDirNow()` 单独一条路：已最新则直接回 `dirHash()` 并带 `already:true`，界面提示「已经是最新的」。
11. **`dirDirty` 期间被链上旧快照覆盖**：刚改的备注会瞬间被冲回。上链期间拒绝 `applySnapshot`。
12. **`addByQr` 先拨号后落表**：拨号成功但好友表还没写，对方回帧时 `friend(id)` 为 null，丢消息。

### 2026-11-29 加「扫本地图片」时踩的坑

13. **深色模式的截图是反色的**：深底浅码直接解必失败（解码器默认不解反相）。两端都补了——
    网页 `jsQR` 传 `inversionAttempts:'attemptBoth'`；安卓第一次解失败后把像素取反再解一次。
    不补这一步，用户「明明有码却识别不了」，而且界面上看不出任何原因。
14. **相册原图会先 OOM，再谈解码**：4000×3000 直接 `getPixels` 要 ~48 MB，低端机当场死。
    安卓先 `inJustDecodeBounds` 探尺寸、按 2 的幂设 `inSampleSize`，`decodeImage` 里再兜底缩到长边 1600；
    网页同样先缩到 1600 再画 canvas。码本身只有几百像素，缩了照样能解。
15. **Photo Picker 给的是 `content://media/picker/...`**，不能用文件路径读，必须走
    `getContentResolver().openInputStream(uri)`；而且它可能从 `clipData` 回来，`data.getData()` 为 null。

### 2026-11-29 加「好友请求要对方确认」时踩的坑（v0.86/v0.87）

16. **`onOnline` 无条件把对端写进好友表**：谁拨到我的地址、报一句 `ONLINE`，就自动成了好友——
    「对方点同意」等于不存在。现在 `ONLINE` / `NICK` 只更新**已确认好友**；陌生人的地址与公钥
    只写进请求表（那是回连他、把答复送出去的唯一线索）。
17. **陌生人能往会话/朋友圈里塞内容**：`MSG`、`MOM` 都只验签、不验关系。同一个「已确认好友」闸
    现在也铺在收消息和收帖子两处（直连与经桥共用同一条 `onMsg`，堵一次两条路都堵住）。
18. **`invite()` 里直接 `readLoop(l)`**：那条连接从此被读线程独占，后面的「等对方答复」永远不执行。
    读循环必须另起线程。
19. **`sendHelloViaBridge` 只挑一台桥**：地址簿里有多台桥时，对方可能只连着其中一台。
    现在并行投给**所有**活着的桥，任一成功即可。
20. **`msg <前缀>` 被判「还不是好友」**：命令行只打 8 位 ID，而好友表存 40 位，`friend()` 精确匹配查不到。
    加了 `friendByPrefix` / `reqByPrefix`（前缀必须唯一，命中两条就返回 null，宁可不发也不发错人）。
21. **第一个参数写错了会静默换身份**：`pcnode.Node --port 47891` 把 `--port` 当短语，直接派生出另一个账号，
    界面上只像「换了个端口」。现在 `main` 见到 `--xxx`（除 `--new`）立刻报错退出。

16. **网页端把「有摄像头」当成进扫码页的前提**：原来 `openScan` 里拿不到 `mediaDevices` 就直接 return，
    等于把「没摄像头但手里有截图」的人挡在门外。现在摄像头打不开只写一句提示，图片入口始终可用。
    必须 `upsert` + `addAddrs` 落盘之后再后台拨号。
13. **视频浮层空白**：`<div id="callVideoWrap" style="display:none;">` 的内联样式压过了 `.on { display:block }`。
    删掉内联 style，一切正常（截图全黑只有按钮就是这个原因）。
14. **视频按钮飘到画面正中**：`#callOverlay.video-on` 下按钮容器没定位。补 `position:absolute; bottom:26px; left:0; right:0`。
15. **`openView`/`closeViews` 的视图列表漏了 `scanView`**：扫码页打开后关不掉，同一份列表两处都要加。
16. **`dirBuf` 按连接分键**：两个连接同时推 `DIR` 会串包。用 `linkKey(link)` 分 `dirExpect`/`dirBuf`。
17. **「没有好友」被当成「已经是最新的」**：`already` 原来用「调用前 `dirDirty == false`」推导，
    全新账号（链上一份都没有、`ts=0`）点「立即备份」会回 `already:true`，界面说「已经是最新的」——
    实际什么都没备份。现在 `already` 必须同时满足 `ok && !wasDirty && tsBefore > 0`，
    另加 `empty` 分支如实说「还没有好友，暂无可备份的通讯录」。
18. **「服务器上跑的是哪一版」根本没法核对**：HI 各版一模一样（能力位从 v0.72 起恒为 `br`），
    只能靠「发个新帧看有没有回」去猜，于是线上桥长期跑着旧 jar 却没人发现。
    现在 `Node` 认只读探针帧 `VER`，回 `VER <构建时间> src-<源码指纹>`；`build.sh` 把它写进
    jar 根目录的 `build-stamp.txt`，启动日志也打印「程序版本」。旧版对这一帧沉默——**沉默即旧版**。
    配套脚本：`probe-bridge.sh`（远程查版本）、`deploy-bridge.sh`（上传+校验+备份+重启+复查）。
18. **扫自己的码会把自己加成好友**：多出一个永远连不上的「自己」，还会被 DirBox 加密写进链上，
    每台设备都跟着多一条垃圾记录。`addByQr` 现在先比对 `myId`，命中就回「这是你自己的码」（`ok:false`）。
    > 注：安卓端 `Comm.invite` 从 v0.15 起就有 `INV_SELF` 这条保护，是 PC 端移植时漏掉的，不是安卓的缺陷。
19. **「取回 0 人」的四种原因被说成同一句**：`applySnapshot` 返回 0 有四种原因
    （链上没副本 / 链上更旧 / 就是同一份 / 本机有未发布改动），界面一律说「链上没有更新的」。
    最后那种**正好说反**：链上确实更新，是本机挡住了，用户该做的是「先把改动写上去再取回」。
    现在 `Store.dirSkip()` 记录具体原因，`/api/dir?op=restore` 用 `reason` 字段如实回。
    **安卓端 `pullDir` 有同一个缺陷，已同步修（v0.79）**：`MsgStore.dirSkip()` + `Comm.lastDirSkip()`。
20. **`already` 不能用「调用前是否 dirty」推导**：从旧版本升级上来的用户 `dirTs=0`、不 dirty，
    但链上确实需要补写一份，会被误报成「已经是最新的」。现在只看「返回的 hash 与操作前是否相同」——
    没变才是 already。

### 2026-11-29 视频通话「对方画面全黑」的根因（v0.89）

真机 → 模拟器打视频，模拟器那端主画面全黑，两端日志都"正常"：模拟器 `收到 780 帧`、真机 `收到 690 帧`。
真正的原因是**画布的装配顺序**，与网络无关。

1. **`surfaceDestroyed` 无条件清空 `decoderSurface`**：通话界面被重建时，新 `SurfaceView` 的
   `surfaceCreated` 先到、旧界面的 `surfaceDestroyed` 后到（异步）。迟到的 destroy 把刚接上的新
   Surface 抹成 `null`，之后 `feedDecoder` 开头的 `if (decoderSurface == null) return;` 把每一帧都丢掉——
   **"收到 N 帧"照样涨，屏幕上永远黑**。现在每次 `attachRemote` 取一个代次号，只认最新那次装配的回调。
2. **解码器在 `configure()` 时就把输出目标记死**：即使字段重新指向新 Surface，解码器仍往已销毁的旧画布画。
   换画布改走 `setOutputSurface()`（API 23+），失败才释放重建。
3. **四处空 `catch (Exception e) {}`**：输入缓冲装不下关键帧（300KB 很常见）、解码器打不开，全被静默吞掉——
   这才是"黑屏却查不出原因"的直接原因。现在都记日志（`[视频]` 前缀），并每 30 帧打一行
   「收到 N 帧 / 渲染 M 帧 / 丢序号 K / 尺寸」。
4. **跨通话帧序号没复位**：`lastRcvSeq` 是静态变量，第二通对方从 0 重新编号，这边把每一帧都判成
   "落后、重复"全丢——整场黑屏而字节数完全正常。现在开通话时连同一组计数器一起清零。
5. **自愈**：喂满 60 帧、这个解码器实例一帧都没出过，就释放重建（从下一个关键帧接上），
   而不是黑到底。

实测对比（模拟器看真机画面，同一台机器同一通电话的时长）：

| | 收到帧 | 渲染帧 |
|---|---|---|
| 修复前 v0.88 | 780 | **0** |
| 修复后 v0.89 | 690 | **687** |

**诊断口诀：「收到帧在涨、渲染帧是 0」= 画布或解码器的问题，不是网络问题。**
以后遇到黑屏先看这一行，别去查带宽和打洞。

### 2026-11-29 视频通话修复同步到 PC 端（v0.96 同一轮）

安卓端这一轮踩的坑，PC 端（浏览器 WebCodecs 编码 + Java 搬字节）**全都同源**，已一并修掉：

| 问题 | 安卓端 | PC 端 |
|---|---|---|
| 码率一刀切 600 kbps | `videoBitrateFor(w,h)` | `videoBitrateFor()`：360p/480p→1.2M，540p→2M，720p→2.5M |
| 关键帧间隔过长 | `I_FRAME_INTERVAL=1` | 每 15 帧（15fps → 1 秒）强一个关键帧（原 30 帧 / 2 秒） |
| 尺寸写死 640×360 | 编码尺寸与预览解耦 | 用摄像头 `getSettings()` 的实际宽高，>960 先减半，`/api/vframe?w=&h=` 报真实值 |
| 关键帧不带参数集 | 自己拼 csd 到每个 IDR 前 | 缓存首块里的 SPS/PPS（`extractParams`），之后每个 key chunk 缺 SPS 就前置 |
| 关键帧判据只看第一个 NAL | 扫 128 字节找 5/7 | `nalTypes()` 扫完整块（只看第一个会在带 AUD/SEI 时误判，整场黑屏） |
| 死等关键帧 | 等 45 帧后放行 | 等 45 帧后放行（`vid.waitKey`） |
| 跨通话残留 | `lastRcvSeq` 每通复位 | `VFrame.stamp = Call.startedAt()`，取帧时清掉上一通的帧（第二通不再闪回上一通画面） |
| 无诊断 | `[视频]` 每 30 帧一行 | 收发都记首帧头 16 字节 + 每 30 帧一行（`→ 视频已发 N 帧` / `⇐ 视频已收 N 帧`） |

另外把编码档位也跟着尺寸走（`avcCodecFor`）：640×480 → Level 3.0，540p → 3.1，720p → 3.2。
写死 3.0 却编 960×540 时，部分解码器会以「level 不够」直接拒解。

**PC 端没有 MediaCodec，所以「编码器不认 `KEY_PREPEND_HEADER_TO_SYNC_FRAMES`」「`INFO_OUTPUT_FORMAT_CHANGED` 是 -2 被 `<0` 提前 break 掉」这两条不适用**，
但「每个关键帧都要带 SPS/PPS」「关键帧判据要扫完整块」「等关键帧必须有超时」是跨端通用的。

