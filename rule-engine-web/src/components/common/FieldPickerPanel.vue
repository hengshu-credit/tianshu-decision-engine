<template>
  <section v-show="visible" ref="panel" class="fp-panel" :class="{ 'fp-panel--compact': width < 680, 'fp-panel--narrow': width < 520, 'fp-panel--editor': editorMode, 'fp-panel--embedded': embedded }" :role="embedded ? 'complementary' : 'dialog'" :aria-label="embedded ? '天枢决策引擎内容选择器' : '内容选择器'" :style="[embedded ? {} : { width: width + 'px', height: height + 'px' }, tableStyle]">
    <header v-if="!hideHeader" class="fp-header" @pointerdown="startMotion($event, 'move')">
      <strong>{{ embedded ? '天枢决策引擎内容选择器' : editorMode ? ({ LITERAL: '调整阈值', PATH: '写入路径', EXPRESSION: '组合表达式' })[editorKind] : '内容选择器' }}</strong>
      <div v-if="editorMode || manualKinds.length || expression" class="fp-actions" role="toolbar" aria-label="配置面板" @pointerdown.stop>
        <button v-if="editorMode" type="button" @click="$emit('back')">返回内容</button>
        <button v-if="manualKinds.includes('LITERAL')" type="button" :aria-pressed="editorMode && editorKind === 'LITERAL'" @click="$emit('manual', 'LITERAL')">输入阈值</button>
        <button v-if="manualKinds.includes('PATH')" type="button" :aria-pressed="editorMode && editorKind === 'PATH'" @click="$emit('manual', 'PATH')">写入路径</button>
        <button v-if="expression" type="button" :aria-pressed="editorMode && editorKind === 'EXPRESSION'" title="在当前面板中配置组合表达式" @click="$emit('expression')">ƒx 组合表达式</button>
      </div>
      <button type="button" :aria-label="embedded ? '收起内容选择器' : '关闭内容选择器'" @pointerdown.stop @click="$emit('close')">{{ embedded ? '‹' : '×' }}</button>
    </header>
    <div v-if="editorMode && editorKind === 'EXPRESSION'" class="fp-editor-tools"><slot name="editor-actions" /></div>
    <div v-show="editorMode" class="fp-editor"><slot name="editor" /></div>
    <div v-show="!editorMode" class="fp-body">
      <nav class="fp-categories" aria-label="内容分类" :style="{ width: categoryWidth + 'px' }">
        <div class="fp-category-list">
          <div v-for="entry in categories" :key="entry.key" class="fp-category-group" :data-category="entry.key">
            <div class="fp-category-line" :class="{ 'is-current': category === entry.key }">
              <button type="button" class="fp-category-choice" :class="{ active: category === entry.key && !selectedGroup }" :aria-pressed="category === entry.key && !selectedGroup" :title="entry.label" @click="changeCategory(entry.key)">
                <app-icon :name="entry.icon" class="fp-category-icon" aria-hidden="true" />
                <span>{{ entry.label }}</span><small title="一级内容数量，不累加子字段">{{ entry.count }}</small>
              </button>
              <button v-if="groupsFor(entry.key).length" type="button" class="fp-category-toggle" :aria-expanded="expandedCategory === entry.key" :aria-controls="expandedCategory === entry.key ? fieldId + '-' + entry.key : undefined" :aria-label="(expandedCategory === entry.key ? '收起' : '展开') + entry.label + '类型'" @click="toggleCategoryTypes(entry.key)">
                <app-icon name="ArrowRight" aria-hidden="true" />
              </button>
            </div>
            <div v-if="expandedCategory === entry.key && category === entry.key" :id="fieldId + '-' + entry.key" class="fp-subcategories">
              <button v-for="group in groupsFor(entry.key)" :key="group.key" type="button" class="fp-subcategory" :class="{ active: selectedGroup === group.key }" :aria-pressed="selectedGroup === group.key" :aria-label="`${entry.label}：${group.label}`" :title="group.label" @click="selectGroup(group)"><span>{{ group.label }}</span></button>
            </div>
          </div>
        </div>
      <div class="fp-sidebar-hint">单击预览，双击或按 Enter 直接选用</div>
      </nav>
      <div class="fp-category-resizer" role="separator" aria-label="调整分类栏宽度" aria-orientation="vertical" :aria-valuenow="categoryWidth" :aria-valuemin="96" :aria-valuemax="maxCategoryWidth" tabindex="0" @pointerdown.prevent.stop="startMotion($event, 'categories')" @keydown.left.prevent="setCategoryWidth(categoryWidth - 16)" @keydown.right.prevent="setCategoryWidth(categoryWidth + 16)" @dblclick="resetCategoryWidth"><span /></div>
      <main class="fp-main">
        <div class="fp-search"><el-input :model-value="query" size="small" clearable aria-label="搜索内容名称或编码" placeholder="搜索内容名称或编码" @update:model-value="search" /><button v-if="activeFilters.length" type="button" @click="clearColumnFilters">清除列筛选</button></div>
        <div v-if="selectedOutsideSearch" class="fp-located"><span>当前已选（不在搜索结果中）</span><button type="button" @click="preview = selectedNode">{{ selectedNode.name }}</button></div>
        <div ref="viewport" class="fp-viewport" role="treegrid" aria-label="可选内容" :aria-rowcount="rows.length + 1" @scroll="scrollTop = $event.target.scrollTop">
          <div ref="columnHeaders" class="fp-columns" role="row">
            <span v-for="column in columns" :key="column.key" :data-column-key="column.key" role="columnheader" :aria-label="column.label">
              <button type="button" class="fp-filter-trigger" :class="{ 'is-filtered': columnFilters[column.key] }"
                :aria-label="filterLabel(column)" :title="filterLabel(column)" aria-haspopup="dialog"
                :aria-expanded="menuColumn?.key === column.key" :aria-controls="menuColumn?.key === column.key ? fieldId + '-filter' : undefined"
                @click="toggleColumnMenu(column, $event.currentTarget)"><span>{{ column.label }}</span></button>
              <span class="fp-column-resizer" role="separator" :aria-label="`调整${column.label}列宽`" aria-orientation="vertical" :aria-valuemin="column.min" :aria-valuenow="Math.round(columnWidths[column.key])" :aria-valuemax="Math.round(columnWidths[column.key] + columnResizeCapacity(column.key))" tabindex="0" title="拖拽或方向键调整列宽；双击恢复默认" @pointerdown.prevent.stop="startColumnResize($event, column.key)" @keydown.left.prevent="adjustColumnWidth(column.key, -16)" @keydown.right.prevent="adjustColumnWidth(column.key, 16)" @dblclick.stop="resetColumnWidths" />
            </span>
          </div>
          <div class="fp-sticky">
            <field-picker-row v-for="node in stickyParents" :key="node.key" :node="node" :depth="ancestors(node).length" :selected="node.key === selectedKey" :expanded="true" @preview="inspect(node, $event)" @confirm="confirm(node)">
              <template #version><slot name="version" :item="node.item" :active="preview?.key === node.key"><span class="fp-no-version">{{ versionLabel(node) }}</span></slot></template>
            </field-picker-row>
          </div>
          <div :style="{ height: virtualStart * rowHeight + 'px' }" />
          <field-picker-row v-for="row in windowRows" :key="row.node.key" :node="row.node" :depth="row.depth" :selected="row.node.key === selectedKey" :expanded="expanded.has(row.node.key) || !!query || !!activeFilters.length" @preview="inspect(row.node, $event)" @confirm="confirm(row.node)">
            <template #version><slot name="version" :item="row.node.item" :active="preview?.key === row.node.key"><span class="fp-no-version" :title="versionLabel(row.node) === '—' ? '该字段没有独立的版本绑定' : '跟随当前目录版本'">{{ versionLabel(row.node) }}</span></slot></template>
          </field-picker-row>
          <div :style="{ height: Math.max(0, pageRows.length - virtualEnd) * rowHeight + 'px' }" />
          <div v-if="!rows.length" class="fp-empty"><template v-if="loading">正在加载字段…</template><template v-else-if="activeFilters.length">没有符合筛选条件的内容</template><slot v-else name="empty">没有符合条件的字段</slot></div>
        </div>
        <div class="fp-preview-bar">
        <el-tooltip
          v-if="previewText"
          :content="previewText"
          placement="top"
          :show-after="120"
          popper-class="field-picker-preview-tooltip"
        >
          <div class="fp-preview">{{ previewText }}</div>
        </el-tooltip>
        <div v-else class="fp-preview">选择内容可查看完整名称、编码和数据类型</div>
        <button type="button" class="fp-use" :disabled="!confirmablePreview" @click="confirm(confirmablePreview)">选用此项</button>
        </div>
        <footer class="fp-pagination">
          <span>共 {{ rows.length }} 项</span>
          <label>每页 <select :id="fieldId + '-page-size'" :value="pageSize" aria-label="每页字段数" @change="changePageSize(Number($event.target.value))"><option v-for="size in pageSizes" :key="size" :value="size">{{ size }} 条</option></select></label>
          <button type="button" aria-label="上一页" :disabled="page === 1" @click="setPage(page - 1)">‹</button>
          <label><input :id="fieldId + '-page'" :value="page" type="number" min="1" :max="pageCount" aria-label="页码" @change="setPage(Number($event.target.value))" /> / {{ pageCount }}</label>
          <button type="button" aria-label="下一页" :disabled="page === pageCount" @click="setPage(page + 1)">›</button>
        </footer>
      </main>
    </div>
    <field-picker-column-menu v-if="menuColumn" :id="fieldId + '-filter'" :key="menuColumn.key" :anchor="menuAnchor"
      :label="menuColumn.label" :choices="columnChoices" :applied="columnFilters[menuColumn.key]"
      @apply="applyColumnFilter" @close="closeColumnMenu" />
    <span v-if="!embedded" class="fp-resize" role="separator" aria-label="调整内容选择器大小" @pointerdown.prevent.stop="startMotion($event, 'resize')" />
  </section>
