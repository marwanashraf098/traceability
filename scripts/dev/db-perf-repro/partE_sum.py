import re, sys, statistics, collections
res = collections.defaultdict(list)
for f in sys.argv[1:]:
    for blk in re.split(r"^===== ", open(f).read(), flags=re.M)[1:]:
        ver, label, rep = [x.strip() for x in blk.splitlines()[0].split("|")]
        if rep == "rep 0": continue
        t = float(re.search(r"Execution Time: ([\d.]+)", blk).group(1))
        b = re.search(r"Buffers: shared hit=(\d+)(?: read=(\d+))?", blk)
        res[(label, ver)].append((t, int(b.group(1)) + int(b.group(2) or 0)))
labels = list(dict.fromkeys(k[0] for k in res))
print(f"{'case':52s} {'before ms (min/med)':>22s} {'bufs':>8s} {'after ms (min/med)':>22s} {'bufs':>8s}")
for l in labels:
    row = []
    for v in ("before", "after"):
        ts = [x[0] for x in res[(l, v)]]; bs = [x[1] for x in res[(l, v)]]
        row.append(f"{min(ts):9.1f}/{statistics.median(ts):9.1f}  {statistics.median(bs):8.0f}")
    print(f"{l:52s} {row[0]:>32s} {row[1]:>32s}")
