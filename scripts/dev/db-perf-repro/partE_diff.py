import re, os, random, hashlib, uuid
here=os.path.dirname(os.path.abspath(__file__))
def tenant(i): return str(uuid.UUID(hashlib.md5(f"tenant{i}".encode()).hexdigest()))
def main(i): return str(uuid.UUID(hashlib.md5(f"main{i}".encode()).hexdigest()))
def var(i, vn): return str(uuid.UUID(hashlib.md5(f"var{i}:{vn}".encode()).hexdigest()))
order=["t","main","mainGid","mainNum","ids","cancelWindowMinutes","settle","holdMinutes"]
types=["uuid","uuid","text","text","text","int","boolean","int"]
def prep(fn):
    ev=open(os.path.join(here,fn)).read()
    return re.sub(r"(?<![:\w]):([A-Za-z]\w*)", lambda m: f"${order.index(m.group(1))+1}", ev)
old,new=prep("evaluate_before.sql"),prep("evaluate_after.sql")
nv={1:17060,2:530,3:6000,4:7500,5:500,6:10850,10:920}
random.seed(2026)
out=["\\set ON_ERROR_STOP on\n\\pset pager off\n\\pset format unaligned\n\\pset tuples_only on\n"]
for i,n in nv.items():
    for k in range(4):
        size=random.choice([1,7,25,200,1000])
        ids="{"+",".join(var(i,v) for v in random.sample(range(1,n+1),min(size,n)))+"}"
        args=f"('{tenant(i)}','{main(i)}','gid://shopify/Location/{90000+i}','{90000+i}','{ids}',30,true,60)"
        out.append(f"BEGIN;\nSET LOCAL app.current_tenant='{tenant(i)}';\nSET LOCAL plan_cache_mode=force_custom_plan;\n"
          f"PREPARE o({','.join(types)}) AS {old};\nPREPARE n({','.join(types)}) AS {new};\n"
          f"CREATE TEMP TABLE ro ON COMMIT DROP AS EXECUTE o{args};\nCREATE TEMP TABLE rn ON COMMIT DROP AS EXECUTE n{args};\n"
          f"SELECT 't{i} n={min(size,n)} rows=' || (SELECT count(*) FROM ro) || ' nonzero_fu=' || (SELECT count(*) FROM ro r WHERE (to_jsonb(r)->>'fulfilled_unpicked')::numeric > 0) || ' diff=' || "
          f"((SELECT count(*) FROM (SELECT * FROM ro EXCEPT ALL SELECT * FROM rn) a) + (SELECT count(*) FROM (SELECT * FROM rn EXCEPT ALL SELECT * FROM ro) b));\n"
          f"COMMIT;\nDEALLOCATE ALL;\n")
open("out/partE_diff.sql","w").write("".join(out))
