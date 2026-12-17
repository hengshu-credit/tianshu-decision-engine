<template>
  <div class="management-table-region price-grid">
    <div class="uiue-search-container uiue-filter-toolbar">
      <el-form
        inline
        :class="{ 'more-open': expanded, 'has-extra': expandable }"
        size="small"
        @submit.prevent="apply"
      >
        <slot name="filters" />
        <el-form-item
          :class="['search-field', { 'number-search': section === 'orders' || section === 'summary' }]"
          :label="searchLabel"
        >
          <el-input v-model="draft" :placeholder="hint" clearable style="width: 168px" @clear="apply" />
        </el-form-item>
        <el-form-item class="find-actions">
          <el-button type="primary" native-type="submit">查询</el-button>
          <el-button @click="reset">重置</el-button>
          <el-button v-if="expandable" class="more-filters" link type="primary" @click="expanded = !expanded">{{
            expanded ? '收起' : '更多筛选'
          }}</el-button>
        </el-form-item>
      </el-form>
      <div class="uiue-btn-bar">
        <div class="btn-right">
          <TableColumnSettings v-model="keys" :columns="list" :storage-key="'ts:billing-demo:v5:' + section" />
          <slot name="toolbar" />
        </div>
      </div>
    </div>

    <el-table
      class="management-table"
      border
      scrollbar-always-on
      :data="pageRows"
      empty-text="暂无匹配记录"
      :row-key="rowKey"
    >
      <el-table-column
        v-for="c in visible"
        :key="c.key"
        :label="c.label"
        :min-width="c.width"
        :align="c.align"
        :fixed="c.fixed"
        :class-name="
          c.key === 'actions' ? 'table-operation-column' : c.key === 'prices' ? 'plan-prices' : 'single-cell'
        "
        :show-overflow-tooltip="c.key !== 'actions' && c.key !== 'prices'"
      >
        <template #default="{ row }">
          <slot :name="c.key" :row="row">{{ row[c.key] ?? '—' }}</slot>
        </template>
      </el-table-column>
    </el-table>
    <div class="grid-footer">
      <el-pagination
        size="small"
        v-model:current-page="page"
        v-model:page-size="size"
        :total="filtered.length"
        :page-sizes="[10, 20, 50]"
        layout="total, sizes, prev, pager, next"
        :pager-count="5"
      />
      <slot name="summary" :rows="filtered" />
    </div>
  </div>
</template>
<script setup>
import { computed, ref, watch } from 'vue'
import TableColumnSettings from '@/components/common/TableColumnSettings.vue'
const props = defineProps({
  section: String,
  expandFilters: Boolean,
  rows: Array,
  columns: Array,
  expandable: Boolean,
  hint: String,
  searchLabel: String,
  rowKey: { type: [String, Function], default: 'id' },
})
const emit = defineEmits(['reset'])
const secondary = ['trace', 'ruleVersion', 'authType', 'policyName', 'policyCode', 'source']
const extraColumns = {
  pricing: [...secondary, 'condition', 'itemName', 'itemCode'],
  orders: [...secondary, 'billNo', 'requestNo'],
}
const keys = ref(props.columns.map((c) => c[0]).filter((k) => !extraColumns[props.section]?.includes(k)))
const list = computed(() =>
  props.columns.map(([key, label, width, align]) => ({
    key,
    label,
    width,
    align,
    required: key === 'actions' || key === 'scopeName',
    fixed:
      key === 'scopeName'
        ? 'left'
        : key === 'actions' ||
            (props.section === 'pricing' && ['next', 'status'].includes(key)) ||
            (props.section === 'orders' && ['charge', 'status'].includes(key)) ||
            (props.section === 'summary' && key === 'charge')
          ? 'right'
          : undefined,
  }))
)
const visible = computed(() =>
  keys.value ? keys.value.map((k) => list.value.find((c) => c.key === k)).filter(Boolean) : list.value
)
const expanded = ref(props.expandFilters)
const query = defineModel('query', { type: String, default: '' })
const draft = ref(query.value)
watch(query, (value) => {
  draft.value = value
  page.value = 1
})
const searchValue = computed(() => query.value.toLowerCase())
const page = ref(1)
const size = ref(10)
const filtered = computed(() =>
  props.rows.filter((r) => !query.value || r.search.toLowerCase().includes(searchValue.value))
)
const pageRows = computed(() => filtered.value.slice((page.value - 1) * size.value, page.value * size.value))
watch(
  () => props.rows,
  () => {
    page.value = 1
  }
)
function apply() {
  query.value = draft.value.trim()
  page.value = 1
}
function reset() {
  draft.value = ''
  apply()
  emit('reset')
}
</script>
