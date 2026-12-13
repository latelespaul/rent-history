# Server move: old VM (systemd + jar) to a Docker Compose VM

Deadline: the old server must be off by **2026-12-15**. Target: Oracle free-tier ARM64 (Ampere A1), Ubuntu or Oracle Linux.
Stack: `deploy/compose.prod.yml` = `api-live`, `api-dev`, `web-live`, `web-dev`, `caddy` (automatic HTTPS).
Images: `ghcr.io/latelespaul/rent-history-api` and `-web`, multi-arch (amd64 + arm64), tags `<shortsha>` and `dev-latest`
(built by `.github/workflows/release.yml` after CI is green on master).

Paths below: `/opt/doorway` is the repo checkout on the new VM, `/srv/doorway` is the state dir (data + backups).
On the old VM the DB files and `api.env` files are wherever the systemd units point; check with
`systemctl --user cat doorway-api doorway-api-prod` (`WorkingDirectory`, `EnvironmentFile`, `DB_URL`).
Anything marked **(adjust)** depends on that.

Two things to know before starting:

- Compose forces `PORT=8080`, `DB_URL=jdbc:sqlite:/app/data/rentrix.db` and `-Xmx768m`. So the SQLite file must be named
  `rentrix.db` in the new `data/` dir, and the old `PORT` / `DB_URL` lines in `api.env` are ignored. Media lives in `data/media`.
- Flyway migrations only go forward. If a newer image migrated the DB, an older image cannot open it: roll back with a DB
  backup, not just an older tag.

## 1. Prepare the new VM

```bash
# Ubuntu: Docker Engine + compose plugin (Oracle Linux: use Docker's CentOS/RHEL repo, same package names)
curl -fsSL https://get.docker.com | sudo sh
sudo usermod -aG docker "$USER"   # log out and in again
docker compose version
sudo apt-get install -y sqlite3 git      # Oracle Linux: sudo dnf install -y sqlite git
```

Firewall: open 80/tcp, 443/tcp and 443/udp, in **both** places.

- Oracle Cloud console: VCN, subnet, Security List: ingress 80, 443 from 0.0.0.0/0 (22 only from your IP).
- On the VM: Ubuntu `sudo iptables -I INPUT 6 -p tcp --dport 80 -j ACCEPT` (same for 443, and `-p udp` for 443), then
  `sudo netfilter-persistent save`; Oracle Linux `sudo firewall-cmd --permanent --add-port={80,443}/tcp --add-port=443/udp && sudo firewall-cmd --reload`.

Code and state dir:

```bash
sudo git clone https://github.com/latelespaul/rent-history /opt/doorway && sudo chown -R "$USER" /opt/doorway
sudo mkdir -p /srv/doorway/{live,dev}/{data,backups}
sudo chown -R 10001:10001 /srv/doorway        # 10001 = the user inside the API image
```

Log in to GHCR read-only. Create a GitHub **classic** token with only `read:packages` (a dedicated machine user is best), then:

```bash
echo "$GHCR_READ_TOKEN" | docker login ghcr.io -u <github-user> --password-stdin
```

(If the two packages are made public in GitHub, Packages settings, no login is needed.)

## 2. Copy env files and data from the old server

Do this twice: a rehearsal now (old server keeps serving), and the real copy at cutover (step 4).

On the **new VM**, create the config:

```bash
cd /opt/doorway/deploy
cp .env.example .env     # set LIVE_HOST, ADMIN_HOST, DEV_HOST, STATE_DIR=/srv/doorway, LIVE_TAG, DEV_TAG
scp old-vm:<path-to>/api-prod.env env/api-live.env      # (adjust) LIVE's api.env
scp old-vm:<path-to>/api.env      env/api-dev.env       # (adjust) DEV's api.env
chmod 600 .env env/*.env
```

Compare each copied env file with `env/*.env.example` (same variable names). Set `CORS_ALLOWED_ORIGINS`, `APP_BASE_URL` and
`APP_API_BASE_URL` to the public https URLs of that environment. Never commit these files (`.gitignore` covers them).

