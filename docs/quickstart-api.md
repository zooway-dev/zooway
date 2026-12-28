# First API Call & Billing Check

English · [简体中文](quickstart-api.zh-CN.md) · [Documentation](README.md)

Use this guide once a model is available to your team. You'll need the portal address, a way to sign in, the exact public model name and a supported protocol. For a new site, finish [setup](deployment.md#first-time-setup) and [grant access](deployment.md#publish-and-deliver) first. The online demos use sample data and cannot verify a live key or charge.

<a id="first-request"></a>
## 1. Choose your team and model

1. Sign in to the portal (locally `http://127.0.0.1:8080/portal/`) and open **Dashboard → Overview**. Use the team switcher if you belong to several teams. If you have no team, ask the operator to add you, then select **Refresh team access**.
2. In **Quick start**, select an authorized chat model and protocol. In **Model catalog**, open the model details and check **Endpoint aliases**. For example, `kimi-k3` and `bailian/kimi-k3` may have different routes, protocols, rates and grants. Copy the complete public name, including any slash.
3. **Internal department** requests count toward department usage. Employees aren't charged. For a **personal or contract team**, confirm the applicable price, currency and available funds or credit before sending. Check [retention settings](deployment.md#branding-and-config) before entering sensitive data.

![Public model name and endpoint aliases in the model catalog](../assets/portal-model-detail-en.png)

[View full-size model details](../assets/portal-model-detail-en.png)

**Signing in as the first admin?** Browser setup creates an admin password only. From the admin workspace header, choose **Go to portal**, verify your current admin password and set a different portal password when prompted. The linked account still needs membership in the target department or team.

To change an existing local portal password, open **Profile** or **Settings**, then **Account security → Change password**. Changing it signs out all portal sessions. SSO-only users manage passwords through their identity provider.

### Try in Playground

