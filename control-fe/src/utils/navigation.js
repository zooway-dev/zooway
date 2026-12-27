import { tr } from '../i18n/index.js'
import { packageIds } from './workspace.js'

export function internalPresetNote() {
  return tr('新建内部部门只统计用量和采购成本，既有团队结算方式不变。')
}

export function sitePresets() {
  return [
    { id: 'internal', label: tr('企业内部自建'), note: internalPresetNote() },
    { id: 'b2b', label: tr('企业供货（B2B）'), note: tr('按客户核对合同价、授信和交付成本。') },
    { id: 'b2c', label: tr('个人零售（B2C）'), note: tr('从个人注册和充值走到首笔扣款。') },
    { id: 'full', label: tr('完整模式'), note: tr('保留全部已授权页面的默认分组。') },
  ]
}

export function sitePresetLabel(value) {
  if (value === 'solo') return tr('个人自用')
  return sitePresets().find(item => item.id === value)?.label || tr('未设置')
}

export function sitePresetChange(current, next) {
  const change = tr('全站经营场景将从「{0}」改为「{1}」。默认菜单和首页将同步调整，个人偏好与现有授权、计费规则不变。',
    sitePresetLabel(current), sitePresetLabel(next))
  return current === 'solo' ? change + ' ' + tr('当前沿用个人自用场景，选择并应用其他场景后将无法切回。') : change
}

export function normalizePreset(value) {
  return ['internal', 'b2b', 'b2c', 'solo', 'full'].includes(value) ? value : ''
}

export function operatorGuide(language, topic) {
  let anchor = 'operator-guide'
  if (['internal', 'b2b', 'b2c'].includes(topic)) anchor = 'operator-' + topic
  else if (topic === 'quick-upstream' || topic === 'publish-and-deliver') anchor = topic
  return 'https://github.com/zooway-dev/zooway/blob/main/docs/deployment' + (language === 'en' ? '' : '.zh-CN') + '.md#' + anchor
}

