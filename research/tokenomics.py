# -*- coding: utf-8 -*-
"""
代币经济模型 v2：固定总量 100 + 年增发 5%，全部进入奖金池，
按可验证贡献（采集 / 存储 / 带宽 / 资讯 / 审核）分配。

输出六组数字：
  [1] 供应与池子（10 年）
  [2] 池子来源拆分：增发 vs 罚没
  [3] 年度工作量（三档规模）
  [4] 分配权重：按成本回收 vs 成本 85% + 算力补贴 15%
  [5] 单位报酬率（可直接写进代码）
  [6] 一个诊断数：币价 = 池子 / 年度总劳动成本
  [7] 固定发行 ⇄ 工作量增长：单位报酬的衰减
  [8] 单账号收益画像与上限
"""

import math

S0, G, YEARS, F = 100.0, 0.05, 10, 0.20     # 首年总量 / 年增发 / 年数 / 年罚没率

# ---------------------------------------------------------------- [1][2]
def schedule():
    S = [S0 * (1 + G) ** t for t in range(YEARS)]          # 年末总供应
    emission = [S[0]] + [S[t] - S[t - 1] for t in range(1, YEARS)]
    forfeit = [0.0] + [F * S[t - 1] for t in range(1, YEARS)]
    pool = [e + f for e, f in zip(emission, forfeit)]
    return S, emission, forfeit, pool


S, EM, FO, POOL = schedule()

print("=" * 92)
print("[1][2] 供应与奖金池（首年 100 币，年增发 5%，年罚没 20% 流通量）")
print("=" * 92)
print(f"  {'年':>3}{'年末总供应':>12}{'当年增发':>10}{'罚没入池':>10}{'池子合计':>10}"
      f"{'增发占比':>9}{'累计发放':>10}")
cum = 0.0
for t in range(YEARS):
    cum += POOL[t]
    print(f"  {t+1:>3}{S[t]:>12.2f}{EM[t]:>10.2f}{FO[t]:>10.2f}{POOL[t]:>10.2f}"
          f"{EM[t]/POOL[t]:>9.1%}{cum:>10.1f}")
print(f"\n  10 年累计发放 {cum:.1f} 币，其中增发 {sum(EM):.1f}（{sum(EM)/cum:.0%}）、"
      f"罚没 {sum(FO):.1f}（{sum(FO)/cum:.0%}）")
print("  → 池子的六成来自「365 天未登录者被罚没的余额」，不是通胀。")
print("    含义：币的奖励规模由「流失率」决定，与「增发率」关系不大。")

# ---------------------------------------------------------------- [3]
SRC_YR = 365
SOURCES = 5000
CRAWL_YR = SOURCES * 2 * SRC_YR                 # 每日 2 次
ITEMS_DAY = 3000
ITEMS_YR = ITEMS_DAY * SRC_YR * 0.95            # 去重后入库
MB_PER_ITEM = 670 / 1024                        # KB -> MB, 正文 20 + 3 图 600 + 评论 50
EC = 1.4                                        # (10,4) 纠删码放大
MB_PER_ACCT_DAY = 12.8                          # 多分辨率后的人均日流量
AUDIT = 0.01                                    # 采集内容抽检比例
K_REV = 50                                      # 每条内容审阅人数

def workload(A):
    sub_passed = 0.002 * A * SRC_YR             # 活跃账号中 0.2% 每天投稿 1 条且通过
    audited = AUDIT * ITEMS_YR
    judgments = (sub_passed + audited) * K_REV
    gb_stored = (ITEMS_YR * MB_PER_ITEM * EC / 1024) / 2      # 年内平均存量（GB）
    gb_month = gb_stored * 12
    gb_bw = A * MB_PER_ACCT_DAY * SRC_YR / 1024
    return dict(sub=sub_passed, rev=judgments, crawl=CRAWL_YR,
                st_gbm=gb_month, bw_gb=gb_bw, items=ITEMS_YR)

