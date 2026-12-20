<div align="center">
  <p>
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="assets/zooway-wordmark-dark.svg">
      <img src="assets/zooway-wordmark.svg" width="233" height="48" alt="Zooway">
    </picture>
  </p>
  <p><strong>High-performance, audited AI gateway:</strong> 13,250 TPS SSE &amp; 3,300 TPS live PostgreSQL billing on 2-core JVMs.</p>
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
    <a href="docs/configuration.md">Env Vars</a> ·
    <a href="docs/quickstart-api.md">API Quickstart</a> ·
    <a href="docs/benchmarks.md">Benchmarks</a> ·
    <a href="docs/roadmap.md">Roadmap</a> ·
    <a href="README.zh-CN.md">简体中文</a>
  </p>
</div>

## Why Zooway?

We refuse to benchmark an empty proxy with no billing and pretend it reflects production throughput. Zooway publishes real benchmark numbers with live, penny-accurate accounting under the same production bar: run all-in-one on a single node or scale out as distributed microservices, settle cleanly even on client disconnects, and keep every upstream failover cost traceable.

**Beyond plain text proxies, Zooway natively supports image, async video and bidirectional realtime voice WebSocket metering with full financial reconciliation, ready out of the box for AI short-drama and voice apps.** Multi-tenant portal, white-labeling, profit analytics, operator console and cluster scale-out, capabilities other gateways typically gate behind paid enterprise plans, are all open-sourced together.

## Quick start

### Quick launch with Docker

> **Image architecture** — Official Zooway images currently target `linux/amd64` (x86-64) only. On Apple Silicon Macs and other ARM64 hosts, check that Docker can emulate `linux/amd64` containers or use an x86-64 host.

Run this command on Linux or macOS with Docker Engine 25.0+ and Compose v2.20.2+. The installer checks both versions and starts Zooway with PostgreSQL 15.

```bash
curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | bash
```

