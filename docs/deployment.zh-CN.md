# 部署与首次配置指南

[English](deployment.md) · 简体中文 · [使用手册](README.zh-CN.md)

默认 Docker Compose 编排运行一个 Zooway 容器（内含 Gateway、Protocol、Control、双端界面与 Nginx）和独立的 PostgreSQL 15 容器。只在 `127.0.0.1:8080` 暴露统一入口，宿主机无需预装 Java、Node 或数据库。

> [!IMPORTANT]
> **v0.0.3 升至 v0.0.4** 直接替换应用镜像，数据库保持 V2，无新增迁移。**v0.0.2 旧站**仍须停写备份并迁移至 V2。两种起点均请先看[升级与回退](upgrade.zh-CN.md)。**新装 v0.0.4** 请准备空库，Control 在同一事务内执行 V1、V2 和出厂初始化，无需手工执行 SQL。

<a id="quick-install"></a>
## 1. 一键启动服务

使用 **Docker Engine 25.0+**、**Docker Compose v2.20.2+** 和 `linux/amd64` 镜像。安装器会检查这两个版本。

在 Linux 或 macOS 上首次试用时，按部署形态**任选一条**命令。下方示例从 `main` 下载文件并拉取 `latest` 镜像，两者的更新时间可能不同。生产部署或希望与本指南版本一致时，请[将文件和镜像锁定到同一标签](#production-install)。

```bash
# 方式一（推荐 · B 单机合设，适合单台 2C4G） · 应用（1536m 固定堆）+ 本地 PostgreSQL 15，目录 ~/.zooway
curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | bash

# 方式二（A 外置 PostgreSQL / 云 RDS，适合应用独占 2C4G） · 应用（2560m 固定堆），目录 ~/.zooway-external-pg
# 在 Bash 中隐藏输入密码，避免写入命令历史。默认端口 5432、默认库名 zooway
(
  printf 'PostgreSQL password: ' >&2
  IFS= read -r -s CONTROL_ACCOUNTS_DB_PASSWORD || exit 1
  printf '\n'
  export CONTROL_ACCOUNTS_DB_PASSWORD
  curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | \
    bash -s -- --external-pg --db-host your-rds-host --db-port 5432 --db-user zooway
)

# 方式三（C 微服务拆分参考） · 独立 Gateway + Protocol + Control（各 2560m 固定堆）+ PG 15，目录 ~/.zooway-cluster
curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | bash -s -- --cluster
```

先用 `curl -fsSi http://127.0.0.1:8080/readyz` 确认返回 HTTP 200，再访问下列默认入口。

| 入口 | 默认地址 | 凭据 |
| --- | --- | --- |
| 运营后台 | `http://127.0.0.1:8080/control/` | 初始化用引导令牌，之后用具名管理员账号 |
| 租户门户 | `http://127.0.0.1:8080/portal/` | 门户账号 |
| 模型 API | `http://127.0.0.1:8080/gateway` | 团队 API Key |

OpenAI 兼容客户端的基址用 `/gateway/v1`。客户端会自行追加 API 版本时，基址用 `/gateway`，最终请求路径如 `/gateway/v1/messages` 或 `/gateway/v1beta/models/{model}:generateContent`。外层反代须保留这些路径、鉴权头、SSE 和 WebSocket 升级。

本地 PostgreSQL 15 默认保存在独立持久化卷中，重建容器不丢数据。如需挂载宿主机数据盘或更改编排目录，可在安装前指定 `ZOOWAY_PG_DATA=/data/zooway-pg` 或 `ZOOWAY_DIR=/srv/zooway`。三种形态默认使用各自独立的目录与 Compose 项目名，避免混用数据库与待上报日志。

| 部署形态 | 默认目录与 `.env` 路径 |
| --- | --- |
| 单机合设（`--standalone`） | `~/.zooway/.env` |
| 外置 PostgreSQL / RDS（`--external-pg`） | `~/.zooway-external-pg/.env` |
| 三服务微服务参考（`--cluster`） | `~/.zooway-cluster/.env` |

### 凭据文件与版本锁定

安装器将数据库密码、启动引导令牌、托管凭据主密钥（`ZOOWAY_CREDENTIAL_KEY`）和内部服务令牌写入 `.env`。新装本地编排时会随机生成缺少的凭据。外置 PostgreSQL 需提供已有密码，新站须使用空库。

- 首次安装前若已在 Shell 中提供上述四项凭据，`install.sh` 会保存它们，后续重跑遇到冲突值会报错。密钥、外置库参数与数据目录使用字面量，含 `$` 的值用单引号包裹。
- 单独安全备份 `.env`。重置数据库密码可能导致应用无法连接原库，更换主密钥可能导致已托管的上游密钥无法解密。
- 管理时沿用安装器输出的项目名、`.env`、`compose.yaml` 及已有的 `compose.override.yaml` 或 `.yml`。`ZOOWAY_REF` 选择下载的文件，在 `.env` 设置 `ZOOWAY_IMAGE_TAG` 才能持久锁定镜像版本。完整镜像名优先。

<a id="production-install"></a>
### 生产安装、Windows 与源码构建

新站先确认[目标版本](https://github.com/zooway-dev/zooway/releases)及所需镜像全部可用，文件和镜像使用同一标签。将 `mode` 设为 `standalone`、`external-pg` 或 `cluster`，使用新目录并确认该项目没有沿用旧卷。

```bash
set -eu
version=v0.0.4
mode=standalone
case "$mode" in
  standalone)  dir="$HOME/.zooway";             file=standalone/compose.yaml ;;
  external-pg) dir="$HOME/.zooway-external-pg"; file=standalone/compose.external-pg.yaml ;;
  cluster)     dir="$HOME/.zooway-cluster";     file=cluster/compose.yaml ;;
  *) exit 1 ;;
esac
mkdir -m 700 "$dir"
cd "$dir"
base="https://raw.githubusercontent.com/zooway-dev/zooway/$version/deploy"
curl -fsSL "$base/$file" -o compose.yaml
curl -fsSLO "$base/standalone/init-env.sh"
bash init-env.sh
printf 'ZOOWAY_IMAGE_TAG=%s\n' "$version" >> .env
```

外置 PostgreSQL 15+ 在启动前编辑 `.env`，填写 `CONTROL_ACCOUNTS_JDBC_URL`、`CONTROL_ACCOUNTS_DB_USER`，并替换自动生成的 `CONTROL_ACCOUNTS_DB_PASSWORD`。排查 Shell 环境变量覆盖，确认每个 Zooway 镜像都是所选版本。

```bash
docker compose --env-file .env -f compose.yaml config --images
docker compose --env-file .env -f compose.yaml pull
docker compose --env-file .env -f compose.yaml up -d --wait
```

Windows 用户将同版编排下载为 `compose.yaml`，再下载 [init-env.ps1](../deploy/standalone/init-env.ps1)。在 PowerShell 运行 `.\init-env.ps1`，在 `.env` 中设置镜像标签和数据库参数，随后执行上面的三条 Compose 命令。WSL 挂载盘无法保持 `0600` 权限时也可采用此方法。

从源码构建时，在仓库根目录选择下方一组命令。两种形态共用 `deploy/standalone/.env`。开发调试时可在构建命令末尾加 `--build-arg ENABLE_AOT=false` 跳过 AOT 训练。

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

前四步由站长完成。第 5 步请普通成员从自己的团队发起一次调用，这样才能验证交付和计费。

### 第 1 步　读取生效的引导令牌

在私密终端执行安装器输出的命令，默认单机示例如下。外置库使用 `~/.zooway-external-pg` 和 `-p zooway-external-pg`。三服务使用 `~/.zooway-cluster` 和 `-p zooway-cluster`，从 `control` 容器读取。

```bash
cd ~/.zooway
docker compose --env-file .env -p zooway-studio -f compose.yaml exec -T app printenv CONTROL_ACCOUNTS_ADMIN_TOKEN
```

复制输出的令牌，切勿分享或写入日志。

### 第 2 步　初始化管理员并登录

打开 `http://127.0.0.1:8080/control/`，选择 **首次初始化**。登录框右上角可切换中英文。

![首次初始化只需引导令牌、运维用户名和运维密码](../assets/setup-bootstrap-zh.png)

[查看初始化表单大图](../assets/setup-bootstrap-zh.png)

填写 **启动引导令牌** 和 **初始运维用户名**（默认 `admin`），设置 **运维控制台密码**。密码至少 12 个字符，按 UTF-8 编码最多 72 字节。

点击 **完成初始化** 后会自动登录。若中途断开，先尝试用刚设置的运维密码登录，避免重复初始化。用环境变量或双密码脚本部署时，请按提示更换临时运维密码。

通过该表单初始化时，关联门户账号暂时没有本地密码。需要使用时，点顶栏 **去门户**，验证当前运维密码，再设置独立的门户密码。

<a id="quick-upstream"></a>
### 第 3 步　接入供应商，按需试用模型

![初始化引导中的供应商卡片，DeepSeek 已配置密钥](../assets/setup-provider-key-zh.png)

[查看供应商选择页大图](../assets/setup-provider-key-zh.png)

1. **选择供应商**。卡片标有 **已配置** 只表示已检测到密钥，点击即可选模型。其他供应商需填写密钥。选 **自定义供应商** 时，填写名称、兼容 OpenAI 对话的 API 地址和密钥，保留地址中所需的版本路径。
2. **获取模型清单**。**保存并获取模型清单** 和 **保存并下一步** 都会保存密钥并拉取清单，不发送对话。继承该密钥的其他线路也会使用它。选一个对话型号，或手动输入。
3. **发送测试消息** 会向所选线路发一次真实请求，可能同时保存新型号和接入点。站点承担采购成本，无需对客报价、充值或授信。每位管理员每分钟最多试用 3 次，每次最多输出 128 Token。试用不会发布、授权、自动重试或换站。结果不明时先核对调用记录。直接点 **下一步** 可跳过调用并保留选择。
4. 在 **选择使用方式** 中选[公司内部员工](#operator-internal)、[个人付费用户](#operator-b2c)或[签约客户](#operator-b2b)，再点 **进入工作台**。这会设置全站默认首页和菜单。想稍后决定，可点 **跳过，进入工作台**。

分开部署时，Protocol 读取供应商环境变量。**已配置** 只代表响应的实例，实际执行时会再次核对。后台托管密钥由 `ZOOWAY_CREDENTIAL_KEY` 加密。轮换前请在 **供应商** 中核对目标地址和受影响的线路。接入 Azure OpenAI 或 Microsoft Foundry 时，先升级所有执行节点，再用 **快速接入** 核对部署名，按需配置[资源密钥或身份](configuration.zh-CN.md#microservices-and-routing)。

> [!IMPORTANT]
> **新站**仅本次短对话可以使用未上架线路。**从 v0.0.2 升级的站点**须先上架调用名、单独授权诊断团队，并满足发布受众限制。向全部客户团队开放也不能跳过此检查。

<a id="publish-and-deliver"></a>
### 第 4 步　发布与交付

在工作台按当前进度点 **继续接入**、**继续准备发布** 或 **继续交付**。也可从 **模型发布 → 快速接入** 选择供应商和型号。

1. **确认线路**。复用或创建接入点，等待协议校验完成。点 **重新检查** 只核对配置，不调用模型。
2. **确认调用名**。沿用已有调用名，或填写新名称，点 **预览发布**，核对协议后 **确认发布**。新发布默认对游客隐藏模型与价格，对客报价与授权需另行设置。给已有调用名 **确认追加候选** 后，已授权团队可能改走新线路，请事先核对受影响的协议和成本。
3. **核对成本与规格**。在 **生效权限与报价试算** 核对币种和每百万 Token 单价，逐条查看主备线路的缓存命中、未命中和输出等费项。**采购缺价排查** 列出受影响的已发布模型。明确填入的零价有效，采购成本不全时试算不显示预计毛利。预付或有限授信的后付对话需在 **模型接入管理 → 模型型号** 设置上下文窗口和最大输出，按所有线路都支持的规格填写正整数。编辑框中 1 K Token 等于 1,024 Token。列表中 1,000 和 1,024 的整倍数均可简写为 K，填写精确上限时请切换到 Token。
4. **选择开放范围**。按[经营场景](#operator-guide)完成交付。有范围选择时默认 **仅指定团队可用**。选择 **全部团队可用 → 确认开放** 须同时有 `catalog` 和 `accounts` 权限，覆盖符合条件的现有与后续普通团队。客户组和合同标签限制仍然生效。切回指定团队时保留原有单独授权。

   ![示例团队的成员角色、单独授权与当前生效的模型](../assets/setup-team-grant-zh.png)

   [查看团队授权大图](../assets/setup-team-grant-zh.png)

5. **交接给成员**。部门或客户团队授权生效后，在 **成员接入说明** 点 **复制说明**，核对门户地址、团队、调用名和协议再分享。说明不含密钥。

<a id="outbound-policy"></a>
#### 按需调整线路

供应商要求特定参数或 SDK 请求头时，按[出站策略](configuration.zh-CN.md#outbound-policy)先在一个接入点试配。按实际发往上游的协议选规则，核对成功响应中允许返回给客户的头。原生体检跳过对话改写，请用普通对话验证。

后台与门户统一使用 Zooway 雾海蓝，弹窗和多列编辑表单的标签在输入框上方。配置 **业务候选池** 时，在右侧抽屉调整候选顺序，按需展开 **动态加权**。下拉列表展开时，按一次 `Esc` 先收起列表。

#### 可选的管理员诊断

有 `catalog` 权限的管理员各用自己的诊断 Key，共用 **系统诊断团队**。门户不列出这个团队，普通 API Key 不能使用它。诊断授权不改变客户权限。

- **新站的诊断团队**默认后付且不设授信上限。已上架且有可用接入点的调用名默认可供诊断。要排除个别调用名，请在 **团队与组织**（内部场景为 **部门与团队**）打开 **内置团队 → 诊断模型权限**。升级站保留原访问方式与结算方式。从 v0.0.2 升级的站点在同一入口编辑单独授权。
- **完整体检和自由试调** 由诊断团队结算。先核对其适用报价和可用余额或授信。优先使用常规定价规则，仅在未命中规则时，具备 `pricing` 权限的管理员才能为已获授权的调用名单独补诊断价。若命中但不可用，请修正原规则。补价不授予权限，也不影响客户。
- 展开 **完整体检（可选）**，按需选择协议，点 **完整体检 · 查看费用**。核对调用次数、预计采购费、付款团队及报价。图像检查的预留额只覆盖该项，还需为前面的调用留出费用。**确认发起** 后才会调用模型。**去试调** 只打开试调页。

### 第 5 步　从门户验证交付

请成员登录 `http://127.0.0.1:8080/portal/`。如用第 2 步的关联账号，请先将它加入目标团队。进入 **控制台 → 工作台总览**，核对当前团队，选择已授权的模型和协议。

- **先在线体验**。选择原生协议，无需个人 Key，核对费用后手动发送一次。
- **接入我的软件**，或从 **API Keys → 新建 API Key** [签发个人 Key](quickstart-api.zh-CN.md#personal-key)。

![门户新建个人 API Key 的有效期和可用模型设置](../assets/setup-portal-key-zh.png)

[查看新建 Key 表单大图](../assets/setup-portal-key-zh.png)

试用可在 **高级设置** 选择 **1 小时** 或 **1 天**，按需核对模型、预算、来源 IP 和速率限制。门户新建 Key 默认开启[有序故障重试和渠道亲和](quickstart-api.zh-CN.md#routing)。内部部门的 Key 不设金额预算。**签发 API Key** 后仅展示一次完整密钥。请自行保管，先[免费检查授权](quickstart-api.zh-CN.md#check-access)，再[发起请求](quickstart-api.zh-CN.md#first-request)。

<a id="operator-guide"></a>
### 按经营场景交付

有 `operations` 权限的管理员可在侧栏底部或 **导航与功能** 更改全站默认场景，已有授权和计费规则保持不变。**扩展能力** 控制高级入口的显示。按 Ctrl+K 或 ⌘K 打开 **全部功能**，可搜索当前账号有权限的页面。

<a id="operator-internal"></a>
#### 公司内部员工

选择已有部门，或点 **创建内部部门 → 创建并选中**。只有内部自建站点能新建部门。部门统计用量与采购成本，无需对客价、钱包或授信，创建后不能改为收费团队。需要授权时，点 **给团队授权 → 保存授权**。选择已有门户用户或 **新建员工账号**，再明确点 **添加成员**。请员工发起请求，按所选模型与协议[核对本人用量](#operator-bill)。

使用飞书、钉钉、企业微信或 LDAP 时，在 **目录同步与 SCIM** 为同步源点 **预览差异**。手动同步前逐项核对部门、人员、管理员和授权来源。撤回本目录授权时，其他来源可能仍有效。退出团队只撤销这名成员在该团队的 Key，停用整个账号会撤销全部会话与 Key。确认前检查是否包含待核项，目录或授权变化后重新预览。SCIM 使用实时推送。

<a id="operator-b2b"></a>
#### 签约客户

选择客户团队，或点 **新建团队 → 创建并选中**。预付团队初始余额为零，新建后付团队还需 `finance` 权限。新增授权时点 **核对报价与授权**，确认预计合同价再 **保存授权**。条款有变化时重新预览。添加成员，点 **管理团队资金** 核对余额或授信上限，再对比[客户收费](#operator-bill)与每次上游尝试的采购成本。

- **调整后付授信** 时，核对币种及修改前后的额度。清空输入不会取消上限，解除限制需选 **取消上限**，点 **更新授信上限**，再点 **确认取消授信上限**。变更记录和交付确认页可核对调整，复制给客户的交付单只列当前额度。
- **对公充值或后付回款超时** 时，先在原团队点 **按原凭证回查**，也可展开 **按原凭证号查充值或回款**，输入完整凭证号。未查到时再核对银行凭据和归档。同一笔重试沿用原号、金额、币种和原因。确认是另一笔交易才用新号，即使金额相同。

<a id="operator-b2c"></a>
#### 个人付费用户

试算个人钱包报价，设置 **注册默认模型** 后按新用户复核。该清单用于以后新建的个人团队。对外营业前，请有 `finance` 权限的管理员核对以下三项。

1. 在 **收款与充值** 查看支付渠道。**已保存** 表示配置已存。**能下单** 表示正式渠道已启用，且本地检查匹配个人钱包币种与可用充值档。**已验证到账** 还需当前渠道版本的正式订单和匹配的充值流水。点 **核对订单** 查看依据。测试订单不能验证正式收款。
2. 在工作台核对首笔实付。确认同一用户为自己的个人团队正式充值到账后，成功调用所选调用名并产生同币种正金额实扣。核验使用全部可查账务历史，不发邮件、不付款、不调用模型。
3. 在经营首页的 **经营异常** 选择日期，从 **未到账订单**、**充值后调用失败** 或 **渠道亏损** 直达对应订单或账单，保留时段和筛选条件。订单按下单时间，调用和亏损按请求时间。待支付订单先核对商户账单，避免重复入账。

<a id="operator-bill"></a>
### 核对一笔租户请求

1. 请成员按[首次调用指南](quickstart-api.zh-CN.md#first-request)发送一次已确认费用的请求并保留 `X-Request-Id`。排查时只需[脱敏报障信息](quickstart-api.zh-CN.md#support)。
2. 在首页 **成员请求核账** 查看请求号，或到 **成本中心 → 全部账单** 精确查询。部门和客户交付指引仅检查近 7 天内至多 50 笔匹配账单，未显示时请按原请求号查账。
3. 核对团队、调用名、协议、时间和币种。例如 A 失败后换到 B，按 B 的交付用量核对一笔客户费用，再分开核对 A、B 的采购记录。B 成功不能证明 A 已可用。已知接入点缺生效采购价卡时，采购账按零入账并标记 `priceSource=DEFAULT_ZERO`。实际成本仍未知，不能按免费估算毛利。
4. 预付看实扣和冻结释放，后付分开看应收和回款。有调整时查看原账单的调整流水。缺单、超时或交付待确认时，先在 **全链路诊断** 查原请求，再决定是否重试。选中线路不代表上游已收到请求。

<a id="branding-and-config"></a>
## 3. 站点白标、正文留存与常用配置

### 站点白标与正文留存策略

在 **系统设置 → 站点白标** 修改站名、Logo 和网站图标，保存后即时生效，无需重启。

默认保留请求正文与拼合回答 **30 天**（`CONTROL_INFERENCE_CAPTURE=answer`、`CONTROL_INFERENCE_RETENTION=30d`）。接入敏感流量前先确定正文与媒体留存策略。若要设置初始站名并关闭新增正文采集，编辑部署目录的 `.env`，先摘流排空，再沿用原 Compose 项目与编排文件执行 `docker compose up -d --wait`。所有服务和外部采集器保持相同策略。

```dotenv
ZOOWAY_SITE_NAME='你的品牌名'
CONTROL_INFERENCE_CAPTURE=none
```

- 在后台 **站点白标** 手工保存过品牌后，重启时以页面保存的站名为准。
- 关闭正文采集不会删除此前已写入的历史记录（它们按原保留期自动过期）。请求汇总、账务流水与审计日志拥有独立生命周期。

### 租户手册与支持渠道

在 **系统设置 → 站点白标** 的 **租户手册** 中，可保留双语官方手册、改用自己的公开手册地址或隐藏外部手册入口。链接中不要携带凭据。门户内置的首次调用、查账和报障指引以及管理员的部署手册仍然可用。

在 **支持渠道** 添加最多 8 个联系方式并调整顺序。默认开启 **对游客可见**，内部群或内部工单请关闭该开关。仅当访客有可见渠道时，门户才显示 **支持** 入口。

- 可上传不超过 10 MiB 的 PNG、JPEG 或 WebP。点 **裁剪** 可框选二维码，四周留白。浏览器压缩后单张不超过 128 KiB，总计不超过 512 KiB。若要修改已保存的裁剪范围，请重新选择原图。
- 可使用外部图片 URL 或 `/` 开头的站内路径，单张不超过 512 KiB。外部图床须允许后台和门户匿名跨域读取。内部二维码建议直接上传。
- 跳转链接留空时仅展示联系方式。网页链接在新标签页打开，邮件和受支持的即时通讯链接会唤起对应应用。

### 单机常用配置速查

完整配置见[环境变量参考](configuration.zh-CN.md)。对外收费前请核对[计费与逐笔预扣](configuration.zh-CN.md#billing-and-media)。

| 配置项 | 用途 |
| --- | --- |
| `ZOOWAY_HTTP_PORT`、`ZOOWAY_BIND` | 修改宿主机端口与绑定地址。公网部署保持 `127.0.0.1` 并挂外层 HTTPS 反代，同时收紧 `/control/` 与 `/admin/` 访问范围（Docker 25–27 请配合宿主机防火墙限制同网段直连）。 |
| `GATEWAY_ACCOUNTS_TRUSTED_PROXIES` | 反代场景下正确提取客户端真实 IP 的可信 CIDR 列表。内置 Nginx 经回环连接 Gateway，须包含 `127.0.0.1/32`，其他地址只加入实际代理链上的可信节点。 |
| `ZOOWAY_PG_DATA` | 指定 PostgreSQL 15 宿主机数据目录（如 `/data/zooway-pg`）。留空使用持久化卷 `pg-data`。 |
| `TZ` | 统一应用与 PostgreSQL 的业务时区（如 `Asia/Shanghai`）。 |
| `ZOOWAY_CREDENTIAL_KEY` | 托管上游凭据主密钥，升级与迁移时必须沿用原值。 |
| `CONTROL_INFERENCE_CAPTURE`、`CONTROL_INFERENCE_RETENTION` | 正文归档模式与保留时长，设 `CONTROL_INFERENCE_CAPTURE=none` 停写新增正文与媒体原件。 |
| `ZOOWAY_DEFAULT_HEAP`、`ZOOWAY_JVM_OPTS` | 调整固定堆大小或追加 JVM 参数。镜像默认启用 G1GC、`CompactObjectHeaders`、`G1HeapRegionSize=4m`、AOT 与等值固定堆。微服务模式可用 `ZOOWAY_{GATEWAY,PROTOCOL,CONTROL}_JVM_OPTS` 按角色覆盖，传 `-XX:AOTMode=off` 可显式关闭 AOT。 |
| `SPRING_REACTOR_CONTEXT_PROPAGATION` | 默认 `auto`。追求极限纯转发吞吐时设为 `limited`。 |
| `CONTROL_SIGNUP_SMTP_HOST`、`CONTROL_SIGNUP_SMTP_FROM` | 开启门户邮箱自助注册与密码找回，按需补齐端口、账号、密码与 TLS 配置。 |

> [!WARNING]
> 常规停机请使用 `docker compose down`（保留数据卷）。除非明确打算清空全部数据，切勿执行 `docker compose down -v`。

<a id="scale-out"></a>
## 4. 三种部署形态与默认堆配置

[生产镜像构建文件](../deploy/standalone/Dockerfile)使用 JDK 21 构建后端。四份 `linux/amd64` 镜像基于 `azul-zulu:25-jre-headless`，预置 JDK 25 AOT 缓存与 `-XX:G1HeapRegionSize=4m`。指定其他垃圾回收器、自定义 AOT 或旧版 CDS 参数时，启动器不再注入默认 AOT 配置。

| 形态 | 适用机器 | 使用镜像 | 默认堆 (`-Xms = -Xmx`) | 说明 |
| --- | --- | --- | --- | --- |
| **B · 单机合设（默认）** | 单台 2C4G | `ghcr.io/zooway-dev/zooway` + 本地 PG 15 | **`1536m`** | 为 PostgreSQL、JVM 堆外开销及系统预留内存。小规格主机可调整 `ZOOWAY_DEFAULT_HEAP` 并在实际负载下验证。 |
| **A · 单机外置库** | 应用独占 2C4G + 独立 PG / 云 RDS | `ghcr.io/zooway-dev/zooway`（同一镜像） | **`2560m`** | `install.sh --external-pg` 或 `compose.external-pg.yaml` 激活，不启本地 PG |
| **C · 多机 / K8s 微服务** | Gateway / Protocol / Control 各独占 2C4G + 独立 PG / RDS | `zooway-gateway`、`zooway-protocol`、`zooway-control` | **各 `2560m`** | 各服务独立扩缩。[三服务编排示例](../deploy/cluster/compose.yaml)自带本地 PostgreSQL 15，单机试跑建议 12 GiB 以上内存或调小堆。[NFS 或 Kafka](configuration.zh-CN.md#scale-out-storage) 需另行配置。 |

<a id="kubernetes-settings"></a>
## 5. Kubernetes 可选配置

以下步骤用于同版配置变更。更换版本前请先核对[升级路径](upgrade.zh-CN.md)。v0.0.3 升至 v0.0.4 沿用 V2，有冗余时可逐台摘流替换。从 v0.0.2 升级需停旧版并由单实例迁移。

[单机清单](../deploy/standalone/kubernetes.yaml)中的应用可从同命名空间的 `zooway-settings` ConfigMap 读取两项非敏感设置（也可以跳过此步沿用默认值）。部署前先准备 `zooway-credentials` Secret 并将清单里的本地镜像改为集群可拉取版本。

> [!TIP]
> 数据库密码、主密钥与服务令牌请始终留在 Secret 中。上游供应商凭据优先用后台托管密钥，或放进 `zooway-providers` Secret。模型发布、路由和定价继续通过运营后台操作以保留完整审计。

| 变量 | 单机嵌入 | 三服务拆分 | [示例 ConfigMap](../deploy/standalone/configmap.example.yaml) 效果 |
| --- | --- | --- | --- |
| `ZOOWAY_SITE_NAME` | `app` | `Control` | 设置初始站名为 `Acme AI`（后台手工保存的站名仍优先） |
| `CONTROL_INFERENCE_CAPTURE` | `app` | `Gateway`、`Protocol`、`Control` 一致 | 设为 `none` 停写新增正文与媒体，保留历史数据与正常计费 |

### 应用配置并滚动替换

修改 ConfigMap 前先备份上一版文件。已运行的 Pod 必须[重建替换](https://kubernetes.io/docs/concepts/configuration/configmap/)才能读取新环境变量（单副本替换期间会短暂不可用）。

```sh
kubectl -n zooway apply -f deploy/standalone/configmap.example.yaml
kubectl -n zooway rollout restart statefulset/zooway
kubectl -n zooway rollout status statefulset/zooway
```

### 三服务拆分部署

如需拆分运行三个独立工作负载，按上表把 `configMapKeyRef` 复制到对应 Pod 模板，并为单副本预留维护窗口（依赖重启期间 Gateway `/readyz` 可能短暂返回 HTTP 503）。

1. 切换正文采集策略前先暂停新流量，等待在途请求排空。
2. 应用 ConfigMap 后，按 **Control → Protocol → Gateway** 顺序依次滚动替换，每步确认就绪再继续（保持 PostgreSQL 运行）。
3. 确认全部副本策略一致且 `/readyz` 返回 HTTP 200 后恢复流量。

### 回退、核对与变量优先级

- 回退时重新应用上一版 ConfigMap，再次替换 Pod 并检查就绪状态。此前没有该 ConfigMap 且无其他工作负载共用时，先移除它再替换 Pod。仅回滚工作负载不会还原 ConfigMap。
- 设为 `none` 后，推理详情接口返回 `INFERENCE_CAPTURE_DISABLED`。恢复 `answer` 后，保留期内的历史正文重新可读。停采期间[照常计费](#operator-bill)，正文不会补录。
- [同名环境变量](https://kubernetes.io/docs/reference/kubernetes-api/core/pod-v1/)按显式 `env`、后列 `envFrom`、先列 `envFrom`、镜像默认值的顺序生效。避免在 Secret 中重复设置这两个键。

[使用手册](README.zh-CN.md) · [环境变量参考](configuration.zh-CN.md) · [首次调用与对账](quickstart-api.zh-CN.md) · [安全策略](../SECURITY.md)
