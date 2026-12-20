"""
五档标签判定引擎。

设计原则
--------
1. 优先级固定：已被反驳 > 存在争议 > 多方证实 > 单一来源 > 信息不足
2. 对称性：给内容"定罪"（已被反驳）和"背书"（多方证实）需要同等强度的证据
3. 转载不算来源：独立来源数按不同根域名的根节点计
4. 默认态是信息不足：证据不足时系统不做判断，只做记录
5. 防抖：标签变更后进入冷静期，防止在阈值边缘来回跳
"""

from dataclasses import dataclass
from typing import List, Tuple

LABEL_ZH = {
    "insufficient": "信息不足",
    "single": "单一来源",
    "disputed": "存在争议",
    "confirmed": "多方证实",
    "refuted": "已被反驳",
}

# 背书与定罪必须对称：都用 3 个独立来源作为门槛
MIN_ROOTS_CONFIRMED = 3
MIN_ROOTS_REFUTED = 3

REVIEW_THRESHOLD = 0.80       # 人工证据路径的通过阈值
MIN_VALID_VOTE_RATIO = 0.25   # 有效票不得少于冻结样本的 25%

COOLDOWN_HOURS = 24           # 标签变更后的冷静期


@dataclass
class Signals:
    """一次评估可用的全部证据。"""
    articles: int = 0             # 抓到的文章总数（含转载）
    roots: int = 0                # 不同根域名的根节点数（剔除转载后）
    pro: int = 0                  # 说法"成立"方向的独立来源数
    con: int = 0                  # 说法"不成立"方向的独立来源数
    rebuttals: int = 0            # 独立且可外部验证的反驳证据数
    strong_rebuttal: bool = False # 直接反证：原始文件 / 时间线 / 当事人否认
    reviews: int = 0              # 已收到的审阅票
    approvals: int = 0            # 其中确认通过的票
    sample_estimate: int = 0      # 提交时冻结的样本规模估计（分母）


def review_passed(sig: Signals) -> bool:
    """人工证据路径是否达标。分母用冻结值，不用实时应答数。"""
    if sig.sample_estimate <= 0:
        return False
    if sig.reviews < MIN_VALID_VOTE_RATIO * sig.sample_estimate:
        return False
    return sig.approvals / max(1, sig.reviews) >= REVIEW_THRESHOLD


def classify(sig: Signals) -> Tuple[str, List[str]]:
    """返回 (标签 key, 判定依据列表)。依据用于在界面上解释"为什么是这个标签"。"""
    reasons: List[str] = []

    # 1. 已被反驳：需要直接反证，或 3 条独立反驳 + 人工复核通过
    if sig.strong_rebuttal:
        reasons.append("存在直接反证（原始文件 / 时间线 / 当事人否认）")
        return "refuted", reasons
    if sig.rebuttals >= MIN_ROOTS_REFUTED and review_passed(sig):
        reasons.append(f"{sig.rebuttals} 条独立反驳证据，且人工复核通过")
        return "refuted", reasons

    # 2. 存在争议：两个方向都有独立来源
    if sig.pro >= 1 and sig.con >= 1:
        reasons.append(f"支持方 {sig.pro} 个独立来源、反对方 {sig.con} 个")
        return "disputed", reasons

    # 3. 多方证实：≥3 个独立根域名，且无反对方
    if sig.roots >= MIN_ROOTS_CONFIRMED:
        reasons.append(f"{sig.roots} 个独立根域名交叉印证")
        if sig.articles > sig.roots:
            reasons.append(f"已剔除 {sig.articles - sig.roots} 篇同源转载")
        return "confirmed", reasons

    # 4. 单一来源
    if sig.roots == 1:
        reasons.append("仅 1 个根域名")
        if sig.articles > 1:
            reasons.append(f"其余 {sig.articles - 1} 篇为同源转载，不计入独立来源")
        return "single", reasons

    # 5. 默认：信息不足
    reasons.append(f"独立来源 {sig.roots} 个，未达 {MIN_ROOTS_CONFIRMED} 个门槛")
    if sig.reviews < MIN_VALID_VOTE_RATIO * sig.sample_estimate:
        reasons.append("有效审阅票不足")
    return "insufficient", reasons


def next_label(current: str, sig: Signals, hours_since_change: float) -> Tuple[str, str]:
    """带冷静期的状态转移。返回 (新标签, 说明)。"""
    new, _ = classify(sig)
    if new == current:
        return current, "无变化"
    if hours_since_change < COOLDOWN_HOURS:
        return current, f"冷静期内（{hours_since_change:.1f}h < {COOLDOWN_HOURS}h），暂不变更"
    order = ["insufficient", "single", "disputed", "confirmed", "refuted"]
    direction = "升级" if order.index(new) > order.index(current) else "降级"
    return new, f"{direction}：{LABEL_ZH[current]} → {LABEL_ZH[new]}"


def fmt(sig: Signals) -> str:
    label, reasons = classify(sig)
    return f"{LABEL_ZH[label]:<6} | " + "；".join(reasons)


def demo():
    print("=" * 72)
    print("label engine demo")
    print("=" * 72)
    cases = [
        ("3 independent roots, no dissent", Signals(articles=3, roots=3, pro=3)),
        ("200 articles but ONE root (转载)", Signals(articles=200, roots=1, pro=1)),
        ("4 roots split 2 pro / 2 con", Signals(articles=4, roots=4, pro=2, con=2)),
        ("2 roots only", Signals(articles=2, roots=2, pro=2)),
        ("direct counter-evidence", Signals(articles=5, roots=5, pro=5, strong_rebuttal=True)),
        ("3 rebuttals + review passes", Signals(articles=5, roots=5, pro=5, con=3, rebuttals=3,
                                                reviews=600, approvals=520, sample_estimate=2000)),
        ("2 rebuttals only (不对称)", Signals(articles=5, roots=5, pro=4, con=2, rebuttals=2,
                                            reviews=600, approvals=560, sample_estimate=2000)),
        ("no signal at all", Signals(articles=1, roots=1, pro=1)),
    ]
    for name, sig in cases:
        print(f"  {name:<34} -> {fmt(sig)}")

    print("\n[cooldown behaviour]")
    sig = Signals(articles=4, roots=4, pro=4)
    print(f"  after 2h  -> {next_label('single', sig, 2.0)}")
    print(f"  after 30h -> {next_label('single', sig, 30.0)}")


if __name__ == "__main__":
    demo()
