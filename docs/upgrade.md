# Upgrade & Rollback Guide (v0.0.1 → v0.0.2)

English · [简体中文](upgrade.zh-CN.md) · [Deploy & first setup](deployment.md) · [Documentation](README.md)

Use this guide for Docker Compose deployments running the official prebuilt images. For a brand-new site, follow [Quick install](deployment.md#quick-install).

v0.0.2 keeps the same three Compose files and single PostgreSQL schema (V1) as v0.0.1 — **do not bootstrap the site again or rerun V1**. Before switching, verify that the target release images are available on [GitHub Releases](https://github.com/zooway-dev/zooway/releases).

> [!CAUTION]
> **Two hard rules during an upgrade**:
> 1. **Never delete or regenerate `.env`** (a new password cannot connect to the existing PostgreSQL database, and a new `ZOOWAY_CREDENTIAL_KEY` cannot decrypt stored provider keys).
> 2. **Never run `docker compose down -v`** (it destroys database and billing spool volumes).

## 1. Identify your existing deployment

Open a dedicated Bash session and keep using it through the procedure. Stop immediately on any error; if you reopen the shell, rerun this section and keep the `backup` path created in Step 2. Avoid shell exports that override credentials, database settings, volumes, or images in `.env`.

Set `mode` below to `standalone`, `external-pg`, or `cluster` (update the directory or project name if you customized `ZOOWAY_DIR` or `-p`):

```bash
set -eu
mode=standalone
case "$mode" in
  standalone)  dir="$HOME/.zooway";             project=zooway-studio;      apps=(app) ;;
  external-pg) dir="$HOME/.zooway-external-pg"; project=zooway-external-pg; apps=(app) ;;
  cluster)     dir="$HOME/.zooway-cluster";     project=zooway-cluster;     apps=(control protocol gateway) ;;
  *) exit 1 ;;
esac
cd "$dir"
test -f .env
test -f compose.yaml
dc=(docker compose --env-file .env -p "$project" -f compose.yaml)
if test -f compose.override.yaml; then
  dc+=(-f compose.override.yaml)
elif test -f compose.override.yml; then
  dc+=(-f compose.override.yml)
fi
"${dc[@]}" ps
"${dc[@]}" config --images
```

Verify that `ps` lists your live containers. If you attach extra monitoring or collector Compose files, include all original `-f` flags in the same order.

| Mode | Deployment | Applications to replace | Data & logs to preserve |
| --- | --- | --- | --- |
| `standalone` (B) | Bundled PostgreSQL | `app` | `postgres`, `pg-data` (or original `ZOOWAY_PG_DATA`), and the `jsonl` volume |
| `external-pg` (A) | External PostgreSQL / RDS | `app` | Original JDBC URL, database, credentials, and the `jsonl` volume |
| `cluster` (C) | Three-service reference | `control`, `protocol`, `gateway` | Original PostgreSQL data, `jsonl-protocol`, and `jsonl-gateway` volumes (run one release across all three) |

## 2. Back up config & pull target images

Record a verification baseline first: admin sign-in method, site name, one model or alias granted to a team, that team's wallet balance and reserved holds, and a past request's `X-Request-Id`, usage, and charge (keep secrets out of screenshots and tickets).

Back up your Compose and environment files (`0700` directory):

```bash
umask 077
backup=$(mktemp -d "$HOME/zooway-backup.XXXXXXXX")
cp .env compose.yaml "$backup/"
for file in compose.override.yaml compose.override.yml init-env.sh; do
  if test -f "$file"; then cp "$file" "$backup/"; fi
done
"${dc[@]}" images > "$backup/images.txt"
printf '%s\n' "$backup"
```

Save the printed backup path along with any extra Compose files, external secrets, and previous image digests. Then pin the target version:

- **Reuse your existing Compose files**: `ZOOWAY_REF` only picks which files `install.sh` downloads; reusing your local `compose.yaml` preserves local tweaks.
- **Pin the image tag**: keep a single `ZOOWAY_IMAGE_TAG=v0.0.2` line in `.env` (explicit `ZOOWAY_IMAGE` or per-service `ZOOWAY_*_IMAGE` entries override the common tag and must be updated together; check for [shell environment overrides](https://docs.docker.com/compose/how-tos/environment-variables/variable-interpolation/)).

Pull the new images while keeping old images cached locally:

```bash
"${dc[@]}" config --images
"${dc[@]}" pull "${apps[@]}"
```

If pulling fails, restore the previous image setting — your running services remain untouched. Schedule a maintenance window for the steps below.

## 3. Drain writes & back up PostgreSQL

1. Pause incoming traffic, payment webhooks, and admin writes. Wait for in-flight requests, async jobs, and billing reports to drain, then confirm zero unexpected holds and record final wallet balances.
2. Stop only the application containers while **leaving PostgreSQL running** (keep log volumes intact in case unacknowledged billing segments remain). In default cluster mode (C), Compose stops `Gateway → Protocol → Control` in reverse `depends_on` order; if you removed dependencies, stop them in that order manually:

```bash
"${dc[@]}" stop "${apps[@]}"
```

3. Back up the database:

**Bundled PostgreSQL (B / C)** ships with [pg_dump](https://www.postgresql.org/docs/15/app-pgdump.html) (default role and database shown):

```bash
"${dc[@]}" exec -T postgres pg_dump -U zooway -d zooway -Fc > "$backup/zooway.dump"
"${dc[@]}" exec -T postgres pg_restore --list < "$backup/zooway.dump" > "$backup/contents.txt"
```

**External PostgreSQL / RDS (A)**: take a restorable database snapshot or run a matching `pg_dump -Fc` against your database, and record the snapshot ID, timestamp, and connection details.

> [!IMPORTANT]
> `pg_restore --list` only checks archive headers. Always verify your backup by restoring with [pg_restore](https://www.postgresql.org/docs/15/app-pgrestore.html) into an empty test database (or restoring your cloud snapshot into a temporary instance) and checking models, wallets, and historical bills. If backup verification fails, revert the image tag and restart the old containers.

## 4. Start & verify

Confirm PostgreSQL is healthy and the old apps have stopped, then start only the applications (in cluster mode the loop waits for `Control → Protocol → Gateway` in sequence; adjust the URL if you changed port or host):

```bash
for app in "${apps[@]}"; do
  "${dc[@]}" up -d --no-deps --wait "$app"
done
"${dc[@]}" ps
"${dc[@]}" images
curl -fsS http://127.0.0.1:8080/readyz
```

Complete these three checks before reopening traffic:

1. **Health & startup logs**: `/readyz` returns `HTTP 200`, Flyway validation passes, and stored provider credentials decrypt cleanly. **If an existing site shows Initial Setup, stop immediately and check your project name, database, and volumes.**
2. **Free key check**: use an original team key to [list models for free](quickstart-api.md#first-request) and confirm model IDs, channel aliases, grants, and existing model categories are intact.
3. **Ledger & site state**: verify site name, permissions, [historical bills](deployment.md#operator-bill) (same request ID, usage, currency, and full-precision amounts), wallet balance, and holds — no paid inference required. In cluster mode, verify all three services run the same version.

## 5. Roll back if needed

1. Pause traffic and writes again, drain in-flight work, and stop the apps as in Step 3. Save current config, logs, and a fresh post-upgrade database backup in a separate directory.
2. Restore the original Compose files, overrides, and image settings (if you previously used `latest`, explicitly pin the previous image digests or `v0.0.1`). Keep your current volumes and decryption keys. **Never run two Control versions against the same writable database.**
3. Verify `"${dc[@]}" config --images`, pull previous images if needed, repeat Step 4, and reconcile against the latest ledger recorded right before rollback (the v0.0.1 UI does not display new navigation presets or support channels, while stored data remains intact).

> [!CAUTION]
> **Restore the database only for actual data loss or corruption.** Always restore into an isolated instance first and reconcile payments, charges, adjustments, and pending reports created after the backup before deciding how to recover — overwriting live PostgreSQL with the pre-upgrade snapshot erases newer transactions.

[Documentation](README.md) · [Deploy & first setup](deployment.md) · [Environment variables](configuration.md) · [Security](../SECURITY.md)
