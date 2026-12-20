"""
Sampling-consensus gate simulator.

Question: can "sample 20% of nodes -> 90% of them confirm -> publish"
converge at all on a real mobile network?

Three denominator rules are compared:
  A  denom = sample size          (need 90% response rate)
  B  denom = live responder count (moving target)
  C  denom = estimated responder pool frozen at submission time

Run: python sim.py
"""

import math
import random
import statistics

random.seed(20261121)


def lognorm_draw(mean_h, cv):
    s2 = math.log(1.0 + cv * cv)
    mu = math.log(mean_h) - s2 / 2.0
    return random.lognormvariate(mu, math.sqrt(s2))


def trial_rule(N, s, rule, p, q=1.0, mean_delay=6.0, cv=1.2):
    """Return (success, convergence_time_hours_or_None) for one run."""
    n = max(1, round(N * s))
    responders = []
    for _ in range(n):
        d = lognorm_draw(mean_delay, cv)
        if random.random() < p:
            responders.append((d, random.random() < q))
    responders.sort(key=lambda x: x[0])
    m = len(responders)
    if m == 0:
        return False, None
    confirms = sum(1 for _, c in responders if c)

    if rule == "A":
        need = math.ceil(0.9 * n)
        ok = m >= need
        t = responders[need - 1][0] if ok else None
    elif rule == "B":
        need = math.ceil(0.9 * m)
        ok = m >= 30 and confirms >= need
        t = responders[-1][0] if ok else None
    else:  # C
        need = math.ceil(0.9 * n * p)
        ok = confirms >= need
        t = responders[need - 1][0] if ok else None
    return ok, t


def stat(rule, N, s, p, q=1.0, trials=3000, mean_delay=6.0, cv=1.2):
    ok = 0
    times = []
    for _ in range(trials):
        good, t = trial_rule(N, s, rule, p, q, mean_delay, cv)
        if good:
            ok += 1
            if t is not None:
                times.append(t)
    rate = ok / trials
    if times:
        times.sort()
        p50 = times[len(times) // 2]
        p90 = times[int(len(times) * 0.9)]
        return rate, p50, p90
    return rate, None, None


def sybil_requirement(honest=10000, trials=4000, sample_ratio=0.2, threshold=0.9):
    print("\n[SECTION 4] Sybil dilution: attacker share of identities")
    print("needed for >=90% of the 20% sample to be attacker-controlled")
    print(f"  honest nodes = {honest}, sample_ratio = {sample_ratio}, threshold = {threshold}")
    print(f"  {'S/H':>5} {'atk share':>10} {'P(attack wins)':>16}")
    for ratio in (1, 3, 5, 8, 9, 12):
        syb = int(honest * ratio)
        total = honest + syb
        n = max(1, round(total * sample_ratio))
        need = math.ceil(threshold * n)
        wins = 0
        for _ in range(trials):
            hits = sum(1 for _ in range(n) if random.random() < syb / total)
            if hits >= need:
                wins += 1
        print(f"  {ratio:>5} {syb/total:>10.2f} {wins/trials:>16.4f}")
    analytic = threshold / (1.0 - threshold)
    print(f"  analytic break-even: S/H >= threshold/(1-threshold) = {analytic:.2f}")


def main():
    N = 10000
    s = 0.2
    print("=" * 72)
    print("Sampling-consensus gate simulator")
    print(f"N={N} nodes, sample={int(s*100)}%, delay=lognormal(mean=6h, cv=1.2)")
    print("=" * 72)

    print("\n[SECTION 1] Rule A: denom = sample size, need 90% of SAMPLE")
    print(f"  {'response_rate':>13} {'success':>9} {'P50(h)':>8} {'P90(h)':>8}")
    for p in (0.1, 0.2, 0.3, 0.5, 0.7, 0.9, 0.95):
        r, p50, p90 = stat("A", N, s, p, trials=1500)
        s50 = f"{p50:8.1f}" if p50 else "     n/a"
        s90 = f"{p90:8.1f}" if p90 else "     n/a"
        print(f"  {p:>13.2f} {r:>9.3f} {s50} {s90}")

    print("\n[SECTION 2] Rule C: denom = frozen estimate of responder pool")
    print("  (p_estimate assumed accurate; q = per-reviewer honest confirm rate)")
    print(f"  {'response_rate':>13} {'q':>5} {'success':>9} {'P50(h)':>8} {'P90(h)':>8}")
    for p in (0.1, 0.2, 0.3, 0.5):
        for q in (1.0, 0.95, 0.90):
            r, p50, p90 = stat("C", N, s, p, q, trials=1500)
            s50 = f"{p50:8.1f}" if p50 else "     n/a"
            s90 = f"{p90:8.1f}" if p90 else "     n/a"
            print(f"  {p:>13.2f} {q:>5.2f} {r:>9.3f} {s50} {s90}")

    print("\n[SECTION 3] Rule C latency vs delivery delay, response_rate=0.3")
    print(f"  {'mean_delay(h)':>14} {'P50(h)':>8} {'P90(h)':>8}")
    for d in (0.25, 0.5, 1.0, 3.0, 6.0, 12.0):
        r, p50, p90 = stat("C", N, s, 0.3, 1.0, trials=1500, mean_delay=d, cv=0.9)
        s50 = f"{p50:8.1f}" if p50 else "     n/a"
        s90 = f"{p90:8.1f}" if p90 else "     n/a"
        print(f"  {d:>14.2f} {s50} {s90}")

    sybil_requirement()
    print("\ndone.")


if __name__ == "__main__":
    main()
