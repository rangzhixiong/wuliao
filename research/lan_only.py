# -*- coding: utf-8 -*-
"""无 DNS 种子、只靠局域网广播入网：这个决定带来的全部后果。"""
import math
import random

random.seed(7)
MB = 1024 * 1024


def dw(s):
    """显示宽度：CJK 算 2 列"""
    return sum(2 if ord(c) > 127 else 1 for c in str(s))


def L(s, n):
    s = str(s)
    return s + " " * max(0, n - dw(s))


def row(cells):
    return "  " + "".join(L(c, w) for c, w in cells)


print("=" * 96)
print("[1] 第一个后果：去掉种子 = 同时去掉公网可达性")
print("=" * 96)
print("  PEX 交换的是「我怎么连到你」。局域网里能交换的只有内网地址：")
print(row([("地址类型", 22), ("示例", 20), ("跨网段可用", 12), ("说明", 34)]))
for a, b, c, d in (
        ("私有地址（LAN 内）", "192.168.1.23", "否", "离开这个 WiFi 就失效"),
        ("运营商 CGNAT", "100.64.x.x", "否", "家宽普遍如此，无公网入口"),
        ("公网 IPv4", "1.2.3.4", "是", "需端口映射，家宽少见"),
        ("公网 IPv6", "2408:...", "是", "国内移动网络多无入站")):
    print(row([(a, 22), (b, 20), (c, 12), (d, 34)]))
print()
print("  ⇒ 换来的地址只在同一 WiFi 内有效，出了这个 WiFi 全部作废。")
print("  ⇒ 网络拓扑 = 物理拓扑。两张不同 WiFi 下的手机永远无法直接互联，")
print("     除非一方有公网 IP + 端口映射（家宽少见），或走中继（中继也要被发现，回到种子问题）。")
print("     所以这不是「先靠局域网入网、之后走公网」，而是「局域网就是唯一的传输层」。")

print()
print("=" * 96)
print("[2] 第二个后果：账本分裂成孤岛，合并只能靠物理接触")
print("=" * 96)
print("  每个人第一次打开只能问同一 WiFi 下的人 ⇒ 网络不是一张网，是一堆岛：")
print("  岛内同步、岛间不同步。两岛要合并，必须有一台设备物理移动到另一个局域网。")
print()
print(row([("每月跨岛移动概率", 18), ("24 月内全部合并", 18), ("中位合并时间", 14),
           ("最坏：仍在分裂", 16)]))
