#!/usr/bin/env python3
"""Reads psql output of EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) blocks and prints, per plan, the buffers each CTE /
subplan took EXCLUSIVE of its children that are themselves CTEs / subplans (so the parts add up)."""
import json, re, sys

text = open(sys.argv[1]).read()
blocks = re.split(r"^===== (.*)$", text, flags=re.M)
for i in range(1, len(blocks), 2):
    name, body = blocks[i], blocks[i + 1]
    if "[JSON]" not in name:
        continue
    m = re.search(r"(\[\s*\{.*\}\s*\])", body, flags=re.S)
    if not m:
        print(name, "no json"); continue
    raw = "\n".join(l.rstrip("+").rstrip() for l in m.group(1).splitlines())
    plan = json.loads(raw)[0]
    top = plan["Plan"]
    groups = {}

    def bufs(n):
        return (n.get("Shared Hit Blocks", 0), n.get("Shared Read Blocks", 0), n.get("Actual Total Time", 0) * n.get("Actual Loops", 1))

    def walk(n, owner):
        label = owner
        if n.get("Subplan Name"):
            label = n["Subplan Name"]
            groups.setdefault(label, [0, 0, 0.0])
            h, r, t = bufs(n)
            groups[label][0] += h; groups[label][1] += r; groups[label][2] += t
            # subtract from the parent group (inclusive counts)
            if owner in groups:
                groups[owner][0] -= h; groups[owner][1] -= r; groups[owner][2] -= t
        for c in n.get("Plans", []):
            walk(c, label)

    groups["(main query)"] = list(bufs(top))
    walk(top, "(main query)")
    total_h, total_r, _ = bufs(top)
    print(f"\n### {name}\nexec {plan.get('Execution Time'):.1f} ms, plan {plan.get('Planning Time'):.1f} ms, "
          f"shared hit {total_h}, read {total_r}")
    for k, (h, r, t) in sorted(groups.items(), key=lambda kv: -(kv[1][0] + kv[1][1])):
        if h + r > 0 or t > 1:
            print(f"  {k:40s} hit {h:>9} read {r:>7}  ~{t:8.1f} ms (excl., loops x time)")
