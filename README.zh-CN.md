<div align="center">
  <p>
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="assets/zooway-wordmark-dark.svg">
      <img src="assets/zooway-wordmark.svg" width="233" height="48" alt="Zooway">
    </picture>
  </p>
  <p><strong>高性能、可核账的开源 AI 网关</strong> — 2 核 JVM 实测 13,250 TPS 端到端 SSE 转发，3,300 TPS PostgreSQL 实时扣款。</p>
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
    <a href="docs/configuration.zh-CN.md">环境变量</a> ·
    <a href="docs/quickstart-api.zh-CN.md">API 接入</a> ·
    <a href="docs/benchmarks.zh-CN.md">容量实测</a> ·
    <a href="docs/roadmap.zh-CN.md">路线图</a> ·
    <a href="README.md">English</a>
  </p>
</div>

## 为什么选择 Zooway

我们拒绝拿不对账的空转微秒数据，假装带账高并发性能好。Zooway 公布的是带精准账务的真实压测性能，把吞吐与对账放在同一套生产标准下验收：单机一体能跑，微服务分布式能扛，断连不漏扣，换源不丢采购成本。

**不止于文本转发，原生支持图片、视频异步任务与双向实时语音 WebSocket 的真实费项计费与财务核销，开箱适配 AI 短剧与实时语音服务。** 同时把多租户门户、白牌配置、利润分析、运营后台与集群扩展这类同类产品通常做成付费企业版的功能，一并完整开源。

## 快速开始

### 使用 Docker 一键体验

> **镜像架构** — Zooway 官方镜像目前仅提供 `linux/amd64`（x86-64）版本。使用 Apple Silicon Mac 或其他 ARM64 主机时，请先确认 Docker 能模拟运行 `linux/amd64` 容器，或改用 x86-64 主机。

在装有 Docker Engine 25.0+ 和 Compose v2.20.2+ 的 Linux 或 macOS 终端运行以下命令。安装器会检查两者的版本，并启动 Zooway 与 PostgreSQL 15。

```bash
curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | bash
```

