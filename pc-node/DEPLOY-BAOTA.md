# 用宝塔面板更新公网桥（pc-node.jar）

> 适用：云服务器（示例地址 `203.0.113.10`），面板为宝塔 Linux 面板。
> 目标：把线上桥从旧 jar 换成本次构建，**不换短语、不换工作目录**，所有设备无感。

本次要部署的包：

| 项 | 值 |
|---|---|
| 文件 | `pc-node.jar`（本机 `pc-node/` 目录下） |
| 大小 | 910,777 B |
| sha256 | `4b0025f847ac2716eb778564bdf40341afab2732763d2a25bce7879cd9bcefa3` |
| 构建戳 | `2026-11-29 09:25 src-22c1f3c1`（启动日志「程序版本」那行） |

判定标准：部署后从外网探针必须能读到 `VER 2026-11-29 09:25 src-22c1f3c1`。
旧版对这帧**一声不响**，所以「没回应」= 没更新成功。

---

## 0. 先确认现在跑的是什么、在哪跑

宝塔左侧「终端」（或右上角 `>_`），粘：

```bash
PID=$(pgrep -f 'pcnode.Node' | head -1)
echo "PID=$PID"
[ -n "$PID" ] && { ls -l /proc/$PID/cwd; tr '\0' ' ' < /proc/$PID/cmdline; echo; }
java -version 2>&1 | head -3
```

要看的三件事：

1. **工作目录**（`cwd` 指向的路径，通常是 `/home/ubuntu`）——新 jar 必须放这里，
   因为程序用相对路径 `.pcnode-data` 存好友表和账本。换目录 = 桥变成新机器，跟所有人失联。
2. **启动参数**里有 `--public <公网IP> --relay`；短语存在 `.pcnode-data/phrase.txt`，不在命令行里。
3. **java 版本**要 17 及以上（本包用 JDK 17 编译）。

---

## 1. 上传新 jar（宝塔「文件」）

1. 左侧「文件」→ 顶部路径框输入第 0 步看到的目录（如 `/home/ubuntu`）→ 回车。
2. 点「上传」→ 选本机的 `pc-node.jar` → 确认。
3. 上传完**不要直接覆盖正在用的那个**：右键刚上传的文件 →「重命名」→ 改成 `pc-node.jar.new`。

> 直接覆盖 `pc-node.jar` 也能跑（正在运行的进程已经把 jar 读进内存了），
> 但一旦新包有问题就没法秒回滚，所以先留 `.new` 这一步。

---

## 2. 校验 / 停旧 / 换新 / 启动（一段粘完）

在「终端」里整段粘（**先删掉第 0 步的临时变量也没关系，这段自己找目录**）：

```bash
DIR=$(readlink /proc/$(pgrep -f 'pcnode.Node' | head -1)/cwd 2>/dev/null)
[ -d "$DIR" ] || DIR=/home/ubuntu
cd "$DIR" && echo "工作目录: $(pwd)"
WANT=705043cf6acfd2464a26996f7a0e287aa53af8b0ac1a6a15b0f1c09b1fa37b4a
GOT=$(sha256sum pc-node.jar.new 2>/dev/null | cut -d' ' -f1)
if [ "$GOT" != "$WANT" ]; then
  echo "校验不通过: $GOT"
  echo "已中止，旧进程没动。检查上传是否完整 / 是不是传成了别的文件。"
elif [ ! -d .pcnode-data ]; then
  echo "当前目录没有 .pcnode-data，别在这里启动（会丢好友表）"
else
  cp -f pc-node.jar "pc-node.jar.$(date +%Y%m%d-%H%M).bak" && echo "旧 jar 已备份"
  pkill -f 'pcnode.Node'; sleep 2
  pgrep -f 'pcnode.Node' >/dev/null && echo "警告：旧进程还在（可能被守护插件托管，见第 4 节）"
  mv -f pc-node.jar.new pc-node.jar
  setsid nohup java -Dfile.encoding=UTF-8 -cp pc-node.jar pcnode.Node \
    "apple banana cherry echo tiger river" \
    --name wuliao-bridge --public 203.0.113.10 --relay --web 8080 \
    </dev/null >> bridge.log 2>&1 &
  sleep 4
  echo "--- 端口 ---"; ss -lntup 2>/dev/null | grep -E '47821|47822'
  echo "--- 日志尾 ---"; tail -n 25 bridge.log
fi
```

日志里必须出现这三行，否则就是没起来：

