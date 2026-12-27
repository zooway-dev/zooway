# Zooway 使用手册

[English](README.md) · 简体中文 · [GitHub 仓库](../README.zh-CN.md)

你可以用 Zooway 给内部部门共享模型，也可以对外提供收费 API。按下面的任务选择入口。本手册对应 v0.0.3。使用其他版本时，请查看[对应版本标签](https://github.com/zooway-dev/zooway/releases)下的手册。

## 部署或升级站点

| 目标 | 指南 |
| --- | --- |
| 启动新站 | [部署与首次配置](deployment.zh-CN.md) — 用 Docker 安装，创建首位管理员，妥善保管引导令牌。 |
| 收到上游的第一条回复 | [初始化引导](deployment.zh-CN.md#quick-upstream) — 先获取模型清单，再选择是否发送一条由站点承担采购成本的测试消息。 |
| 开通模型访问 | [发布与交付](deployment.zh-CN.md#publish-and-deliver) — 确认调用名、协议和授权范围，再让成员实际调用。 |
| 升级已有站点 | [升级与回退](upgrade.zh-CN.md) — 摘流排空，备份数据库和凭据，核对原有 Key 和账单后再恢复流量。 |
| 调整生产配置 | [环境变量参考](configuration.zh-CN.md) — 按部署方式查找凭据、日志和存储等配置。 |
| 排查账单 | [核对一笔租户请求](deployment.zh-CN.md#operator-bill) — 对照一笔客户费用和每次上游尝试的采购成本，包括换站前的尝试。 |

## 选择使用方

| 使用方 | 要核对的结果 |
| --- | --- |
| 公司内部员工 | [部门用量](deployment.zh-CN.md#operator-internal) — 添加员工、授权部门，核对该员工的用量，不向员工收费。 |
| 个人付费用户 | [自助注册与充值](deployment.zh-CN.md#operator-b2c) — 检查新用户的价格与授权，确认实付订单已入钱包，再核对首笔扣款。 |
| 签约客户 | [客户交付](deployment.zh-CN.md#operator-b2b) — 检查客户实际适用价、预付余额或授信额度，再核对客户成员的请求。 |

## 使用模型

| 目标 | 指南 |
| --- | --- |
| 在门户体验模型 | [首次调用](quickstart-api.zh-CN.md#first-request) — 选择团队和原生协议，在线体验无需个人 Key。 |
| 接入软件或 SDK | [签发个人 Key](quickstart-api.zh-CN.md#personal-key) — 限制模型范围和有效期，免费检查授权，再选择客户端示例。 |
| 核对用量或费用 | [按请求号查询](quickstart-api.zh-CN.md#first-bill) — 核对部门用量、钱包实扣或后付应收。 |
| 联系站点管理员 | [脱敏报障模板](quickstart-api.zh-CN.md#support) — 私下提供请求号和故障现象，去掉密钥、提示词和回答。 |

> [!NOTE]
> 发送敏感数据前，请先确认站点的[正文留存策略](deployment.zh-CN.md#branding-and-config)。请求正文和拼合回答的默认保留期为 30 天。

## 性能、规划与支持

| 主题 | 指南 |
| --- | --- |
| 并发容量与延迟 | [容量实测报告](benchmarks.zh-CN.md) — 对照模拟上游下的纯转发与实时扣款数据，按原条件复跑。 |
| 开发进度 | [产品路线图](roadmap.zh-CN.md) — 查看 v0.0.3 的功能与后续候选方向。 |
| 公开反馈 | [GitHub Issues](https://github.com/zooway-dev/zooway/issues) — 报告缺陷或描述你需要的功能。 |
| 部署支持 | [联系维护者](mailto:roamingchou@gmail.com) — 咨询私有部署、上游渠道定制与性能优化。 |
| 安全漏洞 | [安全策略](../SECURITY.md) — 通过私密渠道上报。 |