Pick tags: `LIVE_TAG` = the sha currently running on the old LIVE (the `BUILD` file in the tarball, or `build-<sha>` release),
`DEV_TAG` = `dev-latest`. Check the image exists and pulls: `docker compose -f compose.prod.yml pull`.
Images exist only for shas built after the `images` job was added to `release.yml` (a manual "Run workflow" uses the
workflow file of the chosen ref, so it cannot build an older sha). If the old LIVE sha has none, set `LIVE_TAG` to the first
master sha that has images. Flyway then migrates the copied DB forward on first start, so a rollback to the old server
(step 5) must use the old VM's own DB, not a copy of the migrated one.

`ADMIN_HOST` must match `ADMIN_HOSTS` in `env/api-live.env` (empty in both = no admin console).

On the **old VM**, make a consistent copy of each SQLite DB. For the real cutover, stop writes first (LIVE only):

```bash
systemctl --user stop doorway-api-prod            # stops writes; skip for the rehearsal
mkdir -p ~/move && cd ~/move
sqlite3 <path-to>/live/data/<live>.db ".backup '$HOME/move/live-rentrix.db'"    # (adjust)
sqlite3 <path-to>/dev/data/<dev>.db   ".backup '$HOME/move/dev-rentrix.db'"     # (adjust)
sqlite3 live-rentrix.db "PRAGMA integrity_check;"                                # must print: ok
tar -C <path-to>/live/data --exclude='*.db' --exclude='*.db-*' -cf live-media.tar .   # media, if any (adjust)
tar -C <path-to>/live        -cf live-backups.tar backups                            # old backups (adjust)
```

`.backup` is safe even while the service runs; stopping first just guarantees no write lands after the copy. Ship it:

```bash
scp ~/move/* new-vm:/tmp/move/
# on the new VM
cd /tmp/move
sudo cp live-rentrix.db /srv/doorway/live/data/rentrix.db
sudo cp dev-rentrix.db  /srv/doorway/dev/data/rentrix.db        # optional: DEV is wiped on deploy anyway
sudo tar -C /srv/doorway/live/data -xf live-media.tar
sudo tar -C /srv/doorway/live -xf live-backups.tar
sudo chown -R 10001:10001 /srv/doorway
sqlite3 /srv/doorway/live/data/rentrix.db "PRAGMA integrity_check;"      # ok
```

## 3. Bring it up and check (before any DNS change)

```bash
cd /opt/doorway/deploy
docker compose -f compose.prod.yml pull
docker compose -f compose.prod.yml up -d --wait --wait-timeout 300
docker compose -f compose.prod.yml ps               # all "healthy"
```

Health checks (the API readiness includes the database):

```bash
docker compose -f compose.prod.yml exec api-live curl -fsS localhost:8080/api/v1/actuator/health/readiness
docker compose -f compose.prod.yml exec api-dev  curl -fsS localhost:8080/api/v1/actuator/health/readiness
# through Caddy, before DNS points here (-k: the certificate cannot be issued until DNS arrives)
curl -ks --resolve doorwayliving.in:443:127.0.0.1 https://doorwayliving.in/api/v1/actuator/health/readiness
curl -ks --resolve doorwayliving.in:443:127.0.0.1 https://doorwayliving.in/ | grep '<div id="root">'
docker compose -f compose.prod.yml logs --tail=100 api-live      # Flyway ran clean, no startup guard errors
```

Spot-check LIVE data counts against the old server (for example `sqlite3 ... "select count(*) from <main tables>"` on both).
Caddy cannot get certificates until DNS points at the VM; that is expected in this step.

## 4. Cutover (DNS)

1. Lower the TTL of the A records to 300 s a day ahead.
2. Stop the old LIVE: `systemctl --user stop doorway-api-prod`, and the new LIVE so nothing holds the rehearsal DB open:
   `docker compose -f compose.prod.yml stop api-live`. Then `sudo rm -f /srv/doorway/live/data/rentrix.db-*` (stale journal/WAL files,
   `live/` only), re-do the copy of step 2 for LIVE (final `.backup`, media, backups), `chown`, `PRAGMA integrity_check` (ok), then
   `docker compose -f compose.prod.yml up -d --wait api-live`.
3. Switch DNS: A records `doorwayliving.in`, `www.doorwayliving.in` and the admin host (`ADMIN_HOST`, for example
   `admin.doorwayliving.in`) to the new VM's public IPv4, and the DEV host. For an sslip.io DEV host the name embeds the IP
   (`dev.<new-ip-dashed>.sslip.io`), so there is nothing to switch: set `DEV_HOST` in `.env` and the `*_ORIGINS`/`*_URL` values in
   `env/api-dev.env` to the new name, then `docker compose -f compose.prod.yml up -d`.
