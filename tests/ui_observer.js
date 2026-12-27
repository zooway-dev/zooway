// Playwright init script. Record transitions, including close/reopen in one event loop turn.
(() => {
  if (window !== window.top) return
  let active, owner, address, frame
  const problems = new Set()
  // Measure in the scrolling content. Auto-scroll and a dialog centering itself
  // move the entire surface, whereas inserting a row above moves the button in it.
  function topInSurface(node) {
    let y = 0
    for (let el = node; el && !el.matches('dialog, .zw-editor'); el = el.offsetParent) y += el.offsetTop
    return y
  }

  let opening, expansionFrame
  function scheduleExpansionCheck() {
    if (!opening || expansionFrame) return
    expansionFrame = requestAnimationFrame(() => {
      expansionFrame = null
      checkExpansion()
    })
  }

  function checkExpansion() {
    if (!opening) return
    const { button, details, top, label } = opening
    if (!button.isConnected || !button.getClientRects().length) return
    if (details ? !details.open : button.getAttribute('aria-expanded') !== 'true') return
    const panel = details ? [...details.children].find(el => el.tagName !== 'SUMMARY' && el.getClientRects().length) :
      document.getElementById(button.getAttribute('aria-controls'))
    if (!panel || !panel.getClientRects().length || panel.matches('[popover], dialog, .zw-editor')) return
    const position = getComputedStyle(panel).position
    // A desktop navigation rail can be sticky, while the mobile filters use
    // an ordinary inline aside. Only the latter has to expand below its row.
    if (position === 'fixed' || position === 'absolute' || panel.matches('aside') && position === 'sticky') return
    // An accordion may close an earlier sibling. That moves this whole row UP.
    // Inserting content before the row moves it DOWN, even after scrollIntoView.
    if (topInSurface(button) > top + 1) problems.add('disclosure pushed its trigger: ' + label)
    const after = button.compareDocumentPosition(panel) & Node.DOCUMENT_POSITION_FOLLOWING
    const reversed = topInSurface(panel) < topInSurface(button) + button.offsetHeight - 1
    // offsetTop ignores transforms. For a settled panel, also check the
    // rendered rectangles without counting a transient slide-in transition.
    const transformed = !panel.getAnimations().length &&
      panel.getBoundingClientRect().top < button.getBoundingClientRect().bottom - 1
    if (!after || reversed || transformed) {
      problems.add('disclosure must open below its trigger: ' + label)
    }
  }
  function endExpansion() {
    checkExpansion()
    opening = null
  }
  // Do not attribute a later edit, view resize or a new click to the previous
  // disclosure. A keyboard-activated button also dispatches a click.
  document.addEventListener('beforeinput', endExpansion, true)
  window.addEventListener('resize', () => { opening = null })
  document.addEventListener('click', event => {
    endExpansion()
    const button = event.target.closest('summary,[aria-expanded]')
    if (!button || button.matches('[aria-haspopup]:not([aria-haspopup=false]),[popovertarget]')) return
    const details = button.matches('summary') ? button.closest('details') : null
    if (details ? details.open : button.getAttribute('aria-expanded') !== 'false') return
    const label = button.getAttribute('aria-controls') || button.textContent.trim().slice(0, 48)
    opening = { button, details, label, top: topInSurface(button) }
    scheduleExpansionCheck()
  }, true)
  document.addEventListener('transitionend', scheduleExpansionCheck, true)
  document.addEventListener('animationend', scheduleExpansionCheck, true)

  const inspect = open => {
    if (open.size > 1) problems.add('stack')
    if (active && !open.has(active)) problems.add('lost original dialog')
  }
  const editor = 'dialog, .zw-editor'
  const openEditor = 'dialog[open], .zw-editor[data-editor-open]'
  const dialogs = node => [
    ...(node.matches(editor) ? [node] : []),
    ...node.querySelectorAll(editor),
  ]

  // Rewind from the final DOM. Each oldValue then describes the state just BEFORE a
  // change, even when a later change in the same batch undid it. Ignore details/popovers.
  function changes(records) {
    if (records.length) scheduleExpansionCheck()
    const open = new Set(document.querySelectorAll(openEditor))
    inspect(open)
    const previous = new Map()
    const detached = new Set()
    for (const record of records.reverse()) {
      if (record.type === 'attributes') {
        const node = record.target
        const attribute = node instanceof HTMLDialogElement ? 'open' : 'data-editor-open'
        if (record.attributeName !== attribute || !node.matches(editor)) continue
        const wasOpen = record.oldValue !== null
        previous.set(node, wasOpen)
        if (wasOpen && (node.isConnected || detached.has(node))) open.add(node)
        else open.delete(node)
      } else {
        for (const node of record.addedNodes) {
          if (node.nodeType !== Node.ELEMENT_NODE) continue
          for (const dialog of dialogs(node)) open.delete(dialog)
        }
        for (const node of record.removedNodes) {
          if (node.nodeType !== Node.ELEMENT_NODE) continue
          if (owner && node.contains(owner)) problems.add('lost original page')
          for (const dialog of dialogs(node)) {
            detached.add(dialog)
            if (previous.get(dialog) ?? dialog.matches(openEditor)) open.add(dialog)
          }
        }
      }
      inspect(open)
    }
  }

  const observer = new MutationObserver(changes)
  observer.observe(document, { subtree: true, childList: true, attributes: true,
    attributeOldValue: true, attributeFilter: ['open', 'data-editor-open', 'aria-expanded', 'hidden'] })
  const flush = () => {
    changes(observer.takeRecords())
    checkExpansion()
  }
  for (const method of ['showModal', 'show', 'close']) {
    const original = HTMLDialogElement.prototype[method]
    HTMLDialogElement.prototype[method] = function (...args) {
      const result = Reflect.apply(original, this, args)
      flush()
      return result
    }
  }
  window.navigation?.addEventListener('currententrychange', () => {
    if (active && location.href !== address) problems.add('address')
  })
  function checkFrame() {
    if (!active) return
    if (!active.checkVisibility({ visibilityProperty: true })) problems.add('hidden dialog')
    const focus = document.activeElement
    // A removed submit button can briefly leave focus on body while the next step loads.
    if (focus && focus !== document.body && !active.contains(focus)) problems.add('focus outside dialog')
    frame = requestAnimationFrame(checkFrame)
  }
  window.__taskTrace = {
    start(dialog) {
      flush()
      if (active || !dialog.matches(openEditor) || !dialog.isConnected) throw Error('Expected one live dialog')
      active = dialog
      address = location.href
      const main = document.querySelector('main')
      owner = main?.querySelector(':scope > :has(.page-head), :scope > .market-root') || main
      frame = requestAnimationFrame(checkFrame)
    },
    finish() {
      if (!active) return ['new document']
      cancelAnimationFrame(frame)
      flush()
      if (address !== location.href) problems.add('address')
      if (owner && !owner.isConnected) problems.add('lost original page')
      active = owner = address = null
      return [...problems]
    },
    issues() {
      flush()
      return [...problems]
    },
  }
})()
