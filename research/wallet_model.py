# -*- coding: utf-8 -*-
"""
比特币钱包模型搬到本项目：三个量化问题
  1) 口令熵 vs 离线爆破成本（Argon2id）
  2) salt 固定 vs 每账号随机 —— 一次攻击打穿全网 vs 只打一个
  3) 密钥密文分布式存储的体积；口令丢失即废弃的十年后果
"""

WORDLIST = 2048
LOG2W = 11.0                     # log2(2048)

# Argon2id 64MiB, t=3：单次约 100ms/核，受内存带宽限制，实际吞吐远低于暴力 SHA256
CORE_RATE = 10                   # 次/秒/核（64MiB 内存压力下，保守）
CORES = 256                      # 一台多卡服务器 256 并发
RATE = CORE_RATE * CORES

def human(sec):
    if sec < 1:      return f"{sec*1000:.0f} ms"
    if sec < 90:     return f"{sec:.0f} 秒"
    if sec < 5400:   return f"{sec/60:.0f} 分钟"
    if sec < 172800: return f"{sec/3600:.1f} 小时"
    if sec < 3.15e7: return f"{sec/86400:.1f} 天"
    y = sec / 3.15e7
    if y < 1e4:      return f"{y:.0f} 年"
    return f"{y:.1e} 年"

def entropy_words(n):
    return n * LOG2W

print("=" * 80)
print("[1] 口令强度 vs 离线爆破（Argon2id 64MiB t=3，256 核并行 = %.0f 次/秒）" % RATE)
print("=" * 80)
print(f"  {'口令形式':<22}{'熵(bit)':>9}{'组合数':>12}{'单账号耗时':>14}")
cases = [("系统生成 6 词", entropy_words(6)),
         ("系统生成 4 词", entropy_words(4)),
         ("用户自编（常见）", 28),
         ("用户自编（强）", 40)]
for name, bits in cases:
    combos = 2 ** bits
    sec = combos / 2 / RATE          # 期望试一半
    print(f"  {name:<22}{bits:>9.1f}{combos:>12.2e}{human(sec):>14}")

print()
print("  注：Argon2id 把单次成本抬到 100ms，是人类可接受、机器极不友好的区间。")
print("      但它只能抬高常数，不能补熵——28 bit 的口令在任何 KDF 下都是 1 天内的事。")

print()
print("=" * 80)
print("[2] salt 固定 vs 每账号随机：一次攻击能打穿多少账号")
print("=" * 80)
print("  假设攻击者持有一个覆盖 5% 用户的口令字典（现实：'姓名+生日+123'类）")
print(f"  {'账号数':>10}{'固定 salt':>18}{'随机 salt':>18}{'放大倍数':>12}")
for n in (1000, 10000, 100000, 1000000):
    hit_fixed = n * 0.05
    hit_rand = 1
    print(f"  {n:>10}{'命中 %.0f 个' % hit_fixed:>18}{'命中 1 个':>18}{hit_fixed:>11.0f}x")
print()
print("  原因：固定 salt 让同一份字典只算一遍就能比对全网密文；")
print("        每账号随机 salt 使每次比对都必须重算一次 100ms 的 Argon2id。")
print("  → 这是「账号信息上网络」唯一必须做对的一件事。")

print()
print("=" * 80)
print("[3] 密钥密文能不能躺在网络里？体积先算")
print("=" * 80)
SALT, NONCE, SEED, TAG, META = 32, 24, 32, 16, 40
per = SALT + NONCE + SEED + TAG + META
print(f"  单账号备份：salt {SALT} + nonce {NONCE} + 密文 {SEED} + tag {TAG} + 元数据 {META} = {per} B")
print(f"  {'账号数':>10}{'逻辑总量':>12}{'3 副本':>12}")
for n in (10000, 100000, 1000000):
    logical = n * per
    print(f"  {n:>10}{logical/1e6:>10.1f} MB{logical*3/1e6:>10.1f} MB")
DAILY_NEWS = 3000 * 670 * 1024
print(f"\n  对比：一天的新闻（3000 条 × 670KB）= {DAILY_NEWS/1e9:.2f} GB")
print(f"  100 万账号的全部密钥备份（3 副本 {1e6*per*3/1e6:.0f} MB）≈ 一天新闻的 "
      f"{1e6*per*3/DAILY_NEWS*100:.1f}%")
print("  → 成本可忽略。真正的约束不是容量，是「密文一旦上网络就永久可爆破」。")

print()
print("=" * 80)
print("[4] 口令丢失即废弃：十年后这个网络剩什么")
print("=" * 80)
print("  模型：年通胀 5% 按活跃账号均摊；每年 x% 的活跃账号失联，其币永久锁定")
print(f"  {'年失联率':>9}{'10年后活跃账号':>16}{'锁定币占比':>14}{'流通量虚高':>12}")
for loss in (0.03, 0.10, 0.20):
    live_bal, dead_bal, live_acc = 100.0, 0.0, 100.0
    for _ in range(10):
        mint = 0.05 * (live_bal + dead_bal)
        live_bal += mint
        moved = live_bal * loss
        live_bal -= moved
        dead_bal += moved
        live_acc *= (1 - loss)
    share = dead_bal / (live_bal + dead_bal)
    print(f"  {loss:>9.0%}{live_acc:>15.1f}%{share:>14.1%}{share/(1-share):>11.2f}x")
print()
print("  '流通量虚高' = 账面总发行量 / 真实可动用币量。按总发行量算单价，价格会系统性低估。")
print("  年失联率 3% ≈ 比特币的实测水平（15 年丢约 15~20%）；")
print("  年失联率 20% ≈ 无找回、纯自管口令的消费级产品的现实水平。")

print()
print("=" * 80)
print("[5] 抽样框选错会怎样（死账号留在分母里）")
print("=" * 80)
P_RESP = 0.30
for loss, label in ((0.03, "3%"), (0.20, "20%")):
    live_share = (1 - loss) ** 10
    eff_all = P_RESP * live_share
    print(f"  年失联 {label:>3} → 10 年后活跃占全部账号 {live_share:>5.1%}；"
          f"分母含死账号时表观应答率 {eff_all:>5.1%}，分母只取活跃时 {P_RESP:.1%}")
print()
print("  → 一个参数就能救：抽样框 = 近 90 天活跃账号，而不是全部账号。")
