import { tr } from '../../i18n/index.js'

// Element Plus ElSelect / plain HistoryFilter horizontal chrome:
// 11px×2 inner padding + 28px right icon/clear slot + 2px border = 52px.
export const FIELD_BOX_CHROME_PX = 52

// Compute a consistent pixel width from planned visible length + box chrome, rounded to even px.
export function computeEntityFieldWidth(plannedChars, charPx = 8) {
  return Math.ceil((plannedChars * charPx + FIELD_BOX_CHROME_PX) / 2) * 2
}

function defineSpec(spec) {
  return Object.defineProperties(
    {
      fieldKey: spec.fieldKey,
      plannedChars: spec.plannedChars,
      charPx: spec.charPx,
      widthPx: computeEntityFieldWidth(spec.plannedChars, spec.charPx),
    },
    {
      label: { enumerable: true, get: spec.label },
      placeholder: { enumerable: true, get: spec.placeholder },
    },
  )
}

export const ENTITY_FIELD_SPECS = Object.freeze({
  team: defineSpec({
    fieldKey: 'teamId',
    plannedChars: 10,
    charPx: 13, // 10 CJK chars (130px) + 52px = 182px
    label: () => tr('团队'),
    placeholder: () => tr('全部团队'),
  }),
  user: defineSpec({
    fieldKey: 'userId',
    plannedChars: 14,
    charPx: 8, // 14 ASCII chars (112px) + 52px = 164px
    label: () => tr('用户'),
    placeholder: () => tr('全部用户'),
  }),
  key: defineSpec({
    fieldKey: 'keyId',
    plannedChars: 15,
    charPx: 8, // 15 mono chars (120px) + 52px = 172px
    label: () => 'API Key',
    placeholder: () => tr('全部 Key'),
  }),
  model: defineSpec({
    fieldKey: 'publicModel',
    plannedChars: 17,
    charPx: 8, // 17 mono chars (136px) + 52px = 188px
    label: () => tr('公开模型'),
    placeholder: () => tr('全部模型'),
  }),
  endpoint: defineSpec({
    fieldKey: 'endpointId',
    plannedChars: 18,
    charPx: 8, // 18 mono chars (144px) + 52px = 196px
    label: () => tr('接入点'),
    placeholder: () => tr('全部接入点'),
  }),
  business: defineSpec({
    fieldKey: 'businessId',
    plannedChars: 14,
    charPx: 8, // 14 mono chars (112px) + 52px = 164px
    label: () => tr('业务池'),
    placeholder: () => tr('全部业务'),
  }),
  request: defineSpec({
    fieldKey: 'requestId',
    plannedChars: 18,
    charPx: 8, // 18 mono chars (144px) + 52px = 196px
    label: () => tr('请求 ID'),
    placeholder: () => tr('请求 ID'),
  }),
  card: defineSpec({
    fieldKey: 'cardId',
    plannedChars: 16,
    charPx: 8, // 16 mono chars (128px) + 52px = 180px
    label: () => tr('价目卡 ID'),
    placeholder: () => tr('价目卡 ID'),
  }),
  group: defineSpec({
    fieldKey: 'groupId',
    plannedChars: 15,
    charPx: 8, // 15 mono chars (120px) + 52px = 172px
    label: () => tr('客户组 ID'),
    placeholder: () => tr('客户组 ID'),
  }),
  provider: defineSpec({
    fieldKey: 'providerId',
    plannedChars: 16,
    charPx: 8, // 16 mono chars (128px) + 52px = 180px
    label: () => tr('供应商'),
    placeholder: () => tr('搜索 ID 或名称'),
  }),
})

export const DEFAULT_ENTITY_FILTERS = Object.freeze([
  'team',
  'user',
  'key',
  'model',
  'endpoint',
  'business',
])

export function entityFieldSpec(kind) {
  return kind ? ENTITY_FIELD_SPECS[kind] || null : null
}

export function entityFieldWidth(kind) {
  return entityFieldSpec(kind)?.widthPx || null
}

// Resolve visible ordered kinds from a candidate list, excluding any hidden kind or fieldKey.
export function resolveEntityFilterKinds(fields = DEFAULT_ENTITY_FILTERS, hide = []) {
  const hidden = new Set(Array.isArray(hide) ? hide : [])
  const seen = new Set()
  const out = []
  for (const kind of Array.isArray(fields) ? fields : DEFAULT_ENTITY_FILTERS) {
    const spec = ENTITY_FIELD_SPECS[kind]
    if (!spec || seen.has(kind)) continue
    if (hidden.has(kind) || hidden.has(spec.fieldKey)) continue
    seen.add(kind)
    out.push(kind)
  }
  return out
}
