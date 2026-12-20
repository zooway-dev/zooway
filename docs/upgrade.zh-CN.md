# 升级与回退指南（v0.0.1 → v0.0.2）

[English](upgrade.md) · 简体中文 · [部署指南](deployment.zh-CN.md) · [使用手册](README.zh-CN.md)

本指南适用于使用官方预构建镜像的 Docker Compose 站点；首次全新部署请直接看[一键启动](deployment.zh-CN.md#quick-install)。

v0.0.2 沿用 v0.0.1 的三套编排文件与单一数据库结构（V1），**无需重新初始化，也无需重跑建表脚本**。升级前请先在 [GitHub Releases](https://github.com/zooway-dev/zooway/releases) 确认目标版本镜像已发布。

> [!CAUTION]
> **升级全程两条红线**：
> 1. **切勿删除或重新生成 `.env`**（否则新密码无法连接原库，新 `ZOOWAY_CREDENTIAL_KEY` 无法解密已托管的上游密钥）。
> 2. **切勿执行 `docker compose down -v`**（会清空数据库与待上报日志卷）。

## 1. 定位现有部署

打开一个独立的 Bash 终端，全程在同一会话内执行（遇到任何报错先停下核查；若重开终端，重新执行本节命令并保留第 2 节打印的 `backup` 路径）。避免在当前 Shell 里导出与 `.env` 冲突的数据库、凭据或镜像环境变量。

先将下方 `mode` 改为你的实际形态（`standalone`、`external-pg` 或 `cluster`）；如曾自定义 `ZOOWAY_DIR` 或项目名，同步改成原值：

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

确认 `ps` 列出的是你当前正在运行的容器。如果额外叠加了监控或采集器编排文件，保持原有的全部 `-f` 参数和顺序。

| `mode` 取值 | 对应形态 | 本次替换的应用 | 必须保留的数据与日志 |
| --- | --- | --- | --- |
| `standalone`（B） | 单机内置库 | `app` | `postgres`、`pg-data`（或原 `ZOOWAY_PG_DATA` 路径）与 `jsonl` 卷 |
| `external-pg`（A） | 外置 PostgreSQL / RDS | `app` | 原 JDBC 地址、库名、账号密码与 `jsonl` 卷 |
| `cluster`（C） | 三服务参考编排 | `control`、`protocol`、`gateway` | 原 PG 数据、`jsonl-protocol` 与 `jsonl-gateway` 卷（三服务须使用同一版本） |

## 2. 备份配置并预拉新镜像

切换前先记录一份核对基线：管理员登录方式、站点名、一个团队可用的模型或别名、该团队当前钱包余额与冻结额，以及一笔历史请求的 `X-Request-Id`、用量与实扣金额（不要把密钥写进工单或截图）。

备份编排与环境文件（仅属主可读）：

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

记下输出的备份路径，并妥善保存额外叠加文件、外部密钥和旧镜像摘要。随后更新目标版本标签：

- **沿用现有编排文件**：`ZOOWAY_REF` 只影响安装器下载的编排与脚本，本次直接复用现有 `compose.yaml` 即可保留本地调整。
- **锁定镜像版本**：在原 `.env` 中设置并保留唯一一条 `ZOOWAY_IMAGE_TAG=v0.0.2`（若配置过 `ZOOWAY_IMAGE` 或 `ZOOWAY_*_IMAGE` 完整镜像名，它们优先于统一标签，须同步更新；同时排查是否有 [Shell 环境变量覆盖](https://docs.docker.com/compose/how-tos/environment-variables/variable-interpolation/)）。

先在线预拉新镜像，确认旧镜像仍留在本机：

```bash
"${dc[@]}" config --images
"${dc[@]}" pull "${apps[@]}"
```

若拉取失败，直接恢复原 `.env` 版本标签即可，不影响正在运行的旧服务。以下步骤请安排在维护窗口内执行。

## 3. 停写排空并备份数据库

1. 暂停新流量、支付回调与后台写入，等待在途请求、异步作业和账务上报排空，确认冻结额与最终余额基线。
2. 停止应用容器并**保持 PostgreSQL 运行**（保留日志卷以防存在未确认的账务尾段）。默认三服务（C）中 Compose 会按 `depends_on` 逆序停止 `Gateway → Protocol → Control`；若自定义编排移除了依赖，请按此顺序逐个停止：

```bash
"${dc[@]}" stop "${apps[@]}"
```

3. 导出数据库备份：

**内置 PostgreSQL（B / C）** 使用随库提供的 [pg_dump](https://www.postgresql.org/docs/15/app-pgdump.html)（以下为默认账号库名）：

```bash
"${dc[@]}" exec -T postgres pg_dump -U zooway -d zooway -Fc > "$backup/zooway.dump"
"${dc[@]}" exec -T postgres pg_restore --list < "$backup/zooway.dump" > "$backup/contents.txt"
```

**外置 PostgreSQL / RDS（A）** 请在数据库侧创建可恢复快照，或用匹配版本的 `pg_dump -Fc` 导出并记录快照 ID、时间与连接信息。

> [!IMPORTANT]
> `pg_restore --list` 只能校验归档目录。务必在隔离空库实际试跑 [pg_restore](https://www.postgresql.org/docs/15/app-pgrestore.html)（或恢复云快照到临时实例）核对模型、钱包与历史账单。备份未验证前不要继续切换；若失败，还原镜像标签并启动旧容器即可。

## 4. 启动新版本并验收

确认数据库健康且旧应用已停止后，仅启动应用容器（三服务模式下循环按 `Control → Protocol → Gateway` 顺序逐个等待就绪；若修改过端口请替换下方地址）：

```bash
for app in "${apps[@]}"; do
  "${dc[@]}" up -d --no-deps --wait "$app"
done
"${dc[@]}" ps
"${dc[@]}" images
curl -fsS http://127.0.0.1:8080/readyz
```

重新开放流量前完成以下 3 项核对：

1. **容器与启动日志**：`/readyz` 返回 `HTTP 200`，启动日志显示 Flyway 校验通过且托管凭据正常解密。**若已有站点弹出「首次初始化」，立即停下核对项目名、数据库与卷映射。**
2. **原有 Key 免费验权**：用原团队 Key [免费列出模型](quickstart-api.zh-CN.md#first-request)，确认模型 ID、渠道别名、授权与原有模型分类保持不变。
3. **账本与站点状态**：核对站名、权限、[历史账单](deployment.zh-CN.md#operator-bill)（按原请求号比对用量、币种和完整精度金额）、钱包余额与冻结额（无需发起付费推理；三服务再核对三个镜像版本一致）。

## 5. 需要回退时

1. 再次暂停流量与写入，排空并按第 3 节停止应用；在新的备份目录中留存当前配置、日志与升级后的数据库备份。
2. 恢复原有编排文件、叠加文件与镜像设置（原使用 `latest` 时请显式锁定旧镜像摘要或 `v0.0.1`），沿用当前数据卷与解密密钥。**切勿让两版 Control 同时连接同一可写数据库。**
3. 检查 `"${dc[@]}" config --images`，按需拉取旧镜像后重复第 4 节启动并对照回退前最新账本验收（旧版界面不显示新版导航预设与支持渠道，不影响原数据）。

> [!CAUTION]
> **仅在确有数据损坏或丢失时才恢复数据库备份。** 务必先恢复到独立实例，核对备份之后发生的支付、扣款、调账与待上报记录再决定补齐方案；直接用升级前快照覆盖线上库会丢失升级后产生的新交易。

[使用手册](README.zh-CN.md) · [部署与首次配置](deployment.zh-CN.md) · [环境变量参考](configuration.zh-CN.md) · [安全策略](../SECURITY.md)
