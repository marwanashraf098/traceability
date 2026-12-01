import re,sys
for f in sys.argv[1:]:
    print("##", f.split('/')[-1])
    txt=open(f).read()
    for blk in re.split(r"^===== ", txt, flags=re.M)[1:]:
        name=blk.splitlines()[0]
        m=re.search(r"\n\s*(?:->\s*)?\S.*\(actual.*\n\s*Buffers: shared ([^\n]*)", blk)
        top=re.search(r"Buffers: shared ([^\n]*)", blk)
        t=re.search(r"Execution Time: ([\d.]+)", blk)
        idx=sorted(set(re.findall(r"(?:Index Scan|Index Only Scan|Bitmap Index Scan|Seq Scan)(?: using| on)? (\w+)", blk)))
        print(f"  {name:62s} {t.group(1) if t else '?':>9} ms  buf {top.group(1) if top else '?':28s} {', '.join(idx)}")