</template>

<script>
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { markRaw, useId } from 'vue'
import FieldPickerRow from './FieldPickerRow.vue'
import { pickerVersionLabel } from '@/utils/resourceVersion'
import FieldPickerColumnMenu from './FieldPickerColumnMenu.vue'
import { fieldPickerRowColumns } from '@/utils/fieldPickerRowColumns'
import AppIcon from './AppIcon.vue'
import { buildFieldTree, filterFieldTree, fieldAncestors, fieldCategoryGroups, FIELD_PAGE_SIZES, FIELD_ROW_HEIGHT, visibleFieldRows } from '@/utils/fieldPicker'
import { FIELD_PICKER_COLUMNS, fitFieldColumnWidths, resizeFieldColumnWidths, normalizeFieldPageSize, normalizeFieldCategoryWidth, preferredFieldCategoryWidth, setPreferredFieldCategoryWidth, preferredFieldColumnWidths, setPreferredFieldColumnWidths } from '@/utils/fieldPickerPreferences'
import { filterFieldTreeByTags } from '@/utils/fieldPickerPolicy'
import { fieldPickerDetails } from '@/utils/fieldPickerDetails'
import { canViewPickerItem, recordPickerActivity } from '@/security/pickerAccess'
import { API_PICKER_CATEGORIES } from '@/utils/pickerCategories'

