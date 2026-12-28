# 升级到 v0.0.4 与回退

[English](upgrade.md) · 简体中文 · [部署指南](deployment.zh-CN.md) · [使用手册](README.zh-CN.md)

**从 v0.0.3 升级到 v0.0.4，直接更换应用镜像即可平滑升级。** 数据库保持 V2，无新增迁移。请逐一核对镜像与[发布标签](https://github.com/zooway-dev/zooway/releases)是否一致。下文适用于三种 Docker Compose 预构建部署。其余副本能承担流量时可逐台滚动替换，单副本替换时会短暂不可用。

| 起点 | Control 启动时的行为 |
| --- | --- |
| v0.0.3 且 V1、V2 校验通过 | 只校验迁移历史，沿用原库、目录、授权和结算方式。按第 1、2 步预拉镜像，完成第 3 步排空后[直接换镜像](#replace-images)。 |
| [空库新装](deployment.zh-CN.md#quick-install) | 依次执行 V1、V2，再初始化出厂目录和诊断团队，三者在同一事务中完成。 |
| v0.0.2 且 V1 校验通过 | 可直接升到 v0.0.4，只追加 V2，保留旧站配置。须预留维护窗口，按第 3 步[验证全库备份](#v1-backup)后再启动单实例迁移。 |

**使用脚本管理出站策略的站点**，升级前请检查 `PUT /admin/v1/api/outbound/*` 的请求体。v0.0.4 会保留未传入的顶层分组。若原脚本用 `{}` 清空固定出站头，升级后这些头仍会发往上游。请改传 `{"upstreamHeaders":{}}`，只清空该供应商或接入点的固定出站头，保留其他分组。详见[出站策略配置](configuration.zh-CN.md#outbound-policy)。

> [!CAUTION]
> 保留原 `.env`、`ZOOWAY_CREDENTIAL_KEY` 的所有版本与顺序、数据库及日志卷。先在隔离环境演练恢复。**从 v0.0.2 迁移时**，须摘流并排空所有旧 Gateway，避免沿用免预扣资格。迁移期间禁止两版 Control 同连一个可写库，禁止 v0.0.2 连接 V2 库。切勿重新初始化或执行 `docker compose down -v`。

## 1. 定位原部署并核对迁移历史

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

v0.0.3 应有以下两条成功记录，v0.0.2 应只有第一条。

| version | script | checksum | success |
| --- | --- | --- | --- |
| 1 | `V1__init.sql` | `-177378753` | `true` |
| 2 | `V2__site_and_catalog.sql` | `-1184681374` | `true` |

若与原版本不符，**立即停止**，核对库名、模式和原版文件。禁止执行 `repair`、修改历史或手工执行迁移 SQL。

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

沿用原编排文件。在 `.env` 中只保留一条 `ZOOWAY_IMAGE_TAG=v0.0.4`。若设置过完整镜像名 `ZOOWAY_IMAGE` 或分服务的 `ZOOWAY_*_IMAGE`，它们优先于统一标签，须同步更新。`ZOOWAY_REF` 只选择安装器下载的文件。拉取前先核对解析出的镜像。

```bash
"${dc[@]}" config --images
"${dc[@]}" pull "${apps[@]}"
```

若拉取失败，恢复原镜像配置，保持旧应用运行。

## 3. 摘流并排空旧实例

**v0.0.3** 可提前完成数据库备份与恢复验证，记录备份时点。选一笔历史账单并记录授权、钱包余额，便于升级后核对。若有冗余副本，且其余实例能承担流量，可按 Control → Protocol → Gateway 的顺序逐个服务替换，嵌入部署只换 `app`。每次摘下一台，等在途请求和账务上报排空，换镜像并确认就绪后再切回。暂缓改写配置和手动同步企业目录，所有实例更新后[核对结果](#verify-upgrade)。单副本按下方顺序短暂停机。

**v0.0.2** 即使有冗余也须按下方步骤停写并备份。

1. 暂停新请求和后台写入，暂存支付回调以便重放。等在途请求、长连接、作业、账务补报及消息队列排空，核对 Control 已确认账务日志。记录未结请求号、供应商任务号和回调凭证。
2. 记录站名、管理员权限、自定义模型与授权、诊断权限与结算方式、协议转换和 Batch 开关、订单与流水、分币种钱包余额与冻结额、未结请求及序列值。选一笔历史请求记录请求号、用量和完整精度金额，勿抄录凭据。
3. 只停应用，保持 PostgreSQL 运行。三服务模式下循环按 Gateway、Protocol、Control 的顺序停机。保留此时的日志卷和上报进度。

```bash
for ((i=${#apps[@]}-1; i>=0; i--)); do
  "${dc[@]}" stop "${apps[i]}"
done
```

**v0.0.3** 请确认有可恢复的备份，直接[进入第 4 步](#replace-images)。

<a id="v1-backup"></a>
### v0.0.2 全库备份与恢复验证

内置 PostgreSQL 按原账号和库名导出全库。以下示例使用默认值。

```bash
"${dc[@]}" exec -T postgres pg_dump -U zooway -d zooway -Fc > "$backup/zooway.dump"
"${dc[@]}" exec -T postgres pg_restore --list < "$backup/zooway.dump" > "$backup/contents.txt"
```

外置 PostgreSQL 请创建可恢复快照，或用匹配版本的 `pg_dump -Fc` 导出。记录备份时间和快照编号。

**启动新版前须验证恢复结果。** `pg_restore --list` 只能读取归档目录。用 `pg_restore --exit-on-error` 向独立空库试恢复，或把云快照恢复到隔离实例。逐项核对 V1 历史、授权、订单、余额、冻结、账单和序列。恢复副本须与生产队列、回调及供应商隔离。验证失败就停在这一步。

<a id="replace-images"></a>
## 4. 替换应用镜像并验收

保持摘流，确认数据库健康且旧应用全部停止。三服务只启动一个 `control`，嵌入部署只启动一个内置 Control 的 `app`。

```bash
"${dc[@]}" up -d --no-deps --wait "${apps[0]}"
"${dc[@]}" logs --tail 100 "${apps[0]}"
```

重复第 1 步的查询。两种起点最终都应只有上表中的 V1 和 V2。对照第 3 步的记录核对授权、账务和配置。

- **原为 v0.0.3**，两条记录应完全不变。跳过下方重启命令，继续启动其余服务并验收。
- **原为 v0.0.2**，V1 保持原样，只新增成功的 V2。执行下方重启命令，再次核对诊断授权与结算方式，确认没有重刷初值。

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

<a id="verify-upgrade"></a>
### 核对升级后的实例

- 确认 `/readyz` 返回 HTTP 200，迁移历史与第 1 步表格中的两条成功记录一致。用原管理员登录，核对站点、托管凭据与权限。若已有站点要求重新初始化，立即停下核查项目名、数据库与卷映射。
- 用原团队 Key [免费列出模型](quickstart-api.zh-CN.md#check-access)，核对调用名和别名。比对[历史账单](deployment.zh-CN.md#operator-bill)、余额及冻结额，无需发起付费推理。
- 确认所有实例均为 v0.0.4、目录已同步，再恢复暂停的流量和回调，按原凭证核对积压事件。此后再启用[对话改写](configuration.zh-CN.md#outbound-policy)。旧节点无法执行新规则，Gateway 和 Protocol 的改写版本不一致时，受影响的尝试可能在外发前被拒绝。

### 旧站权限与资金检查

v0.0.3 站点沿用已有的访问方式与结算设置。下方诊断单独授权的要求适用于从 v0.0.2 升级的站点。

- **v0.0.2 旧站的诊断仍需单独授权。** 在 **团队与组织**（内部场景为 **部门与团队**）打开 **内置团队 → 诊断模型权限**。即使是[首次短对话](deployment.zh-CN.md#quick-upstream)，也须先上架调用名、单独授权诊断团队并满足发布受众限制。向全部客户团队开放不会授予诊断权限。短对话由站点承担采购成本，完整体检和自由试调沿用诊断团队原结算方式。V2 不预置诊断价格。只有具备 `catalog` 权限的管理员能发起诊断。
- **新默认值只影响新增配置。** 新建普通团队和新签发的普通 Key 默认允许协议转换。发布、团队和 Key 都允许时才能转换。新建接入模型默认在文件 Batch 超时转待核时释放并发，供应商任务仍可能继续运行。
- **商业团队普通对话**在默认 `full`、`strict` 下每次准入都核对资金，已获准的请求沿用原决定。使用 [`leased`](configuration.zh-CN.md#billing-and-media) 时，已发额度在召回通知到达或租约到期前仍可能可用。即使使用 `strict`，[客户并发规则](configuration.zh-CN.md#microservices-and-routing)也按各 Gateway 的快照分别生效。
- **导航**保留原有场景。旧站可继续使用 **个人自用**，切换到其他场景后不能再选回。

## 5. 安全回退

需要回退时，先暂停新业务与回调，排空在途请求和补报。保留当前配置、数据库、日志和队列状态。在 v0.0.4 上完成兼容性检查后，再按第 3 步的顺序停应用。

- **回到 v0.0.3** 前，先停用依赖新规则的线路。打开 **出站策略 → 供应商出站默认**，移除各组全部对话改写规则并保存。再到 **接入点出站配置**，将每个覆盖或关闭的组改为 **沿用供应商** 并保存。**关闭本组** 仍会保存新配置。也可按[管理接口说明](configuration.zh-CN.md#outbound-policy)对受影响的供应商和接入点逐项提交 `{"rewrite":{}}`。重新读取，确认没有本层改写且目录已同步。无法确认时保持摘流，先在隔离副本验证。回退后重新预览待确认的目录同步。
- **回到 v0.0.2** 前，如有 Azure 线路，先停用并移除相关绑定。

| 当前状态 | 回退办法 |
| --- | --- |
| 回到 v0.0.3，已确认配置兼容、V2 历史未变 | 沿用当前 V2 库和日志卷，恢复原配置与整套 v0.0.3 镜像。核对新增交易和待确认回调。无需降库。 |
| 回到 v0.0.2，尚未尝试迁移，且确认 V1 未变 | 恢复原配置和锁定的 v0.0.2 镜像，连接原 V1 库启动。 |
| 回到 v0.0.2，已尝试迁移，没有新增业务活动 | 将验证过的升级前备份恢复到**独立空库**，用原密钥及配套日志卷让 v0.0.2 连接恢复后的 V1 库。保留出错的数据库供排查。 |
| 须恢复备份且备份后出现新交易、上游任务或回调 | 继续停写。核对备份后的支付、扣费、调整、冻结、待上报记录及供应商凭证，逐项补偿并复核后再切换。禁止用旧快照覆盖线上数据。 |

启动前核对 `"${dc[@]}" config --images` 和目标库。按 Control、Protocol、Gateway 的顺序逐个确认就绪，单机只启动 `app`。复查对应版本的迁移历史、权限和核对后的账本，再恢复流量。

[使用手册](README.zh-CN.md) · [部署与首次配置](deployment.zh-CN.md) · [环境变量参考](configuration.zh-CN.md) · [安全策略](../SECURITY.md)
