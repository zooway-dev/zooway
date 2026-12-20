import { defineComponent, h, onMounted, onUnmounted, ref } from 'vue'
import DefaultTheme from 'vitepress/theme'
import { useData, withBase } from 'vitepress'
import { repo } from '../../paths.mjs'
import './style.css'

const CONTACT_EMAIL = 'roamingchou@gmail.com'

// Exact Lucide 24x24 geometric icon paths matching portal-fe & control-fe (stroke-width 1.85).
const ICONS = {
  note: [
    ['circle', { cx: '12', cy: '12', r: '10' }],
    ['path', { d: 'M12 16v-4' }],
    ['path', { d: 'M12 8h.01' }],
  ],
  tip: [
    ['path', { d: 'M15 14c.2-1 .7-1.7 1.5-2.5 1-.9 1.5-2.2 1.5-3.5A6 6 0 0 0 6 8c0 1 .2 2.2 1.5 3.5.7.7 1.3 1.5 1.5 2.5' }],
    ['path', { d: 'M9 18h6' }],
    ['path', { d: 'M10 22h4' }],
  ],
  important: [
    ['circle', { cx: '12', cy: '12', r: '10' }],
    ['path', { d: 'M12 8v4' }],
    ['path', { d: 'M12 16h.01' }],
  ],
  warning: [
    ['path', { d: 'm21.73 18-8-14a2 2 0 0 0-3.48 0l-8 14A2 2 0 0 0 4 21h16a2 2 0 0 0 1.73-3' }],
    ['path', { d: 'M12 9v4' }],
    ['path', { d: 'M12 17h.01' }],
  ],
  caution: [
    ['path', { d: 'M20 13c0 5-3.5 7.5-7.66 8.95a1 1 0 0 1-.67-.01C7.5 20.5 4 18 4 13V6a1 1 0 0 1 1-1c2 0 4.5-1.2 6.24-2.72a1.17 1.17 0 0 1 1.52 0C14.51 3.81 17 5 19 5a1 1 0 0 1 1 1z' }],
    ['path', { d: 'M12 8v4' }],
    ['path', { d: 'M12 16h.01' }],
  ],
  arrowUpRight: [
    ['path', { d: 'M7 7h10v10' }],
    ['path', { d: 'M7 17 17 7' }],
  ],
  chevronRight: [
    ['path', { d: 'm9 18 6-6-6-6' }],
  ],
  arrowDown: [
    ['path', { d: 'M12 5v14' }],
    ['path', { d: 'm19 12-7 7-7-7' }],
  ],
  x: [
    ['path', { d: 'M18 6 6 18' }],
    ['path', { d: 'm6 6 12 12' }],
  ],
  zap: [
    ['path', { d: 'M4 14a1 1 0 0 1-.78-1.63l9.9-10.2a.5.5 0 0 1 .86.46l-1.92 6.02A1 1 0 0 0 13 10h7a1 1 0 0 1 .78 1.63l-9.9 10.2a.5.5 0 0 1-.86-.46l1.92-6.02A1 1 0 0 0 11 14z' }],
  ],
  mail: [
    ['rect', { width: '20', height: '16', x: '2', y: '4', rx: '2' }],
    ['path', { d: 'm22 7-8.97 5.7a1.94 1.94 0 0 1-2.06 0L2 7' }],
  ],
  messageCircle: [
    ['path', { d: 'M7.9 20A9 9 0 1 0 4 16.1L2 22Z' }],
  ],
  copy: [
    ['rect', { width: '14', height: '14', x: '8', y: '8', rx: '2', ry: '2' }],
    ['path', { d: 'M4 16c-1.1 0-2-.9-2-2V4c0-1.1.9-2 2-2h10c1.1 0 2 .9 2 2' }],
  ],
  check: [
    ['path', { d: 'M20 6 9 17l-5-5' }],
  ],
}