const categoryMeta = {
  ...Object.fromEntries(API_PICKER_CATEGORIES.map(item => [item.key, [item.label, item.icon]])),
  selected: ['已选内容', 'CircleCheck'], recent: ['最近使用', 'Clock'], all: ['全部内容', 'Grid'],
  standalone: ['变量', 'SetUp'], constant: ['常量', 'PriceTag'], object: ['数据对象', 'Collection'],
  model: ['模型', 'Cpu'], function: ['函数 / 方法', 'Operation'], operator: ['操作符', 'Switch'],
  external: ['外数 API', 'Connection'], rule: ['规则', 'Share'], mock: ['MOCK 规则', 'MagicStick'],
  list: ['名单', 'Tickets'], database: ['数据库', 'Coin'], sftp: ['SFTP', 'FolderOpened'],
}
export default {
  name: 'FieldPickerPanel',
  setup() { return { fieldId: useId() } },
  components: { FieldPickerRow, FieldPickerColumnMenu, AppIcon },
  props: {
    embedded: Boolean, hideHeader: Boolean,
    columnLabels: { type: Object, default: null },
    items: { type: Array, default: () => [] }, selectedKey: { type: String, default: '' },
    selectedKeys: { type: Array, default: () => [] }, recentKeys: { type: Array, default: () => [] },
    query: { type: String, default: '' }, category: { type: String, default: 'all' },
    width: { type: Number, default: 780 }, height: { type: Number, default: 500 },
    initialPageSize: { type: Number, default: DEFAULT_TABLE_PAGE_SIZE }, loading: Boolean, visible: Boolean,
    manualKinds: { type: Array, default: () => [] }, expression: Boolean, editorMode: Boolean, editorKind: { type: String, default: 'EXPRESSION' },
    expectedType: { type: String, default: '' },
    visibleTags: { type: [Array, Object], default: null },
    selectableTags: { type: [Array, Object], default: null },
  },
  emits: ['category', 'search', 'select', 'manual', 'expression', 'close', 'back', 'move', 'resize', 'page-size'],
  data() { return {
    columnFilters: {}, menuColumn: null, menuAnchor: null,
    expanded: new Set(), expandedCategory: '', selectedGroup: '', page: 1, pageSize: normalizeFieldPageSize(this.initialPageSize), scrollTop: 0, viewportHeight: 300, viewportWidth: 0, panelClientWidth: this.width, layoutObserver: null, preview: null, motion: null, locatePending: true, rowHeight: FIELD_ROW_HEIGHT, lastConfirmKey: '', lastConfirmAt: 0,
  } },
  computed: {
    columns() { return this.columnLabels ? FIELD_PICKER_COLUMNS.map(column => ({ ...column, label: this.columnLabels[column.key] || column.label })) : FIELD_PICKER_COLUMNS },
    columnWidths() { return fitFieldColumnWidths(preferredFieldColumnWidths.value, this.viewportWidth ? this.viewportWidth - 16 : 0) },
    tableStyle() {
      // 让浏览器直接填满当前容器，不等待 ResizeObserver 回填上一帧的像素宽度。
      const weights = preferredFieldColumnWidths.value
      return { '--fp-table-columns': this.columns.map(column => `minmax(${column.min}px, ${weights?.[column.key] || column.width}fr)`).join(' '), '--fp-table-min-width': this.columns.reduce((sum, column) => sum + column.min, 16) + 'px' }
    },
    maxCategoryWidth() { return Math.max(96, Math.min(320, this.panelClientWidth - 216)) },
    categoryWidth() { return Math.min(preferredFieldCategoryWidth.value, this.maxCategoryWidth) },
    pageSizes() { return [...new Set([...FIELD_PAGE_SIZES, this.pageSize])].sort((a, b) => a - b) },
    tree() { return markRaw(filterFieldTreeByTags(filterFieldTree(buildFieldTree(this.items.filter(canViewPickerItem)), this.expectedType), this.visibleTags, this.selectableTags)) },
    categoryGroups() { return fieldCategoryGroups(this.tree) },
    categories() {
      const countRoots = keys => new Set(keys.map(key => this.tree.nodes.get(key)).filter(Boolean)
        .map(node => (fieldAncestors(node)[0] || node).key)).size
      const counts = new Map([['all', this.tree.roots.length], ['selected', countRoots(this.availableSelected)], ['recent', countRoots(this.availableRecent)]])
      this.tree.roots.forEach(node => counts.set(node.category, (counts.get(node.category) || 0) + 1))
      const persistentCategories = new Set(['recent', 'selected'])
      return Object.entries(categoryMeta)
        .filter(([key]) => persistentCategories.has(key) || (counts.get(key) || 0) > 0)
        .map(([key, [label, icon]]) => ({ key, label, icon, count: counts.get(key) || 0 }))
    },
    availableSelected() { return [...new Set([this.selectedKey, ...this.selectedKeys])].filter(key => this.tree.nodes.get(key)?.selectable) },
    availableRecent() { return this.recentKeys.filter(key => this.tree.nodes.get(key)?.selectable) },
    activeFilters() { return Object.entries(this.columnFilters) },
    allScopeRows() { return this.rowsInScope(true) },
    columnIndex() {
      const index = new Map()
      for (const { node, contextOnly } of this.allScopeRows) {
        if (contextOnly) continue
        const columns = fieldPickerRowColumns(node)
        const values = Object.fromEntries(columns.map(cell => {
          const value = cell.key === 'version' && !cell.override ? this.versionLabel(node) : cell.text
          return [cell.key, String(value)]
        }))
        index.set(node.key, values)
      }
      return index
    },
    columnChoices() {
      if (!this.menuColumn) return []
      const key = this.menuColumn.key
      const otherFilters = this.activeFilters.filter(([column]) => column !== key)
      const choices = new Set()
      for (const values of this.columnIndex.values()) {
        if (this.matchesFilters(values, otherFilters)) choices.add(values[key])
      }
      return [...choices]
    },
    rows() {
      if (!this.activeFilters.length) return this.rowsInScope(false)
      const keys = new Set()
      for (const { node, depth } of this.allScopeRows) {
        if (!this.matchesFilters(this.columnIndex.get(node.key), this.activeFilters)) continue
        keys.add(node.key)
        if (depth) fieldAncestors(node).forEach(parent => keys.add(parent.key))
      }
      return this.allScopeRows.filter(({ node }) => keys.has(node.key))
    },
    pageCount() { return Math.max(1, Math.ceil(this.rows.length / this.pageSize)) },
    pageRows() { return this.rows.slice((this.page - 1) * this.pageSize, this.page * this.pageSize) },
    virtualStart() { return Math.max(0, Math.floor(this.scrollTop / this.rowHeight) - 3) },
    virtualEnd() { return Math.min(this.pageRows.length, this.virtualStart + Math.ceil(this.viewportHeight / this.rowHeight) + 7) },
    windowRows() { return this.pageRows.slice(this.virtualStart, this.virtualEnd) },
    stickyParents() {
      if (['recent', 'selected'].includes(this.category)) return []
      const current = this.pageRows[Math.min(this.pageRows.length - 1, Math.floor(this.scrollTop / this.rowHeight))]
      const pageKeys = new Set(this.pageRows.map(row => row.node.key))
      return fieldAncestors(current?.node).filter(parent => !pageKeys.has(parent.key))
    },
    selectedNode() { return this.tree.nodes.get(this.selectedKey) },
    selectedOutsideSearch() { return this.selectedNode && (this.query || this.activeFilters.length) && !this.rows.some(row => row.node.key === this.selectedKey) },
    previewNode() { return this.preview && this.tree.nodes.get(this.preview.key) },
    previewText() { return fieldPickerDetails(this.previewNode, this.previewNode ? this.versionLabel(this.previewNode) : '') },
    confirmablePreview() {
      const node = this.previewNode
      return node?.selectable && (this.pageRows.some(row => row.node.key === node.key) || this.stickyParents.includes(node)) ? node : null
    },
  },
  watch: {
    editorMode(value) { if (value) this.closeColumnMenu() },
    initialPageSize(value) { this.changePageSize(value, false) },
    visible(value) {
      if (!value) {
        this.closeColumnMenu()
        this.clearColumnFilters()
        this.expandedCategory = ''
        this.selectedGroup = ''
        this.stopMotion()
      } else if (this.embedded) this.$nextTick(this.measure)
      else { this.locatePending = true; this.$nextTick(this.locate) }
    },
    category(key) {
      if (key !== this.expandedCategory) { this.expandedCategory = ''; this.selectedGroup = '' }
    },
    selectedKey() { if (this.visible && this.locatePending) this.$nextTick(this.locate) },
    tree() { if (this.preview && !this.tree.nodes.has(this.preview.key)) this.preview = null; if (this.visible && this.locatePending) this.$nextTick(this.locate) },
    categories(value) { if (!value.some(item => item.key === this.category)) this.changeCategory('all') },
    categoryGroups(value) { if (this.selectedGroup && !value.some(group => group.key === this.selectedGroup)) this.selectedGroup = '' },
    pageCount(value) { if (this.page > value) this.setPage(value) },
    height() { this.$nextTick(this.measure) },
    width() { this.$nextTick(this.measure) },
  },
  mounted() {
    this.measure(); this.locate(); window.addEventListener('resize', this.clamp)
    if (typeof ResizeObserver === 'function') { this.layoutObserver = markRaw(new ResizeObserver(this.measure)); this.layoutObserver.observe(this.$refs.panel); this.layoutObserver.observe(this.$refs.viewport) }
  },
  beforeUnmount() { this.stopMotion(); this.layoutObserver?.disconnect(); window.removeEventListener('resize', this.clamp) },
  methods: {
    rowsInScope(expandAll) {
      if (['recent', 'selected'].includes(this.category)) {
        const keys = this.category === 'recent' ? this.availableRecent : this.availableSelected
        const query = this.query.trim().toLowerCase()
        return keys.map(key => ({ node: this.tree.nodes.get(key), depth: 0 })).filter(({ node }) => !query || [node.name, node.code].some(text => text.toLowerCase().includes(query)))
      }
      const group = this.categoryGroups.find(group => group.key === this.selectedGroup && group.category === this.category)
      return visibleFieldRows(group ? { ...this.tree, roots: group.roots } : this.tree, this.expanded, this.category, this.query, expandAll)
    },
    matchesFilters(values, filters) {
      return values && filters.every(([key, filter]) => filter.exact
        ? values[key] === filter.value : values[key].toLowerCase().includes(filter.value.toLowerCase()))
    },
    filterLabel(column) {
      const filter = this.columnFilters[column.key]
      return '筛选' + column.label + (filter ? `（${filter.exact ? '等于' : '包含'} ${filter.value}）` : '')
    },
    toggleColumnMenu(column, anchor) {
      if (this.menuColumn?.key === column.key) { this.closeColumnMenu(true); return }
      this.menuAnchor = anchor
      this.menuColumn = column
    },
    closeColumnMenu(restoreFocus = false) {
      const anchor = this.menuAnchor
      this.menuColumn = null
      this.menuAnchor = null
      if (restoreFocus) anchor?.focus()
    },
    applyColumnFilter(filter) {
      if (filter) this.columnFilters[this.menuColumn.key] = filter
      else delete this.columnFilters[this.menuColumn.key]
      this.locatePending = false
      this.setPage(1)
      this.closeColumnMenu(true)
    },
    clearColumnFilters() {
      if (!this.activeFilters.length) return
      this.columnFilters = {}
      this.setPage(1)
    },
    currentColumnWidths() { return this.columnWidths },
    columnResizeCapacity(key) { return this.columns.filter(column => column.key !== key).reduce((sum, column) => sum + this.columnWidths[column.key] - column.min, 0) },
    startColumnResize(event, key) {
      this.measure()
      this.startMotion(event, 'columns')
      if (this.motion) { this.motion.columnKey = key; this.motion.columnWidths = this.currentColumnWidths() }
    },
    adjustColumnWidth(key, delta) {
      this.measure()
      const widths = this.currentColumnWidths()
      setPreferredFieldColumnWidths(resizeFieldColumnWidths(widths, key, delta))
    },
    resetColumnWidths() { setPreferredFieldColumnWidths(null) },
    groupsFor(category) { return this.categoryGroups.filter(group => group.category === category) },
    toggleCategoryTypes(key) {
      const opening = this.expandedCategory !== key
      this.changeCategory(key)
      if (opening) this.expandedCategory = key
    },
    selectGroup(group) {
      this.selectedGroup = group.key
      this.locatePending = false
      this.setPage(1)
    },
    versionLabel(node) { return pickerVersionLabel(node.item, node.version) },
    ancestors: fieldAncestors,
    measure() { this.viewportHeight = this.$refs.viewport?.clientHeight || 300; this.viewportWidth = this.$refs.viewport?.clientWidth || 0; this.panelClientWidth = this.$refs.panel?.clientWidth || this.width },
    resetCategoryWidth() { this.setCategoryWidth(normalizeFieldCategoryWidth(null)) },
    setCategoryWidth(width, persist = true) { setPreferredFieldCategoryWidth(Math.max(96, Math.min(this.maxCategoryWidth, width)), persist ? undefined : null) },
    search(value) { this.locatePending = false; this.$emit('search', value); if (!this.selectedGroup) this.$emit('category', 'all'); this.setPage(1) },
    changeCategory(key) { this.locatePending = false; this.expandedCategory = ''; this.selectedGroup = ''; this.$emit('category', key); this.setPage(1) },
    setPage(value) { this.page = Math.max(1, Math.min(this.pageCount, Math.trunc(value) || 1)); this.scrollTop = 0; if (this.$refs.viewport) this.$refs.viewport.scrollTop = 0 },
    changePageSize(value, notify = true) {
      const size = normalizeFieldPageSize(value)
      if (size === this.pageSize) return
      const offset = (this.page - 1) * this.pageSize
      this.pageSize = size
      this.setPage(Math.floor(offset / size) + 1)
      if (notify) this.$emit('page-size', size)
    },
    inspect(node, event) {
      if (node.item && !canViewPickerItem(node.item)) return
      this.locatePending = false
      this.preview = node
      if (node.item && !(event?.detail > 1)) recordPickerActivity('FIELD_VIEW', node.item, this.$route)
      // The second click of a double click must not collapse the tree before confirmation.
      if (event?.detail > 1 || !node.children.length || this.activeFilters.length) return
      const expanded = new Set(this.expanded)
      if (expanded.has(node.key)) expanded.delete(node.key); else expanded.add(node.key)
      this.expanded = expanded
    },
    confirm(node) {
      if (node?.item && node.selectable && canViewPickerItem(node.item)) {
        const now = Date.now()
        if (this.lastConfirmKey === node.key && now - this.lastConfirmAt < 300) return
        this.lastConfirmKey = node.key
        this.lastConfirmAt = now
        recordPickerActivity('FIELD_SELECT', node.item, this.$route)
        this.$emit('select', node.item)
      }
    },
    async locate() {
      if (!this.visible || !this.$refs.panel) return
      this.clamp()
      const node = this.selectedNode
      if (!node) return
      this.locatePending = false
      this.selectedGroup = ''
      this.preview = node
      this.$emit('category', node.category)
      this.expanded = new Set([...this.expanded, ...fieldAncestors(node).map(parent => parent.key)])
      await this.$nextTick()
      if (!this.visible || !this.$refs.panel) return
      const index = this.rows.findIndex(row => row.node.key === node.key)
      if (index < 0) return
      this.setPage(Math.floor(index / this.pageSize) + 1)
      await this.$nextTick()
      this.scrollTop = Math.max(0, ((index % this.pageSize) - fieldAncestors(node).length - 1) * this.rowHeight)
      if (this.$refs.viewport) this.$refs.viewport.scrollTop = this.scrollTop
    },
    startMotion(event, kind) {
      if (this.embedded && !['categories', 'columns'].includes(kind) || event.button !== 0) return
      const rect = this.$refs.panel.getBoundingClientRect()
      this.motion = { kind, x: event.clientX, y: event.clientY, left: rect.left, top: rect.top, width: rect.width, height: rect.height, categoryWidth: this.categoryWidth }
      event.preventDefault()
      window.addEventListener('pointermove', this.onMotion)
      window.addEventListener('pointerup', this.stopMotion)
      window.addEventListener('pointercancel', this.stopMotion)
    },
    onMotion(event) {
      if (!this.motion) return
      const m = this.motion, dx = event.clientX - m.x, dy = event.clientY - m.y
      if (m.kind === 'categories') this.setCategoryWidth(m.categoryWidth + dx, false)
      else if (m.kind === 'columns') setPreferredFieldColumnWidths(resizeFieldColumnWidths(m.columnWidths, m.columnKey, dx), null)
      else if (m.kind === 'move') this.$emit('move', { left: Math.max(0, Math.min(window.innerWidth - this.width, m.left + dx)), top: Math.max(0, Math.min(window.innerHeight - this.height, m.top + dy)) })
      else this.$emit('resize', { width: Math.min(window.innerWidth - m.left, Math.max(Math.min(520, window.innerWidth), m.width + dx)), height: Math.min(window.innerHeight - m.top, Math.max(Math.min(300, window.innerHeight), m.height + dy)) })
    },
    stopMotion() { if (this.motion?.kind === 'categories') this.setCategoryWidth(this.categoryWidth); if (this.motion?.kind === 'columns') setPreferredFieldColumnWidths(preferredFieldColumnWidths.value); this.motion = null; window.removeEventListener('pointermove', this.onMotion); window.removeEventListener('pointerup', this.stopMotion); window.removeEventListener('pointercancel', this.stopMotion) },
    clamp() {
      if (!this.visible || !this.$refs.panel) return
      if (this.embedded) { this.measure(); return }
      const width = Math.min(this.width, window.innerWidth - 8), height = Math.min(this.height, window.innerHeight - 8)
      this.$emit('resize', { width, height })
      this.measure()
    },
  },
}
</script>

