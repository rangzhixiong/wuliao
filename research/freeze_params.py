# -*- coding: utf-8 -*-
"""
参数冻结核算：罚没 100% / 无锁仓 / 抽样 20% 固定

三件事：
[1] 小规模下失败的类型分解（活性失败 vs 判定失败）
    —— 决定"抽样策略不变"是否可接受
[2] 允许对活性失败重抽后的等效通过率
[3] 100% 罚没下，池子按「余额」分 vs 按「当期贡献」分，养号套利年化差多少
"""
import math

# ---------- 基础分布工具 ----------
def logpmf(k, n, p):
    if p <= 0.0: return 0.0 if k == 0 else -math.inf
    if p >= 1.0: return 0.0 if k == n else -math.inf
    if k < 0 or k > n: return -math.inf
    return (math.lgamma(n + 1) - math.lgamma(k + 1) - math.lgamma(n - k + 1)
            + k * math.log(p) + (n - k) * math.log(1 - p))

def sf_ge(k, n, p):
    """P(X >= k), X ~ Bin(n,p)"""
    if k <= 0: return 1.0
    if k > n:  return 0.0
    if n > 400:  # 正态近似 + 连续性校正
        mu, sd = n * p, math.sqrt(n * p * (1 - p))
        return 0.5 * math.erfc(((k - 0.5 - mu) / sd) / math.sqrt(2))
    mx = max(logpmf(i, n, p) for i in range(k, n + 1))
    tot = sum(math.exp(logpmf(i, n, p) - mx) for i in range(k, n + 1))
    return min(1.0, tot * math.exp(mx))

P_RESP, Q, THR = 0.30, 0.90, 0.80

def decompose(A, p=P_RESP, q=Q, thr=THR):
    """返回 (通过, 活性失败, 判定失败)"""
    n = max(1, math.ceil(A * 0.20))
    need = math.ceil(thr * n * p)          # 分母冻结在 n*p
    live, dec, ok = 0.0, 0.0, 0.0
    for m in range(0, n + 1):
        pm = math.exp(logpmf(m, n, p))
        if pm < 1e-14:
            continue
        if m < need:
            live += pm
        else:
            pq = sf_ge(need, m, q)
            ok += pm * pq
            dec += pm * (1 - pq)
    return ok, live, dec, n, need

print("=" * 88)
print("[1] 「抽样 20% + 阈值 0.80」在小规模下，失败是哪种失败")
print("=" * 88)
print("  分母冻结 = 提交时的期望应答数 n·p；p=0.30，q=0.90")
print(f"  {'活跃账号':>9}{'样本n':>7}{'需票':>6}{'通过':>8}{'活性失败':>10}{'判定失败':>10}{'判定失败占比':>13}")
for A in (200, 500, 1000, 2000, 5000, 10000, 50000):
    ok, live, dec, n, need = decompose(A)
    share = dec / max(1e-12, live + dec)
    print(f"  {A:>9}{n:>7}{need:>6}{ok:>8.3f}{live:>10.3f}{dec:>10.3f}{share:>12.1%}")

print()
print("  → 关键结论：小规模下失败的绝大部分是「活性失败」（票数不足），")
print("    而活性失败按规则可以重抽，判定失败不可。所以 20% 固定并不是死的。")

print()
print("=" * 88)
print("[2] 只对活性失败重抽，等效通过率（k = 最多重抽次数）")
print("=" * 88)
print(f"  {'活跃账号':>9}{'k=1':>9}{'k=2':>9}{'k=3':>9}{'k=5':>9}{'达 0.95 所需 k':>16}")
for A in (200, 500, 1000, 2000, 5000):
    ok, live, dec, n, need = decompose(A)
    ceiling = 1 - dec                    # 重抽无穷次的极限
    row, needk = [], "--"
    for k in (1, 2, 3, 5):
        eff = ok / max(1e-12, ok + dec) * (1 - (1 - (ok + live)) ** k / max(1e-12, 1 - dec)) * (1 - dec) + ok * 0
        # 更直观的写法：每轮独立，只有活性失败可重来
        row.append(1 - (1 - (ok + live)) ** k)
    for k in range(1, 12):
        if 1 - (1 - (ok + live)) ** k >= 0.95:
            needk = str(k)
            break
    print(f"  {A:>9}{row[0]:>9.3f}{row[1]:>9.3f}{row[2]:>9.3f}{row[3]:>9.3f}{needk:>16}")

print()
print("  注：等效通过率上限 = 1 − 判定失败率。重抽只能解决票数，解决不了分歧。")
print(f"  以 q=0.90 计，判定失败本身很小，所以上限接近 1；真正的成本是延迟（每条内容多等一轮）。")

print()
print("=" * 88)
print("[3] 100% 罚没：池子按什么分，决定会不会招来「养号套利」")
print("=" * 88)
print("  年通胀 5%（增发），年罚没 ≈ 20% 流通量（再分配）。流通量总增 5%，但分配极不均。")

CIRC = 1000.0          # 期初流通量
MINT = 0.05
FORFEIT = 0.20
YEARS = 5

print(f"  {'方案':<26}{'第1年':>9}{'第3年':>9}{'第5年':>9}{'5年累计':>10}{'说明':>22}")
# 方案 A：池按余额比例分（相当于给所有持有者按份额发钱）
bal = CIRC
gain_a = []
for y in range(YEARS):
    pool = FORFEIT * bal
    mint = MINT * bal
    inc = pool + mint          # 持有者按余额份额获得
    bal += mint
    gain_a.append(inc / (bal - mint))
# 方案 B：池只按当期贡献分（零贡献 = 拿不到）
# 假设活跃账号中 20% 是贡献者，池全部给这部分人；普通持有者只承受通胀稀释
contrib_share = 0.20
gain_b_contrib = []
gain_b_idle = []
bal2 = CIRC
for y in range(YEARS):
    pool = FORFEIT * bal2
    mint = MINT * bal2
    bal2 += mint
    gain_b_contrib.append((pool + mint) / (bal2 - mint) / contrib_share)
    gain_b_idle.append(0.0)      # 零贡献：一分拿不到，只被通胀稀释

def fmt(lst): return "".join(f"{v:>9.1%}" for v in lst[:1] + lst[2:3] + lst[4:5])
print(f"  {'A 按余额比例分（含养号者）':<26}{fmt(gain_a)}{sum(gain_a):>10.0%}{'养号年化 = 池+通胀':>22}")
print(f"  {'B 只按当期贡献分（贡献者）':<26}{fmt(gain_b_contrib)}{'--':>10}{'需真实交付算力':>22}")
print(f"  {'B 只按当期贡献分（潜水者）':<26}{fmt(gain_b_idle)}{'--':>10}{'仅承担 5% 通胀':>22}")

print()
print("  → 若按余额比例分：任何账号只要「活下来」就白拿约 24%/年 —— 这是无风险套利，")
print("    会批量催生「每年一次最小活动」的养号，而养号同时污染 20% 抽样池。")
print("  → 若按当期贡献分：养号收益 ≈ 0，池子只付给真正交付带宽/存储/采集的节点。")
print("    「币 ≠ 票」与「币 = 报酬」两条同时成立，且不必依赖锁仓。")
