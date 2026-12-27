# Product Roadmap

English · [简体中文](roadmap.zh-CN.md) · [Documentation](README.md)

Zooway is a self-hosted AI gateway for internal platforms and paid API services. This roadmap covers version highlights and ideas for future releases. See [Releases](https://github.com/zooway-dev/zooway/releases) for available images and version-specific notes.

## v0.0.3 · First setup and model access

With v0.0.3, you can test a provider, give people access to a model and verify their first request. **The V2 database migration is frozen.** For an existing v0.0.2 installation, start with [Upgrade & rollback](upgrade.md).

### First setup and delivery

The [setup wizard](deployment.md#quick-upstream) separates fetching a provider's model list from sending a short, site-funded test message. On a new site you can test a route before publication. Upgraded sites keep the diagnostic team's explicit grants and audience restrictions. A successful test leaves publication and member access unchanged.

The wizard offers three audiences. The selection sets the site-wide default dashboard and menus. [Publish a model and check access](deployment.md#publish-and-deliver) separately.

| Audience | What counts as a successful handoff |
| --- | --- |
| [Employees](deployment.md#operator-internal) | The selected employee uses the chosen model and protocol. The department tracks usage and purchase costs without a customer price or wallet top-up. |
| [Paying individuals](deployment.md#operator-b2c) | A new user can access the model at the expected price. A paid order credits that user's personal team, then a successful request debits the same wallet. |
| [Contract customers](deployment.md#operator-b2b) | An operator reviews the customer's actual rates and access before confirming. A member's request results in the expected prepaid debit or postpaid amount due. |

Operations admins can change **Business model** at the bottom of the sidebar after reviewing the site-wide change. Existing grants and billing rules stay in place. Only the internal preset allows creating departments. Sites using the legacy **Personal use** preset can keep it, but cannot switch back after leaving it.

### Portal, providers and billing

- **Members** can [try Playground or set up a client](quickstart-api.md#first-request). The portal offers scoped, short-lived keys and enables ordered failover and endpoint affinity by default on new keys created there. [Review usage and charges](quickstart-api.md#first-bill) separately for Playground and personal keys.
- **Providers** include Azure OpenAI and Microsoft Foundry for supported public cloud deployments. Classic deployments support Chat. The v1 API supports Chat and Responses. Operators can use a resource key or a configured identity.
- **Routing** can use an explicitly approved backup model for supported stateless native text requests. Tool history, media and stateful references are outside this cross-model path. The [routing guide](quickstart-api.md#routing) explains when a client needs a business ID.
- **Operators** can search **All features** by name or use a request ID to open diagnostics with the required permissions. After failover, [verify the actual delivery](deployment.md#operator-bill) and compare one customer charge with each upstream attempt. Unresolved customer charges and purchase costs can be filtered together in **All bills**.

## v0.0.2 · Released

This release introduced bilingual portal and admin workflows, built-in catalog translations, workspace presets, searchable selectors and troubleshooting by request ID. The hosted handbook and browser demos let users explore both interfaces with sample data. See the [v0.0.2 release notes](https://github.com/zooway-dev/zooway/releases/tag/v0.0.2) for that version's scope.

## Candidates for later releases

These are proposals. There is no committed delivery date.

- **Prompt and data protection** is a candidate for v0.0.4 or later. Planned work includes operator-defined checks before sending data to upstream services, with separate audit and blocking policies.
- **Native ARM64 images** depend on demand, native networking support and AOT testing on target machines. Official images currently target `linux/amd64`.
- **Navigation** could add drag-and-drop ordering and shortcuts to specific views.
- **Nacos** is under consideration for centralized startup settings. Live updates would require separate evaluation.
- **Protocol benchmarks** would compare native Chat and Messages-to-Chat conversion using equivalent requests, including streaming and full-response latency.

## Longer-term plans

| Audience | Direction |
| --- | --- |
| Site operators | Show which payment methods can accept orders and which have successfully credited a wallet. Link operational alerts to affected orders and models. |
| Finance teams | Find payments by reference, preview credit changes, apply receipts by billing period and flag missing upstream rates while preserving explicit zero prices. |
| Suppliers and customers | Export matching monthly statements while keeping purchase costs private. Track customer margins, service quality and capacity commitments. |
| Internal platforms | Preview changes to departments, members and grants before directory sync. Include optional key notes in usage and cost exports. |
| Infrastructure teams | Reduce log copying, header allocations and repeated ledger reads. Measure PostgreSQL write performance and publish sizing guidance. |

See [Capacity benchmarks](benchmarks.md) for measured results. Suggest a workflow in a [GitHub issue](https://github.com/zooway-dev/zooway/issues) or [report a security issue privately](../SECURITY.md).

[Documentation](README.md) · [Deploy & first setup](deployment.md) · [First API call & bill](quickstart-api.md) · [Upgrade & rollback](upgrade.md) · [Security](../SECURITY.md)