```
[词表] 2048 词
已启动，监听端口 47821
程序版本   = 2026-11-29 10:17 src-77987cdd
```

**如果这次要顺便换身份**（比如把 7 词换成 6 词：桥 IDs 会变，所有设备要重新加它）：
在上面 `mv -f pc-node.jar.new pc-node.jar` 之前插一行
`[ -d .pcnode-data ] && mv -f .pcnode-data ".pcnode-data.old-$(date +%m%d-%H%M)"`。
旧目录留档不删，想退回就把目录名改回来、用旧短语启动。

**`--web 8080` 那段不要漏**：网页界面是可选功能，启动命令里没有 `--web` 就只在日志里
跑命令行，47821 照样通、网页却打不开（2026-11-29 就是这样丢的）。
不知道原来用哪个端口时，`grep 网页界面已启动 bridge.log | tail -3` 能查到历史记录。

---

## 3. 端口（换 jar 不改端口，通常不用动）

- 宝塔「安全」页：放行 `47821/tcp`、`47822/udp`（47822 是 DHT 地址簿，UDP）。
- 云控制台「防火墙」：同样两条。**轻量服务器认控制台防火墙，不认安全组。**

---

## 4. 如果桥被宝塔「进程守护管理器」托管

症状：`pkill` 之后过几秒进程又回来了，且日志里没有新的「程序版本」。
这时**不要**再用 `nohup` 起第二份（会抢 47821，两个进程互相踢）。

正确做法：宝塔 →「软件商店」→ 已安装 →「进程守护管理器」→ 找到桥那条 →
把 **启动命令**和**运行目录**改成：

- 运行目录：第 0 步看到的目录
- 启动命令：`java -Dfile.encoding=UTF-8 -cp pc-node.jar pcnode.Node "apple banana cherry echo tiger river" --name wuliao-bridge --public 203.0.113.10 --relay`
- 然后「重启」。

顺便说：用守护管理器比 `nohup` 好——面板重启、进程崩了都能自动拉起。

---

## 5. 验证（回到 Windows）

在本机 `pc-node` 目录：

```bash
bash probe-bridge.sh
```

应看到：

```
[ver] ← VER	2026-11-29 09:25 src-22c1f3c1
[ver] ← DGN	1
```

再用手机给任意好友发一条消息，仍显示「已送达」即可收工。

---

## 6. 回滚

```bash
cd <第 0 步的目录>
pkill -f 'pcnode.Node'; sleep 2
mv -f pc-node.jar.2026xxxx-xxxx.bak pc-node.jar     # 换成实际备份名，ls 一下
setsid nohup java -Dfile.encoding=UTF-8 -cp pc-node.jar pcnode.Node \
  "apple banana cherry echo tiger river" \
  --name wuliao-bridge --public 203.0.113.10 --relay </dev/null >> bridge.log 2>&1 &
```

---

## 附：三个容易踩的点

1. **短语就是身份，而且每个词必须在 2048 词表内**。手机端「恢复账号」页是 6 个格子逐词校验，
   `aliyun`、`relay` 这类词根本不在 `words.txt` 里，打不进去——这就是以前两端词数对不上的根因。
   现在统一为 **6 词短语**（示例 `apple banana cherry echo tiger river`），六个词全部合法。
   换短语 = 换人：每台设备都要删掉旧桥、重新扫码。只想升级版本时别顺手换。
   自查：`grep -qx 词名 /home/ubuntu/words.txt` 或本机的 `pc-node/words.txt`。
2. **`cp: cannot stat 'pc-node.jar'` 说明旧桥不是用这个文件名跑的**。别慌：这说明
   `/home/ubuntu` 里原本没有 `pc-node.jar`（旧 jar 叫别的名字），`mv` 之后新文件才占上这个名字。
   想找旧 jar：`find / -xdev -maxdepth 4 -type f -name '*.jar' -newermt '2026-11-01' -printf '%TY-%Tm-%Td %TH:%TM %10s %p\n'`。

3. **中文昵称乱码**：启动命令必须带 `-Dfile.encoding=UTF-8`，否则 `--name 中文名`
   会存成乱码，别人通讯录里看到的就是问号。
4. **`ss` 没输出先看日志**。常见原因：端口被占（旧进程没死干净）、java 版本太低、
   路径不对导致 `.pcnode-data` 新建在别处。
5. **网页打不开 = 启动命令漏了 `--web`**。`--web` 是可选项，不加就只有命令行在跑，
   47821/47822 正常、日志也不报错，看起来像「网页坏了」。
