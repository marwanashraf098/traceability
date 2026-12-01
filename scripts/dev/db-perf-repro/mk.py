#!/usr/bin/env python3
"""Builds the measurement SQL files. Usage: mk.py <outdir>. Every query runs as app_user under RLS, tenant GUC set
(SET LOCAL inside a transaction, like TenantAwareConnection), plan_cache_mode = force_custom_plan, PREPAREd like the
app's JDBC prepared statements, EXPLAIN (ANALYZE, BUFFERS), then ROLLBACK (the upserts really execute)."""
import re, sys, hashlib, uuid, os

out = sys.argv[1]
here = os.path.dirname(os.path.abspath(__file__))

def tenant(idx): return str(uuid.UUID(hashlib.md5(f"tenant{idx}".encode()).hexdigest()))
def store(idx): return str(uuid.UUID(hashlib.md5(f"store{idx}".encode()).hexdigest()))
def main(idx): return str(uuid.UUID(hashlib.md5(f"main{idx}".encode()).hexdigest()))
def var(idx, vn): return str(uuid.UUID(hashlib.md5(f"var{idx}:{vn}".encode()).hexdigest()))
def vnum(idx, vn): return idx * 1000000 + vn

HEAD = "\\set ON_ERROR_STOP on\n\\pset pager off\n"

def block(name, idx, prepare, execute, fmt="TEXT"):
    pre = ("\\pset format unaligned\n\\pset tuples_only on\n" if fmt == "JSON"
           else "\\pset format aligned\n\\pset tuples_only off\n")
    return (pre + f"\\echo ===== {name}\nBEGIN;\nSET LOCAL app.current_tenant = '{tenant(idx)}';\n"
            f"SET LOCAL plan_cache_mode = force_custom_plan;\n{prepare};\n"
            f"EXPLAIN (ANALYZE, BUFFERS, FORMAT {fmt}) {execute};\nROLLBACK;\nDEALLOCATE ALL;\n")

MARK = ("INSERT INTO main_reconcile_variant_state AS s (tenant_id, variant_id, pending_since, pending_touched_at, "
        "pending_source, last_event_at, last_event_source) "
        "SELECT v.tenant_id, v.id, now(), now(), $1, $2::timestamptz, $3 FROM variants v WHERE v.tenant_id = $4 AND %s "
        "ORDER BY v.id ON CONFLICT (tenant_id, variant_id) DO UPDATE SET "
        "pending_since = COALESCE(s.pending_since, now()), pending_touched_at = now(), pending_source = EXCLUDED.pending_source, "
        "last_event_at = GREATEST(COALESCE(s.last_event_at, EXCLUDED.last_event_at), EXCLUDED.last_event_at), "
        "last_event_source = EXCLUDED.last_event_source")
INV = ("v.shopify_inventory_item_id = 'gid://shopify/InventoryItem/' || $5 AND EXISTS (SELECT 1 FROM locations l "
       "WHERE l.tenant_id = v.tenant_id AND l.is_fulfillment = true AND l.shopify_location_id = 'gid://shopify/Location/' || $6)")
ORD = "v.external_id = ANY(CAST($5 AS text[]))"
TRACED = ("INSERT INTO main_reconcile_variant_state AS s (tenant_id, variant_id, pending_since, pending_touched_at, pending_source) "
          "SELECT v.tenant_id, v.id, now(), now(), $1 FROM variants v WHERE v.tenant_id = $2 AND v.id = ANY(CAST($3 AS uuid[])) "
          "ORDER BY v.id ON CONFLICT (tenant_id, variant_id) DO UPDATE SET pending_since = COALESCE(s.pending_since, now()), "
          "pending_touched_at = now(), pending_source = EXCLUDED.pending_source")
LOOKUP = "SELECT v.id FROM variants v JOIN products p ON v.product_id = p.id WHERE p.store_id = $1 AND v.external_id = $2"
DEDUPE = ("SELECT EXISTS (SELECT 1 FROM webhook_events WHERE external_event_id = $1 AND status = 'processed' "
          "AND (error IS NULL OR error NOT LIKE 'unlinked:%' OR matcher_version = $2))")
SUPERSEDE = ("SELECT topic || ' received ' || received_at FROM shopify_webhook_events WHERE tenant_id = $1 AND id <> $2 "
             "AND topic = ANY($3) AND payload_raw->>'admin_graphql_api_id' = $4 AND received_at > $5 "
             "AND processed_at IS NOT NULL AND process_error IS NULL AND superseded_at IS NULL "
             "ORDER BY received_at DESC LIMIT 1")

