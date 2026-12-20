#!/usr/bin/env bash
# 把当前 pc-node.jar 更新到公网桥（服务器）并重启，最后自动探测版本。
# 用法（HOST 必填，其余都有默认值）：
#   HOST=203.0.113.10 bash deploy-bridge.sh                 # 沿用服务器上 .pcnode-data/phrase.txt → 桥账号不变（推荐）
#   bash deploy-bridge.sh "六个 词 的 新 短语 x"   # 换身份 → 桥 ID 会变，所有设备要删掉旧桥重新扫码
#   bash deploy-bridge.sh --new           # 服务器上没短语时随机生成（已存在则沿用，不会偷偷换身份）
#   DHTPORT=47823 bash deploy-bridge.sh   # 同一台机器跑第二个桥时必须换 DHT 端口
#
# 短语的三条硬规矩（都踩过坑，别回退）：
#   ① **不写进本脚本**。短语 = 桥的私钥，仓库里出现过一次就等于公开过一次。
#      首次部署显式传参，之后它存在服务器 .pcnode-data/phrase.txt（chmod 600），
#      重启/再部署都沿用，不再需要传。
#   ② **不进 java 命令行**。`java ... pcnode.Node "$PHRASE"` 会被服务器上任何用户
#      `ps` 看到。现在短语走 ssh 的 stdin（不是 argv），进程参数里只有 --new。
#   ③ 传给远程脚本也**不能**放 ssh 的参数表里：ssh 客户端拼命令只用空格连接不加引号，
#      6 个词会被拆成 6 个参数（踩过：$3 只剩 "bridge"，身份错、网页端口错、日志还看不出来）。
#      所以它作为脚本正文的首行赋值走 stdin。
#
# 前提：
#   1. 先跑过 build.sh（本目录应有 pc-node.jar）
#   2. 本机能 ssh 到服务器。**这台服务器关了口令登录，只认公钥**：
#      把 ~/.ssh/wuliao_bridge.pub 的内容粘到服务器 ~/.ssh/authorized_keys 里一次即可。
#   3. 服务器上的工作目录里必须有 .pcnode-data（好友表 + 账本都在里面），否则桥会从空开始
set -e
HOST="${HOST:?请设置 HOST=<你的服务器公网地址>，例如 HOST=203.0.113.10 bash deploy-bridge.sh}"
SSHUSER="${SSHUSER:-ubuntu}"
RDIR="${RDIR:-/home/$SSHUSER}"
IDENTITY="${IDENTITY:-$HOME/.ssh/wuliao_bridge}"
# 短语只从参数来，默认为空 = 用服务器上已存的那份。绝不在这里写死默认值
# （写在脚本里 = 随仓库公开：谁读到仓库谁就能冒充这座桥）。
PHRASE="${1:-}"
NAME="${NAME:-wuliao-bridge}"
PUBLIC_IP="${PUBLIC_IP:-$HOST}"
# 网页界面端口。留空 = 不启网页（只跑命令行），日常部署**不该**留空：
# 漏了它，桥的消息/中继都正常，网页却打不开，而且日志里看不出异常。
WEBPORT="${WEBPORT:-8080}"
# DHT 的 UDP 端口。留空 = 47822（默认）。同一台机器跑第二个桥必须换，
# 否则两个进程抢同一个 UDP 端口，DHT 会静默时好时坏。
DHTPORT="${DHTPORT:-}"

SSH_OPTS=(-o StrictHostKeyChecking=accept-new -o ConnectTimeout=10)
[ -f "$IDENTITY" ] && SSH_OPTS+=(-i "$IDENTITY" -o IdentitiesOnly=yes)

cd "$(dirname "$0")"
[ -f pc-node.jar ] || { echo "没有 pc-node.jar，先跑 bash build.sh" >&2; exit 1; }

LOCAL_SHA=$(sha256sum pc-node.jar | cut -d' ' -f1)
LOCAL_SIZE=$(wc -c < pc-node.jar | tr -d ' ')
echo "本地 jar : $LOCAL_SIZE B  sha256=$LOCAL_SHA"

# 短语走 stdin（脚本正文的首行赋值），不进 ssh 参数表、不进 java 参数表。
# --new 时留空：让服务器自己决定（有 phrase.txt 就沿用，没有才生成）。
if [ "$PHRASE" = "--new" ]; then
  PHRASE_B64=""
else
  PHRASE_B64=$(printf '%s' "$PHRASE" | base64 | tr -d '\n')
fi

echo
echo "[1/3] 上传 → $SSHUSER@$HOST:$RDIR/pc-node.jar.upload"
scp "${SSH_OPTS[@]}" pc-node.jar "$SSHUSER@$HOST:$RDIR/pc-node.jar.upload"

