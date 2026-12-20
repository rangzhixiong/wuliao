#!/usr/bin/env bash
# 构建「无聊」v1.05
#   v1.05 全项目安全审查后的第一批修复，条条都是「有人发个包就出事」的口子：
#         ① GETF/FIL 的 hash 不校验（Media.file/part 直接把对端给的串当文件名）
#            → GETF\t../../etc/passwd 能把本机任意文件当媒体读走。现在只认
#            32 位小写 hex，非法 hash 一律 null/拒绝。
#         ② Bencode 不设防：对端说「这串 2GB」就真 new byte[2GB]（OOM 是 Error，
#            外面 catch(Exception) 接不住），或 5000 层嵌套打穿栈。现在单串 ≤256KB
#            且不许超过剩余输入、嵌套 ≤8 层。readLine 同理加 2MB 行上限。
#         ③ MsgStore.list() 返回缓存 ArrayList 本体，append 在锁内 add →
#            界面遍历途中 CME 崩主线程。现在返回快照。
#         ④ 日志不许再打消息正文：桥的日志谁登服务器谁都能读，签名挡不住
#            「被看见」。Chat.logPreview 只报类型与长度。
#         ⑤ 「退出并清除本机数据」加二次确认：这一下删的是账号本身。
#         ⑥ 通话的播放线程阻塞在 queue.take()，收尾只置 running=false 唤不醒它
#            → 一通一个线程永久累积、还会和下一通抢同一个音频队列。现在 interrupt。
#         ⑦ Comm 的 links 读方锁 links、写方（register/unregister）锁 this
#            → 两个监视器同时摸同一个 HashMap，并发下会写坏哈希表。统一锁 links。
#         ⑧ MsgStore.rewrite 写失败仍把半截文件转正（磁盘满时丢数据）。现在写完整才转正。
#   v1.04 两件事，都是「界面不许撒谎」：
#         ① 入站自检原来把「回显」当成了入站证据：probeInbound 拿到「别人看到的
#            我的地址:端口」就把状态顶成「入站可达」，可那个端口是本次探测的临时
#            端口（截图里显示成 …fd3e:38365），探测完就关了；而且那是我们发出去
#            的包的应答，任何状态防火墙都会放行。现在「入站可达」只认一件事：
#            来自公网的外部节点主动 ping 到我的 47822。回显降级为「你出得去」。
#            新增「请别的节点敲我一次」：请它照我的公网地址真发一个包过来，
#            这才是入站证据（协议加了 knock 查询，对端旧版本会忽略）。
#            顺带：局域网来源的 ping 不再计入（那是局域网通，不是光猫放行）。
#         ② 拨号候选把全局 v6 提到公网 v4 前面：蜂窝网里手机只有 CGNAT 的
#            10.x，根本没有公网 v4，试那些旧映射纯属白等 3.5 秒。v6 若刚失败
#            过（有地址没路由）就 10 分钟内退回旧顺序，成功一次立刻恢复。
#            100.64/10 也不再当公网 v4（CGNAT 只能出不能进）。
#   v1.03 拨号超时后自动退回聊天页。界面判断「通话结束」靠的是 onChange 里
#         busy 从 true→false 的下降沿，而拨号这一步从不 fire，wasCallBusy 一直是
#         false —— 于是超时显示「对方无应答」却停在通话页，还得再点一次挂断。
#         现在 dial() 立刻 notifyCall 一次。
#   v1.02
#   v1.02 拨号超时（安卓端原来根本没有）：对方不在线时 CALL 帧经桥发出去是"成功"的，
#         桥只回一个 NO_PEER，本端就一直停在「正在呼叫」——实测 2 分钟还在转圈，
#         只能手动挂断。现在呼出与响铃统一 60 秒收尾（与 PC 端同参），并带代次守卫，
#         防止上一通的超时线程把下一通正在响铃的电话挂掉。
#   v1.01
#   v1.01 没接通的通话也留一行：「视频通话 · 21:47 未接通 / 未接来电 / 已拒绝 / 已取消」。
#         原来只在真正通过话（ACTIVE）时才写记录，点了视频没人接就什么痕迹都不留，
#         过一会儿分不清「我拨过没有、对方是不是没接」。
#   v1.00 通话记录：正文带上这一通自己的开始时刻（「视频通话 · 14:32 开始 · 时长 00:42」）。
#         原来正文只有时长，时间只能靠聊天框的分隔条；而分隔条 5 分钟才插一条，
#         连续几通电话就会共用第一个分隔条的时间，看着像「只记了第一次的开始时间」。
#         顺带：Call.end 加了重入闸（三处线程同时收尾会写出两条一模一样的记录）；
#         超过 1 小时的时长显示成 h:mm:ss；历史旧记录在渲染时倒推补出开始时刻。
#   v0.97 好友表三处修正（都是桌面单测跑通之后才看得见的）：
#   v0.97 好友表三处修正（都是桌面单测跑通之后才看得见的）：
#         a) collapse() 选主记录改成「有公钥的一方优先」。原来按 lastSeen 选，
#            扫码留下的占位记录（pub 为空、名字是 ID 片段「用户ffee」）会盖掉真名，
#            表现是「刚加的好友名字突然变成一串代号」。
#         b) collapse() 第二轮加「吸收方」：有公钥的记录先登记地址、不参与合并，
#            空公钥的占位记录则可以并进它。此前空公钥那条永远无处可去，
#            通讯录里会多出一个同名、且永远收不到消息的对话框。
#         c) repairIdentity() 加 Crypto.realPub() 门禁：公钥解不成真 EC 公钥时
#            不再据此拆记录——idFromPub 对任何字节都能算出一个像 ID 的哈希，
#            拿它当身份去改写通讯录等于把好数据改坏。
#   v0.85 扫码加好友多了一条「从相册选一张二维码图片」的路（相机对不上焦/反光/对方只能截图时用）。
#         图片走同一个 zxing 解码器：新增 Qr.decodeImage(Bitmap)，大图先按长边 1600 缩、读图时
#         按 2 的幂 inSampleSize 采样——否则相册原图 48 MB 在低端机上先 OOM 再谈解码。
#   v0.84 消息气泡下的状态行被气泡宽度裁掉半个字（「04:27 · 对方不在线」→「04:27 · 对」）。
#         前两版都没修对：setHorizontallyScrolling 只管 TextView 自己怎么量，
#         col.setMinimumWidth 量出来偏小（需求 342 只给到 229）。最终把状态行移出
#         气泡那一列、单独占一行，宽度就是整行宽。
#   v0.81 会话页不再无条件显示「诊断」块（原来每个会话顶部常驻半屏内部路径）。
#   v0.80 点「从链上再取一次」画面变成欢迎页：pullDir 里写的 go("contacts") 不在
#         show() 的页面名映射表里（通讯录是 home + tab=1），掉进兜底 else 渲染了欢迎页。
#         改成 goTab(1)，并把 show() 兜底改成「有账号回首页 + 打日志」。
#   v0.79 从链上取回通讯录时，把「为什么没取回」的四种原因如实说清。
#   v0.71 协议瘦身：二进制帧通道 @AUD/@VFR（走 HELLO/HI 的 cap 协商，老版本自动退回文本帧）；
#         语音改 G.711 μ-law，128→64 kbps；音视频分队列发送，视频卡顿不再拖住音频。
set -e
ROOT="$(cd "$(dirname "$0")/.." && (pwd -W 2>/dev/null || pwd))"
APP="$ROOT/anzuo-app"
JAVA="${JAVA:-${JAVA_HOME:-$ROOT/tools/jdk}}"
SDK="${ANDROID_SDK:-$ROOT/tools/sdk}"
BT="$SDK/build-tools/33.0.2"
PLAT="$SDK/platforms/android-33"
LIB="$ROOT/lib"
ZXING="$LIB/zxing-core-3.5.3.jar"
# 本机自签名用的 keystore 口令（可用环境变量 KS_PASS 覆盖；不要把正式密钥提交进仓库）
KS_PASS="${KS_PASS:-wuliao-dev}"

