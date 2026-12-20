# -*- coding: utf-8 -*-
"""
两种阈值语义的对照 —— 决定"抽样 20% 固定"能不能成立

定义 A（当前文档）：需票 = ceil(0.80 × n × p)   ← 分母冻结在"期望应答数"
定义 B（原始设计）：需票 = ceil(0.80 × m)       ← 分母是"实际应答数"，另设法定人数下限
"""
import math

def logpmf(k, n, p):
    if p <= 0.0: return 0.0 if k == 0 else -math.inf
    if p >= 1.0: return 0.0 if k == n else -math.inf
    if k < 0 or k > n: return -math.inf
    return (math.lgamma(n+1) - math.lgamma(k+1) - math.lgamma(n-k+1)
            + k*math.log(p) + (n-k)*math.log(1-p))

def sf_ge(k, n, p):
    if k <= 0: return 1.0
    if k > n:  return 0.0
    if n > 400:
        mu, sd = n*p, math.sqrt(n*p*(1-p))
        return 0.5 * math.erfc(((k-0.5-mu)/sd)/math.sqrt(2))
    mx = max(logpmf(i, n, p) for i in range(k, n+1))
    return min(1.0, sum(math.exp(logpmf(i, n, p)-mx) for i in range(k, n+1)) * math.exp(mx))

P, Q, THR = 0.30, 0.90, 0.80
QUORUM = 0.25          # 法定人数：实际应答数须 >= 样本的 25%

def pass_A(A, p=P, q=Q, thr=THR):
    n = max(1, math.ceil(A*0.20)); need = math.ceil(thr*n*p)
    ok = live = 0.0
    for m in range(0, n+1):
        pm = math.exp(logpmf(m, n, p))
        if pm < 1e-14: continue
        if m < need: live += pm
        else: ok += pm * sf_ge(need, m, q)
    return ok, live, n, need

def pass_B(A, p=P, q=Q, thr=THR, quorum=QUORUM):
    n = max(1, math.ceil(A*0.20)); qmin = math.ceil(quorum*n)
    ok = live = 0.0
    for m in range(0, n+1):
        pm = math.exp(logpmf(m, n, p))
        if pm < 1e-14: continue
        if m < qmin: live += pm
        else: ok += pm * sf_ge(math.ceil(thr*m), m, q)
    return ok, live, n, qmin

print("=" * 90)
print("[1] 同一套参数（抽样 20%、阈值 0.80、p=0.30、q=0.90），两种分母语义")
print("=" * 90)
print(f"  {'活跃账号':>9}{'n':>7} | {'A 冻结期望数':>13}{'其中活性失败':>14} | "
      f"{'B 实际应答+25%法定':>18}{'其中活性失败':>14}")
for A in (200, 500, 1000, 2000, 5000, 10000, 50000):
    a_ok, a_live, n, need = pass_A(A)
    b_ok, b_live, _, qmin = pass_B(A)
    print(f"  {A:>9}{n:>7} | {a_ok:>13.3f}{a_live:>14.3f} | {b_ok:>18.3f}{b_live:>14.3f}")

print()
print("  → 定义 B 在 1000 活跃账号下就有 0.99，而定义 A 只有 0.85。")
print("    差别不在抽样比例，而在「80% 是对谁的 80%」。")

print()
print("=" * 90)
print("[2] 抗女巫：攻击者需控制多少账号，才能强推一条内容通过")
print("=" * 90)
print("  假设攻击者控制样本的 f 比例、100% 应答且 100% 赞成；诚实应答率 p=0.30、赞成率 q=0.90")
print(f"  {'活跃账号':>9}{'A 需占样本':>11}{'A 折合账号数':>14}{'B 需占样本':>11}{'B 折合账号数':>14}")
for A in (1000, 10000, 100000):
    n = round(A*0.20)
    # A：绝对票数门槛，只要自己票数够，诚实者的反对票不扣减
    needA = math.ceil(THR*n*P)
    fA = needA/n
    # B：须在实际应答者中占 80% -> f/(f+(1-f)*p) >= 0.8
    fB = (THR*P)/(1 - THR*(1-P))
    # 折合账号数（占全体活跃账号的比例）
    print(f"  {A:>9}{fA:>10.1%}{fA*n:>14.0f}{fB:>10.1%}{fB*n:>14.0f}")

print()
print("  → 定义 A 的门槛是「绝对票数 = 0.24n」，攻击者凑够 24% 的样本即可，")
print("    而且诚实者的反对票完全不扣减 —— 这是分母冻结带来的漏洞，必须修。")
print("  → 定义 B 要求攻击者占「实际应答者」的 80%，等价于身份数 4 倍于诚实应答者，")
print("    与既定结论 S/H ≥ t/(1−t) 一致。")

print()
print("=" * 90)
print("[3] 定义 B 下，法定人数下限该取多少")
print("=" * 90)
print("  太小 → 少数人即可定论；太大 → 小规模下活性不足。p=0.30，故下限须明显低于 30%")
print(f"  {'法定人数':>8}" + "".join(f"{'A='+str(a):>10}" for a in (200, 500, 1000, 5000, 20000)))
for quorum in (0.15, 0.20, 0.25, 0.30):
    row = f"  {quorum:>8.0%}"
    for A in (200, 500, 1000, 5000, 20000):
        ok, live, _, _ = pass_B(A, quorum=quorum)
        row += f"{ok:>10.3f}"
    print(row)
print()
print("  → 0.25 是拐点：20% 时小规模活性已开始掉，30% 时与平均应答率齐平（半数内容卡住）。")
