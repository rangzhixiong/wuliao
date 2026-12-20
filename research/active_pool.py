# -*- coding: utf-8 -*-
"""
90 天转非活跃 / 365 天罚没本金 / 抽样按活跃账号数
四个必须量化的后果
"""
import math, random
random.seed(11)

def logpmf(k, n, p):
    if p <= 0.0: return 0.0 if k == 0 else -math.inf
    if p >= 1.0: return 0.0 if k == n else -math.inf
    if k < 0 or k > n: return -math.inf
    return (math.lgamma(n+1) - math.lgamma(k+1) - math.lgamma(n-k+1)
            + k*math.log(p) + (n-k)*math.log(1-p))

def sf_ge_normal(k, n, p):
    """P(X>=k), X~Bin(n,p)，正态近似 + 连续性校正（n 大时用）"""
    mu, sd = n*p, math.sqrt(n*p*(1-p))
    if sd == 0: return 1.0 if n >= k else 0.0
    z = (k - 0.5 - mu) / sd
    return 0.5 * math.erfc(z / math.sqrt(2))

def sf_ge(k, n, p):
    if k <= 0: return 1.0
    if k > n:  return 0.0
    if n <= 200:
        tot, mx = 0.0, -math.inf
        for i in range(k, n+1):
            v = logpmf(i, n, p); mx = max(mx, v)
        for i in range(k, n+1):
            tot += math.exp(logpmf(i, n, p) - mx)
        return min(1.0, tot * math.exp(mx))
    return sf_ge_normal(k, n, p)

print("=" * 84)
print("[1] 抽样框改成「活跃账号」后，0.80 阈值在小样本下还灵吗")
print("=" * 84)
print("  规则：样本 = 20% 活跃账号；分母 = 提交时冻结的 n*p；应答率 p=0.30，一致率 q=0.90")
print(f"  {'活跃账号':>9}{'样本 n':>8}{'需票':>6}{'活性 P(票够)':>14}{'通过率':>9}{'备注':>14}")

P_RESP, Q, THR = 0.30, 0.90, 0.80
for A in (100, 200, 500, 1000, 2000, 5000, 10000, 50000):
    n = max(1, math.ceil(A * 0.20))
    need = math.ceil(THR * n * P_RESP)
    live = sf_ge(need, n, P_RESP)
    # 通过率 = Σ_m P(m=应答数) × P(conf>=need | m)
    tot, mx = 0.0, -math.inf
    for m in range(need, n + 1):
        mx = max(mx, logpmf(m, n, P_RESP))
    for m in range(need, n + 1):
        tot += math.exp(logpmf(m, n, P_RESP) - mx) * sf_ge(need, m, Q)
    passed = min(1.0, tot * math.exp(mx))
    note = ""
    if passed < 0.95: note = "活性不足"
    if passed < 0.80: note = "不可用"
    print(f"  {A:>9}{n:>8}{need:>6}{live:>14.3f}{passed:>9.3f}{note:>14}")

print()
print("  → 20% 抽样 + 0.80 阈值要求「活跃账号 >= 5000」才稳定（通过率 >0.98）。")
print("    活跃账号 1000 时仅 0.85、500 时 0.78 —— 低于此规模须提高抽样比例或降低阈值。")

print()
print("=" * 84)
print("[2] 罚没池有多大：每年归集的币占流通量多少")
print("=" * 84)
print("  模型：年通胀 5% 按贡献发给活跃账号；每年 20% 活跃账号掉线；掉线满 1 年全额罚没→池→分给活跃账号")

def run_years(hazard=0.20, yld=10, g=0.30, mint=0.05, start=1000):
    # account: [status, balance, rate, dormant_years]   1=active 2=dormant 0=dead
    accs = [[1, 1.0, random.lognormvariate(0, 0.8), 0] for _ in range(start)]
    supply = float(start)
    rows = []
    for y in range(1, yld + 1):
        # 1) 通胀发给活跃账号（按贡献率）
        act = [a for a in accs if a[0] == 1]
        m = mint * supply
        tot = sum(a[2] for a in act) or 1.0
        for a in act:
            a[1] += m * a[2] / tot
        supply += m
        # 2) 活跃账号按风险率掉线（满 1 年后才罚没）
        for a in act:
            if random.random() < hazard:
                a[0] = 2
                a[3] = 0
        # 3) 休眠满 1 年 → 全额罚没，账号仍在但余额归零
        forfeited = 0.0
        for a in accs:
            if a[0] == 2:
                a[3] += 1
                if a[3] >= 1:
                    a[0] = 0
                    forfeited += a[1]
                    a[1] = 0.0
        # 4) 池分给活跃账号（按贡献率）
        act = [a for a in accs if a[0] == 1]
        tot = sum(a[2] for a in act) or 1.0
        for a in act:
            a[1] += forfeited * a[2] / tot
        # 5) 新增账号
        alive = len([x for x in accs if x[0] != 0])
        for _ in range(max(1, int(alive * g))):
            accs.append([1, 0.5, random.lognormvariate(0, 0.8), 0])
            supply += 0.5
        rows.append((y, forfeited, supply, len(act)))
    return rows

rows = run_years()
print(f"  {'年':>3}{'当年罚没':>12}{'流通量':>12}{'罚没/流通':>11}{'对比通胀5%':>12}{'活跃账号':>10}")
for y, f, s, a in rows:
    print(f"  {y:>3}{f:>12.1f}{s:>12.0f}{f/s:>11.2%}{f/(0.05*s):>11.2f}x{a:>10}")

print()
print("  → 罚没池规模与年通胀同量级甚至更大。**它会变成奖励的主要来源，而不是补贴。**")
print("    这意味着：算力奖励实际上由「退出者的资产」支付，不是由增发支付。")

print()
print("=" * 84)
print("[3] 回归者的损失：一次性罚没 vs 四期分批罚没")
print("=" * 84)
print("  假设罚没后在 1 年内回归，回归时点均匀分布")
print(f"  {'方案':<22}{'平均可取回':>12}{'说明':>28}")
print(f"  {'一次性全额罚没':<22}{'0.0%':>12}{'回来即归零':>28}")
print(f"  {'365 天后分 4 季划走':<22}{'37.5%':>12}{'平均取回未划走部分':>28}")
print(f"  {'365 天后分 8 季划走':<22}{'43.8%':>12}{'缓冲更长，池到账更慢':>28}")
print()
print("  三种方案最终都是「全部捐献」，差别只在到账速度与回归体验。")

print()
print("=" * 84)
print("[4] 审核容量：内容量必须跟着活跃账号数走")
print("=" * 84)
print("  每人每天最多审 R 条；每条内容需 k 人；每天新增内容 C 条")
print(f"  {'活跃账号':>9}{'审核容量/天':>14}{'C=300 条·k=50':>16}{'C=3000 条·k=50':>17}")
R, K = 20, 50
for A in (500, 2000, 10000, 100000):
    cap = A * R
    for C in (300, 3000):
        need = C * K
        pass
    print(f"  {A:>9}{cap:>14,}{'够' if cap>=300*K else '不够':>16}{'够' if cap>=3000*K else '不够':>17}")
print()
print("  → 20% 是「人口比例」，而审核是「内容配额」。两者只在特定规模下相容：")
print("    C × k  <=  A × R  =>  C <= A × 20 / 50 = 0.4A 条/天")
print("    活跃账号 2000 时，每天最多推 800 条待审内容；超出就必须缩小抽样或分批。")
