# Product Roadmap

English · [简体中文](roadmap.zh-CN.md) · [Documentation](README.md)

Zooway is a self-hosted AI gateway for internal platforms and paid API services. Check [Releases](https://github.com/zooway-dev/zooway/releases) for available images and version-specific notes.

## v0.0.4 · Provider compatibility and financial checks

**Upgrading from v0.0.3 keeps the database at V2 with no migration.** Upgrades from v0.0.2 still apply V2. Wait for every instance to upgrade and refresh its catalog before enabling chat rewrites. To return to v0.0.3, [remove the new rules before rolling back](upgrade.md).

### Declarative rules for chat requests and headers

[Outbound policies](configuration.md#outbound-policy) let you set provider defaults and inherit, replace or disable each group at the endpoint. Body rules follow the protocol sent upstream. When an Anthropic Messages request is converted to OpenAI Chat, the Chat rules apply. OpenAI Responses and Google Gemini have their own groups.

- Remove unsupported fields, fill missing values, override values or lower the output cap. Key protocol and billing fields are protected. Check the cost of provider-specific extensions before enabling them.
- Forward headers by exact name or by a restricted prefix. For example, send `x-stainless-*` to the provider and return `x-ratelimit-*` to the client. Prefix rules preserve names. Authentication and internal identifiers stay protected.
- Built-in generators and templates supply timestamps, UUIDs and request IDs. Failover reapplies the new route's rules to the original request with fresh attempt values. Only the successful route's selected headers reach the client. The gateway request ID stays the same.

### Check a change or investigate a payment

| Task | What you can verify |
| --- | --- |
| [Preview pricing](deployment.md#publish-and-deliver) | Find missing purchase rates by model, route and billing item, including backups. Explicit zero prices remain valid. Incomplete costs leave estimated gross profit unknown. |
| [Adjust postpaid credit](deployment.md#operator-b2b) | Compare old and new limits. Clearing the input keeps the limit in place. Removing it requires confirmation. The customer handoff shows only the current limit. |
| [Recover after a timeout](deployment.md#operator-b2b) | Look up a business top-up or postpaid payment by its original reference. Check archived records if needed and reuse the same reference for a retry. |
| [Sync a company directory](deployment.md#operator-internal) | Preview changes to departments, people, administrators and grant sources before a manual sync. Distinguish leaving a team from disabling the entire account. A changed directory or grant requires a new preview. |
| [Check a payment channel](deployment.md#operator-b2c) | **Saved**, **Ready for orders** and **Credit verified** are separate checks. Open uncredited orders, failed calls after a top-up or loss-making routes from the dashboard with dates and filters preserved. |

The portal and console share Zooway’s blue theme and place labels above inputs in dialogs and multi-column forms. Admins can edit route order and dynamic weights in a right-hand drawer.

[Request and log allocation tests](benchmarks.md#allocations) measured fewer bytes allocated per operation. A separate [Messages → Chat comparison](benchmarks.md#messages-chat) measured complete JSON, first SSE text and complete streams against the same Chat upstream. The earlier prepaid lease capacity results remain separate.

## v0.0.3 · First setup and model access

The [setup wizard](deployment.md#quick-upstream) separates fetching model names from sending a short, site-funded test message. [Publication and access](deployment.md#publish-and-deliver) are separate decisions. On a new site you can test before publication. Sites upgraded from v0.0.2 keep the diagnostic team's explicit grants and audience restrictions.

The dashboard guides operators through department usage, a paying individual's first debit or delivery to a contract customer. Members can [try a model or set up a client](quickstart-api.md#first-request) and [verify a request](quickstart-api.md#first-bill). This version also added Azure OpenAI, Microsoft Foundry and [approved cross-model failover](quickstart-api.md#routing) for eligible stateless native text calls.

## v0.0.2 · Bilingual interfaces

The [v0.0.2 release](https://github.com/zooway-dev/zooway/releases/tag/v0.0.2) introduced bilingual portal and admin workflows, built-in catalog translations, workspace presets, searchable selectors and troubleshooting by request ID.

## Candidates for v0.0.5

These proposals have no committed release or date. Any new database migrations would start at V3. V1 and V2 remain frozen.

- **Apply postpaid payments by billing period.** Persist how each payment is allocated, show the amount still due and keep unallocated funds separate.
- **Match monthly statements to payments.** Let suppliers and customers reconcile the same period, time zone and currency while keeping purchase prices private.
- **Add optional API key notes to historical exports.** Retain the original team and key attribution for past charges.

Monthly statements and API key notes would require a migration only if they need new stored relationships or snapshots.

## Other ideas under consideration

- **Internal platforms** could define checks for sensitive prompts and data before forwarding, with separate audit and blocking policies.
- **Operators** could compare margins and service quality by customer, reorder navigation and add shortcuts to specific views.
- **Infrastructure teams** could evaluate native ARM64 images, centralized startup settings with Nacos, fewer repeated ledger reads and PostgreSQL sizing guidance. Official images currently target `linux/amd64`.

Suggest a workflow in a [GitHub issue](https://github.com/zooway-dev/zooway/issues) or [report a security issue privately](../SECURITY.md).

[Documentation](README.md) · [Deploy & first setup](deployment.md) · [First API call & bill](quickstart-api.md) · [Upgrade & rollback](upgrade.md) · [Security](../SECURITY.md)
