import { tr } from './index.js'

// Keep sample-only copy outside Vue render functions so the live build can discard it.
export const demoHints = typeof __DEMO_BUILD__ === 'undefined' || __DEMO_BUILD__ ? {
  get probeBadge() { return tr('仅演示') },
  get probeReceipt() { return tr('演示使用模拟回执。') },
  get probeConfirm() { return tr('确认发起模拟检测') },
  get probeWarning() { return tr('仅模拟调用，不会产生费用。') },
  get mail() { return tr('演示模式仅模拟发送。') },
  get mailSent() { return tr('已模拟试发，未发送真实邮件。') },
  get probes() { return tr('演示模式使用模拟结果，不会调用上游。') },
  get topology() { return tr('演示不同部署拓扑下的自适应交互') },
  get cluster() { return tr('；可切至「演示模式」预览多 Pod、混合嵌入与单进程监控界面') },
  get analytics() { return tr('；可切至左下角「演示模式」预览完整分析面板') },
  get cost() { return tr('；可切至「演示模式」预览大客户、毛利倒挂与内部成员分摊视图') },
  get routing() { return tr('演示样例') },
  get playgroundNoCharge() { return tr('计入管理员诊断，演示环境不扣费') },
} : {}
