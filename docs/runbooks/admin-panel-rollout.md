# Super admin A1b — admin panel rollout (admin.tracedtech.com)

**Status: DONE — deployed 2026-12-04.** Every step below was run on prod (merges d5a79222, 94e0248e, 9e72d537; V267
applied 18:36 Cairo; first founder enrolled with 2 passkeys). Keep this as the reference for a re-run or a new
environment.

| Step | Status (2026-12-04) |
|---|---|
| 1. Env vars | done |
| 2. Deploy | done — V267 18:36 Cairo (first build failed on a Maven SNAPSHOT range; fixed in 94e0248e) |
| 3. Role login | done — can log in, no BYPASSRLS, not superuser, no tenant table, admin tables RLS forced. **`pg_read_all_stats` NOT granted** (postgres can't on Supabase) — deferred: needed only for A3 Health |
| 4. DNS | done — `admin` → 167.233.46.223 |
| 5. Certificate | done — expires 2027-03-04, certbot auto-renew |
| 6. 443 block | done — merged 9e72d537, nginx -t passed, nginx restarted |
| 7. Smoke checks | done — all as expected (below), plus `/admin.html` direct → 404 by design |
| 8. First founder | done — enrolled with 2 passkeys, sign-in works, audit log shows the sequence |

**Follow-ups (A2):**
- HSTS is sent twice on admin.tracedtech.com (nginx and the app). Keep one.
- `HEAD /sign-in` answers 401 while `GET /sign-in` answers 200. Allow HEAD on the panel's pages or document it.

Order matters:
1. **Env vars first** — production refuses to start without them.
2. App deploy — V267 creates the `traced_admin` role, NOLOGIN. The same pull brings the admin port-80 nginx block.
3. The role's login.
4. DNS.
5. Certificate.
6. Merge the 443 branch, pull, test, restart nginx.
7. Smoke checks.
8. The first founder.

Never paste a secret into chat, a ticket or a screenshot. Check secrets by length only.

## 1. Server env vars (~/traceability/.env — the compose `env_file`) — before the app deploy

| Variable | Value / how to generate |
|---|---|
| `ADMIN_HOST` | `admin.tracedtech.com` |
| `ADMIN_WEBAUTHN_RP_ID` | `admin.tracedtech.com`. The passkeys are bound to it: never change it later, or every passkey stops working. |
| `ADMIN_WEBAUTHN_ORIGIN` | `https://admin.tracedtech.com` |
| `ADMIN_SESSION_PEPPER` | `openssl rand -base64 48` (64 chars; ≥ 32 required). Changing it logs every admin out and voids open enrollment links. |
| `ADMIN_DB_PASSWORD` | `openssl rand -base64 33 \| tr -d '/+='` (≥ 20 chars, not `postgres`). The same value goes into the role in step 3. |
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

## 2. Deploy the app (A1b merged to main)

This is the standard deploy, with the one-off `nginx -t` between the pull and the build: the pull brings the
admin.tracedtech.com port-80 block (ACME + 301) and the 404s for `/admin-api`, `/admin-assets` and `/admin.html` on
app.tracedtech.com and returns.tracedtech.com.

```bash
cd ~/traceability
git checkout -- shopify.app.toml && git pull

# test the pulled nginx.conf in a one-off container on the compose network, before touching the live one
docker run --rm --network deploy_internal \
  -v ~/traceability/deploy/nginx.conf:/etc/nginx/nginx.conf:ro \
  -v /etc/letsencrypt:/etc/letsencrypt:ro -v /var/www/certbot:/var/www/certbot:ro \
  -v ~/traceability/marketing:/usr/share/nginx/marketing:ro \
  nginx:1.27-alpine nginx -t                    # "syntax is ok" + "test is successful"

docker compose -f deploy/docker-compose.yml build --no-cache app
docker compose -f deploy/docker-compose.yml up -d app
docker compose -f deploy/docker-compose.yml restart nginx
```

The new image makes `up -d` recreate the container, so the step-1 `.env` values are read.

What to see:
- Flyway applies V267.
- Startup log: `Admin panel: on for host admin.tracedtech.com`.
- Possibly a V267 NOTICE about `pg_read_all_stats`. It means the migration role couldn't grant it; step 3 does.

The app starts normally even though `traced_admin` can't log in yet: the admin pool opens no connection until a
request. Until step 3, every `/admin-api` request answers **503 `ADMIN_UNAVAILABLE`**, not 500. The merchant app is
unaffected.

## 3. Role login (psql as the owner, interactive)

psql isn't installed on the server, so run it in a one-off container. Use `-it`, because `\password` prompts:

```bash
docker run --rm -it -v ~/traceability/scripts/ops:/ops postgres:16-alpine \
  psql "<owner connection string>" -v ON_ERROR_STOP=1 -f /ops/2026-12-03-admin-a1b-role.sql
```

- `\password` prompts twice: paste `ADMIN_DB_PASSWORD` from `.env`.
- The script also grants `pg_read_all_stats` if it's missing. On Supabase, if `postgres` can't grant it, the script
  warns you to grant it from the SQL editor.
- Every `ok` must be `t`.
- No restart is needed: the admin pool connects on the next request (the 503s stop).

## 4. DNS

At GoDaddy, add an A record `admin` → the server's public IP, the same IP as `app`. Wait until
`dig +short admin.tracedtech.com` answers that IP. Then check the port-80 block:

```bash
curl -sI http://admin.tracedtech.com/x | head -3          # 301 → https://admin.tracedtech.com/x
```

## 5. Certificate

```bash
sudo certbot certonly --webroot -w /var/www/certbot -d admin.tracedtech.com
sudo ls /etc/letsencrypt/live/admin.tracedtech.com/     # fullchain.pem privkey.pem
```

Renewal uses the existing certbot.timer and its nginx-reload deploy hook. Nothing new is needed.

## 6. nginx — the 443 block (merged as 9e72d537)

The 443 server block was a ready commit on branch `feat/admin-nginx-443` (merged as 9e72d537 after the certificate
existed; the branch is deleted). In a new environment, add it **only now**:
a 443 block whose certificate doesn't exist fails `nginx -t` for every host.

```bash
# merge feat/admin-nginx-443 to main, then on the server:
cd ~/traceability
git checkout -- shopify.app.toml && git pull
docker run --rm --network deploy_internal \
  -v ~/traceability/deploy/nginx.conf:/etc/nginx/nginx.conf:ro \
  -v /etc/letsencrypt:/etc/letsencrypt:ro -v /var/www/certbot:/var/www/certbot:ro \
  -v ~/traceability/marketing:/usr/share/nginx/marketing:ro \
  nginx:1.27-alpine nginx -t                    # must pass before the restart
docker compose -f deploy/docker-compose.yml restart nginx
```

No app rebuild is needed: the branch changes only `deploy/nginx.conf`.

## 7. Smoke checks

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

## 8. The first founder (CLI — same jar, no web server)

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

The CLI reads `ADMIN_DB_*`, `ADMIN_SESSION_PEPPER` and `ADMIN_HOST` from the container environment (the same `.env`).
It falls back to `DATABASE_URL` for the URL.

## Rollback

Deploy the previous image. V267 only adds the role and six admin tables, and nothing else reads them. The admin panel
then disappears: nginx's 443 block proxies to an app with no admin routes, which answers 404. Leave the role and the
tables in place.
