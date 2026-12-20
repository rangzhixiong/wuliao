import math, random
random.seed(7)
from sim import lognorm_draw

def succ(N=10000, s=0.2, thr=0.9, p=0.3, q=0.9, trials=4000):
    n = max(1, round(N*s)); ok = 0
    for _ in range(trials):
        resp = [lognorm_draw(6.0,1.2) for _ in range(n) if random.random()<p]
        conf = sum(1 for _ in resp if random.random()<q)
        if conf >= math.ceil(thr*n*p): ok += 1
    return ok/trials

print("threshold  liveness(q=0.90)  sybil_needed(S/H)")
for t in (0.5,0.55,0.6,0.65,0.7,0.75,0.8,0.85,0.9):
    r = succ(thr=t)
    print(f"   {t:.2f}       {r:.3f}            {t/(1-t):.2f}x")
