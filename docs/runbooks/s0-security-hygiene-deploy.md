# S0 — security hygiene before billing: deploy runbook

Branch `feat/s0-security-hygiene`. No migration. Run on the server, in `~/traceability`.
Every command prints names, lengths or yes/no only — never a secret value. Don't paste any output that shows a value.

## 1. Pre-check (BEFORE pulling — on the running container)

What the running app actually sees (env_file + compose), names and lengths only:

```sh
cd ~/traceability
docker compose -f deploy/docker-compose.yml exec -T app sh -c 'for n in JWT_SECRET SHOPIFY_CLIENT_SECRET APP_DB_PASSWORD FLYWAY_DB_PASSWORD SPRING_MAIL_HOST SPRING_MAIL_PORT SPRING_MAIL_USERNAME SPRING_MAIL_PASSWORD APP_EMAIL_FROM TRACED_ENVIRONMENT; do eval "v=\${$n-__UNSET__}"; if [ "$v" = "__UNSET__" ]; then echo "$n UNSET"; else echo "$n length=${#v}"; fi; done'
```

Dev-default and URL-password checks (yes/no only):

```sh
docker compose -f deploy/docker-compose.yml exec -T app sh -c 'case "$JWT_SECRET" in ZGV2LW9ubHkt*) echo "JWT_SECRET is the DEV DEFAULT";; *) echo "JWT_SECRET not the dev default";; esac; case "$SHOPIFY_CLIENT_SECRET" in dev-client-secret*) echo "SHOPIFY_CLIENT_SECRET is the DEV DEFAULT";; *) echo "SHOPIFY_CLIENT_SECRET not the dev default";; esac; for n in APP_DB_PASSWORD FLYWAY_DB_PASSWORD; do eval "v=\${$n-}"; if [ "$v" = "postgres" ]; then echo "$n is the DEV DEFAULT"; else echo "$n not the dev default"; fi; done; case "$DATABASE_URL" in *password=*) echo "DATABASE_URL carries password= : yes";; *) echo "DATABASE_URL carries password= : no";; esac; case "$FLYWAY_DB_URL" in *password=*) echo "FLYWAY_DB_URL carries password= : yes";; *) echo "FLYWAY_DB_URL carries password= : no";; esac'
```

**Go only if ALL of these hold** (otherwise fix `.env` first — the new build would refuse to start):

| Check | Needed |
|---|---|
| `JWT_SECRET` | set, length ≥ 32, not the dev default |
| `SHOPIFY_CLIENT_SECRET` | set, length ≥ 32, not the dev default |
| `APP_DB_PASSWORD` | set and not the dev default — OR `DATABASE_URL carries password= : yes` |
| `FLYWAY_DB_PASSWORD` | set and not the dev default — OR `FLYWAY_DB_URL carries password= : yes` |
| `SPRING_MAIL_HOST` | set (length > 0) — the other `SPRING_MAIL_*` / `APP_EMAIL_FROM` as your SMTP provider needs |
| `TRACED_ENVIRONMENT` | UNSET (it is added in step 3) |

If `SPRING_MAIL_HOST` is UNSET: STOP and report — production mail isn't configured, which also means today's
password-reset emails are being written to the app log by the log-only gateway.

Baseline for the log-level check (com.traceability DEBUG lines in the last 10 minutes, expect > 0 today):

```sh
docker compose -f deploy/docker-compose.yml logs app --since 10m | grep -c ' DEBUG '
```

## 2. Pull and test the new nginx.conf (before it goes live)

```sh
cd ~/traceability
git checkout -- shopify.app.toml && git pull
docker run --rm --network deploy_internal -v ~/traceability/deploy/nginx.conf:/etc/nginx/nginx.conf:ro -v /etc/letsencrypt:/etc/letsencrypt:ro nginx:1.27-alpine sh -c 'grep -c billing_return /etc/nginx/nginx.conf; nginx -t'
```

Expect `3` (the mounted file is the NEW one — the single-file bind-mount trap) and `test is successful`.
If not: stop, nginx stays on its old config.

## 3. Turn on production mode and deploy

Append the line (no secret involved):

```sh
cd ~/traceability
grep -c '^TRACED_ENVIRONMENT=' .env
printf 'TRACED_ENVIRONMENT=production\n' >> .env
grep -c '^TRACED_ENVIRONMENT=production$' .env
```

The first count must be `0` before appending, the second `1`.

```sh
docker compose -f deploy/docker-compose.yml build --no-cache app
docker compose -f deploy/docker-compose.yml up -d --force-recreate app
docker compose -f deploy/docker-compose.yml restart nginx
```

(`--force-recreate` — an env change is not picked up by `restart`.)

## 4. Verify

Startup (no refusal, app healthy):

```sh
docker compose -f deploy/docker-compose.yml ps app
docker compose -f deploy/docker-compose.yml logs app --since 10m | grep -c 'refusing to start'
docker compose -f deploy/docker-compose.yml logs app --since 10m | grep -E 'Started TraceabilityApplication|Encryption key ring'
```

Expect `healthy`, `0`, and the Started + encryption lines.

Log level — com.traceability now INFO (after a few minutes of traffic):

```sh
docker compose -f deploy/docker-compose.yml logs app --since 5m | grep -c ' DEBUG '
docker compose -f deploy/docker-compose.yml logs app --since 5m | grep -c ' INFO '
```

Expect `0` DEBUG and INFO > 0.

nginx — live config, and the billing path logged without its query:

```sh
docker compose -f deploy/docker-compose.yml exec -T nginx sh -c 'grep -c billing_return /etc/nginx/nginx.conf; nginx -t'
curl -s -o /dev/null -w '%{http_code}\n' 'https://app.tracedtech.com/billing/return?s0check=QUERYMUSTNOTBELOGGED'
curl -s -D - -o /dev/null 'https://app.tracedtech.com/billing/return' | grep -i '^referrer-policy'
docker compose -f deploy/docker-compose.yml logs nginx --since 5m | grep 'billing/return'
docker compose -f deploy/docker-compose.yml logs nginx --since 5m | grep -c 'QUERYMUSTNOTBELOGGED'
```

Expect `3` + `test is successful`, a 200 (the SPA), `referrer-policy: no-referrer`, a `"GET /billing/return HTTP/…"`
line, and `0`.

Sign-in smoke: sign in on app.tracedtech.com and open Settings → Connections (Shopify card still shows connected).

## Rollback

Production mode only (keeps the new build):

```sh
cd ~/traceability
sed -i '/^TRACED_ENVIRONMENT=/d' .env
grep -c '^TRACED_ENVIRONMENT=' .env
docker compose -f deploy/docker-compose.yml up -d --force-recreate app
```

(Expect `0`.) The code change is safe to roll back to the previous image too — no migration.
