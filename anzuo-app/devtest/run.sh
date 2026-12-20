#!/usr/bin/env bash
# 桌面单测：账本协议、二维码、事件投影、通信链路、签名、存储、分块媒体。
# 不需要设备，也不需要 Gradle —— 只用 JDK 与 build-tools 里的 android.jar。
set -e
ROOT="$(cd "$(dirname "$0")/../.." && (pwd -W 2>/dev/null || pwd))"
APP="$ROOT/anzuo-app"
LIB="$ROOT/lib"
JAVA="${JAVA:-${JAVA_HOME:-$ROOT/tools/jdk}}"
SDK="${ANDROID_SDK:-$ROOT/tools/sdk}"
PLAT="$SDK/platforms/android-33"
CP="$PLAT/android.jar;$LIB/zxing-core-3.5.3.jar;$LIB/json-20240303.jar"

[ -f "$JAVA/bin/javac.exe" ] || { echo "找不到 JDK 17：请设置 JAVA_HOME（或把 JDK 放到 tools/jdk）"; exit 1; }
[ -f "$PLAT/android.jar" ] || { echo "找不到 Android SDK platform 33：请设置 ANDROID_SDK（或把 SDK 放到 tools/sdk）"; exit 1; }

cd "$APP"
rm -rf devtest/out
mkdir -p devtest/out

SRC="src/com/anzuo/app/Wire.java src/com/anzuo/app/Net.java src/com/anzuo/app/Qr.java \
src/com/anzuo/app/UI.java src/com/anzuo/app/Model.java src/com/anzuo/app/Data.java \
src/com/anzuo/app/Ledger.java src/com/anzuo/app/Base64.java src/com/anzuo/app/Crypto.java \
src/com/anzuo/app/Chat.java src/com/anzuo/app/MsgStore.java src/com/anzuo/app/Media.java \
src/com/anzuo/app/Delivery.java src/com/anzuo/app/JoinDiag.java \
src/com/anzuo/app/Pending.java src/com/anzuo/app/CodeInfo.java src/com/anzuo/app/Env.java \
src/com/anzuo/app/Emoji.java src/com/anzuo/app/Tune.java src/com/anzuo/app/Traffic.java \
src/com/anzuo/app/DirBox.java src/com/anzuo/app/Store.java src/com/anzuo/app/Avatar.java \
src/com/anzuo/app/Bencode.java src/com/anzuo/app/Dht.java src/com/anzuo/app/Nat.java \
src/com/anzuo/app/NatProbe.java src/com/anzuo/app/CallLog.java src/com/anzuo/app/Dial.java"

echo "== 编译 stub =="
# android.jar 里的每个方法都是 `throw new RuntimeException("Stub!")`。
# 被测代码只要出现一句 android.util.Log.i，整套单测就崩在那里。
# 所以先编一个真的 Log 桩，并让它在 classpath 里排在 android.jar 之前。
if ! "$JAVA/bin/javac.exe" -nowarn -encoding UTF-8 -d devtest/out \
    devtest/stub/android/util/Log.java devtest/stub/android/os/Looper.java; then
  echo "!! stub 编译失败"; exit 1
fi

echo "== 编译被测代码 =="
# 不能写成 `| grep -v 注 || true`：管道会把 javac 的退出码吃掉，编译错误变成静默通过
if ! "$JAVA/bin/javac.exe" -nowarn -encoding UTF-8 -cp "devtest/out;$CP" -d devtest/out $SRC \
  devtest/NetTest.java devtest/QrTest.java devtest/LedgerTest.java \
  devtest/ChatTest.java devtest/ImTest.java devtest/DeliveryTest.java \
  devtest/JoinDiagTest.java devtest/CodeCardTest.java devtest/EmojiTest.java devtest/AliasTest.java devtest/TrafficTest.java devtest/PhraseTest.java devtest/RestoreTest.java devtest/DirTest.java devtest/MediaProgressTest.java devtest/AvatarTest.java devtest/AlbumTest.java devtest/AddrTest.java devtest/DhtTest.java devtest/NatProbeTest.java devtest/CallLogTest.java devtest/DialTest.java devtest/HardeningTest.java 2> devtest/javac.log; then
  echo "!! 编译失败："
  cat devtest/javac.log
  exit 1
fi

echo "== 账本协议 =="
"$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "devtest/out;$CP" NetTest
echo "== 二维码 =="
"$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "devtest/out;$CP" QrTest
echo "== 事件投影 =="
"$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "devtest/out;$CP" LedgerTest
echo "== 通信层（签名/存储/媒体） =="
"$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "devtest/out;$CP" ChatTest
echo "== 通信链路（真 socket） =="
"$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "devtest/out;$CP" ImTest
echo "== 送达确认与在线检测 =="
"$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "devtest/out;$CP" DeliveryTest
echo "== 入链失败分诊 =="
"$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "devtest/out;$CP" JoinDiagTest
echo "== 码里装了什么 + 待加好友 =="
"$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "devtest/out;$CP" CodeCardTest
echo "== 表情与铃声 =="
"$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "devtest/out;$CP" EmojiTest
echo "== 好友表收敛 =="
"$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "devtest/out;$CP" AliasTest
echo "== 入站流量台账 =="
"$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "devtest/out;$CP" TrafficTest
echo "== 短语即身份 =="
"$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "devtest/out;$CP" PhraseTest
echo "== 从好友那里取回 =="
"$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "devtest/out;$CP" RestoreTest
echo "== 通讯录上链 =="
"$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "devtest/out;$CP" DirTest
echo "== 媒体进度分母 =="
"$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "devtest/out;$CP" MediaProgressTest
echo "== 头像：签名与版本 =="
"$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "devtest/out;$CP" AvatarTest
echo "== 朋友圈多图 =="
"$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "devtest/out;$CP" AlbumTest
echo "== 多地址候选 =="
"$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "devtest/out;$CP" AddrTest
echo "== 去中心化地址簿（DHT） =="
"$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "devtest/out;$CP" DhtTest
echo "== 入站自检（IPv6/公网可达） =="
"$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "devtest/out;$CP" NatProbeTest
echo "== 通话记录（开始时间与时长） =="
"$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "devtest/out;$CP" CallLogTest
echo "== 拨号候选排序（v6 优先与自愈） =="
"$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "devtest/out;$CP" DialTest
echo "== 安全加固（hash/上限/日志/快照） =="
"$JAVA/bin/java.exe" -Dfile.encoding=UTF-8 -cp "devtest/out;$CP" HardeningTest