function lucide(name, size = 15) {
  const shapes = ICONS[name] || ICONS.note
  return h('svg', {
    class: 'zw-icon',
    width: size,
    height: size,
    viewBox: '0 0 24 24',
    fill: 'none',
    stroke: 'currentColor',
    'stroke-width': '1.85',
    'stroke-linecap': 'round',
    'stroke-linejoin': 'round',
    'aria-hidden': 'true',
  }, shapes.map(([tag, attrs]) => h(tag, attrs)))
}

const TryBanner = defineComponent({
  name: 'TryBanner',
  setup() {
    const { lang } = useData()
    return () => {
      const zh = lang.value === 'zh-CN'
      return h('section', { class: 'try', 'aria-label': zh ? '在线体验 Zooway' : 'Try Zooway in your browser' }, [
        h('div', { class: 'try-copy' }, [
          h('p', { class: 'try-title' }, zh ? '在浏览器里直接体验' : 'Try Zooway in your browser'),
          h('p', { class: 'try-desc' }, zh
            ? '内置示例模型与完整账单链路，无需部署或登录，所有操作均在浏览器本地模拟，不请求真实模型供应商。'
            : 'Explore the model catalog, routing controls, and full bill reconciliation with sample data. No login, setup, or live provider calls.'),
        ]),
        h('div', { class: 'try-actions' }, [
          h('a', { class: 'try-btn try-btn-primary', href: withBase('/demo/portal/'), target: '_blank', rel: 'noopener' }, [
            zh ? '打开租户门户' : 'Tenant portal',
            lucide('arrowUpRight', 14),
          ]),
          h('a', { class: 'try-btn try-btn-secondary', href: withBase('/demo/control/'), target: '_blank', rel: 'noopener' }, [
            zh ? '打开运营后台' : 'Admin console',
            lucide('arrowUpRight', 14),
          ]),
        ]),
      ])
    }
  },
})

function renderInlineCode(text) {
  const parts = text.split('`')
  if (parts.length < 3 || parts.length % 2 === 0) return text
  const nodes = []
  for (let i = 0; i < parts.length; i++) {
    if (!parts[i]) continue
    nodes.push(i % 2 === 1 ? h('code', { class: 'zw-inline-code' }, parts[i]) : parts[i])
  }
  return nodes
}

const HomeCard = defineComponent({
  name: 'HomeCard',
  props: {
    tag: { type: String, required: true },
    title: { type: String, required: true },
    desc: { type: String, default: '' },
    to: { type: String, required: true },
  },
  setup(props) {
    return () => {
      const isMail = props.to.startsWith('mailto:')
      const external = props.to.startsWith('http://') || props.to.startsWith('https://')
      const iconName = isMail ? 'mail' : external ? 'arrowUpRight' : 'chevronRight'
      return h('a', {
        class: 'zw-nav-card',
        href: (external || isMail) ? props.to : withBase(props.to),
        ...(external ? { target: '_blank', rel: 'noopener' } : {}),
      }, [
        h('div', { class: 'zw-nav-card-head' }, [
          h('span', { class: 'zw-nav-card-tag' }, props.tag),
          lucide(iconName, 15),
        ]),
        h('div', { class: 'zw-nav-card-title' }, props.title),
        props.desc ? h('p', { class: 'zw-nav-card-desc' }, renderInlineCode(props.desc)) : null,
      ])
    }
  },
})

const ZoowayCallout = defineComponent({
  name: 'ZoowayCallout',
  props: {
    kind: { type: String, default: 'note' },
    title: { type: String, required: true },
  },
  setup(props, { slots }) {
    return () => h('aside', { class: ['zw-callout', 'zw-callout-' + props.kind], role: 'note' }, [
      h('div', { class: 'zw-callout-head' }, [
        lucide(props.kind, 15),
        h('span', { class: 'zw-callout-title' }, props.title),
      ]),
      h('div', { class: 'zw-callout-body' }, slots.default ? slots.default() : []),
    ])
  },
})

