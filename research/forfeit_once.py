# -*- coding: utf-8 -*-
"""
罚没到账速度：一次性 100% vs 分 4 季 vs 分 8 季
在「代币可转让（D34）」前提下，分批到底还剩多少能罚到
"""
F_RATIO = 0.20      # 年罚没 ≈ 上年末总量的 20%（active_pool.py）
SPEND = 0.95        # 发放率
YEARS = 10

print("=" * 90)
print("[1] 三种规则的能力对比（罚没比例都是 100%，差别只在到账速度）")
print("=" * 90)
rows = [
    ("一次性全额", 0.0, "立即", "无"),
    ("分 4 季划转", 0.375, "1 年", "约 9 个月"),
    ("分 8 季划转", 0.4375, "2 年", "约 21 个月"),
]
print(f"  {'规则':<12}{'回归者可取回':>12}{'池到账':>8}{'死账户残额可转窗口':>20}")
for a, b, c, d in rows:
    print(f"  {a:<12}{b:>11.1%}{c:>9}{d:>20}")
print()
print("  注意「可转移窗口」：D34 允许代币转让，而死账户的私钥仍然有效——")
print("  死账户不是被冻结的，它只是「不能投票」。所以残额随时可以签名转出。")

print()
print("=" * 90)
print("[2] 可转让前提下的致命问题：分批罚没会被「转账」绕过")
print("=" * 90)
print("  分 4 季后，死账户在 1 年内仍持有 62.5% 的余额。这份余额有两种出口：")
print("    (a) 本人回归 → 留下（这是设计意图）")
print("    (b) 转给他人 → 折价卖掉，池子一分拿不到（这不是设计意图）")
print("  死账户的余额有市场价值，所以 (b) 一定会发生：折价 x% 即可成交。")
print()
for sweep in (0.0, 0.5, 0.8, 1.0):
    real = 1 - (1 - 0.375) * sweep
    print(f"  回归/转出比例 {sweep:>4.0%} → 实际罚没率 {real:>6.1%}"
          f"  （名义 100%）")
print()
print("  也就是说：只要残额能转，分批的罚没率会从 100% 掉到 37.5%~100% 之间，")
print("  且随币价上升而单调恶化——币越值钱，越有人愿意折价收死账户余额。")

print()
print("=" * 90)
print("[3] 对奖励池的终局影响（年度结算，D35 结转抵充，发放率 95%）")
print("=" * 90)


def sim(recover, years=YEARS):
    """recover: 死亡余额最终真正到池的比例（1.0 = 一次划走 / 分批但不转出；0.375 = 分批且转出）"""
    S, B = 0.0, 0.0
    cum_mint = cum_forfeit = cum_paid = 0.0
    for y in range(1, years + 1):
        Sprev = S
        mint = 100.0 if y == 1 else max(0.0, round(0.05 * S, 2) - B)
        S += mint
        F = 0.0 if y == 1 else F_RATIO * Sprev * recover
        avail = B + mint + F
        pay = SPEND * avail
        B = avail - pay
        cum_mint += mint
        cum_forfeit += F
        cum_paid += pay
    return dict(S=S, B=B, mint=cum_mint, forfeit=cum_forfeit, paid=cum_paid)


res = {"once": sim(1.0), "leak": sim(0.375)}
print(f"  {'规则':<22}{'10 年末总量':>12}{'年末池子':>10}{'累计增发':>10}"
      f"{'累计罚没':>10}{'累计发放':>10}{'年均通胀':>10}")
for key, label in (("once", "一次性 100%（或分批不漏）"), ("leak", "分 4 季 + 转出")):
    r = res[key]
    inf = (r["S"] / 100.0) ** (1 / YEARS) - 1
    print(f"  {label:<22}{r['S']:>12.2f}{r['B']:>10.2f}{r['mint']:>10.1f}"
          f"{r['forfeit']:>10.1f}{r['paid']:>10.1f}{inf:>9.2%}")
a, b = res["once"], res["leak"]
print()
print(f"  罚没流入：{a['forfeit']:.1f} → {b['forfeit']:.1f}（腰斩 62.5%）")
print(f"  累计发放：{a['paid']:.1f} → {b['paid']:.1f}，少发 {(a['paid']-b['paid'])/a['paid']:.0%}")
print(f"  累计增发：{a['mint']:.1f} → {b['mint']:.1f}（仅 +{b['mint']/a['mint']-1:.1%}，5% 是硬顶）")
print()
print("  关键：D35 的增发只补「上年结转缺口」，不补「罚没缺口」。")
print("  所以罚没漏掉多少，奖励就实打实少多少——不会被增发兜回来。")
print(f"  17.2 里「池子六成来自罚没」，在分批 + 可转让下会掉到 "
      f"{b['forfeit']/(b['forfeit']+b['mint']):.0%}。")
print()
print("  至于「到账时点」（立即 vs 摊到 1 年）：D35 只看上年末结转余额，")
print("  结转本来就是可发放额的 5%，所以时点差对增发影响 < 0.5 币/年，可忽略。")
print("  换句话说，分批省下的缓冲不花成本——它的全部代价都在「漏」这一侧。")

print()
print("=" * 90)
print("[4] 「一次归零」到底有多疼：按单账号收益算")
print("=" * 90)
PRICE_A = 1178.0
for name, coin, note in (("纯审核账号（每天 1.5 次判定）", 0.080, "A 档均值"),
                         ("采集节点", 0.562, "每天 500 次抓取"),
                         ("满额常驻节点", 2.000, "被 10% 上限截断")):
    print(f"  {name:<26}{coin:>7.3f} 币 = ¥{coin*PRICE_A:>8,.0f}   {note}")
print()
print("  一个只有审核收入的普通账号，一年全部收入 ≈ ¥94。")
print("  「忘记一年 = 归零」对它来说是 ¥94 的事，不是身家性命。")
print("  真正承压的只有两类人：自己买了币的持有者、以及运营节点的人。")
print("  而这两类人恰好是「最不可能一年不出现」的人——他们每天都有收益要结算。")

print()
print("=" * 90)
print("[5] 出块侧的成本差（heartbeat.py 口径）")
print("=" * 90)
A = 100_000
DEATH = 0.20 * A / 365                  # 每天到期账号数
per_block = DEATH / 144                 # 10 分钟一块
print(f"  10 万账号、年流失 20% → 每天 {DEATH:.0f} 个到期，每块 {per_block:.2f} 个")
for name, mult in (("一次性", 1), ("分 4 季", 4), ("分 8 季", 8)):
    print(f"  {name:<10}每块处理 {per_block*mult:>5.2f} 个，"
          f"约 {per_block*mult*90:>6.0f} B")
print()
print("  成本差可以忽略（数十字节/块）。所以这不是性能问题，是**语义问题**：")
print("  分批让「死账户」变成一个长期存在的、持有 62.5% 余额的中间态，")
print("  而它与「代币可转让」直接冲突。一次性全额把中间态彻底消掉。")