Choose **Try in Playground** with a native protocol. No personal key is required. Send a short message, save its request ID and [check the receipt](#first-bill). You can skip steps 2 and 3. To test a particular personal key and its restrictions, choose **Try my key**.

> [!TIP]
> If you start a top-up from Playground or client setup, return within two hours using the same account and team to check the original order. Once credited, review the price and choose whether to continue. Returning never sends a message or issues a key.

<a id="personal-key"></a>
### Connect an app with a personal API key

1. Select **Set up my client** to [preview the settings](#client-setup) in the right-hand drawer. If you have a matching key and its secret, reuse it. **Create key for this model** starts with that name on the allowlist. **API Keys → Create API key** without a selected model starts with all models granted to the team.
2. Name the key and open **Advanced settings**. For a trial, choose **1 hour** or **1 day** (24 hours from submission). For **Specific date and time**, use the displayed time zone. Press `Esc` once to dismiss the date picker first. Check the model list, source IPs and rate limits. Commercial teams can also set a key budget.
3. Select **Issue API key** and save the full secret securely before leaving the result. You can only see it here. If issuance is uncertain, check your own keys before retrying. Revoke a lost or exposed key and issue a replacement.

<a id="routing"></a>
### Check routing settings

- The portal enables **Ordered failover** and **Endpoint affinity** by default for new keys. Affinity prefers an eligible route that previously succeeded for the same key, public name, protocol and business ID. It requires failover. You can turn off affinity in **Advanced settings**. Existing keys keep their settings. The key creation API defaults both options off when omitted.
- **Protocol conversion** is enabled by default on new teams and ordinary keys. It requires a published conversion route and permission on both the team and the key. For a conversion-only protocol, use a compatible personal key or choose a native protocol for Playground.
- **`X-Business-Id` is optional.** The examples use the default route. Only add a header such as `-H 'X-Business-Id: support'` to the model list and inference calls if your operator assigned that pool. Use the exact case. An unknown or unauthorized pool can hide the model or cause a `404`. The key's business tag does not select a pool.

**Your operator manages route settings in v0.0.4.** On failover, the gateway applies the new route’s [outbound policy](configuration.md#outbound-policy) to the original request. If your SDK needs extra headers, tell your operator their names. Keep keys out of custom headers and parameters.

<a id="check-access"></a>
## 2. Check key access for free

Use your personal API key for this team. Portal and admin sessions, setup tokens and provider keys cannot authorize direct model requests. Listing models runs no inference and incurs no model charge.

Use Bash and replace `GATEWAY` with your verified gateway root, **without** a trailing `/v1`. Use HTTPS outside loopback. Enter your key at the hidden prompt. The commands read the authorization header from standard input to keep the key out of shell history and curl's arguments.

```bash
GATEWAY=http://127.0.0.1:8080/gateway
IFS= read -r -s -p 'Personal API key: ' ZOOWAY_API_KEY
printf '\n'
printf 'Authorization: Bearer %s\n' "$ZOOWAY_API_KEY" |
  curl -sSi -H @- "$GATEWAY/v1/models"
```

Expect `HTTP 200` with the exact model name in `data[].id`. This confirms visibility for at least one API. Verify the protocol you intend to use, available funds, budget and provider availability separately.

## 3. Send your first request

> [!WARNING]
> Choose one method below. Clients can make multiple requests and each may incur charges. Replace the example model names with ones authorized for your key and protocol.

<a id="client-setup"></a>
### Set up my client

In **Set up my client**, check the gateway host, port and model name before merging settings. The portal templates use Messages for Claude Code, Responses for Codex and OpenAI Chat for OpenCode. If no compatible name is listed, switch protocols or ask your operator to check access.

- A single action in OpenCode can send several requests. Check each request ID separately.
- For prepaid access, ask the operator to verify that the route supports the features your client sends. Codex may request web search, which needs a price even if the model never uses it. If Claude Code sends unsupported beta options, try a basic text session with `CLAUDE_CODE_SIMPLE=1 CLAUDE_CODE_DISABLE_EXPERIMENTAL_BETAS=1 claude`. This limits features for that session.

Templates use placeholders by default. Supply keys through environment variables for CLI tools or a dedicated key field for GUI clients. **Keep secrets out of shell commands, shared settings and code repositories.**

Only the one-time issuance result offers **Copy configuration with new key**. For an OpenAI Chat model, choose OpenCode there, verify the destination and acknowledge the clipboard risk. This requires secure clipboard access and an HTTPS or same-origin loopback destination. Merge the JSON only into a private local `opencode.jsonc`. Otherwise use the placeholder template. Closing the result or switching accounts clears the secret from the page. Clipboard history and synced copies can persist.

<a id="antigravity-cli"></a>
#### Antigravity CLI (agy)

Select **Antigravity CLI (agy)** and choose OpenAI Chat or native Gemini as supported by your model. In the same Bash session as Step 2, replace `<PUBLIC_MODEL>` with one exact model name. These settings apply only to the new process and leave global configuration untouched.

```bash
model='<PUBLIC_MODEL>'
AGY_LLM_GATEWAY_URL="$GATEWAY" \
AGY_LLM_GATEWAY_API_KEY="$ZOOWAY_API_KEY" \
AGY_LLM_GATEWAY_WIRE_PROTOCOL=openai \
AGY_LLM_GATEWAY_MODELS="$model" \
  agy --model "$model"
```

Set `AGY_LLM_GATEWAY_URL` to the gateway root (usually ending in `/gateway`) without `/v1`. Use HTTPS except on loopback addresses. Both protocols use Bearer authentication. The model list uses commas as separators, so choose a name without commas.

| `AGY_LLM_GATEWAY_WIRE_PROTOCOL` | Path agy appends | Model selection |
| --- | --- | --- |
| `openai` | `/v1/chat/completions` | Use an authorized OpenAI Chat name. Slashes are allowed. |
| `genai` | `/v1beta/models/{model}:streamGenerateContent?alt=sse` | Change `openai` to `genai` in the example. Use only ASCII letters, digits and `-._~` in one path segment. For names containing a slash, use an authorized Chat route or another alias. |

### OpenAI Python SDK

Install the current `openai` package (`python3 -m pip install -U openai`) and save this example as `first_call.py`. It uses the gateway and personal key from step 2 and prints the request ID alongside the reply for verification. `max_retries=0` disables retries by this SDK. The gateway still follows the key's failover settings.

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

Run one example in the Bash session from step 2. `-i` prints the response headers. Save `X-Request-Id` and check that the body contains a reply. If you copied a portal example, add `-i` to curl to see the headers.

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

Choose a Gemini name that fits in one URL path segment. Replace `gemini-example` in the URL and avoid names containing `/`.

```bash
printf 'x-goog-api-key: %s\n' "$ZOOWAY_API_KEY" |
  curl -sSi -H @- -H 'Content-Type: application/json' \
    "$GATEWAY/v1beta/models/gemini-example:generateContent" \
    -d '{"contents":[{"role":"user","parts":[{"text":"Reply OK"}]}],"generationConfig":{"maxOutputTokens":128}}'
```

Run `unset ZOOWAY_API_KEY` when you finish testing.

<a id="first-bill"></a>
## 4. Check your first receipt

Return to **Overview → Quick start** in the same team. Use the link for your last Playground request if shown. For a client call, paste only the value of the inference response's `X-Request-Id` header into **Your request ID**. A model list or billing lookup has its own ID.

Upstream rate limit headers such as §x-ratelimit-*§ describe the successful route. Check the portal for team limits and charges. Even if you also see §X-Upstream-Request-Id§, use the gateway’s §X-Request-Id§ for billing.

| Account | Where to look | What to check |
| --- | --- | --- |
| Internal department | **Review usage** or **Usage details** | Check delivery and usage. A completed department request shows **No charge**. |
| Prepaid | **Look up charge** or **Wallet & billing → Request charges** | Compare the actual debit and currency. Confirm the hold settled or was released. |
| Postpaid | **Look up charge** or **Wallet & billing → Request charges** | Check the amount due. Payments are recorded by team and currency, so a team payment cannot establish whether this request was paid. |

The ID lookup covers your own requests in the selected team, even after key revocation. Match the public name, protocol, acceptance time and time zone. For chat failover, check one customer charge against the attempt that delivered the reply. For images, video or audio, check the native units where shown. Missing usage remains unknown.

When the guide shows **Mark as checked**, use it after confirming the receipt is complete and correct. Playground and personal key requests have separate progress. Resume a hidden guide from **Help** in the header.

![Portal receipt showing the request ID, delivery status, usage and charge](../assets/setup-first-receipt-en.png)

[View the full-size receipt](../assets/setup-first-receipt-en.png)

### Check the original request before retrying

| Symptom | Next step |
| --- | --- |
| No model, `403` or `404` | Check membership, the exact grant and key allowlist, expiry, source IPs, protocol and [routing settings](#routing). |
| Key rejected with `401` | Check **API Keys**. A new key may still be syncing. [List models again](#check-access) in a moment. Replace revoked or expired keys. |
| Budget, balance or credit exhausted | Check the key budget, available team balance and holds separately. For a top-up, check the original order before paying again. For postpaid, ask an admin to check credit, outstanding charges and payments. |
| Prepaid `503` with a reservation pricing error | Ask the operator to [check rates and model limits](deployment.md#publish-and-deliver), including context window and maximum output. |
| Timeout, disconnect or pending receipt | Keep the ID and select **Refresh usage** or **Refresh charge**. Refreshing never resends the request. Without an ID, search by time or contact your operator before retrying. |
| Empty reply | If inference details are available, check `finish_reason` and usage. Reasoning can consume the output limit before visible text appears. |
| Early cutoff or missing response header | Check your client’s output limit. Ask the operator to use the original request ID to check the route’s output cap and header rules. The provider may also have omitted the header. |

<a id="support"></a>
## 5. Report a problem privately

Use **Copy issue report** when available. Review it and share only the details your operator needs through a private support channel.

- Request ID (`X-Request-Id`), local timestamp with time zone and public model name
- Protocol, HTTP status and redacted error message
- Expected and observed usage, charge, currency and hold status, where applicable

> [!CAUTION]
> Avoid sharing complete request or response headers. Leave out API keys, passwords, session tokens, request bodies, replies and personal data. Site staff can [trace the original request](deployment.md#operator-bill).

[Documentation](README.md) · [Deploy & first setup](deployment.md) · [Environment variables](configuration.md) · [Security](../SECURITY.md)
