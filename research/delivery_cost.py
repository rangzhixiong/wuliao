#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
送达确认与在线检测的成本模型（支持 §20.13 与 D55/D56/D57）。

要回答三个问题：
  1. 现在这套「每 8 秒扫一遍、有待发就拨号」一天要拨多少次、多少流量、占多少无线电时间？
  2. 换成指数退避能降到多少？代价是多少延迟？
  3. 「上线时给所有好友广播」到底比呼吸帧便宜还是贵？

所有数字都是明文可复算的算术，没有任何拟合参数。
"""

DAY = 86400

# ---- 帧体积（字节，含行尾 \n）----
PING_FRAME = 5          # "PING\n"
PONG_FRAME = 5          # "PONG\n"
ONLINE_FRAME = 120      # "ONLINE\t<id40>\t<addr20>\t<ts13>\t<sig96>" 量级
HELLO_FRAME = 280       # 握手首帧（含 genesis16 + 三个身份字段）
HI_FRAME = 240          # 服务端回执

# ---- 单次 TCP 连接尝试 ----
SYN = 40                # IP20 + TCP20
SYN_RETRIES = 3         # Linux/Android 默认 tcp_syn_retries
SYN_FAIL_BYTES = SYN * SYN_RETRIES
SYN_FAIL_SECONDS = 1 + 2 + 4   # 指数退避重传：约 7 s 才放弃
HANDSHAKE_BYTES = SYN * 3 + HELLO_FRAME + HI_FRAME + SYN * 2   # 建 + 拆
RTT_LAN = 0.005
RTT_WAN = 0.060

# ---- 无线电唤醒代价 ----
# 一次连接尝试会让蜂窝/WiFi 射频从 idle 进到高功率并保持数秒。
# 取保守值 200 ms 的等效高功率时间（不含首次 RRC 建立的 1~2 s）。
RADIO_WAKE = 0.2

# ---- 指数退避 ----
BACKOFF = [8, 16, 32, 64, 128, 256, 512, 1024, 1800]
BACKOFF_CAP = 1800


def poll_cost(interval=8):
    """现状：固定间隔无脑拨号，每次都失败（对方不在线）"""
    n = DAY // interval
    return {
        "name": f"固定 {interval}s 轮询",
        "tries": n,
        "bytes": n * SYN_FAIL_BYTES,
        "radio_s": n * RADIO_WAKE,
        "max_latency_s": interval,
    }


def backoff_cost():
    """指数退避：算第一次成功后到一天结束一共拨几次"""
    t = 0
    n = 0
    i = 0
    while t < DAY:
        n += 1
        t += BACKOFF[min(i, len(BACKOFF) - 1)]
        i += 1
    return {
        "name": "指数退避（30 min 封顶）",
        "tries": n,
        "bytes": n * SYN_FAIL_BYTES,
        "radio_s": n * RADIO_WAKE,
        "max_latency_s": BACKOFF_CAP,
    }


def heartbeat_cost(links, period=240):
    """应用层呼吸帧：只对已建立的连接发，一问一答"""
    n = DAY // period
    return {
        "name": f"呼吸帧 {period//60} min × {links} 连接",
        "tries": n * links,
        "bytes": n * links * (PING_FRAME + PONG_FRAME),
        "radio_s": n * links * RADIO_WAKE * 0.2,   # 小包复用已有射频，代价更低
        "max_latency_s": period,
    }


def tcp_keepalive_cost(links, period=240):
    """传输层保活：同样是 PING，但它不需要应用层状态机，也不叫「在线广播」"""
    return heartbeat_cost(links, period)


def announce_cost(peers, online_ratio, use_existing):
    """
    上线广播。
    use_existing=True  —— 只发给已有连接的好友（便宜，20.13.3 的方案）
    use_existing=False —— 给所有好友发，需要为每个好友新建连接（贵）
    """
    if use_existing:
        # 有连接的那部分：复用，只算帧
        k = max(1, int(round(peers * online_ratio)))
        return {
            "name": f"广播给已有连接（{k}/{peers}）",
            "tries": k,
            "bytes": k * ONLINE_FRAME,
            "radio_s": 0.0,                 # 不唤醒射频，连接本来就在
            "max_latency_s": RTT_LAN,
        }
    # 全量：离线的那些要等 SYN 超时
    off = peers - int(round(peers * online_ratio))
    on = peers - off
    bytes_ = on * (ONLINE_FRAME + HANDSHAKE_BYTES) + off * SYN_FAIL_BYTES
    secs = on * (2 * RTT_WAN) + off * SYN_FAIL_SECONDS
    return {
        "name": f"广播给全部 {peers} 人（新建连接）",
        "tries": peers,
        "bytes": bytes_,
        "radio_s": peers * RADIO_WAKE,
        "max_latency_s": secs,
    }


def fmt(b):
    if b < 1024:
        return f"{b} B"
    if b < 1024 * 1024:
        return f"{b/1024:.1f} KB"
    return f"{b/1024/1024:.2f} MB"


def row(r, base=None):
    lat = r["max_latency_s"]
    lat_s = f"{lat:.0f} s" if lat < 120 else f"{lat/60:.1f} min"
    line = (f"| {r['name']} | {r['tries']:,} | {fmt(r['bytes'])} | "
            f"{r['radio_s']:.0f} s | {lat_s} |")
    if base:
        line += f" ×{base/r['bytes']:.0f} |"
    else:
        line += " — |"
    return line


def main():
    print("## 1. 一天的动作量（单个「有待发消息但对方离线」的对象）\n")
    rows = [poll_cost(), backoff_cost()]
    base = rows[0]["bytes"]
    print("| 方案 | 尝试次数 | 流量 | 射频活跃 | 最坏延迟 | 相对省 |")
    print("|---|---|---|---|---|---|")
    for r in rows:
        print(row(r, base))

    print("\n## 2. 呼吸帧 / 保活的流量（按在线连接数）\n")
    print("| 方案 | 帧数 | 流量 | 射频活跃 | 最坏延迟 | — |")
    print("|---|---|---|---|---|---|")
    for links in (1, 5, 20):
        print(row(heartbeat_cost(links), None))

    print("\n## 3. 上线广播：复用连接 vs 新建连接\n")
    print("| 方案 | 连接动作 | 流量 | 射频活跃 | 串行耗时 | 相对 8s 轮询 |")
    print("|---|---|---|---|---|---|")
    for peers, ratio in ((20, 0.5), (150, 0.5), (150, 0.2)):
        print(row(announce_cost(peers, ratio, True), base))
        print(row(announce_cost(peers, ratio, False), base))

    print("\n## 4. 结论用的比值\n")
    p = poll_cost()
    b = backoff_cost()
    print(f"- 8 s 轮询 vs 指数退避：尝试 **{p['tries']/b['tries']:.0f} 倍**，"
          f"流量 **{p['bytes']/b['bytes']:.0f} 倍**，射频 **{p['radio_s']/b['radio_s']:.0f} 倍**")
    print(f"- 退避的代价：最坏延迟从 {p['max_latency_s']} s 涨到 {b['max_latency_s']/60:.0f} min")
    h = heartbeat_cost(5)
    print(f"- 5 条连接的呼吸帧 {fmt(h['bytes'])}/天，是 8 s 轮询的 1/{p['bytes']/h['bytes']:.0f}")
    a = announce_cost(150, 0.5, True)
    a2 = announce_cost(150, 0.5, False)
    print(f"- 150 好友广播：复用连接 {fmt(a['bytes'])}（{a['max_latency_s']*1000:.0f} ms）；"
          f"新建连接 {fmt(a2['bytes'])}，串行耗 **{a2['max_latency_s']/60:.1f} 分钟**")
    print(f"- 广播复用 vs 新建：流量差 **{a2['bytes']/a['bytes']:.0f} 倍**")
    print(f"- 8 s 轮询一天唤醒射频 **{p['radio_s']/60:.0f} 分钟**；"
          f"退避只有 {b['radio_s']:.0f} 秒")


if __name__ == "__main__":
    main()
