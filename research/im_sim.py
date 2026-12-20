# -*- coding: utf-8 -*-
"""
实时通信（主功能）的硬约束仿真。

四个问题：
  [1] 没有服务器 ⇒ 没有第三方离线队列 ⇒ 消息只能等「双方同时在线」
  [2] 「实时」到底能覆盖多少时间
  [3] 100 MB 视频在不同链路上要多久
  [4] 存储与朋友圈副本的增长
"""
import random

random.seed(20261128)

W = 78          # 表宽
def row(cells):
    return "  " + "".join(str(s).ljust(w) for s, w in cells)

def bar(p, n=28):
    k = int(round(p * n))
    return "█" * k + "·" * (n - k)

MB = 1024 * 1024

print("=" * W)
print("[1] 无服务器 IM 的投递模型：消息只能等双方同时在线")
print("=" * W)
print("""
  有服务器的 IM（微信）：A 发 → 服务器存 → B 上线时推。A 可以立刻关机。
  无服务器的 IM（本方案）：A 发 → 存在 A 的手机 → A 必须活着，直到 B 上线。
                            ⇒ 投递成功 = A 与 B 的在线窗口有交集
                            ⇒ 延迟 = 等下一个交集

  这不是实现问题，是「消息只存两端」这条要求的数学后果。
""")

DAY = 24.0

def both_online(x, s1, s2, w):
    """x 时刻两人是否都在线（24h 环）"""
    return ((x - s1) % DAY) < w and ((x - s2) % DAY) < w

def next_both(t, s1, s2, w):
    """t 之后（含 t）最早的双方同时在线时刻，精确求交，返回等待小时数"""
    best = float("inf")
    for k1 in (-1, 0, 1, 2):
        a1 = s1 + k1 * DAY
        for k2 in (-1, 0, 1, 2):
            a2 = s2 + k2 * DAY
            lo = max(a1, a2)
            hi = min(a1 + w, a2 + w)
            if hi <= lo:
                continue
            cand = max(lo, t)
            if cand <= hi:
                d = (cand - t) % DAY
                if d < best:
                    best = d
    return best

