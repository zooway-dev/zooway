# 部署与首次配置指南

[English](deployment.md) · 简体中文 · [使用手册](README.zh-CN.md)

通过 Docker Compose 一键拉起单机全功能网关（内置 Gateway、Protocol、Control、双端界面与 Nginx）以及独立的 PostgreSQL 15 容器；默认仅在 `127.0.0.1:8080` 暴露统一入口，宿主机无需预装 Java、Node 或数据库。

> [!TIP]
> **已有运行中的 Zooway 站点？** 请直接查看[升级与回退指南](upgrade.zh-CN.md)，保留原有数据库、凭据与日志卷，不要重新初始化。

<a id="quick-install"></a>
## 1. 一键启动服务

环境要求：**Docker Engine 25.0+**、**Docker Compose v2.20.2+**，官方镜像支持 `linux/amd64`（安装器会自动校验版本；ARM64 支持已列入路线图）。

在 Linux 或 macOS 终端按你的宿主机形态任选一条执行：

```bash
# 方式一（推荐 · B 单机合设，适合单台 2C4G）：应用（1536m 固定堆）+ 本地 PostgreSQL 15，目录 ~/.zooway
curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | bash

# 方式二（A 外置 PostgreSQL / 云 RDS，适合应用独占 2C4G）：应用（2560m 固定堆），目录 ~/.zooway-external-pg
# 在 Bash 中隐藏输入密码，避免写入命令历史；默认端口 5432、默认库名 zooway
(
  printf 'PostgreSQL password: ' >&2
  IFS= read -r -s CONTROL_ACCOUNTS_DB_PASSWORD || exit 1
  printf '\n'
  export CONTROL_ACCOUNTS_DB_PASSWORD
  curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | \
    bash -s -- --external-pg --db-host your-rds-host --db-port 5432 --db-user zooway
)

# 方式三（C 微服务拆分参考）：独立 Gateway + Protocol + Control（各 2560m 固定堆）+ PG 15，目录 ~/.zooway-cluster
curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | bash -s -- --cluster
```

启动完成后，即可通过以下三个默认入口访问服务：

| 入口 | 默认地址 | 用途 |
| --- | --- | --- |
| 运营后台 | `http://127.0.0.1:8080/control/` | 首次初始化、配置上游密钥、定价路由与财务对账 |
| 租户门户 | `http://127.0.0.1:8080/portal/` | 模型广场、在线体验、签发团队 API Key 与自助查账 |
| API 统一入口 | `http://127.0.0.1:8080/gateway/v1` | OpenAI / Anthropic / Gemini 协议调用基址 |

本地 PostgreSQL 15 默认保存在独立持久化卷中，重建容器不丢数据；如需挂载宿主机数据盘或更改编排目录，可在安装前指定 `ZOOWAY_PG_DATA=/data/zooway-pg` 或 `ZOOWAY_DIR=/srv/zooway`。三种形态默认使用各自独立的目录与 Compose 项目名，避免混用数据库与待上报日志：

| 部署形态 | 默认目录与 `.env` 路径 |
| --- | --- |
| 单机合设（`--standalone`） | `~/.zooway/.env` |
| 外置 PostgreSQL / RDS（`--external-pg`） | `~/.zooway-external-pg/.env` |
| 三服务微服务参考（`--cluster`） | `~/.zooway-cluster/.env` |

### 凭据文件与版本锁定

初始化脚本首次运行会自动生成四项随机密钥并写入对应目录的 `.env`：数据库密码、首次初始化引导令牌、托管凭据主密钥（`ZOOWAY_CREDENTIAL_KEY`）以及三服务内部服务令牌。

