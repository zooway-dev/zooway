# First API Call & Billing Check

English · [简体中文](quickstart-api.zh-CN.md) · [Documentation](README.md)

Ask your site operator for the gateway URL and a team account with access to a published model. If you are self-hosting Zooway, complete [Deploy & first setup](deployment.md#first-time-setup) first.

<a id="first-request"></a>
## 1. Pick a team and issue an API key

1. Sign in to the tenant portal, open **Overview**, and verify the active team in the top bar. The selected team determines both the wallet and the models you can call; billing timestamps follow the time zone shown on the statement.
2. Browse **Model catalog** to check supported protocols. When one card groups multiple routes, open [model details](../assets/portal-model-detail-en.png) and check **Endpoint aliases** — for example, `kimi-k3` and `bailian/kimi-k3` may use different upstreams, protocols, and rates, and access to one does not imply access to the other. Send the exact ID, including any slash, in the `model` field.
3. Open **API Keys → Create API key**, narrow the model allowlist and budget cap as needed, and copy the `sk-...` secret immediately — it is shown only once. To test with a personal key in **Playground**, paste the full secret into the key field (the masked prefix cannot authorize calls).

> [!TIP]
> Open **Help** in the portal header anytime to resume, restart, or skip the onboarding checklist. Built-in instructions for making a request, verifying a charge, and copying a redacted report work offline even when your admin hides external docs or blocks outbound internet access. The guide never sends a model request on your behalf.

## 2. Check access for free

List models first to verify that your key authenticates and sees the expected model IDs. This endpoint does not run inference or incur charges.

The Bash examples below hide your input with `read -s` and pass the header via `curl -H @-` (stdin) so your key stays out of shell history and process arguments. Replace the local URL with your HTTPS gateway URL for remote deployments:

```bash
GATEWAY=http://127.0.0.1:8080/gateway
read -r -s -p 'Team API key: ' ZOOWAY_API_KEY
printf '\n'
printf 'Authorization: Bearer %s\n' "$ZOOWAY_API_KEY" |
  curl -sSi -H @- "$GATEWAY/v1/models"
```

Expect `HTTP 200` with your authorized model IDs in `data[].id`. Always supply a **team API key** — operator sessions, setup tokens, and upstream provider keys serve other purposes.

## 3. Send your first request

> [!WARNING]
> Every example below calls a live upstream model and can incur charges. Replace `deepseek-flash` or `gemini-example` with an ID authorized for your key.

### OpenAI Python SDK (fastest way to start)

Install the current `openai` package (`python3 -m pip install -U openai`) and save this example as `first_call.py`. It uses the gateway and team key from step 2 and prints the request ID alongside the reply so you can check the bill.

```python
import os
from openai import OpenAI

client = OpenAI(
    base_url=os.environ["GATEWAY"].rstrip("/") + "/v1",
    api_key=os.environ["ZOOWAY_API_KEY"],
    max_retries=0,
)

response = client.chat.completions.with_raw_response.create(
    model="deepseek-flash",
    messages=[{"role": "user", "content": "Reply OK"}],
    max_tokens=128,
)
print(response.headers.get("X-Request-Id"))
print(response.parse().choices[0].message.content)
```

Run this in the same Bash session as step 2 to pass both variables to this Python process only.

```bash
GATEWAY="$GATEWAY" ZOOWAY_API_KEY="$ZOOWAY_API_KEY" python3 first_call.py
```

### Multi-protocol curl examples

Each command passes `-i` to print response headers so you can copy `X-Request-Id` for billing verification and troubleshooting.

#### OpenAI Chat Completions

```bash
printf 'Authorization: Bearer %s\n' "$ZOOWAY_API_KEY" |
  curl -sSi -H @- -H 'Content-Type: application/json' "$GATEWAY/v1/chat/completions" \
    -d '{"model":"deepseek-flash","messages":[{"role":"user","content":"Reply OK"}],"max_tokens":128}'
```

For streaming, add `"stream":true` to the JSON body and `-N` to `curl`.

#### OpenAI Responses

```bash
printf 'Authorization: Bearer %s\n' "$ZOOWAY_API_KEY" |
  curl -sSi -H @- -H 'Content-Type: application/json' "$GATEWAY/v1/responses" \
    -d '{"model":"deepseek-flash","input":"Reply OK","max_output_tokens":128}'
```

#### Anthropic Messages

```bash
printf 'x-api-key: %s\n' "$ZOOWAY_API_KEY" |
  curl -sSi -H @- -H 'Content-Type: application/json' -H 'anthropic-version: 2023-06-01' \
    "$GATEWAY/v1/messages" \
    -d '{"model":"deepseek-flash","messages":[{"role":"user","content":"Reply OK"}],"max_tokens":128}'
```

#### Gemini generateContent

Because this route places the model ID directly in the URL path, choose a Gemini publication whose ID has no `/` character:

```bash
printf 'x-goog-api-key: %s\n' "$ZOOWAY_API_KEY" |
  curl -sSi -H @- -H 'Content-Type: application/json' \
    "$GATEWAY/v1beta/models/gemini-example:generateContent" \
    -d '{"contents":[{"role":"user","parts":[{"text":"Reply OK"}]}],"generationConfig":{"maxOutputTokens":128}}'
```

Run `unset ZOOWAY_API_KEY` when you finish testing.

<a id="first-bill"></a>
## 4. Check your first bill

1. Copy `X-Request-Id` from the response headers, open **Wallet & billing → Request charges** in the tenant portal, and paste it into **Your request ID**. This finds your calls in the selected team, including calls made with keys you later revoked.
2. **Match model, timestamp, and usage**: token counts reflect the delivered attempt. For images, video, or audio billed in native units, check the team statement breakdown. Unreported usage remains marked unknown.
3. **Verify charge and hold status**:
   - **Prepaid teams**: a hold temporarily reduces available balance while a request runs; confirm it has settled or been released before reconciling the wallet debit.
   - **Postpaid teams**: amount due and payments received are tracked separately.
   - If a bill is pending review or not yet visible, keep the request ID and check status first — **do not retry an uncertain request just because the receipt has not appeared yet**.

> [!TIP]
> **Two common gotchas**:
> - **Model missing or unauthorized**: verify the active team, the key's model allowlist, and whether the model is published. Cross-protocol conversion requires permission on **both the team and the API key**.
> - **Empty output or request timeout**: reasoning models can spend a tight output cap on internal thinking before emitting visible text — inspect `finish_reason` and usage in inference details (if logging is enabled) before raising the limit. After a timeout, check billing or task status before retrying because the upstream may have completed the call.

<a id="support"></a>
## 5. Report a problem privately

Click **Copy issue report** in the portal when available, review the output, and share the following with your operator through a private support channel:

- Request ID (`X-Request-Id`), local timestamp with time zone, and public model name
- Protocol, HTTP status, and redacted error message
- Expected vs. observed usage, charge, currency, and hold status

> [!CAUTION]
> Never include API keys, session tokens, prompt bodies, model outputs, or personal data. Site staff can follow [Verify one tenant charge](deployment.md#operator-guide) to trace the call.

[Documentation](README.md) · [Deploy & first setup](deployment.md) · [Environment variables](configuration.md) · [Security](../SECURITY.md)
