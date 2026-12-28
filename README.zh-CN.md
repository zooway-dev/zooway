<div align="center">
  <p>
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="assets/zooway-wordmark-dark.svg">
      <img src="assets/zooway-wordmark.svg" width="233" height="48" alt="Zooway">
    </picture>
  </p>
  <p><strong>面向企业自建和对外收费 API 的开源 AI 网关</strong></p>
  <p><a href="docs/benchmarks.zh-CN.md">Chat SSE 历史通过档</a> · 纯转发目标 13,250 TPS · 预付租约与 PostgreSQL 扣款目标 3,300 TPS</p>
  <p>
    <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache_2.0-1E4B7A.svg" alt="Apache-2.0"></a>
    <img src="https://img.shields.io/badge/JVM-Kotlin_%2F_JDK_21+-3474AD.svg" alt="Kotlin / JDK 21+">
    <img src="https://img.shields.io/badge/UI-Vue_3-132A4A.svg" alt="Vue 3">
    <img src="https://img.shields.io/badge/Ledger-PostgreSQL_15-475569.svg" alt="PostgreSQL 15">
  </p>
  <p>
    <a href="https://github.com/zooway-dev/zooway/actions/workflows/backend-boundaries.yml?query=branch%3Amain"><img src="https://github.com/zooway-dev/zooway/actions/workflows/backend-boundaries.yml/badge.svg?branch=main" alt="主分支后端 CI"></a>
    <a href="https://github.com/zooway-dev/zooway/actions/workflows/frontend-ci.yml?query=branch%3Amain"><img src="https://github.com/zooway-dev/zooway/actions/workflows/frontend-ci.yml/badge.svg?branch=main" alt="主分支前端 CI"></a>
    <a href="https://github.com/zooway-dev/zooway/releases/latest"><img src="https://img.shields.io/github/v/release/zooway-dev/zooway" alt="最新发布版本"></a>
  </p>
  <p>
    <a href="https://zooway-dev.github.io/zooway/zh/"><strong>在线手册</strong></a> ·
    <a href="https://zooway-dev.github.io/zooway/demo/portal/"><strong>租户门户演示</strong></a> ·
    <a href="https://zooway-dev.github.io/zooway/demo/control/"><strong>运营后台演示</strong></a>
  </p>
  <p>
    <a href="docs/README.zh-CN.md">文档</a> ·
    <a href="docs/deployment.zh-CN.md">快速部署</a> ·
    <a href="docs/upgrade.zh-CN.md">升级与回退</a> ·
    <a href="docs/configuration.zh-CN.md">环境变量</a> ·
    <a href="docs/quickstart-api.zh-CN.md">API 接入</a> ·
    <a href="docs/benchmarks.zh-CN.md">容量实测</a> ·
    <a href="docs/roadmap.zh-CN.md">路线图</a> ·
    <a href="README.md">English</a>
  </p>
</div>

## 为什么选择 Zooway

给应用一个稳定的模型调用名，在后台统一管理上游、授权和定价。对话请求启用故障重试后，如果还未向客户端提交响应，网关可按规则切换至其他可用线路。运营人员可分别核对每次尝试的采购成本和最终交付的一笔对客费用。缺少用量时保留待核状态。