- 若首次安装前已在 Shell 中导出某项凭据，安装器会将其持久化写入 `.env`；后续重跑遇到与 `.env` 冲突的外部环境变量时会直接报错拦截。
- 安装器固定读取本目录 `.env` 与 `compose.yaml`，并保留同目录的 `compose.override.yaml`（或 `.yml`）。同一键以最后一次赋值为准；密钥、外置库参数与数据目录须填字面量（含 `$` 时请用单引号包裹）。
- 生产环境建议在 `.env` 中通过 `ZOOWAY_IMAGE_TAG` 固定[已发布版本](https://github.com/zooway-dev/zooway/releases)（默认为 `latest`；显式指定完整镜像名优先）。`ZOOWAY_REF` 仅决定安装器下载哪一版编排与初始化脚本。

> [!IMPORTANT]
> **请独立备份 `.env`，切勿在已有站点上删除后重新生成。** 新的数据库密码无法连接原有 PostgreSQL，新的 `ZOOWAY_CREDENTIAL_KEY` 也无法解密已托管的上游 API Key。修改端口等启动配置后，在原目录沿用原项目名执行 `docker compose up -d --wait` 应用（重建容器会短暂中断服务）。

### 手动下载、Windows 与源码构建

如果不习惯管道执行，也可手动下载文件后启动（外置库版请保存为 `compose.yaml` 后先在 `.env` 中填入真实库地址与密码；三服务版请下载 `deploy/cluster/compose.yaml`）：

```bash
# 单机合设版手动启动
mkdir -p ~/.zooway && cd ~/.zooway
curl -fsSLO https://raw.githubusercontent.com/zooway-dev/zooway/main/deploy/standalone/compose.yaml
curl -fsSLO https://raw.githubusercontent.com/zooway-dev/zooway/main/deploy/standalone/init-env.sh
bash init-env.sh
docker compose up -d --wait

# 外置 PostgreSQL / RDS 手动启动
mkdir -p ~/.zooway-external-pg && cd ~/.zooway-external-pg
curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/deploy/standalone/compose.external-pg.yaml -o compose.yaml
curl -fsSLO https://raw.githubusercontent.com/zooway-dev/zooway/main/deploy/standalone/init-env.sh
bash init-env.sh
# 启动前编辑 .env，填入外置库 JDBC 地址、用户名与真实数据库密码
docker compose up -d --wait
```

Windows PowerShell 用户下载 `compose.yaml` 与 `init-env.ps1` 后，依次运行 `.\init-env.ps1` 与 `docker compose up -d --wait`（WSL 挂载盘无法保持 `0600` 权限时也建议改用 PowerShell 助手）。

如需从本地 Git 源码自行构建而非拉取 GHCR 镜像，先 `build` 再 `up`（调试时可追加 `--build-arg ENABLE_AOT=false` 跳过构建期 AOT 训练以加速）：

```bash
# 单机版从仓库根目录本地构建并启动
bash deploy/standalone/init-env.sh
docker compose --env-file deploy/standalone/.env -f deploy/standalone/compose.yaml -f deploy/standalone/compose.build.yaml build
docker compose --env-file deploy/standalone/.env -f deploy/standalone/compose.yaml -f deploy/standalone/compose.build.yaml up -d --wait

# 三服务版从仓库根目录本地构建并启动（共用 deploy/standalone/.env）
bash deploy/standalone/init-env.sh
docker compose --env-file deploy/standalone/.env -f deploy/cluster/compose.yaml -f deploy/cluster/compose.build.yaml build
docker compose --env-file deploy/standalone/.env -f deploy/cluster/compose.yaml -f deploy/cluster/compose.build.yaml up -d --wait
```

<a id="first-time-setup"></a>
## 2. 首次初始化与配置上游密钥

按以下 5 步完成首位管理员开户、配置加密上游密钥、创建团队并签发第一把可用的 API Key。

### 第 1 步：读取生效的引导令牌

在私密终端中执行安装器输出的两条读取命令（以下为默认单机版示例；外置库版与三服务版请替换成对应目录和项目名，三服务版从 `control` 容器读取）：

```bash
cd ~/.zooway
docker compose --env-file .env -p zooway-studio -f compose.yaml exec -T app printenv CONTROL_ACCOUNTS_ADMIN_TOKEN
```

复制输出的令牌，切勿分享或写入日志。

### 第 2 步：完成首次初始化并登录运营后台

打开 `http://127.0.0.1:8080/control/`，切换到 **首次初始化**。以下界面截图基于 v0.0.2（登录框右上角可切换中英文；如仍在使用 v0.0.1，界面仅提供简体中文）。

![Zooway 首次初始化界面](../assets/setup-bootstrap-zh.png)

按界面填写四项：

1. **启动引导令牌**：粘贴第 1 步输出的 `CONTROL_ACCOUNTS_ADMIN_TOKEN`。
2. **初始运维用户名**：默认 `admin`，可按需修改。
3. **运维控制台密码**：至少 12 个字符、不超过 72 字节。
4. **关联门户账号密码**：至少 12 个字符，且**必须与运维控制台密码不同**。

点击 **完成初始化** 后，用刚创建的运维账号登录后台。首次登录会提示修改临时运维密码；关联门户账号的密码保持不变。

### 第 3 步：填写上游供应商 API Key

登录运营后台后，进入左侧 **模型与渠道 → 供应商**：

- 接入内置供应商（如 `deepseek-official`、`bailian-beijing`、`volcengine-ark-beijing`、`openrouter` 等），直接点击该行右侧的 **编辑**。
- 接入 OpenAI、Anthropic、Gemini 或自建 vLLM / 中转站，点击 **新增供应商** 并填写 **默认 Base URL**。

在 **编辑供应商** 弹窗中找到 **供应商默认凭据**：

![编辑供应商与托管加密 API Key](../assets/setup-provider-key-zh.png)

1. 将 **凭据操作** 选为 **设置托管加密 API Key**（已配置过时显示为 **轮换托管加密 API Key**）。
2. 在 **新托管 API Key** 粘贴上游平台签发的明文 API Key——该字段为写专用，保存后服务端立即用 `ZOOWAY_CREDENTIAL_KEY` 加密落库并清空明文。
3. 点击 **保存变更**。

随后确认三个发布前置条件：
- 在 **接入点** 确认目标线路已启用并通过校验；
- 在 **公开模型发布** 将同一型号的接入点绑定到公开模型名（**按协议指定路由**留空使用默认顺序；一旦显式配置，仅开放列出的协议）；
- 在 **价目与定价** 核对采购价与对客价。

> [!NOTE]
> 升级已有站点会保留原有模型分类。如果 `qwen-audio-3.1-realtime-flash` 或 `qwen-audio-3.1-realtime-plus` 仍在「音频处理」中，可在 **模型与渠道 → 模型库** 将分类改为 **realtime（实时语音）**，以便门户按「实时语音」筛选。

### 第 4 步：创建团队、授权模型并配置资金

运营后台权限**不附带**模型调用权限，所有 API 调用均按团队计费与隔离。进入左侧 **租户与团队**，点击 **新建团队** 创建普通团队，再打开管理弹窗：

![团队成员管理与模型授权](../assets/setup-team-grant-zh.png)

1. **配置资金**：在 **钱包与结算方式** 中为预付团队充入余额，或切为后付并设置授信上限。
2. **添加成员**：在 **团队成员与权限** 中按登录名、姓名或 ID 查找门户用户（点 **＋** 可就地新建账号并回填），按需勾选 **设为团队管理员**，点 **添加成员** 生效。
3. **授权模型**：在 **单独授权的模型** 中搜索、按厂商筛选，或用 **批量粘贴 → 加入已选** 录入准确公开模型名（先处理未匹配项再保存；无模型浏览权限时请向发布人员核对名称）。点击 **保存授权** 后核对 **当前生效的模型**（客户组和合同标签可能进一步收窄范围）。

### 第 5 步：在租户门户签发 API Key

打开 `http://127.0.0.1:8080/portal/`，用第 2 步设置的**关联门户账号密码**登录。点击右上角 **控制台**，确认顶栏选中刚创建的团队，进入 **API Keys → 新建 API Key**：

![门户新建 API Key 与安全护栏](../assets/setup-portal-key-zh.png)

填写 **Key 名称**，按需设置有效期、预算上限、RPM / TPM 限速、来源 IP 白名单与模型白名单，点击 **签发 API Key**。生成的 `sk-...` 密钥**仅展示一次**，立刻复制保存即可填入 SDK，或直接在左侧 **在线体验** 发送测试对话。完整多协议示例见[首次调用与对账指南](quickstart-api.zh-CN.md)。

<a id="operator-guide"></a>
### 按业务场景落地与核对首笔账

登录后可在运营首页或 **系统设置与审计 → 导航管理** 选择站点预设，为所有管理员调整常用菜单顺序、首页指标和首次引导（不改变权限、路由或价格）。也可以选「稍后设置」保留当前布局、选「完整模式」展示全部授权页面，或在「全部功能」中置顶页面、按本机浏览器恢复默认侧栏。

> [!TIP]
> 验收调用和扣款时，**请务必使用普通租户团队的 API Key**。运营调试台的调用记在管理员诊断团队下，无法验证普通租户的授权与计费结果。若看不到某个功能入口，请由具备对应账号、模型、定价、审计或财务权限的同事协助。

<a id="operator-internal"></a>
#### 企业内部自建

接入一个上游供应商，发布模型并授权给目标部门团队。在首页选中该部门团队，由成员用团队 Key 发起一次已获准调用后[核对用量](#operator-bill)。如列表缺少模型，对照团队生效授权与 Key 模型白名单。无需开启公开注册或支付。

<a id="operator-b2b"></a>
#### 企业供货（B2B）

按合同为客户团队试算采购价与对客价，确认预付余额或授信条件，安全交付团队 Key 并确认对方签收。打开[客户账单](#operator-bill)，对比同一笔对客收费与每次上游尝试的采购成本；遇到用量待核或缺价时，先查明原因再对账。

<a id="operator-b2c"></a>
#### 个人零售（B2C）

实测一次新用户注册，确认默认可见模型与定价。用原支付订单核对充值入账，再用[请求号](#operator-bill)核对钱包实扣；未见入账先查原订单。首页只检查有限的近期记录，「待核对」不代表支付失败，引导也不会自动下单或调用模型。

<a id="operator-bill"></a>
### 核对一笔租户请求

1. 请用户按[首次调用指南](quickstart-api.zh-CN.md#first-request)免费校验权限并发起一笔已确认费用的请求，仅接收[脱敏报障信息](quickstart-api.zh-CN.md#support)（即使客户端中途断开，也要保留 `X-Request-Id`）。
2. 在 **账务与任务运维 → 全部账单** 按请求号查询，核对团队、模型、时间与币种。租户用量以最终交付的那次尝试为准；如果发生跨站重试，各次上游采购成本分别记录，但对客只按原请求计费一次。
3. 预付团队核对实扣、冻结释放与钱包流水；后付团队分开核对应收与回款。遇到缺单或待核，先查明原因再决定重试或人工调账。
4. 具备审计权限时，打开 **全链路诊断** 查看失败阶段：被拒请求优先核对余额/授信、Key 预算、限速与并发（429 也可能来自上游）。仅选中路由不能证明上游已收到请求，证据不全时保留待查并向上游核实。

<a id="branding-and-config"></a>
## 3. 站点白标、正文留存与常用配置

### 站点白标与正文留存策略

站点白标**无需重新部署**：随时在后台 **系统设置与审计 → 站点白标** 修改站名、Logo 和网站图标即可即时生效；也可以在 `.env` 中通过环境变量配置初始值。

默认配置在 `CONTROL_INFERENCE_CAPTURE=answer` 下保留请求正文与拼合回答 **30 天**。如需通过环境变量设置初始站名或关闭新增正文与媒体归档，在 `~/.zooway/.env` 追加后执行 `docker compose up -d --wait`：

```dotenv
ZOOWAY_SITE_NAME='你的品牌名'
CONTROL_INFERENCE_CAPTURE=none
```

- 在后台 **站点白标** 手工保存过品牌后，重启时以页面保存的站名为准。
- 关闭正文采集不会删除此前已写入的历史记录（它们按原保留期自动过期）；请求汇总、账务流水与审计日志拥有独立生命周期。

### 租户手册与支持渠道

- **租户手册**（**系统设置与审计 → 站点白标 → 租户手册**）：可保留跟随语言切换的官方手册、替换为你自己的公开手册地址，或隐藏外部手册入口（链接中不要携带凭据）。无论如何设置，门户均保留离线可用的首次调用、查账与报障引导；管理员的部署手册入口不受影响。
- **支持渠道**（**站点白标 → 支持渠道**）：最多配置 8 个联系方式并调整顺序，填写名称与可选说明、图片或跳转链接。默认 **对游客可见**，内部群或内部工单请关闭该开关。门户仅在当前访客有可见渠道时显示顶栏「支持」，悬停或点击后再加载详情，支持箭头切换或横向滑动。
  - **上传图片（推荐）**：支持 PNG / JPEG / WebP（单张 ≤ 10 MiB）。可保留整张名片，或点「裁剪」框选二维码（四周留出白边），保存前可恢复整图。浏览器仅上传自动压缩后的图片（单张 ≤ 128 KiB，总计 ≤ 512 KiB）；保存后如需找回裁掉的区域，重新选择原图即可。
  - **填写图片地址**：也支持外部图片 URL 或 `/` 开头的站内路径（单张 ≤ 512 KiB）。外部图床须允许后台和门户匿名跨域读取；内部二维码建议直接上传，避免图床链接公开泄露。
  - **跳转链接**：留空时仅供展示；网页链接在新标签页打开，邮件与受支持的即时通讯协议链接直接唤起本地应用。

### 单机常用配置速查

完整 255 项生产配置见[环境变量参考](configuration.zh-CN.md)，单机最常改动的几项如下：

| 配置项 | 用途 |
| --- | --- |
| `ZOOWAY_HTTP_PORT`、`ZOOWAY_BIND` | 修改宿主机端口与绑定地址；公网部署保持 `127.0.0.1` 并挂外层 HTTPS 反代，同时收紧 `/control/` 与 `/admin/` 访问范围（Docker 25–27 请配合宿主机防火墙限制同网段直连）。 |
| `GATEWAY_ACCOUNTS_TRUSTED_PROXIES` | 反代场景下正确提取客户端真实 IP 的可信 CIDR 列表；内置 Nginx 经回环连接 Gateway，须包含 `127.0.0.1/32` 与外层反代网段（如 `127.0.0.1/32,10.0.0.0/8`）。 |
| `ZOOWAY_PG_DATA` | 指定 PostgreSQL 15 宿主机数据目录（如 `/data/zooway-pg`）；留空使用持久化卷 `pg-data`。 |
| `TZ` | 统一应用与 PostgreSQL 的业务时区（如 `Asia/Shanghai`）。 |
| `ZOOWAY_CREDENTIAL_KEY` | 托管上游凭据主密钥，升级与迁移时必须沿用原值。 |
| `CONTROL_INFERENCE_CAPTURE`、`CONTROL_INFERENCE_RETENTION` | 正文归档模式与保留时长，设为 `none` 停写新增正文与媒体原件。 |
| `ZOOWAY_DEFAULT_HEAP`、`ZOOWAY_JVM_OPTS` | 调整固定堆大小或追加 JVM 参数。镜像默认启用 G1GC、`CompactObjectHeaders`、`G1HeapRegionSize=4m`、AOT 与等值固定堆；微服务模式可用 `ZOOWAY_{GATEWAY,PROTOCOL,CONTROL}_JVM_OPTS` 按角色覆盖，传 `-XX:AOTMode=off` 可显式关闭 AOT。 |
| `SPRING_REACTOR_CONTEXT_PROPAGATION` | 默认 `auto`；追求极限纯转发吞吐时设为 `limited`。 |
| `CONTROL_SIGNUP_SMTP_HOST`、`CONTROL_SIGNUP_SMTP_FROM` | 开启门户邮箱自助注册与密码找回，按需补齐端口、账号、密码与 TLS 配置。 |

> [!WARNING]
> 常规停机请使用 `docker compose down`（保留数据卷）。除非明确打算清空全部数据，切勿执行 `docker compose down -v`。

<a id="scale-out"></a>
## 4. 三种部署形态与默认堆配置

四份官方 `linux/amd64` 镜像基于 `azul-zulu:25-jre-headless`（glibc），出厂预置原生 JDK 25 Leyden AOT 缓存（`-XX:AOTMode=auto`）与 `-XX:G1HeapRegionSize=4m`（避免 1 MiB 账务上报批次触发 G1 Humongous 分配，并锁定 AOT 缓存 Region 一致性）。当你显式指定其他 GC、旧 CDS 参数或自定义 AOT 参数时，启动器自动让位给你的配置。

| 形态 | 适用机器 | 使用镜像 | 默认堆 (`-Xms = -Xmx`) | 说明 |
| --- | --- | --- | --- | --- |
| **B · 单机合设（默认）** | 单台 2C4G | `ghcr.io/zooway-dev/zooway` + 本地 PG 15 | **`1536m`** | 默认 `install.sh` 一键拉起，为同机 PG 与系统页缓存留足余量（2C2G 小机可设 `ZOOWAY_JVM_OPTS="-Xms1024m -Xmx1024m"`） |
| **A · 单机外置库** | 应用独占 2C4G + 独立 PG / 云 RDS | `ghcr.io/zooway-dev/zooway`（同一镜像） | **`2560m`** | `install.sh --external-pg` 或 `compose.external-pg.yaml` 激活，不启本地 PG |
| **C · 多机 / K8s 微服务** | Gateway / Protocol / Control 各独占 2C4G + 独立 PG / RDS | `zooway-gateway`、`zooway-protocol`、`zooway-control` | **各 `2560m`** | 独立扩缩；多副本可进一步接入共享 NFS 槽位或 Kafka（单机试跑 `cluster/compose.yaml` 建议 12G+ 内存或调小堆） |

<a id="kubernetes-settings"></a>
## 5. Kubernetes 可选配置

[单机清单](../deploy/standalone/kubernetes.yaml)中的应用可从同命名空间的 `zooway-settings` ConfigMap 读取两项非敏感设置（也可以跳过此步沿用默认值）。部署前先准备 `zooway-credentials` Secret 并将清单里的本地镜像改为集群可拉取版本。

> [!TIP]
> 数据库密码、主密钥与服务令牌请始终留在 Secret 中；上游供应商凭据优先用后台托管密钥，或放进 `zooway-providers` Secret。模型发布、路由和定价继续通过运营后台操作以保留完整审计。

| 变量 | 单机嵌入 | 三服务拆分 | [示例 ConfigMap](../deploy/standalone/configmap.example.yaml) 效果 |
| --- | --- | --- | --- |
| `ZOOWAY_SITE_NAME` | `app` | `Control` | 设置初始站名为 `Acme AI`（后台手工保存的站名仍优先） |
| `CONTROL_INFERENCE_CAPTURE` | `app` | `Gateway`、`Protocol`、`Control` 一致 | 设为 `none` 停写新增正文与媒体，保留历史数据与正常计费 |

### 应用配置并滚动替换

修改 ConfigMap 前先备份上一版文件；已运行的 Pod 必须[重建替换](https://kubernetes.io/docs/concepts/configuration/configmap/)才能读取新环境变量（单副本替换期间会短暂不可用）：

```sh
kubectl -n zooway apply -f deploy/standalone/configmap.example.yaml
kubectl -n zooway rollout restart statefulset/zooway
kubectl -n zooway rollout status statefulset/zooway
```

### 三服务拆分部署

如需拆分运行三个独立工作负载，按上表把 `configMapKeyRef` 复制到对应 Pod 模板，并为单副本预留维护窗口（依赖重启期间 Gateway `/readyz` 可能短暂返回 HTTP 503）：

1. 切换正文采集策略前先暂停新流量，等待在途请求排空；
2. 应用 ConfigMap 后，按 **Control → Protocol → Gateway** 顺序依次滚动替换，每步确认就绪再继续（保持 PostgreSQL 运行）；
3. 确认全部副本策略一致且 `/readyz` 返回 HTTP 200 后恢复流量。

### 回退、核对与变量优先级

- **回退**：重新应用上一版 ConfigMap（若此前未创建过且无其他工作负载共用，执行 `kubectl -n zooway delete configmap zooway-settings`），随后再次滚动替换 Pod 并验就绪。仅回滚工作负载不会还原 ConfigMap。
- **核对**：切为 `none` 后，推理详情接口会返回 `INFERENCE_CAPTURE_DISABLED`（不删除已存数据）；恢复 `answer` 后，保留期内的历史正文重新可读。停采期间照常计费，正文不会补录，可按请求号[核对账单](#operator-bill)。
- **优先级**：[同名环境变量](https://kubernetes.io/docs/reference/kubernetes-api/core/pod-v1/)按 显式 `env` → 后列 `envFrom` → 先列 `envFrom` → 镜像默认值 生效，避免将这两个键重复写入 Secret。

[使用手册](README.zh-CN.md) · [环境变量参考](configuration.zh-CN.md) · [首次调用与对账](quickstart-api.zh-CN.md) · [安全策略](../SECURITY.md)
