import { tr } from '../i18n/index.js'
import { demoBuild } from './http.js'
import { compareNewest, compareRecommended } from '../utils/modelPromotion.js'

// The catalog uses a catch-all route. Preserve separators and encode each name segment.
function catalogPath(id) {
  const parts = id.split('/')
  if (parts.some(part => !part || part === '.' || part === '..')) throw new Error(tr('模型 ID 包含无效路径段'))
  return parts.map(encodeURIComponent).join('/')
}

export function createCatalogApi({ session, liveFetch }) {
  function demoVisible(model, teamId, team) {
    if (teamId) return team?.models.includes(model.publicModel)
    return model.guestVisible === true || session.user?.catalogOperator === true
  }

  function demoCard(model, team) {
    const priceHidden = !team && model.guestPrice?.mode === 'NONE'
    const { purchaseReference, metadata, ...card } = model
    if (priceHidden) return { ...card, priceHidden, price: null, batchPrice: null }
    return { ...card, priceHidden, price: team ? model.price : model.guestPrice }
  }

  return {
    // [EXISTING] GET /catalog/models/{*publicModel}
    async getModelDetail(publicModel, teamId = null) {
      if (demoBuild && session.mode === 'demo') {
        const m = session.demo.models.find(item => item.publicModel === publicModel)
        const team = session.demo.me.teams.find(t => t.id === teamId)
        if (!m || !demoVisible(m, teamId, team)) {
          throw Object.assign(new Error(tr('模型不存在')), { status: 404 })
        }
        return demoCard(m, team)
      }
      const q = teamId ? `?teamId=${encodeURIComponent(teamId)}` : ''
      return liveFetch(`/catalog/models/${catalogPath(publicModel)}${q}`)
    },

    // [EXISTING] GET /catalog/models (optional ?teamId=...)
    async listModels(filter = {}, teamId = null) {
      if (demoBuild && session.mode === 'demo') {
        const q = (filter.q || '').trim().toLowerCase()
        const team = session.demo.me.teams.find(t => t.id === teamId)
        const baseVisible = session.demo.models
          .filter(m => demoVisible(m, teamId, team))
          .map(m => demoCard(m, team))

        const matchNonFacet = (m, ignoreKey = '') => {
          if (ignoreKey !== 'category' && filter.category && m.category !== filter.category) return false
          if (ignoreKey !== 'vendorIds' && filter.vendorIds?.length && !filter.vendorIds.includes(m.vendor?.id)) return false
          if (ignoreKey !== 'vendorId' && filter.vendorId && m.vendor?.id !== filter.vendorId) return false
          if (ignoreKey !== 'capabilities' && filter.capabilities?.length && !filter.capabilities.every(c => (m.capabilities || []).includes(c))) return false
          if (ignoreKey !== 'modalities' && filter.modalities?.length && !filter.modalities.every(mod => (m.inputModalities || []).includes(mod))) return false
          if (ignoreKey !== 'protocols' && filter.protocols?.length && !filter.protocols.some(pr => (m.protocols || []).includes(pr))) return false
          if (ignoreKey !== 'minContext' && filter.minContext && (!m.contextWindow || m.contextWindow < Number(filter.minContext))) return false
          if (filter.lifecycle && m.lifecycle?.toLowerCase() !== filter.lifecycle.toLowerCase()) return false
          if (filter.tag && !m.tags?.some(tag => tag.toLowerCase() === filter.tag.toLowerCase())) return false
          if (q && ![m.publicModel, ...(m.aliases || []).map(alias => alias.publicModel), m.displayName,
            m.modelCode, m.vendor?.name, m.description, ...(m.tags || []), m.lifecycle].join(' ').toLowerCase().includes(q)) return false
          return true
        }

        const filtered = baseVisible.filter(m => matchNonFacet(m))

        // Sort
        const minUnitPrice = (m) => {
          const entry = m.price?.prices?.[0] || m.price
          const r = entry?.payableRates?.min || entry?.payableRates || entry?.rates || {}
          if (r.cacheMiss != null) return Number(r.cacheMiss)
          if (r.output != null) return Number(r.output)
          return 999999
        }
        if (filter.sort === 'price_asc') {
          filtered.sort((a, b) => minUnitPrice(a) - minUnitPrice(b))
        } else if (filter.sort === 'context_desc') {
          filtered.sort((a, b) => Number(b.contextWindow || 0) - Number(a.contextWindow || 0))
        } else {
          filtered.sort(filter.sort === 'newest' ? compareNewest : compareRecommended)
        }

        // Compute facet counts across baseVisible (so users see available options clearly)
        const countBy = (arr, fn) => {
          const map = {}
          for (const item of arr) {
            for (const k of fn(item)) {
              if (k) map[k] = (map[k] || 0) + 1
            }
          }
          return map
        }
        const facets = {
          totalVisible: baseVisible.length,
          categories: countBy(baseVisible.filter(m => matchNonFacet(m, 'category')), m => [m.category]),
          vendors: Array.from(
            baseVisible.reduce((acc, m) => {
              if (m.vendor?.id && !acc.has(m.vendor.id)) acc.set(m.vendor.id, m.vendor.name || m.vendor.id)
              return acc
            }, new Map()),
            ([id, name]) => ({
              id,
              name,
              count: baseVisible.filter(m => matchNonFacet(m, 'vendorIds') && m.vendor?.id === id).length,
            }),
          ),
          capabilities: countBy(baseVisible.filter(m => matchNonFacet(m, 'capabilities')), m => m.capabilities || []),
          modalities: countBy(baseVisible.filter(m => matchNonFacet(m, 'modalities')), m => m.inputModalities || []),
          protocols: countBy(baseVisible.filter(m => matchNonFacet(m, 'protocols')), m => m.protocols || []),
        }

        const page = Math.max(0, Number(filter.page || 0))
        const size = Math.max(1, Number(filter.size || 9))
        const paged = filtered.slice(page * size, page * size + size)
        return { page, size, total: filtered.length, items: paged, facets }
      }
      const params = new URLSearchParams()
      if (teamId) params.set('teamId', teamId)
      if (teamId && filter.byPublication) params.set('byPublication', 'true')
      if (filter.q) params.set('q', filter.q)
      if (filter.category) params.set('category', filter.category)
      if (filter.tag) params.set('tag', filter.tag)
      if (filter.lifecycle) params.set('lifecycle', filter.lifecycle)
      if (filter.vendorId) params.set('vendorId', filter.vendorId)
      for (const field of ['vendorIds', 'capabilities', 'modalities', 'protocols']) {
        for (const value of filter[field] || []) params.append(field, value)
      }
      if (filter.minContext) params.set('minContext', String(filter.minContext))
      if (filter.sort) params.set('sort', filter.sort)
      if (filter.page != null) params.set('page', String(filter.page))
      if (filter.size != null) params.set('size', String(filter.size))
      return liveFetch(`/catalog/models?${params.toString()}`)
    },
  }
}