SCALE = [("A 验证期", 1_000), ("B 小规模", 10_000), ("C 成长", 100_000)]
W = {name: workload(A) for name, A in SCALE}

print()
print("=" * 92)
print("[3] 年度工作量（与活跃账号数相关；采集与入库量由源数量决定，与人数无关）")
print("=" * 92)
print(f"  {'规模':>10}{'活跃账号':>10}{'采集次数':>12}{'入库条数':>12}{'投稿通过':>10}"
      f"{'审核判定':>12}{'存储GB月':>11}{'带宽GB':>10}")
for name, A in SCALE:
    w = W[name]
    print(f"  {name:>10}{A:>10,}{w['crawl']:>12,.0f}{w['items']:>12,.0f}"
          f"{w['sub']:>10,.0f}{w['rev']:>12,.0f}{w['st_gbm']:>11,.0f}{w['bw_gb']:>10,.0f}")

# ---------------------------------------------------------------- [4]
# 单位外部成本（人民币），三种情景
SCEN = {
    "低人力": dict(item=5.0,  rev=0.05, bw=0.20, st=0.06, crawl=0.0005),
    "基准":   dict(item=20.0, rev=0.20, bw=0.50, st=0.10, crawl=0.0010),
    "高人力": dict(item=100.0, rev=0.50, bw=0.80, st=0.15, crawl=0.0020),
}
KEYS = [("采集", "crawl"), ("存储", "st_gbm"), ("带宽", "bw_gb"),
        ("资讯", "sub"), ("审核", "rev")]
CK = {"采集": "crawl", "存储": "st", "带宽": "bw", "资讯": "item", "审核": "rev"}

print()
print("=" * 92)
print("[4] 成本结构：谁在消耗真实的资源（基准情景，A=1,000）")
print("=" * 92)
w = W["A 验证期"]; c = SCEN["基准"]
cost = {k: w[wk] * c[CK[k]] for k, wk in KEYS}
tot = sum(cost.values())
print(f"  {'类别':>6}{'年度量':>14}{'单价(元)':>10}{'年度成本(元)':>14}{'成本占比':>10}")
for k, wk in KEYS:
    print(f"  {k:>6}{w[wk]:>14,.0f}{c[CK[k]]:>10.4f}{cost[k]:>14,.0f}{cost[k]/tot:>10.1%}")
print(f"  {'合计':>6}{'':>14}{'':>10}{tot:>14,.0f}{1.0:>10.0%}")
print()
print("  三种情景下的成本占比（A=1,000）：")
print(f"  {'情景':>8}" + "".join(f"{k:>9}" for k, _ in KEYS))
for sname, sc in SCEN.items():
    cc = {k: w[wk] * sc[CK[k]] for k, wk in KEYS}
    tt = sum(cc.values())
    print(f"  {sname:>8}" + "".join(f"{cc[k]/tt:>9.1%}" for k, _ in KEYS))

# ---------------------------------------------------------------- [5]
# 方案一：纯成本回收；方案二：成本项 85% + 算力补贴 15%
def allocate(A, scen, subsidy=0.15):
    w = workload(A); c = SCEN[scen]
    cc = {k: w[wk] * c[CK[k]] for k, wk in KEYS}
    tt = sum(cc.values())
    cost_share = {k: cc[k] / tt for k, _ in KEYS}
    if subsidy <= 0:
        w1 = dict(cost_share); w2 = dict(cost_share)
    else:
        w2 = {k: cost_share[k] * (1 - subsidy) for k, _ in KEYS}
        w2["带宽"] += subsidy * 2 / 3
        w2["存储"] += subsidy * 1 / 3
        w1 = dict(cost_share)
    return A, w, cc, tt, w1, w2