[ -f "$JAVA/bin/javac.exe" ] || { echo "找不到 JDK 17：请设置 JAVA_HOME（或把 JDK 放到 tools/jdk）"; exit 1; }
[ -f "$BT/aapt2.exe" ] || { echo "找不到 Android SDK build-tools 33.0.2：请设置 ANDROID_SDK（或把 SDK 放到 tools/sdk）"; exit 1; }

cd "$APP"
rm -rf build
mkdir -p build/gen build/classes build/dex

echo "[1/7] aapt2 compile"
"$BT/aapt2.exe" compile --dir res -o build/res.zip

echo "[2/7] aapt2 link"
"$BT/aapt2.exe" link -o build/base.apk \
  -I "$PLAT/android.jar" \
  --manifest AndroidManifest.xml \
  -R build/res.zip \
  -A assets \
  --java build/gen \
  --min-sdk-version 24 --target-sdk-version 33 \
  --auto-add-overlay

echo "[3/7] javac"
SRC=$(find src build/gen -name "*.java" | tr '\n' ' ')
if ! "$JAVA/bin/javac.exe" -nowarn -encoding UTF-8 -source 8 -target 8 \
  -bootclasspath "$PLAT/android.jar" -classpath "$PLAT/android.jar;$ZXING" \
  -d build/classes $SRC > build/javac.log 2>&1; then
  echo "!! javac 失败："
  cat build/javac.log
  exit 1
