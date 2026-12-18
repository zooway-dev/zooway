# 部署与首次配置指南

[English](deployment.md) · 简体中文

| 01 · [一键启动](#quick-install) | 02 · [初始化与配密钥](#first-time-setup) | 03 · [白牌与配置](#branding-and-config) | 04 · [微服务扩展](#scale-out) |
| --- | --- | --- | --- |
| 拉起应用与 PG 15 | 引导令牌、上游 Key 与团队 | 随时改站名与 Logo，无需重搭 | 独立服务、NFS 或 Kafka |

单机版 Docker Compose 同时拉起内置 Gateway、Protocol、Control、双端界面与 Nginx 的应用容器，以及独立的 PostgreSQL 15 容器；默认仅在 `127.0.0.1:8080` 暴露统一入口，宿主机无需预装 Java、Node 或数据库。

<a id="quick-install"></a>
## 1. 一键启动服务

需要 Docker Engine 25.0+ 和 Compose v2.20.2+。安装器会检查这两个版本。官方镜像面向 `linux/amd64`，采用 `azul-zulu:25-jre-headless` 与 glibc，默认以 `-XX:AOTMode=auto` 加载预训练的 Leyden AOT 缓存。指定其他 GC、旧 CDS 或自定义 AOT 参数时，启动器让位给用户配置。ARM64 支持已列入路线图。

在 Linux 或 macOS 终端按需选择形态启动；本地 PostgreSQL 15 默认保存在独立持久化卷中，重建容器不丢数据，也可通过 `ZOOWAY_PG_DATA=/data/zooway-pg` 指定宿主机数据盘路径、通过 `ZOOWAY_DIR=/srv/zooway` 自定义编排目录（三种形态默认使用各自独立目录与卷，避免混用数据库与待上报日志）：

```bash
# 默认单机合设版（B 场景，适合单台 2C4G）：zooway（1536m 固定堆）+ 本地 PostgreSQL 15，配置保存在 ~/.zooway
curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | bash

# 单机外置库版（A 场景，适合应用独占 2C4G + 独立 PG / 云 RDS）：zooway（2560m 固定堆），配置保存在 ~/.zooway-external-pg
# 在 Bash 中输入外置库密码，避免写入命令历史。默认端口为 5432，默认库名为 zooway。
(
  printf 'PostgreSQL password: ' >&2
  IFS= read -r -s CONTROL_ACCOUNTS_DB_PASSWORD || exit 1
  printf '\n'
  export CONTROL_ACCOUNTS_DB_PASSWORD
  curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | \
    bash -s -- --external-pg --db-host your-rds-host --db-port 5432 --db-user zooway
)

# 微服务拆分参考编排（C 场景）：独立 Gateway + Protocol + Control（各 2560m 固定堆）+ PG 15，配置保存在 ~/.zooway-cluster
curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | bash -s -- --cluster
```

如果不习惯管道执行，也可手动下载文件后启动（手动外置库版请下载 `compose.external-pg.yaml` 并保存为 `compose.yaml`，并在 `.env` 中填入真实 `CONTROL_ACCOUNTS_JDBC_URL`、`CONTROL_ACCOUNTS_DB_USER` 与 `CONTROL_ACCOUNTS_DB_PASSWORD`；微服务参考编排请下载 `deploy/cluster/compose.yaml` 并保存为 `compose.yaml`）：

```bash
# 单机合设版手动启动示例
mkdir -p ~/.zooway && cd ~/.zooway
curl -fsSLO https://raw.githubusercontent.com/zooway-dev/zooway/main/deploy/standalone/compose.yaml
curl -fsSLO https://raw.githubusercontent.com/zooway-dev/zooway/main/deploy/standalone/init-env.sh
bash init-env.sh
docker compose up -d --wait

# 外置库版手动启动示例（须先编辑 ~/.zooway-external-pg/.env 填入外置库地址与密码）
mkdir -p ~/.zooway-external-pg && cd ~/.zooway-external-pg
curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/deploy/standalone/compose.external-pg.yaml -o compose.yaml
curl -fsSLO https://raw.githubusercontent.com/zooway-dev/zooway/main/deploy/standalone/init-env.sh
bash init-env.sh
# 启动前编辑 .env，填写外置库 JDBC 地址、用户名并替换随机数据库密码。
docker compose up -d --wait
```

Windows PowerShell 用户下载 `compose.yaml` 与 `init-env.ps1` 后依次运行 `.\init-env.ps1` 与 `docker compose up -d --wait`。如从本地 Git 源码自行构建镜像，须先 `build` 再 `up`（在 `build` 命令加 `--build-arg ENABLE_AOT=false` 可跳过构建期 AOT 训练以加快本地调试）：

```bash
# 单机版从仓库根目录本地构建并启动
bash deploy/standalone/init-env.sh
docker compose --env-file deploy/standalone/.env -f deploy/standalone/compose.yaml -f deploy/standalone/compose.build.yaml build
docker compose --env-file deploy/standalone/.env -f deploy/standalone/compose.yaml -f deploy/standalone/compose.build.yaml up -d --wait

# 三进程版从仓库根目录本地构建并启动（共用 deploy/standalone/.env）
bash deploy/standalone/init-env.sh
docker compose --env-file deploy/standalone/.env -f deploy/cluster/compose.yaml -f deploy/cluster/compose.build.yaml build
docker compose --env-file deploy/standalone/.env -f deploy/cluster/compose.yaml -f deploy/cluster/compose.build.yaml up -d --wait
```

初始化脚本会自动生成四项随机密钥写入对应部署目录的 `.env`：数据库密码、首次初始化引导令牌、托管凭据主密钥与三进程内部服务令牌（若在首次安装前通过 Shell 环境变量传入某项凭据，安装器会自动持久化写入 `.env`；重跑遇到与 `.env` 不一致的外部值时会直接报错拦截）。

安装器固定读取本目录的 `.env` 和 `compose.yaml`，保留同目录的 `compose.override.yaml`（或 `.yml`）。同一个键最后一次赋值生效。持久化密钥、外置库参数与数据目录须填字面量，包含 `$` 时可用单引号。既有值与传入值冲突时，安装器在写入前退出。

生产部署建议在 `.env` 中设置 `ZOOWAY_IMAGE_TAG=v0.0.1`，让所有 Zooway 预构建镜像使用同一版本。默认值为 `latest`。单独指定完整镜像名会覆盖该版本。

| 部署形态 | 默认目录与 `.env` 路径 |
| --- | --- |
| 默认单机合设（`--standalone`） | `~/.zooway/.env` |
| 外置 PostgreSQL / RDS（`--external-pg`） | `~/.zooway-external-pg/.env` |
| 三进程微服务参考（`--cluster`） | `~/.zooway-cluster/.env` |

**`.env` 在服务运行后可随时按需修改，但切勿删除**：修改端口、白牌名等配置后执行 `docker compose up -d --wait` 即平滑生效且数据全保留；一旦删掉并重新生成密钥，新密码将无法连接原有 PostgreSQL，新主密钥 `ZOOWAY_CREDENTIAL_KEY` 也无法解密已托管的上游 API Key。请妥善保管并独立备份此文件。

<a id="first-time-setup"></a>
## 2. 首次初始化与配置上游密钥

### 第 1 步　读取生效的引导令牌

安装器仅打印读取命令。请在私密终端执行安装结束时显示的两条命令。以默认单机版为例。

```bash
cd ~/.zooway
docker compose --env-file .env -p zooway-studio -f compose.yaml exec -T app printenv CONTROL_ACCOUNTS_ADMIN_TOKEN
```

复制命令输出的令牌，勿将其分享或写入日志。外置库版和集群版请沿用安装器输出的目录、项目名和文件参数。单机版与外置库版从 `app` 读取，集群版从 `control` 读取。

### 第 2 步：完成首次初始化并登录运营后台

打开 `http://127.0.0.1:8080/control/`，切换到顶部中间的 **首次初始化** 页签：

![Zooway 首次初始化界面](../assets/setup-bootstrap.png)

按界面依次填写四项：

1. **启动引导令牌**填入上一步输出的 `CONTROL_ACCOUNTS_ADMIN_TOKEN` 值。
2. **初始运维用户名**：默认 `admin`，可按需修改。
3. **运维控制台密码**：至少 12 个字符、不超过 72 字节。
4. **关联门户账号密码**：至少 12 个字符，且**必须与运维控制台密码不同**。

点击 **完成初始化**。随后用刚创建的运维账号登录后台，首次登录会按安全提示修改一次临时运维密码；关联门户账号密码保持不变。

### 第 3 步：填写上游供应商 API Key

登录运营后台后，在左侧菜单进入 **模型目录与发布**，切换到 **供应商** 页签：

- 接入内置供应商，例如 `deepseek-official`、`bailian-beijing`、`volcengine-ark-beijing`、`openrouter` 等，直接点击该行右侧的 **编辑** 按钮。
- 接入 OpenAI、Anthropic、Gemini 或自建 vLLM / 中转站，点击右上角新增供应商并填写 **默认 Base URL**。

在弹出的 **编辑供应商** 窗口中，找到 **供应商默认 API 凭据** 区域：

![编辑供应商与托管加密 API Key](../assets/setup-provider-key.png)

1. 将 **凭据操作** 下拉框选为 **设置托管加密 API Key**，已配置过时会显示为 **轮换托管加密 API Key**。
2. 在 **新托管 API Key** 输入框粘贴上游平台签发的明文 API Key。该字段为写专用，保存后服务端会使用主密钥加密落库并立即清空明文。
3. 点击 **保存变更**。

保存后，顺手切到同页的 **接入点 Endpoints** 与 **公开模型发布** 页签，确认要对外暴露的模型已启用；如需调整采购底价或对外售价，在左侧 **价目与定价** 中核对。

### 第 4 步：创建团队、授权模型并充值

运营后台权限本身**不附带**模型调用权限，所有 API 调用都按团队计费与隔离。在左侧菜单进入 **租户与团队**，点击 **新建团队** 创建普通团队，再点开该团队的管理弹窗：

![团队成员管理与模型授权](../assets/setup-team-grant.png)

1. **配置资金**：在弹窗上方的 **钱包与结算方式** 中为预付团队充入可用余额，或切为后付并设置授信上限。
2. **添加成员**：在 **团队成员与权限** 下拉框选中刚才初始化生成的门户账号，勾选 **设为团队管理员** 后点击 **添加成员**。
3. **授权模型**：在 **显式模型授权** 输入框填入允许调用的公开模型名，多个模型用英文逗号分隔，点击 **保存授权**。

### 第 5 步：在租户门户签发 API Key

打开 `http://127.0.0.1:8080/portal/`，用第 2 步设置的**关联门户账号密码**登录。点击右上角 **控制台**，确认已选中刚创建的团队，进入左侧 **API Keys**，点击 **新建 API Key**：

![门户新建 API Key 与安全护栏](../assets/setup-portal-key.png)

填写 **Key 名称**，按需设置有效期、预算上限、RPM / TPM 限速、来源 IP 白名单与模型白名单，点击 **签发 API Key**。生成的 `sk-...` 密钥**仅展示一次**，立刻复制保存即可填入 OpenAI / Anthropic / Gemini SDK，或直接在左侧 **Playground** 发送第一条对话。

<a id="branding-and-config"></a>
## 3. 白牌、正文留存与常用配置

白牌无需重新部署：既可以在后台 **系统设置与审计 → 站点白标** 直接修改站名、Logo 和图标即时生效，也可以在 `~/.zooway/.env` 中设置环境变量后在 `~/.zooway` 目录执行 `docker compose up -d --wait` 应用。

默认配置会在 `CONTROL_INFERENCE_CAPTURE=answer` 下归档请求正文与拼合回答 30 天。如需通过环境变量自定义站点名称或关闭新增正文与媒体留存，在 `~/.zooway/.env` 中追加以下配置并重启应用容器：

```dotenv
ZOOWAY_SITE_NAME='你的品牌名'
CONTROL_INFERENCE_CAPTURE=none
```

关闭留存不会删除此前已写入的历史记录，历史记录按保留策略自动过期；请求汇总、账务流水与审计日志拥有独立生命周期。在后台 **系统设置与审计 → 站点白标** 手工保存过品牌设置后，以页面保存的站名为准。

| 配置项 | 用途 |
| --- | --- |
| `ZOOWAY_HTTP_PORT`、`ZOOWAY_BIND` | 修改宿主机监听端口与绑定地址，公网部署建议保持 `127.0.0.1` 并在外层挂载 HTTPS 反向代理，同时收紧 `/control/` 与 `/admin/` 访问范围（使用 Docker 25–27 时注意配合宿主机防火墙限制同网段直连）。 |
| `GATEWAY_ACCOUNTS_TRUSTED_PROXIES` | 公网反代下正确提取真实客户端 IP 所需的 CIDR 白名单；因内置 Nginx 经回环转发至 Gateway，须包含 `127.0.0.1/32` 与外层反代网段（例如 `127.0.0.1/32,10.0.0.0/8`）。 |
| `ZOOWAY_PG_DATA` | 指定 PostgreSQL 15 宿主机挂载路径，例如 `/data/zooway-pg`；留空时默认使用 Docker 持久化卷 `pg-data`。 |
| `TZ` | 统一应用与 PostgreSQL 的业务时区，例如 `Asia/Shanghai`。 |
| `ZOOWAY_CREDENTIAL_KEY` | 托管上游凭据主密钥，升级与迁移时必须沿用原值。 |
| `CONTROL_INFERENCE_CAPTURE`、`CONTROL_INFERENCE_RETENTION` | 正文归档模式与保留天数，设为 `none` 可停写新增正文与媒体原件。 |
| `ZOOWAY_DEFAULT_HEAP`、`ZOOWAY_JVM_OPTS` | 覆盖出厂固定堆或追加 JVM 参数；镜像默认固化 `-XX:+UseG1GC -XX:+UseCompactObjectHeaders -XX:G1HeapRegionSize=4m` 与场景固定堆（单机合设 `1536m`、外置库及独立微服务 `2560m`）。仅调整堆大小可直接改 `ZOOWAY_DEFAULT_HEAP` 或在 `ZOOWAY_JVM_OPTS` 成对传入 `-Xms`/`-Xmx`（传 `-XX:AOTMode=off` 可显式关闭 AOT）；微服务还可分别用 `ZOOWAY_GATEWAY_JVM_OPTS`、`ZOOWAY_PROTOCOL_JVM_OPTS`、`ZOOWAY_CONTROL_JVM_OPTS` 按角色覆盖。 |
| `SPRING_REACTOR_CONTEXT_PROPAGATION` | 默认 `auto`；追求极限纯转发吞吐时可设为 `limited`。 |
| `CONTROL_SIGNUP_SMTP_HOST`、`CONTROL_SIGNUP_SMTP_FROM` | 开启门户自助邮箱注册与找回密码，按需补齐 SMTP 账号、密码与 TLS 配置。 |

常规停机执行 `docker compose down` 会保留持久卷；除非明确要清空全部数据，不要使用 `down -v`。

<a id="scale-out"></a>
## 4. 三种部署形态与默认堆配置

所有 4 个官方镜像均预置原生 JDK 25 Leyden AOT 缓存与 `-XX:G1HeapRegionSize=4m`（避免 1 MiB 账务上报批次触发 Humongous GC，并锁定 AOT 缓存 Region 一致性），开服即按对应形态固定等值初始堆与最大堆：

| 形态 | 适用机器 | 使用镜像 | 默认堆 (`-Xms = -Xmx`) | 说明 |
| --- | --- | --- | --- | --- |
| **B · 单机合设（默认）** | 单台 2C4G | `ghcr.io/zooway-dev/zooway` + 本地 PG 15 | **`1536m`** | 默认 `install.sh` 一键拉起，给同机 PG 与系统页缓存留足余量（2C2G 小机可设 `ZOOWAY_JVM_OPTS="-Xms1024m -Xmx1024m"`） |
| **A · 单机外置库** | 应用独占 2C4G + 独立 PG / 云 RDS | `ghcr.io/zooway-dev/zooway`（同一镜像） | **`2560m`** | `install.sh --external-pg` 或 `deploy/standalone/compose.external-pg.yaml` 激活，不起本地 PG 容器 |
| **C · 多机 / K8s 微服务** | Gateway / Protocol / Control 各独占 2C4G + 独立 PG / RDS | `zooway-gateway`、`zooway-protocol`、`zooway-control` | **各 `2560m`** | 三个镜像出厂即默认 2560m，直接拆到多机或 K8s 独立扩缩；多副本场景可进一步接入共享 NFS 槽位或 Kafka（单机试跑 `deploy/cluster/compose.yaml` 建议 12G+ 内存或手动调小 `ZOOWAY_JVM_OPTS`） |

[文档导航](README.zh-CN.md) · [环境变量参考](configuration.zh-CN.md) · [首次调用指南](quickstart-api.zh-CN.md) · [安全策略](../SECURITY.md)
