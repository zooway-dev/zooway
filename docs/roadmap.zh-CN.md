# 产品路线图

[English](roadmap.md) · 简体中文 · [使用手册](README.zh-CN.md)

Zooway 面向企业内部自建和对外收费 API 两类场景。可用镜像与各版本说明见[发布页](https://github.com/zooway-dev/zooway/releases)。

## v0.0.4 · 上游适配与运营核账

**从 v0.0.3 升级沿用 V2，无需数据库迁移。** 从 v0.0.2 升级仍需执行 V2。所有实例升级且目录同步完成后再启用对话改写。回到 v0.0.3 时，请[先清除新规则再回退](upgrade.zh-CN.md)。

### 声明式改写对话参数、请求头与响应头

在[出站策略](configuration.zh-CN.md#outbound-policy)中设置供应商默认规则，接入模型可按组继承、替换或关闭。请求体按实际出站协议选择规则。Anthropic Messages 转为 OpenAI Chat 时使用 Chat 组，OpenAI Responses 和 Google Gemini 也各有一组。

- 可移除不支持的字段、补齐缺失值、覆盖已有值或收紧输出上限。协议与计费关键字段受保护。启用厂商扩展前请确认是否产生额外费用。
- 可按完整头名或受控前缀透传。例如向上游传递 `x-stainless-*` 请求头，向客户端返回 `x-ratelimit-*` 响应头。前缀规则保留原名，鉴权和内部标识仍受保护。
- 内置生成器与模板可提供时间、UUID 和请求号。换站时从原始请求按新线路重新应用规则，重新生成本次尝试的动态值。客户端只收到成功线路选定的响应头，网关请求号保持不变。

### 核对配置变动与资金往来

| 操作 | 可核对的结果 |
| --- | --- |
| [报价试算](deployment.zh-CN.md#publish-and-deliver) | 按模型和主备线路列出缺少采购单价的费项。明确设置的零价有效，采购成本不完整时不计算预计毛利。 |
| [调整后付授信](deployment.zh-CN.md#operator-b2b) | 核对调整前后的额度。清空输入不会取消上限，取消须另行确认。客户交付单只列当前额度。 |
| [入账超时后查账](deployment.zh-CN.md#operator-b2b) | 对公充值或后付回款按原凭证号查询，必要时核对归档。同一笔重试沿用原号。 |
| [同步企业目录](deployment.zh-CN.md#operator-internal) | 手动执行前预览部门、人员、管理员和授权来源的变动，区分退出团队与停用整个账号。目录或授权变化后须重新预览。 |
| [核验支付渠道](deployment.zh-CN.md#operator-b2c) | 分别查看「已保存」「能下单」「已验证到账」。从经营首页查看未到账订单、充值后失败的请求或亏损线路的账单，保留日期与筛选条件。 |

门户与后台统一使用 Zooway 雾海蓝，弹窗和多列编辑表单的标签置于控件上方。管理员可在右侧抽屉调整路由池候选顺序和动态权重。

[请求与日志实测](benchmarks.zh-CN.md#allocations)显示每次操作分配的字节数减少。独立的 [Messages → Chat 延迟对照](benchmarks.zh-CN.md#messages-chat)使用同一 Chat 上游，分开测量 JSON 完整响应、SSE 首段文本和完整响应。历史预付租约容量另列。

## v0.0.3 · 首次接入与模型授权

[初始化引导](deployment.zh-CN.md#quick-upstream)把获取模型清单和发送站点承担采购费用的测试消息分成两步。[发布模型和开通访问](deployment.zh-CN.md#publish-and-deliver)分别确认。新站可在发布前试用，从 v0.0.2 升级的站点保留原有受众限制和诊断团队显式授权要求。

工作台按经营场景引导站长核对部门用量、个人用户首笔实扣或签约客户交付。成员可[在线体验或接入软件](quickstart-api.zh-CN.md#first-request)，再[核对本次请求](quickstart-api.zh-CN.md#first-bill)。这一版还支持 Azure OpenAI、Microsoft Foundry，以及明确批准后为符合条件的无状态原生文本调用配置[跨型号故障切换](quickstart-api.zh-CN.md#routing)。

## v0.0.2 · 双语界面

[v0.0.2](https://github.com/zooway-dev/zooway/releases/tag/v0.0.2) 提供中英文门户与后台、内置目录翻译、工作台场景预设、可搜索的选择器和按请求号排障。

## v0.0.5 候选方向

以下提议尚未确定交付版本和日期。如需新增数据库迁移，将从 V3 开始，已冻结的 V1 和 V2 保持不变。

- **按账期核销后付回款。** 记录每笔回款分配到各账期的金额，显示剩余欠款，未分配回款单独列出。
- **月结单关联核销记录。** 供需双方可按相同账期、时区和币种核对，客户版隐藏采购底价。
- **在历史导出中附带可选的 API Key 备注。** 历史费用仍归属原团队与 Key。

月结单和 Key 备注两项，只有需要在数据库中新增关联或保存快照时才需迁移。

## 其他后续候选

- **企业内部平台**考虑在请求外发前按自定义规则检查提示词与敏感数据，分别设置审计或拦截策略。
- **站点运营**考虑按客户核对毛利与服务质量，支持调整导航顺序并添加常用页面的快捷入口。
- **基础设施**候选项包括原生 ARM64 镜像、使用 Nacos 集中分发启动配置、减少账务重复读取和 PostgreSQL 容量规划。当前官方镜像仅提供 `linux/amd64`。

欢迎在 [GitHub Issues](https://github.com/zooway-dev/zooway/issues) 中描述需求，安全问题请[私密上报](../SECURITY.md)。

[使用手册](README.zh-CN.md) · [部署与首次配置](deployment.zh-CN.md) · [首次调用与对账](quickstart-api.zh-CN.md) · [升级与回退](upgrade.zh-CN.md) · [安全策略](../SECURITY.md)
