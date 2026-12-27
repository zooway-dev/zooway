# Zooway Documentation

English · [简体中文](README.zh-CN.md) · [GitHub Repository](../README.md)

Zooway lets you share models across departments or sell API access to customers. Start with your role below. These guides cover v0.0.3. If you run another version, use the documentation at the matching [release tag](https://github.com/zooway-dev/zooway/releases).

## Set up or upgrade a site

| Goal | Guide |
| --- | --- |
| Start a new site | [Deploy & first setup](deployment.md) — Install with Docker, create the first admin account and keep the setup token private. |
| Get a reply from a provider | [Setup wizard](deployment.md#quick-upstream) — Fetch model names, then optionally send a short test message at the site's expense. |
| Give people access | [Publish and deliver a model](deployment.md#publish-and-deliver) — Choose a public name and protocols, check who can use them and verify access with a member. |
| Upgrade an existing site | [Upgrade & rollback](upgrade.md) — Drain traffic, back up the database and credentials, and check existing keys and bills before reopening. |
| Configure production | [Environment variables](configuration.md) — Find settings for your deployment, including credentials, logging and storage. |
| Investigate a bill | [Trace one request](deployment.md#operator-bill) — Compare one customer charge with the cost of each upstream attempt, including retries. |

## Choose who will use the gateway

| Audience | What to verify |
| --- | --- |
| Employees | [Department usage](deployment.md#operator-internal) — Add an employee, grant the department access and check that employee's usage without charging them. |
| Paying individuals | [Self-service signup and top-ups](deployment.md#operator-b2c) — Check a new user's price and access, confirm a paid order reached their wallet and verify the first debit. |
| Contract customers | [Customer delivery](deployment.md#operator-b2b) — Check the customer's effective price, prepaid funds or credit limit, then verify a member's request. |

## Use a model

| Goal | Guide |
| --- | --- |
| Try a model in the portal | [First API call](quickstart-api.md#first-request) — Select your team and a native protocol. Playground works without a personal key. |
| Use an app or SDK | [Create a personal key](quickstart-api.md#personal-key) — Limit its scope and lifetime, check access for free and choose a client example. |
| Verify usage or a charge | [Look up a request](quickstart-api.md#first-bill) — Use the request ID to check department usage, a wallet debit or a postpaid charge. |
| Get help from your operator | [Redacted issue report](quickstart-api.md#support) — Share the request ID and symptoms privately. Leave out keys, prompts and replies. |

> [!NOTE]
> Check your site's [retention settings](deployment.md#branding-and-config) before sending sensitive data. The default retention period for request bodies and assembled replies is 30 days.

## Benchmarks, plans and support

| Topic | Guide |
| --- | --- |
| Capacity and latency | [Capacity benchmarks](benchmarks.md) — Compare forwarding and live billing tests with a simulated upstream, and reproduce the measurements. |
| Development status | [Product roadmap](roadmap.md) — Explore v0.0.3 and see what is being considered for future releases. |
| Public feedback | [GitHub Issues](https://github.com/zooway-dev/zooway/issues) — Report a bug or describe a feature you need. |
| Deployment help | [Contact maintainers](mailto:roamingchou@gmail.com) — Ask about private deployments, custom providers or performance tuning. |
| Security disclosures | [Security policy](../SECURITY.md) — Report vulnerabilities privately. |
