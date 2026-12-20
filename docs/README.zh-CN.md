# Zooway 使用手册

[English](README.md) · 简体中文 · [GitHub 仓库](../README.zh-CN.md)

高性能、可逐笔核账的开源 AI 网关。统一接入多模型与多协议，独立追踪每次上游尝试的采购成本，同一请求只向客户计费一次。

## 站长与运维

从一台 2C4G 主机一键拉起，到生产白标配置、无损升级与集群调优。

| 场景 | 指南 |
| --- | --- |
| 首次部署与初始化 | [部署与首次配置](deployment.zh-CN.md) — 一键安装、初始化管理员、配置上游加密密钥并给团队授权。 |
| 升级现有站点 | [升级与回退](upgrade.zh-CN.md) — 锁定版本、备份数据库与凭据，升级后逐笔核对原 Key 与账单。 |
| 调整生产配置 | [环境变量参考](configuration.zh-CN.md) — 按场景速查全部已核验环境变量与 `.env` 模板。 |
| 核对租户账单 | [站长查账指南](deployment.zh-CN.md#operator-bill) — 对比单笔对客费用与各次上游成本，定位失败阶段。 |

## 开发者与租户

拿到站长提供的网关地址与团队账号后，5 分钟内跑通接口并核对首笔费用。

| 场景 | 指南 |
| --- | --- |
| 接入模型并调用 | [首次调用与对账](quickstart-api.zh-CN.md) — 免费校验 Key 权限，使用 SDK 或 `curl` 调用多协议模型。 |
| 核对第一笔扣款 | [核对首笔账单](quickstart-api.zh-CN.md#first-bill) — 按 `X-Request-Id` 核对用量、实扣与预付冻结释放。 |
| 提交故障排查信息 | [脱敏报障模板](quickstart-api.zh-CN.md#support) — 整理不含密钥和对话正文的排障信息发给站长。 |

## 性能、规划与社区支持

| 主题 | 文档 |
| --- | --- |
| 并发容量与压测 | [容量实测报告](benchmarks.zh-CN.md) — 纯转发与实时扣款边界、JFR 内存对照及完整复跑命令。 |
| 版本演进计划 | [产品路线图](roadmap.zh-CN.md) — 查看 v0.0.2 交付内容及 ARM64、Nacos 等后续规划。 |
| 问题反馈与讨论 | [GitHub Issues](https://github.com/zooway-dev/zooway/issues) — 报告缺陷、提交需求建议，或前往社区讨论区交流架构方案。 |
| 定制与部署咨询 | [联系维护者](mailto:roamingchou@gmail.com) — 私有化部署协助、上游渠道定制与性能优化咨询（`roamingchou@gmail.com`）。 |
| 报告安全漏洞 | [安全策略](../SECURITY.md) — 通过私密渠道提交安全问题，勿在公开 Issue 中披露。 |

> [!NOTE]
> **发送敏感业务数据前请先确认正文留存策略**：默认部署会将请求与拼合回答保留 30 天。如需关闭新增正文与媒体留存，见[站点白标与正文留存](deployment.zh-CN.md#branding-and-config)。