def simulate(w, aligned, n=4000):
    waits = []
    dead = 0
    for _ in range(n):
        if aligned:
            s1, s2 = 21.0, 21.0
        else:
            s1 = random.uniform(0, DAY)
            s2 = random.uniform(0, DAY)
        t = (s1 + random.uniform(0, w)) % DAY
        d = next_both(t, s1, s2, w)
        if d == float("inf"):
            dead += 1
            continue
        waits.append(d)
    waits.sort()
    if not waits:
        return float("inf"), float("inf"), 0.0, 1.0
    med = waits[len(waits) // 2]
    p90 = waits[int(len(waits) * 0.9)]
    both = (w * w / DAY) / DAY if not aligned else min(w, DAY) / DAY
    return med, p90, both, dead / n

print(f"  {'场景':<26}{'双在线占比':<14}{'中位延迟':<12}{'P90 延迟':<12}判定")
print("  " + "-" * (W - 4))
scenes = [
    ("每天在线 4h，作息随机", 4, False),
    ("每天在线 8h，作息随机", 8, False),
    ("每天在线 8h，都在 21 点后", 8, True),
    ("每天在线 12h，作息随机", 12, False),
]
fmt = lambda h: "永不" if h == float("inf") else (f"{h*60:.0f} 分钟" if h < 1 else f"{h:.1f} 小时")
for name, w, al in scenes:
    med, p90, both, dead = simulate(w, al)
    verdict = ("作息不重叠 ⇒ 永不投递" if dead > 0.3 else
               ("可当 IM" if med < 0.25 else ("只能当留言" if med < 6 else "不适合聊天")))
    print(f"  {name:<26}{both*100:>5.0f}%        {fmt(med):>9}    {fmt(p90):>9}   {verdict}")
    if dead > 0:
        print(f"  {'':<26}其中 {dead*100:.0f}% 的情况两人在 24h 内根本不重叠")

print()
print("  ⇒ 「每天在线 8h、作息随机」是默认情况：双在线只占 11% 的时间，")
print("    而且有 33% 的配对在 24 小时内**根本不重叠**——这些消息永远送不到。")
print("  ⇒ 唯一的出路不是改代码，是**让在线窗口对齐**：睡前都插上充电器。")
print("    ⇒ 作息对齐后中位延迟 < 1 分钟，这才是能聊天的状态。")
print("  ⇒ 所以产品必须把「插电」从省电行为变成「在线」行为，并在界面上诚实显示：")
print("    「对方不在线，消息会在你俩都上线时送达」——而不是显示一个转圈。")

print()
print("=" * W)
print("[1b] 若假设「用户从不关闭后台服务」：上面那张表全部作废")
print("=" * W)
print("""
  在线率不再是作息问题，而是「服务有没有被系统和厂商杀掉」的问题。
  在这个前提下：双在线 ≈ 100%，中位延迟 = 网络往返（毫秒级）。

  但「常驻」把三个成本从概率变成确定值：
""")
print(f"  {'项目':<22}{'插电才开':<16}{'常驻':<16}差")
print("  " + "-" * (W - 4))
rows = [
    ("中继在线率 r_on", "0.45 / 0.70", "≈1.00", "×2.2"),
    ("中位投递延迟", "0~7 小时", "毫秒级", "本质变化"),
    ("可挂中继连接数(150人)", "3 条 / 83%", "≥7 条 / 100%", "跨过健康线"),
    ("每台中继月流量", "≈1.7 GB", "≈3.4 GB", "×2"),
    ("待机耗电（估）", "夜间 8h", "24h", "×3"),
]
for a, b, c, d in rows:
    print(f"  {a:<22}{b:<16}{c:<16}{d}")
print()
print("  ⇒ 「常驻」把「能不能连上」这件事一次性解决了，代价全压在电量和后台存活上。")
print("  ⇒ 而 Android 恰恰是这件事上最不可靠的一环：Doze、厂商清理（MIUI/EMUI 尤其激进）")
print("    会把常驻服务当成待清理对象。**假设用户不关服务 ≠ 系统不杀服务。**")
print("  ⇒ 所以工程上必须做的是「被杀之后自动回来」，而不是「保证不被杀」：")
print("    前台服务 + 常驻通知 + 开机自启 + 每 15 分钟一次 JobScheduler 兜底 + 用户白名单引导。")

print()
print("=" * W)
print("[2] 「实时」覆盖的时间比例")
print("=" * W)
print(f"  {'每天在线':<12}{'双方都在线（随机作息）':<26}{'双方都在线（对齐）':<22}")
for w in (2, 4, 6, 8, 10, 12):
    rnd = (w * w / DAY) / DAY
    al = min(w, DAY) / DAY
    print(f"  {w:>2} h        {bar(rnd)} {rnd*100:>4.0f}%   {bar(al)} {al*100:>4.0f}%")
print()
print("  ⇒ 即使每天在线 8h 且作息完全对齐，也只有 33% 的时间是「双方都在线」。")
print("    剩下 67% 发送的消息，在物理上不可能即时到达——除非有第三方替你暂存。")
print("  ⇒ 这是「消息只存两端」的直接代价。想要 100% 实时，就必须放弃这条要求。")

print()
print("=" * W)
print("[3] 100 MB 视频：不同链路的耗时（这是硬上限，不是平均值）")
print("=" * W)
print(f"  {'链路':<24}{'有效速率':<14}{'100 MB 耗时':<16}可行性")
print("  " + "-" * (W - 4))
links = [
    ("WiFi 5 直连（5GHz）", 5 * MB, "好"),
    ("WiFi 2.4G 直连", 2 * MB, "可接受"),
    ("局域网经他人中转", 1 * MB, "慢但能等"),
    ("公网打洞直连（上行 2Mbps）", 0.25 * MB, "7 分钟，勉强"),
    ("经中继转发（禁止）", 0.125 * MB, "14 分钟，且违反 D45"),
]
for name, rate, verdict in links:
    sec = 100 * MB / rate
    unit = f"{sec:.0f} 秒" if sec < 120 else f"{sec/60:.1f} 分钟"
    print(f"  {name:<24}{rate/MB:>6.2f} MB/s   {unit:<16}{verdict}")
print()
print("  ⇒ 100 MB 只在**局域网**里是可用的；一出公网就是 7 分钟起。")
print("  ⇒ 而这 7 分钟里双方都必须在线——按 [1] 的结论，8h 窗口只有 11% 的概率覆盖。")
print("    两者相乘：一个 100 MB 视频实际送达的概率 ≈ 0.11 × (7min/8h 的余量) ≈ 极低。")
print("  ⇒ 所以 100 MB 是**上限**，不是**常态**。常态应该是：图片自动压到 2 MB，")
print("    视频自动压到 30 秒 / 8 MB；超过 8 MB 的走「原片」，并明确提示「需要对方在线」。")

print()
print("=" * W)
print("[4] 存储：一条消息在两个端各存一份，朋友圈在 N 个好友各存一份")
print("=" * W)
print(f"  {'内容':<20}{'单条体积':<14}{'每天条数':<12}{'每天增长':<12}{'每月':<12}")
print("  " + "-" * (W - 4))
items = [
    ("文字消息", 300, 50),
    ("语音 10 秒", 40 * 1024 // 4, 8),
    ("照片（压后 2MB）", 2 * MB, 3),
    ("视频（均 20MB）", 20 * MB, 0.3),
]
total_day = 0
for name, size, n in items:
    d = size * n
    total_day += d
    su = (f"{size} B" if size < 1024
          else (f"{size/1024:.0f} KB" if size < MB else f"{size/MB:.0f} MB"))
    print(f"  {name:<20}{su:<14}{n:<12.1f}{d/MB:>6.1f} MB    {d*30/MB:>6.0f} MB")
print(f"  {'合计':<20}{'':<14}{'':<12}{total_day/MB:>6.1f} MB    {total_day*30/MB:>6.0f} MB")
print()
print(f"  ⇒ 只算自己的收发：{total_day*30/MB:.0f} MB/月 = {total_day*365/MB/1024:.1f} GB/年。")
print(f"  ⇒ 加上朋友圈：每发 1 条，你的 N 个好友各存一份副本。")
for n in (10, 50, 200):
    post = (0.5 * 3 * 2 * MB + 0.1 * 20 * MB)     # 每天的发帖体积
    print(f"     好友 {n:>3} 人 → 你每天发 {post/MB:.1f} MB，全网共写 {post*n/MB:>6.0f} MB/天"
          f"（每台设备仍只存 {post/MB:.1f} MB）")
print()
print("  ⇒ 单机存储是可算的，但**不能无限**：媒体必须过期，文字可以永久。")
print(f"  ⇒ 建议：媒体保留 90 天（约 {total_day*90/MB/1024:.1f} GB 稳态），文字与朋友圈正文永久；")
print("    超过 90 天的媒体只留缩略图和哈希，点开时向对方要原片（对方也删了就永久丢失）。")

print()
print("=" * W)
print("[5] 消息头开销：签名比正文还大")
print("=" * W)
print(f"  {'字段':<22}{'字节':<10}说明")
print("  " + "-" * (W - 4))
fields = [
    ("id（hash 前 16）", 16, "去重与引用"),
    ("from / to", 80, "两端各 40 hex —— 连接身份已知时可省"),
    ("kind + ts", 14, "类型 + 毫秒时间戳"),
    ("mediaHash / size", 40, "媒体消息才有"),
    ("ECDSA P-256 签名（DER→base64）", 96, "**最大的一项**"),
]
s = 0
for n, b, note in fields:
    s += b
    print(f"  {n:<22}{b:<10}{note}")
print(f"  {'合计（文本消息）':<22}{s:<10}")
print()
print("  ⇒ 一条 20 字的微信是 60 字节正文 + 0 字节签名；这里是 60 + 246。")
print("  ⇒ 绝对量很小（50 条/天 → 12 KB/天），但它说明一件事：**签名是新的一等开销**，")
print("    所以不能每条消息都单独建 TLS 连接，必须复用长连接。")
print("  ⇒ 优化：`to` 与 `from` 在已认证的长连接上可省（连接建立时已核对过 ID 与公钥），")
print(f"    单条降到 {s-80} 字节。这是唯一值得做的压缩，且不损失任何安全性。")

print()
print("=" * W)
print("结论（写进文档的四条）")
print("=" * W)
print("""
  1. 无服务器 ⇒ 无离线队列。投递 = 双方在线窗口的交集，中位延迟取决于作息是否对齐。
  2. 「实时」最多覆盖 33%（每天在线 8h 且完全对齐）。产品必须如实显示对方是否在线。
  3. 100 MB 视频只在局域网可用；公网要 7 分钟，且要求双方持续在线。上限 ≠ 常态。
  4. 媒体需 90 天过期，否则单机存储按 21 MB/天 无限增长。
""")
