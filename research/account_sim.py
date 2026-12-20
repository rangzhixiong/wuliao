# -*- coding: utf-8 -*-
"""
账号体系的三项量化：
1. 忘记密码造成的账号流失（有/无恢复凭据）
2. 注册成本对批量注册攻击的抑制
3. 抽设备 vs 抽账号：投票权重偏差
"""
import random, math
random.seed(11)

# ---------- 1. 账号保留 ----------
YEAR_FORGET = 0.20          # 每年忘密码/丢设备概率（保守区间 0.15~0.30）
RECOVER_WORDS = 0.70        # 只有助记词：助记词也被弄丢/没抄
RECOVER_SOCIAL = 0.92       # 助记词 + 3 守护人任 2 可恢复

def retention(years, forget_rate, recover_rate, n=20000):
    """返回 years 年后仍可登录的账号比例"""
    alive = 0
    for _ in range(n):
        ok = True
        for _y in range(years):
            if random.random() < forget_rate:
                if random.random() > recover_rate:   # 恢复失败
                    ok = False
                    break
        if ok:
            alive += 1
    return alive / n

print("=" * 74)
print("[1] 账号流失：无服务器 = 没有找回密码（D14 已定：不提供找回，用户自负）")
print(f"    假设每年 {YEAR_FORGET:.0%} 的用户忘密码 / 丢设备")
print("    注：社交恢复一栏仅作对照，产品已决定不做（D14）")
print("=" * 74)
print(f"  {'恢复方式':<22} {'1年':>8} {'3年':>8} {'5年':>8}")
for name, r in [("无任何恢复凭据", 0.0),
                ("仅 12 词助记词", RECOVER_WORDS),
                ("助记词 + 社交恢复", RECOVER_SOCIAL)]:
    vals = [retention(y, YEAR_FORGET, r, n=12000) for y in (1, 3, 5)]
    print(f"  {name:<22} " + " ".join(f"{v:>7.1%}" for v in vals))

base = retention(3, YEAR_FORGET, 0.0, n=12000)
best = retention(3, YEAR_FORGET, RECOVER_SOCIAL, n=12000)
print(f"\n  3 年差额：{best-base:.1%} 的账号，若能恢复就不会永久消失")
print(f"  1000 个种子用户 3 年后：无恢复剩 {1000*base:.0f} 人，有恢复剩 {1000*best:.0f} 人")

# ---------- 2. 注册成本 vs 批量注册 ----------
print()
print("=" * 74)
print("[2] 一人一号 ⇄ 注册免费 = 没有意义，必须有注册成本")
print("    目标：让攻击者控制 20% 样本中的 21%（即把 0.80 阈值打穿）")
print("=" * 74)
SAMPLE = 2000                       # N=10000 时的 20% 样本
TARGET = math.ceil(SAMPLE * 0.21)   # 需要控制的账号数（>20% 即可翻转 0.80）

print(f"  样本 {SAMPLE} 个账号，攻破 0.80 阈值需控制约 {TARGET} 个账号")
print(f"\n  {'注册成本构成':<30} {'单位成本':>10} {'总成本':>12} {'可行性':>8}")
scen = [
    ("免费注册（仅手机号）", 1.0,  "短信 ~1 元"),
    ("邀请码（无价格，仅需活跃）", 8.0, "需养 8 个号"),
    ("邀请码 + 注册 PoW 30s", 30.0, "~30 秒/号"),
    ("邀请码 + 押金 50 币", 50.0, "押金可被罚没"),
]
for name, unit, note in scen:
    total = unit * TARGET
    verdict = "低成本" if total < 5000 else ("有摩擦" if total < 50000 else "昂贵")
    print(f"  {name:<30} {unit:>10.0f} {total:>12,.0f} {verdict:>8}")
print("\n  注：真正的防线不是单价，而是「邀请配额有限 + 押金可罚没」——")
print("      让攻击成本随规模超线性上升，而不是线性上升。")

# ---------- 3. 抽设备 vs 抽账号 ----------
print()
print("=" * 74)
print("[3] 20% 抽样：抽设备 vs 抽账号，权重偏差有多大")
print("=" * 74)
N_USERS = 10000
devs = []
for _ in range(N_USERS):
    r = random.random()
    d = 1 if r < 0.55 else 2 if r < 0.80 else 3 if r < 0.93 else 5
    devs.append(d)
total_dev = sum(devs)

def gini(xs):
    xs = sorted(xs); n = len(xs); s = sum(xs)
    if s == 0: return 0
    cum = sum((i + 1) * x for i, x in enumerate(xs))
    return (2 * cum) / (n * s) - (n + 1) / n

sel_dev = [0] * N_USERS
for i, d in enumerate(devs):
    for _ in range(d):
        if random.random() < 0.20:
            sel_dev[i] += 1

sel_acc = [1 if random.random() < 0.20 else 0 for _ in range(N_USERS)]

covered_dev = sum(1 for x in sel_dev if x > 0) / N_USERS
covered_acc = sum(sel_acc) / N_USERS
print(f"  总设备 {total_dev}，人均 {total_dev/N_USERS:.2f} 台")

def p_selected_by_device(d):
    return 1 - (1 - 0.20) ** d      # 至少有一台设备被抽中的概率

print(f"\n  按设备数看「这个人有没有进入审阅池」的概率：")
print(f"  {'设备数':>6} {'抽设备':>10} {'抽账号':>10} {'票权上限':>10}")
for d in (1, 2, 3, 5):
    print(f"  {d:>6} {p_selected_by_device(d):>9.1%} {'20.0%':>10} "
          f"{f'0~{d} 票':>10}")

print(f"\n  {'指标':<26} {'抽设备':>12} {'抽账号':>12}")
print(f"  {'被代表的人占比':<26} {covered_dev:>11.1%} {covered_acc:>11.1%}")
print(f"  {'单人票权上限':<26} {max(sel_dev):>12} {max(sel_acc):>12}")
print(f"  {'单人票权 P99':<26} "
      f"{sorted(sel_dev)[int(N_USERS*0.99)]:>12} "
      f"{sorted(sel_acc)[int(N_USERS*0.99)]:>12}")
print(f"  {'5 台设备者的被抽中概率':<26} {p_selected_by_device(5):>11.1%} {0.20:>11.1%}")

print("\n  5 设备用户 vs 1 设备用户，票权放大：")
print(f"    抽设备  {p_selected_by_device(5)/p_selected_by_device(1):.2f} 倍被代表概率，"
      f"最高 5 倍单次票权")
print(f"    抽账号  1.00 倍（所有人严格等权）")
print("\n  结论：抽账号把「设备数」这个可购买、可虚拟化的维度，从投票里彻底拿掉了。")
