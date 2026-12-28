# Upgrade to v0.0.4 and roll back

English · [简体中文](upgrade.zh-CN.md) · [Deploy & first setup](deployment.md) · [Documentation](README.md)

**Upgrade from v0.0.3 to v0.0.4 by replacing the application images directly.** The database stays at V2 with no new migrations. Check the [release tag](https://github.com/zooway-dev/zooway/releases) against every image you pull. This guide covers three prebuilt Docker Compose deployments. You can roll out one replica at a time if the others can handle the traffic. Expect a brief interruption with a single replica.

| Starting point | What Control does at startup |
| --- | --- |
| v0.0.3 with a valid V1 and V2 | Validates migration history and keeps the existing database, catalog, grants and settlement terms. Stage images in steps 1–2, drain in step 3 and [replace the images](#replace-images). |
| [New site on an empty database](deployment.md#quick-install) | Runs V1 and V2, then initializes the factory catalog and diagnostic team in the same transaction. |
| v0.0.2 with a valid V1 | Upgrades directly to v0.0.4, applying only V2 and preserving existing settings. Schedule a maintenance window. [Verify a full backup](#v1-backup) in step 3 before starting one instance to migrate. |

**If you automate outbound settings**, check your `PUT /admin/v1/api/outbound/*` requests before upgrading. In v0.0.4, omitted top-level groups retain their values. If a script sends `{}` to clear fixed outbound headers, those headers will still be sent. Use `{"upstreamHeaders":{}}` to clear them at that provider or endpoint while preserving other groups. See [outbound settings](configuration.md#outbound-policy).

> [!CAUTION]
> Keep the original `.env`, all versions of `ZOOWAY_CREDENTIAL_KEY` in order, the database and log volumes. Rehearse an isolated restore first. **When migrating from v0.0.2**, drain every old Gateway to avoid bypassing per-request funds checks. Never mix Control versions on a writable database during migration or point v0.0.2 at V2. Never reinitialize the site or run `docker compose down -v`.

## 1. Identify the live project and check migration history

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

Expect both rows on v0.0.3 and only the first row on v0.0.2.

| version | script | checksum | success |
| --- | --- | --- | --- |
| 1 | `V1__init.sql` | `-177378753` | `true` |
| 2 | `V2__site_and_catalog.sql` | `-1184681374` | `true` |

**Stop** if the result differs for your version. Check the database, schema and original release files. Never run `repair`, edit history or execute migration SQL by hand.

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

Reuse the original Compose files. In `.env` keep one `ZOOWAY_IMAGE_TAG=v0.0.4` entry. Update any full `ZOOWAY_IMAGE` or per-service `ZOOWAY_*_IMAGE` references together, since these override the tag. `ZOOWAY_REF` selects installer files only. Verify the resolved images before pulling.

```bash
"${dc[@]}" config --images
"${dc[@]}" pull "${apps[@]}"
```

If the pull fails, restore the original image settings and leave the running applications in place.

## 3. Drain the old instances

On **v0.0.3**, back up the database, record the backup time and verify the restore in advance. Record a sample historical bill, grants and wallet balances for comparison. If you have spare replicas with enough capacity, replace Control, then Protocol, then Gateway, or just `app` for embedded deployments. Take one replica out of rotation at a time. Drain requests and pending billing reports, replace its image, then return it to service once ready. Defer rewrite changes and manual directory syncs until all instances are updated. Then [verify the upgrade](#verify-upgrade). For a single replica, follow the short shutdown sequence below.

On **v0.0.2**, stop writes and back up as described below even if you have spare replicas.

1. Block new requests and admin writes. Pause payment callbacks with a way to replay them. Drain requests, streams, jobs, billing retries and any message queues. Check that Control has acknowledged the billing logs. Record unresolved request IDs, provider jobs and callback references.
2. Record the site name, admin access, customized models and grants, diagnostic permissions and billing mode, conversion and Batch settings, orders, wallet entries, balances and holds by currency, outstanding requests and sequence values. Save a historical request ID with usage and full-precision charges. Keep credentials out of these records.
3. Stop only the applications. The loop stops Gateway, Protocol and Control in that order for the cluster. Keep PostgreSQL running and preserve the log volumes and upload positions at this point.

```bash
for ((i=${#apps[@]}-1; i>=0; i--)); do
  "${dc[@]}" stop "${apps[i]}"
done
```

On **v0.0.3**, [continue to step 4](#replace-images) once you have a verified backup.

<a id="v1-backup"></a>
### Full backup and restore check for v0.0.2

For bundled PostgreSQL, take a full database dump using the original role and database. These commands use the defaults.

```bash
"${dc[@]}" exec -T postgres pg_dump -U zooway -d zooway -Fc > "$backup/zooway.dump"
"${dc[@]}" exec -T postgres pg_restore --list < "$backup/zooway.dump" > "$backup/contents.txt"
```

For external PostgreSQL, take a restorable snapshot or use a matching `pg_dump -Fc`. Record the backup time and snapshot ID.

**Verify the restore before starting the new version.** `pg_restore --list` only reads the archive directory. Restore into a separate empty database with `pg_restore --exit-on-error` or restore the snapshot to an isolated instance. Compare V1 history, grants, orders, balances, holds, bills and sequences with the baseline. Keep the restore disconnected from production queues, callbacks and providers. If verification fails, stop here.

<a id="replace-images"></a>
## 4. Replace application images and verify

Keep traffic blocked. Check that PostgreSQL is healthy and all old applications have stopped. Start just one `control` in the cluster or one `app` with embedded Control.

```bash
"${dc[@]}" up -d --no-deps --wait "${apps[0]}"
"${dc[@]}" logs --tail 100 "${apps[0]}"
```

Repeat the query in step 1. Both upgrade paths should now show just V1 and V2 as listed above. Check grants, billing records and settings against the step 3 baseline.

- **From v0.0.3**, both rows must be unchanged. Skip the restart commands below and continue with the remaining services and checks.
- **From v0.0.2**, V1 must be unchanged, with just one new successful V2 row. Restart the same instance as shown below. Check diagnostic grants and settlement terms again to rule out reseeding.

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

<a id="verify-upgrade"></a>
### Verify the upgraded instances

- Require HTTP 200 from `/readyz` and verify the two successful rows in step 1. Sign in as an existing admin and check the expected site, saved provider credentials and permissions. If the site asks you to initialize it again, stop and check the project, database and volumes.
- Use an existing team key to [list models without inference](quickstart-api.md#check-access). Check the exact names and aliases. Compare [historical bills](deployment.md#operator-bill), wallet balances and holds to the baseline. No paid test is needed.
- Confirm every instance runs v0.0.4 and has refreshed its catalog, then resume any paused traffic and callbacks. Reconcile queued events by their original references. Only then enable [chat rewrites](configuration.md#outbound-policy). Older nodes cannot apply them. A catalog revision mismatch between Gateway and Protocol can reject an affected attempt before dispatch.

### Access and billing on existing sites

v0.0.3 sites keep their existing access and billing settings. The diagnostic grant requirement below applies to sites originally upgraded from v0.0.2.

- **Diagnostics on v0.0.2 sites still need explicit grants.** In **Teams & organization** (or **Departments & teams**) open **Built-in teams → Diagnostic model access**. Even a [short trial](deployment.md#quick-upstream) requires a published name, an explicit diagnostic grant and a matching audience. Opening access to all customer teams does not grant diagnostics. The site pays for a short trial. Full checkups and manual tests use the diagnostic team's original billing terms. V2 creates no default diagnostic prices. Only admins with `catalog` can run diagnostics.
- **New defaults apply to new records.** New ordinary teams and ordinary keys allow protocol conversion by default. The publication, team and key must all permit it. New endpoints release concurrency by default when file Batch times out for review. The upstream job may still run.
- **Commercial chat** checks funds at each admission with the defaults `full` and `strict`. Existing approvals stand. With [`leased`](configuration.md#billing-and-media), issued funds can remain usable until Gateway receives a recall or the lease expires. Even with `strict`, [customer concurrency rules](configuration.md#microservices-and-routing) take effect as each Gateway refreshes its own snapshot.
- **Navigation** keeps existing site choices. A legacy **Personal use** preset remains available until you switch away. It cannot be selected again.

## 5. Roll back safely

Pause new traffic and callbacks. Drain requests and pending reports. Preserve the current configuration, database, logs and queue state. Complete compatibility checks on v0.0.4 before stopping the applications in the order shown in step 3.

- **To return to v0.0.3**, disable routes that depend on the new rules. Under **Outbound policies → Provider outbound defaults**, remove all chat rewrite rules from every group and save. Under **Effective endpoint settings**, change every custom or disabled group to **Inherit from provider** and save. Choosing **Off** still stores a new setting. Alternatively, use the [management API](configuration.md#outbound-policy) to submit `{"rewrite":{}}` separately for each affected provider and endpoint. Read the settings back and verify there are no local rewrites and the catalog has synced. If unsure, keep traffic blocked and verify an isolated copy first. Regenerate pending directory sync previews after rollback.
- **To return to v0.0.2**, disable any Azure routes and remove their bindings if you enabled them after the upgrade.

| State | Recovery |
| --- | --- |
| Returning to v0.0.3 with compatible settings and unchanged V2 history | Keep the current V2 database and logs. Restore the original configuration and all v0.0.3 images. Check new transactions and pending callbacks. No database downgrade is needed. |
| Returning to v0.0.2, no migration attempted and V1 verified unchanged | Restore the original configuration and pinned v0.0.2 images. Restart against the original V1 database. |
| Returning to v0.0.2, migration attempted, no new business activity | Restore the verified pre-upgrade backup into a **separate empty database**. Point the original v0.0.2 deployment at that V1 restore with the original keys and matching log volumes. Preserve the failed database for investigation. |
| A restore is needed and there have been new transactions, upstream work or callbacks since backup | Keep writes blocked. Reconcile payments, debits, adjustments, holds, pending reports and upstream receipts against the backup. Resolve and verify every difference before switching. Never overwrite live data with the old snapshot. |

Check `"${dc[@]}" config --images` and the target database before starting. Start Control, Protocol and Gateway in order, checking readiness at each step, or start the single `app`. Verify migration history for the target version, permissions and the reconciled ledger before reopening.

[Documentation](README.md) · [Deploy & first setup](deployment.md) · [Environment variables](configuration.md) · [Security](../SECURITY.md)
