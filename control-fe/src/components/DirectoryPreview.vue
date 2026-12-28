<script setup>
import { computed, ref, watch } from 'vue'
import PaginationBar from '../../../common-fe/src/components/PaginationBar.vue'
import { tr } from '../i18n/index.js'
import { ElAlert, ElInput, ElSegmented, ElTable, ElTableColumn, ElTag } from '../utils/ui.js'

const props = defineProps({ changes: { type: Array, required: true }, guarded: Boolean })
const category = ref('all')
const search = ref('')
const page = ref(1)
const size = 6
const kinds = computed(() => ({
  department: tr('部门'), person: tr('人员'), admin: tr('管理员'), grant: tr('授权来源'),
}))
const options = computed(() => [
  { value: 'all', label: tr('全部变动') },
  ...Object.entries(kinds.value).map(([value, label]) => ({ value, label })),
  { value: 'pending', label: tr('待核') },
])
const filtered = computed(() => {
  const term = search.value.trim().toLowerCase()
  return props.changes.filter(row => {
    if (category.value === 'pending' ? !row.review : category.value !== 'all' && category.value !== row.kind) return false
    return !term || [row.subject, row.department, row.before, row.after]
      .some(value => value?.toLowerCase().includes(term))
  })
})
watch([category, search], () => { page.value = 1 })
const visible = computed(() => filtered.value.slice((page.value - 1) * size, page.value * size))
const disabled = computed(() => props.changes.filter(row => row.action === 'disable').length)
const exits = computed(() => props.changes.filter(row => row.action === 'leave').length)

function result(row) {
  const department = row.kind === 'department'
  switch (row.action) {
    case 'create': return department ? tr('新增部门「{0}」', row.after) : tr('创建员工账号')
    case 'link': return department ? tr('关联已有部门「{0}」', row.after) : tr('关联已有账号')
    case 'retire': return department ? tr('移除目录映射，保留团队与账务') : tr('移除人员映射')
    case 'rename': return tr('部门更名，{0} → {1}', row.before, row.after)
    case 'move': return tr('上级部门变更，{0} → {1}', row.before || tr('根层级'), row.after || tr('根层级'))
    case 'scope': return tr('同步范围变更，{0} → {1}', row.before, row.after)
    case 'transfer': return tr('所属部门调整，{0} → {1}', row.before, row.after)
    case 'update': return tr('更新人员目录记录')
    case 'disable': return tr('停用整个账号，撤销全部会话与 Key')
    case 'operatorDisabled': return tr('同时停用后台管理员账号')
    case 'unavailable': return tr('账号停用，团队管理员权限不可用')
    case 'remove': return tr('撤销团队管理员权限')
    case 'keep': return tr('保留团队管理员权限')
    case 'join': return tr('加入团队')
    case 'grant': return tr('增加本目录授权')
    case 'retained': return tr('仅撤回本目录授权，保留其他来源')
    case 'leave': return tr('退出该团队，撤销该团队的 Key')
    case 'scopeAdded': return tr('新增通讯录可见范围')
    case 'scopeRemoved': return tr('移出通讯录授权基线')
    case 'scopeRetired': return tr('移除失联的部门范围')
    default: return tr('请重新预览并核对变动')
  }
}

function otherGrants(sources) {
  const labels = { manual: tr('手工授权'), import: tr('组织导入'), directory: tr('其他目录') }
  return tr('其他来源包括{0}', sources.map(key => labels[key]).join(' / '))
}
</script>

<template>
  <section class="directory-preview u-stack u-gap-3">
    <ElAlert :type="guarded ? 'warning' : 'info'" show-icon :closable="false">
      {{ guarded ? tr('整批已暂停，确认后将包含所有待核变动。') : tr('默认只同步已核实的变动，待核项暂时保留。') }}
      {{ tr('全部变动中，退出团队 {0} 项，停用整个账号 {1} 人。', exits, disabled) }}
    </ElAlert>
    <div class="impact-filters">
      <ElSegmented v-model="category" :options="options" :aria-label="tr('筛选同步变动')" />
      <ElInput v-model="search" clearable :placeholder="tr('搜索人员或部门标识')" :aria-label="tr('搜索人员或部门标识')" />
    </div>
    <div class="table-wrap">
      <ElTable class="zw-table" :data="visible" :empty-text="changes.length ? tr('没有匹配的变动') : tr('没有需要同步的变动')">
        <ElTableColumn :label="tr('类别')" width="136">
          <template #default="{ row }">{{ kinds[row.kind] }}</template>
        </ElTableColumn>
        <ElTableColumn :label="tr('对象 / 部门')" min-width="190">
          <template #default="{ row }">
            <div class="mono u-break-all">{{ row.subject }}</div>
            <div v-if="row.department" class="mono sub u-break-all">{{ row.department }}</div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('确认后的影响')" min-width="300">
          <template #default="{ row }">
            <div class="change-text">{{ result(row) }}</div>
            <div v-if="row.otherSources?.length" class="sub">{{ otherGrants(row.otherSources) }}</div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('同步范围')" width="120">
          <template #default="{ row }">
            <ElTag :type="row.review ? 'warning' : 'info'" size="small" effect="light">{{ row.review ? tr('待核') : tr('常规') }}</ElTag>
          </template>
        </ElTableColumn>
      </ElTable>
      <PaginationBar v-if="filtered.length > size" v-model:page="page" :total="filtered.length" :page-size="size" compact />
    </div>
  </section>
</template>

<style scoped>
.impact-filters { display: flex; gap: var(--space-3); flex-wrap: wrap; align-items: center; }
.impact-filters .el-input { flex: 1 1 190px; }
.change-text { overflow-wrap: anywhere; word-break: normal; }
</style>
