"""
归档容量预算：存全文 + 图片时的真实成本。

Run: python storage_budget.py
"""

SOURCES = 5000
POLLS_PER_DAY = 2
NEW_ITEM_RATIO = 0.30        # 抓到的条目里真正是新内容的占比
TEXT_KB = 20                 # 标题 + 正文 + 摘要
IMAGES_PER_ITEM = 3
IMAGE_KB = 200
COMMENTS_PER_ITEM = 50
COMMENT_KB = 1

ITEMS_PER_DAY = SOURCES * POLLS_PER_DAY * NEW_ITEM_RATIO
ITEM_KB = TEXT_KB + IMAGES_PER_ITEM * IMAGE_KB + COMMENTS_PER_ITEM * COMMENT_KB
KB_PER_DAY = ITEMS_PER_DAY * ITEM_KB


def tb(kb):
    return kb / 1024 / 1024 / 1024


def main():
    print("=" * 74)
    print("Archive capacity budget (full text + images)")
    print("=" * 74)
    print(f"  sources              {SOURCES}")
    print(f"  polls per day        {POLLS_PER_DAY}")
    print(f"  new items per day    {ITEMS_PER_DAY:,.0f}")
    print(f"  per item             {ITEM_KB:.0f} KB "
          f"(text {TEXT_KB} + {IMAGES_PER_ITEM} imgs {IMAGES_PER_ITEM*IMAGE_KB} + comments {COMMENTS_PER_ITEM})")
    print(f"  logical per day      {tb(KB_PER_DAY)*1024:.1f} GB")
    print(f"  logical per year     {tb(KB_PER_DAY*365):.2f} TB")

    print("\n[SECTION 1] Cumulative logical archive over 10 years")
    print(f"  {'year':>6} {'new(TB)':>9} {'cumulative(TB)':>16} {'items(M)':>10}")
    for y in range(1, 11):
        cum = tb(KB_PER_DAY * 365 * y)
        print(f"  {y:>6} {tb(KB_PER_DAY*365):>9.2f} {cum:>16.2f} {ITEMS_PER_DAY*365*y/1e6:>10.2f}")

    print("\n[SECTION 2] Redundancy scheme comparison (at year 10)")
    logical_10y = tb(KB_PER_DAY * 365 * 10)
    schemes = [
        ("3x replication", 3.00),
        ("erasure (10,4)", 14 / 10),
        ("erasure (20,6)", 26 / 20),
    ]
    print(f"  {'scheme':>18} {'overhead':>9} {'physical(TB)':>13} "
          f"{'per node @500':>14} {'per node @10000':>16}")
    for name, oh in schemes:
        phys = logical_10y * oh
        print(f"  {name:>18} {oh:>9.2f} {phys:>13.1f} "
              f"{phys*1024/500:>13.0f}G {phys*1024/10000:>15.0f}G")

    print("\n[SECTION 3] Daily network write (ingest)")
    oh = 14 / 10
    print(f"  logical ingest/day   {tb(KB_PER_DAY)*1024:.1f} GB")
    print(f"  network write/day    {tb(KB_PER_DAY*oh)*1024:.1f} GB")

    print("\n[SECTION 4] Daily read bandwidth (the real cost)")
    print(f"  {'DAU':>8} {'items/day':>10} {'egress/day':>12}")
    for dau in (1000, 10000, 100000):
        items = dau * 20
        egress = tb(items * ITEM_KB) * 1024
        print(f"  {dau:>8} {items:>10,} {egress:>10.1f} GB")


if __name__ == "__main__":
    main()
