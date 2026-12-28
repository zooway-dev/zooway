// Subpath imports avoid loading unused Element Plus components during Vite SSR tests.
import { cloneVNode, defineComponent, getCurrentInstance, h, mergeProps, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElAlert as BaseElAlert } from 'element-plus/es/components/alert/index.mjs'
import { ElButton } from 'element-plus/es/components/button/index.mjs'
import { ElCheckbox, ElCheckboxGroup } from 'element-plus/es/components/checkbox/index.mjs'
import { ElCollapse, ElCollapseItem } from 'element-plus/es/components/collapse/index.mjs'
import { ElDatePicker as BaseElDatePicker } from 'element-plus/es/components/date-picker/index.mjs'
import { ElDialog } from 'element-plus/es/components/dialog/index.mjs'
import { ElDrawer } from 'element-plus/es/components/drawer/index.mjs'
import { ElPagination } from 'element-plus/es/components/pagination/index.mjs'
import { ElPopconfirm as BaseElPopconfirm } from 'element-plus/es/components/popconfirm/index.mjs'
import { ElOption, ElSelect as BaseElSelect } from 'element-plus/es/components/select/index.mjs'
import { ElTable as BaseElTable, ElTableColumn } from 'element-plus/es/components/table/index.mjs'
import { ElTooltip as BaseElTooltip } from 'element-plus/es/components/tooltip/index.mjs'

export { ElConfigProvider } from 'element-plus/es/components/config-provider/index.mjs'
export { ElInput } from 'element-plus/es/components/input/index.mjs'
export { ElSegmented } from 'element-plus/es/components/segmented/index.mjs'
export { ElSlider } from 'element-plus/es/components/slider/index.mjs'
export { ElSwitch } from 'element-plus/es/components/switch/index.mjs'
export { ElTag } from 'element-plus/es/components/tag/index.mjs'
export { ElButton, ElCheckbox, ElCheckboxGroup, ElCollapse, ElCollapseItem, ElDialog, ElDrawer, ElOption, ElPagination, ElTableColumn }
export { default as elEn } from 'element-plus/es/locale/lang/en.mjs'
export { default as elZhCn } from 'element-plus/es/locale/lang/zh-cn.mjs'

// Stable options reference when callers do not pass custom popperOptions.
const FIXED_DIALOG_POPPER = { strategy: 'fixed' }
// An input near mid-screen can leave less than one calendar panel above
// *and* below it. Slide the panel within the viewport after Popper flips.
const DATE_POPPER = {
  modifiers: [{ name: 'preventOverflow', options: { altAxis: true, tether: false, padding: 6 } }],
}

function findEnclosingDialog(instance, inner) {
  for (const node of [inner?.value?.$el, instance?.vnode?.el]) {
    if (!node) continue
    const el = node.nodeType === 1 ? node : node.parentElement
    const dialog = el?.closest?.('[popover]') || el?.closest?.('dialog, .el-dialog, .el-drawer')
    if (dialog) return dialog
  }
  return null
}

function useDialogTarget(inner) {
  const target = ref(null)
  const instance = getCurrentInstance()
  onMounted(() => {
    const dialog = findEnclosingDialog(instance, inner)
    if (!dialog) return
    // A dialog step may unmount all its poppers while Vue replaces the step.
    // Keep Teleport anchors inside one stable child so none can become the
    // disappearing insertion point for the next step in this same dialog.
    let host = dialog.querySelector(':scope > [data-dialog-poppers]')
    if (!host) {
      host = dialog.ownerDocument.createElement('div')
      host.dataset.dialogPoppers = ''
      dialog.append(host)
    }
    target.value = host
  })
  return target
}

// Keep poppers inside the editor's focus trap but outside its scrolling body.
// CommonPicker always teleports, so disabling teleport alone cannot do this.
function withDialogPopper(attrs, dialogTarget, includeStrategy = false) {
  const explicitTarget = attrs.appendTo ?? attrs['append-to']
  if (dialogTarget && !explicitTarget) {
    const {
      teleported: _ignoredTeleported,
      'popper-options': kebabOptions,
      popperOptions: camelOptions,
      ...rest
    } = attrs
    const custom = camelOptions ?? kebabOptions
    const next = {
      ...rest,
      teleported: true,
      appendTo: dialogTarget,
      popperOptions: custom ? { strategy: 'fixed', ...custom } : FIXED_DIALOG_POPPER,
    }
    if (includeStrategy) next.strategy = 'fixed'
    return next
  }
  if (attrs.teleported !== false) return attrs
  const { 'popper-options': kebabOptions, popperOptions: camelOptions, ...rest } = attrs
  const custom = camelOptions ?? kebabOptions
  return {
    ...rest,
    popperOptions: custom ? { strategy: 'fixed', ...custom } : FIXED_DIALOG_POPPER,
  }
}

