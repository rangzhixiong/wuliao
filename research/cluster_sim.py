"""
Cluster availability simulator: can "all online apps" act as one virtual server?

Models N devices with a duty cycle (fraction of time running the app),
a session-length distribution, and a shared crawl-task queue with leases.
A task assigned to a node that goes offline mid-task is interrupted and requeued.

Run: python cluster_sim.py
"""

import math
import random

random.seed(11)


def poisson(lam):
    if lam <= 0:
        return 0
    L = math.exp(-lam)
    k, p = 0, 1.0
    while True:
        k += 1
        p *= random.random()
        if p <= L:
            return k - 1


def run(N, duty, mean_session_min, task_min, arrival_per_min,
        horizon=1440, max_wait=60):
    mean_on = mean_session_min
    mean_off = mean_on * (1.0 - duty) / duty
    p_off = 1.0 / mean_on      # on -> off per minute
    p_on = 1.0 / mean_off      # off -> on per minute

    online = [1 if random.random() < duty else 0 for _ in range(N)]
    busy_until = [-1] * N
    pending = []               # (arrival_t, deadline)
    submitted = completed = interrupted = expired = 0
    wait_sum = 0.0
    online_sum = 0

    for t in range(horizon):
        # 1. state transitions
        for i in range(N):
            if online[i]:
                if random.random() < p_off:
                    online[i] = 0
            else:
                if random.random() < p_on:
                    online[i] = 1
        online_sum += sum(online)

        # 2. interruption: node offline while still holding an unfinished task
        for i in range(N):
            if not online[i] and busy_until[i] >= t:
                busy_until[i] = -1
                interrupted += 1
                # task requeued with a short extension
                pending.append((t, t + max_wait))

        # 3. completion: node still online at the lease expiry tick
        for i in range(N):
            if online[i] and busy_until[i] == t:
                busy_until[i] = -1
                completed += 1

        # 4. arrivals
        for _ in range(poisson(arrival_per_min)):
            submitted += 1
            pending.append((t, t + max_wait))

        # 5. assignment (FIFO)
        idle = [i for i in range(N) if online[i] and busy_until[i] <= t]
        still = []
        for arr, deadline in pending:
            if t > deadline:
                expired += 1
                continue
            if idle:
                w = idle.pop()
                busy_until[w] = t + task_min
                wait_sum += t - arr
            else:
                still.append((arr, deadline))
        pending = still

    avg_online = online_sum / horizon
    return {
        "avg_online": avg_online,
        "submitted": submitted,
        "completed": completed,
        "interrupted": interrupted,
        "expired": expired,
        "completion_rate": completed / max(1, submitted),
        "avg_wait": wait_sum / max(1, completed),
        "throughput_per_min": completed / horizon,
    }


def main():
    N = 2000
    task_min = 2.0          # fetch + parse one page
    arrival = 100.0         # 100 pages/min demanded
    print("=" * 78)
    print("Cluster availability simulator")
    print(f"N={N} devices, task={task_min}min, demand={arrival}/min, horizon=24h")
    print("duty = fraction of the day the app is actually running")
    print("=" * 78)
    print(f"  {'duty':>6} {'avg_online':>11} {'capacity':>9} "
          f"{'done%':>7} {'interrupt%':>11} {'thru/min':>9} {'wait(min)':>10}")
    for duty in (0.02, 0.05, 0.10, 0.20, 0.30, 0.50, 0.95):
        r = run(N, duty, mean_session_min=15.0, task_min=task_min,
                arrival_per_min=arrival)
        cap = r["avg_online"] / task_min
        print(f"  {duty:>6.2f} {r['avg_online']:>11.1f} {cap:>9.1f} "
              f"{r['completion_rate']*100:>6.1f}% "
              f"{r['interrupted']/max(1,r['submitted'])*100:>10.1f}% "
              f"{r['throughput_per_min']:>9.2f} {r['avg_wait']:>10.1f}")

    print("\n[SECTION 2] Devices needed for 99% completion (3x headroom)")
    print(f"  demand={arrival}/min, task={task_min}min -> Little's L = {arrival*task_min:.0f} workers")
    print(f"  {'duty':>6} {'online_needed':>14} {'N_needed':>10}")
    for duty in (0.03, 0.05, 0.10, 0.30):
        need_online = arrival * task_min * 3
        print(f"  {duty:>6.2f} {need_online:>14.0f} {need_online/duty:>10.0f}")

    print("\n[SECTION 3] Resident-node share: 1% of devices running 24/7")
    print(f"  {'total_devices':>13} {'casual(5%)':>12} {'resident(99%)':>14} {'total_online':>13}")
    for total in (1000, 10000, 100000, 1000000):
        resident = total * 0.01
        casual = (total - resident) * 0.05
        print(f"  {total:>13} {casual:>12.0f} {resident:>14.0f} {casual+resident:>13.0f}")

    print("\nNote: Little's law  L = arrival_rate * task_duration")
    print("Crawl capacity per minute ~ avg_online_workers / task_min")


if __name__ == "__main__":
    main()
