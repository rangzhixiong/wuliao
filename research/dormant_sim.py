# -*- coding: utf-8 -*-
"""
休眠账号（1 年不登录）：权重清零 vs 代币回收，分别值多少
"""
import random
random.seed(5)

N = 10000

# 活跃度分层 + 持币量。关键假设：持币与历史贡献正相关（休眠的人本来就没赚到多少币）
rows = []
for _ in range(N):
    u = random.random()
    if u < 0.40:                      # 一年不登录 —— 资讯类年留存真实区间
        logins, act, tag = 0, 0.02, "休眠"
    elif u < 0.70:
        logins, act, tag = random.randint(1, 6), 0.15, "低频"
    elif u < 0.92:
        logins, act, tag = random.randint(7, 60), 0.50, "中频"
    else:
        logins, act, tag = random.randint(61, 365), 1.00, "高频"
    balance = act * random.lognormvariate(0, 0.9)
    rows.append((logins, act, balance, tag))

total = sum(r[2] for r in rows)
dorm = [r for r in rows if r[0] == 0]
live = [r for r in rows if r[0] > 0]

d_acc = len(dorm) / N
d_bal = sum(r[2] for r in dorm) / total
avg_d = sum(r[2] for r in dorm) / len(dorm)
avg_l = sum(r[2] for r in live) / len(live)

print("=" * 74)
print("[1] 休眠账号到底有多少币")
print("=" * 74)
print(f"  休眠账号占比          {d_acc:>7.1%}    ({len(dorm)} / {N})")
print(f"  休眠账号持币占比      {d_bal:>7.1%}")
print(f"  人均余额  休眠 {avg_d:.4f}  活跃 {avg_l:.4f}   比值 {avg_d/avg_l:.2f}x")
print(f"\n  → 账号数占 {d_acc:.0%}，币只占 {d_bal:.0%}。")
print(f"    因为休眠的人本来就没赚到多少——回收量远小于直觉。")

print()
print("=" * 74)
print("[2] 回收后，每个活跃用户能多分多少")
print("=" * 74)
pool = sum(r[2] for r in dorm)
per_live = pool / len(live)
print(f"  可回收池子            {pool/total:>7.1%} 的流通量")
print(f"  摊给 {len(live)} 个活跃账号 → 每人 +{per_live/avg_l:>6.2%} 的自身余额")
print(f"  等价于一次 {pool/total:.1%} 的再分配，一次性，不可持续")
print(f"  对比 D8 的 5% 年通胀  →  回收池 ≈ {pool/total/0.05:.2f} 年的通胀预算")
print(f"\n  → 一次性收益不到半年通胀的量。而代价是这 {d_acc:.0%} 的人永不回来。")

print()
print("=" * 74)
print("[3] 不清零权重的安全代价：休眠账号 = 僵尸票仓")
print("=" * 74)
need = 0.21
print(f"  20% 样本内打穿 0.80 阈值，需控制样本的 {need:.0%}")
print(f"  休眠账号占全体 {d_acc:.0%}，若私钥被打包买走 / 批量恢复：")
print(f"    可动用的投票身份 = {d_acc:.0%} of 全体 = 样本的 {d_acc:.0%}")
print(f"    是所需 {need:.0%} 的 {d_acc/need:.1f} 倍 → 单靠僵尸号即可翻转任意争议内容")
print(f"\n  → 这才是「不计权重」的真正理由：不是为了省钱，是拆掉这个票仓。")

print()
print("=" * 74)
print("[4] 折中方案：冻结使用权，不划走本金")
print("=" * 74)
print(f"  冻结后可用于质押/出块的量 = {d_bal:.1%} 的流通量")
print(f"  若这部分用于 PoS 质押，年化收益按 8% 计，租金进奖励池 = {d_bal*0.08:.2%} 流通量/年")
print(f"  对比 5% 通胀预算：相当于多出 {d_bal*0.08/0.05:.1%} 的奖励来源，且零争议")
print(f"  用户回来：本金一分不少，只损失冻结期的收益与投票权")
