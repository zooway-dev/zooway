// One visual hint for icon actions. The button's accessible name is always available,
// even on touchscreens and before the visual hint appears. ContextTip owns rich help.
export function installIconTips() {
  const controller = new AbortController()
  const options = { capture: true, signal: controller.signal }
  const tip = document.createElement('div')
  tip.id = 'icon-action-tip'
  tip.className = 'icon-tip'
  tip.setAttribute('role', 'tooltip')
  tip.setAttribute('popover', 'manual')
  let anchor, timer
  const crossedWithin = (el, event) => event.relatedTarget instanceof Node && el.contains(event.relatedTarget)

  function dismiss() {
    if (!anchor) return
    clearTimeout(timer)
    if (anchor.getAttribute('aria-describedby') === tip.id) anchor.removeAttribute('aria-describedby')
    tip.remove()
    tip.textContent = ''
    anchor = null
  }

  function reveal() {
    if (!anchor?.getClientRects().length) return dismiss()
    const box = anchor.getBoundingClientRect()
    const labels = anchor.getAttribute('aria-labelledby')
    tip.textContent = anchor.dataset.tip || anchor.getAttribute('aria-label') ||
      labels?.split(' ').map(id => document.getElementById(id)?.textContent).join(' ').trim()
    if (!tip.textContent) return dismiss()
    const host = anchor.closest('dialog, [popover]') || document.body
    host.append(tip)
    // The usual hint repeats the accessible name. Only announce extra context.
    if (anchor.dataset.tip && anchor.dataset.tip !== anchor.getAttribute('aria-label') && !anchor.hasAttribute('aria-describedby')) {
      anchor.setAttribute('aria-describedby', tip.id)
    }
    try { tip.showPopover?.() } catch { return dismiss() }
    const { width, height } = tip.getBoundingClientRect()
    const left = box.left + (box.width - width) / 2
    const top = box.top - height - 7
    tip.style.left = Math.max(8, Math.min(left, innerWidth - width - 8)) + 'px'
    tip.style.top = (top >= 8 ? top : Math.max(8, Math.min(box.bottom + 7, innerHeight - height - 8))) + 'px'
  }

  function enter(event) {
    if (event.pointerType === 'touch') return
    const target = event.target.closest?.('[data-tip], :is(button, a):is([aria-label], [aria-labelledby])')
    if (!target || target.matches('.ctip-btn, [data-el-tooltip]') || crossedWithin(target, event)) return
    if (!target.dataset.tip && (target.textContent.trim() || !target.querySelector('svg'))) return
    if (event.type === 'focusin' && !target.matches(':focus-visible')) return
    dismiss()
    anchor = target
    if (event.type === 'focusin') reveal()
    else timer = setTimeout(reveal, 150)
  }

  function leave(event) {
    if (anchor?.contains(event.target) && !crossedWithin(anchor, event)) dismiss()
  }

  document.addEventListener('pointerover', enter, options)
  document.addEventListener('pointerout', leave, options)
  document.addEventListener('focusin', enter, options)
  document.addEventListener('focusout', leave, options)
  document.addEventListener('keydown', event => {
    if (event.key === 'Escape') dismiss()
  }, options)
  for (const type of ['pointerdown', 'click', 'scroll', 'resize', 'blur', 'close']) {
    window.addEventListener(type, dismiss, options)
  }
  return () => {
    controller.abort()
    dismiss()
  }
}