echo
echo "[2/3] 校验 / 备份 / 重启"
{
  printf 'PB64=%s\n' "$PHRASE_B64"
  cat <<'REMOTE'
set -e
RDIR="$1"; WANT="$2"; NAME="$3"; PUB="$4"; WEB="$5"; DHT="$6"; RUSER=$(id -un); JBIN=$(command -v java || echo /usr/bin/java)
echo "短语来源：$([ -n "$PB64" ] && echo '本次传入' || echo '服务器上已存 / 待生成')（进程参数里不出现短语）"
cd "$RDIR"
if [ -n "$PB64" ]; then
  PHRASE=$(printf '%s' "$PB64" | base64 -d)
  echo "短语校验：$(printf '%s' "$PHRASE" | wc -w) 词（应为 6；不等于 6 说明传参又被空格拆了）"
  mkdir -p .pcnode-data
  printf '%s' "$PHRASE" > .pcnode-data/phrase.txt
  chmod 600 .pcnode-data/phrase.txt
elif [ -f .pcnode-data/phrase.txt ]; then
  echo "沿用服务器上已存的短语（.pcnode-data/phrase.txt），桥身份不变"
else
  echo "!! 没有短语可启动：既没传参数，服务器上也没有 .pcnode-data/phrase.txt" >&2
  echo "   首次部署请显式传：bash deploy-bridge.sh \"六个 词 的 新 短语 x\"" >&2
  echo "   （--new 只在确认要新身份时用；它不会覆盖已有的 phrase.txt）" >&2
  exit 1
fi
GOT=$(sha256sum pc-node.jar.upload | cut -d' ' -f1)
if [ "$GOT" != "$WANT" ]; then
  echo "!! 上传校验失败：服务器 $GOT ≠ 本地 $WANT（传坏了，旧进程没动）" >&2
  exit 1
fi
echo "上传校验 OK：$GOT"
if [ -d .pcnode-data ]; then
  echo "数据目录：$(pwd)/.pcnode-data（好友表/账本会沿用）"
else
  echo "!! 警告：$(pwd)/.pcnode-data 不存在 —— 换个目录启动会丢好友表，先确认再继续" >&2
fi
if [ -f pc-node.jar ]; then
  BAK="pc-node.jar.$(date +%Y%m%d-%H%M).bak"
  cp -f pc-node.jar "$BAK"
  echo "旧 jar 已备份：$BAK"
fi
# [p] 是防自杀：裸 'pcnode.Node' 会匹配到含这串字的当前命令行，pkill 把自己杀了
# —— 这只是没有 systemd 的机器上的兜底路径。有 systemd 一律走服务（见下）。
mv -f pc-node.jar.upload pc-node.jar
WEBARG=""
if [ -n "$WEB" ] && [ "$WEB" != "0" ]; then WEBARG="--web $WEB"; fi
DHTARG=""
if [ -n "$DHT" ]; then DHTARG="--dht-port $DHT"; fi
if command -v systemctl >/dev/null 2>&1 && sudo -n true 2>/dev/null \
        && [ -f /etc/systemd/system/anzuo-bridge.service ]; then
  echo "用 systemd 托管重启（anzuo-bridge.service）—— 顺手把单元参数也刷新"
  # 单元每次部署重写，参数永不漂移。身份一律 --new（读 .pcnode-data/phrase.txt），
  # 这样单元文件里永远不出现短语，ps 里也看不到。
  # （踩过：pkill 杀掉服务进程后，systemd Restart=always 会用单元里的**旧参数**
  #   5 秒后拉起第二个桥 —— 两个进程抢 47821，输的那个还在用另一串短语 = 另一个身份。）
  sudo tee /etc/systemd/system/anzuo-bridge.service >/dev/null <<UNIT
[Unit]
Description=Anzuo bridge (pc-node relay)
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=$RUSER
WorkingDirectory=$RDIR
ExecStart=$JBIN -Dfile.encoding=UTF-8 -cp pc-node.jar pcnode.Node --new --name "$NAME" --public "$PUB" --relay $WEBARG $DHTARG
Restart=always
RestartSec=5

[Install]
WantedBy=multi-user.target
UNIT
  sudo systemctl daemon-reload
  sudo systemctl restart anzuo-bridge.service
else
  echo "没有可用的 systemd（或无 sudo），退回 pkill + nohup"
  pkill -f '[p]cnode.Node' || true
  sleep 1
  # --new 而不是 "$PHRASE"：短语在 .pcnode-data/phrase.txt 里（Node 启动时自己读），
  # 命令行上不出现，服务器上任何用户 ps 都看不到。
  setsid nohup java -Dfile.encoding=UTF-8 -cp pc-node.jar pcnode.Node \
      --new --name "$NAME" --public "$PUB" --relay $WEBARG $DHTARG \
      </dev/null >> bridge.log 2>&1 &
fi
sleep 3
echo "--- 端口 ---"
ss -lntup 2>/dev/null | grep -E '47821|47822|47823|'"${WEB:-8080}" || echo "(47821 没在监听，看下面日志)"
echo "--- 日志尾 ---"
tail -n 25 bridge.log
REMOTE
} | ssh "${SSH_OPTS[@]}" "$SSHUSER@$HOST" bash -s -- \
    "$RDIR" "$LOCAL_SHA" "$NAME" "$PUBLIC_IP" "$WEBPORT" "$DHTPORT"

echo
echo "[3/3] 外网探测版本（应看到 VER 一行）"
bash probe-bridge.sh "$HOST" 47821
