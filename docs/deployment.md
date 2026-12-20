# Deploy & First Setup

English · [简体中文](deployment.zh-CN.md) · [Documentation](README.md)

Launch an all-in-one Zooway container (embedded Gateway, Protocol, Control, both web UIs, and Nginx) alongside a dedicated PostgreSQL 15 container via Docker Compose. By default everything binds to `127.0.0.1:8080` with no host Java, Node, or PostgreSQL installation required.

> [!TIP]
> **Already running Zooway?** Follow the [Upgrade & rollback guide](upgrade.md) instead so you keep your existing database, credentials, and log volumes.

<a id="quick-install"></a>
## 1. Quick install

Requirements: **Docker Engine 25.0+** and **Docker Compose v2.20.2+** on `linux/amd64` (the installer checks both versions; ARM64 support is on the roadmap).

Pick the topology that fits your host on Linux or macOS:

```bash
# Option 1 (recommended · B co-located, single 2C4G host): app (1536m fixed heap) + local PG 15 in ~/.zooway
curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | bash

# Option 2 (A external PostgreSQL / RDS, dedicated 2C4G app host): app (2560m fixed heap) in ~/.zooway-external-pg
# Prompts secretly in Bash so the password stays out of shell history; port defaults to 5432, DB to zooway.
(
  printf 'PostgreSQL password: ' >&2
  IFS= read -r -s CONTROL_ACCOUNTS_DB_PASSWORD || exit 1
  printf '\n'
  export CONTROL_ACCOUNTS_DB_PASSWORD
  curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | \
    bash -s -- --external-pg --db-host your-rds-host --db-port 5432 --db-user zooway
)

# Option 3 (C three-service reference): separate Gateway + Protocol + Control (2560m each) + PG 15 in ~/.zooway-cluster
curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | bash -s -- --cluster
```

Once healthy, Zooway exposes three endpoints on the host:

| Surface | Default URL | Purpose |
| --- | --- | --- |
| Admin console | `http://127.0.0.1:8080/control/` | Initial bootstrap, provider keys, pricing, routing, and reconciliation |
| Tenant portal | `http://127.0.0.1:8080/portal/` | Model catalog, Playground, team API keys, and self-serve billing |
| Unified API | `http://127.0.0.1:8080/gateway/v1` | OpenAI, Anthropic, and Gemini gateway base URL |

Local PostgreSQL 15 persists in a dedicated Docker volume across rebuilds. Set `ZOOWAY_PG_DATA=/data/zooway-pg` to mount a host directory, or `ZOOWAY_DIR=/srv/zooway` to customize the stack folder. Each topology uses its own directory and Compose project name to isolate database credentials and spool logs:

| Deployment mode | Default directory & `.env` path |
| --- | --- |
| Default standalone (`--standalone`) | `~/.zooway/.env` |
| External PostgreSQL / RDS (`--external-pg`) | `~/.zooway-external-pg/.env` |
| Three-service reference (`--cluster`) | `~/.zooway-cluster/.env` |

### Secrets & version pinning

On first run, `init-env.sh` writes four generated secrets into your deployment's `.env`: the PostgreSQL password, the one-time setup token, the master key for managed provider credentials (`ZOOWAY_CREDENTIAL_KEY`), and the internal cluster service token.

