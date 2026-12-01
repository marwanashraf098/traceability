# DB perf repro (ClickUp 123ru7v3m73)

Synthetic, prod-shaped dataset on a local Postgres 17 container plus the EXPLAIN harness used for the DB perf
follow-ups. **No prod data**: every value is generated. Row counts, mixes and payload sizes come from prod `pg_class`
and `pg_stats` only (2026-12-01).

## Steps

```bash
docker run -d --name perfrepro -e POSTGRES_PASSWORD=postgres -p 0:5432 --shm-size=1g postgres:17 \
  -c shared_buffers=512MB -c work_mem=8MB -c max_wal_size=4GB
P=$(docker port perfrepro 5432 | head -1 | cut -d: -f2)
# schema (stop at the version you want to measure "before")
docker run --rm -v "$PWD/src/main/resources/db/migration":/flyway/sql:ro flyway/flyway:10 \
  -url=jdbc:postgresql://host.docker.internal:$P/postgres -user=postgres -password=postgres \
  -locations=filesystem:/flyway/sql -postgresql.transactional.lock=false -target=254 migrate
docker cp scripts/dev/db-perf-repro/gen.sql perfrepro:/gen.sql
docker exec perfrepro psql -U postgres -q -f /gen.sql          # ~3 min; ends with ANALYZE
docker exec perfrepro psql -U postgres -c "ALTER ROLE app_user PASSWORD 'pw'"
```

To get EVALUATE_SQL's text, compile `Dump.java` against `target/classes` plus the Maven classpath and write it to
`evaluate.sql` next to `mk.py`. Then:

```bash
python3 mk.py out/        # out/small.sql + out/evaluate_run.sql
docker cp out/small.sql perfrepro:/small.sql
docker exec -e PGPASSWORD=pw perfrepro psql -h localhost -U app_user -d postgres -f /small.sql > out/x.txt
python3 sum.py out/x.txt                  # time, top-level buffers and indexes per query
python3 breakdown.py out/evaluate.txt     # EVALUATE_SQL buffers per CTE / subplan (JSON plans)
python3 exp.py                            # out/exp2.sql: local-only EVALUATE_SQL variants (fu MATERIALIZED, fu_main narrowing)
```

## How each query runs

Every query runs as `app_user` under RLS:

- the tenant GUC is set with `SET LOCAL` inside a transaction (TenantAwareConnection's shape);
- `plan_cache_mode = force_custom_plan`;
- it is `PREPARE`d, like the app's JDBC prepared statements;
- it is run with `EXPLAIN (ANALYZE, BUFFERS)`, then `ROLLBACK`.

The upserts really execute and are rolled back.

"Cold" means first run after `docker restart` (empty shared_buffers; the OS cache stays warm).

## Tenants

- **1 (`var17k`):** 17,060 variants and few orders.
- **2 (`ord26`):** 12.6k orders and 530 variants. Its EVALUATE_SQL cost matches prod's (~400 ms, ~230k buffer hits).
- **4 (`d6e1`):** most pieces and webhooks.
