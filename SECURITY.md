# Security policy

Zooway accepts security reports against the current `main` branch. If you use an older build, include its revision so we can assess whether the issue still applies.

## Report privately

**Do not open a public issue, discussion or pull request for a suspected vulnerability.** Please use one of these channels.

- [Report a vulnerability privately on GitHub](https://github.com/zooway-dev/zooway/security/advisories/new) when the repository offers that option. See [GitHub's private reporting guide](https://docs.github.com/en/code-security/how-tos/report-and-fix-vulnerabilities/report-privately).
- If the form is unavailable or email is easier, contact [roamingchou@gmail.com](mailto:roamingchou@gmail.com) with the subject `[Zooway security]` and a short description.

We aim to acknowledge reports within **three business days**. We will follow up privately to reproduce the issue, assess impact and coordinate disclosure. If you do not receive a reply, follow up using the other channel when available.

## What to include

- The affected revision, deployment mode, component and required permissions.
- A minimal reproduction against an instance you control, using synthetic data, with the expected and observed results.
- The potential impact, such as data visible across teams, unauthorized calls or incorrect charges.
- If useful, a timestamp with time zone and a redacted request ID. Describe any redactions.

**Never publish API keys, cookies, tokens, request or response bodies, raw logs, configuration files or database backups.** Omit real credentials and customer data from private reports too. If a secret has already been exposed, revoke or rotate it promptly. Preserve only the redacted evidence needed for investigation.

## Deployment boundaries

- Gateway separates team API keys, portal sessions and operator sessions. Catalog visibility alone does not authorize inference. Console permissions and team model grants are checked separately.
- The standalone stack binds to loopback by default. Terminate HTTPS before exposing it, restrict the console and its `/admin/` API, and keep internal services, PostgreSQL and diagnostic endpoints private.
- Managed provider credentials depend on `ZOOWAY_CREDENTIAL_KEY`. Protect this key separately from database backups. Restrict access to `.env`, the setup token and support archives.
- **Default body retention is 30 days.** `CONTROL_INFERENCE_CAPTURE=answer` archives requests and assembled answers. Set `CONTROL_INFERENCE_CAPTURE=none` to stop new body and media archiving. This leaves existing records subject to expiry. Billing, audit and operational metadata have separate lifecycles.

Read the [deployment guide](docs/deployment.md) before onboarding users. For non-sensitive setup questions, see the [project guides](docs/README.md).
