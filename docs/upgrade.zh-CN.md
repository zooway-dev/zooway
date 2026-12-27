# 从 v0.0.2 升级到 v0.0.3 与回退

[English](upgrade.md) · 简体中文 · [部署指南](deployment.zh-CN.md) · [使用手册](README.zh-CN.md)

本指南适用于 Docker Compose 的三种预构建镜像部署。**请等[目标版本](https://github.com/zooway-dev/zooway/releases)和所需镜像全部可用后再升级。** 先用隔离恢复副本演练升级和回退，按排空耗时、数据量与分区数量预留短维护窗口。

| 起点 | Control 启动时的行为 |
| --- | --- |
| [空库新装](deployment.zh-CN.md#quick-install) | 依次执行 V1、V2，再初始化出厂目录和诊断团队，三者在同一事务中完成。 |
| v0.0.2 且 V1 校验通过 | 只追加 V2，保留自定义目录、授权、结算方式和已有开关。重启不会重刷出厂数据。 |

> [!CAUTION]
> 切换前须摘流并排空**所有旧 Gateway**，避免旧网关沿用免预扣资格。禁止两版 Control 同连一个可写库，禁止 v0.0.2 连接 V2 库。保留原 `.env`、`ZOOWAY_CREDENTIAL_KEY` 的所有版本与顺序、数据库及日志卷。切勿重新初始化或执行 `docker compose down -v`。

## 1. 定位原部署并核对 V1

使用独立 Bash 终端，排除与 `.env` 冲突的环境变量。按原部署修改 `mode`、目录和项目名。若叠加其他编排文件，在执行 `ps` 前按原顺序把对应的 `-f` 参数加到 `dc`。遇到报错先停下核查。重开终端时重新设置 `dc`，沿用第 2 步的备份路径。

```bash
set -eu
mode=standalone
case "$mode" in
  standalone)  dir="$HOME/.zooway";             project=zooway-studio;      apps=(app) ;;
  external-pg) dir="$HOME/.zooway-external-pg"; project=zooway-external-pg; apps=(app) ;;
  cluster)     dir="$HOME/.zooway-cluster";     project=zooway-cluster;     apps=(control protocol gateway) ;;
  *) exit 1 ;;
esac
cd "$dir"
test -f .env
test -f compose.yaml
dc=(docker compose --env-file .env -p "$project" -f compose.yaml)
if test -f compose.override.yaml; then
  dc+=(-f compose.override.yaml)
elif test -f compose.override.yml; then
  dc+=(-f compose.override.yml)
fi
"${dc[@]}" ps
"${dc[@]}" config --images
```

确认 `ps` 列出的是现有容器，保留下列资源。

| `mode` 取值 | 对应形态 | 本次替换的应用 | 必须保留的数据与日志 |
| --- | --- | --- | --- |
| `standalone`（B） | 单机内置库 | `app` | `postgres`、`pg-data`（或原 `ZOOWAY_PG_DATA` 路径）与 `jsonl` 卷 |
| `external-pg`（A） | 外置 PostgreSQL / RDS | `app` | 原 JDBC 地址、库名、账号密码与 `jsonl` 卷 |
| `cluster`（C） | 三服务参考编排 | `control`、`protocol`、`gateway` | 原 PG 数据、`jsonl-protocol` 与 `jsonl-gateway` 卷（三服务须使用同一版本） |

在业务库执行以下只读查询。内置库可用 `"${dc[@]}" exec postgres psql -U zooway -d zooway` 连接，用 `\q` 退出。

```sql
SELECT version, script, checksum, success
FROM flyway_schema_history
ORDER BY installed_rank;
```

预期只有一条记录，`version=1`、`script=V1__init.sql`、Flyway `checksum=-177378753`、`success=true`。遇到未知版本、失败记录、校验值不符或非空库缺历史，**立即停止**，核对库名、模式和原版文件。禁止执行 `repair`、修改历史或手工执行迁移 SQL。

## 2. 备份配置并预拉镜像

```bash
umask 077
backup=$(mktemp -d "$HOME/zooway-backup.XXXXXXXX")
cp .env compose.yaml "$backup/"
for file in compose.override.yaml compose.override.yml init-env.sh; do
  if test -f "$file"; then cp "$file" "$backup/"; fi
done
"${dc[@]}" images > "$backup/images.txt"
printf '%s\n' "$backup"
```

妥善保存打印出的路径，另行备份其他编排文件、外部密钥和原镜像的确切摘要。保留原镜像供回退使用。

沿用原编排文件。在 `.env` 中只保留一条 `ZOOWAY_IMAGE_TAG=v0.0.3`。若设置过完整镜像名 `ZOOWAY_IMAGE` 或分服务的 `ZOOWAY_*_IMAGE`，它们优先于统一标签，须同步更新。`ZOOWAY_REF` 只选择安装器下载的文件。拉取前先核对解析出的镜像。

```bash
"${dc[@]}" config --images
"${dc[@]}" pull "${apps[@]}"
```

若拉取失败，恢复原镜像配置，保持旧应用运行。

## 3. 摘流排空并验证全库备份

1. 暂停新请求和后台写入，暂存支付回调以便重放。等在途请求、长连接、作业、账务补报及消息队列排空，核对 Control 已确认账务日志。记录未结请求号、供应商任务号和回调凭证。
2. 记录站名、管理员权限、自定义模型与授权、诊断权限与结算方式、协议转换和 Batch 开关、订单与流水、分币种钱包余额与冻结额、未结请求及序列值。选一笔历史请求记录请求号、用量和完整精度金额，勿抄录凭据。
3. 只停应用，保持 PostgreSQL 运行。三服务模式下循环按 Gateway、Protocol、Control 的顺序停机。保留此时的日志卷和上报进度。

```bash
for ((i=${#apps[@]}-1; i>=0; i--)); do
  "${dc[@]}" stop "${apps[i]}"
done
```

内置 PostgreSQL 按原账号和库名导出全库。以下示例使用默认值。

```bash
"${dc[@]}" exec -T postgres pg_dump -U zooway -d zooway -Fc > "$backup/zooway.dump"
"${dc[@]}" exec -T postgres pg_restore --list < "$backup/zooway.dump" > "$backup/contents.txt"
```

外置 PostgreSQL 请创建可恢复快照，或用匹配版本的 `pg_dump -Fc` 导出。记录备份时间和快照编号。

**启动新版前须验证恢复结果。** `pg_restore --list` 只能读取归档目录。用 `pg_restore --exit-on-error` 向独立空库试恢复，或把云快照恢复到隔离实例。逐项核对 V1 历史、授权、订单、余额、冻结、账单和序列。恢复副本须与生产队列、回调及供应商隔离。验证失败就停在这一步。

## 4. 单实例迁移并验收

保持摘流，确认数据库健康且旧应用全部停止。三服务只启动一个 `control`，嵌入部署只启动一个内置 Control 的 `app`。

```bash
"${dc[@]}" up -d --no-deps --wait "${apps[0]}"
"${dc[@]}" logs --tail 100 "${apps[0]}"
```

重复第 1 步的查询。V1 应保持原样，且只新增一条 `version=2`、`script=V2__site_and_catalog.sql`、`checksum=-1184681374`、`success=true` 的记录。对照第 3 步的基线核对各项数据，尤其是诊断授权与结算方式。重启这个实例后再次核对，确认没有重刷初值。

```bash
"${dc[@]}" stop "${apps[0]}"
"${dc[@]}" up -d --no-deps --wait "${apps[0]}"
```

通过后按 Protocol、Gateway 的顺序启动其余同版服务。若自定义了主机或端口，请替换就绪检查地址。

```bash
for ((i=1; i<${#apps[@]}; i++)); do
  "${dc[@]}" up -d --no-deps --wait "${apps[i]}"
done
"${dc[@]}" ps
"${dc[@]}" images
curl -fsSi http://127.0.0.1:8080/readyz
```

- 确认 `/readyz` 返回 HTTP 200。用原管理员登录，核对站点、托管凭据与权限。若已有站点要求重新初始化，立即停下核查项目名、数据库与卷映射。
- 用原团队 Key [免费列出模型](quickstart-api.zh-CN.md#check-access)，核对调用名和别名。比对[历史账单](deployment.zh-CN.md#operator-bill)、余额及冻结额，无需发起付费推理。
- 全部验收通过后再恢复流量和回调，按原凭证核对积压事件。

### 升级后的行为

- **诊断仍需单独授权。** 在 **团队与组织**（内部场景为 **部门与团队**）打开 **内置团队 → 诊断模型权限**。即使是[首次短对话](deployment.zh-CN.md#quick-upstream)，也须先上架调用名、单独授权诊断团队并满足发布受众限制。向全部客户团队开放不会授予诊断权限。短对话由站点承担采购成本，完整体检和自由试调沿用诊断团队原结算方式。V2 不预置诊断价格。只有具备 `catalog` 权限的管理员能发起诊断。
- **新默认值只影响新增配置。** 新建普通团队和新签发的普通 Key 默认允许协议转换。发布、团队和 Key 都允许时才能转换。新建接入模型默认在文件 Batch 超时转待核时释放并发，供应商任务仍可能继续运行。
- **商业团队普通对话**在完整计费 `full`、逐笔预扣 `strict` 下每次准入都核对资金，已获准的请求沿用原决定。启用 `leased` 时，已签发的预付块在有效期内仍可按额度使用。
- **导航**保留原有场景。旧站可继续使用 **个人自用**，切换到其他场景后不能再选回。

## 5. 安全回退

若已启用 Azure 线路，回退前请先停用相关线路，排空请求并移除 Azure 绑定。再次摘流、停写、排空并按第 3 步停止应用。恢复前另存当前数据库、日志、队列状态和配置，保留现场。

| 当前状态 | 回退办法 |
| --- | --- |
| 尚未尝试迁移，且确认 V1 未变 | 恢复原配置和锁定的 v0.0.2 镜像，连接原 V1 库启动。 |
| 已尝试迁移，没有新增业务活动 | 将验证过的升级前备份恢复到**独立空库**，用原密钥及配套日志卷让 v0.0.2 连接恢复后的 V1 库。保留出错的数据库供排查。 |
| 备份后出现新交易、上游任务或回调 | 继续停写。核对备份后的支付、扣费、调整、冻结、待上报记录及供应商凭证，逐项补偿并复核后再切换。禁止用旧快照覆盖线上数据。 |

启动 v0.0.2 前核对 `"${dc[@]}" config --images` 和恢复目标库。按 Control、Protocol、Gateway 的顺序启动，单机只启动 `app`。复查 V1、就绪状态、权限和核对后的账本，再恢复流量。

[使用手册](README.zh-CN.md) · [部署与首次配置](deployment.zh-CN.md) · [环境变量参考](configuration.zh-CN.md) · [安全策略](../SECURITY.md)
