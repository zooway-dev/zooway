# Upgrade and rollback from v0.0.2 to v0.0.3

English · [简体中文](upgrade.zh-CN.md) · [Deploy & first setup](deployment.md) · [Documentation](README.md)

This guide covers the three prebuilt Docker Compose deployments. **Wait until the [release](https://github.com/zooway-dev/zooway/releases) and every image you need are available.** Rehearse the upgrade and rollback on an isolated restore first. Allow a short maintenance window based on drain time, database size and partition count.

| Starting point | What Control does at startup |
| --- | --- |
| [New site on an empty database](deployment.md#quick-install) | Runs V1 and V2, then initializes the factory catalog and diagnostic team in the same transaction. |
| v0.0.2 with a valid V1 | Validates V1 and applies only V2. Existing catalog edits, grants, settlement terms and switch settings survive. Restarts do not reload factory data. |

> [!CAUTION]
> Drain **every old Gateway** before switching. An old Gateway can still bypass the new per-request funds check. Never mix Control versions on a writable database or point v0.0.2 at V2. Keep the original `.env`, all versions of `ZOOWAY_CREDENTIAL_KEY` in order, database and log volumes. Never reinitialize the site or run `docker compose down -v`.

## 1. Identify the live project and check V1

Use a dedicated Bash session without conflicting shell exports. Set `mode`, the directory and project name to match the original installation. Add any extra `-f` files to `dc` in their original order before `ps`. Stop on errors. If you reopen the shell, rebuild `dc` and reuse the backup path from step 2.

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

Check that `ps` lists your live containers. Preserve the following resources.

| Mode | Deployment | Applications to replace | Data & logs to preserve |
| --- | --- | --- | --- |
| `standalone` (B) | Bundled PostgreSQL | `app` | `postgres`, `pg-data` (or original `ZOOWAY_PG_DATA`), and the `jsonl` volume |
| `external-pg` (A) | External PostgreSQL / RDS | `app` | Original JDBC URL, database, credentials, and the `jsonl` volume |
| `cluster` (C) | Three-service reference | `control`, `protocol`, `gateway` | Original PostgreSQL data, `jsonl-protocol`, and `jsonl-gateway` volumes (run one release across all three) |

Run this read-only query on the application database. With bundled PostgreSQL, open `"${dc[@]}" exec postgres psql -U zooway -d zooway` and exit with `\q`.

```sql
SELECT version, script, checksum, success
FROM flyway_schema_history
ORDER BY installed_rank;
```

Expect exactly one row with `version=1`, `script=V1__init.sql`, Flyway `checksum=-177378753` and `success=true`. **Stop** on unknown versions, a failed entry, a checksum mismatch or a nonempty database with missing history. Check the database, schema and original release files. Never run `repair`, edit history or execute migration SQL by hand.

## 2. Back up configuration and stage the images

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

Keep the printed path private. Back up extra Compose files, external secrets and the exact previous image digests separately. Keep those images available for rollback.

Reuse the original Compose files. In `.env` keep one `ZOOWAY_IMAGE_TAG=v0.0.3` entry. Update any full `ZOOWAY_IMAGE` or per-service `ZOOWAY_*_IMAGE` references together, since these override the tag. `ZOOWAY_REF` selects installer files only. Verify the resolved images before pulling.

```bash
"${dc[@]}" config --images
"${dc[@]}" pull "${apps[@]}"
```

If the pull fails, restore the original image settings and leave the running applications in place.

## 3. Drain and verify a full backup

1. Block new requests and admin writes. Pause payment callbacks with a way to replay them. Drain requests, streams, jobs, billing retries and any message queues. Check that Control has acknowledged the billing logs. Record unresolved request IDs, provider jobs and callback references.
2. Record the site name, admin access, customized models and grants, diagnostic permissions and billing mode, conversion and Batch settings, orders, wallet entries, balances and holds by currency, outstanding requests and sequence values. Save a historical request ID with usage and full-precision charges. Keep credentials out of these records.
3. Stop only the applications. The loop stops Gateway, Protocol and Control in that order for the cluster. Keep PostgreSQL running and preserve the log volumes and upload positions at this point.

```bash
for ((i=${#apps[@]}-1; i>=0; i--)); do
  "${dc[@]}" stop "${apps[i]}"
done
```

For bundled PostgreSQL, take a full database dump using the original role and database. These commands use the defaults.

```bash
"${dc[@]}" exec -T postgres pg_dump -U zooway -d zooway -Fc > "$backup/zooway.dump"
"${dc[@]}" exec -T postgres pg_restore --list < "$backup/zooway.dump" > "$backup/contents.txt"
```

For external PostgreSQL, take a restorable snapshot or use a matching `pg_dump -Fc`. Record the backup time and snapshot ID.

**Verify the restore before starting the new version.** `pg_restore --list` only reads the archive directory. Restore into a separate empty database with `pg_restore --exit-on-error` or restore the snapshot to an isolated instance. Compare V1 history, grants, orders, balances, holds, bills and sequences with the baseline. Keep the restore disconnected from production queues, callbacks and providers. If verification fails, stop here.

## 4. Migrate one instance and verify before reopening

Keep traffic blocked. Check that PostgreSQL is healthy and all old applications have stopped. Start just one `control` in the cluster or one `app` with embedded Control.

```bash
"${dc[@]}" up -d --no-deps --wait "${apps[0]}"
"${dc[@]}" logs --tail 100 "${apps[0]}"
```

Repeat the step 1 query. V1 must be unchanged, with exactly one new row containing `version=2`, `script=V2__site_and_catalog.sql`, `checksum=-1184681374` and `success=true`. Compare the step 3 baseline, including the diagnostic grants and settlement mode. Restart that one instance and repeat the checks to rule out reseeding.

```bash
"${dc[@]}" stop "${apps[0]}"
"${dc[@]}" up -d --no-deps --wait "${apps[0]}"
```

Once verified, start the remaining services from the same version, Protocol before Gateway. Adjust the readiness URL for a custom port or host.

```bash
for ((i=1; i<${#apps[@]}; i++)); do
  "${dc[@]}" up -d --no-deps --wait "${apps[i]}"
done
"${dc[@]}" ps
"${dc[@]}" images
curl -fsSi http://127.0.0.1:8080/readyz
```

- Require HTTP 200 from `/readyz`. Sign in as an existing admin and check the expected site, saved provider credentials and permissions. If the site asks you to initialize it again, stop and check the project, database and volumes.
- Use an existing team key to [list models without inference](quickstart-api.md#check-access). Check the exact names and aliases. Compare [historical bills](deployment.md#operator-bill), wallet balances and holds to the baseline. No paid test is needed.
- Restore traffic and callbacks only after all checks pass. Reconcile any queued events by their original references.

### What changes for existing operators

- **Diagnostics stay opt-in.** In **Teams & organization** (or **Departments & teams**) open **Built-in teams → Diagnostic model access**. Even a [short trial](deployment.md#quick-upstream) requires a published name, an explicit diagnostic grant and a matching audience. Opening access to all customer teams does not grant diagnostics. The site pays for a short trial. Full checkups and manual tests use the diagnostic team's original billing terms. V2 creates no default diagnostic prices. Only admins with `catalog` can run diagnostics.
- **New defaults apply to new records.** New ordinary teams and ordinary keys allow protocol conversion by default. The publication, team and key must all permit it. New endpoints release concurrency by default when file Batch times out for review. The upstream job may still run.
- **Commercial chat** under `full` billing and `strict` reservations checks funds at each admission. Existing approvals stand. With `leased` reservations, issued blocks can still be used within their limits and lifetime.
- **Navigation** keeps existing site choices. A legacy **Personal use** preset remains available until you switch away. It cannot be selected again.

## 5. Roll back safely

If you have enabled Azure routes, disable them, drain requests and remove the Azure bindings before reverting. Stop traffic and writes, drain again and stop the applications as in step 3. Preserve the current database, logs, queues and configuration separately before recovery.

| State | Recovery |
| --- | --- |
| No migration attempted and V1 verified unchanged | Restore the original configuration and pinned v0.0.2 images. Restart against the original V1 database. |
| Migration attempted, no new business activity | Restore the verified pre-upgrade backup into a **separate empty database**. Point the original v0.0.2 deployment at that V1 restore with the original keys and matching log volumes. Preserve the failed database for investigation. |
| New transactions, upstream work or callbacks since backup | Keep writes blocked. Reconcile payments, debits, adjustments, holds, pending reports and upstream receipts against the backup. Resolve and verify every difference before switching. Never overwrite live data with the old snapshot. |

Check `"${dc[@]}" config --images` and the restored database target before starting v0.0.2. Start Control, Protocol and Gateway in order (or the single `app`). Verify V1, readiness, permissions and the reconciled ledger before reopening.

[Documentation](README.md) · [Deploy & first setup](deployment.md) · [Environment variables](configuration.md) · [Security](../SECURITY.md)