PostgreSQL 15 data is stored in a persistent Docker volume by default and survives container upgrades or rebuilds. To mount a dedicated host disk path instead, set `ZOOWAY_PG_DATA=/data/zooway-pg` before running. Microservices cluster, Windows, white-labeling and manual install are covered in the [Deployment Guide](docs/deployment.md#quick-install).

- **Operator Console**: `http://127.0.0.1:8080/control/`, follow the [First-Time Setup & Provider Keys Guide](docs/deployment.md#first-time-setup) for admin setup, upstream keys and team grants
- **Tenant Portal**: `http://127.0.0.1:8080/portal/`, model catalog, API keys and Playground
- **API Endpoint**: `http://127.0.0.1:8080/gateway/v1`, drop-in for standard SDKs, see [API Quickstart](docs/quickstart-api.md) for Anthropic, Responses and Gemini

### Make your first API call

```python
from openai import OpenAI

client = OpenAI(
    base_url="http://127.0.0.1:8080/gateway/v1",
    api_key="sk-your-team-key",
)

resp = client.chat.completions.create(
    model="deepseek-flash",  # replace with any model enabled on your key
    messages=[{"role": "user", "content": "Reply OK"}],
)
print(resp.choices[0].message.content)
```

<details>
<summary><strong>Or verify directly with <code>curl</code></strong></summary>

```bash
curl http://127.0.0.1:8080/gateway/v1/chat/completions \
  -H "Authorization: Bearer sk-your-team-key" \
  -H "Content-Type: application/json" \
  -d '{"model":"deepseek-flash","messages":[{"role":"user","content":"Reply OK"}]}'
```

</details>

---

<p align="center">
  <a href="assets/portal-models-en.png">
    <img src="assets/portal-models-en.png" alt="Zooway tenant portal model plaza with vendor filters, protocol badges and sample prices" width="100%">
  </a>
</p>

## Protocols & providers

| Layer | Coverage |
| --- | --- |
| **Client APIs** | OpenAI Chat / Responses · Anthropic Messages · Google Gemini · Embeddings / Rerank · Image & Video · Realtime Voice WebSocket · Offline Batch |
| **Global** | OpenAI · Anthropic Claude · Google Gemini · Amazon Bedrock SigV4/Converse · Google Vertex AI ADC · OpenRouter |
| **China & custom** | Alibaba Bailian · Volcengine Ark · DeepSeek · Moonshot Kimi · Zhipu Z.AI · any compatible upstream such as vLLM or SGLang |
| **Routing** | Native pass-through by default, opt-in cross-protocol conversion, multi-upstream failover and `bedrock/claude-opus-5.5` aliases; 52 built-in model & multimodal billing templates |

## Capacity benchmarks

All runs below are real native-Linux tests: **2 vCPUs max per service**, **120 s** sustained end-to-end Chat SSE per tier, reporting both the highest passing tier and the adjacent failing tier.

| Topology | Mode | Context\* | Pass TPS | Fail TPS | P95/P99 ms | Highlights |
| --- | --- | --- | ---: | ---: | ---: | --- |
| All-in-one | Forwarding | `limited` | 11,250 | 11,500 | 82.2 / 125.4 | Single 2-core JVM |
| **Microservices** | **Forwarding** | `limited` | **13,250** | 13,500 | **140.6 / 439.9** | **Peak forwarding** |
| All-in-one | Forwarding | `auto` | 9,000 | 9,250 | 174.5 / 256.3 | Auto log context |
| Microservices | Forwarding | `auto` | 10,750 | 11,000 | 149.5 / 286.1 | Auto context · 0 Full GC |
| All-in-one | Live billing | `auto` | 2,700 | 2,800 | 80.8 / 205.5 | Live PG wallet |
| **Microservices** | **Live billing** | `auto` | **3,300** | 3,400 | **10.8 / 35.8** | **Peak billing · 0 loss** |

Across the two live billing tiers, **720,000 requests** were reconciled individually in PostgreSQL with **0 lost records, 0 deadlocks and 0 Full GCs**. Full hardware specs, settlement TPS, JFR allocation comparisons and runnable scripts are in [Capacity benchmarks](docs/benchmarks.md).

<details>
<summary><strong>* Benchmark methodology &amp; context note</strong></summary>

`Context` maps to `SPRING_REACTOR_CONTEXT_PROPAGATION`:

- **`auto` (default)**: propagates MDC and tracing context automatically across reactive operators, recommended for full tracing and live billing.
- **`limited`**: skips global operator wrapping for higher pure-forwarding throughput without affecting explicit business request IDs or billing records.

</details>

## Interface preview

Both consoles follow your browser language. Use the language switch in the upper right, even before signing in. The screenshots show the v0.0.2 development build with sample teams, prices and usage.

<table>
  <tr>
    <th width="50%">Model detail · Aliases &amp; pricing</th>
    <th width="50%">Cost &amp; margin analytics</th>
  </tr>
  <tr>
    <td><a href="assets/portal-model-detail-en.png"><img src="assets/portal-model-detail-en.png" width="400" alt="Model detail with channel aliases and pricing"></a></td>
    <td><a href="assets/control-cost-analytics-en.png"><img src="assets/control-cost-analytics-en.png" width="400" alt="Revenue, purchase cost and gross profit analytics"></a></td>
  </tr>
  <tr>
    <th width="50%">Billing ledger &amp; top-up operations</th>
    <th width="50%">Storage &amp; partition maintenance</th>
  </tr>
  <tr>
    <td><a href="assets/control-billing-requests-en.png"><img src="assets/control-billing-requests-en.png" width="400" alt="Per-request billing, async tasks and recharge"></a></td>
    <td><a href="assets/control-cluster-storage-en.png"><img src="assets/control-cluster-storage-en.png" width="400" alt="PostgreSQL daily partitions and retention cleanup"></a></td>
  </tr>
</table>

## Architecture

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/architecture-en-dark.svg">
    <img src="assets/architecture-en.svg" alt="Zooway architecture: Gateway, Protocol, Control, PostgreSQL 15, and optional Kafka, Elasticsearch and Prometheus" width="100%">
  </picture>
</p>

- **All-in-one to microservices & observability**: Core startup requires only **PostgreSQL 15** in a single container; scale out into independent Gateway, Protocol and Control microservices as load grows. Billing defaults to local-disk spool with direct HTTP push, supports optional shared NFS slots for stateless Kubernetes Pod crash recovery, and plugs into optional **Kafka** for async event decoupling, **Elasticsearch** for full-text search and media archives, and **Prometheus** for metrics.
- **Engineering guardrails**: All four backend modules `common`, `gateway`, `protocol` and `control` enforce **0 circular dependencies**, compile with **0 Kotlin compiler warnings**, and are backed by **821** automated tests against real PostgreSQL and Elasticsearch.
- **JFR allocation tuning**: Optimizing hot-path log context propagation removed **46.41 GB** from the legacy MDC path (**46.32 GB** net allocation reduction per 120 s run at 10,250 TPS) and cut cumulative GC pauses by **69%**, down from `6,990 ms` to `2,147 ms`. See [Capacity benchmarks](docs/benchmarks.md).

<details>
<summary><strong>Build and test from source · JDK 21 · Node.js 20.19+ / 22.12+ · Python 3</strong></summary>

```bash
# Full backend build and unit tests without local build cache
./mvnw -Dmaven.build.cache.enabled=false clean package

# Single module + dependencies; on Windows use .\mvnw.cmd
./mvnw -pl gateway -am clean package
./mvnw -pl control -am clean package
./mvnw -pl protocol -am clean package
./mvnw -pl common -am clean package

# Both Vue 3 frontends: unit tests + production builds
(cd portal-fe && npm ci && node --test test/*.test.mjs && npm run build)
(cd control-fe && npm ci && node --test test/*.test.mjs && npm run build)

# Build and start the standalone Docker stack from local source
(cd deploy/standalone && bash init-env.sh && docker compose -f compose.yaml -f compose.build.yaml up -d --build --wait)
```

For real PostgreSQL / Elasticsearch integration tests in `control`, point `CONTROL_TEST_JDBC_URL`, `CONTROL_TEST_DB_USER`, `CONTROL_TEST_DB_PASSWORD`, `CONTROL_TEST_ELASTICSEARCH_URL` and `CONTROL_TEST_REPACK_BIN` to a **dedicated test environment**, then run `./mvnw -pl control -am test`. When Gateway runs on port 8080, run `npm --prefix portal-fe run dev` on port 5173 or `npm --prefix control-fe run dev` on port 5174 for frontend development.

</details>

## Support & contact

- Issues & feature requests: [GitHub Issues](https://github.com/zooway-dev/zooway/issues) · Design discussions: [GitHub Discussions](https://github.com/zooway-dev/zooway/discussions)
- Security vulnerabilities: [Private reporting guide](SECURITY.md)
- Private deployment, custom channels & architecture consulting: [roamingchou@gmail.com](mailto:roamingchou@gmail.com)

Licensed under [Apache-2.0](LICENSE).
