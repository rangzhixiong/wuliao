import math, random
random.seed(3)
from sim import lognorm_draw

N, s, p = 10000, 0.2, 0.30
n = round(N*s)

def run(thr, q, trials=20000):
    need = math.ceil(thr*n*p)
    live_fail = dec_fail = ok = 0
    for _ in range(trials):
        m = sum(1 for _ in range(n) if random.random() < p)
        if m < need:
            live_fail += 1; continue
        conf = sum(1 for _ in range(m) if random.random() < q)
        if conf < need: dec_fail += 1
        else: ok += 1
    return ok/trials, live_fail/trials, dec_fail/trials

print(f"N={N} sample={s} response={p} -> expected responders={n*p:.0f}")
print(f"  {'thr':>5} {'q':>5} {'pass':>7} {'liveness_fail':>14} {'decision_fail':>14}")
for thr, q in [(0.9,0.9),(0.9,0.95),(0.85,0.9),(0.8,0.9),(0.8,0.85),(0.75,0.85)]:
    a,b,c = run(thr,q,8000)
    print(f"  {thr:>5.2f} {q:>5.2f} {a:>7.3f} {b:>14.4f} {c:>14.3f}")

print("\nretry math: if failures were liveness-only, k retries would give 1-(1-a)^k")
a,_,_ = run(0.9,0.9,8000)
for k in (1,3,5):
    print(f"  90% threshold, q=0.90, {k} retries -> {1-(1-a)**k:.3f}  (only valid if failures are liveness)")
