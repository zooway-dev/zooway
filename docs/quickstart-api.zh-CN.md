# 首次调用指南

[English](quickstart-api.md) · 简体中文 · [文档目录](README.zh-CN.md)

向平台管理员获取网关地址和已授权模型的团队账号；如果是自己部署 Zooway，请先按[部署与首次配置指南](deployment.zh-CN.md#first-time-setup)完成初始化与团队授权。

## 零费用检查 Key 权限

登录租户门户，选中你的团队，打开 **API Keys → 新建 API Key**，按需限定可见模型和预算上限。密钥生成后仅展示一次，请立即保存。

以下示例使用 Bash 与 `curl`。远程部署时请将本机地址替换为实际 HTTPS 网关地址；使用交互式隐藏输入可避免密钥留在终端历史记录里：

```bash
GATEWAY=http://127.0.0.1:8080/gateway
read -r -s -p 'Team API key: ' ZOOWAY_API_KEY
printf '\n'
printf 'Authorization: Bearer %s\n' "$ZOOWAY_API_KEY" |
  curl -sSi -H @- "$GATEWAY/v1/models"
```

正常应返回 HTTP 200。查询模型列表不触发模型推理，也不产生费用。在返回的 `data[].id` 中任选一个模型，并在门户确认它支持的协议。接入 OpenAI 兼容 SDK 时，`base_url` 填 `$GATEWAY/v1`，密钥填**团队 API Key**（运营会话、引导令牌和上游供应商密钥不可用于模型调用）。

### 选择公开模型 ID 或渠道别名

模型广场可能把多个可用名称归并到同一张卡片下。点开[模型详情](../assets/portal-model-detail.png)，**可用渠道别名**会列出其他可选名称。例如 `kimi-k3` 与 `bailian/kimi-k3` 可对应不同上游线路、协议或定价；Key 获得其中一个授权并不自动包含另一个。调用时请在 JSON `model` 字段中按原样填写完整名称（含斜杠）。

## 发送第一条模型请求

**下方示例都会实际触发上游调用并计费。** 按客户端协议任选其一，将示例中的 `kimi-k3` 或 `gemini-example` 替换为你已获授权的模型 ID。命令开启 `-i` 输出响应头，便于拿到 `X-Request-Id` 排障。

### OpenAI Chat Completions

```bash
printf 'Authorization: Bearer %s\n' "$ZOOWAY_API_KEY" |
  curl -sSi -H @- -H 'Content-Type: application/json' "$GATEWAY/v1/chat/completions" \
    -d '{"model":"kimi-k3","messages":[{"role":"user","content":"Reply OK"}],"max_tokens":128}'
```

如需流式输出，在请求体中加入 `"stream":true`，并给 `curl` 加上 `-N`。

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

请选择不含斜杠的单一路径段 Gemini 模型 ID，因为该协议直接将模型名拼在 URL 路径中：

```bash
printf 'x-goog-api-key: %s\n' "$ZOOWAY_API_KEY" |
  curl -sSi -H @- -H 'Content-Type: application/json' \
    "$GATEWAY/v1beta/models/gemini-example:generateContent" \
    -d '{"contents":[{"role":"user","parts":[{"text":"Reply OK"}]}],"generationConfig":{"maxOutputTokens":128}}'
```

## 核对调用与账单

拿到响应头中的 `X-Request-Id` 后，可在门户或运营后台直接关联本次请求的推理日志与逐笔账单。推理型模型在输出上限偏小时可能把额度消耗在思考过程而未输出正文，调大上限前请先查看 `finish_reason` 与用量。

如果模型 ID 未出现在列表中，请依次核对当前所选团队、API Key 模型白名单以及模型是否已发布；跨协议转换还需要团队和 Key 两级均已放行。如果请求超时，重试前请先在账单或任务页确认状态，上游可能已执行完毕。

验证结束后执行 `unset ZOOWAY_API_KEY` 清理环境变量。向外求助时仅提供 `X-Request-Id`、时间戳和脱敏后的报错，切勿公开密钥与对话正文。

[文档目录](README.zh-CN.md) · [部署指南](deployment.zh-CN.md) · [环境变量参考](configuration.zh-CN.md) · [安全策略](../SECURITY.md)