// Element Plus clears the search *or* closes the menu on Esc. Collapsing the
// expanded ref also resets the filter, preserving focus and the selected value.
// A closed select in a native dialog must allow the browser's cancel action.
function selectKeydown(select, event) {
  if (!select || event.isComposing || !event.target?.matches?.('.el-select__input')) return
  // EP 2.14.10 can reset the hover index after a paste into an empty
  // list. Re-highlight only its unique created item. EP handles Enter,
  // validation and change as usual. Never infer an existing selection.
  if (event.key === 'Enter' && select.expanded && select.allowCreate && select.filterable
    && select.defaultFirstOption && !select.multiple && !select.selectDisabled && select.showNewOption
    && select.filteredOptionsCount === 1 && !select.hoverOption?.visible && event.target.value) {
    const index = select.optionsArray.findIndex(item =>
      item.created && item.visible && !item.isDisabled && item.value === event.target.value)
    if (index >= 0) select.states.hoveringIndex = index
  }
  if (event.key !== 'Escape') return
  if (select.expanded) {
    event.stopPropagation()
    event.preventDefault()
    select.expanded = false
  } else if (event.target.closest('dialog')) {
    event.stopPropagation()
  }
}

// Drawers listen in capture because a closed Element Plus select consumes Esc.
export function dismissDrawer(event) {
  if (event.isComposing || event.defaultPrevented || event.repeat) return false
  if (event.target?.closest?.('[aria-expanded="true"][role="combobox"], [popover]:popover-open')) return false
  event.preventDefault()
  event.stopPropagation()
  return true
}

function forwardExposed(innerRef) {
  return new Proxy({}, {
    get(_, key) {
      if (typeof key === 'symbol' || String(key).startsWith('__v_')) return undefined
      const target = innerRef.value
      const value = target?.[key]
      return typeof value === 'function' ? value.bind(target) : value
    },
    has(_, key) {
      if (typeof key === 'symbol' || String(key).startsWith('__v_')) return false
      return innerRef.value != null && key in innerRef.value
    },
  })
}

// Element Plus 2.14.10 ElAlert.hasDesc runs flattedChildren(slots.default()) when description is empty,
// which invokes functional components (e.g. lucide-vue-next icons) without args and throws.
// Supplying a non-empty fallback description when a default slot is present short-circuits flattedChildren
// while Vue still renders the caller's default slot content.
export const ElAlert = defineComponent({
  name: 'ElAlert',
  inheritAttrs: false,
  setup(_, { attrs, slots }) {
    return () => {
      const next = slots.default && !attrs.description ? { description: ' ', ...attrs } : attrs
      return h(BaseElAlert, next, slots)
    }
  },
})

export const ElSelect = defineComponent({
  name: 'ElSelect',
  inheritAttrs: false,
  setup(_, { attrs, slots, expose }) {
    const inner = ref(null)
    const dialog = useDialogTarget(inner)
    expose(forwardExposed(inner))
    return () => h(
      BaseElSelect,
      mergeProps({ ref: inner, onKeydownCapture: event => selectKeydown(inner.value, event) }, withDialogPopper(attrs, dialog.value)),
      slots,
    )
  },
})

export const ElDatePicker = defineComponent({
  name: 'ElDatePicker',
  inheritAttrs: false,
  setup(_, { attrs, slots, expose }) {
    const inner = ref(null)
    const dialog = useDialogTarget(inner)
    expose(forwardExposed(inner))
    return () => h(
      BaseElDatePicker,
      { ...withDialogPopper({ popperOptions: DATE_POPPER, ...attrs }, dialog.value, true), ref: inner },
      slots,
    )
  },
})

