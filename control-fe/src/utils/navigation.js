import { tr } from '../i18n/index.js'

export function sitePresets() {
  return [
    { id: 'internal', label: tr('企业内部自建'), note: tr('先授权部门，再检查用量和服务健康。') },
    { id: 'b2b', label: tr('企业供货（B2B）'), note: tr('按客户核对合同价、授信和交付成本。') },
    { id: 'b2c', label: tr('个人零售（B2C）'), note: tr('从个人注册和充值走到首笔扣款。') },
    { id: 'full', label: tr('完整模式'), note: tr('保留全部已授权页面的默认分组。') },
  ]
}

export function normalizePreset(value) {
  return ['internal', 'b2b', 'b2c', 'full'].includes(value) ? value : ''
}

export function operatorGuide(language, preset) {
  const anchor = ['internal', 'b2b', 'b2c'].includes(preset) ? 'operator-' + preset : 'operator-guide'
  return 'https://github.com/zooway-dev/zooway/blob/main/docs/deployment' + (language === 'en' ? '' : '.zh-CN') + '.md#' + anchor
}

// A preset only orders already permitted destinations. New pages stay accessible in their original group.
export function orderNavigation(allowed, preset) {
  if (!preset || preset === 'full') return allowed
  const remaining = new Map(allowed.flatMap(group => group.items.map(item => [item.id, item])))
  const groups = []
  function take(id, title, ids, folded = false) {
    const items = ids.map(route => remaining.get(route)).filter(Boolean)
    for (const item of items) remaining.delete(item.id)
    if (items.length) groups.push({ id, title, items, folded })
  }
  take('home', '', ['dashboard'])
  if (preset === 'internal') {
    take('organization', tr('组织与权限'), ['accounts', 'identity', 'settings'])
    take('models', tr('模型与路由'), ['catalog', 'routing', 'concurrency', 'outbound', 'playground'])
    take('monitor', tr('监控与诊断'), ['analytics', 'cost', 'cluster', 'observability', 'alerts'])
  } else if (preset === 'b2b') {
    take('customers', tr('客户与定价'), ['accounts', 'pricing', 'identity'])
    take('settlement', tr('账务'), ['billing', 'cost', 'analytics'])
    take('delivery', tr('模型交付与服务保障'), ['catalog', 'routing', 'concurrency', 'alerts', 'observability', 'cluster'])
  } else if (preset === 'b2c') {
    take('retail', tr('用户与运营'), ['accounts', 'growth', 'settings'])
    take('orders', tr('充值与订单'), ['billing', 'cost'])
    take('products', tr('商品与定价'), ['catalog', 'pricing', 'analytics', 'alerts'])
  }
  for (const group of allowed) take(group.id, group.title, group.items.map(item => item.id), true)
  return groups
}

export function navigationKey(location, session) {
  if (!session.signedIn || !session.userId) return ''
  // Keep legacy shared service tokens out of personal storage, including the storage key itself.
  return 'zooway.control.navigation.' + JSON.stringify([location.origin, location.pathname, session.mode, session.userId])
}

export function defaultLayout() {
  return { pins: [], folds: {}, collapsed: false }
}

export function readNavigation(key) {
  let saved
  try { if (key) saved = JSON.parse(localStorage.getItem(key)) } catch { /* Private browsing or obsolete data. */ }
  return {
    collapsed: saved?.collapsed === true,
    pins: Array.isArray(saved?.pins) ? [...new Set(saved.pins.filter(id => typeof id === 'string'))] : [],
    folds: Object.fromEntries(Object.entries(saved?.folds || {}).filter(([, value]) => typeof value === 'boolean')),
    later: saved?.later === true,
    paused: saved?.paused === true,
    seen: Array.isArray(saved?.seen) ? saved.seen.filter(id => typeof id === 'string') : [],
  }
}

export function pinnedItems(allowed, pins) {
  const byId = new Map(allowed.flatMap(group => group.items.map(item => [item.id, item])))
  return pins.filter(id => id !== 'dashboard' && byId.has(id)).map(id => byId.get(id))
}
