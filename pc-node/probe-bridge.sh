#!/usr/bin/env bash
# 探测「对面那台机器跑的是哪一版 pc-node」。
#
#   bash probe-bridge.sh                       # 探阿里云桥
#   bash probe-bridge.sh 192.168.2.130 47821   # 探本机/别的节点
#
# 原理：新版 Node 认 `VER` 帧，回 "VER <构建戳>"；老版把这帧当未知帧丢掉，
# 一声不响——所以「没有任何回应」本身就是「这是旧版」的证据。
# 再补一个 `DG 0`（TAB 分隔）：新版会回 DGN/DIR（通讯录上链），老版同样沉默。
set -e
cd "$(dirname "$0")"
JAVA="${JAVA:-${JAVA_HOME:-../tools/jdk}}"
HOST="${1:-${HOST:?用法：bash probe-bridge.sh <host> [port]，或 HOST=<host> bash probe-bridge.sh}}"
PORT="${2:-47821}"
OUT="build/probe"
mkdir -p "$OUT"
"$JAVA/bin/javac" -encoding UTF-8 -cp pc-node.jar -d "$OUT" test/VerProbe.java
"$JAVA/bin/java" -Dfile.encoding=UTF-8 -cp "pc-node.jar;$OUT" VerProbe "$HOST" "$PORT"
