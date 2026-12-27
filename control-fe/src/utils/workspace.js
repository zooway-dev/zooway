import { computed, inject } from 'vue'
import { tr } from '../i18n/index.js'

// The original permission-filtered menu is the only source of destinations. A package controls
// discovery and form detail, never access, API payload defaults or whether a policy runs.
const members = {
  routing: ['catalog.providers', 'catalog.publications', 'catalog.endpoints', 'catalog.models', 'catalog.vendors',
    'routing', 'routing.failover', 'routing.retry', 'catalog.health', 'concurrency', 'concurrency.customer',
    'playground', 'catalog.import', 'catalog.prepaidBatch'],
  contracts: ['cost', 'billing.requests', 'billing.holds', 'billing.supplier', 'billing.nativeUsage',
    'pricing.cards', 'pricing.endpoints', 'pricing.models',
    'pricing.groups', 'pricing.teams', 'pricing.prepaidMedia', 'pricing.sync'],
  growth: ['accounts.personalModels', 'billing.rechargeChannels', 'billing.rechargeOffers', 'billing.rechargeOrders',
    'billing.referrals', 'billing.checkinPolicy',
    'growth', 'growth.changelog', 'growth.announcements', 'growth.redemptions',
    'settings.mail', 'settings.turnstile'],
  security: ['accounts.teams', 'accounts.users', 'accounts.orgImport', 'accounts.keyLookup',
    'identity.providers', 'identity.directory', 'settings.operators', 'settings.audit',
    'outbound', 'outbound.providers', 'outbound.isolation', 'outbound.export'],
  operations: ['alerts', 'alerts.rules', 'alerts.channels', 'analytics', 'observability', 'cluster',
    'billing.tasks', 'billing.batches',
    'settings.site', 'settings.gateway', 'settings.baseUrl', 'settings.prefixes',
    'storage', 'storage.financial', 'storage.repack'],
}
export const packageIds = Object.keys(members)
const membership = new Map(packageIds.flatMap(key => members[key].map(id => [id, key])))

export function packageOptions() {
  return [
    { id: 'routing', group: 'model_governance', label: tr('多上游主备与路由治理'), note: tr('备用线路、协议覆盖、并发与渠道健康') },
    { id: 'contracts', group: 'customers', label: tr('B2B 大客户与合同定价'), note: tr('合同条款、客户组、采购定价与对账') },
    { id: 'growth', group: 'growth_ops', label: tr('增长与营销'), note: tr('注册与充值、邀请返佣、赠金与通知') },
    { id: 'security', group: 'identity_security', label: tr('企业目录与安全合规'), note: tr('统一登录、组织同步、访问审计与出站策略') },
    { id: 'operations', group: 'system_settings', label: tr('集群与底层运维'), note: tr('链路诊断、节点监控、存储与网关参数') },
  ]
}

export function enabledPackages(preset, defaults, personal) {
  return Object.fromEntries(packageIds.map(id => [
    id, personal?.packages?.[id] ?? defaults?.packages?.[id] ?? (!preset || preset === 'full'),
  ]))
}

export const workspaceKey = Symbol('workspace')
export function useWorkspace() {
  return inject(workspaceKey, computed(() => enabledPackages('full')))
}

// All core items for a focused preset appear directly under their left-sidebar categories
// so operators never face a second in-page menu after choosing from the sidebar.
const connection = ['catalog.providers', 'catalog.endpoints', 'catalog.models', 'catalog.publications']
const users = ['accounts.teams', 'accounts.users']
const costs = ['cost', 'billing.requests']
const rates = ['pricing.endpoints', 'pricing.cards', 'pricing.models']
const orders = ['billing.rechargeChannels', 'billing.rechargeOffers', 'billing.rechargeOrders']
const focus = {
  internal: [connection, users, costs, ['alerts']],
  b2c: [connection, rates, ['accounts.personalModels', 'accounts.users'], orders,
    ['billing.requests', 'settings.mail', 'identity.providers']],
  b2b: [connection, users, rates, ['pricing.groups', 'pricing.teams'], costs, ['alerts']],
  // Existing personal installations keep their original menu until an operator chooses a new preset.
  solo: [connection, ['alerts', 'alerts.rules', 'analytics'], costs,
    ['billing.holds', 'billing.supplier', 'pricing.endpoints', 'alerts.channels']],
}

export function focusedPreset(preset) {
  return Object.hasOwn(focus, preset)
}

export function workspaceLayout(groups, preset, enabled, hidden = []) {
  const excluded = new Set(hidden)
  const available = groups.flatMap(group => group.items).filter(item => !excluded.has(item.id))
  const byId = new Map(available.map(item => [item.id, item]))
  if (!focusedPreset(preset)) {
    return groups.map(group => ({ ...group, items: group.items.filter(item =>
      byId.has(item.id) && enabled[membership.get(item.id)] !== false) })).filter(group => group.items.length)
  }
  const primary = []
  function take(ids) {
    const items = ids.map(id => byId.get(id)).filter(Boolean)
    for (const item of items) byId.delete(item.id)
    if (items.length) primary.push(...items)
  }
  take(['dashboard'])
  for (const ids of focus[preset]) take(ids)
  take(['settings.navigation'])
  const result = [{ id: 'home', title: '', items: primary }]
  for (const option of packageOptions()) {
    if (!enabled[option.id]) continue
    const items = members[option.id].map(id => byId.get(id)).filter(Boolean)
    if (items.length) result.push({ id: option.group, title: option.label, items })
  }
  return result
}
