import re, os, sys, hashlib, uuid
sys.argv=[sys.argv[0], os.path.dirname(os.path.abspath(__file__)) + "/out"]
here=os.path.dirname(os.path.abspath(__file__))
exec(open(here+"/mk.py").read().split("T = 1")[0])  # helpers + SQL constants
ev=open(here+"/evaluate.sql").read()
order=["t","main","mainGid","mainNum","ids","cancelWindowMinutes","settle","holdMinutes"]
types=["uuid","uuid","text","text","text","int","boolean","int"]
pos=lambda s: re.sub(r"(?<![:\w]):([A-Za-z]\w*)", lambda m: f"${order.index(m.group(1))+1}", s)
NARROW=("AND o.id IN (SELECT oi_n.order_id FROM v v_n JOIN order_items oi_n ON oi_n.variant_id = v_n.variant_id "
        "AND oi_n.tenant_id = :t) ")
variants={
 "baseline": ev,
 "fu MATERIALIZED": ev.replace("), fu AS (", "), fu AS MATERIALIZED (",1),
 "fu_main narrowed": ev.replace("GROUP BY 1, 2 ), fu_lines", NARROW+"GROUP BY 1, 2 ), fu_lines",1),
 "both": ev.replace("), fu AS (", "), fu AS MATERIALIZED (",1).replace("GROUP BY 1, 2 ), fu_lines", NARROW+"GROUP BY 1, 2 ), fu_lines",1),
}
for k,v in variants.items(): assert k=="baseline" or v!=ev, k
import random; random.seed(7)
cases=[("25 ids, order-heavy",2,range(1,26)),("all 530 ids, order-heavy",2,range(1,531)),
       ("25 ids, 17k-variant",1,range(1,26)),("1000 ids, 17k-variant",1,sorted(random.sample(range(1,17061),1000))),
       ("25 ids, pieces-heavy",4,range(1,26))]
out=[HEAD]
for cname,idx,vns in cases:
    for vname,sql in variants.items():
        out.append(block(f"{cname} | {vname}", idx, f"PREPARE ev({', '.join(types)}) AS {pos(sql)}",
            f"EXECUTE ev('{tenant(idx)}', '{main(idx)}', 'gid://shopify/Location/{90000+idx}', '{90000+idx}', "
            "'{" + ",".join(var(idx,x) for x in vns) + "}', 30, true, 60)"))
open(here+"/out/exp2.sql","w").write("\n".join(out))
