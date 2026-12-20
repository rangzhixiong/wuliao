# -*- coding: utf-8 -*-
"""两类发放对象（审核 80% / 节点 20%）下的单价、币价与角色收益。
与 tokenomics.py 的口径一致：池子 100 币/年，工作量按三档规模。"""

POOL = 100.0
REV_SHARE, NODE_SHARE = 0.80, 0.20
UNIT = 100_000_000            # 1 币 = 10^8 基本单位

SCALE = [
    # name, 活跃账号, 投稿通过/年, 采集次/年, 存储 GB·月, 带宽 GB/年
    ("A 验证期", 1_000, 730, 3_650_000, 5_583, 4_562),
    ("B 小规模", 10_000, 7_300, 3_650_000, 5_583, 45_625),
    ("C 成长", 100_000, 73_000, 3_650_000, 5_583, 456_250),
]
ITEMS_YR = 1_040_250          # 采集入库条数/年
AUDIT = 0.01                  # 抽检率
K_REV = 50                    # 每条内容判定人数
PRICE = dict(crawl=0.001, st=0.10, bw=0.50, rev=0.20)   # 元

print("=" * 84)
print("[1] 年度工作量（判定量随投稿量增长，采集与存储与账号数无关）")
print("=" * 84)
print(f"  {'规模':<10}{'活跃账号':>9}{'投稿':>8}{'判定总量':>12}{'每账号/年':>10}{'每账号/月':>10}")
rows = []
for name, A, sub, crawl, st, bw in SCALE:
    rev = (sub + AUDIT * ITEMS_YR) * K_REV
    rows.append((name, A, rev, crawl, st, bw))
    print(f"  {name:<10}{A:>9,}{sub:>8,}{rev:>12,.0f}{rev/A:>10.0f}{rev/A/12:>10.2f}")

print()
print("=" * 84)
print("[2] 单价：80 币给判定，20 币给节点；节点池按当期成本占比再分")
print("=" * 84)
print(f"  {'规模':<10}{'币/次判定':>12}{'基本单位':>10}{'币/次采集':>12}{'币/GB·月':>11}{'币/GB':>11}")
rates = {}
for name, A, rev, crawl, st, bw in rows:
    r_rev = POOL * REV_SHARE / rev
    c = dict(crawl=crawl * PRICE["crawl"], st=st * PRICE["st"], bw=bw * PRICE["bw"])
    tot = sum(c.values())
    node = POOL * NODE_SHARE
    r_crawl = node * c["crawl"] / tot / crawl
    r_st = node * c["st"] / tot / st
    r_bw = node * c["bw"] / tot / bw
    rates[name] = dict(rev=r_rev, crawl=r_crawl, st=r_st, bw=r_bw,
                       cost=c, total=tot, A=A, revn=rev)
    print(f"  {name:<10}{r_rev:>12.3e}{r_rev*UNIT:>10,.0f}{r_crawl:>12.3e}"
          f"{r_st:>11.3e}{r_bw:>11.3e}")

print()
print("=" * 84)
print("[3] 币价 = 池子 / 年度总劳动成本（投稿不计酬，故不计入成本）")
print("=" * 84)
print(f"  {'规模':<10}{'审核成本':>11}{'节点成本':>10}{'总成本':>11}{'币价(元)':>10}{'市值(元)':>12}")
for name, A, rev, crawl, st, bw in rows:
    d = rates[name]
    c_rev = rev * PRICE["rev"]
    c_node = d["total"]
    tot = c_rev + c_node
    print(f"  {name:<10}{c_rev:>11,.0f}{c_node:>10,.0f}{tot:>11,.0f}{tot/POOL:>10,.0f}{tot:>12,.0f}")

print()
print("=" * 84)
print("[4] 单账号画像（A=1,000，币价按 A 档）")
print("=" * 84)
d = rates["A 验证期"]
px = (rates["A 验证期"]["revn"] * PRICE["rev"] + d["total"]) / POOL
roles = [
    ("被抽样审核者：557 次判定/年", d["rev"] * 557),
    ("常驻节点：100GB 存储 + 2TB/年 带宽", d["st"] * 100 * 12 + d["bw"] * 2000),
    ("采集节点：500 次抓取/天", d["crawl"] * 500 * 365),
    ("纯读者：只读不判", 0.0),
]
print(f"  {'角色':<34}{'币/年':>10}{'折元':>10}{'占池子':>9}")
for lab, v in roles:
    print(f"  {lab:<34}{v:>10.3f}{v*px:>10,.0f}{v/POOL*100:>8.2f}%")
cap = POOL * NODE_SHARE * 0.10
print(f"\n  节点常驻者计算值 {roles[1][1]:.2f} 币，超过单账号上限 {cap:.1f} 币（节点池 10%），实际按 {cap:.2f} 币结算")
print(f"  人均（100 币 / 1000 账号）= {POOL/1000:.2f} 币 ≈ ¥{POOL/1000*px:,.0f}/年")

print()
print("=" * 84)
print("[5] 均摊的活性风险：每账号年判定量决定被动失活率")
print("=" * 84)
print(f"  {'每账号/年':>10}{'λ(90天)':>10}{'当季未被抽到':>13}{'年内被动失活':>14}")
import math
for per in (557, 89, 42, 18, 6):
    lam = per / 4
    miss = math.exp(-lam)                     # 一个季度内一次也没被抽到
    year = 1 - (1 - miss) ** 4                # 四个季度都要被抽到才算全年活跃
    print(f"  {per:>10}{lam:>10.2f}{miss:>12.2%}{year:>13.2%}")
print("  「年内被动失活」= 至少一个季度完全没被抽到 → 90 天无参与 → 退出抽样框")