print()
print("=" * 92)
print("[5] 分配权重与单位报酬率（池子 = 第 1 年 100 币，基准情景）")
print("=" * 92)
for sname, sc in SCEN.items():
    print(f"\n  ── 情景：{sname} ──")
    print(f"  {'规模':>9}{'池子(币)':>9}" + "".join(f"{k:>9}" for k, _ in KEYS))
    for name, A in SCALE:
        _, w, cc, tt, w1, w2 = allocate(A, sname)
        print(f"  {name:>9}{POOL[0]:>9.0f}" + "".join(f"{w2[k]:>9.1%}" for k, _ in KEYS))
    print("  单位报酬率（方案二：成本 85% + 算力补贴 15%）：")
    print(f"  {'规模':>9}{'币/次采集':>12}{'币/GB月':>12}{'币/GB':>12}"
          f"{'币/条资讯':>12}{'币/次审核':>12}")
    for name, A in SCALE:
        _, w, cc, tt, w1, w2 = allocate(A, sname)
        print(f"  {name:>9}"
              f"{POOL[0]*w2['采集']/w['crawl']:>12.3e}"
              f"{POOL[0]*w2['存储']/w['st_gbm']:>12.3e}"
              f"{POOL[0]*w2['带宽']/w['bw_gb']:>12.3e}"
              f"{POOL[0]*w2['资讯']/w['sub']:>12.3e}"
              f"{POOL[0]*w2['审核']/w['rev']:>12.3e}")

# ---------------------------------------------------------------- [6]
print()
print("=" * 92)
print("[6] 一个诊断数：币价 = 池子 / 年度总劳动成本")
print("  含义：池子只有这么多币，要覆盖这么多真实劳动，币的单价就被唯一确定。")
print("       总额固定时，「发多少币」不改变分配，只改变单位面值。")
print("=" * 92)
print(f"  {'规模':>10}{'情景':>8}{'年度总成本(元)':>16}{'第1年池子':>10}{'隐含币价(元)':>13}"
      f"{'总量市值(万元)':>14}")
for name, A in SCALE:
    for sname in SCEN:
        _, w, cc, tt, w1, w2 = allocate(A, sname)
        price = tt / POOL[0]
        print(f"  {name:>10}{sname:>8}{tt:>16,.0f}{POOL[0]:>10.0f}{price:>13,.0f}"
              f"{price*S0/1e4:>14,.1f}")

# ---------------------------------------------------------------- [7]
print()
print("=" * 92)
print("[7] 固定发行 ⇄ 工作量增长：单位报酬的衰减")
print("  增发只有 5%/年，但工作量随用户数线性增长 ⇒ 同一份劳动分到的币逐年变少。")
print("=" * 92)
print(f"  {'对比':>28}{'工作量倍数':>12}{'池子倍数':>10}{'单位报酬变化':>14}")
pairs = [("A(1k) → B(10k)", "A 验证期", "B 小规模"),
         ("A(1k) → C(100k)", "A 验证期", "C 成长"),
         ("B(10k) → C(100k)", "B 小规模", "C 成长")]
for tag, n1, n2 in pairs:
    r = W[n2]["bw_gb"] / W[n1]["bw_gb"]
    pool_r = POOL[0] / POOL[0]
    print(f"  {tag:>28}{r:>12.0f}x{pool_r:>10.1f}x{1/r:>13.2%}")
print()
print("  → 若工作量涨 10 倍、池子不变，则同一份带宽/存储的报酬降到 1/10。")
print("    补偿只能来自币价上涨。这是「固定发行」的必然结果，不是设计缺陷：")
print("    比特币的矿工收入也靠这个机制，代价是后期必须靠手续费接棒。")


# ---------------------------------------------------------------- [9]
print()
print("=" * 92)
print("[9] 算力层能养活几个节点（每台按 100GB 存储 + 2TB/年 带宽计）")
print("  关键：存储需求由「内容条数」决定，与用户数无关；带宽需求才随用户数增长。")
print("=" * 92)
print(f"  {'规模':>10}{'存储节点':>10}{'带宽节点':>10}{'单节点占该类池子上限':>22}")
for name, A in SCALE:
    w = workload(A)
    phys_gb = w['st_gbm'] / 12 * 1.0          # GB-month / 12 = GB 存量
    n_st = phys_gb / 100
    n_bw = w['bw_gb'] / 2000
    print(f"  {name:>10}{n_st:>10.1f}{n_bw:>10.1f}"
          f"{max(1/max(n_st,1e-9), 1/max(n_bw,1e-9)):>21.1%}")
