#!/usr/bin/env python3
"""Part E: EVALUATE_SQL before (fu not materialized) vs after (fu AS MATERIALIZED). Usage: partE.py <outdir> <reps>"""
import re, sys, os, random, hashlib, uuid
sys.argv += []
out, reps = sys.argv[1], int(sys.argv[2])
here = os.path.dirname(os.path.abspath(__file__))
def tenant(i): return str(uuid.UUID(hashlib.md5(f"tenant{i}".encode()).hexdigest()))
def main(i): return str(uuid.UUID(hashlib.md5(f"main{i}".encode()).hexdigest()))
def var(i, vn): return str(uuid.UUID(hashlib.md5(f"var{i}:{vn}".encode()).hexdigest()))
order = ["t", "main", "mainGid", "mainNum", "ids", "cancelWindowMinutes", "settle", "holdMinutes"]
types = ["uuid", "uuid", "text", "text", "text", "int", "boolean", "int"]
def prep(fn):
    ev = open(os.path.join(here, fn)).read()
    return re.sub(r"(?<![:\w]):([A-Za-z]\w*)", lambda m: f"${order.index(m.group(1)) + 1}", ev)
random.seed(11)
def ids(i, vns): return "{" + ",".join(var(i, v) for v in vns) + "}"
cases = [
  ("order-heavy (t2) 25 ids", 2, ids(2, range(1, 26))),
  ("order-heavy (t2) 530 ids (all)", 2, ids(2, range(1, 531))),
  # the tenant has 530 variants: 1,000 = all 530 + 470 ids of another tenant (never match: v filters tenant_id)
  ("order-heavy (t2) 1000 ids (530 own + 470 foreign)", 2, "{" + ",".join([var(2, v) for v in range(1, 531)] + [var(3, v) for v in range(1, 471)]) + "}"),
  ("17k-variant (t1) 25 ids", 1, ids(1, range(1, 26))),
  ("17k-variant (t1) 1000 ids", 1, ids(1, sorted(random.sample(range(1, 17061), 1000)))),
  ("small (t5, 500 variants) 25 ids", 5, ids(5, range(1, 26))),
]
for ver in ("before", "after"):
    body = prep(f"evaluate_{ver}.sql")
    blocks = ["\\set ON_ERROR_STOP on\n\\pset pager off\n"]
    for label, i, idl in cases:
        for r in range(reps + 1):   # first rep = warm-up
            blocks.append(f"\\echo ===== {ver} | {label} | rep {r}\nBEGIN;\nSET LOCAL app.current_tenant = '{tenant(i)}';\n"
                f"SET LOCAL plan_cache_mode = force_custom_plan;\nPREPARE ev({', '.join(types)}) AS {body};\n"
                f"EXPLAIN (ANALYZE, BUFFERS) EXECUTE ev('{tenant(i)}', '{main(i)}', 'gid://shopify/Location/{90000 + i}', "
                f"'{90000 + i}', '{idl}', 30, true, 60);\nROLLBACK;\nDEALLOCATE ALL;\n")
    open(os.path.join(out, f"partE_{ver}.sql"), "w").write("\n".join(blocks))
print("ok")