// A preset only orders already permitted destinations. New pages stay accessible in their original group.
export function orderNavigation(allowed, preset) {
  if (!preset || preset === 'full') return allowed
  const remaining = new Map(allowed.flatMap(group => group.items.map(item => [item.id, item])))
  const groups = []
  function materialize(item) {
    if (preset === 'internal' && item.internalLabel) {
      return { ...item, label: item.internalLabel }
    }
    if (preset === 'solo' && item.soloLabel) {
      return { ...item, label: item.soloLabel }
    }
    return item
  }
  function take(id, title, ids, folded = false) {
    const items = ids.map(itemId => remaining.get(itemId)).filter(Boolean).map(materialize)
    for (const item of items) remaining.delete(item.id)
    if (items.length) groups.push({ id, title, items, folded })
  }
  take('home', '', ['dashboard'])
  if (preset === 'internal') {
    take('monitor', tr('监控中心'), [
      'analytics', 'observability', 'cluster', 'alerts', 'alerts.rules',
    ])
    take('cost_center', tr('成本中心'), [
      'cost', 'billing.requests', 'billing.holds',
      'billing.supplier', 'billing.nativeUsage', 'billing.tasks', 'billing.batches',
    ])
    take('model_access', tr('模型接入管理'), [
      'catalog.publications', 'catalog.endpoints', 'catalog.models', 'catalog.providers', 'catalog.vendors',
    ])
    take('model_governance', tr('模型治理'), [
      'routing', 'routing.failover', 'routing.retry', 'catalog.health',
      'concurrency', 'concurrency.customer',
      'outbound', 'outbound.providers', 'outbound.isolation', 'outbound.export',
      'playground', 'catalog.import',
    ])
    take('procurement_pricing', tr('采购定价'), [
      'pricing.cards', 'pricing.endpoints', 'pricing.sync',
    ])
    take('accounts', tr('组织与账号'), [
      'accounts.teams', 'accounts.users', 'accounts.orgImport', 'accounts.keyLookup',
    ])
    take('identity_security', tr('身份与安全'), [
      'identity.providers', 'identity.directory', 'settings.operators', 'settings.audit',
    ])
    take('system_settings', tr('系统设置'), [
      'settings.site', 'settings.navigation', 'alerts.channels',
      'settings.mail', 'settings.gateway', 'settings.baseUrl', 'settings.prefixes',
      'storage', 'storage.financial', 'storage.repack',
    ])
    take('commercial_extra', tr('商业化与零售扩展'), [
      'billing.rechargeChannels', 'billing.rechargeOffers', 'billing.rechargeOrders',
      'billing.referrals', 'billing.checkinPolicy',
      'growth', 'growth.changelog', 'growth.announcements', 'growth.redemptions',
      'settings.turnstile',
      'pricing.models', 'pricing.groups', 'pricing.teams', 'pricing.prepaidMedia',
      'accounts.personalModels', 'catalog.prepaidBatch',
    ], true)
  } else if (preset === 'b2b') {
    take('monitor', tr('监控中心'), [
      'analytics', 'observability', 'cluster', 'alerts', 'alerts.rules',
    ])
    take('cost_center', tr('成本中心'), [
      'cost', 'billing.requests', 'billing.holds',
      'billing.supplier', 'billing.nativeUsage', 'billing.tasks', 'billing.batches',
    ])
    take('customers', tr('客户与定价'), [
      'accounts.teams', 'accounts.users', 'accounts.orgImport', 'accounts.keyLookup',
      'pricing.cards', 'pricing.endpoints', 'pricing.models', 'pricing.groups',
      'pricing.teams', 'pricing.prepaidMedia', 'pricing.sync',
    ])
    take('model_access', tr('模型接入管理'), [
      'catalog.publications', 'catalog.endpoints', 'catalog.models', 'catalog.providers', 'catalog.vendors',
    ])
    take('model_governance', tr('模型治理'), [
      'routing', 'routing.failover', 'routing.retry', 'catalog.health',
      'concurrency', 'concurrency.customer',
      'outbound', 'outbound.providers', 'outbound.isolation', 'outbound.export',
      'playground', 'catalog.import', 'catalog.prepaidBatch',
    ])
  } else if (preset === 'b2c') {
    take('monitor', tr('监控中心'), [
      'analytics', 'observability', 'cluster', 'alerts', 'alerts.rules',
    ])
    take('billing_commerce', tr('收款与充值'), [
      'billing.rechargeOrders', 'billing.rechargeOffers', 'billing.rechargeChannels',
    ])
    take('cost_center', tr('成本中心'), [
      'cost', 'billing.requests', 'billing.holds',
      'billing.supplier', 'billing.nativeUsage', 'billing.tasks', 'billing.batches',
    ])
    take('retail', tr('用户与增长'), [
      'accounts.users', 'accounts.personalModels', 'accounts.teams', 'accounts.keyLookup',
      'billing.referrals', 'billing.checkinPolicy',
      'growth', 'growth.changelog', 'growth.announcements', 'growth.redemptions',
    ])
    take('model_access', tr('模型接入管理'), [
      'catalog.publications', 'catalog.endpoints', 'catalog.models', 'catalog.providers', 'catalog.vendors',
    ])
    take('products', tr('商品定价与账单'), [
      'pricing.cards', 'pricing.endpoints', 'pricing.models', 'pricing.groups',
      'pricing.teams', 'pricing.prepaidMedia', 'pricing.sync',
    ])
  }
  for (const group of allowed) take(group.id, group.title, group.items.map(item => item.id), true)
  return groups
}

export const NON_HIDEABLE_NAV_ITEMS = new Set(['dashboard', 'settings.site', 'settings.navigation'])

export function navigationKey(location, session) {
  if (!session.signedIn || !session.userId) return ''
  // Keep legacy shared service tokens out of personal storage, including the storage key itself.
  return 'zooway.control.navigation.' + JSON.stringify([location.origin, location.pathname, session.mode, session.userId])
}

export function siteNavigationKey(location, session) {
  if (!session.signedIn) return ''
  return 'zooway.control.siteNavigation.' + JSON.stringify([location.origin, location.pathname, session.mode])
}

export function defaultLayout() {
  return { pins: [], hidden: [], folds: {}, collapsed: false, customPins: false, customHidden: false }
}

