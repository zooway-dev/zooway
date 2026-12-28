# 首次调用与对账指南

[English](quickstart-api.md) · 简体中文 · [使用手册](README.zh-CN.md)

团队已获授权后，请准备门户地址、登录方式、完整调用名和支持的协议。自建新站请先完成[首次配置](deployment.zh-CN.md#first-time-setup)和[发布授权](deployment.zh-CN.md#publish-and-deliver)。在线演示使用示例数据，无法验证真实 Key 或扣款。

<a id="first-request"></a>
## 1. 选择团队与模型

1. 登录门户（本机默认 `http://127.0.0.1:8080/portal/`），进入 **控制台 → 工作台总览**。属于多个团队时先选定团队。若尚未加入任何团队，请管理员添加你，再点 **刷新团队授权**。
2. 在 **快速接入** 选择已授权的对话模型和协议。可在 **模型广场** 打开模型详情，查看 **可用渠道别名**。例如 `kimi-k3` 和 `bailian/kimi-k3` 的线路、协议、价格和授权都可能不同。请完整复制调用名，包括斜杠。
3. **内部部门**记录用量，不向员工收费。使用**个人团队或签约客户团队**时，发送前请核对适用价、币种、可用余额或授信额度。输入敏感数据前先确认[正文留存策略](deployment.zh-CN.md#branding-and-config)。

![从模型广场的详情页核对调用名与渠道别名](../assets/portal-model-detail-zh.png)

[查看模型详情大图](../assets/portal-model-detail-zh.png)

**首位管理员如何登录门户？** 浏览器初始化时只设置运维密码。进入后台工作台，在顶栏点 **去门户**，按提示验证当前运维密码，再设置一个不同的门户密码。关联账号也需要加入目标部门或团队。

已有本地门户密码时，可在 **个人设置** 或 **个人与团队设置** 的 **账号安全** 中点 **修改登录密码**。修改后所有设备均需重新登录门户。仅使用单点登录的账号由身份源管理密码。

### 先在线体验

选原生协议，点 **先在线体验**，无需个人 Key。手动发送一条短消息，保留请求号，直接[核对回执](#first-bill)，可跳过第 2、3 步。要验证某把个人 Key 及其限制，请选 **用我的 Key 试调**。

> [!TIP]
> 若从在线体验或接入软件发起充值，请在两小时内用同一账号和团队返回，核对原订单。确认到账后，先复核价格，再选择是否继续。回跳不会自动发消息或签发 Key。

<a id="personal-key"></a>
### 签发个人 API Key 接入软件

1. 点 **接入我的软件**，在右侧抽屉中[预览配置](#client-setup)。已有匹配的 Key 且保存了完整密钥时，可以直接使用。点 **为此模型新建 Key** 会先把当前调用名加入白名单。若从 **API Keys → 新建 API Key** 直接创建，未指定模型时默认可用团队授权的全部模型。
2. 填写 Key 名称并展开 **高级设置**。试用可选 **1 小时** 或 **1 天**（从提交时起算，1 天为 24 小时）。选择 **指定到期时间** 时，按标签标明的时区填写。按一次 `Esc` 先收起日期选择器。按需限制模型、来源 IP 和速率。商业团队还可设置 Key 金额预算。
3. 点 **签发 API Key**，离开结果页前妥善保存完整密钥。**完整密钥只在这里显示一次。** 签发结果不明时先核对本人的 Key 列表，避免重复签发。密钥遗失或泄露时请撤销并重新签发。

<a id="routing"></a>
### 核对选路设置

- 门户新建 Key 默认勾选 **开启有序故障重试** 和 **开启渠道亲和**。同一把 Key 使用相同调用名、协议和业务标识时，亲和会优先选用之前成功且当前仍可用的线路。亲和依赖有序重试，可在 **高级设置** 关闭。已有 Key 沿用原设置。直接调用签发接口时，省略这两项则默认都关闭。
- **协议转换**在新团队和新签发的普通 Key 上默认开启。只有发布了转换线路，且团队和 Key 都允许时才会转换。某协议只有转换线路时，请使用符合条件的个人 Key，或换用原生协议在线体验。
- **`X-Business-Id` 为可选请求头。** 以下示例走默认线路。只有管理员分配了具名业务池时，才按分配的标识在模型列表和推理请求里加上类似 `-H 'X-Business-Id: support'` 的参数。标识区分大小写。未知或无权使用的业务池可能导致模型不可见或调用返回 `404`。Key 的业务标签不参与选池。

**v0.0.4 的线路适配由站长配置。** 同一个调用名换站后，网关会按新线路的[出站策略](configuration.zh-CN.md#outbound-policy)重新处理原请求。若某个 SDK 需要额外请求头，请把所需的头名告诉站长。不要在自定义头或参数里复制密钥。

<a id="check-access"></a>
## 2. 免费检查 Key 授权

用当前团队下本人的 API Key 拉取模型列表。门户会话、运营会话、初始化令牌和上游供应商密钥都不能用来直接调用模型。获取列表不发起推理，也不产生模型费用。

在 Bash 中将 `GATEWAY` 换成已核实的网关根地址，末尾**不要加 `/v1`**。除本机回环地址外请使用 HTTPS。出现隐藏输入提示时再粘贴密钥。以下命令从标准输入读取鉴权头，避免密钥进入命令历史或 curl 的进程参数。

```bash
GATEWAY=http://127.0.0.1:8080/gateway
IFS= read -r -s -p 'Personal API key: ' ZOOWAY_API_KEY
printf '\n'
printf 'Authorization: Bearer %s\n' "$ZOOWAY_API_KEY" |
  curl -sSi -H @- "$GATEWAY/v1/models"
```

返回 `HTTP 200` 且 `data[].id` 包含完整调用名，说明 Key 至少可以通过一个接口看到该模型。目标协议、余额、预算和上游状态仍需单独核对。

## 3. 发送第一条模型请求

> [!WARNING]
> 以下方式选一种即可。客户端可能发出多次请求，每次都可能计费。请将示例中的调用名换成你获授权且支持对应协议的名称。

<a id="client-setup"></a>
### 接入我的软件

在 **接入我的软件** 中核对网关域名、端口和模型名，再将配置合并到客户端。门户模板中 Claude Code 使用 Messages，Codex 使用 Responses，OpenCode 使用 OpenAI Chat。若没有兼容的调用名，请切换协议或联系管理员核对授权。

- 在 OpenCode 中操作一次可能发出多笔请求，请按请求号逐笔核对。
- 预付团队请先向管理员确认渠道支持客户端发送的功能。Codex 可能声明使用联网搜索，即使模型最终未使用，也需要预先配置搜索单价。若渠道不接受 Claude Code 发送的实验选项，可用 `CLAUDE_CODE_SIMPLE=1 CLAUDE_CODE_DISABLE_EXPERIMENTAL_BETAS=1 claude` 测试基础文本对话。这会限制本次会话的功能。

默认模板用占位符。命令行请通过环境变量提供密钥，图形客户端只在专用密钥栏填写。**不要把完整 Key 粘进终端命令、共享配置或代码仓库。**

只有签发当次的结果页提供 **复制含新 Key 的配置**。使用 OpenAI Chat 调用名时，可在结果页选择 OpenCode，核对目标地址并确认剪贴板风险。此功能需要浏览器允许安全写入剪贴板，目标地址须为 HTTPS 或同源本机回环地址。仅将这份 JSON 合入本机私有的 `opencode.jsonc`，不满足条件时使用占位符模板。离开结果页或切换账号后，页面会清除明文，但剪贴板历史或同步副本可能仍在。

<a id="antigravity-cli"></a>
#### Antigravity CLI (agy)

选择 **Antigravity CLI (agy)**，按调用名支持的协议选 OpenAI Chat 或 Gemini 原生协议。沿用第 2 步同一 Bash 会话，将 `<PUBLIC_MODEL>` 换成一个准确的调用名。以下配置只对新启动的进程生效，不写入全局配置。

```bash
model='<PUBLIC_MODEL>'
AGY_LLM_GATEWAY_URL="$GATEWAY" \
AGY_LLM_GATEWAY_API_KEY="$ZOOWAY_API_KEY" \
AGY_LLM_GATEWAY_WIRE_PROTOCOL=openai \
AGY_LLM_GATEWAY_MODELS="$model" \
  agy --model "$model"
```

`AGY_LLM_GATEWAY_URL` 指向网关根地址（通常以 `/gateway` 结尾），不要重复附加 `/v1`。除本机回环地址外请使用 HTTPS。两种协议都使用 Bearer 鉴权。模型列表用逗号分隔，请选不含逗号的调用名。

| `AGY_LLM_GATEWAY_WIRE_PROTOCOL` | agy 请求的相对路径 | 选择模型 |
| --- | --- | --- |
| `openai` | `/v1/chat/completions` | 使用已获授权的 OpenAI Chat 调用名，可带斜杠。 |
| `genai` | `/v1beta/models/{model}:streamGenerateContent?alt=sse` | 将示例中的 `openai` 换成 `genai`，选仅含英文字母、数字和 `-._~` 的单段名称。带斜杠时请改用支持 Chat 的线路或另选单段别名。 |

### 使用 OpenAI Python SDK

安装新版 `openai` 包（`python3 -m pip install -U openai`），将下面的示例保存为 `first_call.py`。它沿用上一步的网关地址和个人 Key，打印请求号和回答，便于核对。`max_retries=0` 关闭 SDK 自身的重试，网关仍按这把 Key 的设置决定是否换站。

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

沿用第 2 步的 Bash 会话，任选一个示例。`-i` 会显示响应头。保存 `X-Request-Id` 并检查正文里是否有回复。若直接复制了门户的 curl 示例，可自行加上 `-i` 查看响应头。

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

请在 URL 中将 `gemini-example` 换成可用单段路径表示的 Gemini 调用名，避免使用带斜杠 `/` 的名称。

```bash
printf 'x-goog-api-key: %s\n' "$ZOOWAY_API_KEY" |
  curl -sSi -H @- -H 'Content-Type: application/json' \
    "$GATEWAY/v1beta/models/gemini-example:generateContent" \
    -d '{"contents":[{"role":"user","parts":[{"text":"Reply OK"}]}],"generationConfig":{"maxOutputTokens":128}}'
```

验证结束后，执行 `unset ZOOWAY_API_KEY` 清除当前终端里保存密钥的变量。

<a id="first-bill"></a>
## 4. 核对首笔回执

回到同一团队的 **工作台总览 → 快速接入**。在线体验后，可从上次请求的入口查看。使用客户端时，将推理响应头 `X-Request-Id` 的值粘贴到 **本人请求号**。获取模型列表和查账也各有自己的请求号，请用原推理请求的号码。

若成功线路返回了 §x-ratelimit-*§ 等上游限流信息，它只反映该线路的情况。团队额度和费用请以门户为准。即使另有 §X-Upstream-Request-Id§，查账仍用网关的 §X-Request-Id§。

| 账号归属 | 查询入口 | 要核对的结果 |
| --- | --- | --- |
| 内部部门 | **核对用量** 或 **用量明细** | 查看交付结果和用量。正常完成的部门请求显示 **不计费**。 |
| 预付团队 | **查询本次费用** 或 **钱包与账单 → 请求计费明细** | 核对钱包实扣和币种，确认冻结已结算或释放。 |
| 后付团队 | **查询本次费用** 或 **钱包与账单 → 请求计费明细** | 核对应收。回款按团队和币种登记，不能据此判断某一笔请求已经收款。 |

按请求号只查当前团队下本人的请求，对应 Key 撤销后仍可查历史。核对调用名、协议、受理时间和时区。对话请求发生换站时，按最终交付的那次尝试核对用量和一笔客户费用。图片、视频、音频等按原生单位核对展示的分项。用量缺失时仍为未知。

回执完整无误且引导中出现 **确认已核对** 时，再点此按钮。在线体验和个人 Key 的进度分别记录。若已收起引导，可从顶栏 **帮助** 恢复。

![门户回执显示请求号、交付状态、用量和费用](../assets/setup-first-receipt-zh.png)

[查看回执大图](../assets/setup-first-receipt-zh.png)

### 先查原请求，再决定是否重试

| 你遇到的情况 | 下一步 |
| --- | --- |
| 模型不可见、返回 `403` 或 `404` | 核对成员资格、完整调用名的授权和 Key 白名单、有效期、来源 IP、协议及[选路设置](#routing)。 |
| Key 返回 `401` | 在 **API Keys** 核对状态。新签发的 Key 可能还在同步，稍后[重新拉取模型列表](#check-access)。已撤销或过期时换用有效 Key。 |
| 预算、余额或授信不足 | 分别核对 Key 预算、团队可用余额和冻结。充值后先查原订单，避免重复支付。后付团队请管理员核对授信、应收和回款。 |
| 预付调用报 `503`，诊断提示无法预扣 | 请站长[核对定价和模型上限](deployment.zh-CN.md#publish-and-deliver)，包括上下文窗口和最大输出。 |
| 超时、断连或回执待确认 | 保留请求号，点 **刷新用量** 或 **刷新费用**，不会重发请求。没有请求号时先按时间查询或联系管理员。 |
| 回复为空 | 若允许查看推理详情，请先检查 `finish_reason` 和用量。思考过程可能已经用尽输出上限。 |
| 回复提前结束或缺少预期的响应头 | 核对客户端的输出上限，请站长按原请求号检查实际线路的输出限制和响应头透传规则。上游也可能没有返回该头。 |

<a id="support"></a>
## 5. 脱敏报障模板

门户提供 **复制报障信息** 时，可先复制摘要，核对后再通过私密渠道发给管理员。只保留排查所需内容。

- 请求号（`X-Request-Id`）、当地时间与时区、公开调用名
- 使用协议、HTTP 响应状态、脱敏后的错误提示
- 预期与实际用量，涉及计费时附金额、币种和冻结状态

> [!CAUTION]
> 请勿直接转发完整请求头或响应头。去掉 API Key、密码、会话令牌、请求正文、模型回答和个人隐私数据。管理员可按[站长查账指南](deployment.zh-CN.md#operator-bill)追查原请求。

[使用手册](README.zh-CN.md) · [部署与首次配置](deployment.zh-CN.md) · [环境变量参考](configuration.zh-CN.md) · [安全策略](../SECURITY.md)