T = 1          # the 17k-variant tenant
W = 4          # the largest webhook tenant
small = []
# MARK — inventory form (one inventory_levels/update webhook)
small.append(block("MARK_SQL inventory (17k-variant tenant)", T,
    "PREPARE q(text, text, text, uuid, text, text) AS " + MARK % INV,
    f"EXECUTE q('webhook:inventory_levels/update', now()::text, 'inventory_levels/update', '{tenant(T)}', "
    f"'{vnum(T, 777) + 500000000}', '{90000 + T}')"))
# MARK — order form (orders/updated with 2 line variants)
small.append(block("MARK_SQL order (17k-variant tenant, 2 gids)", T,
    "PREPARE q(text, text, text, uuid, text) AS " + MARK % ORD,
    f"EXECUTE q('webhook:orders/updated', now()::text, 'orders/updated', '{tenant(T)}', "
    f"'{{gid://shopify/ProductVariant/{vnum(T, 12)},gid://shopify/ProductVariant/{vnum(T, 9001)}}}')"))
small.append(block("TRACED_MARK_SQL (17k-variant tenant, 3 ids)", T,
    "PREPARE q(text, uuid, text) AS " + TRACED,
    f"EXECUTE q('traced:bazar', '{tenant(T)}', '{{{var(T, 5)},{var(T, 6000)},{var(T, 16000)}}}')"))
small.append(block("ShopifySyncService LOOKUP_VARIANT (17k-variant tenant)", T,
    "PREPARE q(uuid, text) AS " + LOOKUP,
    f"EXECUTE q('{store(T)}', 'gid://shopify/ProductVariant/{vnum(T, 15000)}')"))
key = hashlib.sha256(f"tn{W * 10000000 + 5000}:{5000 % 7}:5000".encode()).hexdigest()
small.append(block("Bosta dedupe (hit)", W, "PREPARE q(text, text) AS " + DEDUPE, f"EXECUTE q('{key}', '253')"))
small.append(block("Bosta dedupe (miss)", W, "PREPARE q(text, text) AS " + DEDUPE, f"EXECUTE q('{'0' * 64}', '253')"))
topics = "'{orders/updated,orders/create,orders/cancelled}'"
for lag in ("5 minutes", "9 days"):
    for label, g in (("HOT order gid", f"gid://shopify/Order/hot{W}"), ("ordinary order gid", f"gid://shopify/Order/{W * 10000000 + 1 + 1234}")):
        small.append(block(f"Supersede check — {label}, event {lag} old", W,
            "PREPARE q(uuid, uuid, text[], text, timestamptz) AS " + SUPERSEDE,
            f"EXECUTE q('{tenant(W)}', gen_random_uuid(), {topics}, '{g}', now() - interval '{lag}')"))
open(os.path.join(out, "small.sql"), "w").write(HEAD + "\n".join(small))

# EVALUATE_SQL: named → positional
ev = open(os.path.join(here, "evaluate.sql")).read()
order = ["t", "main", "mainGid", "mainNum", "ids", "cancelWindowMinutes", "settle", "holdMinutes"]
types = ["uuid", "uuid", "text", "text", "text", "int", "boolean", "int"]
ev = re.sub(r"(?<![:\w]):([A-Za-z]\w*)", lambda m: f"${order.index(m.group(1)) + 1}", ev)
prep = f"PREPARE ev({', '.join(types)}) AS {ev}"
import random
random.seed(7)
def ids(idx, vns): return "{" + ",".join(var(idx, v) for v in vns) + "}"
ev_blocks = []
for label, idx, vns in [
    ("EVALUATE 25 ids, 17k-variant tenant", 1, range(1, 26)),
    ("EVALUATE 1000 ids, 17k-variant tenant", 1, sorted(random.sample(range(1, 17061), 1000))),
    ("EVALUATE 25 ids, order-heavy tenant (12.6k orders)", 2, range(1, 26)),
    ("EVALUATE 25 ids, pieces-heavy tenant (d6e1 shape)", 4, range(1, 26)),
]:
    for fmt in ("TEXT", "JSON"):
        ev_blocks.append(block(f"{label} [{fmt}]", idx, prep,
            f"EXECUTE ev('{tenant(idx)}', '{main(idx)}', 'gid://shopify/Location/{90000 + idx}', '{90000 + idx}', "
            f"'{ids(idx, vns)}', 30, true, 60)", fmt))
open(os.path.join(out, "evaluate_run.sql"), "w").write(HEAD + "\n".join(ev_blocks))
print("ok")