fi
grep -c "" build/javac.log >/dev/null 2>&1 && echo "    javac 警告 $(grep -c "注:" build/javac.log || echo 0) 条"

echo "[4/7] d8"
# d8.bat 如果看到 JAVA_HOME 指向 JDK17 会因 -Djava.ext.dirs 报错；这里清空 JAVA_HOME，
# 让它退回 PATH 上的 java（本机是 Java 8）。
# 不能把所有 .class 直接摊在命令行上：Windows 的命令行上限是 32KB，
# 类一多就会报「参数太长」，而 d8.bat 还会返回 0 —— 于是静默产出一个旧包。
# 先打成 jar 再交给 d8，命令行就只有一个文件名。
"$JAVA/bin/jar.exe" cf build/classes.jar -C build/classes .
rm -rf build/dex && mkdir -p build/dex
JAVA_HOME= "$BT/d8.bat" --lib "$PLAT/android.jar" --min-api 24 --output build/dex \
  build/classes.jar "$ZXING"
if [ ! -f build/dex/classes.dex ]; then
  echo "!! d8 没有产出 classes.dex，构建中止"
  exit 1
fi

echo "[5/7] 打包 classes.dex"
cp build/base.apk build/app.apk
"$JAVA/bin/jar.exe" uf "$APP/build/app.apk" -C "$APP/build/dex" classes.dex

echo "[6/7] zipalign"
"$BT/zipalign.exe" -f -p 4 build/app.apk build/app-aligned.apk

echo "[7/7] 签名"
# keystore 必须放在 build/ 之外：构建第一步就 rm -rf build，
# 放在里面等于每次构建都换一把密钥，装过旧版的手机就只能卸载重装。
# 口令走环境变量 KS_PASS（默认 wuliao-dev）——这把 key 只用于自签分发，不进任何商店。
# 公开仓库不要提交 anzuo.keystore（已经在 .gitignore 里）。
if [ ! -f anzuo.keystore ]; then
  echo "    没有 anzuo.keystore，生成一把新的（此后所有版本都用它）"
  "$JAVA/bin/keytool.exe" -genkeypair -keystore anzuo.keystore -alias anzuo \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storetype PKCS12 -storepass "$KS_PASS" -keypass "$KS_PASS" \
    -dname "CN=Wuliao, OU=Prototype, O=Wuliao, L=Beijing, C=CN" >/dev/null 2>&1
fi
# apksigner.bat 会用系统自带的 Java 8，读不了 JDK17 生成的 PKCS12，所以直接用 JDK17 跑它的 jar
"$JAVA/bin/java.exe" -jar "$BT/lib/apksigner.jar" sign \
  --ks anzuo.keystore --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
  --v1-signing-enabled true --v2-signing-enabled true \
  --out "anzuo-v1.05.apk" build/app-aligned.apk

echo "[校验] 签名指纹（必须与上一版一致，否则无法覆盖安装）"
"$JAVA/bin/java.exe" -jar "$BT/lib/apksigner.jar" verify --print-certs anzuo-v1.05.apk \
  | grep -i "SHA-256 digest" | head -1

ls -la anzuo-v1.05.apk
