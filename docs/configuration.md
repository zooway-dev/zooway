# Environment Variables Reference

English · [简体中文](configuration.zh-CN.md) · [Deploy & first setup](deployment.md) · [Documentation](README.md)

Installation stores four core secrets in `.env` in your [deployment directory](deployment.md#quick-install). After changing environment variables, run `docker compose up -d --wait` with the original project name and Compose files. Configure [chat rewrites](#outbound-policy) in the v0.0.4 admin console. They take effect when the catalog syncs.

## Quick jump by scenario

| What you want to configure | Section |
| --- | --- |
| Ports, images, time zone, custom host disk for PostgreSQL 15 | [Deployment, ports, images & persistence](#deploy-and-storage) |
| External PostgreSQL, read replica, master encryption & service keys | [Database, read replica & core secrets](#database-and-secrets) |
| White-labeling, login rate limits, self-serve signup SMTP | [Branding, auth protection & SMTP](#branding-and-mail) |
| Per-request holds or prepaid leases, media and voice limits | [Billing, prepaid leases & multimodal quotas](#billing-and-media) |
| Disable prompt capture, plug in Elasticsearch or Prometheus | [Prompt retention, log collection & observability](#observability) |
| When key and customer concurrency changes take effect, trusted proxies | [Microservices & gateway routing](#microservices-and-routing) |
| Adjust chat parameters, generate values and forward selected headers | [Outbound policies and chat rewrites](#outbound-policy) |
| Stateless multi-replica billing via shared NFS slots or Kafka | [Multi-replica billing with NFS and Kafka](#scale-out-storage) |
| Fallback upstream API keys & cloud auth via env vars | [Upstream provider env fallbacks](#provider-env) |
| Heap sizing, peak forwarding throughput, Netty HTTP pools | [Performance, HTTP pools & JVM tuning](#performance-and-jvm) |
| Copy-ready `.env` templates | [Common `.env` recipes](#env-recipes) |

> [!NOTE]
> The **Scope** column shows which component reads a variable. `Compose` is for installation or orchestration only. Set service variables on `Gateway`, `Protocol` or `Control` as indicated, or on `app` in all-in-one mode. `All nodes` means the three services must agree.

> [!TIP]
> The default `compose.yaml` lists common variables under `environment`. Add other variables, such as enterprise identity provider secrets or custom pool settings, to `compose.override.yaml` in the same directory. For Kubernetes or bare-metal deployments, inject them directly.

---

<a id="deploy-and-storage"></a>
## Deployment, ports, images & persistence

| Variable | Scope | Default / Values | Purpose |
| --- | --- | --- | --- |
| `ZOOWAY_DIR` | `install.sh` | `~/.zooway` / `~/.zooway-external-pg` / `~/.zooway-cluster` | Target directory where `install.sh` downloads Compose files and stores `.env`. |
| `ZOOWAY_BIND` | `Compose` | `127.0.0.1` | Host bind address. Keep `127.0.0.1` behind an HTTPS reverse proxy, or set `0.0.0.0` to expose directly. |
| `ZOOWAY_HTTP_PORT` | `Compose` | `8080` | Host HTTP port mapped to Nginx `8088` inside the container. |
| `ZOOWAY_PG_DATA` | `Compose` | `pg-data` (Docker named volume) | PostgreSQL 15 data location. Leave unset for a persistent Docker volume, or set a host disk path such as `/data/zooway-pg`. |
| `TZ` | `Compose` / `All nodes` | Host TZ or `UTC` | Unified business time zone for daily PG partitions and billing reports, e.g. `Asia/Shanghai` or `UTC`. |
| `ZOOWAY_IMAGE_TAG` | `Compose` prebuilt images | `latest` | Pin all services to one published version in `.env`. A full image override takes precedence. See [Upgrade and roll back](upgrade.md). |
| `ZOOWAY_IMAGE` | `Compose` standalone | `ghcr.io/zooway-dev/zooway:latest` | Full image reference for the all-in-one container, including a release tag or digest. |
| `ZOOWAY_GATEWAY_IMAGE` | `Compose` cluster | `ghcr.io/zooway-dev/zooway-gateway:latest` | Standalone Gateway image for microservice mode. |
| `ZOOWAY_PROTOCOL_IMAGE` | `Compose` cluster | `ghcr.io/zooway-dev/zooway-protocol:latest` | Standalone Protocol image for microservice mode. |
| `ZOOWAY_CONTROL_IMAGE` | `Compose` cluster | `ghcr.io/zooway-dev/zooway-control:latest` | Standalone Control image for microservice mode. |
| `ZOOWAY_REPO`, `ZOOWAY_REF` | `install.sh` | `zooway-dev/zooway` / `main` | Override source repository or branch/tag used by `install.sh`. |

---

<a id="database-and-secrets"></a>
## Database, read replica & core secrets

`init-env.sh` automatically generates `CONTROL_ACCOUNTS_DB_PASSWORD`, `CONTROL_ACCOUNTS_ADMIN_TOKEN`, `ZOOWAY_CREDENTIAL_KEY` and `CONTROL_ACCOUNTS_SERVICE_TOKEN` on first run.

| Variable | Scope | Default / Format | Purpose |
| --- | --- | --- | --- |
| `CONTROL_ACCOUNTS_JDBC_URL` | `Control` | `jdbc:postgresql://127.0.0.1:5432/zooway` | Primary PostgreSQL 15 JDBC URL (Compose sets `postgres:5432/zooway`). |
| `CONTROL_ACCOUNTS_DB_USER` | `Control` | `zooway` | Primary PostgreSQL username. |
| `CONTROL_ACCOUNTS_DB_PASSWORD` | `Control` | **Required** | Primary PostgreSQL password. Keep consistent across upgrades. |
| `CONTROL_ACCOUNTS_MAX_POOL_SIZE` | `Control` | `16` | HikariCP max pool size for Control primary writes/reads. |
| `CONTROL_READ_REPLICA_JDBC_URL` | `Control` | Empty (uses primary) | Optional read-replica JDBC URL to offload billing reports, cost analytics and audit queries. |
| `CONTROL_READ_REPLICA_DB_USER`, `CONTROL_READ_REPLICA_DB_PASSWORD` | `Control` | Inherits primary | Optional read-replica database credentials. |
| `CONTROL_READ_REPLICA_MAX_POOL_SIZE` | `Control` | `4` | Max connections for the read-replica pool. |
| `CONTROL_READ_REPLICA_CONNECTION_TIMEOUT`, `CONTROL_READ_REPLICA_STATEMENT_TIMEOUT` | `Control` | `1s` / `5s` | Read-replica connection and SQL statement timeouts. |
| `CONTROL_ACCOUNTS_ADMIN_TOKEN` | `Control` | **Required** | One-time bootstrap token used to create the initial operator admin account. |
| `CONTROL_ACCOUNTS_SERVICE_TOKEN` | `All nodes` | **Required in cluster** | Shared internal service token (32–512 printable ASCII chars) for Gateway, Protocol and Control private calls. |
| `PROTOCOL_GATEWAY_TOKEN` | `Gateway` / `Protocol` | Inherits `CONTROL_ACCOUNTS_SERVICE_TOKEN` | Optional dedicated token for Gateway-to-Protocol delegation calls. |
| `CONTROL_CATALOG_SERVICE_TOKEN` | `All nodes` | Inherits `CONTROL_ACCOUNTS_SERVICE_TOKEN` | Optional dedicated token for catalog sync calls (verified by Control and sent by Gateway/Protocol). |
| `ZOOWAY_CREDENTIAL_KEY` | `Control` / `Protocol` | **Required for managed keys** | AES-GCM master key (e.g. `v1:<base64>`) protecting console-managed upstream API keys. Keep a secure backup. Multiple key versions are supported for rotation. |
| `CONTROL_ALERT_ENCRYPTION_KEY` | `Control` | Empty | Optional encryption key for stored alert webhook secrets. |
| `CONTROL_INITIAL_ADMIN_PASSWORD`, `CONTROL_INITIAL_PORTAL_PASSWORD` | `Control` | Empty | Automated setup can supply just the temporary admin password. Change it at first sign-in. Set a separate portal password during setup or later in the admin console. |

---

<a id="branding-and-mail"></a>
## Branding, auth protection & SMTP

| Variable | Scope | Default / Values | Purpose |
| --- | --- | --- | --- |
| `ZOOWAY_SITE_NAME` | `Control` | `Zooway` | Initial white-label brand name before customization. Once saved in the console's site branding page, the saved console name takes precedence. |
| `CONTROL_ACCOUNTS_PERSONAL_WALLET_CURRENCY` | `Control` | `CNY` | Default wallet currency for self-serve personal teams, e.g. `CNY`, `USD`. |
| `CONTROL_LOGIN_FAILURES_PER_MINUTE` | `Control` | `30` | Per-source login failure rate limit per minute. |
| `CONTROL_SCIM_FAILURES_PER_MINUTE` | `Control` | `30` | Per-source SCIM auth failure rate limit per minute. |
| `CONTROL_OIDC_STARTS_PER_MINUTE` | `Control` | `120` | Per-source OIDC/OAuth login initiation rate limit per minute. |
| `ZOOWAY_IDP_ALLOWED_ORIGINS` | `Control` | Empty | Comma-separated allowlist of exact `https://` or `ldaps://` origins for enterprise OIDC/OAuth/LDAPS identity providers. |
| `ZOOWAY_IDP_PRIVATE_ADDRESSES` | `Control` | Empty | Comma-separated exact private IP allowlist when connecting to internal enterprise identity providers (private/metadata IPs are blocked by default against SSRF). |
| `ZOOWAY_IDP_SECRET_*`, `ZOOWAY_IDP_SECRET_SCIM_*` | `Control` | Custom env var names | Environment variable families holding enterprise IdP client secrets (`ZOOWAY_IDP_SECRET_*`) and SCIM sync bearer tokens (`ZOOWAY_IDP_SECRET_SCIM_*`). The console stores only the variable name. |
| `CONTROL_SIGNUP_SMTP_HOST` | `Control` | Empty (disabled) | SMTP hostname for portal email signup and password recovery. |
| `CONTROL_SIGNUP_SMTP_PORT` | `Control` | `587` | SMTP server port. |
| `CONTROL_SIGNUP_SMTP_SECURITY` | `Control` | `starttls` (`starttls` \| `tls` \| `plain`) | SMTP encryption mode (`starttls` for port 587, `tls` for port 465). |
| `CONTROL_SIGNUP_SMTP_FROM` | `Control` | Empty | Sender `From` email address. |
| `CONTROL_SIGNUP_SMTP_USERNAME`, `CONTROL_SIGNUP_SMTP_PASSWORD` | `Control` | Empty | SMTP authentication credentials. |
| `CONTROL_SIGNUP_SMTP_HOURLY_LIMIT` | `Control` | `120` | Maximum signup/verification emails sent per hour globally. |

---

<a id="billing-and-media"></a>
## Billing, prepaid leases & multimodal quotas

**Keep the default `full` and `strict` settings for commercial teams.** Control checks funds before Gateway forwards each ordinary chat request. A lower credit limit, a new or reduced API key budget, or a switch from postpaid to prepaid applies at the next funding check, without waiting for Gateway to refresh. Unlimited postpaid teams with no key budget need approval but no hold. Existing approvals stand. If Control is unavailable, new requests cannot pass this check.

**Choose `leased` only if you can accept continued use of funds already reserved.** Control holds a block of the team's balance. Gateway allocates funds locally to requests with the same quote and reports each request for settlement.

- Only ordinary prepaid chats with no key budget and no tokens-per-minute (TPM) limit on the key, member or team qualify. Cross-model failover and web search still require individual approval.
- After you add a key budget, a Gateway with an older [account snapshot](#microservices-and-routing) may still use a valid lease.
- The team wallet's `inherit` setting follows the site policy. Switching a team to `strict` stops new grants immediately. Gateway stops using existing blocks when it receives a recall on a heartbeat or the lease expires.

| Variable | Scope | Default / Values | Purpose |
| --- | --- | --- | --- |
| `CONTROL_BILLING_MODE` | `All nodes` | `full` (`full` \| `usage-only` \| `off`) | `full` records provider costs and prepaid debits or postpaid receivables for commercial teams. Internal departments track only usage and provider costs. `usage-only` records usage alone. `off` disables billing. |
| `CONTROL_PREPAID_RESERVE_MODE` | `Control` | `strict` (`strict` \| `leased`) | `strict` places a hold per prepaid request. `leased` allows short-lived leases for eligible chats. Control can fall back to individual holds when the balance or a cap rules out the minimum grant. |
| `CONTROL_PREPAID_LEASE_TEAM_CAP` | `Control` | `64` | Maximum outstanding amount for one team **per Gateway Pod**, summed across models in the wallet currency. |
| `CONTROL_PREPAID_LEASE_POD_CAP` | `Control` | `0` (disabled) | A positive value also caps outstanding leases across all teams on the same Gateway Pod, separately for each currency. |
| `CONTROL_PREPAID_LEASE_MIN_REQUESTS`, `CONTROL_PREPAID_LEASE_INITIAL_REQUESTS`, `CONTROL_PREPAID_LEASE_MAX_REQUESTS` | `Control` | `4` / `16` / `1024` | Min, initial and max estimated requests covered per lease grant. |
| `CONTROL_PREPAID_LEASE_TTL`, `CONTROL_PREPAID_LEASE_GRACE` | `Control` | `60s` / `10m` | Maximum lease lifetime and grace period before reclaiming remaining funds. An expired lease cannot fund new requests during grace. |
| `GATEWAY_PREPAID_LEASE_POD_ID` | `Gateway` | `ZOOWAY_INSTANCE_ID`, then hostname and port | Use a distinct ID for each Pod. Keep it across restarts so outstanding blocks still count toward its limits. |
| `GATEWAY_PREPAID_LEASE_ACQUIRE_TIMEOUT` | `Gateway` | `5s` | Timeout when acquiring a lease from Control. |
| `GATEWAY_PREPAID_LEASE_HEARTBEAT`, `GATEWAY_PREPAID_LEASE_HEARTBEAT_TIMEOUT`, `GATEWAY_PREPAID_LEASE_IDLE_TIMEOUT` | `Gateway` | `2s` / `1s` / `10s` | Lease heartbeat interval, heartbeat RPC timeout and idle release delay. |
| `CONTROL_WALLET_RESERVE_MAX_CONCURRENT`, `CONTROL_WALLET_RESERVE_MAX_WAITERS` | `Control` | `8` / auto | Per-Control concurrency and queue limits shared by individual holds and lease grants. A full queue returns `503 WALLET_ADMISSION_BUSY`. |
| `CONTROL_WALLET_RESERVE_ACQUIRE_TIMEOUT`, `CONTROL_WALLET_RESERVE_LOCK_TIMEOUT` | `Control` | `200ms` / `250ms` | Semaphore acquire timeout and PostgreSQL row lock timeout. |
| `CONTROL_WALLET_LOW_BALANCE_INTERVAL` | `Control` | `PT60S` (min `1s`) | Low-balance alert job interval (ISO-8601 duration such as `PT60S`). |
| `CONTROL_BILLING_EVIDENCE_RETENTION` | `Control` | `3d` | Retention window for raw daily-partitioned `billing_evidence` rows (permanent settled ledger rows remain). |
| `CONTROL_BILLING_HOLD_ALERT_AFTER`, `CONTROL_BILLING_REPORT_STALL_AFTER`, `CONTROL_BILLING_ALERT_INTERVAL` | `Control` | `10m` / `2m` / `1m` | Stale hold alert threshold, stalled billing push threshold and alert scan interval. |
| `CONTROL_BILLING_DASHBOARD_USD_RATES` | `Control` | Empty | Optional multi-currency dashboard conversion map, e.g. `CNY=0.14,EUR=1.08`. |
| `CONTROL_PRICING_SYNC_ALLOWED_ORIGINS` | `Control` | Built-in official origins | Comma-separated allowlist of origins permitted for console upstream price sync. |
| `CONTROL_REALTIME_PENDING_AUDIO_SECONDS`, `CONTROL_REALTIME_SESSION_AUDIO_SECONDS`, `CONTROL_REALTIME_MAX_ROUNDS` | `Control` | `15` / `120` / `32` | Per-turn reserved audio seconds, per-session audio cap and max turns for realtime voice WebSocket sessions. |
| `CONTROL_REALTIME_FUNDING_TIMEOUT` | `Gateway` / `Protocol` | `5s` | Timeout for live realtime-voice funding authorization requests to Control. |
| `CONTROL_MEDIA_IMAGE_EXECUTION_TIMEOUT`, `CONTROL_MEDIA_VIDEO_EXECUTION_TIMEOUT`, `CONTROL_MEDIA_BATCH_QUEUE_TIMEOUT` | `Control` | `24h` / `48h` / `1h` | Execution timeouts for async image and video jobs and queue wait limit for each media batch item. |
| `CONTROL_MEDIA_TIMEOUT_SCAN_INTERVAL` | `Control` | `1m` | Timeout scan interval for async media jobs. |
| `CONTROL_BATCH_RESULT_GRACE` | `Control` | `72h` | Time to wait for results after `completion_window` for new file Batch jobs. Timed-out jobs go to review with unsettled funds still on hold. New endpoints release concurrency slots by default. Existing settings persist. The upstream job may still be running. |

---

<a id="observability"></a>
## Prompt retention, log collection & observability

| Variable | Scope | Default / Values | Purpose |
| --- | --- | --- | --- |
| `CONTROL_OBSERVABILITY_MODE` | `All nodes` | `control` (`control` \| `elk` \| `elk-prometheus`) | `control` stores bodies and analytics in PostgreSQL. `elk` stores bodies and traces in Elasticsearch. `elk-prometheus` uses Elasticsearch for logs and bodies and Prometheus for time series. |
| `CONTROL_INFERENCE_CAPTURE` | `All nodes` | `answer` (`answer` \| `raw-frames` \| `full` \| `errors-only` \| `none`) | `answer` saves requests and assembled answers. `raw-frames` and `full` keep SSE frames. `errors-only` records failures only. `none` disables new body and media capture. |
| `CONTROL_TRACE_CAPTURE` | `All nodes` | Follows billing mode (`full` \| `errors-only` \| `none`) | Trace capture defaults to `full`, `errors-only` or `none` for billing modes `full`, `usage-only` and `off` respectively. |
| `CONTROL_INFERENCE_RETENTION` | `Control` | `30d` | Retention window for captured prompts, answers and media archives (`1d`, `7d`, `30d`, etc.). |
| `CONTROL_REQUEST_HISTORY_RETENTION` | `Control` | `30d` (at least body retention) | Retention for per-request summary rows in PG (`>= 1d`). |
| `CONTROL_INFERENCE_KEYWORD_SEARCH` | `All nodes` | `true` (`true` \| `false`) | Enable full-text phrase indexing on prompts and outbound deltas. Set `false` to reduce index size. |
| `ZOOWAY_INFERENCE_GZIP` | `Gateway` / `Protocol` | `true` (`true` \| `false`) | Gzip-compress body chunks `>= 1 KiB` in local JSONL spools. |
| `ZOOWAY_LOG_REPORT_MODE` | `All nodes` | `push` (`push` \| `pull`) | `push` sends billing and diagnostics directly to Control. `pull` still sends billing to Control but writes traces and bodies to `pull/` for Filebeat and Logstash to ship to Elasticsearch. |
| `ZOOWAY_LOG_DIR` | `Gateway` / `Protocol` | `./logs` (`/var/lib/zooway/logs` in Docker) | Local JSONL spool root directory. |
| `ZOOWAY_LOG_REPORT_URL`, `ZOOWAY_LOG_REPORT_TOKEN` | `Gateway` / `Protocol` | Inherits Control URL & service token | Optional dedicated endpoint URL and credential for log/billing reporting. |
| `ZOOWAY_LOG_REPORT_BILLING_SHARDS` | `Gateway` / `Protocol` | `4` (`1..16`) | Parallel billing spool shards and upload threads per JVM. |
| `ZOOWAY_BILLING_SPOOL_CAPACITY`, `ZOOWAY_BILLING_SPOOL_STALL_MS` | `Gateway` / `Protocol` | `4096` (`3..65536`) / `5000` | Local billing spool reservation capacity and single-write stall threshold in ms. At capacity, new requests receive HTTP 503 to avoid losing billing records. |
| `ZOOWAY_LOG_REPORT_INTERVAL`, `ZOOWAY_LOG_REPORT_SHUTDOWN_TIMEOUT` | `Gateway` / `Protocol` | `1s` / `30s` | Upload batch flush interval and max graceful-shutdown drain wait. |
| `ZOOWAY_LOG_LOCAL_RETENTION`, `ZOOWAY_ORPHAN_RETENTION` | `Gateway` / `Protocol` | `1d` / `1d` | Local retention for acknowledged segments and orphaned restart directories. |
| `ZOOWAY_LOG_MAX_FILE_SIZE` | `Gateway` / `Protocol` | `100MB` | Per-file JSONL rotation threshold. |
| `ZOOWAY_DIAGNOSTIC_MAX_BYTES`, `ZOOWAY_LOG_MIN_FREE_BYTES` | `Gateway` / `Protocol` | `4GB` / `256MB` | Per-instance diagnostic disk cap (oldest diagnostics evicted first, billing untouched) and minimum free disk space guard. |
| `ZOOWAY_INFERENCE_QUEUE_SIZE`, `ZOOWAY_USAGE_QUEUE_SIZE` | `Gateway` / `Protocol` | `1024` / `4096` | Async writer queue capacity for inference bodies and `usage-only` events. |
| `CONTROL_LOCAL_OBSERVABILITY_ENABLED`, `CONTROL_LOCAL_OBSERVABILITY_DIR`, `CONTROL_LOCAL_OBSERVABILITY_POLL_INTERVAL`, `CONTROL_LOCAL_OBSERVABILITY_MAX_EVENTS`, `CONTROL_LOCAL_OBSERVABILITY_MAX_BYTES` | `Control` | `false` / `./logs` / `5s` / `10000` / `16MB` | Optional Control local-volume log tailer for single-host diagnostics (keep `false` in normal production). |
| `CONTROL_ELASTICSEARCH_URL` | `Control` | Empty | Elasticsearch cluster base URL (required for `elk` / `elk-prometheus`). |
| `CONTROL_ELASTICSEARCH_API_KEY` | `Control` | Empty | ES API key credential (alternative to username/password). |
| `CONTROL_ELASTICSEARCH_USERNAME`, `CONTROL_ELASTICSEARCH_PASSWORD` | `Control` | Empty | ES HTTP Basic credentials. |
| `CONTROL_ELASTICSEARCH_INDEX_PREFIX` | `Control` | `zooway` | Index prefix shared by all 5 daily ES index families. |
| `CONTROL_ELASTICSEARCH_TEXT_ANALYZER` | `Control` | `standard` (`standard` \| `cjk` \| `ik_smart` \| `ik_max_word`) | Text analyzer for new daily inference indices (must match collector). |
| `CONTROL_ELASTICSEARCH_INFERENCE_SHARDS`, `CONTROL_ELASTICSEARCH_ARCHIVE_SHARDS`, `CONTROL_ELASTICSEARCH_AUDIT_SHARDS`, `CONTROL_ELASTICSEARCH_REQUESTS_SHARDS`, `CONTROL_ELASTICSEARCH_CUSTOMER_RATES_SHARDS` | `Control` | `1` (`1..64`) | Primary shard count for each of the 5 daily ES index families. |
| `CONTROL_ELASTICSEARCH_REPLICAS` | `Control` | Empty (ES default) | Replica count for new daily ES indices (`0..8`). |
| `CONTROL_ELASTICSEARCH_COLLECTOR_POLL_INTERVAL` | `Control` | `10s` | Control poll interval syncing lightweight request summaries from ES audit indices in `pull` mode. |
| `CONTROL_PROMETHEUS_URL`, `CONTROL_PROMETHEUS_TOKEN` | `Control` | Empty | Prometheus base URL and optional Bearer token (required for `elk-prometheus`). |
| `ZOOWAY_METRICS_TOKEN` | `All nodes` | Empty | Bearer token guarding `/internal/metrics` on each JVM for Prometheus scrapes. |
| `ZOOWAY_NODE_SAMPLE_INTERVAL`, `ZOOWAY_NODE_REPORT_BATCH_SIZE` | `All nodes` | `15s` / `4` | Node & JVM metrics sample interval and reporting batch size. |
| `CONTROL_GRAFANA_URL` | `Control` | Empty | Optional external Grafana dashboard URL shown in the Console node monitor view. |
| `ZOOWAY_PROMETHEUS_PORT`, `ZOOWAY_GRAFANA_PORT`, `ZOOWAY_GRAFANA_PASSWORD` | `Compose` monitoring | `9090` / `3000` / **Required** | Local ports and Grafana admin password when overlaying `deploy/monitoring/compose.yaml`. |
| `COLLECTOR_PULL_DIR`, `COLLECTOR_ELASTICSEARCH_URL` | `Compose` collector | **Required in pull collector** | Host `pull/` directory mounted into Filebeat and Elasticsearch target URL used by `deploy/collector/compose.yaml`. |
| `COLLECTOR_ELASTIC_AUTHORIZATION`, `COLLECTOR_ELASTICSEARCH_USERNAME`, `COLLECTOR_ELASTICSEARCH_PASSWORD` | `Compose` collector | Empty | Elasticsearch authentication for the collector (either a full `Authorization` header or username/password, mutually exclusive). |
| `COLLECTOR_LOGSTASH_HOST`, `COLLECTOR_TEMPLATE_FILE`, `LS_JAVA_OPTS` | `Compose` collector | `logstash:5044` / bundled template / Empty | Filebeat target Logstash address, optional custom ES index template path and Logstash JVM options. |
| `CONTROL_PG_REPACK_BIN` | `Control` | `pg_repack` | Binary path used by storage maintenance for online table bloat cleanup. |

Run the collector as its own Compose project. Set `COLLECTOR_PULL_DIR` and `COLLECTOR_ELASTICSEARCH_URL`, then run `docker compose up -d` from `deploy/collector/` in the source tree. Using this file as a second `-f` on the application stack resolves Filebeat and Logstash paths against the wrong directory.

---

<a id="microservices-and-routing"></a>
## Microservices & gateway routing

All-in-one deployments embed Protocol and Control inside Gateway. Change service URLs and modes only when running separate services.

**Each Gateway refreshes its own account snapshot.** Gateway applies key revocations, tighter IP and model restrictions, and customer concurrency rules for teams, keys, public models and endpoints when it loads a new snapshot. By default, Gateway waits 15 seconds after each fetch before refreshing. A snapshot expires 30 seconds after the fetch started. Other nodes may still admit requests under the old rules during that window. If the snapshot expires without a replacement, new model requests return 503.

The same window applies to customer concurrency even with `strict` billing. Gateway normally acquires slots per request. With preallocation enabled, Gateway can reuse a batch until it receives a revised rule or 60 seconds elapse from the grant, whichever comes first. In-flight requests keep their slots. Even if you set a limit to zero, pause affected traffic at all entry points for an immediate cutoff and confirm every node has updated before resuming.

| Variable | Scope | Default / Values | Purpose |
| --- | --- | --- | --- |
| `GATEWAY_CONTROL_MODE` | `Gateway` | `embedded` (`embedded` \| `remote`) | `embedded` starts Control in-JVM. `remote` calls standalone Control over private HTTP. |
| `GATEWAY_CONTROL_BASE_URL` | `Gateway` | Empty | Standalone Control private base URL, e.g. `http://control:8081`. |
| `GATEWAY_ACCOUNTS_CONTROL_URL` | `Gateway` | Empty | Legacy alias. In remote mode the first nonblank URL wins in this order — `GATEWAY_CONTROL_BASE_URL`, `GATEWAY_ACCOUNTS_CONTROL_URL`, `CONTROL_BASE_URL`. |
| `GATEWAY_PROTOCOL_MODE` | `Gateway` | `embedded` (`embedded` \| `remote`) | `embedded` invokes Protocol in-JVM. `remote` delegates over private HTTP/WS. |
| `GATEWAY_PROTOCOL_BASE_URL` | `Gateway` | `http://127.0.0.1:8082` | Standalone Protocol private base URL, e.g. `http://protocol:8082`. |
| `CONTROL_BASE_URL` | `Protocol` / `Gateway` | Empty | Private Control base URL used by standalone Protocol or Gateway. |
| `GATEWAY_RATE_CALLBACK_URL` | `Gateway` | Empty | HTTP(S) origin of this Gateway instance for distributed realtime token-rate callbacks. |
| `ZOOWAY_INSTANCE_ID` | Per instance | `<hostname>-<PID>` | Set a distinct ID for each instance for spool directories, recovery and node monitoring. |
| `SERVER_ADDRESS` | `Protocol` / `Gateway` | `127.0.0.1` | Bind address. Set `0.0.0.0` in containers and Kubernetes. |
| `GATEWAY_ACCOUNTS_TRUSTED_PROXIES` | `Gateway` | Empty | Comma-separated proxy IPs or CIDRs. Trust the built-in Nginx hop (`127.0.0.1/32`) and only the proxies that actually forward traffic to it. Each trusted hop must append its peer to `X-Forwarded-For`. Gateway reads the chain from the right and checks the first untrusted address against the key’s IP allowlist. |
| `GATEWAY_ACCOUNTS_SNAPSHOT_TTL`, `GATEWAY_ACCOUNTS_WEB_SESSION_TTL`, `GATEWAY_AFFINITY_CACHE_TTL` | `Gateway` | `30s` / `30s` / `5s` | Account snapshot cache, web session cache and sticky upstream affinity cache TTLs. |
| `GATEWAY_ACCOUNTS_REFRESH_INTERVAL`, `GATEWAY_DIAGNOSTIC_METADATA_TIMEOUT` | `Gateway` | Half the snapshot TTL (`15s` by default) / `5s` | The account snapshot refresh interval must be positive and shorter than the TTL. The second setting limits diagnostic metadata lookup time. |
| `GATEWAY_ROUTING_REFRESH_INTERVAL`, `CONTROL_CATALOG_REFRESH_INTERVAL`, `GATEWAY_MEDIA_BATCH_POLL_INTERVAL` | `Gateway` / `Protocol` | `5s` / `30s` / `10s` | Route status refresh, published catalog snapshot pull and async media/batch polling intervals. |
| `GATEWAY_PROVIDER_CONCURRENCY_POD_NAME`, `GATEWAY_CUSTOMER_CONCURRENCY_POD_NAME` | `Gateway` | `HOSTNAME` | Pod identity for distributed concurrency quota allocation. |
| `GATEWAY_PROVIDER_CONCURRENCY_REFRESH_INTERVAL`, `GATEWAY_PROVIDER_CONCURRENCY_TIMEOUT`, `GATEWAY_PROVIDER_CONCURRENCY_BUSY_BACKOFF` | `Gateway` | `1m` / `1s` / `1s` | Provider quota lease refresh, RPC timeout and busy backoff interval. |
| `PROTOCOL_MAX_NON_STREAM_RESPONSE_SIZE`, `PROTOCOL_BATCH_MAX_LINE_BYTES` | `Protocol` / `Gateway` | `8MB` / `8388608` (8 MiB) | Maximum buffered size for non-streaming upstream responses and max JSONL line bytes for offline Batch uploads. |
| `GATEWAY_CHAT_MODEL` | `Gateway` | Empty (all published models) | Set a public model ID to expose and route only that model on this Gateway. Useful for dedicated nodes and canary deployments. |
| `PROTOCOL_ALLOWED_HEADER_ENV` | `Protocol` | Empty | Comma-separated list of variables allowed in traditional custom outbound headers. [Chat rewrite](#outbound-policy) templates cannot read environment variables. For a custom OpenAI-compatible provider, configure a key header in the provider's authentication settings. It sends the managed or environment key directly. Keep that header out of templates. To use no authentication, clear both provider and endpoint keys. |
| `PROTOCOL_AZURE_` | Protocol or embedded Gateway | Reserved prefix | Configure the same `protocol.azure.identities` list on every execution instance. Each entry binds an exact public Azure resource `host` to an `alias`. Use `type: application` with `tenant-id`, `client-id` and `secret-env` for Entra. Use `type: managed` on Azure VMs, adding `client-id` for a user-assigned identity. Resource API keys need no identity entries. Clear provider and endpoint keys before selecting an identity. |
| `ZOOWAY_AZURE_SECRET_` | Protocol or embedded Gateway | Reserved prefix | Set an Entra application secret in a dedicated variable such as `ZOOWAY_AZURE_SECRET_INTERNAL` and put only its name in `secret-env`. Neither reserved prefix is available for ordinary upstream credentials or custom headers. Restart every execution instance after rotation. |

---

<a id="outbound-policy"></a>
## Outbound policies and chat rewrites

If a client sends Messages and a published conversion route sends OpenAI Chat to the provider, configure the **OpenAI Chat body**. The original request must still pass Messages validation. Native capability checks, Gemini `countTokens`, Batch and other non-chat APIs skip these rewrites.

1. Upgrade every node to v0.0.4. With `catalog` permission, open **Outbound policies**. Put shared rules in **Provider outbound defaults**. To try one route first, open **Effective endpoint settings**, edit the endpoint and expand **Chat rewrites**.
2. Under **Rewrite target**, choose a protocol's request body, **Request headers → provider** or **Response headers → client**. For each endpoint group, select **Inherit from provider**, **Custom** to replace the entire group, or **Off** to skip even future provider defaults.
3. Select **Add rule**. For Chat, use **Fill if missing** to set `temperature` to the number `0.3`, then **Cap output** at 2,048 tokens. A request with `temperature=0` and a limit of 128 keeps both values.
4. Confirm the provider accepts these parameters, check the affected routes and select **Save outbound settings**. After the catalog syncs, [send a regular chat request](quickstart-api.md#first-request) with an authorized test key. Check charges by gateway request ID and, if capture is enabled, inspect the outbound body. The test may incur charges. The static configuration export excludes chat rewrites.

| Protocol sent upstream | Body rule group | Limit used by `capOutput` |
| --- | --- | --- |
| OpenAI Chat | `openai-chat` | One cap for `max_tokens` and `max_completion_tokens` |
| OpenAI Responses | `openai-responses` | `max_output_tokens`, keeping `store=false` |
| Anthropic Messages | `anthropic-messages` | `max_tokens` |
| Google Gemini | `google-gemini` | `generationConfig.maxOutputTokens` |

**Processing order depends on the operation.** First, `delete` removes fields. The remaining input goes through the applicable protocol, prepaid and model checks. After built-in compatibility handling, `set` overwrites a value. `default` fills only absent or `null` values, preserving `0`, `false` and empty strings. Final checks enforce the output and funding limits. `capOutput` accepts only positive integers and can only reduce the limit. The original hold stays in place until settlement against actual usage.

**Protected fields** include the model, messages, system prompts, tools, streaming and usage switches, candidate count and reasoning budget. Attempts to rewrite them are rejected. Unlisted vendor extensions go upstream as configured. Check their cost before adding them and avoid parameters that trigger extra charges.

### Choose headers and dynamic values

- **Forward** matches full header names case-insensitively. Leave the source blank to keep the name, or specify an exact source to rename it. A request `User-Agent` can only keep its name. To forward a family, send `x-stainless-*` to the provider or return `x-ratelimit-*` to the client. Use a fixed prefix of at least three characters ending in a hyphen. Add a single `*` at the end. Prefix rules must keep the original names. A bare wildcard, overlaps and conflicts with configured headers are rejected.
- **Choose only information safe to share.** Authentication headers and aliases, cookies, hop-by-hop fields, internal identifiers and globally blocked headers are protected. Keep secrets and personal information out of rules. Each direction allows up to 32 expanded fields and 4,096 bytes including internal framing. Each value must contain 1–2,048 printable ASCII characters. Duplicate, invalid or oversized matching client headers prevent dispatch. Invalid optional response headers are skipped.
- **Set** a literal value, use a built-in generator or choose a text template. Sources include Unix seconds or milliseconds, UTC time, UUIDs, public model names, request IDs and attempt IDs. Unix time generators produce integers in the body. Header values are text. Use `${random_hex:16}` for 16 hexadecimal digits or `${time:Asia/Shanghai:yyyyMMddHHmmss}` for a local timestamp. Templates produce text and allow up to 16 placeholders. Nesting, expressions and environment variables are unsupported. Response headers cannot reference the internal attempt ID.
- **On failover**, the new route applies its rules to the original request. An attempt shares one timestamp and reuses IDs from the same generator. Each new attempt generates fresh values and keeps the gateway request ID. For both regular responses and SSE, only the successful route's selected headers reach the client. Use a separate name for a provider request ID. The gateway's `X-Request-Id` cannot be overwritten.

### Save the same rules with the management API

Read `GET /admin/v1/api/catalog/{kind}/{id}` first, using `providers` or `endpoints` for `kind`. Pass the returned `data.catalogRevision` as `{revision}` in `PUT /admin/v1/api/outbound/{kind}/{id}?expectedRevision={revision}`. If versions conflict, reload and review before saving again.

`PUT /admin/v1/api/outbound/*` updates only the top-level groups you supply. Sending `{}` preserves all groups. Sending `{"upstreamHeaders":{}}` clears only the fixed outbound headers at this level. It leaves header generators and chat rewrites intact.

When you include `rewrite`, send the complete object for this provider or endpoint. This example forwards SDK headers, adds a trace ID and returns selected upstream headers.

```json
{
  "rewrite": {
    "body": {
      "openai-chat": [
        {"op": "default", "path": "temperature", "value": 0.3},
        {"op": "capOutput", "path": "max_tokens", "value": 2048}
      ]
    },
    "requestHeaders": [
      {"name": "x-stainless-*"},
      {"name": "X-Client-Trace", "template": "req_${request_id}"}
    ],
    "responseHeaders": [
      {"name": "x-ratelimit-*"},
      {"name": "X-Upstream-Request-Id", "from": "X-Request-Id"}
    ]
  }
}
```

Omitting `rewrite` preserves the current configuration. Submit `{"rewrite":{}}` to clear all rewrites at this level. An endpoint inherits groups omitted inside `rewrite`. An empty array `[]` disables that group. The `rewrite` object allows up to 64 KiB and each group up to 32 rules. Write only scalar values in the body. Use dot-separated paths up to four levels deep, without array indexes, duplicates or a parent and child in the same group.

---

<a id="scale-out-storage"></a>
## Multi-replica billing with NFS and Kafka

Single-host and Kubernetes `StatefulSet` deployments use `local` by default. Stateless Kubernetes `Deployment` clusters can choose **shared NFS slots** or **Kafka**.

| Variable | Scope | Default / Values | Purpose |
| --- | --- | --- | --- |
| `ZOOWAY_STORAGE_MODE` | `All nodes` | `local` (`local` \| `nfs-slot` \| `mq`) | `local` writes to local disk and pushes over HTTP. `nfs-slot` uses shared NFS slots for recovery and pushes over HTTP. `mq` uses Kafka asynchronously and disables local JSONL files. |

### Shared NFS slot mode (`ZOOWAY_STORAGE_MODE=nfs-slot`)

| Variable | Scope | Default / Range | Purpose |
| --- | --- | --- | --- |
| `ZOOWAY_SLOT_SCOPE` | `Gateway` / `Protocol` | **Required in mode** | Cluster namespace scope (e.g. `east-prod`) separating clusters sharing an NFS mount. |
| `ZOOWAY_NFS_BILLING_DIR` | `Gateway` / `Protocol` | **Required in mode** | Mounted RWX NFS root directory inside the container, e.g. `/nfs/billing`. |
| `POD_UID` | `Gateway` / `Protocol` | **Required in mode** | Inject `metadata.uid` via the Kubernetes Downward API to identify each Pod. |
| `ZOOWAY_SLOT_COUNT` | `Control` | `128` (`1..1024`) | Number of assignable writer slots. |
| `ZOOWAY_SLOT_TTL`, `ZOOWAY_SLOT_GRACE`, `ZOOWAY_SLOT_RENEW_INTERVAL` | `Control` / `All nodes` | `20s` / `2m` / `5s` | Slot lease TTL, crashed-pod tail grace period and renewal interval. |
| `ZOOWAY_SLOT_AUDIT_INTERVAL`, `ZOOWAY_SLOT_ARCHIVE_RETENTION_DAYS` | `Control` | `5m` / `14` days | Tail-fragment audit sweep interval and `.retained` snapshot retention. |

### Kafka async bus mode (`ZOOWAY_STORAGE_MODE=mq`)

> [!WARNING]
> Keep `ZOOWAY_LOG_REPORT_MODE=push` when `mq` is enabled (`pull` is not compatible with `mq`).

| Variable | Scope | Default / Range | Purpose |
| --- | --- | --- | --- |
| `ZOOWAY_BILLING_MQ_PROVIDER` | `All nodes` | `kafka` | Message broker implementation ID. |
| `ZOOWAY_MQ_BROKERS` | `All nodes` | **Required in mode** | Kafka bootstrap servers, e.g. `billing-kafka:9092`. |
| `ZOOWAY_MQ_TOPIC`, `ZOOWAY_MQ_GROUP` | `All nodes` | **Required** / `llmgw-billing` | Billing topic and Control consumer group ID. |
| `ZOOWAY_MQ_OBSERVABILITY_TOPIC`, `ZOOWAY_MQ_OBSERVABILITY_GROUP` | `All nodes` | `<topic>.observability` / `<group>.observability` | Separate topic and consumer group for trace, inference and usage events. |
| `ZOOWAY_MQ_CONSUMERS`, `ZOOWAY_MQ_OBSERVABILITY_CONSUMERS` | `Control` | Auto by CPU / `1` | Control consumer concurrency for billing and observability topics. |
| `ZOOWAY_MQ_INFLIGHT`, `ZOOWAY_MQ_OBSERVABILITY_QUEUE_SIZE` | `Gateway` / `Protocol` | `8192` / `4096` | Unacknowledged billing in-flight cap and observation queue limit per producer JVM. |
| `ZOOWAY_MQ_TIMEOUT_MS`, `ZOOWAY_MQ_HEALTH_INTERVAL` | `All nodes` | `3000` / `3s` | Producer ack timeout (ms) and broker health check interval. |
| `ZOOWAY_MQ_POLL_RECORDS`, `ZOOWAY_MQ_FETCH_MIN_BYTES`, `ZOOWAY_MQ_FETCH_MAX_WAIT_MS` | `Control` | `2048` / `524288` / `200` | Consumer batch poll count, min fetch bytes and max fetch wait (ms). |
| `ZOOWAY_MQ_MAX_PENDING_PER_DAY`, `ZOOWAY_MQ_OUTBOX_RETENTION_DAYS` | `Control` | `1000000` / `14` days | Daily PG outbox fallback admission cap and outbox row retention. |
| `ZOOWAY_MQ_INIT_TOPIC`, `ZOOWAY_MQ_TOPIC_PARTITIONS`, `ZOOWAY_MQ_TOPIC_REPLICATION_FACTOR`, `ZOOWAY_MQ_TOPIC_RETENTION_MS` | `Control` | `false` / `12` / `1` / `604800000` | Optional auto-creation of topics with partition count, replication factor and retention (default 7 days). |
| `ZOOWAY_MQ_CLIENT_PROPERTIES`, `ZOOWAY_MQ_OBSERVABILITY_CLIENT_PROPERTIES` | `All nodes` | Empty | Optional path to a Kafka client `.properties` file for SASL/TLS auth. |

---

<a id="provider-env"></a>
## Upstream provider env fallbacks

> [!TIP]
> **Console-managed encrypted keys are recommended** (encrypted at rest via `ZOOWAY_CREDENTIAL_KEY` and rotatable without restarts). Use these `Protocol` env vars only when injecting provider credentials from external Secret Managers.

| Variable | Default / Values | Provider & purpose |
| --- | --- | --- |
| `DEEPSEEK_API_KEY`, `DEEPSEEK_BASE_URL`, `DEEPSEEK_ANTHROPIC_BASE_URL` | `https://api.deepseek.com` | DeepSeek official OpenAI & Anthropic endpoint key and base URLs. |
| `MOONSHOT_API_KEY`, `KIMI_BASE_URL` | `https://api.moonshot.cn` | Moonshot Kimi API key and base URL. |
| `DASHSCOPE_API_KEY`, `DASHSCOPE_WORKSPACE_ID`, `BAILIAN_BASE_URL`, `BAILIAN_ENABLED` | `BAILIAN_ENABLED=true` | Alibaba Bailian / DashScope key, workspace ID and toggle. |
| `ARK_API_KEY`, `ARK_BASE_URL`, `ARK_ENABLED` | `https://ark.cn-beijing.volces.com` / `true` | Volcengine Ark (Doubao) key, base URL and toggle. |
| `OPENROUTER_API_KEY`, `OPENROUTER_BASE_URL` | `https://openrouter.ai/api/v1` | OpenRouter key and base URL. |
| `AWS_BEARER_TOKEN_BEDROCK`, `BEDROCK_BASE_URL` | `https://bedrock-runtime.us-east-1.amazonaws.com/openai/v1` | Amazon Bedrock bearer token and regional endpoint. |
| `BEDROCK_CHAT_AUTH`, `BEDROCK_CONVERSE_AUTH` | `bearer` / `aws-sigv4` (`bearer` \| `aws-sigv4`) | Auth scheme for Bedrock OpenAI-chat and Converse APIs. |
| `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, `AWS_SESSION_TOKEN`, `AWS_REGION` | Empty | AWS credentials and region for Bedrock SigV4 signing. |
| `VERTEX_API_KEY`, `VERTEX_BASE_URL`, `VERTEX_AUTH` | `google-key` (`google-key` \| `google-adc`) | Google Vertex AI API key, base URL and auth mode. |
| `GOOGLE_CLOUD_PROJECT`, `GOOGLE_CLOUD_LOCATION`, `GOOGLE_APPLICATION_CREDENTIALS`, `GOOGLE_CLOUD_QUOTA_PROJECT` | Empty | Vertex AI ADC (service account JSON) project, region and credential path. |

---

<a id="performance-and-jvm"></a>
## Performance, HTTP pools & JVM tuning

| Variable | Scope | Default / Values | Purpose |
| --- | --- | --- | --- |
| `ZOOWAY_DEFAULT_HEAP` | `Compose` / entrypoint | `1536m` (B co-located) / `2560m` (A external PG & C microservices) | Set a fixed heap with equal `-Xms` and `-Xmx`. Explicit heap flags in `ZOOWAY_JVM_OPTS` or `JAVA_TOOL_OPTIONS` take precedence. |
| `ZOOWAY_JVM_OPTS` | `Compose` / entrypoint | G1GC, CompactObjectHeaders, `G1HeapRegionSize=4m`, AOT and a fixed heap | Passing only `-Xms` or `-Xmx` lets the JVM size the other. Another GC, explicit AOT flags or legacy CDS options (`-Xshare:*`, `-XX:SharedArchiveFile`, `-XX:ArchiveClassesAtExit`, `-XX:DumpLoadedClassList`, `-XX:SharedClassListFile`) disable the bundled AOT defaults. |
| `ZOOWAY_GATEWAY_JVM_OPTS`, `ZOOWAY_PROTOCOL_JVM_OPTS`, `ZOOWAY_CONTROL_JVM_OPTS` | `Compose` cluster | Inherits `ZOOWAY_JVM_OPTS` | Per-service JVM flag overrides in microservice mode. |
| `JAVA_TOOL_OPTIONS` | `All nodes` | Empty | Standard JVM options for agents and diagnostics. The entrypoint checks the same heap, GC and CDS/AOT flags here. |
| `SPRING_REACTOR_CONTEXT_PROPAGATION` | `Gateway` / `Protocol` | `auto` (`auto` \| `limited`) | `auto` propagates MDC and tracing across reactive operators. For pure forwarding, benchmark `limited` on your own workload. |
| `SERVER_TOMCAT_THREADS_MAX` | `Control` | Spring Boot default `200` | Max Tomcat worker threads on Control. |
| `ZOOWAY_HTTP_LISTEN_BACKLOG` | `Gateway` / `Protocol` | `8192` | Netty TCP `SO_BACKLOG` listen queue size. |
| `ZOOWAY_HTTP_PROVIDER_MAX_CONNECTIONS`, `ZOOWAY_HTTP_PROVIDER_MAX_PENDING`, `ZOOWAY_HTTP_PROVIDER_ACQUIRE_TIMEOUT`, `ZOOWAY_HTTP_PROVIDER_MAX_IDLE` | `Protocol` | `6144` / `2048` / `3s` / `60s` | Outbound Netty HTTP pool toward upstream providers. |
| `ZOOWAY_HTTP_INTERNAL_MAX_CONNECTIONS`, `ZOOWAY_HTTP_INTERNAL_MAX_PENDING`, `ZOOWAY_HTTP_INTERNAL_ACQUIRE_TIMEOUT`, `ZOOWAY_HTTP_INTERNAL_MAX_IDLE` | `Gateway` | `6144` / `2048` / `3s` / `60s` | Internal Netty HTTP pool from Gateway to standalone Protocol. |
| `ZOOWAY_HTTP_CONTROL_MAX_CONNECTIONS`, `ZOOWAY_HTTP_CONTROL_MAX_PENDING`, `ZOOWAY_HTTP_CONTROL_ACQUIRE_TIMEOUT`, `ZOOWAY_HTTP_CONTROL_MAX_IDLE` | `Gateway` / `Protocol` | `128` / `512` / `500ms` / `60s` | Control catalog & reporting HTTP pool. |
| `ZOOWAY_HTTP_WALLET_MAX_CONNECTIONS`, `ZOOWAY_HTTP_WALLET_MAX_PENDING`, `ZOOWAY_HTTP_WALLET_ACQUIRE_TIMEOUT`, `ZOOWAY_HTTP_WALLET_MAX_IDLE` | `Gateway` / `Protocol` | `8` / `32` / `200ms` / `60s` | Isolated HTTP pool dedicated to live wallet reservations. |
| `ZOOWAY_IO_URING_ACCEPT_MULTISHOT`, `ZOOWAY_IO_URING_CQ_SIZE`, `ZOOWAY_IO_URING_WORKERS` | `Gateway` / `Protocol` | `false` / `16384` / `max(2, CPU)` | Low-level Netty `io_uring` tuning on Linux kernels supporting `io_uring`. |

---

<a id="env-recipes"></a>
## Common `.env` recipes

<a id="recipe-enterprise-host"></a>
### Recipe A1 · Enterprise self-hosted · Single host / bare-metal (external PG / RDS, no body capture, 2560m heap)

Keep the existing external database password and site secrets. When launching with `java -jar` directly, add `-Xms2560m -Xmx2560m` before `-jar`. Only the image entrypoint reads `ZOOWAY_DEFAULT_HEAP`.

```dotenv
TZ=Asia/Shanghai
ZOOWAY_SITE_NAME='Acme AI Gateway'
CONTROL_ACCOUNTS_JDBC_URL=jdbc:postgresql://your-rds-host:5432/zooway
CONTROL_ACCOUNTS_DB_USER=zooway
CONTROL_INFERENCE_CAPTURE=none
ZOOWAY_DEFAULT_HEAP=2560m
```

<a id="recipe-enterprise-k8s"></a>
### Recipe A2 · Enterprise self-hosted · Kubernetes stateless replicas (external PG + shared NFS slots)

Mount the same RWX NFS volume (for example `/nfs/billing`) on all Kubernetes `Deployment` replicas. Set `ZOOWAY_STORAGE_MODE=nfs-slot` so healthy Pods can recover unacknowledged billing records from a failed Pod. Inject database passwords and keys through Kubernetes Secrets.

```dotenv
TZ=Asia/Shanghai
ZOOWAY_SITE_NAME='Acme AI Gateway'
CONTROL_ACCOUNTS_JDBC_URL=jdbc:postgresql://your-rds-host:5432/zooway
CONTROL_ACCOUNTS_DB_USER=zooway
CONTROL_INFERENCE_CAPTURE=none
ZOOWAY_STORAGE_MODE=nfs-slot
ZOOWAY_SLOT_SCOPE=prod-k8s
ZOOWAY_NFS_BILLING_DIR=/nfs/billing
ZOOWAY_DEFAULT_HEAP=2560m
```

Add this entry to `env` on each billing writer as shown in the [Deployment example](../deploy/nfs-deployment/kubernetes.yaml). Each Pod needs its own `POD_UID` at startup. Keep it out of shared configuration.

```yaml
- name: POD_UID
  valueFrom:
    fieldRef:
      fieldPath: metadata.uid
```

<a id="recipe-commercial"></a>
### Recipe B · Commercial API operator (reverse proxy, email signup, per-request holds)

Keep these billing defaults for commercial traffic. Before switching to leases, check the [eligibility rules and per-Pod limits](#billing-and-media). Replace `192.0.2.10/32` below with the address of your outer proxy. Omit that entry if there is no outer proxy.

```dotenv
TZ=Asia/Shanghai
ZOOWAY_SITE_NAME='MyAI Hub'
ZOOWAY_PG_DATA=/data/zooway-pg
CONTROL_BILLING_MODE=full
CONTROL_PREPAID_RESERVE_MODE=strict
CONTROL_INFERENCE_RETENTION=7d
CONTROL_SIGNUP_SMTP_HOST=smtp.example.com
CONTROL_SIGNUP_SMTP_PORT=465
CONTROL_SIGNUP_SMTP_SECURITY=tls
CONTROL_SIGNUP_SMTP_FROM=noreply@example.com
CONTROL_SIGNUP_SMTP_USERNAME=noreply@example.com
CONTROL_SIGNUP_SMTP_PASSWORD=your-smtp-app-password
GATEWAY_ACCOUNTS_TRUSTED_PROXIES=127.0.0.1/32,192.0.2.10/32
```

<a id="recipe-observability"></a>
### Recipe C · Elasticsearch + Prometheus observability

Use reachable Elasticsearch and Prometheus instances. For standalone Compose, the [monitoring overlay](../deploy/monitoring/compose.yaml) passes `ZOOWAY_METRICS_TOKEN` to the app. A `.env` entry alone has no effect with the base file.

```dotenv
CONTROL_OBSERVABILITY_MODE=elk-prometheus
CONTROL_ELASTICSEARCH_URL=http://elasticsearch:9200
CONTROL_ELASTICSEARCH_API_KEY=your-es-api-key
CONTROL_PROMETHEUS_URL=http://prometheus:9090
ZOOWAY_METRICS_TOKEN=replace-with-a-random-32-char-metrics-token
```

[Deployment Guide](deployment.md) · [First API Call](quickstart-api.md) · [Capacity Benchmarks](benchmarks.md) · [Security Policy](../SECURITY.md)
