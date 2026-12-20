# Product Roadmap

English · [简体中文](roadmap.zh-CN.md) · [Documentation](README.md)

Zooway serves self-hosted engineering teams and commercial AI API operators equally, focusing on multi-upstream reliability, multimodal billing, and auditable ledgers.

## v0.0.2 (Current release) — From setup to understanding your first bill

Built around a single goal: deploy Zooway, pick a model, send a call, and reconcile your first charge by request ID — end-to-end in either English or Simplified Chinese.

- **Full bilingual UI & built-in catalog**: switch between English and Simplified Chinese before signing in to the tenant portal or admin console while preserving drafts, model IDs, channel aliases, currency, monetary precision, and billing time zones. Built-in vendor and model metadata translates automatically without altering operator-edited copy or requiring migrations.
- **Role-tailored admin workspace presets**: choose a preset during onboarding or under **Navigation** to reorder menus, dashboard metrics, and walkthroughs for your business model without altering permissions, alerts, or **All features**. Personal pinned pages and collapsed groups persist per browser.

| Preset | First in sidebar | Dashboard highlights | First walkthrough |
| --- | --- | --- | --- |
| Internal platform | Teams & access, models & routing, monitoring & diagnostics | Team usage, costs, errors, and service health | Publish a model → grant a department → call with a team key and check usage (no public signup or payments needed) |
| Enterprise API (B2B / MaaS) | Customers & pricing, billing, model delivery | Revenue, upstream costs, margin, and key accounts | Set contract rates & credit → issue a customer key → reconcile customer charge against every upstream attempt |
| Retail service (B2C) | Users, top-up orders, models & pricing | Sign-ups, top-ups, spending, and orders | Verify signup & default grants → match paid order to wallet credit → verify the first debit |

- **Searchable selectors & inline creation**: search and multi-select across portal and console workflows (models, teams, keys, routing, pricing, diagnostics, and audits); create missing providers, models, users, or alert channels inline without losing form drafts; inspect row-level validation and secret warnings during channel import.
- **Request-ID troubleshooting & white-label support**: trace whether a request reached an upstream, see billing state and rejection evidence (explicitly flagging uncertain causes), rely on offline-capable in-app guides and redacted issue reports, and configure custom tenant guide links and support channels (with QR cropping and IM links).
- **Verified upgrades & Kubernetes examples**: two-way v0.0.1 ↔ v0.0.2 upgrade and rollback drills across bundled PG, external PG, and 3-service topologies, plus ConfigMap + Secret separation and rollout guidance.
- **Hosted bilingual handbook & browser demos**: static VitePress handbook paired with offline-safe tenant portal and admin console demos, alongside forwarding-latency baseline measurements.

## Candidates for upcoming releases

- **Native ARM64 images**: evaluate and benchmark native Netty `epoll` and Leyden AOT caches on ARM64 for v0.0.3 (official images currently ship for `linux/amd64` only).
- **Advanced navigation**: drag-and-drop menu ordering, deep-tab shortcuts, and cross-device preference sync.
- **Nacos integration**: evaluate centralized startup settings separately from live runtime updates.
- **Protocol conversion benchmarks**: compare native Chat against Anthropic Messages → Chat on identical payloads, measuring both time-to-first-token and full-response latency.

## Longer-term plans

| Who benefits | Focus areas |
| --- | --- |
| Site operators | Distinguish saved payment config, working checkout, and verified receipt of funds; restore drafts after checkout and jump from operational alerts to affected orders or models. |
| Finance teams | Look up collections by reference, preview credit changes before confirmation, assign payments to billing periods, flag missing upstream costs before markup while honoring explicit zero prices. |
| Suppliers & enterprise buyers | Export matching monthly statements (hiding purchase costs on customer copies) and offer customer-level views of margin, SLA quality, and capacity commitments. |
| Internal platform teams | Preview department, membership, and permission diffs before directory sync; include optional API key notes in usage and cost exports. |
| Infrastructure teams | Cut log copying, header allocations, and repeated ledger reads under load; benchmark PostgreSQL write tuning and publish tested sizing guidance. |

For measured throughput and reconciliation results today, see [Capacity benchmarks](benchmarks.md). To suggest a feature, describe your workflow in a [GitHub issue](https://github.com/zooway-dev/zooway/issues); please [report security issues privately](../SECURITY.md).

[Documentation](README.md) · [Deploy & first setup](deployment.md) · [First API call & bill](quickstart-api.md) · [Environment variables](configuration.md) · [Security](../SECURITY.md)