PostgreSQL 15 数据默认保存在独立持久化卷中，重建或升级容器不会丢失；如需挂载到宿主机数据盘，运行前指定 `ZOOWAY_PG_DATA=/data/zooway-pg` 即可。微服务分布式版、Windows、白牌与手动部署见[部署指南](docs/deployment.zh-CN.md#quick-install)。

- **运营后台**：`http://127.0.0.1:8080/control/` — 按[首次初始化与配置上游密钥教程](docs/deployment.zh-CN.md#first-time-setup)初始化管理员、配置上游密钥与团队授权
- **租户门户**：`http://127.0.0.1:8080/portal/` — 浏览模型广场、签发 API Key 与在线 Playground
- **兼容入口**：`http://127.0.0.1:8080/gateway/v1` — 改一行 `base_url` 即可接入，多协议示例见[首次调用指南](docs/quickstart-api.zh-CN.md)

### 发起第一次调用

```python
from openai import OpenAI

client = OpenAI(
    base_url="http://127.0.0.1:8080/gateway/v1",
    api_key="sk-your-team-key",
)

resp = client.chat.completions.create(
    model="deepseek-flash",  # 替换为你的 Key 已授权的模型 ID
    messages=[{"role": "user", "content": "Reply OK"}],
)
print(resp.choices[0].message.content)
```

<details>
<summary><strong>或用 <code>curl</code> 零依赖快速验证</strong></summary>

```bash
curl http://127.0.0.1:8080/gateway/v1/chat/completions \
  -H "Authorization: Bearer sk-your-team-key" \
  -H "Content-Type: application/json" \
  -d '{"model":"deepseek-flash","messages":[{"role":"user","content":"Reply OK"}]}'
```

</details>

---

<p align="center">
  <a href="assets/portal-models-zh.png">
    <img src="assets/portal-models-zh.png" alt="Zooway 租户门户模型广场：厂商筛选、协议标签与示例报价" width="100%">
  </a>
</p>

## 支持的协议与上游

<table>
  <tr>
    <th width="108">维度</th>
    <th>覆盖范围</th>
  </tr>
  <tr>
    <td><strong>入口协议</strong></td>
    <td>OpenAI Chat / Responses · Anthropic Messages · Google Gemini · Embeddings / Rerank · 图片与视频生成 · 实时语音 WebSocket · 离线 Batch</td>
  </tr>
  <tr>
    <td><strong>国际上游</strong></td>
    <td>OpenAI · Anthropic Claude · Google Gemini · Amazon Bedrock SigV4/Converse · Google Vertex AI ADC · OpenRouter</td>
  </tr>
  <tr>
    <td><strong>国内与兼容</strong></td>
    <td>阿里云百炼 · 火山方舟 · DeepSeek · 月之暗面 Kimi · 智谱 Z.AI · vLLM / SGLang 等任意兼容上游</td>
  </tr>
  <tr>
    <td><strong>路由与目录</strong></td>
    <td>原生透传、按需跨协议转换、多上游自动容灾与 <code>bedrock/claude-opus-5.5</code> 渠道别名；内置 52 个主流与多模态计费模板，支持随时自定义上架</td>
  </tr>
</table>

## 容量实测

以下为原生 Linux 实测数据：每个服务严限 **2 核**，每档跑满 **120 秒**端到端 Chat SSE，同时公布最高通过档与相邻失败档。

| 部署 | 场景 | 上下文\* | 通过 TPS | 失败 TPS | P95/P99 ms | 说明 |
| --- | --- | --- | ---: | ---: | ---: | --- |
| 单机 | 纯转发 | `limited` | 11,250 | 11,500 | 82.2 / 125.4 | 单 2 核 JVM 极限 |
| **微服务** | **纯转发** | `limited` | **13,250** | 13,500 | **140.6 / 439.9** | **纯转发最高吞吐** |
| 单机 | 纯转发 | `auto` | 9,000 | 9,250 | 174.5 / 256.3 | 自动链路上下文 |
| 微服务 | 纯转发 | `auto` | 10,750 | 11,000 | 149.5 / 286.1 | 自动上下文 · 0 Full GC |
| 单机 | 实时扣款 | `auto` | 2,700 | 2,800 | 80.8 / 205.5 | PG 钱包实时核销 |
| **微服务** | **实时扣款** | `auto` | **3,300** | 3,400 | **10.8 / 35.8** | **实时扣款最高 · 0 丢账** |

两档实时扣款压测共完成 **72 万笔 PostgreSQL 逐笔核销**，**0 丢账、0 死锁、0 Full GC**。完整机器规格、实扣速率、JFR 报告与复跑脚本见[容量实测](docs/benchmarks.zh-CN.md)。

<details>
<summary><strong>* 压测口径与上下文定义说明</strong></summary>

表中的 `上下文` 对应 `SPRING_REACTOR_CONTEXT_PROPAGATION` 配置：

- **`auto`（默认）**：跨异步算子自动传递 MDC 与全链路追踪上下文，适合完整排障与实时扣款场景。
- **`limited`**：关闭全局算子包装以换取更高的纯转发吞吐，业务显式追踪 ID 与账务标识不受影响。

</details>

## 界面预览

门户与后台首次打开时跟随浏览器语言，登录前后都可在右上角切换中英文。截图来自 v0.0.2 开发版，团队、价格与用量均为示例数据。

<table>
  <tr>
    <th width="50%">模型详情 · 渠道别名与价目</th>
    <th width="50%">运营后台 · 营收、采购与毛利</th>
  </tr>
  <tr>
    <td><a href="assets/portal-model-detail-zh.png"><img src="assets/portal-model-detail-zh.png" width="400" alt="Kimi K3 渠道别名与单价明细"></a></td>
    <td><a href="assets/control-cost-analytics-zh.png"><img src="assets/control-cost-analytics-zh.png" width="400" alt="对客营收、采购成本与毛利分析"></a></td>
  </tr>
  <tr>
    <th width="50%">账务中心 · 逐笔对账与充值</th>
    <th width="50%">存储运维 · 数据保留与分区清理</th>
  </tr>
  <tr>
    <td><a href="assets/control-billing-requests-zh.png"><img src="assets/control-billing-requests-zh.png" width="400" alt="逐笔账单、待核账单、异步任务与充值运维"></a></td>
    <td><a href="assets/control-cluster-storage-zh.png"><img src="assets/control-cluster-storage-zh.png" width="400" alt="PostgreSQL 日分区与历史数据清理"></a></td>
  </tr>
</table>

## 系统架构

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/architecture-zh-dark.svg">
    <img src="assets/architecture-zh.svg" alt="Zooway 系统架构：Gateway、Protocol、Control、PostgreSQL 15 与可选 Kafka、Elasticsearch、Prometheus" width="100%">
  </picture>
</p>

- **单机到微服务与可观测演进**：核心只需 **PostgreSQL 15** 即可单机一体启动；高并发场景拆分为 Gateway、Protocol、Control 三个独立微服务分别扩缩。默认按节点本地盘或 K8s 共享 NFS 槽位落盘直传账务，也支持按需接入 **Kafka** 做异步账务与日志解耦、接入 **Elasticsearch** 做全文检索与媒体归档、接入 **Prometheus** 采集时序指标。
- **工程质量门禁**：后端 `common`、`gateway`、`protocol`、`control` 四个模块保持 **0 循环依赖、0 Kotlin 编译警告**，并配有 **821 项**覆盖真实 PostgreSQL 与 Elasticsearch 的自动化测试。
- **JFR 分配调优**：针对热点日志上下文传递路径做无锁与零多余分配改造后，10,250 TPS 同速对照中旧 MDC 路径减少 **46.41 GB** 分配（总分配净降 **46.32 GB**），累计 GC 暂停从 `6,990 ms` 降至 `2,147 ms`，降幅 **69%**，详见[容量实测](docs/benchmarks.zh-CN.md)。

<details>
<summary><strong>从源码构建与测试 · JDK 21 · Node.js 20.19+ / 22.12+ · Python 3</strong></summary>

```bash
# 全仓关闭缓存构建与单测
./mvnw -Dmaven.build.cache.enabled=false clean package

# 单模块及其依赖；Windows 请使用 .\mvnw.cmd
./mvnw -pl gateway -am clean package
./mvnw -pl control -am clean package
./mvnw -pl protocol -am clean package
./mvnw -pl common -am clean package

# 双端 Vue 3 前端单测与构建
(cd portal-fe && npm ci && node --test test/*.test.mjs && npm run build)
(cd control-fe && npm ci && node --test test/*.test.mjs && npm run build)

# 从本地源码构建并启动单机 Docker 栈
(cd deploy/standalone && bash init-env.sh && docker compose -f compose.yaml -f compose.build.yaml up -d --build --wait)
```

运行 Control 真实数据库/检索集成测试时，请指向**专用测试环境**并配置 `CONTROL_TEST_JDBC_URL`、`CONTROL_TEST_DB_USER`、`CONTROL_TEST_DB_PASSWORD`、`CONTROL_TEST_ELASTICSEARCH_URL` 与 `CONTROL_TEST_REPACK_BIN`，再执行 `./mvnw -pl control -am test`。Gateway 运行在 8080 时，可用 `npm --prefix portal-fe run dev` 在 5173 端口、或 `npm --prefix control-fe run dev` 在 5174 端口启动前端开发服务。

</details>

## 部署支持与联系

- 问题与建议：[GitHub Issues](https://github.com/zooway-dev/zooway/issues) · 设计交流：[GitHub Discussions](https://github.com/zooway-dev/zooway/discussions)
- 安全漏洞：[私密上报](SECURITY.md)
- 私有化部署、渠道定制与架构咨询：[roamingchou@gmail.com](mailto:roamingchou@gmail.com)

本项目采用 [Apache-2.0 许可证](LICENSE)。
