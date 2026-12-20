# -*- coding: utf-8 -*-
"""
奖池结转规则：未用完的币抵充下一年增发，而不是叠加在增发之上

规则（按用户三个数字反推）：
    目标增发 T_n = 5% x 上年末总供应
    当年增发 M_n = max(0, T_n - 上年末结转 B_{n-1})
    当年可用 A_n = B_{n-1} + 罚没 F_n + M_n
    实际发放 X_n = s x A_n        （s = 发放率，受工作量、上限、归属期约束）
    年末结转 B_n = A_n - X_n

核心性质：增发只补偿"真正发出去的币"，池子里躺着的不产生通胀。
"""

RATE = 0.05          # 名义年增发
GENESIS = 100.0      # 首年总量
EPS = 1e-9


def run(spend_rate, years=20, forfeit_ratio=0.0, policy="offset"):
    """policy: offset=抵充增发 / add=加法结转 / burn=年末清零"""
    S = GENESIS
    carry = 0.0
    rows = []

    # 第 1 年：创世 100 一次性入池
    pool = GENESIS
    spent = pool * spend_rate
    carry = pool - spent
    rows.append(dict(year=1, carry_in=0.0, target=GENESIS, mint=GENESIS,
                     forfeit=0.0, pool=pool, spent=spent, carry_out=carry,
                     supply=S, infl=float("nan")))

    for y in range(2, years + 1):
        target = RATE * S
        forfeit = forfeit_ratio * S
        if policy == "offset":
            mint = max(0.0, target - carry)
        else:
            mint = target                      # add / burn 都按名义足额增发
        pool = carry + forfeit + mint
        spent = pool * spend_rate
        carry_out = pool - spent
        burned = carry_out if policy == "burn" else 0.0
        S = S + mint - burned
        if policy == "burn":
            carry_out = 0.0
        rows.append(dict(year=y, carry_in=carry, target=target, mint=mint,
                         forfeit=forfeit, pool=pool, spent=spent,
                         carry_out=carry_out, supply=S,
                         infl=mint / (S - mint) if (S - mint) > 0 else 0.0))
        carry = carry_out
    return rows


def show(rows, title, note=""):
    print()
    print("-" * 96)
    print(title)
    if note:
        print(note)
    print("-" * 96)
    print(f"  {'年':>3}{'年初结转':>10}{'目标增发':>10}{'当年增发':>10}{'罚没入池':>10}"
          f"{'可用池':>10}{'实际发放':>10}{'年末结转':>10}{'年末总量':>10}{'实际通胀':>10}")
    for r in rows:
        infl = "   —  " if r["infl"] != r["infl"] else f"{r['infl']*100:9.2f}%"
        print(f"  {r['year']:>3}{r['carry_in']:>10.3f}{r['target']:>10.3f}{r['mint']:>10.3f}"
              f"{r['forfeit']:>10.3f}{r['pool']:>10.3f}{r['spent']:>10.3f}"
              f"{r['carry_out']:>10.3f}{r['supply']:>10.3f}{infl:>11}")


print("=" * 96)
print("[1] 用户原例：第 1 年 100 币、发掉 95、结余 5；此后 5% 增发，无罚没")
print("=" * 96)
rows = run(0.95, years=6)
show(rows, "抵充规则（mint = max(0, 5 - 结转)）")
print()
print("  第 2 年：目标 5，结转 5 → 增发 0，池子 5，发 4.75，结转 0.25")
print("  第 3 年：目标 5，结转 0.25 → 增发 4.75，池子 5，发 4.75，结转 0.25")
print("  → 从第 3 年起进入稳态：池子恒等于目标 5，结转恒为 0.25，实际年通胀 4.75%")
print("  → 不是 5%，因为每年都有 5% 的池子发不出去；缺口由'少发'自动补上，而不是靠多印")

print()
print("=" * 96)
print("[2] 三个数字反推出来的规则")
print("=" * 96)
print("  结余 5（= 目标 5）→ 增发 0，池子 5      : 抵充，正好够")
print("  结余 3（< 目标 5）→ 增发 2，池子 5      : 补足差额，总额达 5")
print("  结余 6（> 目标 5）→ 增发 0，池子 6      : 规则同上，不再增发")
print()
print("  注意第 3 行：按'补足到目标'的规则，结余超过目标时不会再多发 5 个。")
print("  你的原话是'结余 6 个，大约 5%，那么也膨胀'——如果意思是'还要再发 5 个'，")
print("  那就变成'加法结转'（结转 + 目标），池子会逐年复利膨胀。")
print("  从第 2 行（结余 3 → 发 2 → 总额 5）看，你要的是'补足'，不是'叠加'，")
print("  所以本脚本按'补足'实现；第 4 节给出两种做法的对照。")