const EnvRecipesBar = defineComponent({
  name: 'EnvRecipesBar',
  setup() {
    const { lang } = useData()
    return () => {
      const zh = lang.value === 'zh-CN'
      const items = zh
        ? [
            { id: '#recipe-enterprise-host', name: '企业自建 · 单机 / 裸机', hint: '外置 PG + 关正文留存 + 2560m 堆' },
            { id: '#recipe-enterprise-k8s', name: '企业自建 · K8s + 共享 NFS', hint: '无状态多副本 + nfs-slot 自动补账' },
            { id: '#recipe-commercial', name: '对外商业中转站', hint: '公网反代 + SMTP 注册 + 预付租约' },
            { id: '#recipe-observability', name: 'ELK + Prometheus', hint: '全文检索 + 监控指标对接' },
          ]
        : [
            { id: '#recipe-enterprise-host', name: 'Enterprise · Single host / VM', hint: 'External PG · no body capture · 2560m heap' },
            { id: '#recipe-enterprise-k8s', name: 'Enterprise · K8s + shared NFS', hint: 'Stateless replicas · nfs-slot tail recovery' },
            { id: '#recipe-commercial', name: 'Commercial API hub', hint: 'Reverse proxy · SMTP signup · prepaid leases' },
            { id: '#recipe-observability', name: 'ELK + Prometheus', hint: 'Full-text logs · Prometheus metrics' },
          ]
      return h('section', { class: 'env-recipes', 'aria-label': zh ? '快捷配置模板' : 'Quick .env recipes' }, [
        h('div', { class: 'env-recipes-head' }, [
          lucide('zap', 15),
          h('strong', zh ? '想直接抄现成配置？点选部署场景平滑滚到底部模板' : 'Want a copy-ready .env? Pick your topology to jump below'),
        ]),
        h('div', { class: 'env-recipes-grid' }, items.map(item =>
          h('a', { class: 'env-recipe-pill', href: item.id }, [
            h('div', { class: 'env-recipe-meta' }, [
              h('span', { class: 'env-recipe-name' }, item.name),
              h('span', { class: 'env-recipe-hint' }, item.hint),
            ]),
            lucide('arrowDown', 14),
          ]),
        )),
      ])
    }
  },
})

const DocSupportFooter = defineComponent({
  name: 'DocSupportFooter',
  setup() {
    const { lang } = useData()
    return () => {
      const zh = lang.value === 'zh-CN'
      return h('section', { class: 'zw-doc-support', 'aria-label': zh ? '反馈与定制支持' : 'Feedback and consulting' }, [
        h('span', { class: 'zw-doc-support-lead' },
          zh ? '文档有疑问、功能建议，或需要私有化部署与定制优化？' : 'Questions, feature ideas, or need custom deployment support?'),
        h('div', { class: 'zw-doc-support-links' }, [
          h('a', { href: repo + '/issues', target: '_blank', rel: 'noopener' }, [
            zh ? '提交 Issue' : 'Open an issue',
            lucide('arrowUpRight', 13),
          ]),
          h('a', { href: repo + '/discussions', target: '_blank', rel: 'noopener' }, [
            lucide('messageCircle', 13),
            zh ? '社区讨论' : 'Discussions',
          ]),
          h('a', { href: 'mailto:' + CONTACT_EMAIL }, [
            lucide('mail', 13),
            zh ? '定制与部署咨询 (' + CONTACT_EMAIL + ')' : 'Consulting (' + CONTACT_EMAIL + ')',
          ]),
        ]),
      ])
    }
  },
})

