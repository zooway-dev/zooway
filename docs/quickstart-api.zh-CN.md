# 首次调用与对账指南

[English](quickstart-api.md) · 简体中文 · [使用手册](README.zh-CN.md)

向站点管理员获取网关地址和已授权模型的团队账号；如果你正在自己部署 Zooway，请先完成[部署与首次配置](deployment.zh-CN.md#first-time-setup)。

<a id="first-request"></a>
## 1. 准备团队与 API Key

1. 登录租户门户，进入**工作台总览**，先确认顶栏选中的是目标团队（团队决定扣款钱包和可用模型，账单时间以页面标注的时区为准）。
2. 在**模型广场**查看可用模型与协议。如果同一张模型卡片下归并了多个线路，点开[模型详情](../assets/portal-model-detail-zh.png)查看**可用渠道别名**——例如 `kimi-k3` 与 `bailian/kimi-k3` 可能对应不同上游、协议和定价，且授权互不继承，调用时请按原样填写完整名称（含斜杠）。
3. 进入 **API Keys → 新建 API Key**，按需收窄可见模型和预算上限。密钥（`sk-...`）生成后**仅展示一次**，请立即妥善保存；若在左侧**在线体验**使用个人 Key，也需手动粘贴完整值（脱敏前缀无法鉴权）。

> [!TIP]
> 随时点击门户右上角**帮助**即可继续或重看首次引导，也可跳过。站内内置了调用、查账和脱敏报障说明——即使管理员替换或隐藏了外部手册、或处于无法访问公网的内网环境，仍可直接使用。引导不会替你自动发请求。

## 2. 零费用校验 Key 权限

先拉取一次模型列表确认 Key 有效且能看到目标模型。该接口不触发推理，不产生费用。

以下示例适用于 Linux / macOS Bash（用 `read -s` 隐藏输入并通过 `curl -H @-` 从标准输入传递请求头，避免密钥进入命令历史和进程列表；远程部署请将地址换为实际 HTTPS 网关地址）：

```bash
GATEWAY=http://127.0.0.1:8080/gateway
read -r -s -p 'Team API key: ' ZOOWAY_API_KEY
printf '\n'
printf 'Authorization: Bearer %s\n' "$ZOOWAY_API_KEY" |
  curl -sSi -H @- "$GATEWAY/v1/models"
```

返回 `HTTP 200` 且 `data[].id` 包含目标模型，即表示鉴权与授权就绪。请使用**团队 API Key**（运营会话、初始化令牌和上游供应商密钥均不可用于模型调用）。

## 3. 发送第一条模型请求

> [!WARNING]
> 下方示例都会触发真实上游推理并按站内定价计费。请先将 `deepseek-flash` 或 `gemini-example` 替换为你已获授权的模型 ID。

### 使用 OpenAI Python SDK（最快上手）

安装新版 `openai` 包（`python3 -m pip install -U openai`），将下面的示例保存为 `first_call.py`。它沿用上一步的网关地址和团队 Key，打印请求 ID 和回答，方便你核对账单。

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
    messages=[{"role": "user", "content": "只回复 OK"}],
    max_tokens=128,
)
print(response.headers.get("X-Request-Id"))
print(response.parse().choices[0].message.content)
```

在第 2 步的同一 Bash 终端里运行，两个变量只传给本次 Python 进程。

```bash
GATEWAY="$GATEWAY" ZOOWAY_API_KEY="$ZOOWAY_API_KEY" python3 first_call.py
```

### 使用 curl 调试各协议

以下命令开启了 `-i` 输出响应头，便于直接复制 `X-Request-Id` 用于后续对账与排障。

#### OpenAI Chat Completions

```bash
printf 'Authorization: Bearer %s\n' "$ZOOWAY_API_KEY" |
  curl -sSi -H @- -H 'Content-Type: application/json' "$GATEWAY/v1/chat/completions" \
    -d '{"model":"deepseek-flash","messages":[{"role":"user","content":"Reply OK"}],"max_tokens":128}'
```

如需流式输出，在请求体中加入 `"stream":true`，并给 `curl` 加上 `-N`。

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

Gemini 协议将模型名直接拼在 URL 路径中，请选择不含斜杠 `/` 的单一路径段模型 ID：

```bash
printf 'x-goog-api-key: %s\n' "$ZOOWAY_API_KEY" |
  curl -sSi -H @- -H 'Content-Type: application/json' \
    "$GATEWAY/v1beta/models/gemini-example:generateContent" \
    -d '{"contents":[{"role":"user","parts":[{"text":"Reply OK"}]}],"generationConfig":{"maxOutputTokens":128}}'
```

验证结束后，记得执行 `unset ZOOWAY_API_KEY` 清理当前终端里的环境变量。

<a id="first-bill"></a>
## 4. 核对你的首笔账单

1. 从响应头复制 `X-Request-Id`，在租户门户进入 **钱包与账单 → 请求计费明细**，粘贴到 **本人请求号** 中查询（支持查询当前团队下你本人发起的历史记录，即使对应 Key 后来已被撤销）。
2. **核对模型、时间与用量**：Token 数以最终交付的那次尝试为准；图片、视频等按原生单位计费时，请在团队账单分项中核对；上游未返回用量时显示为未知。
3. **核对实扣与冻结状态**：
   - **预付团队**：请求发起时会临时冻结可用余额，请确认冻结已结算或释放后再对照钱包流水；
   - **后付团队**：应收金额与已回款记录分开核算；
   - 若记录处于「待核」或暂未同步，请先保留请求号确认状态，**不要仅因账单尚未出现就直接重试**。

> [!TIP]
> **两个常见排查点**：
> - **模型未出现在列表或报无权限**：依次检查顶栏团队、API Key 模型白名单和模型是否已发布；跨协议调用需要**团队和 Key 两级**均已放行协议转换。
> - **推理模型输出为空或请求超时**：推理型模型在 `max_tokens` 偏小时可能把额度全消耗在思考过程，调大上限前请先在推理详情中核对 `finish_reason` 与用量；请求超时后重试前请先查账单或任务状态，上游可能已执行完毕。

<a id="support"></a>
## 5. 脱敏报障模板

遇到异常扣款或调用故障时，可在门户点击**复制报障信息**生成脱敏摘要，核对后再通过站点的私密支持渠道发给管理员：

- 请求号（`X-Request-Id`）、当地时间与时区、公开模型名
- 使用协议、HTTP 响应状态、脱敏后的错误提示
- 预期与实际用量、金额、币种、冻结状态

> [!CAUTION]
> 提交前务必去掉 API Key、会话令牌、请求正文、模型回答和个人隐私数据。管理员可对照[站长查账指南](deployment.zh-CN.md#operator-guide)进一步定位。

[使用手册](README.zh-CN.md) · [部署与首次配置](deployment.zh-CN.md) · [环境变量参考](configuration.zh-CN.md) · [安全策略](../SECURITY.md)
