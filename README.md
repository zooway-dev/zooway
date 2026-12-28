<div align="center">
  <p>
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="assets/zooway-wordmark-dark.svg">
      <img src="assets/zooway-wordmark.svg" width="233" height="48" alt="Zooway">
    </picture>
  </p>
  <p><strong>Self-hosted AI gateway for internal teams and paid APIs</strong></p>
  <p><a href="docs/benchmarks.md">Chat SSE targets passed in testing</a> · 13,250 TPS forwarding · 3,300 TPS with prepaid leases and PostgreSQL billing</p>
  <p>
    <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache_2.0-1E4B7A.svg" alt="Apache-2.0"></a>
    <img src="https://img.shields.io/badge/JVM-Kotlin_%2F_JDK_21+-3474AD.svg" alt="Kotlin / JDK 21+">
    <img src="https://img.shields.io/badge/UI-Vue_3-132A4A.svg" alt="Vue 3">
    <img src="https://img.shields.io/badge/Ledger-PostgreSQL_15-475569.svg" alt="PostgreSQL 15">
  </p>
  <p>
    <a href="https://github.com/zooway-dev/zooway/actions/workflows/backend-boundaries.yml?query=branch%3Amain"><img src="https://github.com/zooway-dev/zooway/actions/workflows/backend-boundaries.yml/badge.svg?branch=main" alt="Backend CI on main"></a>
    <a href="https://github.com/zooway-dev/zooway/actions/workflows/frontend-ci.yml?query=branch%3Amain"><img src="https://github.com/zooway-dev/zooway/actions/workflows/frontend-ci.yml/badge.svg?branch=main" alt="Frontend CI on main"></a>
    <a href="https://github.com/zooway-dev/zooway/releases/latest"><img src="https://img.shields.io/github/v/release/zooway-dev/zooway" alt="Latest release"></a>
  </p>
  <p>
    <a href="https://zooway-dev.github.io/zooway/"><strong>Online handbook</strong></a> ·
    <a href="https://zooway-dev.github.io/zooway/demo/portal/"><strong>Tenant portal demo</strong></a> ·
    <a href="https://zooway-dev.github.io/zooway/demo/control/"><strong>Admin console demo</strong></a>
  </p>
  <p>
    <a href="docs/README.md">Guides</a> ·
    <a href="docs/deployment.md">Deploy</a> ·
    <a href="docs/upgrade.md">Upgrade</a> ·
    <a href="docs/configuration.md">Configuration</a> ·
    <a href="docs/quickstart-api.md">API Quickstart</a> ·
    <a href="docs/benchmarks.md">Benchmarks</a> ·
    <a href="docs/roadmap.md">Roadmap</a> ·
    <a href="README.zh-CN.md">简体中文</a>
  </p>
</div>

## Why Zooway?

Give clients a stable model name while you manage providers, access and prices in one place. With chat failover enabled, a request can move to another eligible upstream before the response starts. Operators can compare each attempt's purchase cost with the single customer charge for the delivered reply. Missing usage stays open for review.

