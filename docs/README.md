# Zooway Documentation

English · [简体中文](README.zh-CN.md) · [GitHub Repository](../README.md)

High-performance, self-hosted AI gateway with auditable billing. Route across providers and protocols behind one API, track the cost of every upstream attempt, and bill customers once per request.

## Operators & Infrastructure

Deploy on a single 2 vCPU / 4 GiB host in minutes, customize branding, upgrade safely, and tune for scale.

| Goal | Guide |
| --- | --- |
| Deploy from scratch | [Deploy & first setup](deployment.md) — Install with Docker Compose, bootstrap admin, add encrypted provider keys, and grant team access. |
| Upgrade an existing site | [Upgrade & rollback](upgrade.md) — Pin image tags, back up PostgreSQL and `.env`, and verify existing keys and bills. |
| Tune production settings | [Environment variables](configuration.md) — All verified production settings grouped by scenario, plus copy-ready `.env` recipes. |
| Reconcile a customer bill | [Verify one tenant charge](deployment.md#operator-bill) — Compare one customer charge against every upstream attempt and trace failures. |

## Developers & Tenants

Already have a gateway URL and a team account? Check permissions, send your first request, and verify the receipt.

| Goal | Guide |
| --- | --- |
| Make your first API call | [First API call & bill](quickstart-api.md) — Verify key access for free, then call OpenAI, Anthropic, or Gemini protocols. |
| Verify a charge | [Check your first bill](quickstart-api.md#first-bill) — Look up `X-Request-Id` to confirm usage, debit, and released holds. |
| Report an issue safely | [Redacted issue report](quickstart-api.md#support) — Gather the details your operator needs without exposing keys or prompts. |

## Benchmarks, Roadmap & Support

| Topic | Document |
| --- | --- |
| Capacity & latency | [Capacity benchmarks](benchmarks.md) — Forwarding and real-time billing boundaries, JFR tuning results, and reproduction steps. |
| What's next | [Product roadmap](roadmap.md) — Highlights shipped in v0.0.2 and upcoming plans for ARM64, Nacos, and protocol benchmarks. |
| Issues & feedback | [GitHub Issues](https://github.com/zooway-dev/zooway/issues) — Report bugs, request features, or share feedback with maintainers. |
| Consulting & custom setup | [Contact maintainers](mailto:roamingchou@gmail.com) — Private deployment help, custom provider channels, and tuning (`roamingchou@gmail.com`). |
| Security disclosures | [Security policy](../SECURITY.md) — Report vulnerabilities privately rather than opening a public issue. |

> [!NOTE]
> **Check retention before sending sensitive data**: the default installation retains prompts and assembled answers for 30 days. See [Branding & retention policy](deployment.md#branding-and-config) to disable new body capture.
