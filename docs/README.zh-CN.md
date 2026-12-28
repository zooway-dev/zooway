# Zooway 使用手册

[English](README.md) · 简体中文 · [GitHub 仓库](../README.zh-CN.md)

你可以用 Zooway 给内部部门共享模型，也可以对外提供收费 API。本手册对应 **v0.0.4**。使用其他版本时，请查看[对应版本标签](https://github.com/zooway-dev/zooway/releases)下的手册。

## 部署或升级站点

| 目标 | 指南 |
| --- | --- |
| 启动新站 | [部署与首次配置](deployment.zh-CN.md) — 用 Docker 安装，创建首位管理员，妥善保管引导令牌。 |
| 收到上游的第一条回复 | [初始化引导](deployment.zh-CN.md#quick-upstream) — 先获取模型清单，再选择是否发送一条由站点承担采购成本的测试消息。 |
| 适配供应商要求 | [出站策略](configuration.zh-CN.md#outbound-policy) — 按实际出站协议改写请求参数，生成时间和标识，分别选择要透传的请求头与响应头。 |
| 开通模型访问 | [发布与交付](deployment.zh-CN.md#publish-and-deliver) — 确认调用名与协议，逐项检查采购缺价，授权后让成员实际调用。 |
| 升级已有站点 | [升级与回退](upgrade.zh-CN.md) — 从 v0.0.3 升级沿用 V2，无需数据库迁移。从 v0.0.2 升级仍需执行 V2。两种情况都要先摘流排空并备份。 |
| 调整生产配置 | [环境变量参考](configuration.zh-CN.md) — 按部署方式查找凭据、日志和存储等配置。 |
| 排查账单 | [核对一笔租户请求](deployment.zh-CN.md#operator-bill) — 对照一笔客户费用和每次上游尝试的采购成本，包括换站前的尝试。 |

## 选择使用方

| 使用方 | 要核对的结果 |
| --- | --- |
| 公司内部员工 | [部门用量](deployment.zh-CN.md#operator-internal) — 手动同步目录前预览变动，给部门授权后核对员工用量，不向员工收费。 |
| 个人付费用户 | [自助注册与充值](deployment.zh-CN.md#operator-b2c) — 分别核对「已保存」「能下单」「已验证到账」，从经营首页查看异常订单或失败请求。 |
| 签约客户 | [客户交付](deployment.zh-CN.md#operator-b2b) — 复核客户实际适用价、授信调整前后的额度，按原凭证号查充值或回款。 |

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
| 容量与延迟 | [容量实测报告](benchmarks.zh-CN.md) — 查看历史预付租约容量、内存分配实测，以及原生 Chat 与 Messages → Chat 的延迟对照。 |
| 开发进度 | [产品路线图](roadmap.zh-CN.md) — 查看 v0.0.4 的功能和 v0.0.5 及以后版本的候选方向。 |
| 公开反馈 | [GitHub Issues](https://github.com/zooway-dev/zooway/issues) — 报告缺陷或描述你需要的功能。 |
| 部署支持 | [联系维护者](mailto:roamingchou@gmail.com) — 咨询私有部署、上游渠道定制与性能优化。 |
| 安全漏洞 | [安全策略](../SECURITY.md) — 通过私密渠道上报。 |
