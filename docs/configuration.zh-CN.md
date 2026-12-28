# 环境变量参考

[English](configuration.md) · 简体中文 · [部署指南](deployment.zh-CN.md) · [使用手册](README.zh-CN.md)

首次安装会在[部署目录](deployment.zh-CN.md#quick-install)的 `.env` 中保存四项核心凭据。修改环境变量后，沿用原项目名与编排文件运行 `docker compose up -d --wait`。v0.0.4 的[对话改写](#outbound-policy)在运营后台配置，目录同步后生效。

## 按场景快速跳转

| 你想做什么 | 跳转章节 |
| --- | --- |
| 改端口、换镜像、指定 PostgreSQL 数据盘 | [部署、端口、镜像与持久化](#deploy-and-storage) |
| 接外部 PostgreSQL、配只读报表从库、轮换主密钥 | [数据库、读从库与核心凭据](#database-and-secrets) |
| 开箱白标、开启门户注册邮件、调登录限流 | [品牌白标、登录风控与注册邮件](#branding-and-mail) |
| 选择逐笔预扣或预付租约、调整媒体与语音限额 | [计费、预付租约与多模态配额](#billing-and-media) |
| 关正文留存、接 Elasticsearch 全文检索或 Prometheus | [正文留存、日志采集与可观测性](#observability) |
| 核对 Key 和客户并发规则何时生效、配置可信代理 | [微服务拆分与网关路由](#microservices-and-routing) |
| 适配对话参数、生成动态值、透传指定请求头与响应头 | [出站策略与对话改写](#outbound-policy) |
| 多副本无状态部署接入共享 NFS 槽位或 Kafka | [NFS 与 Kafka 多副本账务通道](#scale-out-storage) |
| 通过环境变量兜底注入上游 API Key 或云厂商鉴权 | [上游供应商环境变量兜底](#provider-env) |
| 固定堆内存、压榨纯转发吞吐、调 Netty 连接池 | [性能、连接池与 JVM 调优](#performance-and-jvm) |
| 直接抄常见生产配置 | [常见 `.env` 场景配置模板](#env-recipes) |

> [!NOTE]
> **作用域**一栏标明由谁读取变量。`Compose` 仅用于安装或编排。`Gateway`、`Protocol` 和 `Control` 各自读取对应变量，单机版统一写入 `app` 容器。`全节点` 表示三个服务须保持一致。

> [!TIP]
> 默认 `compose.yaml` 已在 `environment` 中列出常用变量。若需使用未列出的高级项（如企业身份源密钥或连接池参数），请在同目录的 `compose.override.yaml` 中追加变量名，或在 Kubernetes 和裸机上直接注入。

---

<a id="deploy-and-storage"></a>
## 部署、端口、镜像与持久化

| 变量名 | 作用域 | 默认值 / 枚举值 | 作用与使用方式 |
| --- | --- | --- | --- |
| `ZOOWAY_DIR` | `install.sh` | `~/.zooway` / `~/.zooway-external-pg` / `~/.zooway-cluster` | 指定一键脚本下载编排文件与生成 `.env` 的目录，例如 `ZOOWAY_DIR=/srv/zooway`。 |
| `ZOOWAY_BIND` | `Compose` | `127.0.0.1` | 宿主机监听地址。公网部署建议保持 `127.0.0.1` 并在外层挂 HTTPS 反向代理。直接暴露时设为 `0.0.0.0`。 |
| `ZOOWAY_HTTP_PORT` | `Compose` | `8080` | 宿主机对外映射的统一 HTTP 端口，对应容器内 Nginx `8088`。 |
| `ZOOWAY_PG_DATA` | `Compose` | `pg-data`（Docker 命名卷） | PostgreSQL 15 持久化路径。留空使用 Docker 命名卷。挂载宿主机独立数据盘时填绝对路径，例如 `/data/zooway-pg`。 |
| `TZ` | `Compose` / `全节点` | 宿主机时区或 `UTC` | 统一应用与 PostgreSQL 日分区、账单统计的业务时区，例如 `Asia/Shanghai`。 |
| `ZOOWAY_IMAGE_TAG` | `Compose` 预构建镜像 | `latest` | 在 `.env` 中统一锁定已发布版本。完整镜像地址优先。参见[升级与回退](upgrade.zh-CN.md)。 |
| `ZOOWAY_IMAGE` | `Compose` 单机 | `ghcr.io/zooway-dev/zooway:latest` | 单机一体镜像的完整地址，可指定版本标签或摘要。 |
| `ZOOWAY_GATEWAY_IMAGE` | `Compose` 微服务 | `ghcr.io/zooway-dev/zooway-gateway:latest` | 微服务模式下的 Gateway 镜像。 |
| `ZOOWAY_PROTOCOL_IMAGE` | `Compose` 微服务 | `ghcr.io/zooway-dev/zooway-protocol:latest` | 微服务模式下的 Protocol 镜像。 |
| `ZOOWAY_CONTROL_IMAGE` | `Compose` 微服务 | `ghcr.io/zooway-dev/zooway-control:latest` | 微服务模式下的 Control 镜像。 |
| `ZOOWAY_REPO`、`ZOOWAY_REF` | `install.sh` | `zooway-dev/zooway` / `main` | 覆盖一键安装脚本拉取 Compose 文件的仓库与分支/标签。 |

---

<a id="database-and-secrets"></a>
## 数据库、读从库与核心凭据

`init-env.sh` 首次运行会自动生成 `CONTROL_ACCOUNTS_DB_PASSWORD`、`CONTROL_ACCOUNTS_ADMIN_TOKEN`、`ZOOWAY_CREDENTIAL_KEY` 与 `CONTROL_ACCOUNTS_SERVICE_TOKEN` 四项强随机密钥并写入 `.env`。

| 变量名 | 作用域 | 默认值 / 格式 | 作用与使用方式 |
| --- | --- | --- | --- |
| `CONTROL_ACCOUNTS_JDBC_URL` | `Control` | `jdbc:postgresql://127.0.0.1:5432/zooway` | 主库 PostgreSQL 15 JDBC 地址。Compose 编排内默认指向 `postgres:5432/zooway`。 |
| `CONTROL_ACCOUNTS_DB_USER` | `Control` | `zooway` | PostgreSQL 用户名。 |
| `CONTROL_ACCOUNTS_DB_PASSWORD` | `Control` | **必填** | PostgreSQL 密码。建库后请勿随意删除重置，否则无法连接原库。 |
| `CONTROL_ACCOUNTS_MAX_POOL_SIZE` | `Control` | `16` | Control 主库 HikariCP 最大连接数。高并发账务写入可配合数据库 `max_connections` 调大。 |
| `CONTROL_READ_REPLICA_JDBC_URL` | `Control` | 空（走主库） | 可选只读从库 JDBC 地址。配置后账单报表、运营统计、节点历史等只读重查询自动分流到从库。 |
| `CONTROL_READ_REPLICA_DB_USER`、`CONTROL_READ_REPLICA_DB_PASSWORD` | `Control` | 继承主库凭据 | 只读从库专用账号密码。 |
| `CONTROL_READ_REPLICA_MAX_POOL_SIZE` | `Control` | `4` | 只读从库连接池上限。 |
| `CONTROL_READ_REPLICA_CONNECTION_TIMEOUT`、`CONTROL_READ_REPLICA_STATEMENT_TIMEOUT` | `Control` | `1s` / `5s` | 只读从库建连超时与单条 SQL 超时。 |
| `CONTROL_ACCOUNTS_ADMIN_TOKEN` | `Control` | **必填** | 首次在运营后台点击「首次初始化」创建首位管理员的一次性引导令牌。 |
| `CONTROL_ACCOUNTS_SERVICE_TOKEN` | `全节点` | **微服务必填** | Gateway、Protocol 与 Control 私网互信的服务令牌（32～512 位可见 ASCII）。单机内嵌模式由进程自动同步，微服务拆分必须三端一致。 |
| `PROTOCOL_GATEWAY_TOKEN` | `Gateway` / `Protocol` | 继承 `CONTROL_ACCOUNTS_SERVICE_TOKEN` | 独立部署时 Gateway 委派调用 Protocol 的专用令牌，不设则复用服务令牌。 |
| `CONTROL_CATALOG_SERVICE_TOKEN` | `全节点` | 继承 `CONTROL_ACCOUNTS_SERVICE_TOKEN` | 目录拉取专用服务令牌（由 Control 校验、Gateway 与 Protocol 拉取目录时读取），一般留空复用即可。 |
| `ZOOWAY_CREDENTIAL_KEY` | `Control` / `Protocol` | **托管密钥必填** | 加密存储上游 API Key 的 AES-GCM 主密钥（如 `v1:<base64>`）。**务必妥善备份**，丢失或篡改将无法解密已托管凭据。支持多版本密钥轮换。 |
| `CONTROL_ALERT_ENCRYPTION_KEY` | `Control` | 空 | 可选，用于加密保存运营告警 Webhook 凭据的主密钥。 |
| `CONTROL_INITIAL_ADMIN_PASSWORD`、`CONTROL_INITIAL_PORTAL_PASSWORD` | `Control` | 空 | 自动化安装可只提供临时运维密码，首次登录须更换。关联门户账号的独立密码可同时预置，也可登录后台后按需设置。 |

---

<a id="branding-and-mail"></a>
## 品牌白标、登录风控与注册邮件

| 变量名 | 作用域 | 默认值 / 枚举值 | 作用与使用方式 |
| --- | --- | --- | --- |
| `ZOOWAY_SITE_NAME` | `Control` | `Zooway` | 首次启动时的默认白牌站点名。在运营后台「系统设置与审计 → 站点白标」手工保存过品牌后，以后台保存值为准。 |
| `CONTROL_ACCOUNTS_PERSONAL_WALLET_CURRENCY` | `Control` | `CNY` | 新建个人/自助团队默认钱包币种，例如 `CNY`、`USD`。 |
| `CONTROL_LOGIN_FAILURES_PER_MINUTE` | `Control` | `30` | 单源每分钟允许的密码登录失败次数上限。 |
| `CONTROL_SCIM_FAILURES_PER_MINUTE` | `Control` | `30` | 企业 SCIM 同步接口每分钟认证失败次数上限。 |
| `CONTROL_OIDC_STARTS_PER_MINUTE` | `Control` | `120` | 企业 OIDC / OAuth 登录发起频控上限。 |
| `ZOOWAY_IDP_ALLOWED_ORIGINS` | `Control` | 空 | 企业 OIDC / OAuth / LDAPS 身份提供方允许连接的精确 Origin 列表（逗号分隔，仅限 `https://` 或 `ldaps://`）。 |
| `ZOOWAY_IDP_PRIVATE_ADDRESSES` | `Control` | 空 | 允许连接内网身份提供方时的精确私网 IP 白名单（逗号分隔）。默认拦截私网与云元数据地址防 SSRF。 |
| `ZOOWAY_IDP_SECRET_*`、`ZOOWAY_IDP_SECRET_SCIM_*` | `Control` | 按需自定义变量名 | 存放企业身份提供方客户端密钥（`ZOOWAY_IDP_SECRET_*`）与 SCIM 同步令牌（`ZOOWAY_IDP_SECRET_SCIM_*`）的环境变量族。后台仅保存变量名引用。 |
| `CONTROL_SIGNUP_SMTP_HOST` | `Control` | 空（关闭邮件注册） | SMTP 服务器主机名。填写后启用门户邮箱自助注册与密码找回。 |
| `CONTROL_SIGNUP_SMTP_PORT` | `Control` | `587` | SMTP 端口。 |
| `CONTROL_SIGNUP_SMTP_SECURITY` | `Control` | `starttls`（`starttls` \| `tls` \| `plain`） | SMTP 传输加密模式。`587` 常用 `starttls`，`465` 常用 `tls`。 |
| `CONTROL_SIGNUP_SMTP_FROM` | `Control` | 空 | 发件人邮箱地址。 |
| `CONTROL_SIGNUP_SMTP_USERNAME`、`CONTROL_SIGNUP_SMTP_PASSWORD` | `Control` | 空 | SMTP 登录账号与授权码/密码。 |
| `CONTROL_SIGNUP_SMTP_HOURLY_LIMIT` | `Control` | `120` | 每小时全站最多发出的注册/验证码邮件数。 |

---

<a id="billing-and-media"></a>
## 计费、预付租约与多模态配额

**商业团队建议保留默认的 `full` 和 `strict`。** 普通对话外发前，Control 逐笔核准资金。收紧后付授信、设置或调低 Key 金额预算、从后付改为预付后，下一次资金准入即按新设置检查，无需等待 Gateway 刷新。不限额后付且 Key 无预算时，核准后免冻结。已获准的请求沿用原授权。Control 不可用时，新请求无法通过这项检查。

**仅在能接受已签发额度继续使用时开启 `leased`。** Control 先冻结一笔团队余额，Gateway 对报价相同的请求在本地分配额度，再逐笔上报核销。

- 只有普通预付对话才可能使用租约，且 Key 须无金额预算，Key、成员和团队均无每分钟 Token 数（TPM）限制。跨型号切换和联网搜索仍逐笔核准。
- 新增 Key 预算后，尚未刷新[账号快照](#microservices-and-routing)的 Gateway 仍可能使用有效租约。
- 团队钱包选择 `inherit` 跟随站点，改为 `strict` 后 Control 立即停止签发新租约。Gateway 在心跳中收到召回通知或租约到期时停止使用已发额度。

| 变量名 | 作用域 | 默认值 / 枚举值 | 作用与使用方式 |
| --- | --- | --- | --- |
| `CONTROL_BILLING_MODE` | `全节点` | `full`（`full` \| `usage-only` \| `off`） | `full` 核算采购成本，商业团队按约定预付扣款或记后付应收，内部部门只统计用量和采购成本。`usage-only` 仅计用量。`off` 关闭计费。 |
| `CONTROL_PREPAID_RESERVE_MODE` | `Control` | `strict`（`strict` \| `leased`） | `strict` 逐笔预扣。`leased` 允许合格的预付对话使用短期租约，余额或限额不足以发放最小块时可退回逐笔预扣。 |
| `CONTROL_PREPAID_LEASE_TEAM_CAP` | `Control` | `64` | 每个团队在**每个 Gateway Pod** 上的未核销租约额度上限，按钱包币种跨模型合计。 |
| `CONTROL_PREPAID_LEASE_POD_CAP` | `Control` | `0`（关闭） | 正数额外限制同一 Gateway Pod 上所有团队的未核销租约额度，按币种分别合计。 |
| `CONTROL_PREPAID_LEASE_MIN_REQUESTS`、`CONTROL_PREPAID_LEASE_INITIAL_REQUESTS`、`CONTROL_PREPAID_LEASE_MAX_REQUESTS` | `Control` | `4` / `16` / `1024` | 单次租约覆盖的最小、初始、最大预估请求笔数。 |
| `CONTROL_PREPAID_LEASE_TTL`、`CONTROL_PREPAID_LEASE_GRACE` | `Control` | `60s` / `10m` | 租约最长有效期和到期后回收余款的宽限期。宽限期内不能用过期租约接新请求。 |
| `GATEWAY_PREPAID_LEASE_POD_ID` | `Gateway` | `ZOOWAY_INSTANCE_ID`，未设时用主机名和端口 | 不同 Pod 使用不同标识，同一 Pod 重启后沿用原标识，以便合计未归还额度。 |
| `GATEWAY_PREPAID_LEASE_ACQUIRE_TIMEOUT` | `Gateway` | `5s` | Gateway 向 Control 申领预付租约的超时时间。 |
| `GATEWAY_PREPAID_LEASE_HEARTBEAT`、`GATEWAY_PREPAID_LEASE_HEARTBEAT_TIMEOUT`、`GATEWAY_PREPAID_LEASE_IDLE_TIMEOUT` | `Gateway` | `2s` / `1s` / `10s` | 租约心跳周期、心跳超时及无流量自动归还时间。 |
| `CONTROL_WALLET_RESERVE_MAX_CONCURRENT`、`CONTROL_WALLET_RESERVE_MAX_WAITERS` | `Control` | `8` / 自动 | 每个 Control 逐笔预扣和申领租约共用的并发与排队上限。排队已满时返回 `503 WALLET_ADMISSION_BUSY`。 |
| `CONTROL_WALLET_RESERVE_ACQUIRE_TIMEOUT`、`CONTROL_WALLET_RESERVE_LOCK_TIMEOUT` | `Control` | `200ms` / `250ms` | 冻结信号量等待超时与 PG 事务锁超时。 |
| `CONTROL_WALLET_LOW_BALANCE_INTERVAL` | `Control` | `PT60S`（最小 `1s`） | 低余额告警任务的巡检间隔（ISO-8601 时长，如 `PT60S`）。 |
| `CONTROL_BILLING_EVIDENCE_RETENTION` | `Control` | `3d` | PG 原始计量凭证日分区保留天数（到期后永久计价事实与账单明细仍保留）。 |
| `CONTROL_BILLING_HOLD_ALERT_AFTER`、`CONTROL_BILLING_REPORT_STALL_AFTER`、`CONTROL_BILLING_ALERT_INTERVAL` | `Control` | `10m` / `2m` / `1m` | 超时冻结告警阈值、账务上报停滞告警阈值及巡检周期。 |
| `CONTROL_BILLING_DASHBOARD_USD_RATES` | `Control` | 空 | 可选，多币种看板折算汇率映射，例如 `CNY=0.14,EUR=1.08`。 |
| `CONTROL_PRICING_SYNC_ALLOWED_ORIGINS` | `Control` | 内置官方源白名单 | 后台「一键同步上游价目」允许访问的外部来源 Origin 白名单（逗号分隔）。 |
| `CONTROL_REALTIME_PENDING_AUDIO_SECONDS`、`CONTROL_REALTIME_SESSION_AUDIO_SECONDS`、`CONTROL_REALTIME_MAX_ROUNDS` | `Control` | `15` / `120` / `32` | 实时语音 WebSocket 会话的单轮预留音频秒数、单会话最大音频秒数与最大轮次。 |
| `CONTROL_REALTIME_FUNDING_TIMEOUT` | `Gateway` / `Protocol` | `5s` | 实时语音会话向 Control 请求资金预授权的超时时间。 |
| `CONTROL_MEDIA_IMAGE_EXECUTION_TIMEOUT`、`CONTROL_MEDIA_VIDEO_EXECUTION_TIMEOUT`、`CONTROL_MEDIA_BATCH_QUEUE_TIMEOUT` | `Control` | `24h` / `48h` / `1h` | 异步生图、视频任务执行超时与媒体批次子项排队超时。 |
| `CONTROL_MEDIA_TIMEOUT_SCAN_INTERVAL` | `Control` | `1m` | 异步媒体任务超时巡检间隔。 |
| `CONTROL_BATCH_RESULT_GRACE` | `Control` | `72h` | 新建文件 Batch 在 `completion_window` 结束后等待结果的宽限期。超时转待核，未核销资金继续冻结。新建接入模型默认释放并发，已有设置保留。上游仍可能运行。 |

---

<a id="observability"></a>
## 正文留存、日志采集与可观测性

| 变量名 | 作用域 | 默认值 / 枚举值 | 作用与使用方式 |
| --- | --- | --- | --- |
| `CONTROL_OBSERVABILITY_MODE` | `全节点` | `control`（`control` \| `elk` \| `elk-prometheus`） | `control` 将正文与统计存入 PostgreSQL。`elk` 将正文与链路存入 Elasticsearch。`elk-prometheus` 使用 ES 存正文日志，由 Prometheus 提供总体时序图表。 |
| `CONTROL_INFERENCE_CAPTURE` | `全节点` | `answer`（`answer` \| `raw-frames` \| `full` \| `errors-only` \| `none`） | `answer` 留请求与拼合回答。`raw-frames`/`full` 留逐帧 SSE。`errors-only` 仅留失败现场。`none` 关闭新增正文与媒体归档。 |
| `CONTROL_TRACE_CAPTURE` | `全节点` | 随计费模式（`full` \| `errors-only` \| `none`） | 链路诊断记录粒度。省略时按 `CONTROL_BILLING_MODE` 分别默认 `full`、`errors-only`、`none`。 |
| `CONTROL_INFERENCE_RETENTION` | `Control` | `30d` | 推理正文与媒体原件保留时长，支持 `1d`、`7d`、`30d` 等。 |
| `CONTROL_REQUEST_HISTORY_RETENTION` | `Control` | `30d`（不短于正文保留期） | PG 每请求摘要记录的保留时长，最小 `1d`。 |
| `CONTROL_INFERENCE_KEYWORD_SEARCH` | `全节点` | `true`（`true` \| `false`） | 是否对正文与出站改写建立全文短语搜索索引。关闭可节省磁盘与 ES 索引体积。 |
| `ZOOWAY_INFERENCE_GZIP` | `Gateway` / `Protocol` | `true`（`true` \| `false`） | 达到 1 KiB 的正文分片在写 JSONL 前自动启用 gzip 压缩。 |
| `ZOOWAY_LOG_REPORT_MODE` | `全节点` | `push`（`push` \| `pull`） | `push` 模式下节点将账务与诊断流直传 Control。`pull` 模式下账务仍直传 Control，诊断与正文写入 `pull/` 目录交由 Filebeat / Logstash 采集至 ES。 |
| `ZOOWAY_LOG_DIR` | `Gateway` / `Protocol` | `./logs`（容器内 `/var/lib/zooway/logs`） | 节点本地 JSONL 落盘与续传目录。 |
| `ZOOWAY_LOG_REPORT_URL`、`ZOOWAY_LOG_REPORT_TOKEN` | `Gateway` / `Protocol` | 继承 Control 地址与服务令牌 | 如需将账务上报路由至独立地址或专用凭据时覆盖。 |
| `ZOOWAY_LOG_REPORT_BILLING_SHARDS` | `Gateway` / `Protocol` | `4`（范围 `1..16`） | 每个 JVM 并发写盘和直传的账务分片数。 |
| `ZOOWAY_BILLING_SPOOL_CAPACITY`、`ZOOWAY_BILLING_SPOOL_STALL_MS` | `Gateway` / `Protocol` | `4096`（`3..65536`） / `5000` | 本地账务落盘队列预留名额上限与单次文件写阻塞超时毫秒数，超限返回 503 保护资金不丢账。 |
| `ZOOWAY_LOG_REPORT_INTERVAL`、`ZOOWAY_LOG_REPORT_SHUTDOWN_TIMEOUT` | `Gateway` / `Protocol` | `1s` / `30s` | 账务与诊断批量上报间隔，以及优雅停机等待排空的最长时间。 |
| `ZOOWAY_LOG_LOCAL_RETENTION`、`ZOOWAY_ORPHAN_RETENTION` | `Gateway` / `Protocol` | `1d` / `1d` | 已确认本地段和重启遗留孤立段的本地保留时长。 |
| `ZOOWAY_LOG_MAX_FILE_SIZE` | `Gateway` / `Protocol` | `100MB` | 单个 JSONL 文件轮转大小上限。 |
| `ZOOWAY_DIAGNOSTIC_MAX_BYTES`、`ZOOWAY_LOG_MIN_FREE_BYTES` | `Gateway` / `Protocol` | `4GB` / `256MB` | 单实例诊断日志占用上限（超限自动淘汰最老诊断段，不影响账务）与磁盘最小剩余保护水位。 |
| `ZOOWAY_INFERENCE_QUEUE_SIZE`、`ZOOWAY_USAGE_QUEUE_SIZE` | `Gateway` / `Protocol` | `1024` / `4096` | 推理正文与 `usage-only` 异步写盘内存队列槽位。 |
| `CONTROL_LOCAL_OBSERVABILITY_ENABLED`、`CONTROL_LOCAL_OBSERVABILITY_DIR`、`CONTROL_LOCAL_OBSERVABILITY_POLL_INTERVAL`、`CONTROL_LOCAL_OBSERVABILITY_MAX_EVENTS`、`CONTROL_LOCAL_OBSERVABILITY_MAX_BYTES` | `Control` | `false` / `./logs` / `5s` / `10000` / `16MB` | 可选，允许 Control 直接从本地挂载卷读取近期调试日志（一般生产保持 `false`）。 |
| `CONTROL_ELASTICSEARCH_URL` | `Control` | 空 | Elasticsearch 集群地址，`elk` / `elk-prometheus` 模式必填。 |
| `CONTROL_ELASTICSEARCH_API_KEY` | `Control` | 空 | ES API Key 认证，与下方用户名/密码二选一。 |
| `CONTROL_ELASTICSEARCH_USERNAME`、`CONTROL_ELASTICSEARCH_PASSWORD` | `Control` | 空 | ES HTTP Basic 认证凭据。 |
| `CONTROL_ELASTICSEARCH_INDEX_PREFIX` | `Control` | `zooway` | ES 五类日索引统一前缀。 |
| `CONTROL_ELASTICSEARCH_TEXT_ANALYZER` | `Control` | `standard`（可选 `cjk`、`ik_smart`、`ik_max_word`） | 新建正文日索引的分词器。需与采集器保持一致。 |
| `CONTROL_ELASTICSEARCH_INFERENCE_SHARDS`、`CONTROL_ELASTICSEARCH_ARCHIVE_SHARDS`、`CONTROL_ELASTICSEARCH_AUDIT_SHARDS`、`CONTROL_ELASTICSEARCH_REQUESTS_SHARDS`、`CONTROL_ELASTICSEARCH_CUSTOMER_RATES_SHARDS` | `Control` | `1`（范围 `1..64`） | 五类 ES 日索引各自的主分片数。 |
| `CONTROL_ELASTICSEARCH_REPLICAS` | `Control` | 空（沿用 ES 默认） | 新建索引副本数（`0..8`）。 |
| `CONTROL_ELASTICSEARCH_COLLECTOR_POLL_INTERVAL` | `Control` | `10s` | `pull` 模式下 Control 从 ES 审计索引同步轻量摘要的轮询周期。 |
| `CONTROL_PROMETHEUS_URL`、`CONTROL_PROMETHEUS_TOKEN` | `Control` | 空 | Prometheus 查询地址与可选 Bearer Token，`elk-prometheus` 模式必填。 |
| `ZOOWAY_METRICS_TOKEN` | `全节点` | 空 | 保护各 JVM 私网 `/internal/metrics` 指标端点的 Bearer Token。供 Prometheus 抓取使用。 |
| `ZOOWAY_NODE_SAMPLE_INTERVAL`、`ZOOWAY_NODE_REPORT_BATCH_SIZE` | `全节点` | `15s` / `4` | 节点资源与 JVM 指标采样周期与批量上报条数。 |
| `CONTROL_GRAFANA_URL` | `Control` | 空 | 可选，在运营后台「节点与 JVM 监控」页面展示的外部 Grafana 跳转链接。 |
| `ZOOWAY_PROMETHEUS_PORT`、`ZOOWAY_GRAFANA_PORT`、`ZOOWAY_GRAFANA_PASSWORD` | `Compose` 监控叠加 | `9090` / `3000` / **监控必填** | 叠加 `deploy/monitoring/compose.yaml` 启动内置 Prometheus 与 Grafana 时使用的本机端口与 Grafana 管理员密码。 |
| `COLLECTOR_PULL_DIR`、`COLLECTOR_ELASTICSEARCH_URL` | `Compose` 采集器 | **pull 采集必填** | `deploy/collector/compose.yaml` 中 Filebeat 读取的宿主机 `pull/` 目录路径，以及 Logstash 写入的 Elasticsearch 集群地址。 |
| `COLLECTOR_ELASTIC_AUTHORIZATION`、`COLLECTOR_ELASTICSEARCH_USERNAME`、`COLLECTOR_ELASTICSEARCH_PASSWORD` | `Compose` 采集器 | 空 | 采集器写入 ES 的认证凭据（直接提供完整 `Authorization` 头或提供用户名/密码，二选一）。 |
| `COLLECTOR_LOGSTASH_HOST`、`COLLECTOR_TEMPLATE_FILE`、`LS_JAVA_OPTS` | `Compose` 采集器 | `logstash:5044` / 内置模板 / 空 | Filebeat 输出目标 Logstash 地址、自定义 ES 索引模板文件路径，以及 Logstash JVM 堆与调优参数。 |
| `CONTROL_PG_REPACK_BIN` | `Control` | `pg_repack` | 后台存储运维调用 `pg_repack` 在线整理大表膨胀时的可执行路径。 |

采集器使用独立 Compose 项目。配置 `COLLECTOR_PULL_DIR` 和 `COLLECTOR_ELASTICSEARCH_URL` 后，在源码的 `deploy/collector/` 目录运行 `docker compose up -d`。不要将此文件作为应用编排的第二个 `-f`，否则 Filebeat 和 Logstash 的相对路径会指向应用目录。

---

<a id="microservices-and-routing"></a>
## 微服务拆分与网关路由

单机一体模式在 Gateway 内嵌 Protocol 与 Control。仅在拆分服务时调整下面的连接地址和运行模式。

**各 Gateway 独立刷新账号快照。** Gateway 加载新快照后，才会应用 Key 撤销、来源 IP 和模型授权收紧，以及团队、Key、公开模型、接入点的客户并发规则。默认每次拉取结束后等 15 秒再刷新，快照自开始拉取起有效 30 秒。期间其他节点可能仍按旧规则放行，过期后仍取不到新快照时，新模型请求返回 503。

即使计费选用 `strict`，客户并发规则仍有上述生效窗口。Gateway 默认按需逐笔领取名额。开启预留后，Gateway 收到新规则或该批名额获批满 60 秒时即停止复用，以先到者为准。在途请求继续占用名额。即使上限调为零，如需立即阻断，也应先在所有入口暂停受影响的流量，确认各节点已更新后再恢复。

| 变量名 | 作用域 | 默认值 / 枚举值 | 作用与使用方式 |
| --- | --- | --- | --- |
| `GATEWAY_CONTROL_MODE` | `Gateway` | `embedded`（`embedded` \| `remote`） | `embedded` 在同 JVM 内启 Control。`remote` 经私网访问独立 Control。 |
| `GATEWAY_CONTROL_BASE_URL` | `Gateway` | 空 | `remote` 模式下独立 Control 的私网基址，例如 `http://control:8081`。 |
| `GATEWAY_ACCOUNTS_CONTROL_URL` | `Gateway` | 空 | 兼容旧部署。远程模式按 `GATEWAY_CONTROL_BASE_URL` → `GATEWAY_ACCOUNTS_CONTROL_URL` → `CONTROL_BASE_URL` 选取首个非空地址。 |
| `GATEWAY_PROTOCOL_MODE` | `Gateway` | `embedded`（`embedded` \| `remote`） | `embedded` 同进程直接调用 Protocol。`remote` 经私网 HTTP/WS 委派给独立 Protocol。 |
| `GATEWAY_PROTOCOL_BASE_URL` | `Gateway` | `http://127.0.0.1:8082` | `remote` 模式下独立 Protocol 的私网基址，例如 `http://protocol:8082`。 |
| `CONTROL_BASE_URL` | `Protocol` / `Gateway` | 空 | 独立 Protocol 或 Gateway 连接 Control 的统一私网地址。 |
| `GATEWAY_RATE_CALLBACK_URL` | `Gateway` | 空 | 独立/多副本开启实时语音 TPM 限流时，供内部回传速率窗口的本实例 HTTP(S) Origin。 |
| `ZOOWAY_INSTANCE_ID` | 每个实例 | `<主机名>-<PID>` | 各实例分别设置，用于日志目录隔离、账务续传和节点监控展示。 |
| `SERVER_ADDRESS` | `Protocol` / `Gateway` | `127.0.0.1` | 服务绑定地址。容器与 K8s 内通常设为 `0.0.0.0`。 |
| `GATEWAY_ACCOUNTS_TRUSTED_PROXIES` | `Gateway` | 空 | 逗号分隔的可信代理 IP 或 CIDR。使用内置 Nginx 时加入 `127.0.0.1/32`，其余只填实际转发请求的可信代理。每级代理须将实际对端地址追加到 `X-Forwarded-For`。Gateway 从右向左查找第一个非受信地址，用它核对 Key 的来源 IP 白名单。 |
| `GATEWAY_ACCOUNTS_SNAPSHOT_TTL`、`GATEWAY_ACCOUNTS_WEB_SESSION_TTL`、`GATEWAY_AFFINITY_CACHE_TTL` | `Gateway` | `30s` / `30s` / `5s` | 账号权限快照缓存、Web 会话缓存与首选上游亲和缓存时长。 |
| `GATEWAY_ACCOUNTS_REFRESH_INTERVAL`、`GATEWAY_DIAGNOSTIC_METADATA_TIMEOUT` | `Gateway` | 快照 TTL 的一半（默认 `15s`） / `5s` | 账号快照刷新间隔须大于零且短于 TTL。后一项限制诊断元数据查询时间。 |
| `GATEWAY_ROUTING_REFRESH_INTERVAL`、`CONTROL_CATALOG_REFRESH_INTERVAL`、`GATEWAY_MEDIA_BATCH_POLL_INTERVAL` | `Gateway` / `Protocol` | `5s` / `30s` / `10s` | 路由状态刷新、已发布目录快照拉取与异步媒体/Batch 任务状态轮询周期。 |
| `GATEWAY_PROVIDER_CONCURRENCY_POD_NAME`、`GATEWAY_CUSTOMER_CONCURRENCY_POD_NAME` | `Gateway` | 宿主机名 `HOSTNAME` | 多副本并发配额分配时的节点标识。 |
| `GATEWAY_PROVIDER_CONCURRENCY_REFRESH_INTERVAL`、`GATEWAY_PROVIDER_CONCURRENCY_TIMEOUT`、`GATEWAY_PROVIDER_CONCURRENCY_BUSY_BACKOFF` | `Gateway` | `1m` / `1s` / `1s` | 供应商并发份额续期周期、申领超时与繁忙退避间隔。 |
| `PROTOCOL_MAX_NON_STREAM_RESPONSE_SIZE`、`PROTOCOL_BATCH_MAX_LINE_BYTES` | `Protocol` / `Gateway` | `8MB` / `8388608`（8 MiB） | 非流式上游响应体的最大缓冲字节数，以及离线 Batch 输入文件单行字节上限。 |
| `GATEWAY_CHAT_MODEL` | `Gateway` | 空（放行全部已发布模型） | 可选单模型过滤开关。设为某个公开模型 ID 时，Gateway 仅对外暴露并路由该模型（常用于单模型专用节点或灰度隔离）。 |
| `PROTOCOL_ALLOWED_HEADER_ENV` | `Protocol` | 空 | 传统自定义出站头可引用的环境变量名，逗号分隔。[对话改写](#outbound-policy)模板不读取环境变量。自定义 OpenAI 兼容供应商可在供应商认证设置中指定请求头，直接发送托管或环境变量密钥。请勿在模板中重复设置该头。使用免密时须清除供应商和接入模型的密钥。 |
| `PROTOCOL_AZURE_` | Protocol 或嵌入式 Gateway | 保留前缀 | 在所有执行实例配置相同的 `protocol.azure.identities` 列表，逐项精确绑定 Azure 公有云资源主机 `host` 与别名 `alias`。Entra 应用填 `type: application`、`tenant-id`、`client-id` 与 `secret-env`。Azure VM 填 `type: managed`，用户分配身份另填 `client-id`。只用资源 API Key 可省略此列表。选择身份前须清除供应商和接入模型的密钥。 |
| `ZOOWAY_AZURE_SECRET_` | Protocol 或嵌入式 Gateway | 保留前缀 | 用专用环境变量保存 Entra 应用密钥，例如 `ZOOWAY_AZURE_SECRET_INTERNAL`，`secret-env` 只填变量名。两个保留前缀均不得用作普通上游凭据或自定义请求头。轮换后须重启全部执行实例。 |

---

<a id="outbound-policy"></a>
## 出站策略与对话改写

例如，客户端用 Messages 调用已发布的转换线路，上游实际接收 OpenAI Chat，就在 **OpenAI Chat 请求体** 里配规则。原入站协议仍须通过校验。原生体检、Gemini `countTokens`、Batch 和其他非对话接口不应用这组改写。

1. 确认所有节点已升级至 v0.0.4。用有 `catalog` 权限的账号打开 **出站策略**。共用规则放在 **供应商出站默认**。先试一条线路时，打开 **接入点出站配置**，编辑目标接入模型，展开 **对话改写**。
2. 在 **改写对象** 中选择一个协议的请求体、**请求头 → 上游** 或 **响应头 → 客户端**。接入点分组选择 **沿用供应商**、**自定义**（整组替换）或 **关闭本组**（包括以后新增的默认规则）。
3. 点 **添加规则**。例如，在 Chat 请求体用 **缺失时补齐** 将 `temperature` 设为数字 `0.3`，再用 **最多输出** 设为 2,048 Token。若客户端传入 `temperature=0` 和上限 128，二者都保留。
4. 确认供应商接受所选参数，核对受影响的线路，点 **保存出站配置**。目录同步后，用获授权的测试 Key [发起一次普通对话](quickstart-api.zh-CN.md#first-request)，按网关请求号核对费用，已开启正文采集时也可查看出站正文。测试可能计费。静态配置导出片段不含对话改写。

| 实际出站协议 | 请求体规则组 | `capOutput` 对应上限 |
| --- | --- | --- |
| OpenAI Chat | `openai-chat` | `max_tokens` 与 `max_completion_tokens` 共用 |
| OpenAI Responses | `openai-responses` | `max_output_tokens`，并保持 `store=false` |
| Anthropic Messages | `anthropic-messages` | `max_tokens` |
| Google Gemini | `google-gemini` | `generationConfig.maxOutputTokens` |

**处理顺序**取决于操作。先用 `delete` 移除字段，再对剩余来参执行适用的协议、预付和模型校验。内置兼容处理后，`set` 强制写入，`default` 仅补缺失或 `null`，保留 `0`、`false` 和空字符串。最后复核输出和资金上限。`capOutput` 只接受正整数，只能收紧上限。原冻结不变，按实际用量结算。

**保护范围**包括模型、消息、系统提示、工具、流与用量开关、候选数和推理预算等，改写这些字段会被拒绝。未登记的厂商扩展会按规则发往上游，请先确认费用，避免注入额外计费参数。

### 选择可透传的头和动态值

- **透传**按完整头名匹配，忽略大小写。来源留空时同名透传，指定完整来源可改名。请求 `User-Agent` 只允许同名透传。也可按前缀透传，例如把 `x-stainless-*` 发往上游，把 `x-ratelimit-*` 返回客户端。固定前缀至少 3 个字符，以连字符结尾，只能追加一个 `*`，仅限同名透传。禁止全通配、交叠或与已配置头冲突。
- **仅选择可披露的信息。** 鉴权头及别名、Cookie、逐跳头、内部标识和全局禁传头等受保护。勿把密钥或个人信息写入规则。每个方向展开后最多 32 项、合计 4,096 字节（含内部封装）。单值限 1 至 2,048 个可打印 ASCII 字符。命中的客户端头重复、格式非法或超限时不外发，异常的可选响应头会略过。
- **写入**时在固定值、内置生成器和文本模板中三选一。可用 Unix 秒或毫秒、UTC 时间、UUID、公开模型名、请求号或尝试号。正文中 Unix 秒和毫秒生成器输出整数，头值为文本。`${random_hex:16}` 可生成 16 位十六进制串，`${time:Asia/Shanghai:yyyyMMddHHmmss}` 可指定时区与格式。模板始终输出文本，最多 16 个占位符，不支持嵌套、表达式或环境变量。响应头不能引用内部尝试号。
- **换站**时从原始请求重新应用新线路的规则。一次尝试共用时间和同类标识，换站后重新取值，网关请求号不变。普通响应与 SSE 只向客户端透传最终成功线路的指定头。上游请求号可另取头名，不能覆盖网关 `X-Request-Id`。

### 用管理接口保存同一组规则

先读 `GET /admin/v1/api/catalog/{kind}/{id}`，`kind` 取 `providers` 或 `endpoints`。用返回的 `data.catalogRevision` 替换 `PUT /admin/v1/api/outbound/{kind}/{id}?expectedRevision={revision}` 中的 `{revision}`。遇到版本冲突请重新读取并核对。

`PUT /admin/v1/api/outbound/*` 只更新传入的顶层分组。提交 `{}` 保留所有分组，提交 `{"upstreamHeaders":{}}` 只清空本层的固定出站头，保留请求头生成器和对话改写规则。

传入 `rewrite` 时，请提交本层完整的改写配置。下面的示例透传 SDK 请求头，添加追踪标识并返回选定的上游响应头。

```json
{
  "rewrite": {
    "body": {
      "openai-chat": [
        {"op": "default", "path": "temperature", "value": 0.3},
        {"op": "capOutput", "path": "max_tokens", "value": 2048}
      ]
    },
    "requestHeaders": [
      {"name": "x-stainless-*"},
      {"name": "X-Client-Trace", "template": "req_${request_id}"}
    ],
    "responseHeaders": [
      {"name": "x-ratelimit-*"},
      {"name": "X-Upstream-Request-Id", "from": "X-Request-Id"}
    ]
  }
}
```

省略 `rewrite` 保留原配置。提交 `{"rewrite":{}}` 清除本层全部改写。接入点在 `rewrite` 内省略的组会继承供应商，`[]` 关闭该组。`rewrite` 最多 64 KiB，每组最多 32 条规则。正文只写标量，路径最多 4 层，用点分隔，不支持数组下标、重复路径或父子路径冲突。

---

<a id="scale-out-storage"></a>
## NFS 与 Kafka 多副本账务通道

单机与 K8s `StatefulSet` 保持默认 `local` 即可。在 K8s 无状态 `Deployment` 多副本场景下，可二选一开启 **共享 NFS 槽位** 或 **Kafka 异步事件总线**。

| 变量名 | 作用域 | 默认值 / 枚举值 | 作用与使用方式 |
| --- | --- | --- | --- |
| `ZOOWAY_STORAGE_MODE` | `全节点` | `local`（`local` \| `nfs-slot` \| `mq`） | `local` 在本机卷落盘直传。`nfs-slot` 通过共享 NFS 槽位落盘直传（支持无状态 Pod 宕机后由存活节点补账）。`mq` 使用异步 Kafka 总线，停用本地 JSONL。 |

### 共享 NFS 槽位模式（`ZOOWAY_STORAGE_MODE=nfs-slot`）

| 变量名 | 作用域 | 默认值 / 范围 | 作用与使用方式 |
| --- | --- | --- | --- |
| `ZOOWAY_SLOT_SCOPE` | `Gateway` / `Protocol` | **该模式必填** | 集群命名空间标识，如 `east-prod`，隔离不同集群共享同一 NFS 时的目录。 |
| `ZOOWAY_NFS_BILLING_DIR` | `Gateway` / `Protocol` | **该模式必填** | 容器内挂载的 RWX 共享 NFS 账务根目录，如 `/nfs/billing`。 |
| `POD_UID` | `Gateway` / `Protocol` | **该模式必填** | 由 Kubernetes Downward API 注入 `metadata.uid`，每个 Pod 都有独立标识。 |
| `ZOOWAY_SLOT_COUNT` | `Control` | `128`（范围 `1..1024`） | 可轮转分配的写入工位总数。 |
| `ZOOWAY_SLOT_TTL`、`ZOOWAY_SLOT_GRACE`、`ZOOWAY_SLOT_RENEW_INTERVAL` | `Control` / `全节点` | `20s` / `2m` / `5s` | 槽位租期、宕机尾段宽限期与客户端续租间隔。 |
| `ZOOWAY_SLOT_AUDIT_INTERVAL`、`ZOOWAY_SLOT_ARCHIVE_RETENTION_DAYS` | `Control` | `5m` / `14` 天 | 异常尾段巡检周期与 `.retained` 快照保留天数。 |

### Kafka 异步总线模式（`ZOOWAY_STORAGE_MODE=mq`）

> [!WARNING]
> 启用 `mq` 前须保持 `ZOOWAY_LOG_REPORT_MODE=push`，不可与 `pull` 混用。

| 变量名 | 作用域 | 默认值 / 范围 | 作用与使用方式 |
| --- | --- | --- | --- |
| `ZOOWAY_BILLING_MQ_PROVIDER` | `全节点` | `kafka` | 账务消息队列实现标识。 |
| `ZOOWAY_MQ_BROKERS` | `全节点` | **该模式必填** | Kafka Broker 地址列表，如 `billing-kafka:9092`。 |
| `ZOOWAY_MQ_TOPIC`、`ZOOWAY_MQ_GROUP` | `全节点` | **必填** / `llmgw-billing` | 账务事件 Topic 与 Control 消费组名称。 |
| `ZOOWAY_MQ_OBSERVABILITY_TOPIC`、`ZOOWAY_MQ_OBSERVABILITY_GROUP` | `全节点` | `<topic>.observability` / `<group>.observability` | 链路、推理正文与用量事件独立的 Topic 与消费组。 |
| `ZOOWAY_MQ_CONSUMERS`、`ZOOWAY_MQ_OBSERVABILITY_CONSUMERS` | `Control` | 随 CPU 自动 / `1` | Control 启动的账务消费者与观测消费者并发数。 |
| `ZOOWAY_MQ_INFLIGHT`、`ZOOWAY_MQ_OBSERVABILITY_QUEUE_SIZE` | `Gateway` / `Protocol` | `8192` / `4096` | 单生产 JVM 允许的未确认账务在途上限与观测缓冲队列容量。 |
| `ZOOWAY_MQ_TIMEOUT_MS`、`ZOOWAY_MQ_HEALTH_INTERVAL` | `全节点` | `3000` / `3s` | 发送确认超时毫秒数与通道健康检查周期。 |
| `ZOOWAY_MQ_POLL_RECORDS`、`ZOOWAY_MQ_FETCH_MIN_BYTES`、`ZOOWAY_MQ_FETCH_MAX_WAIT_MS` | `Control` | `2048` / `524288` / `200` | 单次拉取记录数、最小拉取字节与最大等待毫秒数。 |
| `ZOOWAY_MQ_MAX_PENDING_PER_DAY`、`ZOOWAY_MQ_OUTBOX_RETENTION_DAYS` | `Control` | `1000000` / `14` 天 | Kafka 降级转 PG Outbox 时的单日准入水位与 Outbox 保留天数。 |
| `ZOOWAY_MQ_INIT_TOPIC`、`ZOOWAY_MQ_TOPIC_PARTITIONS`、`ZOOWAY_MQ_TOPIC_REPLICATION_FACTOR`、`ZOOWAY_MQ_TOPIC_RETENTION_MS` | `Control` | `false` / `12` / `1` / `604800000` | 是否自动建 Topic，以及自动创建时的分区数、副本数与保留毫秒数（默认 7 天）。 |
| `ZOOWAY_MQ_CLIENT_PROPERTIES`、`ZOOWAY_MQ_OBSERVABILITY_CLIENT_PROPERTIES` | `全节点` | 空 | 可选，指向 Kafka SASL/TLS 扩展 `.properties` 文件路径。 |

---

<a id="provider-env"></a>
## 上游供应商环境变量兜底

> [!TIP]
> **推荐使用运营后台托管加密密钥**（通过 `ZOOWAY_CREDENTIAL_KEY` 加密落库，无需重启即可轮换）。仅在自动化 CI/CD 或希望把上游密钥交给外部 Secret Manager 注入容器时使用下方环境变量，均由 `Protocol`（单机模式下即 `app` 容器）读取。

| 变量名 | 默认值 / 枚举值 | 适用上游与作用 |
| --- | --- | --- |
| `DEEPSEEK_API_KEY`、`DEEPSEEK_BASE_URL`、`DEEPSEEK_ANTHROPIC_BASE_URL` | `https://api.deepseek.com` | DeepSeek 官方 OpenAI / Anthropic 协议接口密钥与基址。 |
| `MOONSHOT_API_KEY`、`KIMI_BASE_URL` | `https://api.moonshot.cn` | 月之暗面 Kimi 密钥与基址。 |
| `DASHSCOPE_API_KEY`、`DASHSCOPE_WORKSPACE_ID`、`BAILIAN_BASE_URL`、`BAILIAN_ENABLED` | `BAILIAN_ENABLED=true` | 阿里云百炼 / DashScope 密钥、业务空间 ID 与启用开关。 |
| `ARK_API_KEY`、`ARK_BASE_URL`、`ARK_ENABLED` | `https://ark.cn-beijing.volces.com` / `true` | 火山方舟（豆包）密钥、基址与启用开关。 |
| `OPENROUTER_API_KEY`、`OPENROUTER_BASE_URL` | `https://openrouter.ai/api/v1` | OpenRouter 聚合渠道密钥与基址。 |
| `AWS_BEARER_TOKEN_BEDROCK`、`BEDROCK_BASE_URL` | `https://bedrock-runtime.us-east-1.amazonaws.com/openai/v1` | Amazon Bedrock Bearer 凭据与区域基址。 |
| `BEDROCK_CHAT_AUTH`、`BEDROCK_CONVERSE_AUTH` | `bearer` / `aws-sigv4`（`bearer` \| `aws-sigv4`） | Bedrock OpenAI 兼容与 Converse 接口的鉴权方式。 |
| `AWS_ACCESS_KEY_ID`、`AWS_SECRET_ACCESS_KEY`、`AWS_SESSION_TOKEN`、`AWS_REGION` | 空 | Bedrock SigV4 签名凭据与区域。 |
| `VERTEX_API_KEY`、`VERTEX_BASE_URL`、`VERTEX_AUTH` | `google-key`（`google-key` \| `google-adc`） | Google Vertex AI 密钥、基址与鉴权方式。 |
| `GOOGLE_CLOUD_PROJECT`、`GOOGLE_CLOUD_LOCATION`、`GOOGLE_APPLICATION_CREDENTIALS`、`GOOGLE_CLOUD_QUOTA_PROJECT` | 空 | Vertex AI ADC（服务账号 JSON）项目、区域与凭据文件路径。 |

---

<a id="performance-and-jvm"></a>
## 性能、连接池与 JVM 调优

| 变量名 | 作用域 | 默认值 / 枚举值 | 作用与使用方式 |
| --- | --- | --- | --- |
| `ZOOWAY_DEFAULT_HEAP` | `Compose` / 镜像入口 | `1536m`（B 单机合设）/ `2560m`（A 外置库与 C 微服务） | 仅调整容器等值固定堆大小（同时设 `-Xms` 与 `-Xmx`）的快捷变量，优先级低于 `ZOOWAY_JVM_OPTS` / `JAVA_TOOL_OPTIONS` 中的显式堆参数。 |
| `ZOOWAY_JVM_OPTS` | `Compose` / 启动脚本 | G1GC、CompactObjectHeaders、`G1HeapRegionSize=4m`、AOT 与固定堆 | 只传 `-Xms` 或 `-Xmx` 时，另一项由 JVM 决定。指定其他 GC、自定义 AOT 参数或旧 CDS 参数（含 `-Xshare:*`、`-XX:SharedArchiveFile`、`-XX:ArchiveClassesAtExit`、`-XX:DumpLoadedClassList` 和 `-XX:SharedClassListFile`）时，脚本不再注入默认 AOT 缓存。 |
| `ZOOWAY_GATEWAY_JVM_OPTS`、`ZOOWAY_PROTOCOL_JVM_OPTS`、`ZOOWAY_CONTROL_JVM_OPTS` | `Compose` 微服务 | 继承 `ZOOWAY_JVM_OPTS` | 微服务拆分模式下按角色分别指定堆大小与 GC 参数。 |
| `JAVA_TOOL_OPTIONS` | `全节点` | 空 | JVM 原生参数入口，可传入诊断和 APM 参数。启动脚本同样检查上述堆、GC 与 CDS/AOT 选项。 |
| `SPRING_REACTOR_CONTEXT_PROPAGATION` | `Gateway` / `Protocol` | `auto`（`auto` \| `limited`） | `auto` 自动跨响应式算子传递 MDC 与追踪上下文。纯转发场景可实测 `limited`。 |
| `SERVER_TOMCAT_THREADS_MAX` | `Control` | Spring Boot 默认 `200` | Control Servlet 工作线程上限。 |
| `ZOOWAY_HTTP_LISTEN_BACKLOG` | `Gateway` / `Protocol` | `8192` | Netty 服务端 TCP `SO_BACKLOG` 队列长度。 |
| `ZOOWAY_HTTP_PROVIDER_MAX_CONNECTIONS`、`ZOOWAY_HTTP_PROVIDER_MAX_PENDING`、`ZOOWAY_HTTP_PROVIDER_ACQUIRE_TIMEOUT`、`ZOOWAY_HTTP_PROVIDER_MAX_IDLE` | `Protocol` | `6144` / `2048` / `3s` / `60s` | Protocol 调用上游供应商的 Netty 连接池参数。 |
| `ZOOWAY_HTTP_INTERNAL_MAX_CONNECTIONS`、`ZOOWAY_HTTP_INTERNAL_MAX_PENDING`、`ZOOWAY_HTTP_INTERNAL_ACQUIRE_TIMEOUT`、`ZOOWAY_HTTP_INTERNAL_MAX_IDLE` | `Gateway` | `6144` / `2048` / `3s` / `60s` | Gateway 委派调用独立 Protocol 的内部连接池参数。 |
| `ZOOWAY_HTTP_CONTROL_MAX_CONNECTIONS`、`ZOOWAY_HTTP_CONTROL_MAX_PENDING`、`ZOOWAY_HTTP_CONTROL_ACQUIRE_TIMEOUT`、`ZOOWAY_HTTP_CONTROL_MAX_IDLE` | `Gateway` / `Protocol` | `128` / `512` / `500ms` / `60s` | 业务节点访问 Control 目录与上报接口的连接池参数。 |
| `ZOOWAY_HTTP_WALLET_MAX_CONNECTIONS`、`ZOOWAY_HTTP_WALLET_MAX_PENDING`、`ZOOWAY_HTTP_WALLET_ACQUIRE_TIMEOUT`、`ZOOWAY_HTTP_WALLET_MAX_IDLE` | `Gateway` / `Protocol` | `8` / `32` / `200ms` / `60s` | 钱包实时预冻结专用隔离连接池参数。 |
| `ZOOWAY_IO_URING_ACCEPT_MULTISHOT`、`ZOOWAY_IO_URING_CQ_SIZE`、`ZOOWAY_IO_URING_WORKERS` | `Gateway` / `Protocol` | `false` / `16384` / `max(2, CPU)` | Linux 内核支持 `io_uring` 且启用原生传输时的底层调优参数。 |

---

<a id="env-recipes"></a>
## 常见 `.env` 场景配置模板

<a id="recipe-enterprise-host"></a>
### 场景 A1 · 企业内部自建 · 单机 / 裸机（外置 PG / RDS、关闭正文留存、2560m 固定堆）

沿用外置库安装时的数据库密码与核心密钥。若在裸机上直接执行 `java -jar`，请在 `-jar` 前加 `-Xms2560m -Xmx2560m`，`ZOOWAY_DEFAULT_HEAP` 由镜像启动脚本读取。

```dotenv
TZ=Asia/Shanghai
ZOOWAY_SITE_NAME='Acme AI Gateway'
CONTROL_ACCOUNTS_JDBC_URL=jdbc:postgresql://your-rds-host:5432/zooway
CONTROL_ACCOUNTS_DB_USER=zooway
CONTROL_INFERENCE_CAPTURE=none
ZOOWAY_DEFAULT_HEAP=2560m
```

<a id="recipe-enterprise-k8s"></a>
### 场景 A2 · 企业内部自建 · Kubernetes 无状态多副本（外置 PG + 共享 NFS 槽位）

Kubernetes `Deployment` 的各副本挂载同一 RWX NFS 卷（如 `/nfs/billing`）。设置 `ZOOWAY_STORAGE_MODE=nfs-slot` 后，存活的 Pod 可接手续报宕机节点未确认的账务。数据库密码与密钥通过 Secret 注入。

```dotenv
TZ=Asia/Shanghai
ZOOWAY_SITE_NAME='Acme AI Gateway'
CONTROL_ACCOUNTS_JDBC_URL=jdbc:postgresql://your-rds-host:5432/zooway
CONTROL_ACCOUNTS_DB_USER=zooway
CONTROL_INFERENCE_CAPTURE=none
ZOOWAY_STORAGE_MODE=nfs-slot
ZOOWAY_SLOT_SCOPE=prod-k8s
ZOOWAY_NFS_BILLING_DIR=/nfs/billing
ZOOWAY_DEFAULT_HEAP=2560m
```

在写入账务的容器中，按 [Deployment 示例](../deploy/nfs-deployment/kubernetes.yaml)将下面这项加入 `env`。每个 Pod 启动时都需要自己的 `POD_UID`，请勿在共享配置中写死。

```yaml
- name: POD_UID
  valueFrom:
    fieldRef:
      fieldPath: metadata.uid
```

<a id="recipe-commercial"></a>
### 场景 B · 商业 API 站点（反向代理、邮箱注册、逐笔预扣）

建议保留以下计费默认值。需要改用租约时，先核对[适用条件与每个 Pod 的额度上限](#billing-and-media)。把下例的 `192.0.2.10/32` 换成实际外层代理地址。没有外层代理时请删去这一项。

```dotenv
TZ=Asia/Shanghai
ZOOWAY_SITE_NAME='MyAI Hub'
ZOOWAY_PG_DATA=/data/zooway-pg
CONTROL_BILLING_MODE=full
CONTROL_PREPAID_RESERVE_MODE=strict
CONTROL_INFERENCE_RETENTION=7d
CONTROL_SIGNUP_SMTP_HOST=smtp.example.com
CONTROL_SIGNUP_SMTP_PORT=465
CONTROL_SIGNUP_SMTP_SECURITY=tls
CONTROL_SIGNUP_SMTP_FROM=noreply@example.com
CONTROL_SIGNUP_SMTP_USERNAME=noreply@example.com
CONTROL_SIGNUP_SMTP_PASSWORD=your-smtp-app-password
GATEWAY_ACCOUNTS_TRUSTED_PROXIES=127.0.0.1/32,192.0.2.10/32
```

<a id="recipe-observability"></a>
### 场景 C · 接入 Elasticsearch 与 Prometheus 观测

请先准备可访问的 Elasticsearch 和 Prometheus。单机 Compose 的 `ZOOWAY_METRICS_TOKEN` 由[监控叠加编排](../deploy/monitoring/compose.yaml)传入应用，单独写进基础编排的 `.env` 不会生效。

```dotenv
CONTROL_OBSERVABILITY_MODE=elk-prometheus
CONTROL_ELASTICSEARCH_URL=http://elasticsearch:9200
CONTROL_ELASTICSEARCH_API_KEY=your-es-api-key
CONTROL_PROMETHEUS_URL=http://prometheus:9090
ZOOWAY_METRICS_TOKEN=replace-with-a-random-32-char-metrics-token
```

[部署指南](deployment.zh-CN.md) · [首次调用指南](quickstart-api.zh-CN.md) · [容量实测](benchmarks.zh-CN.md) · [安全策略](../SECURITY.md)
