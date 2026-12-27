import { tr } from '../i18n/index.js'
import { shiftDateString } from './format.js'

function promotions(model) {
  const tags = (model.tags || []).map(tag => tag.toLowerCase())
  return {
    recommended: tags.includes('recommended') || tags.includes('featured'),
    hot: tags.includes('hot'),
    fresh: tags.includes('new'),
  }
}

function releaseDay({ releaseDate }) {
  if (typeof releaseDate !== 'string' || releaseDate.length !== 10 || releaseDate <= '1970-01-01') return ''
  // 必须是确切的日历日，避免把 2 月 30 日等自动进位的日期判为上新。
  const date = new Date(releaseDate)
  return Number.isFinite(date.getTime()) && date.toISOString().startsWith(releaseDate) ? releaseDate : ''
}

// 卡面优先展示上新。自动判新按会话时区的自然日计算，只有月份时不推测具体日期。
export function modelBadge(model, today) {
  const tags = promotions(model)
  if (tags.recommended) return { label: tr('推荐'), shortLabel: tr('荐'), tone: 'primary' }
  const day = releaseDay(model)
  if (tags.fresh || (model.autoNew !== false && day && day <= today && day >= shiftDateString(today, -30))) {
    return { label: tr('新'), shortLabel: tr('新'), tone: 'success' }
  }
  return tags.hot ? { label: tr('热门'), shortLabel: tr('热'), tone: 'warning' } : null
}

// 综合推荐只按运营标签分档，热门在上新之前。与实机一样在分页前排好整批可见模型。
function tier(model) {
  const tags = promotions(model)
  return tags.recommended ? 0 : tags.hot ? 1 : tags.fresh ? 2 : 3
}

function releaseKey(model) {
  return releaseDay(model) || (model.releaseMonth ? model.releaseMonth + '-00' : '')
}

export function compareNewest(a, b) {
  const left = releaseKey(a)
  const right = releaseKey(b)
  if (left !== right) return left > right ? -1 : 1
  if (a.publicModel === b.publicModel) return 0
  return a.publicModel < b.publicModel ? -1 : 1
}

export function compareRecommended(a, b) {
  return tier(a) - tier(b) || compareNewest(a, b)
}