export function defaultSiteNavigation() {
  return { pins: [], hidden: [], folds: {} }
}

// A missing or malformed wire value must never turn into an editable empty default.
export function navigationSnapshot(data, scope) {
  if (typeof data?.revision !== 'string' || !data.revision.trim()) return null
  const result = { revision: data.revision }
  for (const key of ['pins', 'hidden']) {
    if (scope === 'personal' && !Object.hasOwn(data, key)) continue
    if (!Array.isArray(data[key]) || data[key].some(id => typeof id !== 'string' || !id)) return null
    result[key] = key === 'hidden' ? cleanHidden(data[key]) : cleanIds(data[key])
  }
  if (scope === 'site' || Object.hasOwn(data, 'folds')) {
    const folds = data.folds
    if (!folds || typeof folds !== 'object' || Array.isArray(folds) || Object.values(folds).some(v => typeof v !== 'boolean')) return null
    result.folds = cleanFolds(folds)
  }
  if (Object.hasOwn(data, 'packages')) {
    const overrides = data.packages
    if (!overrides || typeof overrides !== 'object' || Array.isArray(overrides) ||
        Object.entries(overrides).some(([id, value]) => !packageIds.includes(id) || typeof value !== 'boolean')) return null
    result.packages = { ...overrides }
  }
  return result
}

function cleanIds(list) {
  return Array.isArray(list) ? [...new Set(list.filter(id => typeof id === 'string'))] : []
}

function cleanHidden(list) {
  return cleanIds(list).filter(id => !NON_HIDEABLE_NAV_ITEMS.has(id))
}

function cleanFolds(raw) {
  return Object.fromEntries(Object.entries(raw || {}).filter(([, value]) => typeof value === 'boolean'))
}

export function readNavigation(key) {
  let saved
  try { if (key) saved = JSON.parse(localStorage.getItem(key)) } catch { /* Private browsing or obsolete data. */ }
  const pins = cleanIds(saved?.pins)
  const hidden = cleanHidden(saved?.hidden)
  return {
    collapsed: saved?.collapsed === true,
    pins,
    hidden,
    folds: cleanFolds(saved?.folds),
    ...(saved?.packages ? { packages: cleanFolds(saved.packages) } : {}),
    customPins: saved?.customPins === true || pins.length > 0,
    customHidden: saved?.customHidden === true || hidden.length > 0,
    later: saved?.later === true,
    paused: saved?.paused === true,
    seen: Array.isArray(saved?.seen) ? saved.seen.filter(id => typeof id === 'string') : [],
  }
}

export function readSiteNavigation(key) {
  let saved
  try { if (key) saved = JSON.parse(localStorage.getItem(key)) } catch { /* Private browsing or obsolete data. */ }
  return {
    pins: cleanIds(saved?.pins),
    hidden: cleanHidden(saved?.hidden),
    folds: cleanFolds(saved?.folds),
    ...(saved?.packages ? { packages: cleanFolds(saved.packages) } : {}),
  }
}

export function effectiveNavigation(personal, siteDefaults = defaultSiteNavigation()) {
  const base = siteDefaults || defaultSiteNavigation()
  const usePersonalPins = Boolean(personal?.customPins || personal?.pins?.length)
  const usePersonalHidden = Boolean(personal?.customHidden || personal?.hidden?.length)
  const hidden = cleanHidden(usePersonalHidden ? personal.hidden : base.hidden)
  const hiddenSet = new Set(hidden)
  const pins = cleanIds(usePersonalPins ? personal.pins : base.pins).filter(id => id !== 'dashboard' && !hiddenSet.has(id))
  const folds = { ...(base.folds || {}), ...(personal?.folds || {}) }
  return { pins, hidden, folds }
}

export function pinnedItems(allowed, pins, hidden = []) {
  const hiddenSet = new Set(cleanHidden(hidden))
  const byId = new Map(allowed.flatMap(group => group.items.map(item => [item.id, item])))
  return (pins || []).filter(id => id !== 'dashboard' && !hiddenSet.has(id) && byId.has(id)).map(id => byId.get(id))
}