print()
print("  → A=1,000 时，全网的存储+带宽需求约等于 3~7 台机器。")
print("    这意味着 15% 的算力补贴会集中到极少数运营者手里（近似垄断租金）。")
print("    必须加「单账号不超过该类池子 10%」的上限，强制至少 10 个独立运营者分摊。")

# ---------------------------------------------------------------- [10]
print()
print("=" * 92)
print("[10] 三种发行曲线：单位报酬能否稳住")
print("=" * 92)
def pool_at(rate_fn, years=10):
    supply, out = 100.0, [100.0]
    for t in range(1, years):
        g = rate_fn(t)
        prev = supply
        supply *= (1 + g)
        out.append(supply * g + F * prev)
    return out, supply

curves = {
    "A 固定 5%（本方案）": lambda t: 0.05,
    "B 前 5 年 20%，后 5%": lambda t: 0.20 if t <= 5 else 0.05,
}
print(f"  {'曲线':>20}{'第1年池子':>11}{'第5年池子':>11}{'第10年池子':>11}{'10年末总量':>11}")
for k, fn in curves.items():
    p_, sup = pool_at(fn)
    print(f"  {k:>20}{p_[0]:>11.0f}{p_[4]:>11.1f}{p_[9]:>11.1f}{sup:>11.1f}")

print()
print("  工作量的现实增长：1,000 → 100,000 活跃账号约 3~5 年，工作量涨 100 倍。")
print("  要让单位报酬不变，池子也得涨 100 倍 ⇒ 年增发必须 >200%，任何固定比例都做不到。")
print("  → 结论：单位报酬逐年下降是数学必然，只能靠币价上涨补偿；")
print("    「早期贡献者拿到更多币」不是 bug，是风险补偿。")

# ---------------------------------------------------------------- [8]
print()
print("=" * 92)
print("[8] 单账号年收益画像（A=1,000，基准情景，池子 100 币）")
print("=" * 92)
_, w, cc, tt, w1, w2 = allocate(1000, "基准")
rate = dict(
    crawl=POOL[0] * w2["采集"] / w["crawl"],
    st=POOL[0] * w2["存储"] / w["st_gbm"],
    bw=POOL[0] * w2["带宽"] / w["bw_gb"],
    item=POOL[0] * w2["资讯"] / w["sub"],
    rev=POOL[0] * w2["审核"] / w["rev"],
)
roles = [
    ("纯读者：每天投 5 票",                    rate["rev"] * 5 * 365),
    ("审查者：每天 20 条判定",                 rate["rev"] * 20 * 365),
    ("投稿者：每周 1 条被采纳",                rate["item"] * 52),
    ("常驻节点：100GB 存储 + 2TB/年 带宽",     rate["st"] * 100 * 12 + rate["bw"] * 2000),
    ("采集节点：每天 500 次抓取",              rate["crawl"] * 500 * 365),
]
print(f"  {'角色':>30}{'年收益(币)':>12}{'占池子':>9}{'按隐含币价折元':>16}")
price = tt / POOL[0]
for name, v in roles:
    print(f"  {name:>30}{v:>12.4f}{v/POOL[0]:>9.2%}{v*price:>16,.0f}")

print(f"\n  参考：全池 100 币 ÷ 1000 活跃账号 = 人均 {100/1000:.2f} 币；"
      f"隐含币价 ¥{price:,.0f}，人均年收益 ¥{100/1000*price:,.0f}")
print("  → 单账号年收益极低，说明「100 币/年」只够支付很小一部分劳动；")
print("    若想让它成为真实激励，只能靠币价上涨（第 7 段）或扩大池子。")