4. Watch Caddy obtain the certificates (one per host): `docker compose -f compose.prod.yml logs -f caddy` ("certificate obtained successfully").
5. Verify from outside: `curl -fsS https://doorwayliving.in/api/v1/actuator/health/readiness`, open the site, sign in, load a property page.
6. Keep the old VM stopped but intact for a week.

## 5. Rollback to the old server

Possible any time while the old VM and its data are intact (before 2026-12-15):

1. Stop LIVE on the new VM so it stops taking writes: `docker compose -f compose.prod.yml stop api-live`.
2. If the new LIVE took writes you want to keep (only when it runs the old LIVE's sha, so no migration ran), copy its DB back: `sqlite3 /srv/doorway/live/data/rentrix.db ".backup '/tmp/rentrix-back.db'"`,
   then copy it over the old LIVE DB file (after saving the old one) and `chown` it to the old service user.
3. Start the old services: `systemctl --user start doorway-api-prod doorway-api`.
4. Point the A records back at the old VM's IP (TTL 300 s makes this quick). The old Caddy keeps its certificates.

## 6. After the move: DEV deploys and LIVE promotes

Pipeline: PR merged to master, CI green, `Release` workflow publishes `<shortsha>` and `dev-latest` images and the `build-<sha>` tarball.
Everything is run in `/opt/doorway/deploy` (after `git pull` when the compose files themselves changed).

### DEV deploy (DEV DB is wiped on every DEV deploy, a captain rule)

```bash
cd /opt/doorway/deploy
docker compose -f compose.prod.yml stop api-dev
sudo rm -f /srv/doorway/dev/data/rentrix.db /srv/doorway/dev/data/rentrix.db-*    # DEV only, the dev/ path
sudo rm -rf /srv/doorway/dev/data/media && sudo install -d -o 10001 -g 10001 /srv/doorway/dev/data
sed -i 's/^DEV_TAG=.*/DEV_TAG=dev-latest/' .env      # or a specific <shortsha>
docker compose -f compose.prod.yml pull api-dev web-dev
docker compose -f compose.prod.yml up -d --wait api-dev web-dev
```

The API starts on an empty DB, Flyway recreates the schema, and `SEED_DEMO=true` in `env/api-dev.env` reseeds the demo data.
Double-check the path says `dev/`: **LIVE data is never wiped**, by any step of any deploy.

### LIVE promote (a build that has been running on DEV)

```bash
cd /opt/doorway/deploy
# 1. LIVE DB backup first, always (consistent copy, also while the API is running)
stamp=$(date +%Y%m%d-%H%M%S)
sqlite3 /srv/doorway/live/data/rentrix.db ".backup '/srv/doorway/live/backups/rentrix-$stamp.db'"
sqlite3 /srv/doorway/live/backups/rentrix-$stamp.db "PRAGMA integrity_check;"    # ok
# 2. promote = LIVE_TAG becomes the sha DEV runs (retag in .env, no rebuild)
sed -i 's/^LIVE_TAG=.*/LIVE_TAG=<shortsha>/' .env
docker compose -f compose.prod.yml pull api-live web-live
docker compose -f compose.prod.yml up -d --wait api-live web-live
curl -fsS https://doorwayliving.in/api/v1/actuator/health/readiness
```

Roll back a promote: set `LIVE_TAG` to the previous sha and `up -d` again. If the new build ran a migration, first stop `api-live` and restore
the backup from step 1 over `rentrix.db` (`chown 10001:10001`), then start the old tag. Keep the last ~14 LIVE backups
(`ls -1t /srv/doorway/live/backups | tail -n +15` lists the older ones to delete by hand; schedule a cron `sqlite3 .backup` nightly as well).

### Other

- Logs: `docker compose -f compose.prod.yml logs -f api-live` (json-file, 10 MB x 5 per service).
- Restart after a reboot is automatic (`restart: unless-stopped`, Docker enabled at boot: `sudo systemctl enable docker`).
- Caddy certificates live in the `doorway_caddy-data` named volume. Keep it (copy it too if a move should avoid re-issuing certificates).
- Never put real values in the repo: only `deploy/.env.example` and `deploy/env/*.env.example` (dummy values) are committed.