print()
print("=" * 96)
print("[3] 发放率 s 扫描（无罚没，20 年）：实际通胀 = s x 5%")
print("=" * 96)
print(f"  {'发放率 s':>9}{'稳态结转':>10}{'稳态增发':>10}{'稳态通胀(闭式)':>16}"
      f"{'20 年实测 CAGR':>15}{'20 年总量':>11}{'名义 5% 应达':>13}")
for s in (0.50, 0.70, 0.80, 0.90, 0.95, 0.99, 1.00):
    r10 = run(s, years=10)
    r20 = run(s, years=20)
    steady = r20[-1]
    nominal20 = GENESIS * (1.05 ** 19)
    cagr = (r20[-1]["supply"] / GENESIS) ** (1 / 19) - 1
    print(f"  {s:>9.2f}{steady['carry_out']:>10.3f}{steady['mint']:>10.3f}"
          f"{s*RATE*100:>15.2f}%{cagr*100:>14.2f}%{r20[-1]['supply']:>11.2f}"
          f"{nominal20:>13.2f}")
print()
print("  闭式解（稳态）：增发 = s x 目标，实际通胀 = s x 5%。")
print("  发放率 95% → 4.75%；70% → 3.50%；只有 100% 发放才真的到 5%。")
print("  这正好是你要的语义：**5% 是上限，不是承诺**；发不出去的份额不重复通胀。")
print()
print("  注意前 20 年实测值低于闭式解：第 1 年留下的（1-s）x 100 是个巨大的结转，")
print("  s=0.5 时结转 50 币，够抵 5 年的增发（目标才 5/年）——所以头 5 年几乎不铸币。")
print("  这不是 bug，是'创世一次发 100' 的必然结果，见第 7 节。")

print()
print("=" * 96)
print("[4] 三种结转规则对照（s = 0.90，无罚没，20 年）")
print("=" * 96)
print(f"  {'规则':<14}{'10 年总量':>11}{'20 年总量':>11}{'20 年累计发放':>14}"
      f"{'20 年末池子':>12}{'实际年通胀':>12}")
for pol, name in (("offset", "抵充增发"), ("add", "加法结转"), ("burn", "年末清零")):
    r = run(0.90, years=20, policy=pol)
    tot = sum(x["spent"] for x in r)
    print(f"  {name:<14}{r[9]['supply']:>11.2f}{r[-1]['supply']:>11.2f}{tot:>14.2f}"
          f"{r[-1]['carry_out']:>12.3f}{(r[-1]['supply']/GENESIS)**(1/19)*100-100:>11.2f}%")
print()
print("  · 抵充：总量跟着实际发放走，池子永远只有一年的量，不会滚成雪球")
print("  · 加法：池子 = 结转 + 满额增发，越积越多；同样 90% 发放率，20 年后总量高约 15%")
print("          → 多出来的部分是'印了但没人领、又没销毁'的币，等于给未来埋通胀")
print("  · 清零：直接销毁没发完的币，账面最紧，但'今年没发完'变成永久性通缩，")
print("          且销毁量与发放率耦合，币价模型更难讲清楚")
print("  · 三者总量排序：加法 252.7 > 清零 228.6 > 抵充 220.6。抵充最紧，也最不容易被质疑超发。")

print()
print("=" * 96)
print("[5] 加上罚没：罚没是增发的 4 倍时，5% 还会发生吗")
print("=" * 96)
F_RATIO = 0.20       # active_pool.py：每年约 20% 流通量易手
print(f"  罚没 F = {F_RATIO:.0%} x 总供应，目标 T = 5% x 总供应，F/T = {F_RATIO/RATE:.1f}")
print(f"  稳态闭式解：增发 = s·T - (1-s)·F ；增发 > 0 的条件是 s > F/(F+T) = {F_RATIO/(F_RATIO+RATE):.3f}")
print()
print(f"  {'发放率 s':>9}{'稳态增发':>10}{'实际年通胀':>12}{'年可用池':>11}{'备注':>16}")
for s in (0.50, 0.70, 0.80, 0.85, 0.90, 0.95, 1.00):
    r = run(s, years=30, forfeit_ratio=F_RATIO)
    st = r[-1]
    note = "增发归零" if st["mint"] < EPS else ""
    inf = (r[-1]["supply"] / r[-6]["supply"]) ** 0.2 - 1
    print(f"  {s:>9.2f}{st['mint']:>10.3f}{inf*100:>11.2f}%{st['pool']:>11.3f}{note:>16}")