// The reference can be inside a scrolled table or editor. Keep the confirmation
// with that editor and let Escape dismiss only the visible confirmation.
export const ElPopconfirm = defineComponent({
  name: 'ElPopconfirm',
  inheritAttrs: false,
  setup(_, { attrs, slots, expose }) {
    const inner = ref(null)
    const dialog = useDialogTarget(inner)
    const placement = ref('left')
    let trigger
    function escape(event) {
      if (event.key !== 'Escape' || event.isComposing || event.defaultPrevented) return
      event.preventDefault()
      event.stopPropagation()
      inner.value?.hide()
      trigger?.focus({ preventScroll: true })
    }
    function listen() {
      trigger = document.activeElement
      const cell = trigger?.closest('td')
      // A left-facing box can cover the header or an earlier action in the same cell.
      placement.value = cell && (cell.parentElement.sectionRowIndex === 0 || cell.querySelector('button') !== trigger)
        ? 'bottom-end' : 'left'
      document.addEventListener('keydown', escape, true)
    }
    function stop() {
      document.removeEventListener('keydown', escape, true)
    }
    onBeforeUnmount(stop)
    expose(forwardExposed(inner))
    return () => h(BaseElPopconfirm, mergeProps({
      ref: inner,
      width: 288,
      placement: placement.value,
      confirmButtonType: 'danger',
      onBeforeShow: listen,
      onBeforeHide: stop,
    }, withDialogPopper(attrs, dialog.value, true)), slots)
  },
})

// A review row immediately follows its parent and spans the same columns.
export function withDetailRows(rows, keyOf, showDetail) {
  return rows.flatMap(item => {
    const row = { item, key: keyOf(item) }
    return showDetail(item) ? [row, { item, key: 'detail:' + row.key, detail: true }] : [row]
  })
}

export function detailRowSpan(count) {
  return ({ row, columnIndex }) => {
    if (row.detail) return columnIndex === 0 ? [1, count] : [0, 0]
    return [1, 1]
  }
}

function collectTableColumns(vnodes, out = []) {
  for (const node of vnodes || []) {
    if (!node || typeof node !== 'object') continue
    if (Array.isArray(node)) {
      collectTableColumns(node, out)
    } else if (node.type === ElTableColumn) {
      out.push(node)
    } else if (Array.isArray(node.children)) {
      collectTableColumns(node.children, out)
    }
  }
  return out
}

function serverCell(col, row, $index, columnIndex, spanMethod) {
  const column = col.props || {}
  const span = spanMethod?.({ row, column, rowIndex: $index, columnIndex })
  const [rowspan, colspan] = Array.isArray(span) ? span : [span?.rowspan, span?.colspan]
  if (rowspan === 0 || colspan === 0) return null
  const content = col.children?.default?.({ row, column, $index })
    ?? (column.prop ? String(row?.[column.prop] ?? '') : '')
  return h('td', { rowspan, colspan }, content)
}

// Element Plus 2.14 measures both the table and its inner wrapper. Writing column
// widths in that observer can rewrap rows and resize the same two boxes mid-delivery.
// Batch just this table's width writes before the next paint; keep the native observers.
function useTableColumnFrame(inner) {
  let frame = null
  let layout
  let update
  onMounted(() => {
    layout = inner.value?.layout
    if (!layout) return
    update = layout.updateColumnsWidth
    layout.updateColumnsWidth = () => {
      if (frame !== null) return
      frame = requestAnimationFrame(() => {
        frame = null
        update.call(layout)
      })
    }
  })
  onBeforeUnmount(() => {
    if (frame !== null) cancelAnimationFrame(frame)
    if (layout) layout.updateColumnsWidth = update
  })
}

