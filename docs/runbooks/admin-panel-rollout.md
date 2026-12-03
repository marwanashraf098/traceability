# Super admin A1b — admin panel rollout (admin.tracedtech.com)

Order matters: **the env vars first** (production refuses to start without them), then the app deploy (V267 creates
the `traced_admin` role, NOLOGIN), then the role's login, then DNS + nginx, then the first founder.

Never paste a secret into chat, a ticket or a screenshot. Check secrets by length only.

## 1. Server env vars (~/traceability/.env — the compose `env_file`) — before the app deploy

| Variable | Value / how to generate |
|---|---|
| `ADMIN_HOST` | `admin.tracedtech.com` |
| `ADMIN_WEBAUTHN_RP_ID` | `admin.tracedtech.com` (the passkeys are bound to it — never change it later, every passkey would stop working) |
| `ADMIN_WEBAUTHN_ORIGIN` | `https://admin.tracedtech.com` |
| `ADMIN_SESSION_PEPPER` | `openssl rand -base64 48` (64 chars; ≥ 32 required). Changing it logs every admin out and voids open enrollment links. |
| `ADMIN_DB_PASSWORD` | `openssl rand -base64 33 \| tr -d '/+='` (≥ 20 chars, not `postgres`). Same value goes into the role in step 3. |
| `ADMIN_DB_USER` | Only on the Supabase pooler: `traced_admin.<project-ref>` (the same `.<project-ref>` suffix the app's own DB user carries). Default `traced_admin`. |
| `ADMIN_DB_URL` | Optional; defaults to the app's JDBC URL (`DATABASE_URL`). Must be port 5432 (session pooler), never 6543. |

Check lengths only:

```bash
grep -c '^ADMIN_' .env                       # 5 (6–7 with ADMIN_DB_USER / ADMIN_DB_URL)
grep '^ADMIN_SESSION_PEPPER=' .env | cut -d= -f2- | tr -d '\n' | wc -c   # ≥ 32
grep '^ADMIN_DB_PASSWORD='    .env | cut -d= -f2- | tr -d '\n' | wc -c   # ≥ 20
```

Startup refuses in production when any of the five is missing or malformed. The message names the variable and the
reason, never the value.

## 2. Deploy the app

The usual app-only rebuild: `docker compose -f deploy/docker-compose.yml up -d --build --force-recreate app`. Use
`--force-recreate`, because env changes aren't picked up by `restart`. Flyway applies V267.
- Startup log: `Admin panel: on for host admin.tracedtech.com`.
- Look for a V267 NOTICE about `pg_read_all_stats`. It means the migration role couldn't grant it, and step 3 does it.

The admin pool is lazy. The app starts and runs before step 3; the admin API just can't reach the database yet.

## 3. Role login (psql as the owner, interactive)

```bash
psql "<owner connection string>" -f scripts/ops/2026-12-03-admin-a1b-role.sql
```

`\password` prompts twice: paste `ADMIN_DB_PASSWORD` (from `.env`). The script also grants `pg_read_all_stats` if it's missing (on
Supabase, if `postgres` can't grant it, the script warns: grant it from the SQL editor). Every `ok` must be `t`.

## 4. DNS

At GoDaddy, add an A record `admin` → the server's public IP, the same IP as `app`. Wait until
`dig +short admin.tracedtech.com` answers that IP.

## 5. nginx — port 80 first

`deploy/nginx.conf` on main already has the admin.tracedtech.com port-80 block (ACME + 301), plus 404 for
`/admin-api`, `/admin-assets` and `/admin.html` on app.tracedtech.com and returns.tracedtech.com.

```bash
# test the new conf in a one-off container on the compose network before touching the live one
docker run --rm --network deploy_internal \
  -v ~/traceability/deploy/nginx.conf:/etc/nginx/nginx.conf:ro \
  -v /etc/letsencrypt:/etc/letsencrypt:ro -v /var/www/certbot:/var/www/certbot:ro \
  -v ~/traceability/marketing:/usr/share/nginx/marketing:ro \
  nginx:1.27-alpine nginx -t
docker compose -f deploy/docker-compose.yml restart nginx
curl -sI http://admin.tracedtech.com/x | head -3          # 301 → https://admin.tracedtech.com/x
```

## 6. Certificate

```bash
sudo certbot certonly --webroot -w /var/www/certbot -d admin.tracedtech.com
sudo ls /etc/letsencrypt/live/admin.tracedtech.com/     # fullchain.pem privkey.pem
```

Renewal uses the existing certbot.timer and its nginx-reload deploy hook. Nothing new is needed.

## 7. nginx — the 443 block

Paste `deploy/nginx-admin-443.conf` into `deploy/nginx.conf`, inside `http { }`, right after the admin.tracedtech.com
port-80 block. Commit that to main (same change as the server) so the repo matches production. Then repeat the
one-off `nginx -t` from step 5, followed by `restart nginx`.

## 8. Smoke checks

```bash
H=admin.tracedtech.com
curl -sI https://$H/sign-in | grep -iE '^HTTP|content-security|x-robots|referrer-policy|strict-transport'
                                                     # 200, CSP default-src 'none', noindex, no-referrer, HSTS
curl -s  -o /dev/null -w '%{http_code}\n' https://$H/admin-api/auth/session   # 401
curl -s  -o /dev/null -w '%{http_code}\n' https://$H/api/v1/me                # 404
curl -s  -o /dev/null -w '%{http_code}\n' https://$H/actuator/health          # 404
curl -s  -o /dev/null -w '%{http_code}\n' -X POST https://$H/admin-api/auth/login/password \
     -H 'Content-Type: application/json' -d '{}'                              # 403 (no Origin / X-Admin-CSRF)
curl -s  -o /dev/null -w '%{http_code}\n' https://app.tracedtech.com/admin-api/auth/session     # 404
curl -s  -o /dev/null -w '%{http_code}\n' https://returns.tracedtech.com/admin.html             # 404
curl -s  -o /dev/null -w '%{http_code}\n' https://app.tracedtech.com/actuator/health           # 200 (unchanged)
```

## 9. The first founder (CLI — same jar, no web server)

```bash
docker compose -f deploy/docker-compose.yml exec app java -jar app.jar admin create-user you@example.com
```

The CLI prints a single-use link: `https://admin.tracedtech.com/enroll#t=…`. It expires in 15 minutes and is shown in
the terminal only, never emailed or logged. Open it on the laptop that will hold the first passkey:
1. Set the password (12+ characters).
2. Register passkey 1 (e.g. the laptop's Touch ID).
3. Register passkey 2 (e.g. a YubiKey).
4. Sign in: email, password, then a passkey.

Every passkey added emails all active admins.

Other commands:

```bash
… exec app java -jar app.jar admin list-users
… exec app java -jar app.jar admin reset-passkeys you@example.com   # lost both passkeys: removes them, ends sessions, prints a new link
… exec app java -jar app.jar admin disable-user someone@example.com # ends sessions, voids links
```

The CLI reads `ADMIN_DB_*`, `ADMIN_SESSION_PEPPER` and `ADMIN_HOST` from the container environment (the same `.env`; it falls back to `DATABASE_URL` for the URL).

## Rollback

Deploy the previous image. V267 only adds the role and six admin tables, and nothing else reads them. The admin panel
then disappears: nginx's 443 block proxies to an app with no admin routes, which answers 404. Leave the role and the
tables in place.
