# -*- coding: utf-8 -*-
"""
relay_mandatory.py — 中继「默认开且不可关闭」与「可关闭」的差别

统一口径（全文只用这一套，避免 r 一会儿是"离线率"一会儿是"在线率"）：

  q      = 一个节点「NAT 类型允许被公网连上」的概率（网络属性，不是选择）
  p_off  = 若给开关，用户会关掉它的比例
  q_eff  = q * (1 - p_off)          ← 真正愿意且能够当值守中继的比例
  r_on   = 单台可当中继的节点「此刻在线」的概率（手机：白天 0.45，夜间充电 0.70）

客户端同时维持 k 条中继连接，任一条活着就能用：
  A(k) = 1 - (1 - r_on)^k

池子里此刻在线的台数决定你能维持几条：
  k_max = floor(N * q_eff * r_on)
"""

import math

def p_at_least_one(n, q):
    return 1 - (1 - q) ** n

def n_for(target, q):
    if q <= 0:
        return 10 ** 9
    return math.ceil(math.log(1 - target) / math.log(1 - q))

def avail(k, r_on):
    return 1 - (1 - r_on) ** k

def k_for(target, r_on):
    return math.ceil(math.log(1 - target) / math.log(1 - r_on))

DAY, NIGHT = 0.45, 0.70

print("=" * 96)
print("[1] 达到 95% 把握「网络里至少有 1 台可当中继的节点」需要多少人")
print("=" * 96)
print(f"  {'q':>6}{'可关闭(p=0.5)':>16}{'不可关闭':>14}{'差额':>10}  备注")
for q in (0.10, 0.05, 0.03, 0.01):
    n_off = n_for(0.95, q * 0.5)
    n_on = n_for(0.95, q)
    note = "q=5% 是乐观值，M1.8 必须实测" if abs(q - 0.05) < 1e-9 else ""
    print(f"  {q:>6.2f}{n_off:>14} 人{n_on:>11} 人{n_off - n_on:>9} 人  {note}")
print()
print("  ⇒ 一半人关掉，「有 1 台」的门槛就从 59 人涨到 119 人。")

print()
print("=" * 96)
print("[2] 「有 1 台」没有意义：要看你能同时挂几条")
print("=" * 96)
print("  A(k) = 1-(1-r_on)^k，即 k 条连接中至少一条在线的概率")
print()
print(f"  {'k 条连接':>10}{'白天 r=0.45':>14}{'夜间 r=0.70':>14}  评价")
for k in range(1, 8):
    a, b = avail(k, DAY), avail(k, NIGHT)
    v = "一断就失联" if k == 1 else ("可用" if a >= 0.90 else ("勉强" if a >= 0.80 else "不够"))
    print(f"  {k:>10}{a*100:>13.0f}%{b*100:>13.0f}%  {v}")
print()
print(f"  ⇒ 白天 k=5 时 {avail(5, DAY)*100:.0f}%、k=6 时 {avail(6, DAY)*100:.0f}%；夜间 k=3 就 {avail(3, NIGHT)*100:.0f}%。")
print("  ⇒ 所以健康线取「能挂住 6 条」（白天 97%），夜间 3 条已够——同一个 k 在昼夜两套在线率下都成立。")

print()
print("=" * 96)
print("[3] 规模 → 能挂几条 → 实际可用率")
print("=" * 96)
print(f"  {'规模 N':>7}{'方案':>10}{'q_eff':>7}{'池子在线(白天)':>15}{'可挂 k':>8}{'A(k)':>8}{'夜间 A':>8}{'判定':>8}")
for n, q, tag in ((50, 0.05, "不可关闭"), (50, 0.025, "可关闭"),
                  (150, 0.05, "不可关闭"), (150, 0.025, "可关闭"),
                  (500, 0.05, "不可关闭"), (500, 0.025, "可关闭"),
                  (2000, 0.05, "不可关闭"), (2000, 0.025, "可关闭")):
    online_day = n * q * DAY
    k = max(0, int(math.floor(online_day)))
    a_day = avail(k, DAY) if k else 0.0
    a_night = avail(k, NIGHT) if k else 0.0
    v = "碎" if a_day < 0.70 else ("勉强" if a_day < 0.90 else "够")
    print(f"  {n:>7}{tag:>10}{q:>7.3f}{online_day:>15.1f}{k:>8}{a_day*100:>7.0f}%{a_night*100:>7.0f}%{v:>8}")
print()
print("  ⇒ 150 人：可关闭只能挂 1 条（45% 可用），不可关闭能挂 3 条（83%）。")
print("  ⇒ 500 人：两者都能挂 5 条以上（95%+），开关的影响被规模吃掉。")
print("  ⇒ 临界区间是 100~500 人——正是从验证期走到 M2 的那一段。")

print()
print("=" * 96)
print("[4] 无开关的代价：不是流量，是「没得选」")
print("=" * 96)
rows4 = [
    ("替人转发（仅插电+WiFi，上限 50 MB/天）", "1~5 MB/天", "50 MB/天", "相当于每月发 30 条微信"),
    ("常驻通知（前台服务保活）", "常驻", "—", "Android 后台被杀 ⇒ 必须有，这是「不可关」的可见形态"),
    ("不落盘、不解析", "0", "—", "只转发加密帧；但能看到「谁的 IP 在转发」（19.15）"),
]
print(f"  {'项目':>32}{'典型':>12}{'上限':>10}  {'说明':<40}")
for name, typ, cap, note in rows4:
    print(f"  {name:>32}{typ:>12}{cap:>10}  {note:<40}")
print()
print("  ⇒ 流量不是用户感知点。会被感知的只有两样：常驻通知、低端机待机耗电。")
print("  ⇒ 「不能关」的正确表述是「默认且不可配置」——用户仍有两个物理出口：")
print("     不插电、不连 WiFi。第三个出口是卸载，那是这个选择的真实代价。")

print()
print("=" * 96)
print("[5] 结论")
print("=" * 96)
d50 = 50 * 0.05 * DAY
print(f"""  ① 取消开关把「95% 把握有 1 台中继」的门槛从 {n_for(0.95, 0.025)} 人压回 {n_for(0.95, 0.05)} 人（q=5%）。
  ② 真正有意义的指标是「能挂几条连接」：150 人时从 k=1（{avail(1, DAY)*100:.0f}%）
     变成 k=3（{avail(3, DAY)*100:.0f}%）；500 人时两者都到 k≥5（{avail(5, DAY)*100:.0f}%）。
     所以这个决定的价值集中在 100~500 人这一段。
  ③ 它买不到 50 人以下：池子白天只有 {d50:.1f} 台在线，只挂得住 1 条（{avail(1, DAY)*100:.0f}%）。冷启动照碎。
  ④ 代价集中在常驻通知与低端机待机耗电。流量不是问题，可以忽略。""")