// Element Plus ElTableColumn registers inside onMounted(), leaving renderToString() bodies empty.
// Use official BaseElTable in browsers and render semantic column slots on the server for SSR tests.
export const ElTable = defineComponent({
  name: 'ElTable',
  inheritAttrs: false,
  setup(_, { attrs, slots, expose }) {
    const inner = ref(null)
    useTableColumnFrame(inner)
    expose(forwardExposed(inner))
    return () => {
      if (!import.meta.env?.SSR && typeof document !== 'undefined' && typeof document.createElement === 'function') {
        return h(BaseElTable, mergeProps({ ref: inner }, attrs), slots)
      }
      const columns = collectTableColumns(slots.default?.() || [])
      const rows = Array.isArray(attrs.data) ? attrs.data : []
      const emptyText = !rows.length && (slots.empty?.() ?? attrs.emptyText ?? attrs['empty-text'])
      const spanMethod = attrs.spanMethod ?? attrs['span-method']
      return h('div', { class: ['el-table', attrs.class] }, [
        h('table', { class: 'el-table__body' }, [
          h('thead', [
            h('tr', columns.map(col => {
              const headerSlot = col.children && typeof col.children === 'object' ? col.children.header : null
              return h('th', typeof headerSlot === 'function' ? headerSlot({ column: col.props || {} }) : (col.props?.label || ''))
            })),
          ]),
          h('tbody', rows.length
            ? rows.map((row, index) => h('tr', columns.map((col, i) => serverCell(col, row, index, i, spanMethod))))
            : emptyText ? [h('tr', [h('td', { colspan: Math.max(1, columns.length) }, emptyText)])] : []),
        ]),
      ])
    }
  },
})

export const ElTooltip = defineComponent({
  name: 'ElTooltip',
  inheritAttrs: false,
  setup(_, { attrs, slots, expose }) {
    const inner = ref(null)
    const dialog = useDialogTarget(inner)
    expose(forwardExposed(inner))
    // A focused trigger can sit inside another overlay. Only consume Escape
    // while its tooltip is open so a second press reaches the editor.
    let visible = false
    function dismiss(event) {
      if (event.key !== 'Escape' || !visible || event.isComposing || event.defaultPrevented) return
      event.stopPropagation()
      event.preventDefault()
      if (!event.repeat) inner.value?.hide()
    }
    const visibility = {
      onBeforeShow() { visible = true },
      onBeforeHide() { visible = false },
    }
    return () => {
      const defaults = {
        showAfter: attrs.showAfter ?? attrs['show-after'] ?? 120,
        placement: attrs.placement ?? 'top',
      }
      const tipText = !attrs.disabled && typeof attrs.content === 'string' && attrs.content ? attrs.content : null
      const keyboard = attrs.trigger === 'focus' || (Array.isArray(attrs.trigger) && attrs.trigger.includes('focus'))
      const wrappedSlots = (tipText || keyboard) && slots.default
        ? {
            ...slots,
            default: () => {
              const nodes = slots.default()
              if (Array.isArray(nodes) && nodes.length === 1 && nodes[0] && typeof nodes[0] === 'object') {
                const triggerAttrs = { 'data-el-tooltip': tipText }
                if (keyboard) triggerAttrs.onKeydownCapture = dismiss
                return [cloneVNode(nodes[0], triggerAttrs)]
              }
              return nodes
            },
          }
        : slots
      return h(
        BaseElTooltip,
        mergeProps(defaults, withDialogPopper(attrs, dialog.value, true), keyboard ? visibility : {}, { ref: inner }),
        wrappedSlots,
      )
    }
  },
})

// Single-panel Element Plus Collapse wrapper replacing native <details>/<summary>.
// Preserves official Element Plus collapse layout, padding, chevron and transitions.
export const ElDisclosure = defineComponent({
  name: 'ElDisclosure',
  inheritAttrs: false,
  props: {
    title: { type: String, default: '' },
    open: { type: Boolean, default: false },
    disabled: Boolean,
  },
  emits: ['update:open', 'toggle'],
  setup(props, { attrs, slots, emit }) {
    const active = ref(props.open ? ['panel'] : [])
    watch(() => props.open, value => {
      const next = value ? ['panel'] : []
      if (active.value.length !== next.length) active.value = next
    })
    function onChange(next) {
      const isOpen = Array.isArray(next) ? next.includes('panel') : next === 'panel'
      active.value = isOpen ? ['panel'] : []
      emit('update:open', isOpen)
      emit('toggle', isOpen)
    }
    return () => {
      const isOpen = active.value.includes('panel')
      return h(
        ElCollapse,
        mergeProps(
          {
            class: 'zw-collapse',
            'data-open': isOpen ? 'true' : undefined,
            modelValue: active.value,
            'onUpdate:modelValue': onChange,
          },
          attrs,
        ),
        () => h(
          ElCollapseItem,
          { name: 'panel', title: props.title, disabled: props.disabled },
          {
            ...(slots.title ? { title: slots.title } : {}),
            default: () => slots.default?.(),
          },
        ),
      )
    }
  },
})
