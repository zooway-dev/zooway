# Make your first API call

English · [简体中文](quickstart-api.zh-CN.md)

Ask the operator for the gateway address and a team with access to a published model. If you're running Zooway yourself, [set up the team first](deployment.md).

## Check access without generating tokens

In the tenant portal, select your team and open **API Keys → 新建 API Key**. Limit the key to the models and budget you need. Save the secret immediately. You can only view it once.

These examples use Bash and curl. For a remote deployment, replace the local address with the HTTPS gateway URL. The hidden prompt keeps the key out of shell history.

```bash
GATEWAY=http://127.0.0.1:8080/gateway
read -r -s -p 'Team API key: ' ZOOWAY_API_KEY
printf '\n'
printf 'Authorization: Bearer %s\n' "$ZOOWAY_API_KEY" |
  curl -sSi -H @- "$GATEWAY/v1/models"
```

Expect HTTP 200. Listing models does not run inference. Use a `data[].id` returned for this key and check the supported protocols in the portal. For an OpenAI-compatible client, the base URL is `$GATEWAY/v1`. Supply the **team key**. Operator sessions, setup tokens and upstream provider keys serve other purposes.

### Choose a model ID or channel alias

The marketplace can group several names on one card. In the [model details](../assets/portal-model-detail.png), **可用渠道别名** lists the other visible names. For example, `kimi-k3` and `bailian/kimi-k3` can select different routes, protocols and prices. A key authorized for one may not have access to the other. Use the exact ID, including any slash, in the JSON `model` field.

## Send one request

**Each example below can incur charges.** Choose one supported protocol. Replace `kimi-k3` or `gemini-example` with the ID you selected. The commands include response headers so you can find `X-Request-Id` for troubleshooting.

### OpenAI Chat Completions

```bash
printf 'Authorization: Bearer %s\n' "$ZOOWAY_API_KEY" |
  curl -sSi -H @- -H 'Content-Type: application/json' "$GATEWAY/v1/chat/completions" \
    -d '{"model":"kimi-k3","messages":[{"role":"user","content":"Reply OK"}],"max_tokens":128}'
```

For streaming, add `"stream":true` to the request object and `-N` to curl.

### OpenAI Responses

```bash
printf 'Authorization: Bearer %s\n' "$ZOOWAY_API_KEY" |
  curl -sSi -H @- -H 'Content-Type: application/json' "$GATEWAY/v1/responses" \
    -d '{"model":"kimi-k3","input":"Reply OK","max_output_tokens":128}'
```

### Anthropic Messages

```bash
printf 'x-api-key: %s\n' "$ZOOWAY_API_KEY" |
  curl -sSi -H @- -H 'Content-Type: application/json' -H 'anthropic-version: 2023-06-01' \
    "$GATEWAY/v1/messages" \
    -d '{"model":"kimi-k3","messages":[{"role":"user","content":"Reply OK"}],"max_tokens":128}'
```

### Gemini generateContent

Choose a Gemini publication with a single path segment. This route takes the model ID in the URL, so names containing `/` cannot be used here.

```bash
printf 'x-goog-api-key: %s\n' "$ZOOWAY_API_KEY" |
  curl -sSi -H @- -H 'Content-Type: application/json' \
    "$GATEWAY/v1beta/models/gemini-example:generateContent" \
    -d '{"contents":[{"role":"user","parts":[{"text":"Reply OK"}]}],"generationConfig":{"maxOutputTokens":128}}'
```

## Check the result

Use the request ID to match a response to the team's inference log and billing detail. A reasoning model may exhaust a short output limit before it produces visible text. Check the finish reason and usage before increasing the limit or sending another request.

If an ID is missing, check the selected team, the key's allowlist and the publication. A converted protocol also needs permission on both the team and the key. If a call times out, check its status before retrying. An upstream may already have processed it.

Run `unset ZOOWAY_API_KEY` when you finish. When asking for help, share only the request ID, timestamp and redacted error. Keep credentials and message bodies private.

[Guides](README.md) · [Deployment](deployment.md) · [Environment Variables](configuration.md) · [Security](../SECURITY.md)