print()
print("  两个结论：")
print("  1. 罚没把池子撑到目标的 4 倍，增发的'补缺口'作用被大幅稀释：")
print("     s=95% 时实际通胀约 3.8%（闭式解 3.75%，差异来自 S 逐年变化），而不是 4.75%。")
print("  2. 一旦发放率跌破 80%，增发直接归零，总量冻结——")
print("     这时'5%'完全靠罚没在支撑，币的稀缺性由流失率决定，不由发行规则决定。")
print("  3. 但'增发归零'不等于'奖励归零'：s=0.5 时池子仍有 40，每年照发 20，")
print("     这 20 恰好等于罚没流入量。奖励水平的真正决定者是流失率，不是增发率（同 20.2）。")
print()
rows = run(0.95, years=10, forfeit_ratio=F_RATIO)
show(rows, "s = 95% + 罚没 20% 时的 10 年推演（用于替换 20.2 的旧表）",
     "  对照 20.2 旧表：旧表每年照发 5%/5.25%/5.79%，第 10 年总量 155.13；"
     "抵充规则下第 10 年只有下表这个数")

print()
print("=" * 96)
print("[6] 结构性结余从哪来：10% 单账号上限必然压出发放率")
print("=" * 96)
print(f"  {'该类合格账号数':>14}{'理论上限占比':>14}{'折合发放率 s':>14}")
for k in (1, 2, 3, 5, 10, 15):
    cap = min(1.0, 0.10 * k)
    print(f"  {k:>14}{cap*100:>13.0f}%{cap:>14.2f}")
print()
print("  单账号不得超过该类池子 10%，意味着该类至少要有 10 个独立账号才能发完预算。")
print("  早期只有 3~5 个节点时，发放率被硬顶在 30%~50%——这不是运营失误，是规则产物。")
print("  所以'池子发不完'是常态，结转机制不是可选项，是必需品。")

print()
print("=" * 96)
print("[7] 一个必须提前处置的悬崖：创世 100 币 = 20 年的预算")
print("=" * 96)
print("  第 1 年池子 100；第 2 年目标只有 5。若第 1 年发掉 95，第 2 年可用池子只剩 5，")
print("  预算瞬间缩水 20 倍。三种解法：")
print()
print(f"  {'方案':<18}{'第 1 年可用':>12}{'第 2 年可用':>12}{'第 10 年可用':>13}")
for name, y1, y2, y10 in (
        ("一次性全入池", 100.0, 5.0, 5.0),
        ("创世分 20 年释放", 5.0, 5.0, 5.0),
        ("创世 + 罚没兜底", 100.0, 25.0, 26.9)):
    print(f"  {name:<18}{y1:>12.1f}{y2:>12.1f}{y10:>13.1f}")
print()
print("  注：第 3 行的 25 = 5 结转 + 20 罚没（active_pool.py 的流量口径）。")
print("  也就是说，**早期能活下来靠的是罚没，不是增发**——这和 20.2 的结论一致。")

print()
print("=" * 96)
print("[8] 写进代码的规则（整数基本单位，1 币 = 10^8）")
print("=" * 96)
print("""
  每个结算周期结束时（或每年 1 月 1 日 00:00 UTC 的创世区块内）：

      T  = floor(S_prev * 5 / 100)              # 目标增发，S_prev 含池内未发币
      B  = pool_balance                          # 上年末结转
      M  = max(0, T - B)                         # 当年实际增发
      mint(M)                                    # 只铸 M，不铸 T

  三条硬约束：
      1. 只对"已入池但未发放"的余额 B 抵扣；已发放的币不参与抵扣（不追回）。
      2. 罚没入池 F 不参与抵扣（它是权益转移，不是新币），但计入可用池。
      3. 归属期内被扣回的币回流 B，参与下一年抵扣（避免"罚了又印"）。
""")