| Who uses the gateway? | What to verify |
| --- | --- |
| [Employees](docs/deployment.md#operator-internal) | Preview directory changes before a manual sync. Grant a department access and check usage and upstream costs without asking employees to top up. |
| [Paying individuals](docs/deployment.md#operator-b2c) | Check readiness for orders, match a real payment to wallet credit and verify the first request debit. Open affected orders and bills from the dashboard. |
| [Contract customers](docs/deployment.md#operator-b2b) | Check for missing purchase rates by billing item on primary and backup routes. Compare old and new credit limits and look up payments by their original reference. |

The [portal demo](https://zooway-dev.github.io/zooway/demo/portal/) and [admin demo](https://zooway-dev.github.io/zooway/demo/control/) run with sample data in your browser. Use your own deployment for real requests. Keep credentials out of demos.

## Quick start

> [!IMPORTANT]
> This guide covers **v0.0.4**. The installer defaults to the latest published image. Check [Releases](https://github.com/zooway-dev/zooway/releases) for the tag that matches your deployment or [build from source](#build-from-source) to try this checkout in isolation.
>
> **Already running Zooway?** From v0.0.3, replace the application images. The database stays at V2 with no migration. From v0.0.2, the upgrade still applies V2. Follow [Upgrade & rollback](docs/upgrade.md) to drain traffic and back up PostgreSQL, `.env` and persistent data. Keep the original credentials.

### Install a new site with Docker

On Linux or macOS, use Docker Engine 25.0+ and Compose v2.20.2+. Official images target `linux/amd64`. On ARM64, including Apple Silicon, confirm Docker can emulate that architecture.

```bash
curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | bash
```

The default installation uses `~/.zooway`, a separate PostgreSQL 15 container and a persistent Docker volume. Use the [deployment guide](docs/deployment.md#quick-install) for Windows, manual installation, host storage, external PostgreSQL or three services.

The addresses below work on the Docker host. Before inviting remote users, configure [HTTPS access](docs/deployment.md#branding-and-config) and share the site's public portal address.

### Get a reply and give a member access

1. **Admin console** — Open `http://127.0.0.1:8080/control/` and choose [Initial setup](docs/deployment.md#first-time-setup). Read the setup token in a private terminal using the installer's instructions. Set your admin password and choose **Complete setup** to sign in.
2. **Provider test** — In the [setup wizard](docs/deployment.md#quick-upstream), choose a provider and chat model. Fetching the model list sends no chat. **Send test message** makes a single optional call at the site's expense. On a new site this works before publication. A site upgraded from v0.0.2 needs a published model and an explicit grant to the diagnostic team first.
3. **Publication** — Choose your audience and select **Go to workspace**. Resume from the dashboard or open **Model publishing → Quick connect**. [Preview and confirm publication](docs/deployment.md#publish-and-deliver) for the public name and protocols you want to offer. New listings are hidden from guests by default.
4. **Member access** — Check prices and grant the team access separately. For departments and customer teams, choose **Member instructions → Copy instructions**. Verify the portal URL, team, public name and protocol before sharing. Keep the provider key private.
5. **Tenant portal** — Sign in at `http://127.0.0.1:8080/portal/` as a member of that team. For the first admin's linked account, use **Go to portal** in the admin header to set a separate portal password when prompted. Add that account to the team if needed.

In **Dashboard → Overview → Quick start**, confirm your team, model and protocol. Check the price for a paid team. Select **Try in Playground** to send a message without a personal key. For an app or SDK, choose [Set up my client](docs/quickstart-api.md#personal-key) and use your personal key for this team.

### Make your first API call

The example uses the OpenAI Python SDK (`python3 -m pip install -U openai`) with a local Chat endpoint. Enter the exact authorized public name and paste your personal key at the hidden prompt. For a remote site, verify the HTTPS base URL in the portal first. **A live request can incur charges.**

```python
from getpass import getpass
from openai import OpenAI

model = input("Public Chat model name: ")
client = OpenAI(
    base_url="http://127.0.0.1:8080/gateway/v1",
    api_key=getpass("Personal API key: "),
    max_retries=0,
)
response = client.chat.completions.with_raw_response.create(
    model=model,
    messages=[{"role": "user", "content": "Reply OK"}],
    max_tokens=128,
)
print(response.headers.get("X-Request-Id"))
print(response.parse().choices[0].message.content)
```

On success, the script prints the request ID (`X-Request-Id`) followed by the model's reply. Paste the first line into **Your request ID** in the portal to [verify usage or charges](docs/quickstart-api.md#first-bill). If a request times out, look it up before retrying. The [API guide](docs/quickstart-api.md#check-access) also covers the free model list check, curl, Responses, Messages and Gemini.

---

<p align="center">
  <a href="assets/portal-models-en.png">
    <img src="assets/portal-models-en.png" alt="Zooway tenant portal model catalog with vendor filters, context windows and sample prices" width="100%">
  </a>
</p>

## Protocols & providers

Availability depends on the published model, its routes, the team's grants and the key's restrictions.

| Area | Coverage |
| --- | --- |
| Chat | OpenAI Chat Completions and Responses, Anthropic Messages, Google Gemini. JSON and streaming responses on supported routes. |
| [Outbound policies](docs/configuration.md#outbound-policy) | Set request fields and tighten output caps by upstream protocol. Forward headers by exact name or restricted prefix, such as `x-stainless-*` for requests and `x-ratelimit-*` for responses. Use built-in generators for timestamps and IDs. |
| Other APIs | Embeddings, reranking, speech synthesis and transcription, image and video generation, realtime voice over WebSocket and offline Batch. Supported providers and billing units vary by task. |
| Providers | OpenAI, Anthropic, Google Gemini, Amazon Bedrock, Google Vertex AI, Azure OpenAI, Microsoft Foundry and OpenRouter. |
| Additional routes | Alibaba Bailian, Volcengine Ark, DeepSeek, Moonshot Kimi, Zhipu Z.AI and compatible endpoints such as vLLM or SGLang. |
| Routing | Multiple upstreams per public name, optional business pools and [per-key routing controls](docs/quickstart-api.md#routing). Conversion requires a published route and approval by both team and key. Cross-model failover requires explicit approval and supports eligible stateless native text calls. |

## Capacity benchmarks

A Linux benchmark on 2026-12-17 used a local simulated provider returning a 501-byte Chat SSE body. Each JVM and PostgreSQL had separate limits of **2 physical cores and 4 GiB**. All-in-one used one JVM and microservices used three. Each **120-second** window measured a target request rate. Forwarding disabled billing and diagnostics. Live billing used **`leased` prepaid reservations** and full diagnostics. Measure the default `strict` mode separately.

| Topology | Mode | Context\* | Pass target TPS | Fail target TPS | SSE P95/P99 ms | Highlights |
| --- | --- | --- | ---: | ---: | ---: | --- |
| All-in-one | Forwarding | `limited` | 11,250 | 11,500 | 82.2 / 125.4 | Single 2-core JVM |
| **Microservices** | **Forwarding** | `limited` | **13,250** | 13,500 | **140.6 / 439.9** | **Highest passing target** |
| All-in-one | Forwarding | `auto` | 9,000 | 9,250 | 174.5 / 256.3 | Auto log context |
| Microservices | Forwarding | `auto` | 10,750 | 11,000 | 149.5 / 286.1 | Auto context · 0 Full GC |
| All-in-one | Live billing | `auto` | 2,700 | 2,800 | 80.8 / 205.5 | 324,000 reconciled |
| **Microservices** | **Live billing** | `auto` | **3,300** | 3,400 | **10.8 / 35.8** | **396,000 reconciled** |

The two highest passing live billing windows reconciled **720,000 requests** individually in PostgreSQL. At a 3,300 TPS target the three-service deployment settled about 3,199 requests per second over the final 80 seconds. At 3,400 TPS every stream completed, but settlement fell behind. These historical results exclude model inference, public network latency and TLS. See [Capacity benchmarks](docs/benchmarks.md) for the test conditions, pass criteria and reproduction steps.

<details>
<summary><strong>* Context propagation</strong></summary>

`SPRING_REACTOR_CONTEXT_PROPAGATION=auto` is the default. It carries logging and tracing context across reactive operators. With `limited`, some logs lose automatic context fields. Explicit request and billing identifiers are preserved.

</details>

Separate tests cover [Messages → Chat latency at 500 requests/s](docs/benchmarks.md#messages-chat) and [memory allocated per request build and log upload](docs/benchmarks.md#allocations). Neither test measures peak throughput.

## Interface preview

The portal and admin console share Zooway’s blue theme and place labels above inputs in dialogs and multi-column forms. Admins can change route order and weights in a right-hand drawer. Both interfaces support English and Simplified Chinese before sign-in. Select a screenshot to enlarge it. Teams, prices and usage are examples.

<table>
  <tr>
    <th width="50%">Model detail · Endpoint aliases &amp; pricing</th>
    <th width="50%">Cost &amp; margin analytics</th>
  </tr>
  <tr>
    <td><a href="assets/portal-model-detail-en.png"><img src="assets/portal-model-detail-en.png" width="400" alt="Kimi K3 with the bailian/kimi-k3 alias, three native protocols and sample CNY prices"></a></td>
    <td><a href="assets/control-cost-analytics-en.png"><img src="assets/control-cost-analytics-en.png" width="400" alt="Revenue, purchase cost and gross profit analytics"></a></td>
  </tr>
  <tr>
    <th width="50%">All bills · Request details</th>
    <th width="50%">Storage &amp; partition maintenance</th>
  </tr>
  <tr>
    <td><a href="assets/control-billing-requests-en.png"><img src="assets/control-billing-requests-en.png" width="400" alt="Request IDs, public model names, billing status and amounts due"></a></td>
    <td><a href="assets/control-cluster-storage-en.png"><img src="assets/control-cluster-storage-en.png" width="400" alt="PostgreSQL daily partitions and retention cleanup"></a></td>
  </tr>
</table>

## Architecture

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/architecture-en-dark.svg">
    <img src="assets/architecture-en.svg" alt="Zooway architecture with Gateway, Protocol, Control, PostgreSQL 15, and optional Kafka, Elasticsearch and Prometheus" width="100%">
  </picture>
</p>

Gateway authenticates clients and selects a route. Protocol calls the upstream and measures usage. Control manages access, pricing and the PostgreSQL ledger. Run the three together in one JVM or [deploy them separately](docs/deployment.md#scale-out).

With full billing, nodes write billing records to local disk by default and send them directly to Control. Optional integrations include NFS for shared billing storage, Kafka for event delivery, Elasticsearch for search and archives, and Prometheus for metrics. Review [capture and retention](docs/deployment.md#branding-and-config) before handling sensitive data. The default policy keeps request bodies and assembled replies for 30 days.

<a id="build-from-source"></a>
### Build a local preview from source

To preview this checkout in an isolated test environment, use a clean deployment directory, a new Compose project name and fresh volumes. Make sure port 8080 is available. With Docker and Compose installed, run from the repository root.

```bash
cd deploy/standalone
bash init-env.sh
docker compose -p zooway-preview -f compose.yaml -f compose.build.yaml up -d --build --wait
```

For initial setup, stay in that directory and run `docker compose -p zooway-preview -f compose.yaml exec -T app printenv CONTROL_ACCOUNTS_ADMIN_TOKEN` in a private terminal. Keep using the same Compose project name.

<details>
<summary><strong>Build and test individual applications · JDK 21 · Node.js 20.19+ / 22.12+ · Python 3</strong></summary>

```bash
# From the repository root, build and test all backend modules
./mvnw -Dmaven.build.cache.enabled=false clean package

# Single module and dependencies (use .\mvnw.cmd on Windows)
./mvnw -pl gateway -am clean package
./mvnw -pl control -am clean package
./mvnw -pl protocol -am clean package
./mvnw -pl common -am clean package

# Test and build both Vue 3 frontends
(cd portal-fe && npm ci && node --test test/*.test.mjs ../tests/ui_i18n_test.mjs && npm run build)
(cd control-fe && npm ci && node --test test/*.test.mjs ../tests/ui_i18n_test.mjs && npm run build)
```

For Control integration tests, configure a **dedicated test environment** with `CONTROL_TEST_JDBC_URL`, `CONTROL_TEST_DB_USER`, `CONTROL_TEST_DB_PASSWORD`, `CONTROL_TEST_ELASTICSEARCH_URL` and `CONTROL_TEST_REPACK_BIN` as applicable. Tests can be skipped when these dependencies are unavailable. See [Test commands](tests/README.md#quick-commands).

With Gateway on port 8080, use `npm --prefix portal-fe run dev` for the portal on 5173 and `npm --prefix control-fe run dev` for the admin console on 5174.

</details>

## Support & contact

- [GitHub Issues](https://github.com/zooway-dev/zooway/issues) for bugs and feature requests · [GitHub Discussions](https://github.com/zooway-dev/zooway/discussions) for design questions
- [Report vulnerabilities privately](SECURITY.md)
- [Contact the maintainers](mailto:roamingchou@gmail.com) about private deployments, custom providers and architecture consulting
- Friend link: [LINUX DO](https://linux.do/)

Licensed under [Apache-2.0](LICENSE).