for m in (0.30, 0.10, 0.03, 0.01, 0.003):
    full, times, worst = 0, [], 0
    trials = 400
    for _ in range(trials):
        islands = [3, 4, 5, 6, 7]                  # 5 个岛，25 人
        month, merged = 0, 0
        while month < 24 and len(islands) > 1:
            month += 1
            movers = [k for k, sz in enumerate(islands)
                      if random.random() < 1 - (1 - m) ** sz]
            if len(movers) >= 2:
                a, b = random.sample(movers, 2)
                islands[a] += islands[b]
                islands.pop(b)
                merged = month
            elif len(movers) == 1 and len(islands) > 1:
                a = movers[0]
                b = random.choice([k for k in range(len(islands)) if k != a])
                if random.random() < 0.5:          # 访客落到了别人的局域网
                    islands[a] += islands[b]
                    islands.pop(b)
                    merged = month
        if len(islands) == 1:
            full += 1
            times.append(merged)
        else:
            worst = max(worst, max(islands))
    med = sorted(times)[len(times) // 2] if times else 0
    print(row([(f"{m:.1%}", 18), (f"{full/trials:.0%}", 18), (f"{med} 月", 14),
               (f"{worst} 人孤岛" if worst else "已合并", 16)]))
print()
print("  国内用户一个月换 2~5 个 WiFi（家、公司、亲友家），所以「换」不稀缺；")
print("  稀缺的是「换到的地方，也有另一个装了的人」。m 只有 1%~3%，就是这个原因。")

print()
print("=" * 96)
print("[3] 第三个后果：创世块必须写死在 APK 里，否则孤岛永不合并")
print("=" * 96)
print(row([("创世来源", 22), ("链起点一致", 14), ("能否合并", 12), ("后果", 36)]))
for a, b, c, d in (
        ("安装时本地生成", "否", "永远不能", "每个用户一条独立链，等于没有网络"),
        ("APK 内置（签名写死）", "是", "可以", "所有岛同一个创世哈希，差异只在高度"),
        ("首个安装者生成后广播", "部分", "脆弱", "谁先谁说了算，重装即失序")):
    print(row([(a, 22), (b, 14), (c, 12), (d, 36)]))
print()
print("  ⇒ 创世块 + `rules_hash` 必须在发版时写死，且永不更改（改就等于换一条链）。")
print("    与 D37「协议三层版本化」一致：创世是不可变层，规则可变层由它锚定。")

print()
print("=" * 96)
print("[4] 第四个后果：合并时谁投降，损失有多大")
print("=" * 96)
print("  两条链各自都有合法性证明，谁也不比谁「更对」。必须有确定性裁决规则。")
print()
print(row([("候选规则", 22), ("确定性", 8), ("能否刷", 22), ("评价", 40)]))
for a, b, c, d in (
        ("最长链（块最多）", "是", "能（多开设备空转）", "在线久的小岛会压过大岛"),
        ("活跃账号数最多", "是", "能（免费注册）", "与 16.4 结论一致：接受，但要过观察期"),
        ("累计投票数最多", "是", "能（刷票）", "把裁决权交给最易伪造的量"),
        ("最早分叉点优先", "是", "不能", "与规模无关，小岛可能压过大岛"),
        ("链哈希字典序", "是", "不能", "纯随机，公平但荒谬")):
    print(row([(a, 22), (b, 8), (c, 22), (d, 40)]))
print()
print("  采用：活跃账号数（过观察期、非死账户）多者为主链；相同则比链哈希。")
print("  理由：它是唯一一个既确定、又与「谁更代表这张网」直接相关的量；")
print("        它的可刷性在免费注册下已经是被接受的前提（16.4），不是新增缺口。")
print()
print(row([("落败岛规模", 12), ("作废判定数", 12), ("作废余额(币)", 14),
           ("内容丢失", 10), ("处置", 34)]))
for n in (3, 10, 50, 200):
    print(row([(f"{n} 人", 12), (f"{n*557:,}", 12), (f"{n*0.080:.2f}", 14),
               ("否", 10), ("按 CID 重新注入主链", 34)]))
print()
print("  关键的不对称：**内容不会丢，票和账会作废。**")
print("  内容是内容寻址的（CID），落败岛的内容哈希在主链上依然可寻址、可重新广播；")
print("  丢的只是「谁在什么时候给它打了什么标签」这一段历史。")
print("  这与 U1「永不删除」不冲突：落败分支作为归档分支完整保留，可读、可查、不再增长。")

print()
print("=" * 96)
print("[5] 第五个后果：没有种子，增长只能靠线下——R0 决定生死")
print("=" * 96)
print("  R0 = 一个已有用户平均每月让几个新人装上。R0 < 1 时网络必然萎缩到 0。")


def galton(r0, gens=24, init=20, trials=600, cap=4000):
    sizes, alive = [], 0
    for _ in range(trials):
        pop = init
        for _ in range(gens):
            new = 0
            for _ in range(pop):
                k, cum = 0, math.exp(-r0)
                p = cum
                u = random.random()
                while u > cum and p > 1e-12:
                    k += 1
                    p = p * r0 / k
                    cum += p
                new += k
            pop = new
            if pop == 0 or pop >= cap:
                break
        sizes.append(pop)
        if pop > 0:
            alive += 1
    return alive / trials, sum(sizes) / trials, sorted(sizes)[len(sizes) // 2]


print(row([("R0", 6), ("24 月仍非零(模拟)", 20), ("最终存活(渐近)", 18),
           ("中位规模", 12), ("判断", 22)]))
for r0 in (0.6, 0.8, 0.95, 1.05, 1.3, 1.6, 2.0):
    surv, mean, med = galton(r0)
    q = min(1.0, 1.0 / r0)
    theo = 1 - q ** 20
    note = "必然绝迹" if r0 < 1 else ("靠初始种子撑着" if r0 < 1.2 else "可增长")
    print(row([(f"{r0:.2f}", 6), (f"{surv:.1%}", 20), (f"{theo:.1%}", 18),
               (f"{med:,}", 12), (note, 22)]))
print()
print("  理论列 = 1 − (1/R0)^20：20 个初始用户各自成一条独立血脉、全部绝迹的概率的补。")
print("  R0 < 1 时「24 月仍非零」不等于存活，只是还没死透——期望规模 = 20 × R0^24：")
for r0 in (0.95, 0.8, 1.05):
    print(f"    R0={r0:.2f} → 20 × {r0:.2f}^24 = {20*r0**24:.2f} 人")
print("  只有 R0 ≥ 1.3 才稳定；R0 ≈ 1.05 的存活是初始种子撑出来的，")
print("  那 20 个人一旦停止拉新，网络立刻回落到萎缩。")
print()
g = (500 / 20) ** (1 / 12)
print(f"  要 12 个月从 20 人长到 500 人（验证门槛）：月均倍数 {g:.3f} ⇒ 需要 R0 ≈ {g:.2f}")
print(f"  即：平均每个用户每月必须让 {g:.1f} 个新人装上。")
print()
print("  现实里一个人一年可能给 0~3 个人装，折算 R0 ≈ 0.05~0.25。")
print("  ⇒ 自然增长下 R0 远小于 1，网络必然绝迹。")
print("  ⇒ 唯一能把它抬到 1 以上的办法：把「装机」变成有组织的线下事件。")
print("     一个人带一台旧手机当种子节点，一次聚会让 5~20 人装上，那场活动的 R0 就等于 5~20。")
print("     这不再是「网络自增长」，而是「靠线下活动播种」。")

print()
print("=" * 96)
print("[6] 头链体积在局域网里是什么代价")
print("=" * 96)
print(row([("规模", 10), ("块数", 12), ("头链", 10), ("WiFi 直连 5MB/s", 18),
           ("同 AP 中转 2MB/s", 18)]))
for yr in (1, 5, 10):
    n = yr * 365 * 86400 // 600
    vol = n * 144
    print(row([(f"{yr} 年", 10), (f"{n:,}", 12), (f"{vol/MB:.1f} MB", 10),
               (f"{vol/5/MB:.0f} s", 18), (f"{vol/2/MB:.0f} s", 18)]))
print()
print("  10 年 72 MB：局域网内 14~36 秒，比 4G 慢，但不需要任何外网。")
print("  真正的麻烦不是速度，是新人第一次同步必须等旁边那台设备把 72 MB 传完——")
print("  而那台设备可能是旧手机、正在充电、人随时会走。")
print("  所以快照包（288 KB）在这里从「可选加速器」变成「默认路径」：")
print("  先传最近 3 周的头链让人可用，历史头链在后台补，断了下次接着补。")

print()
print("=" * 96)
print("[7] 结论")
print("=" * 96)
print("  · 在一张 WiFi 内，这个方案完全成立：零基础设施、零配置、零成本、可自证。")
print("  · 它同时放弃了三件事：")
print("      公网可达（不再有跨城同步）· 自动合并（靠人肉搬运）· 自然增长（R0<1 必绝迹）")
print("  · 三条补丁把损失控制在可接受范围：")
print("      1. 创世写死——否则连「合并」的资格都没有")
print("      2. 离线快照 + 二维码/文件搬运——把「物理接触」从「同 WiFi」放宽到「能见面」")
print("      3. 有组织的装机活动——把 R0 从 0.1 抬到 5~20")
print("  · 一句话：这不是一张会自己长大的网，是一张靠人一场一场装出来的网。")
print("    对「小范围技术验证」够用；对「全国可用」不成立。")