<style scoped>
.fp-panel { --fp-table-columns: minmax(64px,64fr) minmax(80px,104fr) minmax(96px,136fr) minmax(80px,88fr); --fp-table-min-width: 336px; display:flex; flex-direction:column; max-width:calc(100vw - 8px); max-height:calc(100vh - 8px); min-height:240px; color:var(--tianshu-text-primary); background:var(--tianshu-bg-surface); overflow:hidden; font-size:12px; }
.fp-panel--embedded { width:100%; height:100%; min-height:0; max-width:none; max-height:none; }
.fp-panel--embedded .fp-header { display:flex; justify-content:space-between; cursor:default; padding:0 8px; min-height:40px; }
.fp-panel--embedded .fp-sidebar-hint { display:none; }
.fp-panel--embedded .fp-main { min-height:0; }
.fp-panel--embedded .fp-pagination { justify-content:flex-start; }
.fp-panel button,.fp-panel select,.fp-panel input { color:inherit; font:inherit; border:1px solid var(--tianshu-border); border-radius:0; background:var(--tianshu-bg-surface); }
.fp-panel button { cursor:pointer; }
.fp-panel button:disabled { cursor:default; opacity:.45; }
.fp-header { display:grid; grid-template-columns:minmax(0,1fr) auto minmax(0,1fr); align-items:center; gap:8px; padding:0 12px; height:44px; flex:none; border-bottom:1px solid var(--tianshu-border); cursor:move; touch-action:none; user-select:none; }
.fp-header strong { grid-column:1; white-space:nowrap; }
.fp-header > button { grid-column:3; justify-self:end; width:28px; height:28px; padding:0; border:0; font-size:20px; line-height:1; }
.fp-header > button:hover { background:var(--tianshu-bg-hover); }
.fp-body { display:flex; flex:1; min-height:0; }
.fp-editor { flex:1; min-height:0; min-width:0; overflow:hidden; }
.fp-editor-tools { display: flex; justify-content: flex-end; gap: 8px; padding: 6px 12px; border-bottom: 1px solid var(--tianshu-border-subtle); }
.fp-editor-tools :deep(button) { height: 26px; min-width: 60px; padding: 0 8px; border: 1px solid var(--tianshu-border); border-radius: 0; background: var(--tianshu-bg-surface); color: var(--tianshu-text-primary); font: inherit; cursor: pointer; }
.fp-actions :deep(button[aria-pressed="true"]) { box-shadow: inset 0 -2px var(--el-color-primary); font-weight: 600; }
.fp-actions :deep(button) { color: var(--tianshu-primary-text, var(--el-color-primary)); font: inherit; border: 1px solid var(--tianshu-border); border-radius: 0; background: var(--tianshu-bg-surface); cursor: pointer; }
.fp-categories { display:flex; flex-direction:column; flex:none; min-height:0; overflow:hidden; container: picker-sidebar / inline-size; }
.fp-category-resizer { flex:0 0 6px; cursor:col-resize; display:flex; align-items:center; justify-content:center; background:var(--tianshu-bg-surface); border-inline:1px solid var(--tianshu-border-subtle); box-sizing:border-box; touch-action:none; }
.fp-category-resizer > span { width:2px; height:32px; background:var(--tianshu-border); }
.fp-category-resizer:hover > span,.fp-category-resizer:focus-visible > span { background:var(--el-color-primary); }
.fp-category-resizer:focus-visible { outline:1px solid var(--el-color-primary); outline-offset:-1px; }
.fp-category-list { flex:1; min-height:0; overflow-x:hidden; overflow-y:auto; padding:6px; }
.fp-sidebar-hint { display:flex; align-items:center; justify-content:center; flex:none; min-height:36px; box-sizing:border-box; padding:8px 4px; border-top:1px solid var(--tianshu-border-subtle); color:var(--tianshu-text-secondary); font-size:11px; line-height:18px; text-align:center; white-space:normal; }
.fp-category-group[data-category="all"] { margin-top:5px; padding-top:5px; border-top:1px solid var(--tianshu-border-subtle); }
.fp-category-line { display:flex; align-items:center; margin:2px 0; border-radius:5px; }
.fp-categories button { display:flex; align-items:center; gap:6px; height:34px; padding:0 5px; border:0; border-radius:5px; background:transparent; white-space:nowrap; }
.fp-category-choice { flex:1; min-width:0; }
.fp-category-choice > span,.fp-subcategory > span { min-width:0; overflow:hidden; text-overflow:ellipsis; }
.fp-category-line.is-current,.fp-categories button.active { color:var(--tianshu-primary-text); background:var(--tianshu-primary-soft-bg); }
.fp-category-line.is-current .fp-category-choice { background:transparent; }
.fp-categories .active { font-weight:600; }
.fp-categories button:hover { background:var(--tianshu-bg-hover); }
.fp-categories button:focus-visible { outline:2px solid var(--tianshu-primary-text); outline-offset:-2px; }
.fp-category-icon { display:inline-flex; flex:none; width:21px; height:21px; border-radius:5px; color:var(--tianshu-text-secondary); background:var(--tianshu-bg-muted); font-size:14px; }
.fp-category-line.is-current .fp-category-icon { color:var(--tianshu-primary-text); background:var(--tianshu-bg-surface); }
.fp-category-choice small { flex:none; margin-left:auto; color:var(--tianshu-text-secondary); font-size:10px; font-variant-numeric:tabular-nums; }
.fp-categories .fp-category-toggle { flex:none; justify-content:center; width:20px; padding:0; color:var(--tianshu-text-secondary); }
.fp-category-toggle[aria-expanded="true"] .el-icon { transform:rotate(90deg); }
.fp-subcategories { margin:2px 0 4px 15px; padding-left:5px; border-left:1px solid var(--tianshu-border); }
.fp-categories .fp-subcategory { width:100%; height:28px; font-size:12px; }
.fp-main { display:flex; flex:1; min-width:0; flex-direction:column; }
.fp-search { display:flex; align-items:center; gap:6px; padding:8px; }
.fp-search button { flex:none; min-height:24px; padding:0 5px; }
.fp-search :deep(.el-input__wrapper) { border-radius:0; }
.fp-columns { display:grid; grid-template-columns:var(--fp-table-columns); width:100%; min-width:var(--fp-table-min-width); box-sizing:border-box; align-items:center; height:30px; padding:0 8px; position:sticky; top:0; z-index:3; color:var(--tianshu-text-secondary); background:var(--tianshu-bg-muted); border-bottom:1px solid var(--tianshu-border); }
.fp-columns > span { position:relative; min-width:0; height:100%; display:flex; align-items:center; padding:0 6px; box-sizing:border-box; white-space:nowrap; font-weight:600; border-right:1px solid var(--tianshu-border-subtle); }
.fp-column-resizer { position:absolute; right:-3px; top:0; bottom:0; width:6px; cursor:col-resize; touch-action:none; z-index:1; }
.fp-columns > span { padding:0 3px; }
.fp-columns .fp-filter-trigger { display:flex; align-items:center; gap:3px; width:100%; height:100%; padding:0; border:0; background:transparent; text-align:left; font-weight:inherit; }
.fp-filter-trigger > span { overflow:hidden; text-overflow:ellipsis; }
.fp-filter-trigger::after { content:''; flex:none; border-inline:3px solid transparent; border-top:4px solid currentColor; }
.fp-filter-trigger.is-filtered { color:var(--tianshu-primary-text); box-shadow:inset 0 -2px var(--el-color-primary); }
.fp-filter-trigger:hover,.fp-filter-trigger:focus-visible { color:var(--tianshu-primary-text); }
.fp-column-resizer:hover,.fp-column-resizer:focus-visible { background:var(--tianshu-info-border); outline:1px solid var(--el-color-primary); }
.fp-viewport { flex:1; min-height:0; overflow:auto; position:relative; overflow-anchor:none; }
.fp-sticky { position:sticky; top:30px; height:0; overflow:visible; z-index:2; }
.fp-sticky :deep(.fp-row) { background:var(--tianshu-bg-muted); box-shadow:0 1px var(--tianshu-border); }
.fp-empty { padding:30px 10px; text-align:center; color:var(--tianshu-text-tertiary); }
.fp-preview-bar { display:flex; align-items:center; gap:8px; padding:4px 8px; border-top:1px solid var(--tianshu-border); }
.fp-preview { flex:1; min-width:0; line-height:24px; white-space:nowrap; overflow:hidden; text-overflow:ellipsis; color:var(--tianshu-text-secondary); }
.fp-preview-bar .fp-use { flex:none; padding:3px 8px; color:var(--tianshu-primary-text); background:var(--tianshu-primary-soft-bg); }
:global(.field-picker-preview-tooltip.el-popper) { max-width:min(720px,calc(100vw - 24px)); white-space:normal; overflow-wrap:anywhere; }
.fp-pagination { display:flex; align-items:center; justify-content:flex-end; flex-wrap:wrap; gap:6px; padding:6px 8px; border-top:1px solid var(--tianshu-border); font-size:11px; }
.fp-pagination > span { margin-right:auto; }
.fp-pagination input { width:36px; padding:2px; }
.fp-pagination select,.fp-pagination button { height:24px; }
.fp-actions { grid-column:2; display:grid; grid-auto-flow:column; grid-auto-columns:112px; justify-self:center; gap:8px; }
.fp-actions :deep(button) { box-sizing:border-box; height:28px; padding:0 8px; font-size:12px; font-weight:500; white-space:nowrap; color:var(--tianshu-primary-text, var(--el-color-primary)); background:var(--tianshu-info-bg); border-color:color-mix(in srgb,var(--el-color-primary) 28%,var(--tianshu-border)); }
.fp-actions :deep(button:hover) { background:color-mix(in srgb,var(--el-color-primary) 14%,var(--tianshu-bg-surface)); border-color:var(--tianshu-primary-text, var(--el-color-primary)); }
.fp-actions :deep(button:focus-visible) { outline:2px solid var(--el-color-primary); outline-offset:2px; }
.fp-panel--compact .fp-actions { grid-auto-columns:104px; gap:6px; }
.fp-panel--compact .fp-actions :deep(button) { padding:0 4px; }
.fp-panel--editor .fp-actions { grid-auto-columns:104px; }
.fp-panel--compact.fp-panel--editor .fp-header { grid-template-columns: minmax(0,1fr) auto; height: auto; padding-top: 8px; padding-bottom: 8px; }
.fp-panel--compact.fp-panel--editor .fp-header > button { grid-column: 2; grid-row: 1; }
.fp-panel--compact.fp-panel--editor .fp-actions { grid-column: 1 / -1; grid-row: 2; grid-auto-columns: minmax(0,1fr); width: 100%; gap: 4px; }
.fp-panel--narrow .fp-header { grid-template-columns:minmax(0,1fr) auto; height:auto; min-height:44px; padding:8px 12px; }
.fp-panel--narrow .fp-header > button { grid-column:2; grid-row:1; }
.fp-panel--narrow .fp-actions { grid-column:1 / -1; grid-row:2; grid-auto-columns:minmax(0,1fr); width:100%; max-width:352px; }
.fp-panel--narrow .fp-action-arrow { display:none; }
.fp-resize { position:absolute; right:0; bottom:0; width:16px; height:16px; cursor:nwse-resize; touch-action:none; background:linear-gradient(135deg,transparent 65%,var(--tianshu-text-tertiary) 66%,transparent 72%,transparent 82%,var(--tianshu-text-tertiary) 83%,transparent 90%); }
.fp-located { padding:4px 8px; background:var(--tianshu-info-bg); display:flex; gap:8px; }
.fp-no-version { color:var(--tianshu-text-tertiary); }
.fp-panel :deep(.rule-call-version) { display:block; margin:0; }
.fp-panel :deep(.rule-call-version > span:first-child),.fp-panel :deep(.rule-call-version > small) { display:none; }
.fp-panel :deep(.rule-call-version .el-select) { width:100%; }
.fp-panel :deep(.rule-call-version .el-select__wrapper) { border-radius:0; min-height:26px; font-size:11px; }
@container picker-sidebar (max-width:125px) {
  .fp-category-icon { display:none; }
  .fp-categories button { gap:3px; }
}
</style>