const ImageLightbox = defineComponent({
  name: 'ImageLightbox',
  setup() {
    const { lang } = useData()
    const active = ref(null)

    function close() {
      active.value = null
    }

    function onClick(event) {
      const img = event.target instanceof Element ? event.target.closest('.vp-doc img') : null
      if (!img || img.closest('a')) return
      active.value = { src: img.getAttribute('src') || '', alt: img.getAttribute('alt') || '' }
    }

    function onKeydown(event) {
      if (event.key === 'Escape' && active.value) close()
    }

    onMounted(() => {
      document.addEventListener('click', onClick)
      window.addEventListener('keydown', onKeydown)
    })

    onUnmounted(() => {
      document.removeEventListener('click', onClick)
      window.removeEventListener('keydown', onKeydown)
    })

    return () => {
      if (!active.value) return null
      const zh = lang.value === 'zh-CN'
      return h('div', {
        class: 'zw-lightbox',
        role: 'dialog',
        'aria-modal': 'true',
        'aria-label': active.value.alt || (zh ? '放大预览图片' : 'Zoomed image preview'),
        onClick: (event) => { if (event.target === event.currentTarget) close() },
      }, [
        h('button', {
          class: 'zw-lightbox-close',
          type: 'button',
          'aria-label': zh ? '关闭大图预览' : 'Close image preview',
          onClick: close,
        }, [lucide('x', 18)]),
        h('figure', { class: 'zw-lightbox-figure' }, [
          h('img', { src: active.value.src, alt: active.value.alt }),
          active.value.alt ? h('figcaption', { class: 'zw-lightbox-caption' }, active.value.alt) : null,
        ]),
      ])
    }
  },
})