- If any of these are exported in your shell on first install, `install.sh` persists them into `.env` and rejects conflicting shell overrides on subsequent runs.
- The installer loads that directory's `.env`, `compose.yaml`, and optional `compose.override.yaml` (or `.yml`). The last assignment wins. Use literal values for secrets, external DB settings, and data paths (wrap literal `$` in single quotes).
- For production, pin `ZOOWAY_IMAGE_TAG` in `.env` to a [published release](https://github.com/zooway-dev/zooway/releases) (default is `latest`; an explicit full image name takes precedence). `ZOOWAY_REF` only selects which Compose files and init script the installer downloads.

> [!IMPORTANT]
> **Back up `.env` separately and never regenerate it for an existing site.** A new password cannot open the existing PostgreSQL database, and a new `ZOOWAY_CREDENTIAL_KEY` cannot decrypt stored provider keys. After changing ports or startup flags, apply them in the original directory with `docker compose up -d --wait` (recreating containers briefly interrupts traffic).

### Manual install, Windows & local builds

If you prefer to inspect files before running (for external PostgreSQL/RDS, edit `.env` with your real JDBC URL and password before `up`; for the 3-service stack, download `deploy/cluster/compose.yaml`):

```bash
# Manual standalone (co-located PG)
mkdir -p ~/.zooway && cd ~/.zooway
curl -fsSLO https://raw.githubusercontent.com/zooway-dev/zooway/main/deploy/standalone/compose.yaml
curl -fsSLO https://raw.githubusercontent.com/zooway-dev/zooway/main/deploy/standalone/init-env.sh
bash init-env.sh
docker compose up -d --wait

# Manual external PostgreSQL / RDS
mkdir -p ~/.zooway-external-pg && cd ~/.zooway-external-pg
curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/deploy/standalone/compose.external-pg.yaml -o compose.yaml
curl -fsSLO https://raw.githubusercontent.com/zooway-dev/zooway/main/deploy/standalone/init-env.sh
bash init-env.sh
# Edit .env with your external JDBC URL, username, and actual database password before starting.
docker compose up -d --wait
```

On Windows PowerShell, download `compose.yaml` and `init-env.ps1`, run `.\init-env.ps1`, then run `docker compose up -d --wait` (also recommended if a WSL mount cannot enforce `0600` file permissions).

To build from a local Git checkout instead of pulling prebuilt GHCR images, run `build` before `up` (add `--build-arg ENABLE_AOT=false` for faster local dev iterations):

```bash
# Standalone local build from repository root
bash deploy/standalone/init-env.sh
docker compose --env-file deploy/standalone/.env -f deploy/standalone/compose.yaml -f deploy/standalone/compose.build.yaml build
docker compose --env-file deploy/standalone/.env -f deploy/standalone/compose.yaml -f deploy/standalone/compose.build.yaml up -d --wait

# 3-process cluster local build from repository root (shares deploy/standalone/.env)
bash deploy/standalone/init-env.sh
docker compose --env-file deploy/standalone/.env -f deploy/cluster/compose.yaml -f deploy/cluster/compose.build.yaml build
docker compose --env-file deploy/standalone/.env -f deploy/cluster/compose.yaml -f deploy/cluster/compose.build.yaml up -d --wait
```

<a id="first-time-setup"></a>
## 2. First-time setup & provider keys

Follow these five steps to create your initial admin, encrypt your first upstream provider key, set up a team, and issue a working API key.

### Step 1: Read the active setup token

Run the commands printed at the end of installation in a private terminal (default standalone example below; for external PG or cluster, use the directory and project printed by the installer, and read from `control` in cluster mode):

```bash
cd ~/.zooway
docker compose --env-file .env -p zooway-studio -f compose.yaml exec -T app printenv CONTROL_ACCOUNTS_ADMIN_TOKEN
```

Copy the token without sharing or logging it.

### Step 2: Bootstrap the admin & linked portal accounts

Open `http://127.0.0.1:8080/control/` and select **Initial setup**. Screenshots below show v0.0.2 (select **EN** at the top right of the sign-in form to switch languages; if you pinned v0.0.1, the interface is Simplified Chinese only — follow the [Chinese setup guide](deployment.zh-CN.md#first-time-setup) for those labels).

![Zooway first-time setup form](../assets/setup-bootstrap-en.png)

Fill in all four fields:

1. **Bootstrap token**: paste the `CONTROL_ACCOUNTS_ADMIN_TOKEN` value from Step 1.
2. **Initial admin username**: defaults to `admin` or any username you prefer.
3. **Admin password**: at least 12 characters and at most 72 UTF-8 bytes.
4. **Portal password**: at least 12 characters, and **must differ** from the console password.

Click **Complete setup**, then sign in as your new admin. Follow the first-login prompt to rotate the temporary console password; the linked portal account keeps its own password.

### Step 3: Add an upstream provider API key

In the console sidebar, open **Models & Channels → Providers**:

- For a built-in provider (`deepseek-official`, `bailian-beijing`, `volcengine-ark-beijing`, `openrouter`, etc.), click **Edit** on that row.
- For OpenAI, Anthropic, Gemini, or any self-hosted / compatible endpoint, click **Add provider** and set **Default base URL**.

Locate **Default provider credentials** inside **Edit Provider**:

![Edit provider and save encrypted API key](../assets/setup-provider-key-en.png)

1. Set **Credential action** to **Set managed API key** (or **Rotate managed API key** when replacing an existing key).
2. Paste your upstream provider's plain API key into **New managed API key** (write-only; encrypted at rest with `ZOOWAY_CREDENTIAL_KEY` and cleared immediately on save).
3. Click **Save changes**.

Before granting access to teams, verify three items:
- **Endpoints**: confirm the endpoint is enabled and validated.
- **Publications**: bind the endpoint to a public model name (leave **Routes by protocol** empty for the default order; once set, only listed protocols remain available).
- **Rates & pricing**: review supplier purchase cost and customer selling price.

> [!NOTE]
> Upgrading an existing site preserves your model categories. If `qwen-audio-3.1-realtime-flash` or `qwen-audio-3.1-realtime-plus` still appears under Audio, switch its category to **realtime · Live audio** in **Models & Channels → Models** so tenants can filter it under Realtime audio.

### Step 4: Create a team, grant models & fund it

Console permissions alone do not grant inference access — API calls are always billed and isolated per team. Open **Tenants & teams**, click **New team** to create a regular team, and open its management modal:

![Team members and explicit model grants](../assets/setup-team-grant-en.png)

1. **Fund the team**: top up a prepaid balance in **Wallet & settlement**, or switch to postpaid with a credit limit.
2. **Add members**: in **Members & permissions**, look up a portal user by login, name, or ID (click **+** to create and select a new account inline), check **Make team admin** only if needed, and click **Add member**.
3. **Grant models**: in **Explicit model grants**, search or filter by vendor, or use **Paste names → Add to selection** for exact public names (resolve unmatched entries first; without catalog browse permission, confirm names with the operator who published them). Click **Save grants** and verify **Effective models** (customer groups and contract tags can narrow access further).

### Step 5: Issue an API key in the tenant portal

Sign in at `http://127.0.0.1:8080/portal/` with the **linked portal password** from Step 2. Click **Dashboard**, verify your team in the header, open **API Keys**, and click **Create API key**:

![Create a scoped API key in the tenant portal](../assets/setup-portal-key-en.png)

Enter a **Key name**, optionally set expiration, budget caps, RPM/TPM limits, IP allowlists, or a model allowlist, and click **Issue API key**. Copy the `sk-...` secret immediately — it is shown only once — then plug it into your SDK or test in **Playground**. See [First API call & bill](quickstart-api.md) for SDK and multi-protocol curl examples.

<a id="operator-guide"></a>
### Launch checklist by business model

After signing in, choose a workspace preset on the dashboard or under **Settings & audit → Navigation**. Presets reorder the sidebar, dashboard priorities, and onboarding guide for all admins without changing permissions, routing, or prices. Choose **Set up later** to keep the current layout, **Full mode** for all authorized pages in default groups, or open **All features** to search, pin items, or reset your personal browser sidebar.

> [!TIP]
> Always verify access and billing with a **regular tenant team**. Calls from the admin Playground belong to the operator's diagnostic team and cannot confirm tenant access or customer billing. If an entry is hidden, ask a colleague with account, catalog, pricing, audit, or finance permissions.

<a id="operator-internal"></a>
#### Internal platform

Connect a provider, publish a model, and grant it to one department team. Select that team on the dashboard, have a member send an approved call with a team key, and [verify usage](#operator-bill). If a model is missing, compare effective team grants against the key's allowlist. Public sign-up and payments can remain off.

<a id="operator-b2b"></a>
#### Business customers (B2B)

Preview supplier cost and customer contract rate for the model, check prepaid balance or credit terms, deliver the customer's key securely, and confirm receipt. Open [the customer's bill](#operator-bill) and compare the single customer charge against the cost of each upstream attempt. Resolve pending usage or missing prices before reconciling.

<a id="operator-b2c"></a>
#### Retail service (B2C)

Walk through sign-up and verify the models and prices visible to a new user. Match the original paid order to its wallet credit and [the request ID](#operator-bill) to its debit; check the original order if credit is missing. The dashboard inspects a bounded set of recent records — a pending check does not prove payment failure, and the guide never submits an order or calls a model.

<a id="operator-bill"></a>
### Verify one tenant charge

1. Ask the user to [check access for free and send one approved request](quickstart-api.md#first-request), and collect only the [redacted issue report](quickstart-api.md#support) (keep the request ID even if the client disconnects).
2. In **Billing & tasks → All bills**, search by request ID and confirm team, model, timestamp, and currency. Match the delivered attempt's usage against the tenant receipt — every upstream attempt logs its own purchase cost while the customer is billed once per original request.
3. For prepaid accounts, reconcile the debit and released hold against wallet entries; for postpaid accounts, check amount due separately from payments received. Investigate missing or disputed records before retrying or adjusting.
4. With audit access, open **Request diagnostics** to inspect the failure stage. For rejections, review balance/credit, key budget, rate limits, and concurrency (429s can also originate upstream). Route selection alone does not prove the upstream received the call — keep incomplete traces open until verified upstream.

<a id="branding-and-config"></a>
## 3. Branding, retention & common settings

### White-labeling & prompt retention

White-labeling **never requires a reinstall**: update site name, logo, and favicon live anytime under **Settings & audit → Site branding**, or set initial defaults via `.env`.

By default, Zooway archives prompts and assembled answers for **30 days** (`CONTROL_INFERENCE_CAPTURE=answer`, `CONTROL_INFERENCE_RETENTION=30d`). To set an initial brand name or disable new body and media capture via environment variables, append to `~/.zooway/.env` and run `docker compose up -d --wait`:

```dotenv
ZOOWAY_SITE_NAME='Team AI'
CONTROL_INFERENCE_CAPTURE=none
```

- Once branding is saved from **Site branding** in the console, the saved site name takes precedence across restarts.
- Turning off capture does not delete earlier archives (they expire on schedule). Request summaries, billing ledger rows, and audit logs follow independent retention windows.

### Tenant guide & support channels

- **Tenant guide** (**Settings & audit → Site branding → Tenant guide**): keep the bilingual Zooway guide, link to your own public documentation, or hide the external link (never put credentials in URLs). The portal always keeps offline steps for a first call, billing check, and redacted report; admins always keep their deployment guide.
- **Support channels** (**Site branding → Support channels**): configure up to eight contacts in display order with a name and optional note, image, or link. **Visible to guests** is enabled by default — turn it off for members-only channels. The portal displays **Support** in the header only when the visitor has at least one visible channel; details load on hover or tap with arrows/swipe navigation.
  - **Direct upload (recommended)**: PNG, JPEG, or WebP up to 10 MiB. Keep the full card or select **Crop** to frame a QR code (leave a clean white margin); restore the full image anytime before saving. The browser uploads compressed images only (≤ 128 KiB each, ≤ 512 KiB total). Re-select the original file if you need to recover a cropped area after saving.
  - **Image URL or site path**: external image URLs or `/` site paths up to 512 KiB each. External hosts must allow anonymous cross-origin reads from both admin console and portal; upload internal QR codes directly rather than hosting them publicly.
  - **Click link**: leave blank for display only. Web links open in a new tab; mail and supported IM scheme links invoke the local app.

### Common standalone settings

See the [Environment variables reference](configuration.md) for all 255 verified settings. The most frequently adjusted standalone options:

| Setting | When to change it |
| --- | --- |
| `ZOOWAY_HTTP_PORT`, `ZOOWAY_BIND` | Change host port or bind address. Keep `127.0.0.1` behind an HTTPS reverse proxy and restrict `/control/` and `/admin/` access (on Docker 25–27, also block same-LAN bypass via host firewall). |
| `GATEWAY_ACCOUNTS_TRUSTED_PROXIES` | Comma-separated trusted proxy CIDRs for real client IP extraction. Because built-in Nginx connects over loopback, include `127.0.0.1/32` plus your outer proxy CIDR (e.g. `127.0.0.1/32,10.0.0.0/8`). |
| `ZOOWAY_PG_DATA` | Optional host path for PostgreSQL 15 data (e.g. `/data/zooway-pg`); defaults to named volume `pg-data`. |
| `TZ` | Consistent business time zone for the app and PostgreSQL (e.g. `Asia/Shanghai` or `UTC`). |
| `ZOOWAY_CREDENTIAL_KEY` | Master key for managed provider credentials; keep unchanged across upgrades and restores. |
| `CONTROL_INFERENCE_CAPTURE`, `CONTROL_INFERENCE_RETENTION` | Body archive mode and retention window; set `none` to stop new body and media archives. |
| `ZOOWAY_DEFAULT_HEAP`, `ZOOWAY_JVM_OPTS` | Override fixed heap or append JVM flags. Official images ship G1GC, `CompactObjectHeaders`, `G1HeapRegionSize=4m`, AOT, and fixed heaps; in cluster mode override per role via `ZOOWAY_{GATEWAY,PROTOCOL,CONTROL}_JVM_OPTS` (pass `-XX:AOTMode=off` to disable AOT explicitly). |
| `SPRING_REACTOR_CONTEXT_PROPAGATION` | Defaults to `auto`; set `limited` when prioritizing peak pure-forwarding throughput. |
| `CONTROL_SIGNUP_SMTP_HOST`, `CONTROL_SIGNUP_SMTP_FROM` | Enable self-serve email signup and password reset; add port, credentials, and TLS settings as needed. |

> [!WARNING]
> Use `docker compose down` to stop containers while preserving persistent volumes. Never run `docker compose down -v` unless you intentionally want to wipe all data.

<a id="scale-out"></a>
## 4. Topologies & default heap profiles

All four official `linux/amd64` images run `azul-zulu:25-jre-headless` (glibc) with pre-trained JDK 25 Leyden AOT caches (`-XX:AOTMode=auto`) and `-XX:G1HeapRegionSize=4m` (preventing 1 MiB billing batches from triggering G1 Humongous allocations while matching AOT region geometry). When you select another GC, legacy CDS flags, or custom AOT options, the entrypoint yields to your flags automatically.

| Topology | Target hardware | Images | Default heap (`-Xms = -Xmx`) | Notes |
| --- | --- | --- | --- | --- |
| **B · Co-located (default)** | Single 2C4G host | `ghcr.io/zooway-dev/zooway` + local PG 15 | **`1536m`** | Default `install.sh`; leaves ~1.15 GiB for local PG and OS page cache (on 2C2G hosts, set `ZOOWAY_JVM_OPTS="-Xms1024m -Xmx1024m"`) |
| **A · External PostgreSQL / RDS** | Dedicated 2C4G app host + separate PG / RDS | `ghcr.io/zooway-dev/zooway` (same image) | **`2560m`** | Activated by `install.sh --external-pg` or `compose.external-pg.yaml` with no local PG container |
| **C · Multi-host / K8s microservices** | Dedicated 2C4G per service + separate PG / RDS | `zooway-gateway`, `zooway-protocol`, `zooway-control` | **`2560m` each** | Scale roles independently; optionally add shared NFS slots or Kafka for stateless multi-replica recovery (running `cluster/compose.yaml` on one host needs 12+ GiB RAM or smaller heaps) |

<a id="kubernetes-settings"></a>
## 5. Optional Kubernetes settings

The [standalone manifest](../deploy/standalone/kubernetes.yaml) reads two optional non-sensitive keys from the `zooway-settings` ConfigMap in its namespace (skip this step to keep defaults). Prepare the `zooway-credentials` Secret first and replace the local image reference with a pullable release image.

> [!TIP]
> Keep database passwords, the master key, and service tokens in Secrets. Store upstream keys as console-managed encrypted credentials or in the `zooway-providers` Secret. Continue managing models, routing, and pricing in the admin console to preserve the audit trail.

| Variable | Embedded | Separate services | Effect of the [example ConfigMap](../deploy/standalone/configmap.example.yaml) |
| --- | --- | --- | --- |
| `ZOOWAY_SITE_NAME` | `app` | `Control` | Sets initial brand name to `Acme AI` (console-saved site name still takes precedence) |
| `CONTROL_INFERENCE_CAPTURE` | `app` | Same value on `Gateway`, `Protocol`, `Control` | Sets `none` to stop new body/media capture while keeping existing data and billing |

### Apply and roll out

Back up the previous ConfigMap file first. Running Pods require [replacement to pick up ConfigMap environment changes](https://kubernetes.io/docs/concepts/configuration/configmap/) (a single replica is briefly unavailable during restart):

```sh
kubectl -n zooway apply -f deploy/standalone/configmap.example.yaml
kubectl -n zooway rollout restart statefulset/zooway
kubectl -n zooway rollout status statefulset/zooway
```

### Separate services

When deploying Gateway, Protocol, and Control as separate workloads, copy the optional `configMapKeyRef` entries according to the table above and schedule a maintenance window for single-replica services (Gateway `/readyz` may return HTTP 503 while a dependency restarts):

1. Pause incoming traffic and drain in-flight requests before changing capture policy.
2. Apply the ConfigMap, then roll out **Control → Protocol → Gateway** in order, waiting for each to become ready while keeping PostgreSQL running.
3. Reopen traffic once all replicas share the same capture policy and `/readyz` returns HTTP 200.

### Rollback, verification & precedence

- **Roll back**: reapply the previous ConfigMap file (or run `kubectl -n zooway delete configmap zooway-settings` if none existed before and no other workload uses it), then repeat Pod replacement and readiness checks. Rolling back the workload alone does not revert the ConfigMap.
- **Verify**: under `none`, the inference detail API returns `INFERENCE_CAPTURE_DISABLED` without deleting earlier records; restoring `answer` makes retained bodies readable again. Billing continues throughout; bodies from the disabled window are not backfilled. Compare IDs and debits in [billing](#operator-bill).
- **Precedence**: for [duplicate keys](https://kubernetes.io/docs/reference/kubernetes-api/core/pod-v1/), explicit `env` entries win, followed by the last matching `envFrom`, earlier sources, and image defaults. Keep these two keys out of Secrets to avoid conflicts.

[Documentation](README.md) · [Environment variables](configuration.md) · [First API call & bill](quickstart-api.md) · [Security](../SECURITY.md)
