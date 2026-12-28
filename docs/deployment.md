# Deploy & First Setup

English · [简体中文](deployment.zh-CN.md) · [Documentation](README.md)

The default Docker Compose stack runs one Zooway container (Gateway, Protocol, Control, both web interfaces and Nginx) alongside PostgreSQL 15. Only the web and API entry point is exposed on `127.0.0.1:8080`. You need no host installation of Java, Node or PostgreSQL.

> [!IMPORTANT]
> **Upgrading from v0.0.3 to v0.0.4** only requires replacing the application images. The schema stays at V2 with no new migrations. **Sites on v0.0.2** still need to stop writes, back up and migrate to V2. See [Upgrade and rollback](upgrade.md) first. For a **new v0.0.4 site**, give Control an empty database. It runs V1, V2 and factory setup in one transaction. No manual SQL is needed.

<a id="quick-install"></a>
## 1. Quick install

Use **Docker Engine 25.0+** and **Docker Compose v2.20.2+** with `linux/amd64` images. The installer checks both versions.

For a fresh trial on Linux or macOS, choose **one** command below. These examples fetch files from `main` and pull `latest`. The two can change independently. For production or to match this guide, [pin the files and images to the same tag](#production-install).

```bash
# Option 1 (recommended · B co-located, single 2C4G host) · app (1536m fixed heap) + local PG 15 in ~/.zooway
curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | bash

# Option 2 (A external PostgreSQL / RDS, dedicated 2C4G app host) · app (2560m fixed heap) in ~/.zooway-external-pg
# Bash hides password input to keep it out of shell history. The default port is 5432 and database is zooway.
(
  printf 'PostgreSQL password: ' >&2
  IFS= read -r -s CONTROL_ACCOUNTS_DB_PASSWORD || exit 1
  printf '\n'
  export CONTROL_ACCOUNTS_DB_PASSWORD
  curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | \
    bash -s -- --external-pg --db-host your-rds-host --db-port 5432 --db-user zooway
)

# Option 3 (C three-service reference) · separate Gateway + Protocol + Control (2560m each) + PG 15 in ~/.zooway-cluster
curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | bash -s -- --cluster
```

Check that `curl -fsSi http://127.0.0.1:8080/readyz` returns HTTP 200 before using these default URLs.

| Surface | Default URL | Credential |
| --- | --- | --- |
| Admin console | `http://127.0.0.1:8080/control/` | Bootstrap token for setup, then a named admin account |
| Tenant portal | `http://127.0.0.1:8080/portal/` | Portal account |
| Model API | `http://127.0.0.1:8080/gateway` | Team API key |

Use `/gateway/v1` as an OpenAI-compatible base URL. For clients that append the API version, use `/gateway` so requests reach `/gateway/v1/messages` or `/gateway/v1beta/models/{model}:generateContent`. Preserve these paths, authentication headers, SSE and WebSocket upgrades at your reverse proxy.

Local PostgreSQL 15 persists in a dedicated Docker volume across rebuilds. Set `ZOOWAY_PG_DATA=/data/zooway-pg` to mount a host directory, or `ZOOWAY_DIR=/srv/zooway` to customize the stack folder. Each topology uses its own directory and Compose project name to isolate database credentials and spool logs.

| Deployment mode | Default directory & `.env` path |
| --- | --- |
| Default standalone (`--standalone`) | `~/.zooway/.env` |
| External PostgreSQL / RDS (`--external-pg`) | `~/.zooway-external-pg/.env` |
| Three-service reference (`--cluster`) | `~/.zooway-cluster/.env` |

### Secrets & version pinning

The installer saves the database password, bootstrap token, managed credential key (`ZOOWAY_CREDENTIAL_KEY`) and internal service token in `.env`. It generates missing secrets for a new local stack. External PostgreSQL requires the existing password and an empty database for a new site.

- `install.sh` persists these four secrets if supplied in the shell and rejects conflicting values on later runs. Use literal values for secrets, external database settings and data paths. Single-quote values containing `$`.
- Keep a private backup of `.env`. Replacing the password can break database access. Replacing the master key can make stored provider keys unreadable.
- Use the original project name, `.env`, `compose.yaml` and any `compose.override.yaml` or `.yml` in the installer’s printed commands. `ZOOWAY_REF` selects downloaded files. Set `ZOOWAY_IMAGE_TAG` in `.env` to persist an image version. Full image names override it.

<a id="production-install"></a>
### Production install, Windows and local builds

For a new site, confirm the [release](https://github.com/zooway-dev/zooway/releases) and all required images are available. Use the same tag for the files and images. Set `mode` to `standalone`, `external-pg` or `cluster` and start from a new directory with unused project volumes.

```bash
set -eu
version=v0.0.4
mode=standalone
case "$mode" in
  standalone)  dir="$HOME/.zooway";             file=standalone/compose.yaml ;;
  external-pg) dir="$HOME/.zooway-external-pg"; file=standalone/compose.external-pg.yaml ;;
  cluster)     dir="$HOME/.zooway-cluster";     file=cluster/compose.yaml ;;
  *) exit 1 ;;
esac
mkdir -m 700 "$dir"
cd "$dir"
base="https://raw.githubusercontent.com/zooway-dev/zooway/$version/deploy"
curl -fsSL "$base/$file" -o compose.yaml
curl -fsSLO "$base/standalone/init-env.sh"
bash init-env.sh
printf 'ZOOWAY_IMAGE_TAG=%s\n' "$version" >> .env
```

For external PostgreSQL 15+, edit `.env` before starting. Set `CONTROL_ACCOUNTS_JDBC_URL`, `CONTROL_ACCOUNTS_DB_USER` and replace the generated `CONTROL_ACCOUNTS_DB_PASSWORD`. Check for conflicting shell exports and confirm each Zooway image uses the chosen release.

```bash
docker compose --env-file .env -f compose.yaml config --images
docker compose --env-file .env -f compose.yaml pull
docker compose --env-file .env -f compose.yaml up -d --wait
```

On Windows, download the matching Compose file as `compose.yaml` and [init-env.ps1](../deploy/standalone/init-env.ps1). Run `.\init-env.ps1` in PowerShell, set the image tag and database details in `.env`, then run the same three Compose commands. Use this option if a WSL mount cannot enforce `0600` permissions.

For local builds, choose one example and run it from the repository root. Both examples use `deploy/standalone/.env`. To skip AOT training during development, append `--build-arg ENABLE_AOT=false` to the build command.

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

The operator completes steps 1–4. In step 5, a member makes a request from their team to verify delivery and billing.

### Step 1. Read the active setup token

Use a private terminal. Follow the installer's printed command or use this standalone example. For external PostgreSQL use `~/.zooway-external-pg` and `-p zooway-external-pg`. For a cluster use `~/.zooway-cluster`, `-p zooway-cluster` and read from `control`.

```bash
cd ~/.zooway
docker compose --env-file .env -p zooway-studio -f compose.yaml exec -T app printenv CONTROL_ACCOUNTS_ADMIN_TOKEN
```

Copy the token without sharing or logging it.

### Step 2. Create the first admin and sign in

Open `http://127.0.0.1:8080/control/` and choose **Initial setup**. Use the language switch at the top right of the sign-in form if needed.

![Initial setup form with a bootstrap token, admin username and admin password](../assets/setup-bootstrap-en.png)

[View full-size setup form](../assets/setup-bootstrap-en.png)

Enter the **Bootstrap token** and **Initial admin username** (default `admin`). Set an **Admin console password** of at least 12 characters and at most 72 UTF-8 bytes.

**Complete setup** signs you in automatically. If setup is interrupted, try signing in with the admin password you just set before running setup again. Deployments that use environment variables or scripts that set both passwords prompt you to replace the temporary admin password.

The linked portal account starts without a local password when you use this setup form. To use it later, select **Go to portal** in the top bar, verify your admin password and set a separate portal password.

<a id="quick-upstream"></a>
### Step 3. Connect a provider and optionally try a model

![Provider selection in the setup wizard with a configured DeepSeek key](../assets/setup-provider-key-en.png)

[View full-size provider selection](../assets/setup-provider-key-en.png)

1. **Select a provider.** A **Ready** card means a key was detected. Choosing it goes straight to model selection. Otherwise enter the key. For a **Custom provider**, supply its name, OpenAI-compatible chat API address including any version path, and key.
2. **Fetch the model list.** **Save & fetch models** and **Save & continue** save the key and request the list without sending a chat message. Other routes that inherit this key will use it too. Select a chat model or enter its name manually.
3. **Send test message** makes one real, site-funded call to the selected route. It can save a new model and endpoint. A short trial needs no customer price, deposit or credit. Each admin can make up to three trials per minute with at most 128 output tokens each. Zooway never publishes, grants access, retries or changes providers during the trial. If the result is unclear, check the request history before trying again. Select **Next step** to skip the call and keep your selection.
4. Under **Choose audience**, select [Employees](#operator-internal), [Paying individuals](#operator-b2c) or [Contract customers](#operator-b2b), then **Go to workspace**. This sets the site-wide dashboard and menu. To decide later, choose **Skip to workspace**.

In split deployments, Protocol reads provider environment variables. **Ready** reflects the responding instance only. The executing instance checks again. Managed keys are encrypted with `ZOOWAY_CREDENTIAL_KEY`. Before rotating a key, check the destination and affected routes under **Provider**. For Azure OpenAI or Microsoft Foundry, use **Quick connect** after all execution nodes are upgraded. Check the deployment name and configure [resource keys or identities](configuration.md#microservices-and-routing) on the appropriate instances.

> [!IMPORTANT]
> **New sites** can use an unpublished route for this short trial only. **Sites upgraded from v0.0.2** must publish the name first, explicitly grant it to the diagnostic team and meet the publication's audience restrictions. Enabling access for all customer teams does not bypass this check.

<a id="publish-and-deliver"></a>
### Step 4. Publish and grant access

On the dashboard, choose **Continue connecting**, **Prepare to publish** or **Continue setup** to resume your selection. You can also open **Model publishing → Quick connect** and select a provider and model.

1. **Confirm the route.** Choose an existing endpoint or create one. Wait for protocol validation. **Check again** verifies configuration without calling the model.
2. **Confirm the public model name.** Reuse the existing name or enter a new one, select **Preview publication** and review the protocols before **Confirm publication**. New listings hide the model and its price from guests. Set customer prices and grants separately. **Confirm new candidate** adds a route to an existing name. Authorized teams may use it, so review affected protocols and costs first.
3. **Check costs and limits.** In **Access and pricing preview**, check the currency and rates per million tokens for each primary and fallback route. Review cache hits, misses and output separately. **Missing purchase rates** lists affected published models. An explicit zero is a valid price. If costs are incomplete, the preview omits estimated gross profit. For prepaid chat or capped postpaid credit, set a positive context window and maximum output that every route supports under **Model onboarding → Model**. In the editor, 1 K Token means 1,024 tokens. Lists abbreviate exact multiples of either 1,000 or 1,024 as K. Switch to Token when entering an exact limit.
4. **Choose who can use it.** Follow the [checklist for your business model](#operator-guide). When the scope selector is available, **Selected teams only** is the default. **All teams → Confirm access** requires both `catalog` and `accounts`. It covers eligible current and future ordinary teams. Group and contract restrictions still apply. Returning to selected teams preserves individual grants.

   ![Team member roles, explicit grants and effective models for a sample team](../assets/setup-team-grant-en.png)

   [View full-size team access settings](../assets/setup-team-grant-en.png)

5. **Hand over access.** For a department or a customer team, select **Member instructions → Copy instructions** after the grant takes effect. Check the portal URL, team, public name and protocol before sharing. The instructions contain no keys.

<a id="outbound-policy"></a>
#### Adjust a route if needed

If a provider requires particular parameters or SDK headers, try [outbound policies](configuration.md#outbound-policy) on one endpoint first. Match rules to the protocol sent upstream. Check which headers are safe to share on a successful response. Native capability checks skip chat rewrites, so verify them with a regular chat request.

The admin console and portal share Zooway’s blue theme. Dialogs and multi-column forms put labels above inputs. In **Routing pools**, use the right-hand drawer to reorder candidates and expand **Dynamic weights** if needed. With a dropdown open, pressing `Esc` once closes the list first.

#### Optional diagnostics

Admins with `catalog` permission use their own diagnostic keys and share **Operator diagnostics**. The team is hidden from the tenant portal and cannot be used with ordinary API keys. Its grants do not change customer access.

- On **new sites** the diagnostic team starts postpaid with no credit cap. All published names with usable endpoints are available to diagnostics by default. To exclude names, open **Teams & organization** (or **Departments & teams**) and select **Built-in teams → Diagnostic model access**. Upgrades preserve access and billing settings. Sites upgraded from v0.0.2 can edit explicit diagnostic grants here.
- **Full checkups and manual tests** bill the diagnostic team. Check the applicable quote and available balance or credit. The ordinary price rule takes precedence. Only if no rule matches can an admin with `pricing` set a separate diagnostic price for an authorized name. If the matching rule is unusable, correct it. Setting a diagnostic price grants no access and does not affect customers.
- Expand **Full checkup (optional)**, choose the protocol if needed and select **Full checkup · Review cost**. Review the call count, estimated purchase cost, billed team and quote. An image hold covers just one check. Allow funds for earlier calls too. **Run probe** starts the calls. **Open test console** only opens the page.

### Step 5. Verify access from the portal

Have a member sign in to `http://127.0.0.1:8080/portal/`. If using the linked account from step 2, add it to the intended team first. Open **Dashboard → Overview**, check the selected team and choose the authorized model and protocol.

- **Try in Playground** with a native protocol. Review any charges and send one message without a personal key.
- **Set up my client** or open **API Keys → Create API key** to [issue a personal key](quickstart-api.md#personal-key).

![Expiry and model access settings for a new personal API key in the portal](../assets/setup-portal-key-en.png)

[View full-size key form](../assets/setup-portal-key-en.png)

In **Advanced settings**, choose **1 hour** or **1 day** for a trial and review model, budget, IP and rate limits as applicable. The portal enables [Ordered failover and Endpoint affinity](quickstart-api.md#routing) for new keys. Department keys have no monetary budget. **Issue API key** shows the full secret only once. Store it privately, then [check access for free](quickstart-api.md#check-access) before [sending a request](quickstart-api.md#first-request).

<a id="operator-guide"></a>
### Launch checklist by business model

With `operations` permission, change the site preset at the bottom of the sidebar or in **Navigation & features**. Existing access and billing rules stay in effect. **Extensions** controls which advanced tools are visible. Open **All features** with Ctrl+K or ⌘K to find a page you can access.

<a id="operator-internal"></a>
#### Employees

Select an existing department or **Create internal department → Create and select**. Only internal sites can create departments. They track usage and purchase costs without customer pricing, wallets or credit, and cannot be converted into paying teams. If needed, choose **Grant team access → Save grants**. Select a portal user or **Create employee account**, then explicitly choose **Add member**. Have the employee make a request and [verify their usage](#operator-bill) for the selected model and protocol.

For Feishu, DingTalk, WeCom or LDAP, open **Directory sync & SCIM** and select **Preview changes** for the source. Before a manual sync, review departments, people, admins and grant sources. Removing a directory grant can leave other grants intact. Leaving a team revokes only that member’s keys for the team. Disabling an account revokes all its sessions and keys. Check whether pending changes are included. Preview again if the directory or access changes. SCIM uses real-time pushes.

<a id="operator-b2b"></a>
#### Contract customers

Choose a customer team or **New team → Create and select**. Prepaid teams start at zero. Opening a postpaid team also requires `finance`. For a new grant, choose **Review pricing and access**. Check the projected contract rate before selecting **Save grants**. If terms change, review again. Add members and use **Manage team funds** to verify the balance or credit limit. Compare the [customer charge](#operator-bill) with each supplier attempt.

- **Changing postpaid credit?** Check the currency and compare the current and proposed limits. Clearing the input leaves the cap in place. To remove it, choose **Remove limit**, then **Update credit** and **Remove credit limit**. Review the change in the history or handover confirmation. The copy for the customer lists only the current limit.
- **Did a company top-up or postpaid payment time out?** Open the original team and choose **Check original reference**, or expand **Find a top-up or payment by reference** and enter the full reference. If the reference is missing from the online ledger, check bank records and archives. Retry the same transaction with the original reference, amount, currency and reason. Use a new reference only for a separate transaction, even if the amounts match.

<a id="operator-b2c"></a>
#### Paying individuals

Preview the personal wallet price, set **Signup models** and recheck as a new user. The list applies to newly created personal teams. Have an admin with `finance` access check the following before opening the service.

1. In **Payments & top-ups**, check the channel. **Saved** confirms the settings were stored. **Ready for orders** means the live channel is enabled and local checks found an eligible offer in the personal wallet currency. **Credit verified** also requires a live order for the current channel version and a matching wallet credit. Select **Review order** for evidence. Test orders do not verify live payments.
2. Check the first paid call on the dashboard. Look for a user who funded their own personal team through a live order, then used this model successfully with a positive debit in the same currency. The check reads the available billing history without sending email, making payments or calling a model.
3. Under **Issues to review** on the dashboard, select a date range. Open **Uncredited orders**, **Failed calls after recharge** or **Route losses** to reach the matching orders or bills with dates and filters intact. Orders use creation time. Calls and losses use request time. Check the merchant statement for pending orders before crediting a wallet.

<a id="operator-bill"></a>
### Verify one tenant charge

1. Have a member [send one approved request](quickstart-api.md#first-request) and save `X-Request-Id`. For troubleshooting, ask only for the [redacted issue report](quickstart-api.md#support).
2. Open the request ID under **Member request and charges** on the dashboard or search **Cost center → All bills**. For department or customer delivery, the guide checks up to 50 matching bills from the past seven days. If the request is missing, search by its original ID.
3. Confirm the team, model name, protocol, timestamp and currency. If A failed and B delivered the response, check the single customer charge against B’s usage and review A’s and B’s purchase records separately. B’s success leaves A unverified. For a known endpoint with no active purchase card, the ledger records a zero with `priceSource=DEFAULT_ZERO`. The actual cost is unknown. Exclude it from margin estimates.
4. Match prepaid debits and released holds to wallet entries. For postpaid teams, check receivables separately from payments. Review adjustments on the original bill. If a record is missing, the client timed out or delivery is uncertain, inspect **Request diagnostics** before retrying. Selecting a route alone does not prove that the provider received the request.

<a id="branding-and-config"></a>
## 3. Branding, retention & common settings

### White-labeling & prompt retention

Edit the site name, logo and favicon under **System settings → Site branding**. Changes take effect without a restart.

By default, Zooway retains requests and assembled answers for **30 days** (`CONTROL_INFERENCE_CAPTURE=answer`, `CONTROL_INFERENCE_RETENTION=30d`). Before sending sensitive traffic, decide whether to keep bodies and media. To set the initial site name and disable new body capture, edit the deployment's `.env` and use the original Compose project and files to run `docker compose up -d --wait`. Drain traffic first and use the same policy on all services and external collectors.

```dotenv
ZOOWAY_SITE_NAME='Team AI'
CONTROL_INFERENCE_CAPTURE=none
```

- Once branding is saved from **Site branding** in the console, the saved site name takes precedence across restarts.
- Turning off capture does not delete earlier archives (they expire on schedule). Request summaries, billing ledger rows, and audit logs follow independent retention windows.

### Tenant guide & support channels

Under **System settings → Site branding**, choose **Tenant guide** to retain the bilingual guide, replace it with your public documentation or hide the external link. Keep credentials out of URLs. Built-in first-call, billing and support instructions stay available, as does the admin deployment guide.

In **Support channels**, add up to eight contacts and arrange them in display order. **Visible to guests** is on by default. Turn it off for members-only channels. The portal shows **Support** only to visitors who can see a channel.

- Upload a PNG, JPEG or WebP up to 10 MiB. **Crop** can frame a QR code. Leave a white margin. The browser compresses images to 128 KiB each and 512 KiB in total. To change a saved crop, select the original again.
- An external image URL or a site path beginning with `/` can serve an image up to 512 KiB. External hosts must support anonymous cross-origin reads from both interfaces. Upload private QR codes directly.
- Leave the link blank for display only. Web links open in a new tab. Mail and supported messaging links open the corresponding app.

### Common standalone settings

See the [environment reference](configuration.md) for all settings. For commercial traffic, review [billing and per-request holds](configuration.md#billing-and-media) before opening access.

| Setting | When to change it |
| --- | --- |
| `ZOOWAY_HTTP_PORT`, `ZOOWAY_BIND` | Change host port or bind address. Keep `127.0.0.1` behind an HTTPS reverse proxy and restrict `/control/` and `/admin/` access (on Docker 25–27, also block same-LAN bypass via host firewall). |
| `GATEWAY_ACCOUNTS_TRUSTED_PROXIES` | Comma-separated trusted proxy CIDRs for real client IP extraction. Because built-in Nginx connects over loopback, include `127.0.0.1/32` and only the trusted addresses in your actual proxy chain. |
| `ZOOWAY_PG_DATA` | Optional host path for PostgreSQL 15 data (e.g. `/data/zooway-pg`). Defaults to named volume `pg-data`. |
| `TZ` | Consistent business time zone for the app and PostgreSQL (e.g. `Asia/Shanghai` or `UTC`). |
| `ZOOWAY_CREDENTIAL_KEY` | Master key for managed provider credentials. Keep unchanged across upgrades and restores. |
| `CONTROL_INFERENCE_CAPTURE`, `CONTROL_INFERENCE_RETENTION` | Body archive mode and retention window. Set `CONTROL_INFERENCE_CAPTURE=none` to stop new body and media archives. |
| `ZOOWAY_DEFAULT_HEAP`, `ZOOWAY_JVM_OPTS` | Override fixed heap or append JVM flags. Official images ship G1GC, `CompactObjectHeaders`, `G1HeapRegionSize=4m`, AOT, and fixed heaps. In cluster mode override per role via `ZOOWAY_{GATEWAY,PROTOCOL,CONTROL}_JVM_OPTS` (pass `-XX:AOTMode=off` to disable AOT explicitly). |
| `SPRING_REACTOR_CONTEXT_PROPAGATION` | Defaults to `auto`. Set `limited` when prioritizing peak pure-forwarding throughput. |
| `CONTROL_SIGNUP_SMTP_HOST`, `CONTROL_SIGNUP_SMTP_FROM` | Enable self-serve email signup and password reset. Add port, credentials, and TLS settings as needed. |

> [!WARNING]
> Use `docker compose down` to stop containers while preserving persistent volumes. Never run `docker compose down -v` unless you intentionally want to wipe all data.

<a id="scale-out"></a>
## 4. Topologies & default heap profiles

The [production Dockerfile](../deploy/standalone/Dockerfile) builds the backend with JDK 21. The four `linux/amd64` images use `azul-zulu:25-jre-headless` and ship with a JDK 25 AOT cache and `-XX:G1HeapRegionSize=4m`. Selecting another garbage collector or supplying custom AOT or legacy CDS options disables the bundled AOT defaults.

| Topology | Target hardware | Images | Default heap (`-Xms = -Xmx`) | Notes |
| --- | --- | --- | --- | --- |
| **B · Co-located (default)** | Single 2C4G host | `ghcr.io/zooway-dev/zooway` + local PG 15 | **`1536m`** | Allow memory for PostgreSQL, JVM overhead and the OS. On smaller hosts, adjust `ZOOWAY_DEFAULT_HEAP` and verify under load. |
| **A · External PostgreSQL / RDS** | Dedicated 2C4G app host + separate PG / RDS | `ghcr.io/zooway-dev/zooway` (same image) | **`2560m`** | Activated by `install.sh --external-pg` or `compose.external-pg.yaml` with no local PG container |
| **C · Multi-host / K8s microservices** | Dedicated 2C4G per service + separate PG / RDS | `zooway-gateway`, `zooway-protocol`, `zooway-control` | **`2560m` each** | Scale roles independently. The [cluster Compose example](../deploy/cluster/compose.yaml) includes local PostgreSQL 15. For a single host, allow 12+ GiB RAM or reduce heaps. [NFS or Kafka](configuration.md#scale-out-storage) requires separate setup. |

<a id="kubernetes-settings"></a>
## 5. Optional Kubernetes settings

The rollout below changes settings within one version. Check the [upgrade path](upgrade.md) before switching versions. When upgrading from v0.0.3 to v0.0.4, keep V2 and replace replicas one at a time if you have spare capacity. From v0.0.2, stop the old deployment and let one instance migrate first.

The [standalone manifest](../deploy/standalone/kubernetes.yaml) reads two optional non-sensitive keys from the `zooway-settings` ConfigMap in its namespace (skip this step to keep defaults). Prepare the `zooway-credentials` Secret first and replace the local image reference with a pullable release image.

> [!TIP]
> Keep database passwords, the master key, and service tokens in Secrets. Store upstream keys as console-managed encrypted credentials or in the `zooway-providers` Secret. Continue managing models, routing, and pricing in the admin console to preserve the audit trail.

| Variable | Embedded | Separate services | Effect of the [example ConfigMap](../deploy/standalone/configmap.example.yaml) |
| --- | --- | --- | --- |
| `ZOOWAY_SITE_NAME` | `app` | `Control` | Sets initial brand name to `Acme AI` (console-saved site name still takes precedence) |
| `CONTROL_INFERENCE_CAPTURE` | `app` | Same value on `Gateway`, `Protocol`, `Control` | Sets `none` to stop new body/media capture while keeping existing data and billing |

### Apply and roll out

Back up the previous ConfigMap file first. Running Pods require [replacement to pick up ConfigMap environment changes](https://kubernetes.io/docs/concepts/configuration/configmap/) (a single replica is briefly unavailable during restart).

```sh
kubectl -n zooway apply -f deploy/standalone/configmap.example.yaml
kubectl -n zooway rollout restart statefulset/zooway
kubectl -n zooway rollout status statefulset/zooway
```

### Separate services

When deploying Gateway, Protocol, and Control as separate workloads, copy the optional `configMapKeyRef` entries according to the table above and schedule a maintenance window for single-replica services (Gateway `/readyz` may return HTTP 503 while a dependency restarts).

1. Pause incoming traffic and drain in-flight requests before changing capture policy.
2. Apply the ConfigMap, then roll out **Control → Protocol → Gateway** in order, waiting for each to become ready while keeping PostgreSQL running.
3. Reopen traffic once all replicas share the same capture policy and `/readyz` returns HTTP 200.

### Rollback, verification & precedence

- To roll back, reapply the previous ConfigMap and replace the Pods again. If the ConfigMap was new and is unused elsewhere, remove it before replacing the Pods. Verify readiness. Rolling back the workload alone leaves the ConfigMap unchanged.
- With `none`, the inference detail API returns `INFERENCE_CAPTURE_DISABLED`. Restoring `answer` makes unexpired records visible again. [Billing continues](#operator-bill) during the gap. Bodies from that period cannot be recovered.
- For [duplicate keys](https://kubernetes.io/docs/reference/kubernetes-api/core/pod-v1/), explicit `env` entries win, followed by the last matching `envFrom`, earlier sources and image defaults. Keep these two keys out of Secrets to avoid conflicts.

[Documentation](README.md) · [Environment variables](configuration.md) · [First API call & bill](quickstart-api.md) · [Security](../SECURITY.md)
