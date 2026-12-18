# Deploy Zooway

English · [简体中文](deployment.zh-CN.md)

| 01 · [Quick install](#quick-install) | 02 · [Setup & provider keys](#first-time-setup) | 03 · [White-label & config](#branding-and-config) | 04 · [Scale-out](#scale-out) |
| --- | --- | --- | --- |
| App + PG 15 in one command | Admin bootstrap, keys & teams | Rebrand anytime, no reinstall | Microservices, NFS or Kafka |

The standalone Docker Compose stack runs the all-in-one Zooway app container alongside a dedicated PostgreSQL 15 container on `127.0.0.1:8080`, with no host Java, Node or PostgreSQL installation required.

<a id="quick-install"></a>
## 1. Quick install with prebuilt images

Requires Docker Engine 25.0+ and Compose v2.20.2+. The installer checks both versions. Official `linux/amd64` images use `azul-zulu:25-jre-headless` with glibc and load pre-trained Leyden AOT caches with `-XX:AOTMode=auto`. The entrypoint skips the bundled cache when you select another GC, legacy CDS options or custom AOT flags. ARM64 support is on the roadmap.

On Linux or macOS, pick the topology matching your host. Local PostgreSQL 15 persists in a dedicated Docker volume across rebuilds, or set `ZOOWAY_PG_DATA=/data/zooway-pg` to mount a host disk path (override the target folder with `ZOOWAY_DIR=/srv/zooway`; each mode uses its own directory and Compose project name to isolate database credentials and pending spool logs):

```bash
# Default co-located stack (Scenario B, single 2C4G host): zooway (1536m fixed heap) + local PostgreSQL 15 in ~/.zooway
curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | bash

# External PostgreSQL / RDS stack (Scenario A, dedicated 2C4G app host): zooway (2560m fixed heap) in ~/.zooway-external-pg
# Enter the password in Bash to keep it out of shell history. Port defaults to 5432 and database to zooway.
(
  printf 'PostgreSQL password: ' >&2
  IFS= read -r -s CONTROL_ACCOUNTS_DB_PASSWORD || exit 1
  printf '\n'
  export CONTROL_ACCOUNTS_DB_PASSWORD
  curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | \
    bash -s -- --external-pg --db-host your-rds-host --db-port 5432 --db-user zooway
)

# Distributed microservice reference (Scenario C): separate Gateway + Protocol + Control (2560m fixed heap each) in ~/.zooway-cluster
curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | bash -s -- --cluster
```

If you prefer to inspect files before starting (for external PostgreSQL/RDS, save `compose.external-pg.yaml` as `compose.yaml` and fill `CONTROL_ACCOUNTS_JDBC_URL`, `CONTROL_ACCOUNTS_DB_USER` and `CONTROL_ACCOUNTS_DB_PASSWORD` in `.env`; for the 3-service reference, save `deploy/cluster/compose.yaml` as `compose.yaml`):

```bash
# Manual standalone (co-located PG)
mkdir -p ~/.zooway && cd ~/.zooway
curl -fsSLO https://raw.githubusercontent.com/zooway-dev/zooway/main/deploy/standalone/compose.yaml
curl -fsSLO https://raw.githubusercontent.com/zooway-dev/zooway/main/deploy/standalone/init-env.sh
bash init-env.sh
docker compose up -d --wait

# Manual external PostgreSQL / RDS (edit ~/.zooway-external-pg/.env with your DB URL and password before up)
mkdir -p ~/.zooway-external-pg && cd ~/.zooway-external-pg
curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/deploy/standalone/compose.external-pg.yaml -o compose.yaml
curl -fsSLO https://raw.githubusercontent.com/zooway-dev/zooway/main/deploy/standalone/init-env.sh
bash init-env.sh
# Edit .env now. Set the external JDBC URL, user and actual database password.
docker compose up -d --wait
```

On Windows PowerShell, download `compose.yaml` and `init-env.ps1`, run `.\init-env.ps1`, then run `docker compose up -d --wait`. Use the PowerShell helper if a WSL mount cannot enforce `0600` file permissions.

To build locally from a Git checkout instead of pulling prebuilt GHCR images, run `build` before `up` (pass `--build-arg ENABLE_AOT=false` to `docker compose build` for faster local dev builds):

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

The init helper writes four generated secrets into your deployment directory's `.env`: the database password, the first-time setup token, the master key for stored provider credentials and the internal service token used by the 3-process cluster (if any of these are exported in your shell during first install, `install.sh` persists them into `.env`, and refuses conflicting overrides on subsequent runs).

The installer uses the selected directory’s `.env` and `compose.yaml`, plus a local `compose.override.yaml` (or `.yml`) if present. The last assignment wins. Use literal values for persistent secrets, external database settings and the data directory. Single quotes protect a literal `$`. Conflicting input stops the installer before it writes changes.

For production, set `ZOOWAY_IMAGE_TAG=v0.0.1` in `.env` to pin all prebuilt Zooway images to one release. The default is `latest`. An explicit full image name takes precedence.

| Deployment mode | Default directory & `.env` path |
| --- | --- |
| Default standalone (`--standalone`) | `~/.zooway/.env` |
| External PostgreSQL / RDS (`--external-pg`) | `~/.zooway-external-pg/.env` |
| 3-process cluster reference (`--cluster`) | `~/.zooway-cluster/.env` |

**You can edit `.env` anytime (apply changes with `docker compose up -d --wait`, preserving all data), but never delete it**: regenerating secrets creates a new database password that cannot connect to the existing PostgreSQL volume and a new `ZOOWAY_CREDENTIAL_KEY` that cannot decrypt stored upstream API keys. Back up `.env` separately from the database.

<a id="first-time-setup"></a>
## 2. First-time setup and provider keys

### Step 1. Read the active setup token

The installer prints the commands to retrieve your token. Run them in a private terminal. For the default standalone installation, use the following commands.

```bash
cd ~/.zooway
docker compose --env-file .env -p zooway-studio -f compose.yaml exec -T app printenv CONTROL_ACCOUNTS_ADMIN_TOKEN
```

Copy the token without sharing or logging it. For an external database or cluster, use the directory, project name and files printed by your installer. Read the token from `app` for either single-container application or `control` for the cluster.

### Step 2: Bootstrap the admin and linked portal accounts

Open `http://127.0.0.1:8080/control/` and switch to the middle **首次初始化** (first-time setup) tab:

![Zooway first-time setup form](../assets/setup-bootstrap.png)

Fill in all four fields:

1. Paste the `CONTROL_ACCOUNTS_ADMIN_TOKEN` value from Step 1 into **启动引导令牌**.
2. **初始运维用户名**: defaults to `admin` or any operator username you prefer.
3. **运维控制台密码**: at least 12 characters and at most 72 UTF-8 bytes.
4. **关联门户账号密码**: at least 12 characters, and **must differ** from the console password.

Click **完成初始化**, then sign in with the new operator account. Follow the first-login prompt to replace the temporary console password; the linked portal account keeps its own password.

### Step 3: Add an upstream provider API key

In the console sidebar, open **模型目录与发布** (catalog) and switch to the **供应商** (providers) tab:

- For a built-in provider (such as `deepseek-official`, `bailian-beijing`, `volcengine-ark-beijing` or `openrouter`), click **编辑** on that row.
- For OpenAI, Anthropic, Gemini or any custom compatible endpoint, add a new provider and set **默认 Base URL**.

Inside the **编辑供应商** modal, locate **供应商默认 API 凭据**:

![Edit provider and save encrypted API key](../assets/setup-provider-key.png)

1. Set **凭据操作** to **设置托管加密 API Key** (or **轮换托管加密 API Key** when replacing an existing key).
2. Paste your upstream provider's plain API key into **新托管 API Key** (write-only; encrypted with `ZOOWAY_CREDENTIAL_KEY` on save and never displayed back in plaintext).
3. Click **保存变更**.

Check **接入点 Endpoints** and **公开模型发布** in the same view to confirm the target model is enabled, and review provider cost and customer rate cards under **价目与定价** (pricing).

### Step 4: Create a team, grant models and fund it

Console permissions alone do not grant inference access — API calls are always billed and isolated per team. Open **租户与团队** (teams) in the sidebar, click **新建团队** to create a regular team, then open its management modal:

![Team members and explicit model grants](../assets/setup-team-grant.png)

1. **Fund the team**: top up a prepaid balance in **钱包与结算方式**, or switch to postpaid with a credit limit.
2. **Add the portal user**: select your portal account under **团队成员与权限**, check **设为团队管理员** and click **添加成员**.
3. **Grant published models**: enter comma-separated public model IDs in **显式模型授权** and click **保存授权**.

### Step 5: Issue an API key in the tenant portal

Sign in at `http://127.0.0.1:8080/portal/` using the **linked portal password** from Step 2. Click **控制台**, confirm your team is selected, open **API Keys** and click **新建 API Key**:

![Create a scoped API key in the tenant portal](../assets/setup-portal-key.png)

Enter a **Key 名称**, optionally configure expiration, budget caps, RPM/TPM limits, IP allowlists or a model allowlist, and click **签发 API Key**. Copy the `sk-...` secret immediately — it is only displayed once — then use it in your SDK or test directly in **Playground**. See [First API call](quickstart-api.md) for curl and multi-protocol examples.

<a id="branding-and-config"></a>
## 3. Branding and configuration

White-labeling never requires a reinstall: change the site name, logo and favicon live anytime under **系统设置与审计 → 站点白标** in the console, or set `ZOOWAY_SITE_NAME` in `~/.zooway/.env` and apply from `~/.zooway` with `docker compose up -d --wait`.

**By default, Zooway records requests and assembled answers for 30 days** (`CONTROL_INFERENCE_CAPTURE=answer`, `CONTROL_INFERENCE_RETENTION=30d`). To customize the brand name or disable new body and media archiving via environment variables, append these lines to `~/.zooway/.env` and recreate the app container:

```dotenv
ZOOWAY_SITE_NAME='Team AI'
CONTROL_INFERENCE_CAPTURE=none
```

Disabling capture does not erase earlier records — they expire under the retention policy. Request summaries, billing, audit records and traces keep independent lifecycles. Once branding is saved from **系统设置与审计 → 站点白标** in the console, the saved site name takes precedence on restarts.

| Standalone setting | When to change it |
| --- | --- |
| `ZOOWAY_HTTP_PORT`, `ZOOWAY_BIND` | Change the host port or bind address. Keep `127.0.0.1` behind an HTTPS reverse proxy and restrict `/control/` and `/admin/` access (on Docker 25–27, also restrict same-LAN access via host firewall). |
| `GATEWAY_ACCOUNTS_TRUSTED_PROXIES` | Comma-separated trusted proxy CIDRs for real client IP extraction. Because the built-in Nginx connects to Gateway via loopback, include `127.0.0.1/32` plus your outer reverse-proxy CIDR (e.g. `127.0.0.1/32,10.0.0.0/8`). |
| `ZOOWAY_PG_DATA` | Optional host directory for PostgreSQL 15 data, e.g. `/data/zooway-pg`. Defaults to the persistent Docker named volume `pg-data`. |
| `TZ` | Set a consistent business time zone for the app and database. |
| `ZOOWAY_CREDENTIAL_KEY` | Keep the generated value across upgrades and restores. |
| `CONTROL_INFERENCE_CAPTURE`, `CONTROL_INFERENCE_RETENTION` | Set capture policy and retention, for example `none` to disable new body archives. |
| `ZOOWAY_DEFAULT_HEAP`, `ZOOWAY_JVM_OPTS` | Override the baked-in fixed heap or append JVM flags. Official images ship with `-XX:+UseG1GC -XX:+UseCompactObjectHeaders -XX:G1HeapRegionSize=4m` and fixed equal heaps (`1536m` co-located, `2560m` with external PG or per microservice). Override heap cleanly via `ZOOWAY_DEFAULT_HEAP` or paired `-Xms`/`-Xmx` in `ZOOWAY_JVM_OPTS` (pass `-XX:AOTMode=off` to disable AOT explicitly). In microservice mode, override per role with `ZOOWAY_GATEWAY_JVM_OPTS`, `ZOOWAY_PROTOCOL_JVM_OPTS` or `ZOOWAY_CONTROL_JVM_OPTS`. |
| `SPRING_REACTOR_CONTEXT_PROPAGATION` | Defaults to `auto`; set `limited` when prioritizing peak forwarding throughput. |
| `CONTROL_SIGNUP_SMTP_HOST`, `CONTROL_SIGNUP_SMTP_FROM` | Configure email verification and recovery. Add SMTP credentials and TLS settings as required. |

Use `docker compose down` to stop the stack while keeping persistent volumes. Avoid `down -v` unless you intend to erase all stored data.

<a id="scale-out"></a>
## 4. Topologies & default heap profiles

All four official images ship with natively pre-trained JDK 25 Leyden AOT caches and `-XX:G1HeapRegionSize=4m` (preventing 1 MiB billing batches from triggering G1 Humongous GC while locking AOT region compatibility), with fixed equal initial and maximum heaps out of the box:

| Topology | Target hardware | Images | Default heap (`-Xms = -Xmx`) | Notes |
| --- | --- | --- | --- | --- |
| **B · Co-located (default)** | Single 2C4G host | `ghcr.io/zooway-dev/zooway` + local PG 15 | **`1536m`** | Default `install.sh`; leaves ~1.15 GiB for local PG and OS page cache (on 2C2G hosts, set `ZOOWAY_JVM_OPTS="-Xms1024m -Xmx1024m"`) |
| **A · External PostgreSQL / RDS** | Dedicated 2C4G app host + separate PG / RDS | `ghcr.io/zooway-dev/zooway` (same image) | **`2560m`** | Enabled via `install.sh --external-pg` or `deploy/standalone/compose.external-pg.yaml` with no local PG container |
| **C · Multi-host / K8s microservices** | Dedicated 2C4G per service + separate PG / RDS | `zooway-gateway`, `zooway-protocol`, `zooway-control` | **`2560m` each** | Production-tuned out of the box for multi-host or Kubernetes deployments; optionally add shared NFS slots or Kafka for multi-replica recovery (running `deploy/cluster/compose.yaml` on a single host needs 12+ GiB RAM or lower `ZOOWAY_JVM_OPTS`) |

[Guides](README.md) · [Environment Variables](configuration.md) · [First API call](quickstart-api.md) · [Security](../SECURITY.md)