// Smooth-scroll all same-page TOC outline clicks and in-page #anchor links.
const SmoothScrollHook = defineComponent({
  name: 'SmoothScrollHook',
  setup() {
    function onAnchorClick(event) {
      if (event.defaultPrevented || event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return
      const anchor = event.target instanceof Element ? event.target.closest('a[href*="#"]') : null
      if (!anchor) return
      if (!anchor.closest('.VPDocAsideOutline, .vp-doc, .env-recipes')) return
      let url
      try {
        url = new URL(anchor.href, window.location.href)
      } catch {
        return
      }
      if (url.origin !== window.location.origin || url.pathname !== window.location.pathname || !url.hash) return
      const id = decodeURIComponent(url.hash.slice(1))
      const target = document.getElementById(id)
      if (!target) return
      event.preventDefault()
      event.stopPropagation()
      const nav = document.querySelector('.VPNavBar')
      const offset = (nav ? nav.getBoundingClientRect().height : 56) + 24
      const top = Math.max(0, target.getBoundingClientRect().top + window.scrollY - offset)
      const reduce = window.matchMedia('(prefers-reduced-motion: reduce)').matches
      window.history.pushState(null, '', url.hash)
      window.scrollTo({ top, behavior: reduce ? 'auto' : 'smooth' })
      target.focus?.({ preventScroll: true })
    }

    onMounted(() => {
      document.addEventListener('click', onAnchorClick, true)
    })

    onUnmounted(() => {
      document.removeEventListener('click', onAnchorClick, true)
    })

    return () => null
  },
})

// Intercept mailto: clicks so users without a desktop mail client still get an instant copy/contact dialog.
const ContactModal = defineComponent({
  name: 'ContactModal',
  setup() {
    const { lang } = useData()
    const activeEmail = ref('')
    const copied = ref(false)
    let copyTimer = null

    function close() {
      activeEmail.value = ''
      copied.value = false
      clearTimeout(copyTimer)
    }

    async function copyEmail() {
      const email = activeEmail.value
      if (!email) return
      let ok = false
      try {
        if (navigator.clipboard && navigator.clipboard.writeText) {
          await navigator.clipboard.writeText(email)
          ok = true
        }
      } catch {
        ok = false
      }
      if (!ok) {
        const area = document.createElement('textarea')
        area.value = email
        area.setAttribute('readonly', '')
        area.style.position = 'fixed'
        area.style.opacity = '0'
        document.body.appendChild(area)
        area.select()
        try { ok = document.execCommand('copy') } catch { ok = false }
        document.body.removeChild(area)
      }
      if (ok) {
        copied.value = true
        clearTimeout(copyTimer)
        copyTimer = setTimeout(() => { copied.value = false }, 2200)
      }
    }

    function onClick(event) {
      if (event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return
      const link = event.target instanceof Element ? event.target.closest('a[href^="mailto:"]') : null
      if (!link || link.hasAttribute('data-direct-mailto')) return
      event.preventDefault()
      event.stopPropagation()
      const raw = (link.getAttribute('href') || '').slice(7)
      const q = raw.indexOf('?')
      activeEmail.value = (q >= 0 ? raw.slice(0, q) : raw).trim() || CONTACT_EMAIL
      copied.value = false
    }

    function onKeydown(event) {
      if (event.key === 'Escape' && activeEmail.value) close()
    }

    onMounted(() => {
      document.addEventListener('click', onClick, true)
      window.addEventListener('keydown', onKeydown)
    })

    onUnmounted(() => {
      document.removeEventListener('click', onClick, true)
      window.removeEventListener('keydown', onKeydown)
      clearTimeout(copyTimer)
    })

    return () => {
      if (!activeEmail.value) return null
      const zh = lang.value === 'zh-CN'
      const email = activeEmail.value
      return h('div', {
        class: 'zw-contact-backdrop',
        role: 'dialog',
        'aria-modal': 'true',
        'aria-label': zh ? '定制与部署咨询' : 'Consulting & Deployment Support',
        onClick: (event) => { if (event.target === event.currentTarget) close() },
      }, [
        h('div', { class: 'zw-contact-modal' }, [
          h('div', { class: 'zw-contact-head' }, [
            h('div', { class: 'zw-contact-title-row' }, [
              lucide('mail', 17),
              h('h2', { class: 'zw-contact-title' }, zh ? '定制与部署咨询' : 'Consulting & Deployment Support'),
            ]),
            h('button', {
              class: 'zw-contact-close',
              type: 'button',
              'aria-label': zh ? '关闭弹窗' : 'Close dialog',
              onClick: close,
            }, [lucide('x', 16)]),
          ]),
          h('p', { class: 'zw-contact-desc' }, zh
            ? '支持私有化部署协助、上游供应商渠道定制、压测与性能调优，或商业合作咨询。'
            : 'Reach out for private deployment support, custom provider integrations, performance tuning, or commercial inquiries.'),
          h('div', { class: 'zw-contact-email-box' }, [
            h('div', { class: 'zw-contact-email-meta' }, [
              h('span', { class: 'zw-contact-email-label' }, zh ? '维护者联系邮箱' : 'Maintainer email'),
              h('code', { class: 'zw-contact-email-value' }, email),
            ]),
            h('button', {
              class: ['zw-contact-copy-btn', copied.value ? 'is-copied' : ''],
              type: 'button',
              onClick: copyEmail,
            }, [
              lucide(copied.value ? 'check' : 'copy', 14),
              copied.value ? (zh ? '已复制' : 'Copied') : (zh ? '复制邮箱' : 'Copy email'),
            ]),
          ]),
          h('div', { class: 'zw-contact-actions' }, [
            h('a', {
              class: 'zw-contact-action',
              href: 'mailto:' + email,
              'data-direct-mailto': 'true',
            }, [
              lucide('mail', 14),
              zh ? '打开本地邮件客户端' : 'Open mail app',
            ]),
            h('a', {
              class: 'zw-contact-action',
              href: repo + '/issues',
              target: '_blank',
              rel: 'noopener',
            }, [
              zh ? '提交 GitHub Issue' : 'Open GitHub Issue',
              lucide('arrowUpRight', 13),
            ]),
            h('a', {
              class: 'zw-contact-action',
              href: repo + '/discussions',
              target: '_blank',
              rel: 'noopener',
            }, [
              lucide('messageCircle', 14),
              zh ? '前往社区讨论' : 'GitHub Discussions',
            ]),
          ]),
        ]),
      ])
    }
  },
})

const ZoowayLayout = defineComponent({
  name: 'ZoowayLayout',
  setup() {
    return () => h(DefaultTheme.Layout, null, {
      'doc-footer-before': () => h(DocSupportFooter),
      'layout-bottom': () => [h(ImageLightbox), h(ContactModal), h(SmoothScrollHook)],
    })
  },
})

export default {
  extends: DefaultTheme,
  Layout: ZoowayLayout,
  enhanceApp({ app }) {
    app.component('TryBanner', TryBanner)
    app.component('HomeCard', HomeCard)
    app.component('ZoowayCallout', ZoowayCallout)
    app.component('EnvRecipesBar', EnvRecipesBar)
  },
}