| 谁来使用 | 要核对的结果 |
| --- | --- |
| [公司内部员工](docs/deployment.zh-CN.md#operator-internal) | 手动同步目录前预览变动。给部门授权后，查看员工用量和站点采购成本。员工无需充值。 |
| [个人付费用户](docs/deployment.zh-CN.md#operator-b2c) | 检查支付渠道能否下单，核对实付订单、钱包入账和首笔调用扣款。从经营首页直达异常订单和相关账单。 |
| [签约客户](docs/deployment.zh-CN.md#operator-b2b) | 逐项检查主备线路的采购缺价，核对授信调整前后的额度，按原凭证号查充值或回款。 |

[租户门户演示](https://zooway-dev.github.io/zooway/demo/portal/)和[运营后台演示](https://zooway-dev.github.io/zooway/demo/control/)在浏览器中使用示例数据。请勿在演示页输入真实凭据。实际调用请使用自己部署的站点。

## 快速开始

> [!IMPORTANT]
> 本文介绍 **v0.0.4**。安装器默认拉取最新的正式镜像。请在[发布页](https://github.com/zooway-dev/zooway/releases)核对与部署版本匹配的标签，或[从当前源码构建](#build-from-source)并在隔离环境体验。
>
> **已有运行中的站点？** 从 v0.0.3 升级可直接更换应用镜像，沿用 V2，无需数据库迁移。从 v0.0.2 升级仍需执行 V2。请按[升级与回退指南](docs/upgrade.zh-CN.md)摘流排空，备份 PostgreSQL、`.env` 和持久化数据，保留原凭据。

### 使用 Docker 安装新站

在 Linux 或 macOS 上准备 Docker Engine 25.0+ 和 Compose v2.20.2+。官方镜像支持 `linux/amd64`。使用 Apple Silicon 等 ARM64 主机时，请先确认 Docker 能模拟运行该架构。

```bash
curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | bash
```

安装器默认使用 `~/.zooway`，启动独立的 PostgreSQL 15 容器，数据保存在持久化卷中。Windows、手动安装、宿主机数据目录、外置数据库和三服务部署见[部署指南](docs/deployment.zh-CN.md#quick-install)。

下文地址用于在 Docker 主机上访问。邀请远端成员前，请先[配置 HTTPS 入口](docs/deployment.zh-CN.md#branding-and-config)，分享成员可访问的门户地址。

### 从上游回复到成员可用

1. **运营后台** — 打开 `http://127.0.0.1:8080/control/`，选择[首次初始化](docs/deployment.zh-CN.md#first-time-setup)。按安装器提示在私密终端中读取引导令牌，设置运维密码，点 **完成初始化** 自动登录。
2. **试用上游** — 在[初始化引导](docs/deployment.zh-CN.md#quick-upstream)选择供应商和对话模型。获取模型清单不会发起对话。按需点 **发送测试消息**，只向所选线路发一次，采购费用由站点承担。新站可以先试用再发布。从 v0.0.2 升级的站点须先发布并单独授权诊断团队。
3. **发布模型** — 选择使用场景，点 **进入工作台**。从工作台接着操作，或打开 **模型发布 → 快速接入**，核对完整调用名与协议，[预览并确认发布](docs/deployment.zh-CN.md#publish-and-deliver)。新发布默认对游客隐藏。
4. **交付给成员** — 核对价格，单独为团队开通访问。给部门或客户团队授权后，在 **成员接入说明** 中点 **复制说明**，核对门户地址、团队、完整调用名和协议再分享。供应商密钥由站点保管。
5. **租户门户** — 成员用自己的账号登录 `http://127.0.0.1:8080/portal/`。首位管理员如要使用关联账号，可在后台顶栏点 **去门户**，按提示设置独立的门户密码，确认该账号已加入目标团队。

打开 **控制台 → 工作台总览 → 快速接入**，选定团队、模型和协议。付费团队先核对价格。点 **先在线体验**，无需个人 Key，手动发送后才会发起请求。使用软件或 SDK 时，点[接入我的软件](docs/quickstart-api.zh-CN.md#personal-key)，使用当前团队下本人的 Key。

### 发起第一次调用

以下示例使用 OpenAI Python SDK（`python3 -m pip install -U openai`）和本机 Chat 入口。按提示输入已授权的完整调用名，在隐藏输入提示处粘贴个人 Key。连接远端站点时，先从门户核对并替换 HTTPS 基址。**实际调用可能收费。**

```python
from getpass import getpass
from openai import OpenAI

model = input("Chat 公开调用名：")
client = OpenAI(
    base_url="http://127.0.0.1:8080/gateway/v1",
    api_key=getpass("个人 API Key："),
    max_retries=0,
)
response = client.chat.completions.with_raw_response.create(
    model=model,
    messages=[{"role": "user", "content": "只回复 OK"}],
    max_tokens=128,
)
print(response.headers.get("X-Request-Id"))
print(response.parse().choices[0].message.content)
```

调用成功后，脚本先输出请求号（`X-Request-Id`），再显示模型回复。把第一行粘贴到门户 **本人请求号** 中，[核对用量或费用](docs/quickstart-api.zh-CN.md#first-bill)。超时时先查原请求再决定是否重试。[首次调用指南](docs/quickstart-api.zh-CN.md#check-access)另有免费授权检查、curl、Responses、Messages 和 Gemini 示例。

---

<p align="center">
  <a href="assets/portal-models-zh.png">
    <img src="assets/portal-models-zh.png" alt="租户门户模型广场的厂商筛选、上下文窗口和示例单价" width="100%">
  </a>
</p>

## 支持的协议与上游

实际可用范围取决于模型发布、线路能力、团队授权和 Key 限制。

| 类别 | 覆盖范围 |
| --- | --- |
| 对话 | OpenAI Chat Completions 与 Responses、Anthropic Messages、Google Gemini。支持的线路可返回 JSON 或流式响应。 |
| [出站策略](docs/configuration.zh-CN.md#outbound-policy) | 按实际出站协议改写请求字段、收紧输出上限。可按完整头名或受控前缀透传，如 `x-stainless-*` 请求头和 `x-ratelimit-*` 响应头，也可用内置生成器写入时间和标识。 |
| 其他接口 | 向量、重排、语音合成和转写、图像与视频生成、实时语音 WebSocket、离线 Batch。可用供应商和计费单位随任务类型而定。 |
| 国际上游 | OpenAI、Anthropic、Google Gemini、Amazon Bedrock、Google Vertex AI、Azure OpenAI、Microsoft Foundry、OpenRouter。 |
| 国内与兼容上游 | 阿里云百炼、火山方舟、DeepSeek、月之暗面 Kimi、智谱 Z.AI、vLLM 和 SGLang 等兼容接口。 |
| 选路 | 同一调用名可接多个上游，可选业务池和[按 Key 设置选路策略](docs/quickstart-api.zh-CN.md#routing)。协议转换须已发布，且团队与 Key 均允许。跨型号切换须明确批准，限符合条件的无状态原生文本请求。 |

## 容量实测

2026 年 12 月 17 日在 Linux 上使用本地模拟上游，返回 501 字节的 Chat SSE 正文。每个 JVM 和 PostgreSQL 分别限 **2 个物理核、4 GiB 内存**。单机一体运行 1 个 JVM，微服务运行 3 个。每档按目标请求速率计分 **120 秒**。纯转发关闭计费和诊断，实时扣款使用 **`leased` 预付租约**和全量诊断。采用默认的 `strict` 逐笔预扣时需另测容量。

| 部署 | 场景 | 上下文\* | 通过目标 TPS | 失败目标 TPS | SSE P95/P99 ms | 说明 |
| --- | --- | --- | ---: | ---: | ---: | --- |
| 单机 | 纯转发 | `limited` | 11,250 | 11,500 | 82.2 / 125.4 | 单个 2 核 JVM |
| **微服务** | **纯转发** | `limited` | **13,250** | 13,500 | **140.6 / 439.9** | **纯转发最高通过档** |
| 单机 | 纯转发 | `auto` | 9,000 | 9,250 | 174.5 / 256.3 | 自动链路上下文 |
| 微服务 | 纯转发 | `auto` | 10,750 | 11,000 | 149.5 / 286.1 | 自动上下文 · 0 Full GC |
| 单机 | 实时扣款 | `auto` | 2,700 | 2,800 | 80.8 / 205.5 | 核销 324,000 笔 |
| **微服务** | **实时扣款** | `auto` | **3,300** | 3,400 | **10.8 / 35.8** | **核销 396,000 笔** |

两组实时扣款最高通过档合计在 PostgreSQL 逐笔核销 **72 万笔请求**。微服务在 3,300 TPS 目标档的最后 80 秒平均每秒实际扣款约 3,199 笔。升至 3,400 TPS 后，所有流均交付完成，但入账速度已跟不上。以上历史数据不包含模型推理、公网延迟和 TLS 开销。条件、通过门槛与复跑步骤见[容量实测报告](docs/benchmarks.zh-CN.md)。

<details>
<summary><strong>* 上下文传递</strong></summary>

默认的 `SPRING_REACTOR_CONTEXT_PROPAGATION=auto` 会跨异步算子传递日志与追踪上下文。改为 `limited` 后部分日志不再自动携带上下文字段，显式的请求号与账务标识仍保留。

</details>

另有两项独立测试，分别测量 [500 TPS 下 Messages → Chat 的延迟](docs/benchmarks.zh-CN.md#messages-chat)和[构建请求、上报日志的内存分配](docs/benchmarks.zh-CN.md#allocations)。两者均未测定系统吞吐上限。

## 界面预览

门户与后台统一使用 Zooway 雾海蓝，弹窗和多列编辑表单的标签放在输入框上方。管理员可在右侧抽屉调整路由池候选顺序和权重。登录前即可切换中英文。点击图片可放大，团队、价格与用量均为示例数据。

<table>
  <tr>
    <th width="50%">模型详情 · 渠道别名与价目</th>
    <th width="50%">运营后台 · 营收、采购与毛利</th>
  </tr>
  <tr>
    <td><a href="assets/portal-model-detail-zh.png"><img src="assets/portal-model-detail-zh.png" width="400" alt="Kimi K3 的渠道别名 bailian/kimi-k3、三种原生协议和人民币示例单价"></a></td>
    <td><a href="assets/control-cost-analytics-zh.png"><img src="assets/control-cost-analytics-zh.png" width="400" alt="对客营收、采购成本与毛利分析"></a></td>
  </tr>
  <tr>
    <th width="50%">全部账单 · 逐笔核对</th>
    <th width="50%">存储运维 · 数据保留与分区清理</th>
  </tr>
  <tr>
    <td><a href="assets/control-billing-requests-zh.png"><img src="assets/control-billing-requests-zh.png" width="400" alt="逐笔查看请求号、公开模型、账单状态与应收金额"></a></td>
    <td><a href="assets/control-cluster-storage-zh.png"><img src="assets/control-cluster-storage-zh.png" width="400" alt="PostgreSQL 日分区与历史数据清理"></a></td>
  </tr>
</table>

## 系统架构

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/architecture-zh-dark.svg">
    <img src="assets/architecture-zh.svg" alt="Zooway 系统架构，含 Gateway、Protocol、Control、PostgreSQL 15 与可选 Kafka、Elasticsearch、Prometheus" width="100%">
  </picture>
</p>

Gateway 负责入口鉴权和选路，Protocol 调用上游并采集用量，Control 管理授权、定价和 PostgreSQL 账务。三个服务可在同一个 JVM 运行，也可[独立部署](docs/deployment.zh-CN.md#scale-out)。

完整计费时，节点默认先将账务记录写到本地磁盘，再直传 Control。可选用 NFS 共享账务存储、Kafka 传递事件、Elasticsearch 检索归档、Prometheus 采集指标。处理敏感数据前请核对[采集与留存策略](docs/deployment.zh-CN.md#branding-and-config)。请求正文与拼合回答默认保留 30 天。

<a id="build-from-source"></a>
### 从源码构建本地预览

在独立测试环境体验当前源码时，请使用干净的部署目录、全新的 Compose 项目名与数据卷，确保 8080 端口空闲。安装 Docker 和 Compose 后，从仓库根目录执行以下命令。

```bash
cd deploy/standalone
bash init-env.sh
docker compose -p zooway-preview -f compose.yaml -f compose.build.yaml up -d --build --wait
```

首次初始化时留在此目录，用私密终端运行 `docker compose -p zooway-preview -f compose.yaml exec -T app printenv CONTROL_ACCOUNTS_ADMIN_TOKEN` 读取引导令牌，后续管理也请沿用同一项目名。

<details>
<summary><strong>分别构建与测试各应用 · JDK 21 · Node.js 20.19+ / 22.12+ · Python 3</strong></summary>

```bash
# 从仓库根目录构建并测试全部后端模块
./mvnw -Dmaven.build.cache.enabled=false clean package

# 单模块及其依赖（Windows 请使用 .\mvnw.cmd）
./mvnw -pl gateway -am clean package
./mvnw -pl control -am clean package
./mvnw -pl protocol -am clean package
./mvnw -pl common -am clean package

# 测试并构建两个 Vue 3 前端
(cd portal-fe && npm ci && node --test test/*.test.mjs ../tests/ui_i18n_test.mjs && npm run build)
(cd control-fe && npm ci && node --test test/*.test.mjs ../tests/ui_i18n_test.mjs && npm run build)
```

运行 Control 集成测试时，请使用**专用测试环境**，按需配置 `CONTROL_TEST_JDBC_URL`、`CONTROL_TEST_DB_USER`、`CONTROL_TEST_DB_PASSWORD`、`CONTROL_TEST_ELASTICSEARCH_URL` 和 `CONTROL_TEST_REPACK_BIN`。缺少依赖时，相关测试可能跳过。另见[测试命令](tests/README.md#quick-commands)。

Gateway 运行在 8080 时，可用 `npm --prefix portal-fe run dev` 在 5173 端口启动门户，用 `npm --prefix control-fe run dev` 在 5174 端口启动后台。

</details>

## 部署支持与联系

- 通过 [GitHub Issues](https://github.com/zooway-dev/zooway/issues) 反馈问题与需求，在 [GitHub Discussions](https://github.com/zooway-dev/zooway/discussions) 讨论设计
- [私密上报安全漏洞](SECURITY.md)
- 私有部署、上游渠道定制与架构咨询请[联系维护者](mailto:roamingchou@gmail.com)
- 友情链接: [LINUX DO](https://linux.do/)

本项目采用 [Apache-2.0 许可证](LICENSE)。
